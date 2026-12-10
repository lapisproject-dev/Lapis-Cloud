package network.lapis.cloud.shared.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** V1.9.166 -- the three room templates of the grid map: size, free tiles, anchors and their connectivity. */
class EncounterMapTemplatesTest {
    private val mapLayouts = listOf(EncounterRoomLayout.HALL, EncounterRoomLayout.FOYER, EncounterRoomLayout.SMALL_GROUP)

    /** Every template the room can choose: each map layout with and without the tables flag (V1.9.359: the HALL with tables is the theatre). */
    private val allTemplates: List<Pair<String, EncounterMapTemplate>> =
        mapLayouts.flatMap { layout ->
            listOf(true, false).map { tables ->
                "$layout/tables=$tables" to
                    EncounterMapTemplates.of(layout = layout, tablesEnabled = tables)!!
            }
        }

    @Test
    fun theNaveHasNoMap_everyOtherLayoutHasOne() {
        assertNull(EncounterMapTemplates.of(layout = EncounterRoomLayout.NAVE, tablesEnabled = false))
        mapLayouts.forEach {
            assertNotNull(EncounterMapTemplates.of(layout = it, tablesEnabled = false))
            assertNotNull(EncounterMapTemplates.of(layout = it, tablesEnabled = true))
        }
        assertNull(EncounterMapTemplates.of(layout = EncounterRoomLayout.NAVE, tablesEnabled = true))
    }

    @Test
    fun everyTemplate_is12By8_andOffersAtLeast40FreeTiles() {
        assertEquals(12, ENCOUNTER_MAP_COLUMNS)
        assertEquals(8, ENCOUNTER_MAP_ROWS)
        mapLayouts.forEach { layout ->
            val t = EncounterMapTemplates.of(layout = layout, tablesEnabled = false)!!
            assertEquals(layout, t.layout)
            val counted =
                (0 until ENCOUNTER_MAP_ROWS).sumOf { y ->
                    (0 until ENCOUNTER_MAP_COLUMNS).count { x -> t.walkable(x = x, y = y) }
                }
            assertEquals(counted, t.freeTiles(), "$layout")
            assertTrue(t.freeTiles() >= ENCOUNTER_MAP_MIN_FREE_TILES, "$layout has ${t.freeTiles()} free tiles")
        }
    }

    @Test
    fun outsideTheGrid_isAWall() {
        val t = EncounterMapTemplates.of(layout = EncounterRoomLayout.HALL, tablesEnabled = false)!!
        assertEquals(EncounterMapCell.WALL, t.cell(x = -1, y = 0))
        assertEquals(EncounterMapCell.WALL, t.cell(x = 0, y = 8))
        assertFalse(t.walkable(x = 12, y = 3))
        assertNull(t.neighbor(index = 0, dir = EncounterMapFacing.NORTH))
        assertNull(t.neighbor(index = 0, dir = EncounterMapFacing.WEST))
        assertEquals(1, t.neighbor(index = 0, dir = EncounterMapFacing.EAST))
        assertEquals(12, t.neighbor(index = 0, dir = EncounterMapFacing.SOUTH))
    }

    @Test
    fun allThreeAnchors_areWalkable_andReachableFromTheEntrance() {
        mapLayouts.forEach { layout ->
            val t = EncounterMapTemplates.of(layout = layout, tablesEnabled = false)!!
            assertEquals(EncounterMapAnchor.entries.toSet(), t.anchors.keys)
            val entrance = t.anchors.getValue(EncounterMapAnchor.ENTRANCE)
            EncounterMapAnchor.entries.forEach { anchor ->
                val tile = t.anchors.getValue(anchor)
                assertTrue(t.walkable(tile), "$layout $anchor must be walkable")
                assertNotNull(
                    encounterMapPath(t = t, occupied = emptySet(), from = entrance, to = tile, maxSteps = 40),
                    "$layout $anchor must be reachable",
                )
            }
        }
    }

    @Test
    fun everyFreeTile_isReachableFromTheEntrance() {
        mapLayouts.forEach { layout ->
            val t = EncounterMapTemplates.of(layout = layout, tablesEnabled = false)!!
            val entrance = t.anchors.getValue(EncounterMapAnchor.ENTRANCE)
            for (y in 0 until ENCOUNTER_MAP_ROWS) {
                for (x in 0 until ENCOUNTER_MAP_COLUMNS) {
                    if (!t.walkable(x = x, y = y)) continue
                    assertNotNull(
                        encounterMapPath(
                            t = t,
                            occupied = emptySet(),
                            from = entrance,
                            to = encounterMapIndex(x = x, y = y),
                            maxSteps = 60,
                        ),
                        "$layout ($x,$y)",
                    )
                }
            }
        }
    }

