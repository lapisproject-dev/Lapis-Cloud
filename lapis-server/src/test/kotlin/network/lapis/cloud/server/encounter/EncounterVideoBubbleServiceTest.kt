package network.lapis.cloud.server.encounter

import com.nimbusds.jwt.SignedJWT
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.shared.domain.EncounterProfile
import network.lapis.cloud.shared.domain.EncounterSpaceInput
import network.lapis.cloud.shared.rpc.BadRequestException
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.ForbiddenException
import kotlin.uuid.Uuid

/** V1.9.365 -- the instance switch, the room option, the camera in the table token and the moderation lock (H2). */
class EncounterVideoBubbleServiceTest :
    FunSpec({
        val fx = EncounterFixtures()

        beforeSpec { DatabaseConfig.connect() }
        afterSpec { fx.cleanUp() }

        fun sources(jwt: String): List<*> = SignedJWT.parse(jwt).jwtClaimsSet.getJSONObjectClaim("video")["canPublishSources"] as List<*>

        fun input(
            video: Boolean?,
            limit: Int? = 20,
        ) = EncounterSpaceInput(
            title = "Versammlung",
            profile = EncounterProfile.ASSEMBLY,
            tables =
                network.lapis.cloud.shared.domain
                    .EncounterTablesConfig(enabled = true, count = 3, seats = 2),
            maxParticipants = limit,
            videoBubblesEnabled = video,
        )

        test("with the instance switch OFF a table token never carries the camera, even if the room option is stored") {
            val w = fx.tableWorld(rig = EncounterRig(videoConfig = EncounterVideoBubbleConfig(enabled = false)), videoBubblesEnabled = true)
            encounterApp {
                openAndEnter(w = w, w.steward, w.a)
                val dto =
                    w.rig
                        .asMember(
                            client = client,
                            member = w.a,
                        ) { it.joinTable(spaceId = w.spaceId, table = 0, seat = 0) }
                        .getOrThrow()
                dto.canPublishCamera shouldBe false
                sources(dto.join.token) shouldBe listOf("microphone")
            }
        }

        test("with the switch ON and the option ON an active member gets the camera right, a quiet table does not") {
            val w = fx.tableWorld(rig = EncounterRig(videoConfig = EncounterVideoBubbleConfig(enabled = true)), videoBubblesEnabled = true)
            encounterApp {
                openAndEnter(w = w, w.steward, w.a)
                val dto =
                    w.rig
                        .asMember(
                            client = client,
                            member = w.a,
                        ) { it.joinTable(spaceId = w.spaceId, table = 0, seat = 0) }
                        .getOrThrow()
                dto.canPublishCamera shouldBe true
                sources(dto.join.token) shouldBe listOf("microphone", "camera")
                w.rig
                    .asMember(
                        client = client,
                        member = w.steward,
                    ) { it.quietTable(spaceId = w.spaceId, table = 0, quiet = true) }
                    .getOrThrow()
                val quiet = w.rig.asMember(client = client, member = w.a) { it.tableToken(w.spaceId).token }.getOrThrow()!!
                quiet.canPublishCamera shouldBe false
                sources(quiet.join.token) shouldBe listOf("microphone")
            }
        }

        test("with the switch ON but the room option OFF nobody gets a camera") {
            val w = fx.tableWorld(rig = EncounterRig(videoConfig = EncounterVideoBubbleConfig(enabled = true)), videoBubblesEnabled = false)
            encounterApp {
                openAndEnter(w = w, w.steward, w.a)
                val dto =
                    w.rig
                        .asMember(
                            client = client,
                            member = w.a,
                        ) { it.joinTable(spaceId = w.spaceId, table = 0, seat = 0) }
                        .getOrThrow()
                dto.canPublishCamera shouldBe false
            }
        }

        test("lockVideoBubbles switches the option off, rotates the table, is idempotent and is refused for a plain member") {
            val rig = EncounterRig(videoConfig = EncounterVideoBubbleConfig(enabled = true))
            val w = fx.tableWorld(rig = rig, videoBubblesEnabled = true)
            encounterApp {
                openAndEnter(w = w, w.steward, w.a)
                val seated =
                    rig
                        .asMember(
                            client = client,
                            member = w.a,
                        ) { it.joinTable(spaceId = w.spaceId, table = 0, seat = 0) }
                        .getOrThrow()
                rig.asMember(client = client, member = w.a) { it.lockVideoBubbles(w.spaceId) }.failure<ForbiddenException>()
                val locked = rig.asMember(client = client, member = w.steward) { it.lockVideoBubbles(w.spaceId) }.getOrThrow()
                locked.videoBubblesEnabled shouldBe false
                rig.liveKit.deletedRooms.contains(seated.join.livekitRoomName) shouldBe true
                val again = rig.asMember(client = client, member = w.a) { it.tableToken(w.spaceId).token }.getOrThrow()!!
                again.canPublishCamera shouldBe false
                rig
                    .asMember(
                        client = client,
                        member = w.steward,
                    ) { it.lockVideoBubbles(w.spaceId) }
                    .getOrThrow()
                    .videoBubblesEnabled shouldBe
                    false
            }
        }

        fun TableWorld.config(
            video: Boolean?,
            tablesEnabled: Boolean = true,
            limit: Int? = 20,
        ) = EncounterSpaceInput(
            title = "Versammlung",
            profile = EncounterProfile.ASSEMBLY,
            tables =
                network.lapis.cloud.shared.domain
                    .EncounterTablesConfig(enabled = tablesEnabled, count = 3, seats = 2),
            maxParticipants = limit,
            videoBubblesEnabled = video,
        )

        test("updateSpace ON to OFF ends every camera: the table that held a camera grant is rotated and the token loses the right") {
            val rig = EncounterRig(videoConfig = EncounterVideoBubbleConfig(enabled = true))
            val w = fx.tableWorld(rig = rig, videoBubblesEnabled = true)
            encounterApp {
                openAndEnter(w = w, w.steward, w.a)
                val seated =
                    rig
                        .asMember(
                            client = client,
                            member = w.a,
                        ) { it.joinTable(spaceId = w.spaceId, table = 0, seat = 0) }
                        .getOrThrow()
                seated.canPublishCamera shouldBe true
                val off =
                    rig
                        .asMember(client = client, member = w.board) {
                            it.updateSpace(spaceId = w.spaceId, input = w.config(video = false))
                        }.getOrThrow()
                off.videoBubblesEnabled shouldBe false
                rig.liveKit.deletedRooms.contains(seated.join.livekitRoomName) shouldBe true
                val again = rig.asMember(client = client, member = w.a) { it.tableToken(w.spaceId).token }.getOrThrow()!!
                again.canPublishCamera shouldBe false
            }
        }

        test("updateSpace silently resets a stored ON when the tables go away, but refuses a SENT ON that no longer fits") {
            val rig = EncounterRig(videoConfig = EncounterVideoBubbleConfig(enabled = true))
            val w = fx.tableWorld(rig = rig, videoBubblesEnabled = true)
            encounterApp {
                rig
                    .asMember(client = client, member = w.board) {
                        it.updateSpace(spaceId = w.spaceId, input = w.config(video = true, tablesEnabled = false))
                    }.failure<BadRequestException>()
                val reset =
                    rig
                        .asMember(client = client, member = w.board) {
                            it.updateSpace(spaceId = w.spaceId, input = w.config(video = null, tablesEnabled = false))
                        }.getOrThrow()
                reset.videoBubblesEnabled shouldBe false
            }
        }

        test("updateSpace with the option ON and no participant limit is a BadRequest") {
            val rig = EncounterRig(videoConfig = EncounterVideoBubbleConfig(enabled = true))
            val w = fx.tableWorld(rig = rig, videoBubblesEnabled = true)
            encounterApp {
                rig
                    .asMember(
                        client = client,
                        member = w.board,
                    ) { it.updateSpace(spaceId = w.spaceId, input = w.config(video = true, limit = null)) }
                    .failure<BadRequestException>()
                rig
                    .asMember(
                        client = client,
                        member = w.board,
                    ) { it.updateSpace(spaceId = w.spaceId, input = w.config(video = null, limit = null)) }
                    .failure<BadRequestException>()
            }
        }

        test("only an ACTIVE member can ever get the camera: guests, friends, donors and every other status are excluded") {
            network.lapis.cloud.shared.domain.MemberStatusSets.ENCOUNTER_TABLE_CAMERA_PUBLISHER shouldBe
                setOf(network.lapis.cloud.shared.domain.MemberStatus.ACTIVE)
        }

        test("validation: ON needs the assembly profile, tables and a limit of at most 25, only while the room is closed") {
            val rig = EncounterRig(videoConfig = EncounterVideoBubbleConfig(enabled = true))
            val board = fx.createMember(role = network.lapis.cloud.shared.domain.AccountRole.BOARD)
            encounterApp {
                rig.asMember(client = client, member = board) { it.createSpace(input(true, limit = 26)) }.failure<BadRequestException>()
                rig.asMember(client = client, member = board) { it.createSpace(input(true, limit = null)) }.failure<BadRequestException>()
                rig
                    .asMember(client = client, member = board) {
                        it.createSpace(
                            input(true).copy(
                                tables =
                                    network.lapis.cloud.shared.domain
                                        .EncounterTablesConfig(enabled = false),
                            ),
                        )
                    }.failure<BadRequestException>()
                rig
                    .asMember(
                        client = client,
                        member = board,
                    ) { it.createSpace(input(true).copy(profile = EncounterProfile.CHURCH_SERVICE)) }
                    .failure<BadRequestException>()
                val ok = rig.asMember(client = client, member = board) { it.createSpace(input(true)) }.getOrThrow()
                fx.spaceIds += Uuid.parse(ok.id)
                ok.videoBubblesEnabled shouldBe true
                ok.videoBubblesOffered shouldBe true
                rig
                    .asMember(client = client, member = board) { it.updateSpace(spaceId = ok.id, input = input(true, limit = 40)) }
                    .failure<BadRequestException>()
                val off = rig.asMember(client = client, member = board) { it.createSpace(input(false)) }.getOrThrow()
                fx.spaceIds += Uuid.parse(off.id)
                rig.asMember(client = client, member = board) { it.openSpace(off.id) }.getOrThrow()
                rig
                    .asMember(
                        client = client,
                        member = board,
                    ) { it.updateSpace(spaceId = off.id, input = input(true)) }
                    .failure<ConflictException>()
            }
        }
    })
