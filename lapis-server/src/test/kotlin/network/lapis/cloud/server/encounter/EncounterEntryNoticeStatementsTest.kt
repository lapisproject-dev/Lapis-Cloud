package network.lapis.cloud.server.encounter

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldEndWith
import io.ktor.server.testing.ApplicationTestBuilder
import network.lapis.cloud.server.agreementtexts.AgreementTextTestState
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.SourceScan
import network.lapis.cloud.server.db.generated.AuditLogEntryTable
import network.lapis.cloud.shared.domain.AgreementTextKind
import network.lapis.cloud.shared.domain.EncounterConsentInput
import network.lapis.cloud.shared.domain.EncounterConsentLayout
import network.lapis.cloud.shared.domain.EncounterGuestPolicy
import network.lapis.cloud.shared.domain.EncounterMapAnchor
import network.lapis.cloud.shared.domain.EncounterMapTemplates
import network.lapis.cloud.shared.domain.EncounterProfile
import network.lapis.cloud.shared.domain.EncounterRoomLayout
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.rpc.ForbiddenException
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.slf4j.LoggerFactory
import java.io.File

/**
 * Welle V1.9.359 -- the six statements of the entry notice about the map ("Karte und Position", pinned in `EncounterMapConsentTextTest`, which is
 * REFERENCED here, not copied), checked against the new table jump and the theatre map as well. The notice text itself is not changed.
 *
 * 1. the position is in no database, no log and no export; 2. it disappears when the person leaves, when the session ends, when the server
 * restarts; 3. there is no history and no list who was where when; 4. guests see no position; 5. the map can be switched off per room;
 * 6. no audit entry and no log line carries a position.
 */