    @Test
    fun theTemplateRowsMustBe12By8() {
        val error =
            runCatching {
                EncounterMapTemplate(layout = EncounterRoomLayout.HALL, theatre = false, rows = listOf("##"), anchors = emptyMap())
            }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
    }

    // ── V1.9.359: the theatre template and the jump-target tables ────────────

    @Test
    fun everyTemplateWithOrWithoutTables_hasEnoughRoom_andEveryTargetIsReachable() {
        allTemplates.forEach { (name, t) ->
            assertTrue(t.freeTiles() >= ENCOUNTER_MAP_MIN_FREE_TILES, "$name has ${t.freeTiles()} free tiles")
            assertTrue(t.freeTiles() >= ENCOUNTER_MAP_MAX_WALKERS, name)
            val entrance = t.anchors.getValue(EncounterMapAnchor.ENTRANCE)
            // the entrance is on the edge of the map
            val x = entrance % ENCOUNTER_MAP_COLUMNS
            val y = entrance / ENCOUNTER_MAP_COLUMNS
            assertTrue(x == 0 || y == 0 || x == ENCOUNTER_MAP_COLUMNS - 1 || y == ENCOUNTER_MAP_ROWS - 1, "$name entrance on the edge")
            val targets = t.anchors.values + t.tableAnchors
            // walkable and pairwise distinct
            targets.forEach { assertTrue(t.walkable(it), "$name target $it walkable") }
            assertEquals(targets.size, targets.toSet().size, "$name: anchors and table anchors are pairwise distinct")
            targets.forEach {
                assertNotNull(
                    encounterMapPath(t = t, occupied = emptySet(), from = entrance, to = it, maxSteps = 60),
                    "$name target $it reachable",
                )
            }
        }
    }

    @Test
    fun theTableKindsAndCounts_followTheTemplate() {
        fun of(
            layout: EncounterRoomLayout,
            tables: Boolean,
        ) = EncounterMapTemplates.of(layout = layout, tablesEnabled = tables)!!
        assertEquals(EncounterMapTableKind.NONE, of(EncounterRoomLayout.HALL, false).tableKind)
        assertEquals(0, of(EncounterRoomLayout.HALL, false).tableAnchors.size)
        assertEquals(EncounterMapTableKind.STANDING, of(EncounterRoomLayout.HALL, true).tableKind)
        assertEquals(4, of(EncounterRoomLayout.HALL, true).tableAnchors.size)
        assertTrue(of(EncounterRoomLayout.HALL, true).theatre)
        assertFalse(of(EncounterRoomLayout.HALL, false).theatre)
        // the foyer and the small group ignore the flag
        listOf(true, false).forEach { tables ->
            assertEquals(EncounterMapTableKind.STANDING, of(EncounterRoomLayout.FOYER, tables).tableKind)
            assertEquals(4, of(EncounterRoomLayout.FOYER, tables).tableAnchors.size)
            assertEquals(EncounterMapTableKind.LONG, of(EncounterRoomLayout.SMALL_GROUP, tables).tableKind)
            assertEquals(2, of(EncounterRoomLayout.SMALL_GROUP, tables).tableAnchors.size)
        }
        assertEquals(EncounterRoomLayout.HALL, of(EncounterRoomLayout.HALL, true).layout)
    }

    @Test
    fun theLabelTileOfATable_isAnObject_nextToItsAnchor() {
        allTemplates.forEach { (name, t) ->
            assertEquals(t.tableAnchors.size, t.tableLabelTiles.size, name)
            t.tableAnchors.indices.forEach { i ->
                val label = t.tableLabelTiles[i]
                assertEquals(
                    EncounterMapCell.OBJECT,
                    t.cell(x = label % ENCOUNTER_MAP_COLUMNS, y = label / ENCOUNTER_MAP_COLUMNS),
                    "$name $i",
                )
                val neighbours = EncounterMapFacing.entries.mapNotNull { t.neighbor(index = t.tableAnchors[i], dir = it) }
                assertTrue(label in neighbours, "$name: the letter of table $i sits next to its anchor")
            }
        }
    }

