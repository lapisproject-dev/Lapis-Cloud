package network.lapis.cloud.client

import io.kvision.i18n.gettext
import network.lapis.cloud.shared.domain.VideoOverlayItemDto
import network.lapis.cloud.shared.domain.VideoOverlayKind

/*
 * "Einblendungen" panel (draft F) -- the pure, DOM-free part of [ConferenceVideoOverlaySection]: the words of the tiles, the resolution of
 * a stored choice against the loaded library (a deleted element is shown as empty, the stored value stays untouched), and the small state
 * machine of "Alles zurücksetzen" / "Rückgängig". Unit-tested without a DOM.
 *
 * Texts that go into a DOM attribute or into `textContent` are `gettext(...)`. No URL, no markup and no id ever ends up in a text here;
 * library names are untrusted (an administrator typed them) and only pass through [sanitizeUntrustedI18nText] and a length cap.
 */

/** A library name as it may appear in a tile line, an option or an accessible name: sanitised, capped, plain text. */
internal const val OVERLAY_NAME_MAX_CHARS = 80

internal fun overlayDisplayName(name: String): String = sanitizeUntrustedI18nText(name).take(OVERLAY_NAME_MAX_CHARS)

internal fun overlaySizeLabel(size: OverlaySize): String =
    when (size) {
        OverlaySize.SMALL -> gettext("Klein")
        OverlaySize.MEDIUM -> gettext("Mittel")
        OverlaySize.LARGE -> gettext("Groß")
    }

internal fun overlayOpacityLabel(opacity: OverlayOpacity): String =
    when (opacity) {
        OverlayOpacity.FULL -> gettext("100 %")
        OverlayOpacity.STRONG -> gettext("70 %")
        OverlayOpacity.LIGHT -> gettext("40 %")
    }

private const val NO_BREAK_SPACE = "\u00A0"

/** The third tile line, e.g. "Mittel · 70 %" with a protected space before the percent sign, so the number never wraps from it. */
internal fun overlayCornerSummary(slot: CornerSlot): String =
    overlaySizeLabel(slot.size) + " · " + overlayOpacityLabel(slot.opacity).replace(" %", NO_BREAK_SPACE + "%")

/**
 * The accessible name of a corner tile, in the order the sight reads it: "Oben links: PdV-Logo, Mittel · 70 %"; an empty corner has no
 * size and opacity: "Oben links: Leer". [content] is the (already resolved) name of what the corner holds.
 */
internal fun overlayTileAriaLabel(
    corner: OverlayCorner,
    content: String,
    slot: CornerSlot?,
): String {
    val head = overlayCornerLabel(corner) + ": " + content
    return if (slot == null) head else head + ", " + overlayCornerSummary(slot).replace(NO_BREAK_SPACE, " ")
}

internal const val OVERLAY_KEY_EMPTY = "empty"
internal const val OVERLAY_KEY_NAME = "name"
internal const val OVERLAY_KEY_NO_FRAME = "none"

/**
 * What a corner and the frame SHOW, resolved against the library. A stored element that is no longer in the loaded library shows as empty
 * ("Leer" / "Kein Rahmen") and is flagged stale for a notice -- the stored value itself is never rewritten here (the compositor ignores the
 * unknown element anyway, see [resolveVideoOverlaySettings]). While the library is not loaded yet nothing is stale: it is just unknown.
 */
internal data class OverlayDisplayState(
    val contentKey: String,
    val staleLogo: Boolean,
    val frameKey: String,
    val staleFrame: Boolean,
)

internal fun resolveOverlayDisplay(
    settings: VideoOverlaySettings,
    library: List<VideoOverlayItemDto>,
    corner: OverlayCorner,
    libraryLoaded: Boolean,
): OverlayDisplayState {
    val logoIds = library.filter { it.kind == VideoOverlayKind.LOGO }.map { it.id }.toSet()
    val frameIds = library.filter { it.kind == VideoOverlayKind.FRAME }.map { it.id }.toSet()
    var staleLogo = false
    val contentKey =
        when (val content = settings.slot(corner).content) {
            OverlayContent.Empty -> OVERLAY_KEY_EMPTY
            OverlayContent.OwnName -> OVERLAY_KEY_NAME
            is OverlayContent.Library ->
                if (content.assetId in logoIds) {
                    content.assetId
                } else {
                    staleLogo = libraryLoaded
                    OVERLAY_KEY_EMPTY
                }
        }
    var staleFrame = false
    val frameKey =
        settings.frame?.let { frame ->
            if (frame.assetId in frameIds) {
                frame.assetId
            } else {
                staleFrame = libraryLoaded
                OVERLAY_KEY_NO_FRAME
            }
        } ?: OVERLAY_KEY_NO_FRAME
    return OverlayDisplayState(contentKey, staleLogo, frameKey, staleFrame)
}

/** The name a corner shows for its resolved [contentKey]; "Leer" for empty and for an element that is gone. */
internal fun overlayContentName(
    contentKey: String,
    library: List<VideoOverlayItemDto>,
): String =
    when (contentKey) {
        OVERLAY_KEY_EMPTY -> gettext("Leer")
        OVERLAY_KEY_NAME -> gettext("Ihr Name")
        else -> library.firstOrNull { it.id == contentKey }?.let { overlayDisplayName(it.name) } ?: gettext("Leer")
    }

/** `true` when [this] equals what "Alles zurücksetzen" produces -- tolerant of a map that spells out default slots. */
internal fun VideoOverlaySettings.isOverlayDefault(): Boolean =
    !enabled && frame == null && OverlayCorner.entries.all { slot(it) == CornerSlot() }

/**
 * "Alles zurücksetzen" with one level of "Rückgängig". The snapshot is the whole [VideoOverlaySettings] (switch, four corners with size and
 * opacity, frame with opacity) -- NOT the selected corner, which is a view state. A real change of any setting ([onRealChange]) drops it;
 * switching the corner, resetting and undoing themselves never do.
 */
internal class OverlayResetUndo {
    sealed interface Result {
        /** Everything is default already and there is nothing to undo: say so. */
        data object NothingToReset : Result

        /** Reset happened; [wasEnabled] says whether the switch was on (the hint text differs). */
        data class Reset(
            val wasEnabled: Boolean,
        ) : Result

        /** Reset pressed again right after a reset: nothing changes, nothing is said. */
        data object Noop : Result
    }

    private var snapshot: VideoOverlaySettings? = null

    fun canUndo(): Boolean = snapshot != null

    fun reset(current: VideoOverlaySettings): Pair<VideoOverlaySettings, Result> {
        if (current.isOverlayDefault()) {
            return current to (if (snapshot == null) Result.NothingToReset else Result.Noop)
        }
        snapshot = current
        return VideoOverlaySettings() to Result.Reset(current.enabled)
    }

    /** The settings before the reset, once; `null` when there is nothing to restore. */
    fun undo(): VideoOverlaySettings? {
        val restored = snapshot
        snapshot = null
        return restored
    }

    fun onRealChange() {
        snapshot = null
    }
}
