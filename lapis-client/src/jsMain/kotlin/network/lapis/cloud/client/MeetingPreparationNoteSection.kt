package network.lapis.cloud.client

import io.kvision.core.Container
import io.kvision.core.onEvent
import io.kvision.form.text.TextArea
import io.kvision.html.ButtonStyle
import io.kvision.html.Div
import io.kvision.html.Span
import io.kvision.html.TAG
import io.kvision.html.Tag
import io.kvision.html.div
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.panel.vPanel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.MeetingPreparationNoteDto
import network.lapis.cloud.shared.domain.MeetingPreparationNotesDto
import network.lapis.cloud.shared.domain.PREPARATION_NOTE_MAX_LENGTH
import network.lapis.cloud.shared.domain.PreparationNoteSaveResultDto
import network.lapis.cloud.shared.rpc.ForbiddenException
import network.lapis.cloud.shared.rpc.IProtocolDraftService
import network.lapis.cloud.shared.rpc.NotFoundException
import org.w3c.dom.HTMLDetailsElement
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLTextAreaElement

/**
 * V1.9.387 "Vorbereitungsnotizen" -- the two RPCs of the preparation notes behind one thin seam, so a test can replace them (same shape as
 * [ProtocolDraftRpc]). Both are answered only to the chair and the minute taker of the Sitzung.
 */
internal class PreparationNoteRpc(
    val list: suspend (
        meetingId: String,
    ) -> MeetingPreparationNotesDto = { rpcService<IProtocolDraftService>().listMeetingPreparationNotes(it) },
    val save: suspend (
        meetingId: String,
        agendaItemId: String,
        expectedVersion: Long,
        body: String,
    ) -> PreparationNoteSaveResultDto = { meeting, item, version, body ->
        rpcService<IProtocolDraftService>().saveMeetingPreparationNote(meeting, item, version, body)
    },
)

/** What the one status line under a note says (static, translated texts only; a note's own text never lands in it). */
internal enum class PreparationNoteStatus { NONE, SAVING, SAVED, CONFLICT, TOO_LONG, FAILED, UNSAVED }

/** What a lost race shows: the newer text of the colleague, read-only, above the person's own text. */
internal class PreparationNoteConflict(
    val body: String,
    val updatedAt: LocalDateTime?,
)

/**
 * V1.9.387 -- the editing state of ONE note, without any widget: which text was saved last, which version a save names, whether the text is
 * dirty or too long, whether a lost race is open. A lost race keeps the person's own text and moves the base version to the newer one, so saving
 * again is a deliberate overwrite (never an automatic merge) -- the same rule as the Protokoll draft.
 */
internal class PreparationNoteController(
    initialBody: String,
    initialVersion: Long,
) {
    var version: Long = initialVersion
        private set
    var local: String = initialBody
        private set
    var conflict: PreparationNoteConflict? = null
        private set
    var saving: Boolean = false
        private set
    private var saved: String = initialBody

    /** A note exists on the server (as far as this view knows). */
    val exists: Boolean get() = version > 0

    fun edit(text: String) {
        local = text
    }

    /**
     * Puts back a text typed (not saved) before a rebuild. The text keeps the version it was typed against: when the server has moved on since,
     * the next save names the OLD version and loses the race visibly (conflict box), never as a silent overwrite of a colleague's newer text.
     */
    fun restoreDraft(
        text: String,
        baseVersion: Long,
    ) {
        local = text
        version = baseVersion
    }

    fun isDirty(): Boolean = local != saved

    /** The length as the server counts it: UTF-16 units (also what the browser's `maxlength` counts). */
    fun isTooLong(): Boolean = local.length > PREPARATION_NOTE_MAX_LENGTH

    /** A save starts; `null` when there is nothing to save, a save is running already, or the text is too long. */
    fun beginSave(): Pair<Long, String>? {
        if (saving || !isDirty() || isTooLong()) return null
        saving = true
        return version to local
    }

    fun endSave(
        sent: String,
        result: PreparationNoteSaveResultDto?,
    ) {
        saving = false
        if (result == null) return
        version = result.version
        if (result.saved) {
            saved = sent
            conflict = null
        } else {
            // The own text stays exactly as typed; the newer text goes above it, and the next save names the newer version on purpose.
            conflict = PreparationNoteConflict(body = result.currentBody.orEmpty(), updatedAt = result.currentUpdatedAt)
        }
    }
}