    @Test
    fun theTheatreRows_arePinnedLiterally() {
        val t = EncounterMapTemplates.of(layout = EncounterRoomLayout.HALL, tablesEnabled = true)!!
        val rows =
            (0 until ENCOUNTER_MAP_ROWS).map { y ->
                (0 until ENCOUNTER_MAP_COLUMNS)
                    .map { x ->
                        when (t.cell(x = x, y = y)) {
                            EncounterMapCell.WALL -> '#'
                            EncounterMapCell.OBJECT -> 'o'
                            EncounterMapCell.FLOOR -> '.'
                        }
                    }.joinToString("")
            }
        assertEquals(
            listOf(
                "############",
                "#oooooooooo#",
                "#..........#",
                "#.oo....oo.#",
                "#.o......o.#",
                "#.oo....oo.#",
                "#..........#",
                "####....####",
            ),
            rows,
        )
        assertEquals(44, t.freeTiles())
        assertEquals(encounterMapIndex(x = 5, y = 7), t.anchors.getValue(EncounterMapAnchor.ENTRANCE))
        assertEquals(encounterMapIndex(x = 5, y = 2), t.anchors.getValue(EncounterMapAnchor.PULPIT))
        assertEquals(encounterMapIndex(x = 5, y = 4), t.anchors.getValue(EncounterMapAnchor.CENTER))
        assertEquals(
            listOf(
                encounterMapIndex(x = 3, y = 2),
                encounterMapIndex(x = 8, y = 2),
                encounterMapIndex(x = 3, y = 6),
                encounterMapIndex(x = 8, y = 6),
            ),
            t.tableAnchors,
        )
    }

    @Test
    fun theEnumOrderIsPinned_andTheLettersAreFixedLiterals() {
        assertEquals(listOf("NONE", "STANDING", "LONG"), EncounterMapTableKind.entries.map { it.name })
        assertEquals(listOf("ENTRANCE", "PULPIT", "CENTER"), EncounterMapAnchor.entries.map { it.name })
        assertEquals(listOf("MOVED", "BLOCKED", "THROTTLED"), EncounterMapMove.entries.map { it.name })
        assertEquals("A", tableLetter(0))
        assertEquals("D", tableLetter(3))
        assertEquals("H", tableLetter(ENCOUNTER_MAP_TABLES_MAX - 1))
    }

    @Test
    fun nearestFree_isNullWhenEveryWalkableTileIsTaken() {
        val t = EncounterMapTemplates.of(layout = EncounterRoomLayout.HALL, tablesEnabled = true)!!
        val all =
            (0 until ENCOUNTER_MAP_ROWS * ENCOUNTER_MAP_COLUMNS).filter { t.walkable(it) }.toSet()
        assertNull(encounterMapNearestFree(t = t, occupied = all, from = t.tableAnchors.first()))
        // and a tile that is free is found, the anchor itself first
        assertEquals(t.tableAnchors.first(), encounterMapNearestFree(t = t, occupied = emptySet(), from = t.tableAnchors.first()))
        assertTrue(
            encounterMapNearestFree(t = t, occupied = setOf(t.tableAnchors.first()), from = t.tableAnchors.first()) !=
                t.tableAnchors.first(),
        )
    }

    @Test
    fun aTemplate_withInconsistentTableLists_isRejected() {
        val rows = List(ENCOUNTER_MAP_ROWS) { y -> if (y == 0 || y == ENCOUNTER_MAP_ROWS - 1) "############" else "#..........#" }
        val anchors = mapOf(EncounterMapAnchor.ENTRANCE to 13, EncounterMapAnchor.PULPIT to 14, EncounterMapAnchor.CENTER to 15)
        // a table kind without tables
        assertTrue(
            runCatching {
                EncounterMapTemplate(
                    layout = EncounterRoomLayout.HALL,
                    theatre = false,
                    rows = rows,
                    anchors = anchors,
                    tableKind = EncounterMapTableKind.STANDING,
                )
            }.exceptionOrNull() is IllegalArgumentException,
        )
        // an anchor that is not floor (index 0 is a wall)
        assertTrue(
            runCatching {
                EncounterMapTemplate(
                    layout = EncounterRoomLayout.HALL,
                    theatre = false,
                    rows = rows,
                    anchors = anchors,
                    tableKind = EncounterMapTableKind.STANDING,
                    tableAnchors = listOf(0),
                    tableLabelTiles = listOf(0),
                )
            }.exceptionOrNull() is IllegalArgumentException,
        )
    }
}
