package network.lapis.cloud.client

import io.kvision.core.Container
import io.kvision.core.Widget
import io.kvision.core.onClick
import io.kvision.core.onEvent
import io.kvision.html.Button
import io.kvision.html.ButtonStyle
import io.kvision.html.Div
import io.kvision.html.TAG
import io.kvision.html.Tag
import io.kvision.html.button
import io.kvision.html.div
import io.kvision.html.tag
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import io.kvision.panel.vPanel
import network.lapis.cloud.client.maplibre.ResizeObserver
import network.lapis.cloud.shared.domain.VideoOverlayItemDto
import network.lapis.cloud.shared.domain.VideoOverlayKind
import network.lapis.cloud.shared.domain.VideoOverlayRules
import org.w3c.dom.HTMLCanvasElement
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLSelectElement
import org.w3c.dom.HTMLVideoElement
import kotlinx.browser.window as browserWindow

/*
 * "Einblendungen" (V1.9.129, redesigned as draft F) -- the panel in the "Mehr" sheet: ONE collapsed row (like Whiteboard/Notes/Background; the
 * state stands in its text), below it, in this order: the switch with its honest hint, the corner picker (four tiles that say what each
 * corner holds) next to a small decorative preview, "Einstellungen für [Ecke]" (content as a native select, size and opacity as segmented
 * radiogroups), the frame group, and a sticky footer with "Alles zurücksetzen" / "Rückgängig" and a polite status line.
 *
 * - The whole section does not exist (no node in the DOM) while the option is off for this instance ([offered] `false`). In a browser
 *   without the processor support the row stays, disabled, with the same kind of explanation as the background effects.
 * - The hint is the description of the switch and follows the SWITCH ([VideoOverlaySettings.enabled]), not what is drawn: off says that the
 *   picture stays unchanged, on says that everyone sees it, also in recording and livestream.
 * - The preview is decorative (`aria-hidden`): four markers in the real proportions, never the camera and never an `<img>`.
 * - Every group is a real `radiogroup` of `role=radio` buttons with roving tabindex; the arrow keys move AND choose (like native radios).
 *   The corner picker additionally moves by row and column ([overlayCornerArrowTarget]). Size and opacity of an EMPTY corner are
 *   `aria-disabled` (still focusable, with an explanation), never `disabled`.
 * - Nodes that can hold focus or are referenced by `aria-describedby`/`aria-controls` are never removed: they are hidden with the
 *   `hidden` attribute or a class, and every update is in place (the status region is ONE node for the whole life of the panel).
 * - `tr(...)` only as widget content, `gettext(...)` for attributes and for text set through the model (`ClientTrAttributeLeakTest`);
 *   library names are untrusted and reach the DOM only as text through [overlayDisplayName].
 */

private const val OVERLAY_PANEL_ID = "lapis-conference-video-overlay-panel"
internal const val OVERLAY_CORNER_SETTINGS_ID = "lapis-conference-video-overlay-corner-settings"
private const val OVERLAY_SWITCH_NOTE_ID = "lapis-conference-video-overlay-switch-note"
private const val OVERLAY_SETTINGS_HEADING_ID = "lapis-conference-video-overlay-settings-heading"
private const val OVERLAY_CONTENT_SELECT_ID = "lapis-conference-video-overlay-content"
private const val OVERLAY_FRAME_SELECT_ID = "lapis-conference-video-overlay-frame"
private const val OVERLAY_NOTE_EMPTY_LIBRARY_ID = "lapis-conference-video-overlay-note-library"
private const val OVERLAY_NOTE_GONE_LOGO_ID = "lapis-conference-video-overlay-note-gone-logo"
private const val OVERLAY_NOTE_GONE_FRAME_ID = "lapis-conference-video-overlay-note-gone-frame"
private const val OVERLAY_NOTE_EMPTY_CORNER_ID = "lapis-conference-video-overlay-note-empty-corner"
private const val OVERLAY_TRANSIENT_STATUS_MS = 4000

/** What a preview needs from the call -- no longer used by this panel; the camera filter panel still shows the live camera through it. */
internal interface OverlayPreviewHost {
    fun cameraOn(): Boolean

    /** Attaches the (processed) local camera stream to [video]; `false` if there is no camera track. */
    fun attachPreview(video: HTMLVideoElement): Boolean

    fun detachPreview(video: HTMLVideoElement)

    /** Draws the current scene (and nothing else) onto [canvas]'s 2D context -- asynchronous, best effort. */
    fun drawStaticScene(canvas: HTMLCanvasElement)
}