class EncounterEntryNoticeStatementsTest :
    FunSpec({
        val fx = EncounterFixtures()

        beforeSpec { DatabaseConfig.connect() }
        afterEach { AgreementTextTestState.reset() }
        afterSpec {
            fx.cleanUp()
            AgreementTextTestState.reset()
        }

        fun Result<*>.bareForbidden() {
            failure<ForbiddenException>().message shouldBe ForbiddenException().message
        }

        suspend fun ApplicationTestBuilder.theatreWorld(): TableWorld {
            val w = fx.tableWorld(mapEnabled = true, tablesEnabled = true, roomLayout = EncounterRoomLayout.HALL)
            openAndEnter(w = w, w.steward, w.a, w.b)
            w.rig.asMember(client = client, member = w.a) { it.mapEnter(w.spaceId) }.getOrThrow()
            w.rig.asMember(client = client, member = w.a) { it.mapTeleportToTable(spaceId = w.spaceId, table = 1) }.getOrThrow()
            return w
        }

        test(
            "notice statement 1: the position is in no database table, no log line and no export (also after a table jump on the theatre map)",
        ) {
            // database: no generated table has a column for a tile, a coordinate or a facing
            val generated = File(SourceScan.mainRoot(), "network/lapis/cloud/server/db/generated")
            val columnWords = Regex("""\b(?:facing|tile|walker|positionX|positionY|mapX|mapY|coordX|coordY)\b""", RegexOption.IGNORE_CASE)
            val offenders =
                generated
                    .walkTopDown()
                    .filter { it.isFile && it.extension == "kt" }
                    .filter { columnWords.containsMatchIn(SourceScan.blank(it.readText())) }
                    .map { it.name }
                    .toList()
            withClue("generated tables with a position column: $offenders") { offenders.shouldBeEmpty() }
            // export: no source file that exports data refers to the map state
            val referrers =
                SourceScan
                    .mainFiles()
                    .filter { it.readText().contains("EncounterMapState") }
                    .map { it.name }
                    .toSet()
            referrers.none { it.contains("Export", ignoreCase = true) || it.contains("Dsgvo", ignoreCase = true) } shouldBe true
            // log: a jump, an entry and a leave write no line with a coordinate
            val w = fx.tableWorld(mapEnabled = true, tablesEnabled = true, roomLayout = EncounterRoomLayout.HALL)
            encounterApp {
                openAndEnter(w = w, w.steward, w.a)
                val root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
                val previous = root.level
                val appender = ListAppender<ILoggingEvent>().also { it.start() }
                root.level = Level.TRACE
                root.addAppender(appender)
                try {
                    w.rig.asMember(client = client, member = w.a) { it.mapEnter(w.spaceId) }.getOrThrow()
                    w.rig.asMember(client = client, member = w.a) { it.mapTeleportToTable(spaceId = w.spaceId, table = 2) }.getOrThrow()
                    w.rig.asMember(client = client, member = w.a) { it.mapLeave(w.spaceId) }.getOrThrow()
                    val template = EncounterMapTemplates.of(layout = EncounterRoomLayout.HALL, tablesEnabled = true)!!
                    val tile = template.tableAnchors[2]
                    val x = tile % 12
                    val y = tile / 12
                    appender.list
                        .map { it.formattedMessage }
                        .filter { Regex("""\bx\s*=\s*$x\b.*\by\s*=\s*$y\b|\($x,\s*$y\)""").containsMatchIn(it) }
                        .shouldBeEmpty()
                } finally {
                    root.detachAppender(appender)
                    root.level = previous
                }
            }
        }

        test("notice statement 2: the position is discarded on leave, at the end of the session, on retainOnly and by a new server epoch") {
            encounterApp {
                val w = theatreWorld()
                val room = fx.openSessionRoom(w.space)!!
                val state = w.rig.mapState
                state.walkerCount(room) shouldBe 1
                // leave
                w.rig.asMember(client = client, member = w.a) { it.mapLeave(w.spaceId) }.getOrThrow()
                state.walkerCount(room) shouldBe 0
                w.rig.asMember(client = client, member = w.a) { it.mapEnter(w.spaceId) }.getOrThrow()
                w.rig.asMember(client = client, member = w.a) { it.mapTeleportToTable(spaceId = w.spaceId, table = 0) }.getOrThrow()
                // the session ends (clear)
                state.clear(room)
                state.walkerCount(room) shouldBe 0
                state.snapshot(sessionRoomId = room, memberId = w.a).self.onMap shouldBe false
                // retainOnly drops a session that is no longer open
                w.rig.asMember(client = client, member = w.a) { it.mapEnter(w.spaceId) }.getOrThrow()
                state.walkerCount(room) shouldBe 1
                state.retainOnly(emptySet())
                state.walkerCount(room) shouldBe 0
                state.trackedSessions() shouldBe 0
                // a restart is a new instance with a new epoch and an empty snapshot
                val restarted = EncounterMapState()
                (restarted.epoch == state.epoch) shouldBe false
                val snapshot = restarted.snapshot(sessionRoomId = room, memberId = w.a)
                snapshot.positions.shouldBeEmpty()
                snapshot.self.onMap shouldBe false
            }
        }

        test(
            "notice statement 3: there is no history -- no per-person list in the state, and a snapshot after several jumps knows only the current tile",
        ) {
            val source = SourceScan.blank(EncounterSourceScan.mainFile("encounter/EncounterMapState.kt").readText())
            val walker = source.substring(source.indexOf("private class Walker("), source.indexOf("private class Session("))
            Regex("""\b(?:List|MutableList|Map|MutableMap|Set|MutableSet|ArrayDeque|Deque|Array|Queue)\b""")
                .containsMatchIn(walker) shouldBe false
            encounterApp {
                val w = theatreWorld()
                listOf(0, 3, 2).forEach { table ->
                    w.rig.mapState.teleportToSpot(spaceId = w.space, memberId = w.a, spot = table)
                    w.rig.mapState.walkerCount(fx.openSessionRoom(w.space)!!) shouldBe 1
                }
                val snapshot = w.rig.asMember(client = client, member = w.b) { it.mapSnapshot(w.spaceId) }.getOrThrow()
                snapshot.positions.size shouldBe 1
                snapshot.positions.single().memberId shouldBe w.a.toString()
            }
        }

        test("notice statement 4: guests see no position and are never a recipient") {
            val w =
                fx.tableWorld(
                    mapEnabled = true,
                    tablesEnabled = true,
                    guestPolicy = EncounterGuestPolicy.MEMBERS_AND_GUESTS,
                    roomLayout = EncounterRoomLayout.HALL,
                )
            val guest = fx.createMember(status = MemberStatus.GUEST, name = "Gast")
            encounterApp {
                openAndEnter(w = w, w.steward, w.a)
                val info = w.rig.asMember(client = client, member = guest) { it.getEntryInfo(w.spaceId) }.getOrThrow()
                val disclaimer = info.disclaimer!!
                w.rig
                    .asMember(client = client, member = guest) {
                        it.enterSpace(
                            spaceId = w.spaceId,
                            consent = EncounterConsentInput(consentVersion = disclaimer.version, consentSha256 = disclaimer.sha256),
                        )
                    }.getOrThrow()
                w.rig.asMember(client = client, member = w.a) { it.mapEnter(w.spaceId) }.getOrThrow()
                w.rig.asMember(client = client, member = w.a) { it.mapTeleportToTable(spaceId = w.spaceId, table = 1) }.getOrThrow()
                w.rig.asMember(client = client, member = guest) { it.mapSnapshot(w.spaceId) }.bareForbidden()
                w.rig.asMember(client = client, member = guest) { it.mapTeleportToTable(spaceId = w.spaceId, table = 1) }.bareForbidden()
                w.rig.mapState.drain().forEach { pending ->
                    (guest.toString() in pending.recipients) shouldBe false
                }
            }
        }

        test(
            "notice statement 5: the map is a per-room option -- the notice names it only for a room with the map, and a room without it has none",
        ) {
            val withMap =
                transaction { encounterConsentFor(profile = EncounterProfile.ASSEMBLY, pulpitRecordingAllowed = false, mapEnabled = true) }
            val without =
                transaction { encounterConsentFor(profile = EncounterProfile.ASSEMBLY, pulpitRecordingAllowed = false, mapEnabled = false) }
            val paragraph = EncounterConsentLayout.mapParagraph(AgreementTextKind.ENC_ASSEM)
            withMap.version shouldBe without.version + "+map"
            withMap.text shouldEndWith paragraph
            without.text.contains(paragraph) shouldBe false
            // a room with the map off refuses every jump with the bare Forbidden
            val off = fx.tableWorld(mapEnabled = false, tablesEnabled = true, roomLayout = EncounterRoomLayout.HALL)
            encounterApp {
                openAndEnter(w = off, off.steward, off.a)
                off.rig.asMember(client = client, member = off.a) { it.mapEnter(off.spaceId) }.bareForbidden()
                off.rig
                    .asMember(
                        client = client,
                        member = off.a,
                    ) { it.mapTeleportToTable(spaceId = off.spaceId, table = 0) }
                    .bareForbidden()
            }
        }

        test("notice statement 6: no audit entry and no log line carries a position (enter, anchor jump, table jump, leave)") {
            encounterApp {
                val w = fx.tableWorld(mapEnabled = true, tablesEnabled = true, roomLayout = EncounterRoomLayout.HALL)
                openAndEnter(w = w, w.steward, w.a)
                val before = transaction { AuditLogEntryTable.selectAll().count() }
                w.rig.asMember(client = client, member = w.a) { it.mapEnter(w.spaceId) }.getOrThrow()
                w.rig
                    .asMember(
                        client = client,
                        member = w.a,
                    ) { it.mapTeleport(spaceId = w.spaceId, anchor = EncounterMapAnchor.CENTER) }
                    .getOrThrow()
                w.rig.asMember(client = client, member = w.a) { it.mapTeleportToTable(spaceId = w.spaceId, table = 0) }.getOrThrow()
                w.rig.asMember(client = client, member = w.a) { it.mapLeave(w.spaceId) }.getOrThrow()
                transaction { AuditLogEntryTable.selectAll().count() } shouldBe before
                val fn =
                    EncounterSourceScan.functions(EncounterSourceScan.mainFile("rpc/EncounterSpaceService.kt")).single {
                        it.name ==
                            "mapTeleportToTable"
                    }
                fn.body.contains("logger") shouldBe false
                fn.body.contains("AuditLogRecorder") shouldBe false
            }
        }
    })
