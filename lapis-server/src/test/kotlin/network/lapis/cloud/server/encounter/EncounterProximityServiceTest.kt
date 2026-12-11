package network.lapis.cloud.server.encounter

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.generated.AuditLogEntryTable
import network.lapis.cloud.shared.domain.ENCOUNTER_PROXIMITY_TOPIC
import network.lapis.cloud.shared.domain.EncounterProfile
import network.lapis.cloud.shared.domain.EncounterProximityStateDto
import network.lapis.cloud.shared.domain.EncounterSpaceInput
import network.lapis.cloud.shared.domain.encounterProximityPacket
import network.lapis.cloud.shared.rpc.BadRequestException
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.ForbiddenException
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.uuid.Uuid

/** V1.9.362 -- proximity audio end to end on H2 with a fake LiveKit: switches, gates, token claims, no trace. */
class EncounterProximityServiceTest :
    FunSpec({
        val fx = EncounterFixtures()

        beforeSpec { DatabaseConfig.connect() }
        afterSpec { fx.cleanUp() }

        fun onRig() = EncounterRig(proximityConfig = EncounterProximityConfig(enabled = true))

        fun inputOn(
            profile: EncounterProfile = EncounterProfile.ASSEMBLY,
            proximity: Boolean? = true,
            map: Boolean? = true,
        ) = EncounterSpaceInput(title = "Versammlung", profile = profile, mapEnabled = map, proximityAudioEnabled = proximity)

        test("instance switch off: creating with the option is BadRequest, the switch is a bare Forbidden, the room is not offered") {
            val w = fx.tableWorld(mapEnabled = true, tablesEnabled = false)
            encounterApp {
                openAndEnter(w = w, w.steward, w.a)
                w.rig.asMember(client = client, member = w.board) { it.createSpace(inputOn()) }.failure<BadRequestException>()
                val e =
                    w.rig
                        .asMember(
                            client = client,
                            member = w.steward,
                        ) { it.setProximityAudio(spaceId = w.spaceId, active = true) }
                        .failure<ForbiddenException>()
                e.message shouldBe ForbiddenException().message
                w.rig.asMember(client = client, member = w.a) { it.proximityState(w.spaceId) }.failure<ForbiddenException>()
            }
        }

        test("the option needs the map and the assembly profile and can only be switched on while the room is closed") {
            val rig = onRig()
            val w = fx.tableWorld(rig = rig, mapEnabled = true, tablesEnabled = false)
            encounterApp {
                rig.asMember(client = client, member = w.board) { it.createSpace(inputOn(map = false)) }.failure<BadRequestException>()
                rig
                    .asMember(client = client, member = w.board) {
                        it.createSpace(inputOn(profile = EncounterProfile.CHURCH_SERVICE, map = null))
                    }.failure<BadRequestException>()
                val created = rig.asMember(client = client, member = w.board) { it.createSpace(inputOn()) }.getOrThrow()
                fx.spaceIds += Uuid.parse(created.id)
                created.proximityAudioEnabled shouldBe true
                created.proximityAudioOffered shouldBe true
                // open: switching ON is a conflict, switching OFF is allowed
                rig.asMember(client = client, member = w.board) { it.openSpace(created.id) }.getOrThrow()
                rig
                    .asMember(client = client, member = w.board) {
                        it.updateSpace(spaceId = created.id, input = inputOn(proximity = true))
                    }.getOrThrow() // unchanged value is no change
                val off =
                    rig
                        .asMember(
                            client = client,
                            member = w.board,
                        ) { it.updateSpace(spaceId = created.id, input = inputOn(proximity = false)) }
                        .getOrThrow()
                off.proximityAudioEnabled shouldBe false
                rig
                    .asMember(
                        client = client,
                        member = w.board,
                    ) { it.updateSpace(spaceId = created.id, input = inputOn(proximity = true)) }
                    .failure<ConflictException>()
            }
        }

        test(
            "only a moderator switches live; a member or guest-like person gets the bare Forbidden; activation creates a room and a state",
        ) {
            val rig = onRig()
            val w = fx.tableWorld(rig = rig, mapEnabled = true, tablesEnabled = false)
            encounterApp {
                val created = rig.asMember(client = client, member = w.board) { it.createSpace(inputOn()) }.getOrThrow()
                val id = created.id
                fx.spaceIds += Uuid.parse(id)
                rig.asMember(client = client, member = w.board) { it.openSpace(id) }.getOrThrow()
                rig.asMember(client = client, member = w.a) { it.enterSpace(spaceId = id, consent = null) }.getOrThrow()
                rig
                    .asMember(
                        client = client,
                        member = w.a,
                    ) { it.setProximityAudio(spaceId = id, active = true) }
                    .failure<ForbiddenException>()
                val state =
                    rig
                        .asMember(
                            client = client,
                            member = w.board,
                        ) { it.setProximityAudio(spaceId = id, active = true) }
                        .getOrThrow()
                state.active shouldBe true
                (state.epoch.isNotEmpty()) shouldBe true
                rig.asMember(client = client, member = w.a) { it.proximityState(id) }.getOrThrow().active shouldBe true
                val off =
                    rig
                        .asMember(
                            client = client,
                            member = w.board,
                        ) { it.setProximityAudio(spaceId = id, active = false) }
                        .getOrThrow()
                off.active shouldBe false
                rig.asMember(client = client, member = w.a) { it.proximityState(id) }.getOrThrow().active shouldBe false
            }
        }

        test("the token is only for somebody standing on the map, carries no subscribe right and the live switch leaves no audit row") {
            val rig = onRig()
            val w = fx.tableWorld(rig = rig, mapEnabled = true, tablesEnabled = false)
            val before = transaction { AuditLogEntryTable.selectAll().count() }
            encounterApp {
                val created = rig.asMember(client = client, member = w.board) { it.createSpace(inputOn()) }.getOrThrow()
                val id = created.id
                fx.spaceIds += Uuid.parse(id)
                rig.asMember(client = client, member = w.board) { it.openSpace(id) }.getOrThrow()
                rig.asMember(client = client, member = w.a) { it.enterSpace(spaceId = id, consent = null) }.getOrThrow()
                rig.asMember(client = client, member = w.board) { it.setProximityAudio(spaceId = id, active = true) }.getOrThrow()
                // present but not on the map
                rig.asMember(client = client, member = w.a) { it.proximityToken(id) }.failure<ForbiddenException>()
                rig.asMember(client = client, member = w.a) { it.mapEnter(id) }.getOrThrow()
                val token = rig.asMember(client = client, member = w.a) { it.proximityToken(id) }.getOrThrow()
                val claims =
                    String(
                        java.util.Base64
                            .getUrlDecoder()
                            .decode(token.token.split(".")[1]),
                    )
                claims.contains("\"canSubscribe\":false") shouldBe true
                claims.contains("\"canPublishData\":false") shouldBe true
                claims.contains("microphone") shouldBe true
                // after the switch is off no token
                rig.asMember(client = client, member = w.board) { it.setProximityAudio(spaceId = id, active = false) }.getOrThrow()
                rig.asMember(client = client, member = w.a) { it.proximityToken(id) }.failure<ForbiddenException>()
            }
            val after = transaction { AuditLogEntryTable.selectAll().count() }
            // only the room-level actions (create, open, update) may write; the live switch and the tokens must not
            (after - before <= 4) shouldBe true
        }

        test("a failed re-activation tells the clients the function is off (no stale epoch, no reconnect loop against a deleted room)") {
            val rig = onRig()
            val w = fx.tableWorld(rig = rig, mapEnabled = true, tablesEnabled = false)
            encounterApp {
                val created = rig.asMember(client = client, member = w.board) { it.createSpace(inputOn()) }.getOrThrow()
                val id = created.id
                fx.spaceIds += Uuid.parse(id)
                rig.asMember(client = client, member = w.board) { it.openSpace(id) }.getOrThrow()
                rig.asMember(client = client, member = w.a) { it.enterSpace(spaceId = id, consent = null) }.getOrThrow()
                rig.asMember(client = client, member = w.a) { it.mapEnter(id) }.getOrThrow()
                val on = rig.asMember(client = client, member = w.board) { it.setProximityAudio(spaceId = id, active = true) }.getOrThrow()
                rig.liveKit.sentDataTo.clear()
                rig.liveKit.failCreateRoom = true
                rig
                    .asMember(
                        client = client,
                        member = w.board,
                    ) { it.setProximityAudio(spaceId = id, active = true) }
                    .failure<ConflictException>()
                rig.liveKit.failCreateRoom = false
                rig.asMember(client = client, member = w.a) { it.proximityState(id) }.getOrThrow().active shouldBe false
                val packets = rig.liveKit.sentDataTo.filter { it.topic == ENCOUNTER_PROXIMITY_TOPIC }
                packets.size shouldBe 1
                // V1.9.366: the packet carries the generation, newer than the one of the "on" it ends
                val off = encounterProximityPacket(fromParticipant = false, payload = packets[0].payload)!!
                off.copy(generation = 0) shouldBe EncounterProximityStateDto(active = false, epoch = on.epoch)
                (off.generation > on.generation) shouldBe true
            }
        }

        test("switching off announces FIRST, then deletes the room (so the clients can fade out); a guest-like member stays refused") {
            val rig = onRig()
            val w = fx.tableWorld(rig = rig, mapEnabled = true, tablesEnabled = false)
            encounterApp {
                val created = rig.asMember(client = client, member = w.board) { it.createSpace(inputOn()) }.getOrThrow()
                val id = created.id
                fx.spaceIds += Uuid.parse(id)
                rig.asMember(client = client, member = w.board) { it.openSpace(id) }.getOrThrow()
                rig.asMember(client = client, member = w.a) { it.enterSpace(spaceId = id, consent = null) }.getOrThrow()
                rig.asMember(client = client, member = w.a) { it.mapEnter(id) }.getOrThrow()
                rig.asMember(client = client, member = w.board) { it.setProximityAudio(spaceId = id, active = true) }.getOrThrow()
                rig.liveKit.events.clear()
                rig.liveKit.deletedRooms.clear()
                rig.asMember(client = client, member = w.board) { it.setProximityAudio(spaceId = id, active = false) }.getOrThrow()
                val order = rig.liveKit.events.toList()
                (order.indexOf("sendDataTo") in 0 until order.indexOf("deleteRoom")) shouldBe true
                rig
                    .asMember(
                        client = client,
                        member = w.a,
                    ) { it.setProximityAudio(spaceId = id, active = false) }
                    .failure<ForbiddenException>()
            }
        }
    })