/**
 * V1.9.387 -- the not-yet-saved text of the notes, kept per Sitzung and agenda item OUTSIDE the widgets: the meeting detail re-renders on every
 * change (an item added, an attachment uploaded ...) and a freshly built note would otherwise lose what was typed. Saving is explicit only, so
 * this is the only place an unsaved text survives a re-render. In memory only (gone on reload), never sent anywhere.
 */
internal object PreparationNoteDrafts {
    /** The text and the version of the note it was typed against. */
    internal class Draft(
        val baseVersion: Long,
        val text: String,
    )

    private val drafts = mutableMapOf<String, Draft>()

    private fun key(
        meetingId: String,
        agendaItemId: String,
    ) = "$meetingId/$agendaItemId"

    fun get(
        meetingId: String,
        agendaItemId: String,
    ): Draft? = drafts[key(meetingId, agendaItemId)]

    fun put(
        meetingId: String,
        agendaItemId: String,
        baseVersion: Long,
        text: String,
    ) {
        drafts[key(meetingId, agendaItemId)] = Draft(baseVersion, text)
    }

    fun remove(
        meetingId: String,
        agendaItemId: String,
    ) {
        drafts.remove(key(meetingId, agendaItemId))
    }

    fun clear() = drafts.clear()

    /** V1.9.397: a note of this Sitzung has text that was typed and not saved. */
    fun anyDirty(meetingId: String): Boolean = drafts.keys.any { it.startsWith("$meetingId/") }

    /** V1.9.397: the person chose to discard the unsaved notes of this Sitzung. */
    fun discard(meetingId: String) {
        drafts.keys.filter { it.startsWith("$meetingId/") }.forEach { drafts.remove(it) }
    }
}

internal class PreparationNoteHandle(
    val root: Tag,
    val controller: PreparationNoteController,
)

private fun textElementOf(area: TextArea): HTMLTextAreaElement? {
    val root = area.getElement() as? HTMLElement ?: return null
    return (root as? HTMLTextAreaElement) ?: root.querySelector("textarea") as? HTMLTextAreaElement
}

private fun textOf(area: TextArea): String = textElementOf(area)?.value ?: area.value.orEmpty()

private fun counterText(length: Int): String = gettext("%1 von %2 Zeichen", length, PREPARATION_NOTE_MAX_LENGTH)

private fun statusText(status: PreparationNoteStatus): String =
    when (status) {
        PreparationNoteStatus.NONE -> ""
        PreparationNoteStatus.SAVING -> gettext("Wird gespeichert …")
        PreparationNoteStatus.SAVED -> gettext("Notiz gespeichert.")
        PreparationNoteStatus.CONFLICT -> gettext("Inzwischen geändert – bitte prüfen.")
        PreparationNoteStatus.TOO_LONG -> gettext("Die Notiz ist zu lang und wurde nicht gespeichert.")
        PreparationNoteStatus.FAILED -> gettext("Die Notiz konnte nicht gespeichert werden. Bitte versuchen Sie es erneut.")
        PreparationNoteStatus.UNSAVED -> gettext("Ungespeicherte Änderungen")
    }

/** The parts of a summary that change: "vorhanden" and (V1.9.397) "Ungespeichert". */
private class SummaryMarks(
    val exists: Span,
    val dirty: Span,
)

private fun summaryRow(
    details: Tag,
    title: String,
): SummaryMarks {
    val summary = Tag(TAG.SUMMARY, className = "lapis-prep-note__summary lapis-hit-24")
    details.add(summary)
    val lock = Tag(TAG.I, className = "fas fa-lock me-2")
    lock.setAttribute("aria-hidden", "true")
    summary.add(lock)
    summary.add(Span(content = title))
    val exists = Span(content = "")
    summary.add(exists)
    val dirty = Span(content = "", className = "lapis-prep-note__dirty ms-1")
    summary.add(dirty)
    return SummaryMarks(exists, dirty)
}

