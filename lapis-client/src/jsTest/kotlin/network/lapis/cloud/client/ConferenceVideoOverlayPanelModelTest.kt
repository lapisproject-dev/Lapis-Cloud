package network.lapis.cloud.client

import network.lapis.cloud.shared.domain.VideoOverlayItemDto
import network.lapis.cloud.shared.domain.VideoOverlayKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The pure part of the "Einblendungen" panel: words, resolution against the library, reset and undo. */
class ConferenceVideoOverlayPanelModelTest {
    private val logoId = "11111111-1111-4111-8111-111111111111"
    private val frameId = "22222222-2222-4222-8222-222222222222"
    private val logo = VideoOverlayItemDto(logoId, VideoOverlayKind.LOGO, "PdV-Logo", 600, 300, "/api/video-overlays/${"A".repeat(43)}")
    private val frame = VideoOverlayItemDto(frameId, VideoOverlayKind.FRAME, "Gold", 1920, 1080, "/api/video-overlays/${"B".repeat(43)}")

    @Test
    fun labels_areTheShortSpecWords() {
        assertEquals(listOf("Klein", "Mittel", "Groß"), OverlaySize.entries.map { overlaySizeLabel(it) })
        assertEquals(listOf("100 %", "70 %", "40 %"), OverlayOpacity.entries.map { overlayOpacityLabel(it) })
    }

    @Test
    fun summary_hasAProtectedSpaceBeforeThePercentSign() {
        val summary = overlayCornerSummary(CornerSlot(size = OverlaySize.MEDIUM, opacity = OverlayOpacity.STRONG))
        assertEquals("Mittel · 70\u00A0%", summary)
        assertFalse(summary.contains(" %"))
    }

    @Test
    fun tileAriaLabel_readsInTheOrderOfTheText_andNeverContainsAProtectedSpace() {
        val slot = CornerSlot(OverlayContent.Library(logoId), OverlaySize.MEDIUM, OverlayOpacity.STRONG)
        val label = overlayTileAriaLabel(OverlayCorner.TOP_LEFT, "PdV-Logo", slot)
        assertEquals("Oben links: PdV-Logo, Mittel · 70 %", label)
        assertFalse(label.contains("\u00A0"))
        assertEquals("Unten rechts: Leer", overlayTileAriaLabel(OverlayCorner.BOTTOM_RIGHT, "Leer", null))
    }

    @Test
    fun display_ofAnExistingLogoAndFrame() {
        val settings =
            VideoOverlaySettings(
                enabled = true,
                corners = mapOf(OverlayCorner.TOP_LEFT to CornerSlot(OverlayContent.Library(logoId))),
                frame = FrameSlot(frameId),
            )
        val display = resolveOverlayDisplay(settings, listOf(logo, frame), OverlayCorner.TOP_LEFT, libraryLoaded = true)
        assertEquals(OverlayDisplayState(logoId, false, frameId, false), display)
    }

    @Test
    fun display_ofADeletedElement_isEmptyAndStale_butOnlyOnceTheLibraryIsLoaded() {
        val settings =
            VideoOverlaySettings(
                corners = mapOf(OverlayCorner.TOP_LEFT to CornerSlot(OverlayContent.Library(logoId))),
                frame = FrameSlot(frameId),
            )
        assertEquals(
            OverlayDisplayState(OVERLAY_KEY_EMPTY, true, OVERLAY_KEY_NO_FRAME, true),
            resolveOverlayDisplay(settings, emptyList(), OverlayCorner.TOP_LEFT, libraryLoaded = true),
        )
        assertEquals(
            OverlayDisplayState(OVERLAY_KEY_EMPTY, false, OVERLAY_KEY_NO_FRAME, false),
            resolveOverlayDisplay(settings, emptyList(), OverlayCorner.TOP_LEFT, libraryLoaded = false),
            "unknown is not stale",
        )
    }

    @Test
    fun display_aLogoIdPointingAtAFrame_isNotALogo() {
        val settings = VideoOverlaySettings(corners = mapOf(OverlayCorner.TOP_LEFT to CornerSlot(OverlayContent.Library(frameId))))
        val display = resolveOverlayDisplay(settings, listOf(frame), OverlayCorner.TOP_LEFT, libraryLoaded = true)
        assertEquals(OVERLAY_KEY_EMPTY, display.contentKey)
        assertTrue(display.staleLogo)
    }

    @Test
    fun contentName_isTextOnly_andCapped() {
        assertEquals("Leer", overlayContentName(OVERLAY_KEY_EMPTY, emptyList()))
        assertEquals("Ihr Name", overlayContentName(OVERLAY_KEY_NAME, emptyList()))
        assertEquals("PdV-Logo", overlayContentName(logoId, listOf(logo)))
        assertEquals("Leer", overlayContentName("22222222-0000-4000-8000-000000000000", listOf(logo)))
        assertEquals(OVERLAY_NAME_MAX_CHARS, overlayDisplayName("x".repeat(500)).length)
    }

    @Test
    fun isOverlayDefault_toleratesSpelledOutDefaultSlots() {
        assertTrue(VideoOverlaySettings().isOverlayDefault())
        assertTrue(VideoOverlaySettings(corners = mapOf(OverlayCorner.TOP_LEFT to CornerSlot())).isOverlayDefault())
        assertFalse(VideoOverlaySettings(enabled = true).isOverlayDefault())
        assertFalse(VideoOverlaySettings(frame = FrameSlot(frameId)).isOverlayDefault())
        assertFalse(
            VideoOverlaySettings(corners = mapOf(OverlayCorner.TOP_LEFT to CornerSlot(size = OverlaySize.LARGE))).isOverlayDefault(),
        )
    }

    private val configured =
        VideoOverlaySettings(
            enabled = true,
            corners = mapOf(OverlayCorner.BOTTOM_LEFT to CornerSlot(OverlayContent.OwnName, OverlaySize.LARGE, OverlayOpacity.LIGHT)),
            frame = FrameSlot(frameId, OverlayOpacity.STRONG),
        )

    @Test
    fun reset_returnsTheDefault_andRemembersTheWholeSnapshot() {
        val undo = OverlayResetUndo()
        assertFalse(undo.canUndo())
        val (next, result) = undo.reset(configured)
        assertEquals(VideoOverlaySettings(), next)
        assertEquals(OverlayResetUndo.Result.Reset(wasEnabled = true), result)
        assertTrue(undo.canUndo())
        assertEquals(configured, undo.undo())
        assertFalse(undo.canUndo())
        assertNull(undo.undo(), "undo works once")
    }

    @Test
    fun reset_ofAnOffButConfiguredState_reportsThatTheSwitchWasOff() {
        val (_, result) = OverlayResetUndo().reset(configured.copy(enabled = false))
        assertEquals(OverlayResetUndo.Result.Reset(wasEnabled = false), result)
    }

    @Test
    fun reset_ofTheDefault_saysNothingToReset_untilAnUndoIsPending() {
        val undo = OverlayResetUndo()
        assertEquals(OverlayResetUndo.Result.NothingToReset, undo.reset(VideoOverlaySettings()).second)
        undo.reset(configured)
        assertEquals(
            OverlayResetUndo.Result.Noop,
            undo.reset(VideoOverlaySettings()).second,
            "pressing twice does not clobber the snapshot",
        )
        assertEquals(configured, undo.undo())
    }

    @Test
    fun aRealChange_dropsTheSnapshot() {
        val undo = OverlayResetUndo()
        undo.reset(configured)
        undo.onRealChange()
        assertFalse(undo.canUndo())
        assertNull(undo.undo())
    }
}
