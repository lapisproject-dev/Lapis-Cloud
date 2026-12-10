package network.lapis.cloud.server.encounter

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.generated.AuditLogEntryTable
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.shared.domain.EncounterMapMove
import network.lapis.cloud.shared.domain.EncounterMapTemplates
import network.lapis.cloud.shared.domain.EncounterProfile
import network.lapis.cloud.shared.domain.EncounterRoomLayout
import network.lapis.cloud.shared.domain.encounterMapIndex
import network.lapis.cloud.shared.rpc.BadRequestException
import network.lapis.cloud.shared.rpc.ForbiddenException
import network.lapis.cloud.shared.rpc.ServiceBusyException
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.slf4j.LoggerFactory
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

/**
 * Welle V1.9.359 -- `mapTeleportToTable` end to end on H2: the table lands on its anchor (theatre hall and foyer), every refusal of a
 * non-walker is the same bare Forbidden, a bad index is one fixed bad request that echoes nothing, the throttle comes first, and the jump
 * leaves NO trace (no audit row, no log line with a coordinate or the table number).
 */
class EncounterMapTableJumpServiceTest :
    FunSpec({
        val fx = EncounterFixtures()

        beforeSpec { DatabaseConfig.connect() }
        afterSpec { fx.cleanUp() }

        fun Result<*>.bareForbidden() {
            val e = failure<ForbiddenException>()
            e.message shouldBe ForbiddenException().message
        }

        test("a member jumps to a table of the theatre hall and of the foyer and lands on its anchor") {
            val theatre = fx.tableWorld(mapEnabled = true, tablesEnabled = true, roomLayout = EncounterRoomLayout.HALL)
            val foyer = fx.tableWorld(rig = theatre.rig, mapEnabled = true, tablesEnabled = false, roomLayout = EncounterRoomLayout.FOYER)
            encounterApp {
                openAndEnter(w = theatre, theatre.steward, theatre.a)
                openAndEnter(w = foyer, foyer.steward, foyer.a)
                listOf(theatre to true, foyer to false).forEach { (w, tables) ->
                    val template =
                        EncounterMapTemplates.of(
                            layout = if (tables) EncounterRoomLayout.HALL else EncounterRoomLayout.FOYER,
                            tablesEnabled = tables,
                        )!!
                    w.rig.asMember(client = client, member = w.a) { it.mapEnter(w.spaceId) }.getOrThrow()
                    val jumped =
                        w.rig
                            .asMember(
                                client = client,
                                member = w.a,
                            ) { it.mapTeleportToTable(spaceId = w.spaceId, table = 2) }
                            .getOrThrow()
                    jumped.move shouldBe EncounterMapMove.MOVED
                    encounterMapIndex(x = jumped.x, y = jumped.y) shouldBe template.tableAnchors[2]
                }
            }
        }

        test(
            "every refusal of somebody who is not on the map is the same bare Forbidden: not entered, left, map off, church profile, foreign space",
        ) {
            val w = fx.tableWorld(mapEnabled = true)
            val off = fx.tableWorld(rig = w.rig, mapEnabled = false)
            val church = fx.tableWorld(rig = w.rig, tablesEnabled = false, profile = EncounterProfile.CHURCH_SERVICE)
            val other = fx.tableWorld(rig = w.rig, mapEnabled = true)
            encounterApp {
                openAndEnter(w = w, w.steward, w.a, w.b)
                openAndEnter(w = off, off.steward, off.a)
                openAndEnter(w = church, church.steward, church.a)
                openAndEnter(w = other, other.steward)
                // present but not on the map
                w.rig.asMember(client = client, member = w.b) { it.mapTeleportToTable(spaceId = w.spaceId, table = 0) }.bareForbidden()
                // a bad index from somebody who is not on the map is STILL the bare Forbidden (no template oracle)
                w.rig.asMember(client = client, member = w.b) { it.mapTeleportToTable(spaceId = w.spaceId, table = 99) }.bareForbidden()
                // on the map, then left
                w.rig.asMember(client = client, member = w.a) { it.mapEnter(w.spaceId) }.getOrThrow()
                w.rig.asMember(client = client, member = w.a) { it.mapTeleportToTable(spaceId = w.spaceId, table = 0) }.getOrThrow()
                // a foreign space id
                w.rig.asMember(client = client, member = w.a) { it.mapTeleportToTable(spaceId = other.spaceId, table = 0) }.bareForbidden()
                w.rig
                    .asMember(
                        client = client,
                        member = w.a,
                    ) { it.mapTeleportToTable(spaceId = Uuid.random().toString(), table = 0) }
                    .bareForbidden()
                w.rig.asMember(client = client, member = w.a) { it.mapLeave(w.spaceId) }.getOrThrow()
                w.rig.asMember(client = client, member = w.a) { it.mapTeleportToTable(spaceId = w.spaceId, table = 0) }.bareForbidden()
                // map off and church profile: nobody ever gets onto the map
                off.rig
                    .asMember(
                        client = client,
                        member = off.a,
                    ) { it.mapTeleportToTable(spaceId = off.spaceId, table = 0) }
                    .bareForbidden()
                church.rig
                    .asMember(
                        client = client,
                        member = church.a,
                    ) { it.mapTeleportToTable(spaceId = church.spaceId, table = 0) }
                    .bareForbidden()
            }
        }

        test("an index the room's map does not have is ONE fixed bad request that echoes nothing; a hall without tables has no table") {
            val theatre = fx.tableWorld(mapEnabled = true, tablesEnabled = true, roomLayout = EncounterRoomLayout.HALL)
            val plain = fx.tableWorld(rig = theatre.rig, mapEnabled = true, tablesEnabled = false, roomLayout = EncounterRoomLayout.HALL)
            encounterApp {
                openAndEnter(w = theatre, theatre.steward, theatre.a)
                openAndEnter(w = plain, plain.steward, plain.a)
                theatre.rig.asMember(client = client, member = theatre.a) { it.mapEnter(theatre.spaceId) }.getOrThrow()
                plain.rig.asMember(client = client, member = plain.a) { it.mapEnter(plain.spaceId) }.getOrThrow()
                val messages = mutableSetOf<String?>()
                listOf(-1, 4, 8, 1_000_001, Int.MAX_VALUE, Int.MIN_VALUE).forEach { index ->
                    val e =
                        theatre.rig
                            .asMember(client = client, member = theatre.a) {
                                it.mapTeleportToTable(spaceId = theatre.spaceId, table = index)
                            }.failure<BadRequestException>()
                    messages += e.message
                    (e.message ?: "").contains(index.toString()) shouldBe false
                }
                val e =
                    plain.rig
                        .asMember(client = client, member = plain.a) {
                            it.mapTeleportToTable(spaceId = plain.spaceId, table = 0)
                        }.failure<BadRequestException>()
                messages += e.message
                messages.size shouldBe 1
            }
        }

        test("the throttle comes first with its own exception type: the second jump of a strict limiter is ServiceBusyException") {
            val strict = EncounterRig(limiter = { FederationInboxRateLimiter(maxRequests = 1, window = 1.minutes) })
            val w = fx.tableWorld(rig = strict, mapEnabled = true, tablesEnabled = true, roomLayout = EncounterRoomLayout.HALL)
            encounterApp {
                openAndEnter(w = w, w.steward, w.a)
                w.rig.asMember(client = client, member = w.a) { it.mapEnter(w.spaceId) }.getOrThrow()
                w.rig.asMember(client = client, member = w.a) { it.mapTeleportToTable(spaceId = w.spaceId, table = 0) }.getOrThrow()
                // even an index that does not exist is a throttle first
                w.rig
                    .asMember(
                        client = client,
                        member = w.a,
                    ) { it.mapTeleportToTable(spaceId = w.spaceId, table = 99) }
                    .failure<ServiceBusyException>()
            }
        }

        test("a jump leaves no trace: no audit row and no log line with a coordinate or the table number") {
            val w = fx.tableWorld(mapEnabled = true, tablesEnabled = true, roomLayout = EncounterRoomLayout.HALL)
            encounterApp {
                openAndEnter(w = w, w.steward, w.a)
                w.rig.asMember(client = client, member = w.a) { it.mapEnter(w.spaceId) }.getOrThrow()
                val auditBefore = transaction { AuditLogEntryTable.selectAll().count() }
                val root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
                val previous = root.level
                val appender = ListAppender<ILoggingEvent>().also { it.start() }
                root.level = Level.TRACE
                root.addAppender(appender)
                try {
                    var self =
                        w.rig
                            .asMember(
                                client = client,
                                member = w.a,
                            ) { it.mapTeleportToTable(spaceId = w.spaceId, table = 3) }
                            .getOrThrow()
                    self.onMap shouldBe true
                    // a bad index and a foreign caller must not log it either
                    w.rig
                        .asMember(
                            client = client,
                            member = w.a,
                        ) { it.mapTeleportToTable(spaceId = w.spaceId, table = 77) }
                        .failure<BadRequestException>()
                    w.rig
                        .asMember(
                            client = client,
                            member = w.steward,
                        ) { it.mapTeleportToTable(spaceId = w.spaceId, table = 77) }
                        .bareForbidden()
                    self =
                        w.rig
                            .asMember(client = client, member = w.a) { it.mapSnapshot(w.spaceId) }
                            .getOrThrow()
                            .self
                    self.onMap shouldBe true
                    val coordinates = Regex("""\bx\s*=|\by\s*=|\(\s*\d+\s*,\s*\d+\s*\)|\btable\s*[=:]\s*\d+|\b77\b""")
                    val mapLines =
                        appender.list
                            .map { it.formattedMessage }
                            .filter { coordinates.containsMatchIn(it) && !it.contains("HTTP", ignoreCase = true) }
                    mapLines shouldBe emptyList()
                } finally {
                    root.detachAppender(appender)
                    root.level = previous
                }
                transaction { AuditLogEntryTable.selectAll().count() } shouldBe auditBefore
            }
        }
    })
