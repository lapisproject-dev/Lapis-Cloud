package network.lapis.cloud.client

import io.kvision.core.Container
import io.kvision.form.check.CheckBox
import io.kvision.form.select.Select
import io.kvision.html.ButtonStyle
import io.kvision.html.Link
import io.kvision.html.TAG
import io.kvision.html.div
import io.kvision.html.tag
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import io.kvision.panel.vPanel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.plus
import network.lapis.cloud.shared.domain.AgendaItemDto
import network.lapis.cloud.shared.domain.AgendaItemKind
import network.lapis.cloud.shared.domain.CommitteeDto
import network.lapis.cloud.shared.domain.MeetingDetailDto
import network.lapis.cloud.shared.domain.MeetingLinkDto
import network.lapis.cloud.shared.domain.NextMeetingItemInput
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.FormRefusalField
import network.lapis.cloud.shared.rpc.IGovernanceService
import network.lapis.cloud.shared.rpc.IMeetingSeriesService
import network.lapis.cloud.shared.rpc.NotFoundException

// V1.9.386 -- the Sitzungskette in the web client: the "Ablauf" group of the creation form (previous Sitzung, "Sonstiges", next Sitzung),
// the chain navigation of the detail page and the actions on the agenda. Every title that comes from the server is member-editable free text
// and goes through the sanitizing helpers, one field at a time.

/** Days between a Sitzung and the proposed next one, when the box "Nächste Sitzung vorschlagen" is ticked. */
internal const val NEXT_MEETING_DEFAULT_DAYS = 28

/** Debounce of the candidate lookup after a change of committee or date. */
internal const val PREDECESSOR_DEBOUNCE_MS = 300

/** What the "Ablauf" group of the creation form hands to [network.lapis.cloud.shared.domain.MeetingInput]. */
internal class MeetingFlowFields(
    private val predecessor: LapisField,
    private val otherBusiness: LapisField,
    private val nextMeeting: LapisField,
    private val nextAt: LocalDateTimeFields,
    private val committees: List<CommitteeDto>,
    private val committeeField: LapisField,
) {
    fun previousMeetingId(): String? = predecessor.value.takeIf { it.isNotBlank() }

    fun addOtherBusiness(): Boolean = otherBusiness.value == "true"

    fun nextProposedAt(): LocalDateTime? = if (nextMeeting.value == "true") nextAt.dateTimeOrNull() else null

    /** Back to the defaults of the chosen committee (after a Sitzung was created). */
    fun reset() {
        predecessor.setValue("")
        nextMeeting.reset()
        nextAt.reset()
        nextAt.setVisible(false)
        applyCommitteeDefault()
    }

    fun applyCommitteeDefault() {
        val checked = committees.find { it.id == committeeField.value }?.otherBusinessDefault ?: true
        (otherBusiness.control as CheckBox).value = checked
    }

    /** V1.9.397: the field a refusal of the server belongs to. */
    fun fieldFor(field: FormRefusalField): LapisField? =
        when (field) {
            FormRefusalField.PREVIOUS_MEETING -> predecessor
            FormRefusalField.NEXT_MEETING -> nextAt.date
            FormRefusalField.SUBSTITUTE -> null
            FormRefusalField.VALID_UNTIL -> null
        }

    /** V1.9.397: the candidates again after a refusal of the previous Sitzung, without a second announcement. */
    fun reloadCandidatesQuietly() {
        reloadCandidates?.invoke(predecessor.value) {}
    }

    /** Set by the form: reloads the candidates; the callback gets the new ones (null = lookup failed). */
    internal var reloadCandidates: ((chosen: String, done: (List<MeetingLinkDto>?) -> Unit) -> Unit)? = null

    internal var showHint: ((String) -> Unit)? = null

    /**
     * The server refused the creation with a conflict or a missing row while a previous Sitzung was chosen. The candidates are reloaded; only
     * when the chosen one is gone is the choice reset (it was taken by somebody else) -- otherwise the cause was something else and the choice
     * stays.
     */
    fun refusedPrevious() {
        val chosen = predecessor.value
        reloadCandidates?.invoke(chosen) { candidates ->
            // null = the lookup itself failed: that says nothing about the choice, so keep it
            if (candidates == null || candidates.any { it.id == chosen }) {
                showHint?.invoke(tr("Die Sitzung konnte nicht angelegt werden. Bitte prüfen Sie Ihre Angaben und versuchen Sie es erneut."))
            } else {
                predecessor.setValue("")
                showHint?.invoke(tr("Die gewählte vorige Sitzung ist nicht mehr verfügbar. Bitte wählen Sie neu."))
            }
        }
    }
}

