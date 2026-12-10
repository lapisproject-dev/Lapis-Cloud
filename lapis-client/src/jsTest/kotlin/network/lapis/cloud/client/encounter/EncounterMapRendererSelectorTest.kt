package network.lapis.cloud.client.encounter

import network.lapis.cloud.shared.domain.EncounterProfile
import kotlin.test.Test
import kotlin.test.assertEquals

/** V1.9.360 -- the choice between the canvas and the DOM board: the full truth table, and that WebGL is probed last (and only when it matters). */
class EncounterMapRendererSelectorTest {
    private val all = listOf(false, true)

    @Test
    fun theFullTruthTable_canvasOnlyWhenEveryConditionHolds() {
        var cases = 0
        for (profile in EncounterProfile.entries) {
            for (mapEnabled in all) {
                for (reduced in all) {
                    for (forced in all) {
                        for (choice in EncounterMapRenderingChoice.entries) {
                            for (failed in all) {
                                for (webGl in all) {
                                    val inputs = EncounterMapRendererInputs(profile, mapEnabled, reduced, forced, choice, failed)
                                    val expected =
                                        if (profile == EncounterProfile.ASSEMBLY &&
                                            mapEnabled &&
                                            !reduced &&
                                            !forced &&
                                            choice == EncounterMapRenderingChoice.GRAPHIC &&
                                            !failed &&
                                            webGl
                                        ) {
                                            EncounterMapRendering.CANVAS
                                        } else {
                                            EncounterMapRendering.DOM
                                        }
                                    assertEquals(expected, EncounterMapRendererSelector.select(inputs) { webGl }, "$inputs webGl=$webGl")
                                    cases++
                                }
                            }
                        }
                    }
                }
            }
        }
        assertEquals(2 * 2 * 2 * 2 * 2 * 2 * 2, cases)
    }

    @Test
    fun webGlIsProbedOnlyWhenEveryOtherConditionAlreadySaysCanvas() {
        var probes = 0
        val probe = {
            probes++
            true
        }
        val good = EncounterMapRendererInputs(EncounterProfile.ASSEMBLY, true, false, false, EncounterMapRenderingChoice.GRAPHIC, false)
        listOf(
            good.copy(profile = EncounterProfile.CHURCH_SERVICE),
            good.copy(mapEnabled = false),
            good.copy(prefersReducedMotion = true),
            good.copy(forcedColors = true),
            good.copy(choice = EncounterMapRenderingChoice.SIMPLE),
            good.copy(canvasFailedInRoom = true),
        ).forEach { EncounterMapRendererSelector.select(it, probe) }
        assertEquals(0, probes, "no probe (no WebGL context) when the canvas is ruled out anyway")
        assertEquals(EncounterMapRendering.CANVAS, EncounterMapRendererSelector.select(good, probe))
        assertEquals(1, probes)
    }
}