/**
 * The private note of the chair and the minute taker on ONE agenda item: a natively collapsed `<details>` (closed by default), a lock icon, a
 * hint that the note is not part of the Protokoll and is never sent, a text area with a counter and an explicit "Notiz speichern" (also
 * Ctrl/Cmd+Enter). Nothing is saved on leaving the field. [writable] false (the Sitzung is held or cancelled, or the conference panel) shows
 * the text as plain, read-only `<pre>` text. The text is never interpreted: only `value` and sanitised text nodes, never rich content.
 */
internal fun renderPreparationNote(
    host: Container,
    meetingId: String,
    agendaItemId: String,
    note: MeetingPreparationNoteDto?,
    writable: Boolean,
    rpc: PreparationNoteRpc,
): PreparationNoteHandle {
    val controller = PreparationNoteController(initialBody = note?.body.orEmpty(), initialVersion = note?.version ?: 0L)
    val details = Tag(TAG.DETAILS, className = "lapis-prep-note mt-2")
    val marks = summaryRow(details, tr("Vorbereitungsnotiz (nur für Vorsitz und Protokollführer)"))
    val existsMark = marks.exists

    // V1.9.397: the unsaved marker stays visible when the section is collapsed.
    fun paintDirty() {
        marks.dirty.removeAll()
        if (controller.isDirty()) {
            val dot = Tag(TAG.I, className = "fas fa-circle-dot me-1")
            dot.setAttribute("aria-hidden", "true")
            marks.dirty.add(dot)
            marks.dirty.add(Span(content = gettext("Ungespeichert")))
        }
    }

    fun paintExists() {
        existsMark.content = if (controller.exists) tr(" – vorhanden") else ""
    }
    paintExists()
    val body = details.vPanel(spacing = 4) { addCssClasses("lapis-prep-note__body pb-2") }
    body.div(tr("Privat. Diese Notiz erscheint nicht im Protokoll und wird nicht verschickt.")) {
        addCssClasses("lapis-prep-note__hint small")
    }
    if (!writable) {
        body.add(Tag(TAG.PRE, content = sanitizeUntrustedI18nText(controller.local), className = "lapis-prep-note__readonly mb-0"))
        body.div(tr("Die Sitzung ist beendet. Die Notiz ist nur noch lesbar.")) { addCssClasses("lapis-prep-note__hint small") }
        host.add(details)
        return PreparationNoteHandle(details, controller)
    }

    // A text typed but not saved before the view was rebuilt comes back (and the section stays open, with the hint).
    val restored = PreparationNoteDrafts.get(meetingId, agendaItemId)?.takeIf { it.text != controller.local }
    if (restored != null) {
        controller.restoreDraft(restored.text, restored.baseVersion)
        details.setAttribute("open", "")
    }
    val area = TextArea(value = controller.local, rows = 4) { addCssClasses("w-100 lapis-prep-note__text") }
    body.add(area)
    area.input.setAttribute("maxlength", PREPARATION_NOTE_MAX_LENGTH.toString())
    area.input.setAttribute("aria-label", gettext("Vorbereitungsnotiz"))
    val counter = body.div(counterText(controller.local.length)) { addCssClasses("lapis-prep-note__hint small") }
    val conflictHost = Div(className = "protocol-conflict alert alert-warning py-1 px-2 small")
    conflictHost.hide()
    body.add(conflictHost)
    val status = Div(className = "lapis-prep-note__status small")
    status.setAttribute("role", "status")
    status.setAttribute("aria-live", "polite")
    val saveButton = newActionButton(ActionIcon.SAVE, tr("Notiz speichern"), ButtonStyle.OUTLINEPRIMARY)
    saveButton.addCssClass("lapis-hit-24")
    body.add(saveButton)

    fun setStatus(kind: PreparationNoteStatus) {
        status.content = statusText(kind)
    }

    fun syncDraft() {
        if (controller.isDirty()) {
            PreparationNoteDrafts.put(meetingId, agendaItemId, controller.version, controller.local)
        } else {
            PreparationNoteDrafts.remove(meetingId, agendaItemId)
        }
        paintDirty()
    }
    if (restored != null) {
        setStatus(PreparationNoteStatus.UNSAVED)
        paintDirty()
    }

    fun paintConflict() {
        conflictHost.removeAll()
        val conflict = controller.conflict
        if (conflict == null) {
            conflictHost.hide()
            return
        }
        conflictHost.show()
        conflictHost.setAttribute("role", "alert")
        conflictHost.div(tr("Inzwischen geändert – bitte prüfen")) { addCssClass("fw-semibold") }
        conflictHost.div(tr("Neuere Fassung")) { addCssClasses("text-muted small") }
        // read-only and a plain text node: the newer text of the colleague is never interpreted
        conflictHost.untrustedDiv(conflict.body, className = "protocol-plain protocol-conflict-body")
        conflictHost.div(
            tr("Ihr Text bleibt stehen. Erneutes Speichern überschreibt die neuere Fassung."),
        ) { addCssClasses("text-muted small") }
    }

    fun save() {
        controller.edit(textOf(area))
        val prepared = controller.beginSave()
        if (prepared == null) {
            if (controller.isTooLong()) setStatus(PreparationNoteStatus.TOO_LONG)
            return
        }
        setStatus(PreparationNoteStatus.SAVING)
        val (version, sent) = prepared
        AppScope.launch {
            val result =
                try {
                    rpc.save(meetingId, agendaItemId, version, sent)
                } catch (e: CancellationException) {
                    controller.endSave(sent, null)
                    throw e
                } catch (
                    @Suppress("TooGenericExceptionCaught") e: Exception,
                ) {
                    // A refusal after a change of roles (not-found) looks like any other failure: no toast, no hint who may see what.
                    null
                }
            controller.endSave(sent, result)
            syncDraft()
            paintExists()
            paintConflict()
            setStatus(
                when {
                    result == null -> PreparationNoteStatus.FAILED
                    result.saved -> PreparationNoteStatus.SAVED
                    else -> PreparationNoteStatus.CONFLICT
                },
            )
        }
    }

    saveButton.onClick { save() }
    area.input.onEvent {
        input = {
            controller.edit(textOf(area))
            syncDraft()
            counter.content = counterText(controller.local.length)
            if (controller.isTooLong()) {
                setStatus(PreparationNoteStatus.TOO_LONG)
            } else if (controller.isDirty()) {
                setStatus(PreparationNoteStatus.NONE)
            }
        }
        keydown = { event ->
            if ((event.ctrlKey || event.metaKey) && event.key == "Enter" && !event.isComposing) {
                event.preventDefault()
                save()
            }
        }
    }
    // Closing the section with unsaved text keeps the text and says so (it is never discarded).
    host.addWithLifecycle(
        details,
        onInsert = { vnode ->
            val element = vnode.elm as? HTMLDetailsElement
            val marker = element?.asDynamic()
            if (element != null && marker.lapisPrepToggle != true) {
                marker.lapisPrepToggle = true
                element.addEventListener(
                    "toggle",
                    {
                        controller.edit(textOf(area))
                        if (!element.open && controller.isDirty() && !controller.saving) setStatus(PreparationNoteStatus.UNSAVED)
                    },
                )
            }
        },
    )
    // V1.9.397: the status line is a sibling of the section, so it is visible and announced also while the section is collapsed.
    host.add(status)
    return PreparationNoteHandle(details, controller)
}