/** The arrow-key target inside the 2x2 corner grid: right/left within the row, down/up within the column (no wrap); `null` otherwise. */
internal fun overlayCornerArrowTarget(
    from: OverlayCorner,
    key: String,
): OverlayCorner? =
    when (key) {
        "ArrowRight" ->
            when (from) {
                OverlayCorner.TOP_LEFT -> OverlayCorner.TOP_RIGHT
                OverlayCorner.BOTTOM_LEFT -> OverlayCorner.BOTTOM_RIGHT
                else -> null
            }
        "ArrowLeft" ->
            when (from) {
                OverlayCorner.TOP_RIGHT -> OverlayCorner.TOP_LEFT
                OverlayCorner.BOTTOM_RIGHT -> OverlayCorner.BOTTOM_LEFT
                else -> null
            }
        "ArrowDown" ->
            when (from) {
                OverlayCorner.TOP_LEFT -> OverlayCorner.BOTTOM_LEFT
                OverlayCorner.TOP_RIGHT -> OverlayCorner.BOTTOM_RIGHT
                else -> null
            }
        "ArrowUp" ->
            when (from) {
                OverlayCorner.BOTTOM_LEFT -> OverlayCorner.TOP_LEFT
                OverlayCorner.BOTTOM_RIGHT -> OverlayCorner.TOP_RIGHT
                else -> null
            }
        else -> null
    }

/** Next index of a linear radiogroup of [size] items for [key] (wrapping); `null` for every other key. */
internal fun overlayRadioTarget(
    from: Int,
    key: String,
    size: Int,
): Int? {
    if (size <= 0 || from !in 0 until size) return null
    return when (key) {
        "ArrowRight", "ArrowDown" -> (from + 1) % size
        "ArrowLeft", "ArrowUp" -> (from - 1 + size) % size
        "Home" -> 0
        "End" -> size - 1
        else -> null
    }
}

private fun cornerLabelTr(corner: OverlayCorner): String =
    when (corner) {
        OverlayCorner.TOP_LEFT -> tr("Oben links")
        OverlayCorner.TOP_RIGHT -> tr("Oben rechts")
        OverlayCorner.BOTTOM_LEFT -> tr("Unten links")
        OverlayCorner.BOTTOM_RIGHT -> tr("Unten rechts")
    }

internal fun overlayCornerLabel(corner: OverlayCorner): String =
    when (corner) {
        OverlayCorner.TOP_LEFT -> gettext("Oben links")
        OverlayCorner.TOP_RIGHT -> gettext("Oben rechts")
        OverlayCorner.BOTTOM_LEFT -> gettext("Unten links")
        OverlayCorner.BOTTOM_RIGHT -> gettext("Unten rechts")
    }

private fun sizeLabelTr(size: OverlaySize): String =
    when (size) {
        OverlaySize.SMALL -> tr("Klein")
        OverlaySize.MEDIUM -> tr("Mittel")
        OverlaySize.LARGE -> tr("Groß")
    }

private fun opacityLabelTr(opacity: OverlayOpacity): String =
    when (opacity) {
        OverlayOpacity.FULL -> tr("100 %")
        OverlayOpacity.STRONG -> tr("70 %")
        OverlayOpacity.LIGHT -> tr("40 %")
    }

private class RadioOption(
    val key: String,
    val label: String,
)

private fun Widget.setHidden(hidden: Boolean) {
    if (hidden) setAttribute("hidden", "") else removeAttribute("hidden")
}

private fun Widget.setClass(
    name: String,
    on: Boolean,
) {
    if (on) addCssClass(name) else removeCssClass(name)
}

/** `aria-describedby` with the ids that currently apply; no attribute at all when none does. */
private fun Widget.setDescribedBy(ids: List<String>) {
    if (ids.isEmpty()) removeAttribute("aria-describedby") else setAttribute("aria-describedby", ids.joinToString(" "))
}

/** A visible label and a native `<select>` of a flat list of options. The choice is [onPick]ed by key; option texts are plain text only. */
private class OverlaySelect(
    parent: Container,
    private val selectId: String,
    labelText: String,
    private val onPick: (String) -> Unit,
) {
    val field: Div = parent.div(className = "lapis-conference-overlay-field")
    val select: Tag

    private var wanted: String? = null

    init {
        val label = field.tag(TAG.LABEL, content = labelText, className = "lapis-conference-overlay-label")
        label.setAttribute("for", selectId)
        select = field.tag(TAG.SELECT, className = "lapis-conference-overlay-select")
        select.setAttribute("id", selectId)
        select.onEvent {
            change = { e ->
                val value = (e.target as? HTMLSelectElement)?.value
                if (value != null) onPick(value)
            }
        }
    }

    /** Rebuilds the options. The select itself stays, so a focused select keeps its focus. */
    fun setOptions(options: List<RadioOption>) {
        select.removeAll()
        for (option in options) {
            val node = select.tag(TAG.OPTION, content = option.label)
            node.setAttribute("value", option.key)
        }
        apply()
    }

    fun setValue(key: String) {
        wanted = key
        apply()
    }

    /** Puts the wanted value on the real element (KVision does not keep a select's value); a no-op while the panel is not in the document. */
    fun apply() {
        val key = wanted ?: return
        val element = select.getElement() as? HTMLSelectElement ?: return
        if (element.value != key) element.value = key
    }
}