/**
 * The "Ablauf" fieldset of the creation form: previous Sitzung (a select that is filled from the server for the chosen committee and date,
 * debounced, the newest candidate preselected), the "Sonstiges" box (default of the committee), the next-Sitzung box (reveals a required
 * date, default 28 days after the Sitzung). A change of committee or date resets a chosen previous Sitzung and says so in a status line.
 */
internal fun renderMeetingFlowFields(
    form: LapisForm,
    committees: List<CommitteeDto>,
    committeeField: LapisField,
    scheduledAt: LocalDateTimeFields,
): MeetingFlowFields {
    val fieldset = form.panel.tag(TAG.FIELDSET, className = "mb-3")
    fieldset.tag(TAG.LEGEND, content = tr("Ablauf"), className = "fs-6")

    val predecessor =
        form.selectField(
            label = tr("Vorige Sitzung"),
            options = listOf("" to tr("-- keine --")),
            value = "",
            hint = tr("Nur eine frühere, nicht abgesagte Sitzung desselben Gremiums ohne Nachfolger kommt in Frage."),
            host = fieldset,
        )
    val predecessorSelect = predecessor.control as Select
    val status = fieldset.div(className = "text-muted small mb-2") { setAttribute("role", "status") }

    val otherBusiness =
        form.checkField(
            label = tr("Punkt \"Sonstiges (ohne Beschlüsse)\" am Ende anfügen"),
            value = committees.find { it.id == committeeField.value }?.otherBusinessDefault ?: true,
            host = fieldset,
        )
    val nextMeeting =
        form.checkField(label = tr("Nächste Sitzung vorschlagen"), value = false, host = fieldset)
    val nextAt = form.localDateTimeFields(label = gettext("Termin der nächsten Sitzung"), host = fieldset)
    nextAt.setVisible(false)
    val nextInput = (nextMeeting.control as CheckBox).input
    nextInput.setAttribute("aria-expanded", "false")
    nextInput.setAttribute("aria-controls", "lapis-next-meeting-fields")

    var ticket = 0
    var lastCommittee = committeeField.value
    var lastAt = scheduledAt.dateTimeOrNull()

    fun showOptions(candidates: List<MeetingLinkDto>) {
        predecessorSelect.options =
            listOf("" to tr("-- keine --")) +
            untrustedOptions(candidates.map { it.id to "${formatDateTime(it.scheduledAt)} · ${it.title}" })
        predecessorSelect.disabled = false
    }

    suspend fun fetchCandidates(
        committeeId: String,
        at: LocalDateTime,
    ): List<MeetingLinkDto>? = guarded { rpcService<IGovernanceService>().listPredecessorCandidates(committeeId, at) }

    fun reloadAfterRefusal(
        chosen: String,
        done: (List<MeetingLinkDto>?) -> Unit,
    ) {
        val mine = ++ticket
        val committeeId = committeeField.value
        val at = scheduledAt.dateTimeOrNull() ?: return done(null)
        AppScope.launch {
            val candidates = fetchCandidates(committeeId, at)
            if (mine != ticket) return@launch
            if (candidates != null) {
                showOptions(candidates)
                if (candidates.any { it.id == chosen }) predecessor.setValue(chosen)
            }
            done(candidates)
        }
    }

    fun reload(resetChosen: Boolean) {
        val mine = ++ticket
        val hadChoice = predecessor.value.isNotBlank()
        if (resetChosen) predecessor.setValue("")
        val committeeId = committeeField.value
        val at = scheduledAt.dateTimeOrNull()
        if (committeeId.isBlank() || at == null) {
            predecessorSelect.options = listOf("" to tr("-- keine --"))
            predecessorSelect.disabled = true
            status.content = tr("Bitte zuerst Gremium und Termin wählen.")
            return
        }
        status.content = if (resetChosen && hadChoice) tr("Die Auswahl der vorigen Sitzung wurde zurückgesetzt.") else ""
        AppScope.launch {
            delay(PREDECESSOR_DEBOUNCE_MS.toLong())
            if (mine != ticket) return@launch
            val candidates = fetchCandidates(committeeId, at)
            if (mine != ticket) return@launch
            showOptions(candidates ?: emptyList())
            if (!candidates.isNullOrEmpty()) predecessor.setValue(candidates.first().id)
        }
    }

    committeeField.subscribe { id ->
        if (id != lastCommittee) {
            lastCommittee = id
            (otherBusiness.control as CheckBox).value = committees.find { it.id == id }?.otherBusinessDefault ?: true
            reload(resetChosen = true)
        }
    }
    scheduledAt.subscribe {
        val now = scheduledAt.dateTimeOrNull()
        if (now != lastAt) {
            lastAt = now
            reload(resetChosen = true)
        }
    }
    reload(resetChosen = false)

    nextMeeting.subscribe { checked ->
        val on = checked == "true"
        nextInput.setAttribute("aria-expanded", on.toString())
        nextAt.setVisible(on)
        if (on && nextAt.dateTimeOrNull() == null) {
            scheduledAt.dateTimeOrNull()?.let { start ->
                val proposal = LocalDateTime(start.date.plus(NEXT_MEETING_DEFAULT_DAYS, DateTimeUnit.DAY), start.time)
                nextAt.date.setDate(proposal.date)
                nextAt.time.setTime(proposal.time)
            }
        }
    }
    form.crossFieldRule(field = nextAt.date) {
        if (nextMeeting.value != "true") return@crossFieldRule FieldCheck.Ok
        val proposed =
            nextAt.dateTimeOrNull()
                ?: return@crossFieldRule FieldCheck.Invalid(gettext("Bitte geben Sie den Termin der nächsten Sitzung an."))
        val start = scheduledAt.dateTimeOrNull()
        if (start != null && proposed <= start) {
            FieldCheck.Invalid(gettext("Die nächste Sitzung muss nach dieser Sitzung liegen."))
        } else {
            FieldCheck.Ok
        }
    }

    val fields = MeetingFlowFields(predecessor, otherBusiness, nextMeeting, nextAt, committees, committeeField)
    fields.showHint = { message -> status.content = message }
    fields.reloadCandidates = { chosen, done -> reloadAfterRefusal(chosen, done) }
    return fields
}