/**
 * V1.9.387 -- the notes of an agenda table: [attach] leaves an empty placeholder in the title cell of every item, [load] reads the notes ONCE
 * and fills the placeholders. A failed read (a refusal after a change of roles included) renders nothing and shows no toast: there is no
 * visible signal that anything was refused.
 */
internal class PreparationNotesView(
    private val meetingId: String,
    private val rpc: PreparationNoteRpc = PreparationNoteRpc(),
) {
    private val hosts = linkedMapOf<String, Div>()

    fun attach(
        cell: Container,
        itemId: String,
    ) {
        val placeholder = Div(className = "lapis-prep-note-host")
        cell.add(placeholder)
        hosts[itemId] = placeholder
    }

    fun load() {
        if (hosts.isEmpty()) return
        AppScope.launch {
            val answer =
                try {
                    rpc.list(meetingId)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ForbiddenException) {
                    // A refusal after a change of roles: nothing is shown, no hint who may see what.
                    return@launch
                } catch (
                    @Suppress("TooGenericExceptionCaught") e: Exception,
                ) {
                    if (e !is NotFoundException) showLoadError()
                    return@launch
                }
            clearLoadError()
            val byItem = answer.notes.associateBy { it.agendaItemId }
            hosts.forEach { (itemId, host) ->
                val note = byItem[itemId]
                // A read-only view of an item without a note would be an empty box.
                if (note != null || answer.writable) {
                    renderPreparationNote(
                        host = host,
                        meetingId = meetingId,
                        agendaItemId = itemId,
                        note = note,
                        writable = answer.writable,
                        rpc = rpc,
                    )
                }
            }
        }
    }

    private var errorHost: Div? = null

    private fun clearLoadError() {
        errorHost?.removeAll()
    }

    /** V1.9.397: one line (at the first item) with "Erneut versuchen" instead of silently missing notes. */
    private fun showLoadError() {
        val first = hosts.values.firstOrNull() ?: return
        val box =
            errorHost ?: Div(className = "lapis-prep-note__error small").also {
                errorHost = it
                first.add(it)
            }
        box.removeAll()
        box.setAttribute("role", "status")
        box.add(Span(content = gettext("Die Vorbereitungsnotizen konnten nicht geladen werden.")))
        val retry = newActionButton(ActionIcon.REFRESH, tr("Erneut versuchen"), ButtonStyle.LINK)
        retry.addCssClasses("lapis-hit-24 ms-2 p-0")
        retry.onClick { load() }
        box.add(retry)
    }
}