/**
 * A visible label and a segmented `radiogroup` of `role=radio` buttons (no `overflow: hidden` anywhere, so the focus ring is never cut). While
 * [setDisabled] is on the group is `aria-disabled` -- still reachable by keyboard, with [describedBy] naming why -- and a press changes
 * nothing.
 */
private class OverlaySegmented(
    parent: Container,
    labelId: String,
    labelText: String,
    private val options: List<RadioOption>,
    private val onPick: (String) -> Unit,
) {
    val field: Div = parent.div(className = "lapis-conference-overlay-field")
    private val root: Div
    private val buttons = LinkedHashMap<String, Tag>()
    private var selected: String? = null
    private var disabled = false

    init {
        val label = field.tag(TAG.SPAN, content = labelText, className = "lapis-conference-overlay-label")
        label.setAttribute("id", labelId)
        root = field.div(className = "lapis-conference-overlay-seg")
        root.setAttribute("role", "radiogroup")
        root.setAttribute("aria-labelledby", labelId)
        for ((index, option) in options.withIndex()) {
            val button = root.tag(TAG.BUTTON, content = option.label, className = "lapis-conference-overlay-segment")
            button.setAttribute("type", "button")
            button.setAttribute("role", "radio")
            button.setAttribute("aria-checked", "false")
            button.setAttribute("tabindex", if (index == 0) "0" else "-1")
            button.onEvent {
                click = { if (disabled) button.getElement()?.focus() else onPick(option.key) }
                keydown = { e ->
                    overlayRadioTarget(index, e.key, options.size)?.let { target ->
                        e.preventDefault()
                        val targetKey = options[target].key
                        if (!disabled) onPick(targetKey)
                        buttons[targetKey]?.getElement()?.focus()
                    }
                }
            }
            buttons[option.key] = button
        }
        select(null)
    }

    fun select(key: String?) {
        selected = key
        val anyMatch = key != null && buttons.containsKey(key)
        for ((index, entry) in buttons.entries.withIndex()) {
            val isSelected = anyMatch && entry.key == key
            entry.value.setAttribute("aria-checked", isSelected.toString())
            entry.value.setAttribute("tabindex", if (isSelected || (!anyMatch && index == 0)) "0" else "-1")
        }
    }

    fun setDisabled(
        isDisabled: Boolean,
        describedBy: String?,
    ) {
        disabled = isDisabled
        if (isDisabled) root.setAttribute("aria-disabled", "true") else root.removeAttribute("aria-disabled")
        for (button in buttons.values) {
            if (isDisabled) {
                button.setAttribute("aria-disabled", "true")
                if (describedBy != null) button.setAttribute("aria-describedby", describedBy)
            } else {
                button.removeAttribute("aria-disabled")
                button.removeAttribute("aria-describedby")
            }
        }
    }
}

/** The parts of one corner tile that are updated in place. */
private class CornerTile(
    val button: Tag,
    val icon: Tag,
    val name: Tag,
    val meta: Tag,
)

/** The four preview markers (and the frame) that are updated in place. */
private class PreviewParts(
    val root: Div,
    val caption: Tag,
    val frame: Tag,
    val markers: Map<OverlayCorner, Tag>,
)

