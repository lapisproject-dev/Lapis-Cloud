package network.lapis.cloud.server.encounter

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import network.lapis.cloud.shared.domain.EncounterMapAnchor
import network.lapis.cloud.shared.domain.EncounterMapMove
import network.lapis.cloud.shared.domain.EncounterMapSelfDto
import network.lapis.cloud.shared.domain.EncounterMapTemplates
import network.lapis.cloud.shared.domain.EncounterRoomLayout
import network.lapis.cloud.shared.domain.encounterMapIndex
import kotlin.uuid.Uuid

/**
 * Welle V1.9.359 -- the jump to a table in the in-memory state: the template per layout and tables flag, the shared lock with the anchor jumps,
 * the error order (not on the map BEFORE no such table) and the fall-back to the nearest free tile.
 */
class EncounterMapTableJumpStateTest :
    FunSpec({
        class Rig(
            val layout: EncounterRoomLayout,
            val tablesEnabled: Boolean,
        ) {
            var ms: Long = 0
            val state = EncounterMapState(monoMs = { ms }, epoch = "00ff00ff")
            val space: Uuid = Uuid.random()
            val room: Uuid = Uuid.random()
            val template = EncounterMapTemplates.of(layout = layout, tablesEnabled = tablesEnabled)!!

            fun enter(member: Uuid) {
                state.enter(
                    spaceId = space,
                    sessionRoomId = room,
                    livekitRoom = "lk-room",
                    layout = layout,
                    tablesEnabled = tablesEnabled,
                    memberId = member,
                    initials = "AB",
                )
            }

            fun jump(
                member: Uuid,
                table: Int,
            ): EncounterMapState.SpotJumpOutcome = state.teleportToSpot(spaceId = space, memberId = member, spot = table)

            fun self(member: Uuid): EncounterMapSelfDto = state.snapshot(sessionRoomId = room, memberId = member).self
        }

        fun tileOf(self: EncounterMapSelfDto) = encounterMapIndex(x = self.x, y = self.y)

        fun EncounterMapState.SpotJumpOutcome.done(): EncounterMapSelfDto =
            shouldBeInstanceOf<EncounterMapState.SpotJumpOutcome.Done>().self

        listOf(
            Triple(EncounterRoomLayout.HALL, true, "the theatre hall"),
            Triple(EncounterRoomLayout.FOYER, false, "the foyer"),
            Triple(EncounterRoomLayout.SMALL_GROUP, false, "the small group"),
        ).forEach { (layout, tables, name) ->
            test("$name: every table can be jumped to and lands on its anchor") {
                val rig = Rig(layout, tables)
                val a = Uuid.random()
                rig.enter(a)
                rig.template.tableAnchors.indices.forEach { index ->
                    rig.ms += 1_000
                    val self = rig.jump(a, index).done()
                    self.move shouldBe EncounterMapMove.MOVED
                    tileOf(self) shouldBe rig.template.tableAnchors[index]
                }
            }
        }

        test("the session of a room with tables uses the theatre template: the map without tables has no tables at all") {
            val theatre = Rig(EncounterRoomLayout.HALL, true)
            val plain = Rig(EncounterRoomLayout.HALL, false)
            val a = Uuid.random()
            theatre.enter(a)
            plain.enter(a)
            theatre.jump(a, 0).shouldBeInstanceOf<EncounterMapState.SpotJumpOutcome.Done>()
            plain.jump(a, 0) shouldBe EncounterMapState.SpotJumpOutcome.NoSuchSpot
        }

        test("an occupied table falls back to the nearest free tile around it") {
            val rig = Rig(EncounterRoomLayout.FOYER, false)
            val a = Uuid.random()
            val b = Uuid.random()
            rig.enter(a)
            rig.enter(b)
            tileOf(rig.jump(a, 0).done()) shouldBe rig.template.tableAnchors[0]
            val second = rig.jump(b, 0).done()
            second.move shouldBe EncounterMapMove.MOVED
            (tileOf(second) == rig.template.tableAnchors[0]) shouldBe false
            rig.template.walkable(tileOf(second)) shouldBe true
        }

        test("anchors and tables share ONE lock: an anchor jump then a table jump within a second is throttled, and the other way round") {
            val rig = Rig(EncounterRoomLayout.HALL, true)
            val a = Uuid.random()
            rig.enter(a)
            rig.state.teleport(spaceId = rig.space, memberId = a, anchor = EncounterMapAnchor.CENTER)
            rig.ms += 999
            rig.jump(a, 0).done().move shouldBe EncounterMapMove.THROTTLED
            rig.ms += 1
            rig.jump(a, 0).done().move shouldBe EncounterMapMove.MOVED
            // and the table jump locks the anchor jump
            rig.ms += 500
            rig.state
                .teleport(spaceId = rig.space, memberId = a, anchor = EncounterMapAnchor.ENTRANCE)
                .shouldBeInstanceOf<EncounterMapState.MoveOutcome.Done>()
                .self.move shouldBe EncounterMapMove.THROTTLED
            rig.ms += 500
            rig.state
                .teleport(spaceId = rig.space, memberId = a, anchor = EncounterMapAnchor.ENTRANCE)
                .shouldBeInstanceOf<EncounterMapState.MoveOutcome.Done>()
                .self.move shouldBe EncounterMapMove.MOVED
        }

        test("a jump onto the own tile costs no cooldown") {
            val rig = Rig(EncounterRoomLayout.HALL, true)
            val a = Uuid.random()
            rig.enter(a)
            rig.jump(a, 1).done().move shouldBe EncounterMapMove.MOVED
            rig.ms += 5_000
            rig.jump(a, 1).done().move shouldBe EncounterMapMove.MOVED // same tile, no stamp
            rig.jump(a, 2).done().move shouldBe EncounterMapMove.MOVED // not throttled
        }

        test(
            "an index the template does not have is NoSuchSpot: negative, one past the end, 8, a huge one, and any index on a map without tables",
        ) {
            val rig = Rig(EncounterRoomLayout.HALL, true)
            val a = Uuid.random()
            rig.enter(a)
            listOf(-1, 4, 8, Int.MAX_VALUE, Int.MIN_VALUE).forEach {
                rig.jump(a, it) shouldBe EncounterMapState.SpotJumpOutcome.NoSuchSpot
            }
            val plain = Rig(EncounterRoomLayout.HALL, false)
            plain.enter(a)
            listOf(0, 1, 3).forEach { plain.jump(a, it) shouldBe EncounterMapState.SpotJumpOutcome.NoSuchSpot }
            // the failed index did not stamp the lock
            rig.jump(a, 0).done().move shouldBe EncounterMapMove.MOVED
        }

        test("somebody who is not on the map learns nothing about the template: NotOnMap comes BEFORE NoSuchSpot") {
            val rig = Rig(EncounterRoomLayout.HALL, true)
            val stranger = Uuid.random()
            val walker = Uuid.random()
            // no session at all
            rig.jump(stranger, 0) shouldBe EncounterMapState.SpotJumpOutcome.NotOnMap
            rig.jump(stranger, 99) shouldBe EncounterMapState.SpotJumpOutcome.NotOnMap
            // a session exists, but the stranger is not on its map
            rig.enter(walker)
            rig.jump(stranger, 0) shouldBe EncounterMapState.SpotJumpOutcome.NotOnMap
            rig.jump(stranger, 99) shouldBe EncounterMapState.SpotJumpOutcome.NotOnMap
        }

        test("a person who left the map can no longer jump") {
            val rig = Rig(EncounterRoomLayout.HALL, true)
            val a = Uuid.random()
            rig.enter(a)
            rig.state.leave(sessionRoomId = rig.room, memberId = a)
            rig.jump(a, 0) shouldBe EncounterMapState.SpotJumpOutcome.NotOnMap
        }
    })