/**
 * V1.9.387 -- the notes inside the conference panel: ONE collapsed, read-only section. The text is fetched only when the section is opened and
 * removed again when it is closed, so a shared screen shows nothing of it unless the person opens it on purpose.
 */
internal fun renderConferencePreparationNotes(
    parent: Container,
    meetingId: String,
    agenda: () -> List<Pair<String, String>>,
    rpc: PreparationNoteRpc,
): Tag {
    val details = Tag(TAG.DETAILS, className = "lapis-prep-note lapis-prep-note--conference mt-2")
    summaryRow(details, tr("Vorbereitungsnotizen (nur für Vorsitz und Protokollführer)"))
    val body = details.vPanel(spacing = 4) { addCssClasses("lapis-prep-note__body pb-2") }
    var generation = 0

    fun fill() {
        val wanted = ++generation
        AppScope.launch {
            val answer =
                try {
                    rpc.list(meetingId)
                } catch (e: CancellationException) {
                    throw e
                } catch (
                    @Suppress("TooGenericExceptionCaught") e: Exception,
                ) {
                    return@launch
                }
            if (wanted != generation) return@launch
            body.removeAll()
            body.div(tr("Privat. Diese Notiz erscheint nicht im Protokoll und wird nicht verschickt.")) {
                addCssClasses("lapis-prep-note__hint small")
            }
            val byItem = answer.notes.associateBy { it.agendaItemId }
            val shown = agenda().filter { (id, _) -> byItem.containsKey(id) }
            if (shown.isEmpty()) {
                body.div(tr("Keine Vorbereitungsnotizen vorhanden.")) { addCssClasses("lapis-prep-note__hint small") }
            }
            shown.forEach { (id, title) ->
                body.untrustedDiv(title, className = "fw-semibold small")
                body.add(
                    Tag(
                        TAG.PRE,
                        content = sanitizeUntrustedI18nText(byItem.getValue(id).body),
                        className = "lapis-prep-note__readonly mb-0",
                    ),
                )
            }
        }
    }

    parent.addWithLifecycle(
        details,
        onInsert = { vnode ->
            val element = vnode.elm as? HTMLDetailsElement
            val marker = element?.asDynamic()
            if (element != null && marker.lapisPrepToggle != true) {
                marker.lapisPrepToggle = true
                element.addEventListener(
                    "toggle",
                    {
                        if (element.open) {
                            fill()
                        } else {
                            generation++
                            body.removeAll()
                        }
                    },
                )
            }
        },
    )
    return details
}