/** The caller refused with a conflict or a missing row: when a previous Sitzung was chosen, reload and say so. */
internal fun MeetingFlowFields.onCreateRefused(e: Throwable): Boolean {
    if ((e is ConflictException || e is NotFoundException) && previousMeetingId() != null) {
        refusedPrevious()
        return true
    }
    return false
}

/** "Sitzungskette": links to the previous and the next Sitzung of the same committee, only the ones the server sent. */
internal fun renderMeetingChainNav(
    panel: SimplePanel,
    detail: MeetingDetailDto,
) {
    val previous = detail.previousMeeting
    val next = detail.nextMeeting
    if (previous == null && next == null) return
    val nav = panel.tag(TAG.NAV, className = "d-flex flex-wrap gap-3 small")
    nav.setAttribute("aria-label", resolvedAttributeText(gettext("Sitzungskette")))

    fun link(
        target: MeetingLinkDto,
        prefix: String,
    ) {
        val box = nav.div()
        box.add(io.kvision.html.Span(prefix))
        val anchor =
            Link(
                label = sanitizeUntrustedI18nText(" ${target.title} (${formatDateTime(target.scheduledAt)})"),
                url = "#${detailRoute(Routes.MEETINGS, target.id)}",
            )
        box.add(anchor)
    }
    previous?.let { link(it, tr("Vorige Sitzung:")) }
    next?.let { link(it, tr("Nächste Sitzung:")) }
}

/** The badge text of "Sonstiges". */
internal fun otherBusinessBadgeText(): String = tr("ohne Beschlüsse")

/** The title the template shows for the "Sonstiges" point (the server fixes the stored title). */
internal fun otherBusinessTemplateTitle(): String = tr("Sonstiges (ohne Beschlüsse)")