internal class ConferenceVideoOverlaySection(
    parent: Container,
    /** `false` => NOTHING is built (the panel is not in the DOM). */
    val offered: Boolean,
    val availability: ConferenceBackgroundAvailability,
    private val onChange: (VideoOverlaySettings) -> Unit,
    /** Delay seam for the polite status line (delay in ms -> handle); tests pass a synchronous fake. */
    private val schedule: (Int, () -> Unit) -> Int = { delayMs, action -> browserWindow.setTimeout({ action() }, delayMs) },
    private val cancel: (Int) -> Unit = { handle -> browserWindow.clearTimeout(handle) },
) {
    val supported: Boolean get() = offered && availability == ConferenceBackgroundAvailability.AVAILABLE
    val present: Boolean get() = offered

    internal var toggleButton: Button? = null
        private set
    private var group: SimplePanel? = null
    var panelOpen: Boolean = false
        private set

    private var lastUi: VideoOverlayUiState? = null
    private var selectedCorner: OverlayCorner = OverlayCorner.TOP_LEFT
    private val resetUndo = OverlayResetUndo()

    private var switchButton: Tag? = null
    private var switchState: Tag? = null
    private var switchHint: Tag? = null
    private var switchDim: Tag? = null
    private val cornerTiles = LinkedHashMap<OverlayCorner, CornerTile>()
    private var preview: PreviewParts? = null
    private var settingsHeading: Tag? = null
    private var contentSelect: OverlaySelect? = null
    private var sizeSegments: OverlaySegmented? = null
    private var opacitySegments: OverlaySegmented? = null
    private var frameSelect: OverlaySelect? = null
    private var frameOpacitySegments: OverlaySegmented? = null
    private var frameExtra: Div? = null
    private var noteEmptyLibrary: Tag? = null
    private var noteGoneLogo: Tag? = null
    private var noteGoneFrame: Tag? = null
    private var noteEmptyCorner: Tag? = null
    private var footer: Div? = null
    private var resetButton: Tag? = null
    private var undoButton: Tag? = null
    private var statusMain: Tag? = null
    private var statusSr: Tag? = null
    private var statusBox: Div? = null
    private var announceHandle: Int? = null
    private var clearHandle: Int? = null
    private var footObserver: ResizeObserver? = null
    private var renderedLibraryKey: List<String>? = null

    init {
        if (offered) {
            val rowButton = parent.button(tr("Einblendungen: Aus"), icon = "fas fa-layer-group", style = ButtonStyle.OUTLINESECONDARY)
            rowButton.addCssClasses("w-100 text-start")
            toggleButton = rowButton
            val panel = parent.vPanel(spacing = 6) { addCssClasses("lapis-conference-video-overlay-group") }
            panel.setAttribute("id", OVERLAY_PANEL_ID)
            group = panel
            if (!supported) {
                rowButton.disabled = true
                panel.div(unsupportedExplanation()) { addCssClasses("text-muted small") }
            } else {
                panel.hide()
                buildOpenContent(panel)
                rowButton.onClick { togglePanel() }
            }
            applyToggleAria()
        }
    }

    private fun unsupportedExplanation(): String =
        if (availability == ConferenceBackgroundAvailability.UNSUPPORTED_IN_APP_WEBVIEW) {
            tr("Einblendungen werden in der App noch nicht unterstützt – im Browser dieses Geräts stehen sie zur Verfügung.")
        } else {
            tr("Einblendungen werden von diesem Browser oder Gerät nicht unterstützt.")
        }

    private fun togglePanel() {
        panelOpen = !panelOpen
        if (panelOpen) group?.show() else group?.hide()
        applyToggleAria()
        if (panelOpen) {
            // The panel was not in the document while closed: put the values that the DOM does not keep (select values) back.
            lastUi?.let { render(it) }
            contentSelect?.apply()
            frameSelect?.apply()
            startFooterObserver()
        } else {
            stopFooterObserver()
        }
    }

    fun applyToggleAria() {
        val button = toggleButton ?: return
        if (!supported) return
        button.setAttribute("aria-expanded", panelOpen.toString())
        button.setAttribute("aria-controls", OVERLAY_PANEL_ID)
    }

    // ---- changes -------------------------------------------------------------------------------------------------------------

    private fun mutate(change: (VideoOverlaySettings) -> VideoOverlaySettings) {
        val ui = lastUi ?: return
        onChange(change(ui.settings))
    }

    /** A change of the person: drops the undo snapshot and the status line, then asks for the new settings. */
    private fun mutateUser(change: (VideoOverlaySettings) -> VideoOverlaySettings) {
        resetUndo.onRealChange()
        val undoHadFocus = undoButton?.getElement()?.let { it == activeElement() } == true
        clearStatusNow()
        refreshFooter()
        if (undoHadFocus) resetButton?.getElement()?.focus()
        mutate(change)
    }

    private fun updateSlot(change: (CornerSlot) -> CornerSlot) {
        val corner = selectedCorner
        mutateUser { settings ->
            val slots = settings.corners.toMutableMap()
            slots[corner] = change(settings.slot(corner))
            settings.copy(corners = slots)
        }
    }

    private fun activeElement() = browserWindow.document.activeElement

    // ---- building ------------------------------------------------------------------------------------------------------------

    private fun buildOpenContent(panel: SimplePanel) {
        val switch = panel.tag(TAG.BUTTON, className = "lapis-conference-overlay-switch")
        switch.setAttribute("type", "button")
        switch.setAttribute("role", "switch")
        switch.setAttribute("aria-checked", "false")
        switch.setAttribute("aria-describedby", OVERLAY_SWITCH_NOTE_ID)
        switch.tag(TAG.SPAN, content = tr("Einblendungen anzeigen"))
        val state = switch.tag(TAG.SPAN, content = tr("Aus"), className = "lapis-conference-overlay-switch-state")
        state.setAttribute("aria-hidden", "true")
        switch.onEvent { click = { mutateUser { it.copy(enabled = !it.enabled) } } }
        switchButton = switch
        switchState = state

        val note = panel.div(className = "lapis-conference-overlay-switch-note")
        note.setAttribute("id", OVERLAY_SWITCH_NOTE_ID)
        switchHint = note.tag(TAG.P, className = "lapis-conference-overlay-hint")
        switchDim =
            note.tag(
                TAG.P,
                content = tr("Ihre Einstellungen bleiben gespeichert."),
                className = "lapis-conference-overlay-dim",
            )

        val top = panel.div(className = "lapis-conference-overlay-top")
        buildCornerPicker(top)
        buildPreview(top)

        buildSettingsGroup(panel)
        buildFrameGroup(panel)
        buildFooter(panel)
    }

    private fun buildCornerPicker(parent: Container) {
        val picker = parent.div(className = "lapis-conference-overlay-picker")
        picker.setAttribute("role", "radiogroup")
        picker.setAttribute("aria-label", gettext("Ecke wählen"))
        for (corner in OverlayCorner.entries) {
            val button = picker.tag(TAG.BUTTON, className = "lapis-conference-overlay-tile")
            button.setAttribute("type", "button")
            button.setAttribute("role", "radio")
            button.setAttribute("aria-checked", "false")
            button.setAttribute("tabindex", "-1")
            button.setAttribute("aria-controls", OVERLAY_CORNER_SETTINGS_ID)
            val icon = button.tag(TAG.SPAN, className = "lapis-conference-overlay-tile-icon")
            icon.setAttribute("aria-hidden", "true")
            icon.tag(TAG.SPAN, className = "lapis-conference-overlay-tile-check")
            val text = button.tag(TAG.SPAN, className = "lapis-conference-overlay-tile-text")
            text.setAttribute("aria-hidden", "true")
            text.tag(TAG.B, content = cornerLabelTr(corner))
            val name = text.tag(TAG.SPAN)
            val meta = text.tag(TAG.SPAN)
            button.onEvent {
                click = { selectCorner(corner, focus = false) }
                keydown = { e ->
                    overlayCornerArrowTarget(corner, e.key)?.let { target ->
                        e.preventDefault()
                        selectCorner(target, focus = true)
                    }
                }
            }
            cornerTiles[corner] = CornerTile(button, icon, name, meta)
        }
    }

    private fun buildPreview(parent: Container) {
        val box = parent.div(className = "lapis-conference-overlay-pvw")
        val pv = box.div(className = "lapis-conference-overlay-pv")
        pv.setAttribute("aria-hidden", "true")
        pv.tag(TAG.SPAN, className = "lapis-conference-overlay-pv-head")
        pv.tag(TAG.SPAN, className = "lapis-conference-overlay-pv-body")
        val frame = pv.tag(TAG.SPAN, className = "lapis-conference-overlay-pv-frame")
        val markers =
            OverlayCorner.entries.associateWith { corner ->
                pv.tag(TAG.I, className = "lapis-conference-overlay-mark is-${corner.id}")
            }
        val caption =
            box.tag(
                TAG.SPAN,
                content = tr("Vorschau – noch nicht für andere sichtbar. Oben einschalten."),
                className = "lapis-conference-overlay-pv-caption",
            )
        caption.setAttribute("aria-hidden", "true")
        preview = PreviewParts(pv, caption, frame, markers)
    }

    private fun buildSettingsGroup(panel: SimplePanel) {
        val settings = panel.div(className = "lapis-conference-overlay-grp")
        settings.setAttribute("role", "group")
        settings.setAttribute("id", OVERLAY_CORNER_SETTINGS_ID)
        settings.setAttribute("aria-labelledby", OVERLAY_SETTINGS_HEADING_ID)
        val heading = settings.tag(TAG.H3, content = gettext("Einstellungen für %1", overlayCornerLabel(selectedCorner)))
        heading.setAttribute("id", OVERLAY_SETTINGS_HEADING_ID)
        settingsHeading = heading
        contentSelect = OverlaySelect(settings, OVERLAY_CONTENT_SELECT_ID, tr("Inhalt"), onPick = { key -> pickContent(key) })
        noteEmptyLibrary =
            hiddenNote(
                settings,
                OVERLAY_NOTE_EMPTY_LIBRARY_ID,
                tr("Es sind noch keine Logos oder Rahmen hinterlegt – Ihr Name steht trotzdem zur Verfügung."),
            )
        noteGoneLogo = hiddenNote(settings, OVERLAY_NOTE_GONE_LOGO_ID, tr("Das gespeicherte Logo ist nicht mehr verfügbar."))
        sizeSegments =
            OverlaySegmented(
                settings,
                "lapis-conference-video-overlay-size-label",
                tr("Größe"),
                OverlaySize.entries.map { RadioOption(it.id, sizeLabelTr(it)) },
                onPick = { key -> OverlaySize.entries.firstOrNull { it.id == key }?.let { s -> updateSlot { it.copy(size = s) } } },
            )
        opacitySegments =
            OverlaySegmented(
                settings,
                "lapis-conference-video-overlay-opacity-label",
                tr("Deckkraft"),
                OverlayOpacity.entries.map { RadioOption(it.id, opacityLabelTr(it)) },
                onPick = { key -> OverlayOpacity.entries.firstOrNull { it.id == key }?.let { o -> updateSlot { it.copy(opacity = o) } } },
            )
        noteEmptyCorner =
            hiddenNote(settings, OVERLAY_NOTE_EMPTY_CORNER_ID, tr("Größe und Deckkraft gelten, sobald die Ecke einen Inhalt hat."))
    }

    private fun buildFrameGroup(panel: SimplePanel) {
        val frame = panel.div(className = "lapis-conference-overlay-grp")
        frame.setAttribute("role", "group")
        frame.setAttribute("aria-labelledby", "lapis-conference-video-overlay-frame-heading")
        val heading = frame.tag(TAG.H3, content = tr("Bildrahmen (gilt für das ganze Bild)"))
        heading.setAttribute("id", "lapis-conference-video-overlay-frame-heading")
        frameSelect = OverlaySelect(frame, OVERLAY_FRAME_SELECT_ID, tr("Rahmen"), onPick = { key -> pickFrame(key) })
        noteGoneFrame = hiddenNote(frame, OVERLAY_NOTE_GONE_FRAME_ID, tr("Der gespeicherte Rahmen ist nicht mehr verfügbar."))
        val extra = frame.div(className = "lapis-conference-overlay-frame-extra")
        extra.setHidden(true)
        frameExtra = extra
        frameOpacitySegments =
            OverlaySegmented(
                extra,
                "lapis-conference-video-overlay-frame-opacity-label",
                tr("Deckkraft"),
                OverlayOpacity.entries.map { RadioOption(it.id, opacityLabelTr(it)) },
                onPick = { key ->
                    OverlayOpacity.entries.firstOrNull { it.id == key }?.let { o ->
                        mutateUser { settings -> settings.frame?.let { settings.copy(frame = it.copy(opacity = o)) } ?: settings }
                    }
                },
            )
        extra.tag(TAG.P, content = tr("Der Rahmen wird nur bei Querformat (16:9) angezeigt."), className = "lapis-conference-overlay-note")
    }

    private fun hiddenNote(
        parent: Container,
        id: String,
        text: String,
    ): Tag {
        val note = parent.tag(TAG.P, content = text, className = "lapis-conference-overlay-note")
        note.setAttribute("id", id)
        note.setHidden(true)
        return note
    }

    private fun buildFooter(panel: SimplePanel) {
        val foot = panel.div(className = "lapis-conference-overlay-foot")
        footer = foot
        val reset = foot.tag(TAG.BUTTON, content = tr("Alles zurücksetzen"), className = "lapis-conference-overlay-btn")
        reset.setAttribute("type", "button")
        reset.onEvent { click = { onResetClicked() } }
        resetButton = reset
        val status = foot.div(className = "lapis-conference-overlay-status is-empty")
        status.setAttribute("role", "status")
        statusBox = status
        statusMain = status.tag(TAG.SPAN)
        statusSr = status.tag(TAG.SPAN, className = "lapis-conference-overlay-sr")
        val undo =
            foot.tag(
                TAG.BUTTON,
                content = tr("Rückgängig"),
                className = "lapis-conference-overlay-btn lapis-conference-overlay-undo",
            )
        undo.setAttribute("type", "button")
        undo.setHidden(true)
        undo.onEvent { click = { onUndoClicked() } }
        undoButton = undo
    }

    // ---- selecting, picking --------------------------------------------------------------------------------------------------

    private fun selectCorner(
        corner: OverlayCorner,
        focus: Boolean,
    ) {
        // Switching the corner is a view change: it neither drops the undo snapshot nor clears the status line.
        selectedCorner = corner
        lastUi?.let { applyCornerState(it) }
        if (focus) cornerTiles[corner]?.button?.getElement()?.focus()
    }

    private fun pickContent(key: String) {
        val content =
            when (key) {
                OVERLAY_KEY_EMPTY -> OverlayContent.Empty
                OVERLAY_KEY_NAME -> OverlayContent.OwnName
                else -> if (isValidOverlayAssetId(key)) OverlayContent.Library(key) else return
            }
        updateSlot { it.copy(content = content) }
    }

    private fun pickFrame(key: String) {
        mutateUser { settings ->
            if (key == OVERLAY_KEY_NO_FRAME) {
                settings.copy(frame = null)
            } else if (isValidOverlayAssetId(key)) {
                settings.copy(frame = FrameSlot(assetId = key, opacity = settings.frame?.opacity ?: OverlayOpacity.FULL))
            } else {
                settings
            }
        }
    }

    // ---- reset / undo / status ----------------------------------------------------------------------------------------------

    private fun onResetClicked() {
        val ui = lastUi ?: return
        val (next, result) = resetUndo.reset(ui.settings)
        when (result) {
            OverlayResetUndo.Result.NothingToReset -> say(gettext("Es gibt nichts zurückzusetzen."), "", transient = true)
            OverlayResetUndo.Result.Noop -> Unit
            is OverlayResetUndo.Result.Reset -> {
                onChange(next)
                refreshFooter()
                val sr =
                    if (result.wasEnabled) {
                        gettext("Rückgängig stellt sie wieder ein.")
                    } else {
                        gettext("Rückgängig stellt Ihre Einstellungen wieder her.")
                    }
                say(gettext("Zurückgesetzt – Einblendungen aus."), sr, transient = false)
            }
        }
    }

    private fun onUndoClicked() {
        val restored = resetUndo.undo() ?: return
        onChange(restored)
        refreshFooter()
        resetButton?.getElement()?.focus()
        say(gettext("Wiederhergestellt."), "", transient = true)
    }

    private fun refreshFooter() {
        undoButton?.setHidden(!resetUndo.canUndo())
    }

    /** Announces [main] (and the screen-reader-only [sr]) in the one status node: cleared first, written after the render, so it is read. */
    private fun say(
        main: String,
        sr: String,
        transient: Boolean,
    ) {
        cancelPending()
        writeStatus("", "")
        announceHandle =
            schedule(0) {
                writeStatus(main, sr)
                if (transient) {
                    clearHandle = schedule(OVERLAY_TRANSIENT_STATUS_MS) { writeStatus("", "") }
                }
            }
    }

    private fun writeStatus(
        main: String,
        sr: String,
    ) {
        statusMain?.content = main
        statusSr?.content = sr
        statusBox?.setClass("is-empty", main.isEmpty() && sr.isEmpty())
    }

    private fun clearStatusNow() {
        cancelPending()
        writeStatus("", "")
    }

    private fun cancelPending() {
        announceHandle?.let { cancel(it) }
        clearHandle?.let { cancel(it) }
        announceHandle = null
        clearHandle = null
    }

    // ---- the sticky footer's height, for the sheet's scroll padding ------------------------------------------------------------

    private fun startFooterObserver() {
        if (footObserver != null) return
        val element = footer?.getElement() ?: return
        runCatching {
            footObserver = ResizeObserver { _, _ -> syncFooterHeight() }.also { it.observe(element) }
        }
        syncFooterHeight()
    }

    private fun stopFooterObserver() {
        runCatching { footObserver?.disconnect() }
        footObserver = null
        (sheetElement())?.style?.removeProperty("--lapis-overlay-foot-h")
    }

    private fun sheetElement(): HTMLElement? = group?.getElement()?.closest(".lapis-conference-more-sheet") as? HTMLElement

    private fun syncFooterHeight() {
        val height = footer?.getElement()?.getBoundingClientRect()?.height ?: return
        sheetElement()?.style?.setProperty("--lapis-overlay-foot-h", "${kotlin.math.ceil(height).toInt()}px")
    }

    // ---- render ------------------------------------------------------------------------------------------------------------

    /** The one place that sets text, checks and visibility from the controller's state; repeated calls are intended and change nothing twice. */
    fun render(ui: VideoOverlayUiState) {
        if (!offered) return
        lastUi = ui
        val rowButton = toggleButton ?: return
        if (!supported) return
        val enabled = ui.settings.enabled
        rowButton.text = if (enabled) tr("Einblendungen: An") else tr("Einblendungen: Aus")
        switchButton?.setAttribute("aria-checked", enabled.toString())
        switchState?.content = if (enabled) gettext("An") else gettext("Aus")
        switchHint?.content =
            if (enabled) {
                gettext("Verändert Ihr Bild – alle sehen es, auch in Aufnahme und Livestream.")
            } else {
                gettext(
                    "Aus: Ihr Bild bleibt unverändert. Sobald Sie die Einblendungen anzeigen, sehen es alle – auch in Aufnahme und Livestream.",
                )
            }
        switchDim?.setHidden(enabled)
        preview?.root?.setClass("is-off", !enabled)
        preview?.caption?.setHidden(enabled)
        rebuildLibraryOptions(ui)
        applyCornerState(ui)
        applyFrameState(ui)
        refreshFooter()
        applyToggleAria()
    }

    private fun rebuildLibraryOptions(ui: VideoOverlayUiState) {
        val key = ui.library.map { "${it.id}|${it.kind}|${it.name}" }
        if (key == renderedLibraryKey) return
        renderedLibraryKey = key
        val logos = ui.library.filter { it.kind == VideoOverlayKind.LOGO }
        val frames = ui.library.filter { it.kind == VideoOverlayKind.FRAME }
        // The instance logo comes first, then the others (the library is already in the administrator's order, the instance logo leading).
        val orderedLogos = logos.sortedBy { if (it.id == VideoOverlayRules.INSTANCE_LOGO_ID) 0 else 1 }
        contentSelect?.setOptions(
            listOf(RadioOption(OVERLAY_KEY_EMPTY, gettext("Leer")), RadioOption(OVERLAY_KEY_NAME, gettext("Ihr Name"))) +
                orderedLogos.map { RadioOption(it.id, overlayDisplayName(it.name)) },
        )
        frameSelect?.setOptions(
            listOf(RadioOption(OVERLAY_KEY_NO_FRAME, gettext("Kein Rahmen"))) +
                frames.map { RadioOption(it.id, overlayDisplayName(it.name)) },
        )
    }

    private fun applyCornerState(ui: VideoOverlayUiState) {
        for (corner in OverlayCorner.entries) {
            val tile = cornerTiles[corner] ?: continue
            val selected = corner == selectedCorner
            val slot = ui.settings.slot(corner)
            val display = resolveOverlayDisplay(ui.settings, ui.library, corner, ui.libraryLoaded)
            val empty = display.contentKey == OVERLAY_KEY_EMPTY
            val contentName = overlayContentName(display.contentKey, ui.library)
            tile.button.setAttribute("aria-checked", selected.toString())
            tile.button.setAttribute("tabindex", if (selected) "0" else "-1")
            tile.button.setAttribute("aria-label", overlayTileAriaLabel(corner, contentName, if (empty) null else slot))
            tile.name.content = contentName
            tile.meta.content = if (empty) "" else overlayCornerSummary(slot)
            tile.meta.setHidden(empty)
            tile.icon.setClass("is-${corner.id}", true)
            tile.icon.setClass("is-empty", empty)
            tile.icon.setClass("is-name", display.contentKey == OVERLAY_KEY_NAME)
            tile.icon.setClass("is-logo", !empty && display.contentKey != OVERLAY_KEY_NAME)
            applyMarker(corner, slot, display.contentKey, selected)
        }
        val display = resolveOverlayDisplay(ui.settings, ui.library, selectedCorner, ui.libraryLoaded)
        val slot = ui.settings.slot(selectedCorner)
        val empty = display.contentKey == OVERLAY_KEY_EMPTY
        settingsHeading?.content = gettext("Einstellungen für %1", overlayCornerLabel(selectedCorner))
        contentSelect?.setValue(display.contentKey)
        sizeSegments?.select(slot.size.id)
        opacitySegments?.select(slot.opacity.id)
        sizeSegments?.setDisabled(empty, OVERLAY_NOTE_EMPTY_CORNER_ID)
        opacitySegments?.setDisabled(empty, OVERLAY_NOTE_EMPTY_CORNER_ID)
        noteEmptyCorner?.setHidden(!empty)
        val libraryEmpty = ui.libraryLoaded && ui.library.isEmpty()
        noteEmptyLibrary?.setHidden(!libraryEmpty)
        noteGoneLogo?.setHidden(!display.staleLogo)
        contentSelect?.select?.setDescribedBy(
            listOfNotNull(
                OVERLAY_NOTE_EMPTY_LIBRARY_ID.takeIf { libraryEmpty },
                OVERLAY_NOTE_GONE_LOGO_ID.takeIf { display.staleLogo },
            ),
        )
    }

    private fun applyMarker(
        corner: OverlayCorner,
        slot: CornerSlot,
        contentKey: String,
        selected: Boolean,
    ) {
        val marker = preview?.markers?.get(corner) ?: return
        val empty = contentKey == OVERLAY_KEY_EMPTY
        marker.setClass("is-none", empty && !selected)
        marker.setClass("is-ph", empty && selected)
        marker.setClass("is-selected", selected)
        marker.setClass("is-name", !empty && contentKey == OVERLAY_KEY_NAME)
        marker.setClass("is-logo", !empty && contentKey != OVERLAY_KEY_NAME)
        for (size in OverlaySize.entries) marker.setClass("is-size-${size.id}", size == slot.size)
        marker.setStyle("--ov-opacity", slot.opacity.alpha.toString())
    }

    private fun applyFrameState(ui: VideoOverlayUiState) {
        val display = resolveOverlayDisplay(ui.settings, ui.library, selectedCorner, ui.libraryLoaded)
        val hasFrame = display.frameKey != OVERLAY_KEY_NO_FRAME
        frameSelect?.setValue(display.frameKey)
        frameExtra?.setHidden(!hasFrame)
        frameOpacitySegments?.select((ui.settings.frame?.opacity ?: OverlayOpacity.FULL).id)
        noteGoneFrame?.setHidden(!display.staleFrame)
        val libraryEmpty = ui.libraryLoaded && ui.library.isEmpty()
        frameSelect?.select?.setDescribedBy(
            listOfNotNull(
                OVERLAY_NOTE_EMPTY_LIBRARY_ID.takeIf { libraryEmpty },
                OVERLAY_NOTE_GONE_FRAME_ID.takeIf { display.staleFrame },
            ),
        )
        preview?.frame?.setClass("is-shown", hasFrame)
        preview?.frame?.setStyle("--ov-opacity", (ui.settings.frame?.opacity ?: OverlayOpacity.FULL).alpha.toString())
    }

    /** Leaving the call: pending delays end, the footer observer is released. */
    fun dispose() {
        cancelPending()
        stopFooterObserver()
    }
}

/** Library item names for the list in tests and the admin screen: plain text, never HTML. */
internal fun videoOverlayItemsOfKind(
    library: List<VideoOverlayItemDto>,
    kind: VideoOverlayKind,
): List<VideoOverlayItemDto> = library.filter { it.kind == kind }