internal fun AgendaItemDto.isOtherBusiness(): Boolean = kind == AgendaItemKind.OTHER_BUSINESS

/** The agenda actions of the chain: add a point for the next Sitzung, and append "Sonstiges" again. Only for those who manage the Sitzung. */
internal fun renderMeetingChainActions(
    panel: SimplePanel,
    detail: MeetingDetailDto,
    onChanged: () -> Unit,
) {
    if (detail.canAppendOtherBusiness) {
        val button = panel.actionButton(ActionIcon.ADD, tr("Punkt Sonstiges wieder anfügen"), ButtonStyle.OUTLINESECONDARY)
        button.onClick {
            runGuardedAction(button) {
                val result = guardedRefusable { rpcService<IGovernanceService>().appendOtherBusinessItem(detail.meeting.id) }
                if (result != null) {
                    notifySuccess(tr("Der Punkt Sonstiges wurde angefügt."))
                    onChanged()
                }
            }
        }
    }
    if (detail.canAddNextMeetingItem) {
        val actionSlot = panel.div(className = "mt-2")
        val formHost = panel.vPanel(spacing = 4)
        collapsibleCreateForm<Nothing>(
            actionSlot,
            formHost,
            tr("Punkt für die nächste Sitzung hinzufügen"),
            "lapis-add-next-meeting-item",
        ) { _, close ->
            renderAddNextMeetingItemForm(this, detail, close, onChanged)
        }
    }
}

private fun renderAddNextMeetingItemForm(
    panel: SimplePanel,
    detail: MeetingDetailDto,
    collapse: (saved: Boolean) -> Unit,
    onChanged: () -> Unit,
): FormSnapshot {
    val formPanel = panel.vPanel(spacing = 4) { addCssClasses("border-top pt-2 mt-2") }
    val form = formPanel.lapisForm()
    val proposal =
        LocalDateTime(
            detail.meeting.scheduledAt.date
                .plus(NEXT_MEETING_DEFAULT_DAYS, DateTimeUnit.DAY),
            detail.meeting.scheduledAt.time,
        )
    val atField = form.localDateTimeFields(label = gettext("Termin der nächsten Sitzung"), value = proposal, required = true)
    form.crossFieldRule(field = atField.date) {
        val chosen = atField.dateTimeOrNull()
        if (chosen != null && chosen <= detail.meeting.scheduledAt) {
            FieldCheck.Invalid(gettext("Die nächste Sitzung muss nach dieser Sitzung liegen."))
        } else {
            FieldCheck.Ok
        }
    }
    val addButton = newActionButton(ActionIcon.ADD, tr("Hinzufügen"), ButtonStyle.OUTLINEPRIMARY)
    form.buttons(primary = addButton, cancel = collapseCancelButton(collapse))
    addButton.onClick {
        form.submit(addButton) {
            val result =
                guarded {
                    rpcService<IMeetingSeriesService>().addNextMeetingItem(
                        detail.meeting.id,
                        NextMeetingItemInput(nextSittingAt = checkNotNull(atField.dateTimeOrNull())),
                    )
                }
            if (result != null) {
                notifySuccess(tr("Der Punkt für die nächste Sitzung wurde hinzugefügt."))
                collapse(true)
                onChanged()
            }
        }
    }
    return form.snapshot()
}

/** "Beschluss umsetzen" for a "next meeting" item whose decision is not applied yet (the server checks the adopted resolution). */
internal fun Container.nextMeetingApplyButton(
    item: AgendaItemDto,
    onChanged: () -> Unit,
) {
    if (item.kind != AgendaItemKind.NEXT_MEETING || item.nextMeetingOutcome != null) return
    val label = sanitizeUntrustedI18nText(gettext("Beschluss zu „%1“ umsetzen", item.title))
    val button = tableActionButton(ActionIcon.SAVE, label, ButtonStyle.OUTLINEPRIMARY)
    button.onClick {
        runGuardedAction(button) {
            val result = guarded { rpcService<IMeetingSeriesService>().applyNextMeetingDecision(item.id) }
            if (result != null) {
                notifySuccess(tr("Der Beschluss zur nächsten Sitzung wurde umgesetzt."))
                onChanged()
            }
        }
    }
}
