package network.lapis.cloud.client

import io.kvision.core.Container
import io.kvision.form.check.CheckBox
import io.kvision.html.ButtonStyle
import io.kvision.html.Span
import io.kvision.html.div
import io.kvision.html.h2
import io.kvision.html.h3
import io.kvision.html.link
import io.kvision.html.p
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import io.kvision.panel.hPanel
import io.kvision.panel.vPanel
import io.kvision.table.HeaderCell
import io.kvision.table.Scope
import io.kvision.table.cell
import io.kvision.table.row
import kotlinx.browser.window
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.AgendaItemKind
import network.lapis.cloud.shared.domain.CommitteeDto
import network.lapis.cloud.shared.domain.CommitteeMembershipDto
import network.lapis.cloud.shared.domain.MeetingDto
import network.lapis.cloud.shared.domain.MeetingFormat
import network.lapis.cloud.shared.domain.MeetingSeriesDto
import network.lapis.cloud.shared.domain.MeetingSeriesStatus
import network.lapis.cloud.shared.domain.MemberPickDto
import network.lapis.cloud.shared.rpc.IGovernanceService
import network.lapis.cloud.shared.rpc.IMeetingSeriesService

/*
 * V1.9.373 -- the page of ONE meeting series (`/meeting-series/:id`) and the page to set one up (`/meeting-series/new?committee=<uuid>`).
 * The committee page only carries a short card ([renderMeetingSeriesSummary]); the series is a record of its own (record-lists rule), reached
 * by a link. The client shows and offers; the server decides: every write is checked there (committee leadership or BOARD/ADMIN, the instance
 * switch, the one-running-series rule), and a refusal arrives as a toast (Kilua RPC transmits only the exception type, never the server text).
 * Rhythm sentence and next slot are the server's ([MeetingSeriesDto.ruleSentence], [MeetingSeriesDto.nextSlot]) -- the page rebuilds from the DTO
 * after every save and never computes them itself.
 */

/** What a series page needs to know about the committee and the viewer. */
internal class SeriesContext(
    val committee: CommitteeDto,
    val roster: List<CommitteeMembershipDto>,
    val canManage: Boolean,
)

/** Which parts of the page hold unsaved input (read by the leave guard and the back button). */
internal class SeriesDirty {
    var form: () -> Boolean = { false }
    var items: () -> Boolean = { false }

    /** The template items as typed right now, and the draft a rebuild of the page carries over (a reload must not drop unsaved item edits). */
    var currentItems: () -> List<TemplateItemDraft> = { emptyList() }
    var carriedItems: List<TemplateItemDraft>? = null

    fun any(): Boolean = form() || items()
}

/** The route of the series page of [seriesId]. */
internal fun meetingSeriesRoute(seriesId: String): String = detailRoute(Routes.MEETING_SERIES, seriesId)

/** The route of the "new series" page for [committeeId] (an id that is not UUID-shaped is left out; the page then leads back to the list). */
internal fun newMeetingSeriesRoute(committeeId: String): String =
    "${Routes.MEETING_SERIES_NEW}?committee=${if (looksLikeUuid(committeeId)) committeeId.trim() else ""}"

private suspend fun loadSeriesContext(committeeId: String): SeriesContext? {
    val session = AppState.session ?: return null
    val committees = guarded { rpcService<IGovernanceService>().listCommittees(activeOnly = false) } ?: return null
    val committee = committees.find { it.id == committeeId } ?: return null
    val roster = guarded { rpcService<IGovernanceService>().listCommitteeMembers(committeeId, activeOnly = true) }.orEmpty()
    val isBoardOrAdmin = AppState.hasRole(AccountRole.BOARD, AccountRole.ADMIN)
    return SeriesContext(
        committee = committee,
        roster = roster,
        canManage = GovernanceAuthzUi.canManageCommittee(isBoardOrAdmin, session.memberId, committeeId, roster),
    )
}

private fun meetingSeriesEnabledNow(): Boolean = AppState.session?.meetingSeriesEnabled == true

internal fun meetingSeriesStatusLabel(status: MeetingSeriesStatus): String =
    when (status) {
        MeetingSeriesStatus.ACTIVE -> tr("Aktiv")
        MeetingSeriesStatus.PAUSED -> tr("Pausiert")
        MeetingSeriesStatus.ENDED -> tr("Beendet")
    }

internal fun meetingSeriesStatusColor(status: MeetingSeriesStatus): String =
    when (status) {
        MeetingSeriesStatus.ACTIVE -> "success"
        MeetingSeriesStatus.PAUSED -> "warning"
        MeetingSeriesStatus.ENDED -> "secondary"
    }

/**
 * The status badge of the invitation of one Sitzung (always with text, colour is never the only signal). Returns `null` and adds nothing when
 * [invitationDeadlineState] has nothing to say.
 */
internal fun Container.invitationDeadlineBadge(
    meeting: MeetingDto,
    today: LocalDate,
): Span? {
    val state = invitationDeadlineState(meeting, today) ?: return null
    val deadline = meeting.noticeDeadline ?: return null
    return when (state) {
        InvitationDeadlineState.RECORDED -> statusBadge(tr("Einladung vermerkt"), "success")
        InvitationDeadlineState.OVERDUE -> statusBadge(gettext("Einladung überfällig seit %1", formatDate(deadline)), "danger")
        InvitationDeadlineState.DUE -> statusBadge(gettext("Einladung bis %1", formatDate(deadline)), "warning")
        InvitationDeadlineState.OPEN -> statusBadge(gettext("Ladungsfrist: %1", formatDate(deadline)), "secondary")
    }
}

private fun problemText(problem: MeetingSeriesFieldProblem): String =
    when (problem) {
        MeetingSeriesFieldProblem.TITLE_LENGTH -> gettext("Die Titelvorlage muss 1 bis %1 Zeichen lang sein.", MEETING_SERIES_TITLE_MAX)
        MeetingSeriesFieldProblem.START_MISSING -> tr("Bitte geben Sie den ersten Termin an.")
        MeetingSeriesFieldProblem.START_NOT_FUTURE -> tr("Der erste Termin muss in der Zukunft liegen.")
        MeetingSeriesFieldProblem.RULE_MISSING -> tr("Bitte wählen Sie einen Turnus.")
        MeetingSeriesFieldProblem.END_BEFORE_START -> tr("Das Ende der Reihe darf nicht vor dem ersten Termin liegen.")
        MeetingSeriesFieldProblem.LEAD_RANGE ->
            gettext("Der Vorlauf muss %1 bis %2 Tage betragen.", MEETING_SERIES_LEAD_MIN, MEETING_SERIES_LEAD_MAX)
        MeetingSeriesFieldProblem.NOTICE_RANGE -> gettext("Die Ladungsfrist muss 0 bis %1 Tage betragen.", MEETING_SERIES_NOTICE_MAX)
        MeetingSeriesFieldProblem.NOTICE_LONGER_THAN_LEAD -> tr("Die Ladungsfrist darf nicht länger sein als der Vorlauf.")
        MeetingSeriesFieldProblem.REMINDER_RANGE -> gettext("Die Erinnerung muss 0 bis %1 Tage betragen.", MEETING_SERIES_REMINDER_MAX)
        MeetingSeriesFieldProblem.REMINDER_LONGER_THAN_LEAD -> tr("Die Erinnerung darf nicht früher liegen als der Vorlauf.")
        MeetingSeriesFieldProblem.LOCATION_LENGTH -> gettext("Der Ort darf höchstens %1 Zeichen lang sein.", MEETING_SERIES_LOCATION_MAX)
        MeetingSeriesFieldProblem.MOTION_DEADLINE_RANGE ->
            gettext("Die Antragsfrist muss 1 bis %1 Tage betragen.", MEETING_SERIES_MOTION_DEADLINE_MAX)
        MeetingSeriesFieldProblem.MOTION_DEADLINE_LONGER_THAN_LEAD -> tr("Die Antragsfrist darf nicht länger sein als der Vorlauf.")
        MeetingSeriesFieldProblem.AUTO_BUFFER_RANGE ->
            gettext("Der Puffer muss 0 bis %1 Tage betragen.", MEETING_SERIES_AUTO_BUFFER_MAX)
        MeetingSeriesFieldProblem.AUTO_REQUIRES_NOTICE -> tr("Der automatische Versand braucht eine Ladungsfrist.")
        MeetingSeriesFieldProblem.AUTO_BUFFER_EXCEEDS_LEAD ->
            tr(
                "Ladungsfrist und Puffer dürfen zusammen nicht länger sein als der Vorlauf.",
            )
    }

// ------------------------------------------------------------------------------------------------------------------ page: new series

/** `/meeting-series/new?committee=<uuid>` -- sets up the series of one committee. A missing or malformed committee id leads back to the list. */
internal fun renderMeetingSeriesNewPage(
    container: SimplePanel,
    committeeId: String?,
) {
    val root = container.pageShell(PageWidth.WIDE, spacing = 14)
    val validId = committeeIdFromQuery(committeeId)
    val dirty = SeriesDirty()
    root.overviewBackButton(
        listRoute = validId?.let { detailRoute(Routes.COMMITTEES, it) } ?: Routes.COMMITTEES,
        label = tr("Zum Gremium"),
        isDirty = dirty::any,
    )
    if (validId == null) {
        root.p(tr("Bitte öffnen Sie die Einrichtung über die Seite des Gremiums."))
        return
    }
    root.leaveGuard(dirty::any)
    val loading = root.p(tr("Wird geladen …"))
    AppScope.launch {
        val context = loadSeriesContext(validId)
        root.remove(loading)
        if (context == null) {
            root.p(tr("Dieses Gremium wurde nicht gefunden."))
            return@launch
        }
        root.pageHeader(sanitizeUntrustedI18nText(gettext("Neue Sitzungsreihe: %1", context.committee.name)))
        if (!meetingSeriesEnabledNow()) {
            root.seriesSwitchOffNote()
            return@launch
        }
        if (!context.canManage) {
            root.p(tr("Nur die Leitung des Gremiums, der Vorstand und die Administration können eine Sitzungsreihe einrichten."))
            return@launch
        }
        val existing = guarded { rpcService<IMeetingSeriesService>().listMeetingSeries(validId) }
        if (existing != null && existing.any { it.status != MeetingSeriesStatus.ENDED }) {
            root.p(tr("Für dieses Gremium gibt es bereits eine Sitzungsreihe. Pro Gremium ist nur eine nicht beendete Reihe möglich."))
            val running = existing.first { it.status != MeetingSeriesStatus.ENDED }
            root.link(tr("Zur Sitzungsreihe"), url = "#${meetingSeriesRoute(running.id)}")
            return@launch
        }
        val host = root.formSection {}
        buildSeriesForm(host, context, existing = null, dirty = dirty) { saved ->
            // The page now belongs to the saved series: address and content follow it (no history entry for the form).
            runCatching { window.history.replaceState(null, "", "#${meetingSeriesRoute(saved.id)}") }
            container.removeAll()
            renderMeetingSeriesDetailPage(container, saved.id)
        }
    }
}

// ------------------------------------------------------------------------------------------------------------------ page: one series

/** `/meeting-series/:id` -- the series with its settings, template items, status actions and the Sitzungen it created. */
internal fun renderMeetingSeriesDetailPage(
    container: SimplePanel,
    seriesId: String,
) {
    val dirty = SeriesDirty()
    var committeeId: String? = null
    lateinit var section: DataSection
    section =
        container.detailPage(
            listRoute = Routes.COMMITTEES,
            load = { rpcService<IMeetingSeriesService>().getMeetingSeries(seriesId) },
            notFoundText = tr("Diese Sitzungsreihe wurde nicht gefunden."),
            backLabel = tr("Zum Gremium"),
            isDirty = dirty::any,
            backRoute = { committeeId?.let { detailRoute(Routes.COMMITTEES, it) } ?: Routes.COMMITTEES },
        ) { body, series ->
            committeeId = series.committeeId
            body.leaveGuard(dirty::any)
            buildSeriesDetail(body, series, dirty) { section.reload() }
        }
}

private fun Container.seriesSwitchOffNote() {
    val note = div(className = "alert alert-warning mb-0")
    note.setAttribute("role", "note")
    note.content =
        tr(
            "Die Sitzungsreihen sind in dieser Organisation ausgeschaltet. Bestehende Reihen planen keine neuen Sitzungen, und Änderungen sind nicht möglich.",
        )
    if (AppState.hasRole(AccountRole.ADMIN)) {
        link(tr("Zu den Organisationseinstellungen"), url = "#${Routes.ORGANIZATION}?section=sitzungsreihen")
    }
}

private fun buildSeriesDetail(
    body: SimplePanel,
    series: MeetingSeriesDto,
    dirty: SeriesDirty,
    reloadPage: () -> Unit,
) {
    // A reload rebuilds the whole page from the DTO: unsaved template-item edits are carried over, never dropped silently.
    val reload = {
        if (dirty.items()) dirty.carriedItems = dirty.currentItems()
        reloadPage()
    }
    val host = body.vPanel(spacing = 12)
    val loading = host.p(tr("Wird geladen …"))
    AppScope.launch {
        val context = loadSeriesContext(series.committeeId)
        host.remove(loading)
        if (context == null) {
            host.p(tr("Dieses Gremium wurde nicht gefunden."))
            return@launch
        }
        val switchOn = meetingSeriesEnabledNow()
        val editable = context.canManage && switchOn && series.status != MeetingSeriesStatus.ENDED
        host.pageHeader(sanitizeUntrustedI18nText(gettext("Sitzungsreihe: %1", series.titleTemplate)))
        val facts = host.hPanel(spacing = 8) { addCssClasses("align-items-center flex-wrap") }
        facts.statusBadge(meetingSeriesStatusLabel(series.status), meetingSeriesStatusColor(series.status))
        if (!switchOn) facts.statusBadge(tr("Planung ausgeschaltet"), "warning")
        facts.div(sanitizeUntrustedI18nText(gettext("Gremium: %1", context.committee.name))) { addCssClasses("text-muted small") }
        if (!switchOn) host.seriesSwitchOffNote()

        renderSeriesFacts(host, series, context)
        if (editable) {
            host.h2(tr("Einstellungen")) { addCssClass("h5") }
            buildSeriesForm(host.formSection {}, context, existing = series, dirty = dirty) { reload() }
        }
        renderSeriesTemplateItems(host, series, editable, dirty, reload)
        if (editable) renderSeriesStatusActions(host, series, reload)
        renderSeriesMeetings(host, series)
    }
}

private fun renderSeriesFacts(
    host: SimplePanel,
    series: MeetingSeriesDto,
    context: SeriesContext,
) {
    val box = host.vPanel(spacing = 2)
    if (series.ruleSentence.isNotBlank()) box.div(gettext("Turnus: %1", series.ruleSentence))
    val next = series.nextSlot
    if (series.status == MeetingSeriesStatus.ACTIVE) {
        box.div(
            if (next !=
                null
            ) {
                gettext("Nächste Sitzung: %1", formatDateTime(next))
            } else {
                tr("Nächste Sitzung: noch kein Termin im Planungszeitraum")
            },
        )
    }
    series.endsOn?.let { box.div(gettext("Reihe endet am: %1", formatDate(it))) }
    box.div(gettext("Vorlauf: %1 Tage", series.leadDays))
    series.noticeDays?.let { box.div(gettext("Ladungsfrist: %1 Tage", it)) }
    series.motionDeadlineDays?.let { box.div(gettext("Antragsfrist: %1 Tage", it)) }
    if (series.autoInvitationEnabled) {
        val mailReady = AppState.session?.meetingInvitationMailReady == true
        box.div(
            if (mailReady) {
                gettext("Automatischer Versand: %1 Tage vor dem Ende der Ladungsfrist", series.autoInvitationBufferDays)
            } else {
                tr("Automatischer Versand: ruht, weil der Einladungsversand per E-Mail auf dieser Instanz ausgeschaltet ist")
            },
        )
    }
    box.div(gettext("Erinnerung: %1 Tage vor der Ladungsfrist", series.reminderDays))
    series.defaultLocation?.takeIf { it.isNotBlank() }?.let { box.div(sanitizeUntrustedI18nText(gettext("Ort: %1", it))) }
    box.div(gettext("Format: %1", meetingFormatLabel(series.defaultFormat)))
    nameOfMember(context, series.defaultChairMemberId)?.let { box.div(sanitizeUntrustedI18nText(gettext("Sitzungsleitung: %1", it))) }
    nameOfMember(
        context,
        series.defaultMinuteTakerMemberId,
    )?.let { box.div(sanitizeUntrustedI18nText(gettext("Protokollführung: %1", it))) }
}

private fun nameOfMember(
    context: SeriesContext,
    memberId: String?,
): String? = memberId?.let { id -> context.roster.firstOrNull { it.memberId == id }?.memberDisplayName }

// ------------------------------------------------------------------------------------------------------------------ the settings form

private fun buildSeriesForm(
    host: SimplePanel,
    context: SeriesContext,
    existing: MeetingSeriesDto?,
    dirty: SeriesDirty,
    onSaved: (MeetingSeriesDto) -> Unit,
) {
    val form = host.lapisForm()
    val title =
        form.textField(
            label = tr("Titelvorlage"),
            value = existing?.titleTemplate,
            required = true,
            hint = tr("Bei jeder Sitzung wird das Datum an den Titel angehängt."),
        )
    val example = form.panel.div { addCssClasses("text-muted small") }
    val start = form.localDateTimeFields(label = gettext("Erster Termin"), value = existing?.dtstart, required = true)
    val picker =
        renderMeetingSeriesRulePicker(
            root = form.panel,
            startProvider = { start.dateTimeOrNull() },
            subscribeStart = { handler -> start.subscribe(handler) },
            initial = existing?.rule,
        )
    val endsOn = form.localDateField(label = tr("Ende der Reihe (optional)"), value = existing?.endsOn)
    val lead =
        form.textField(
            label = tr("Vorlauf in Tagen"),
            value = (existing?.leadDays ?: DEFAULT_LEAD_DAYS).toString(),
            required = true,
            hint = tr("So viele Tage vor dem Termin legt das System die Sitzung an."),
        )
    val notice =
        form.textField(
            label = tr("Ladungsfrist in Tagen (optional)"),
            value = existing?.noticeDays?.toString(),
            hint = tr("Spätestens so viele Tage vor der Sitzung muss die Einladung versandt sein. Leer lassen, wenn es keine Frist gibt."),
        )
    val reminder =
        form.textField(
            label = tr("Erinnerung in Tagen"),
            value = (existing?.reminderDays ?: DEFAULT_REMINDER_DAYS).toString(),
            required = true,
            hint = tr("So viele Tage vor der Ladungsfrist erinnert das System die Leitung."),
        )
    val motionDeadline =
        form.textField(
            label = tr("Antragsfrist in Tagen (optional)"),
            value = existing?.motionDeadlineDays?.toString(),
            hint =
                tr(
                    "Bis zu diesem Tag vor der Sitzung können Hauptanträge regulär terminiert werden (der Stichtag zählt noch mit). Danach geht es nur noch als Dringlichkeitsantrag mit Begründung. Änderungsanträge sind ausgenommen. Leer lassen, wenn es keine Frist gibt.",
                ),
        )
    form.panel.h3(tr("Automatischer Versand der Einladung")) { addCssClass("h6") }
    val mailReady = AppState.session?.meetingInvitationMailReady == true
    val autoSwitch =
        form.checkField(
            label = tr("Einladung automatisch per E-Mail versenden"),
            value = existing?.autoInvitationEnabled ?: false,
            hint =
                tr(
                    "Das System versendet die Einladung an die Mitglieder des Gremiums selbst, einige Tage vor dem Ende der Ladungsfrist. Es sendet nie nach der Ladungsfrist und nie ein zweites Mal.",
                ),
            init = { box ->
                box.input.setAttribute("role", "switch")
            },
        )
    val autoBuffer =
        form.textField(
            label = tr("Puffer in Tagen"),
            value = (existing?.autoInvitationBufferDays ?: MEETING_SERIES_AUTO_BUFFER_DEFAULT).toString(),
            hint = tr("So viele Tage vor dem Ende der Ladungsfrist versendet das System die Einladung. Dazwischen bleibt Zeit zum Prüfen."),
        )
    val autoBlockReason = form.panel.div { addCssClasses("text-muted small") }
    autoBlockReason.setAttribute("id", "lapis-series-auto-block")
    val autoSentence = form.panel.div { addCssClasses("small") }
    autoSentence.setAttribute("aria-live", "polite")
    val autoWarning = form.panel.div { addCssClasses("alert alert-warning small mb-0") }
    autoWarning.setAttribute("aria-live", "polite")
    val location = form.textField(label = tr("Ort"), value = existing?.defaultLocation)
    val format =
        form.selectField(
            label = tr("Format"),
            options = MeetingFormat.entries.map { it.name to meetingFormatLabel(it) },
            value = (existing?.defaultFormat ?: MeetingFormat.IN_PERSON).name,
            required = true,
        )
    val search = committeeCandidateSearch(context.committee.id)

    fun pickOf(id: String?): MemberPickDto? = id?.let { MemberPickDto(it, nameOfMember(context, it) ?: tr("Bisher gewählte Person")) }
    val chair =
        form.remoteMemberPickerField(
            label = tr("Sitzungsleitung"),
            search = search,
            initial = pickOf(existing?.defaultChairMemberId),
        )
    val minuteTaker =
        form.remoteMemberPickerField(
            label = tr("Protokollführung"),
            search = search,
            initial = pickOf(existing?.defaultMinuteTakerMemberId),
        )

    fun refreshExample() {
        val date = start.dateTimeOrNull()?.date
        val template = title.value.trim()
        example.content =
            if (template.isEmpty() || date == null) {
                ""
            } else {
                sanitizeUntrustedI18nText(gettext("Beispiel: %1", meetingSeriesTitleExample(template, date)))
            }
    }
    title.subscribe { refreshExample() }
    start.subscribe { refreshExample() }
    refreshExample()

    // The switch is disabled -- with its reason in text, reachable by the screen reader -- while the mail is not set up (a) or there is no notice period (b).
    fun refreshAuto() {
        val notice =
            notice.value
                .trim()
                .toIntOrNull()
                ?.takeIf { it in 0..MEETING_SERIES_NOTICE_MAX }
        val block = autoInvitationBlock(ready = mailReady, noticeDays = notice)
        val checkBox = autoSwitch.control as io.kvision.form.check.CheckBox
        checkBox.disabled = block != null
        // Only a missing notice period switches it off; "mail not set up" keeps a saved value (saving must never reset a setting).
        if (block == AutoInvitationBlock.NO_NOTICE && checkBox.value) checkBox.value = false
        val reason =
            when (block) {
                AutoInvitationBlock.MAIL_NOT_READY ->
                    tr(
                        "Nicht verfügbar: Der Einladungsversand per E-Mail ist auf dieser Instanz nicht eingerichtet. Die Administration schaltet ihn auf der Seite Organisation ein.",
                    )
                AutoInvitationBlock.NO_NOTICE -> tr("Nicht verfügbar: Tragen Sie zuerst eine Ladungsfrist ein.")
                null -> ""
            }
        autoBlockReason.content = reason
        checkBox.input.setAttribute("aria-describedby", if (block != null) "lapis-series-auto-block" else "")
        val on = checkBox.value && block != AutoInvitationBlock.NO_NOTICE
        val buffer = autoBuffer.value.trim().toIntOrNull()
        val slot = (start.dateTimeOrNull() ?: existing?.nextSlot)?.date
        autoSentence.content =
            if (on && notice != null && buffer != null && buffer in 0..MEETING_SERIES_AUTO_BUFFER_MAX && slot != null) {
                gettext(
                    "Beispiel: Bei einer Sitzung am %1 versendet das System die Einladung am %2.",
                    formatDate(slot),
                    formatDate(autoInvitationSendDate(slot, notice, buffer)),
                )
            } else {
                ""
            }
        val motion = motionDeadline.value.trim().toIntOrNull()
        autoWarning.content =
            if (motionDeadlineAfterSend(motion, notice, buffer ?: 0, on)) {
                tr(
                    "Achtung: Die Antragsfrist endet erst nach dem automatischen Versand. Später eingegangene Anträge stehen dann nicht in der Einladung.",
                )
            } else {
                ""
            }
        autoWarning.visible = autoWarning.content?.isNotEmpty() == true
    }
    notice.subscribe { refreshAuto() }
    autoBuffer.subscribe { refreshAuto() }
    motionDeadline.subscribe { refreshAuto() }
    start.subscribe { refreshAuto() }
    (autoSwitch.control as io.kvision.form.check.CheckBox).subscribe { refreshAuto() }
    refreshAuto()

    val save =
        newActionButton(
            ActionIcon.SAVE,
            if (existing == null) tr("Sitzungsreihe anlegen") else tr("Einstellungen speichern"),
            ButtonStyle.PRIMARY,
        )
    form.buttons(primary = save)

    val snapshot = form.snapshot()

    fun fingerprint(): List<String> = snapshot.values() + picker.stateFingerprint()
    val baseline = fingerprint()
    dirty.form = { fingerprint() != baseline }

    fun fieldOf(field: MeetingSeriesField): LapisField? =
        when (field) {
            MeetingSeriesField.TITLE -> title
            MeetingSeriesField.START -> start.date
            MeetingSeriesField.END_DATE -> endsOn
            MeetingSeriesField.LEAD_DAYS -> lead
            MeetingSeriesField.NOTICE_DAYS -> notice
            MeetingSeriesField.REMINDER_DAYS -> reminder
            MeetingSeriesField.LOCATION -> location
            MeetingSeriesField.MOTION_DEADLINE_DAYS -> motionDeadline
            MeetingSeriesField.AUTO_BUFFER_DAYS -> autoBuffer
            MeetingSeriesField.RULE -> null
        }

    save.onClick {
        form.submit(save) {
            val state =
                MeetingSeriesFormState(
                    titleTemplate = title.value,
                    dtstart = start.dateTimeOrNull(),
                    rule = picker.currentRule(),
                    endsOn = endsOn.localDateOrNull(),
                    leadDays = lead.value,
                    noticeDays = notice.value,
                    reminderDays = reminder.value,
                    location = location.value,
                    format = MeetingFormat.valueOf(format.value),
                    chairMemberId = chair.value.takeIf { it.isNotBlank() },
                    minuteTakerMemberId = minuteTaker.value.takeIf { it.isNotBlank() },
                    minorityQuorumPercent = existing?.minorityQuorumPercent,
                    minorityDeadlineDays = existing?.minorityDeadlineDays,
                    termElectionLeadDays = existing?.termElectionLeadDays,
                    quorumReliefOnRepeat = existing?.quorumReliefOnRepeat ?: false,
                    motionDeadlineDays = motionDeadline.value,
                    autoInvitationEnabled = autoSwitch.value == "true",
                    autoBufferDays = autoBuffer.value,
                )
            val errors = validateMeetingSeriesForm(state, organizationNow(), requireFutureStart = existing == null)
            if (errors.isNotEmpty()) {
                errors.forEach { error -> fieldOf(error.field)?.showError(problemText(error.problem)) }
                fieldOf(errors.first().field)?.focus()
                form.showFormError(errors.joinToString(" ") { problemText(it.problem) })
                return@submit
            }
            val input = buildMeetingSeriesInput(context.committee.id, state) ?: return@submit
            val saved =
                guarded {
                    if (existing == null) {
                        rpcService<IMeetingSeriesService>().createMeetingSeries(input)
                    } else {
                        rpcService<IMeetingSeriesService>().updateMeetingSeries(existing.id, input)
                    }
                }
            if (saved != null) {
                dirty.form = { false }
                notifySuccess(
                    if (existing ==
                        null
                    ) {
                        tr("Die Sitzungsreihe wurde angelegt.")
                    } else {
                        tr("Die Einstellungen wurden gespeichert.")
                    },
                )
                onSaved(saved)
            }
        }
    }
}

private const val DEFAULT_LEAD_DAYS = 14
private const val DEFAULT_REMINDER_DAYS = 3

// ------------------------------------------------------------------------------------------------------------------ template items

private fun renderSeriesTemplateItems(
    host: SimplePanel,
    series: MeetingSeriesDto,
    editable: Boolean,
    dirty: SeriesDirty,
    reload: () -> Unit,
) {
    host.h2(tr("Vorlagepunkte")) { addCssClass("h5") }
    host.p(tr("Diese Tagesordnungspunkte stehen in jeder Sitzung der Reihe von Anfang an."), className = "text-muted small mb-0")
    val savedItems = series.templateItems.sortedBy { it.position }.map { TemplateItemDraft(it.title, it.description.orEmpty(), it.kind) }
    var items = dirty.carriedItems ?: savedItems
    dirty.carriedItems = null
    // V1.9.386: "Sonstiges" as the last template point (the server keeps it last and fixes its title).
    var otherBusinessBox: LapisField? = null
    if (editable) {
        val flowForm = host.lapisForm()
        otherBusinessBox =
            flowForm.checkField(
                label = tr("Am Ende den Punkt \"Sonstiges (ohne Beschlüsse)\" anfügen"),
                value = items.any { it.kind == AgendaItemKind.OTHER_BUSINESS },
            )
    }
    val tableHost = host.vPanel(spacing = 6)
    val counter = host.div { addCssClasses("text-muted small") }
    val saveButtonHost = host.vPanel(spacing = 4)
    dirty.items = { items != savedItems }
    dirty.currentItems = { items }

    fun refreshCounter() {
        counter.content = gettext("%1 von %2 Vorlagepunkten", items.size, MEETING_SERIES_MAX_TEMPLATE_ITEMS)
    }

    lateinit var rebuild: () -> Unit

    fun change(next: List<TemplateItemDraft>) {
        items = next
        rebuild()
    }

    rebuild = {
        tableHost.removeAll()
        refreshCounter()
        (otherBusinessBox?.control as? CheckBox)?.let { box ->
            val has = items.any { it.kind == AgendaItemKind.OTHER_BUSINESS }
            if (box.value != has) box.value = has
        }
        if (items.isEmpty()) {
            tableHost.p(tr("Noch keine Vorlagepunkte."), className = "mb-0")
        } else {
            val headers =
                buildList {
                    add(TableHeader(tr("Nr.")))
                    add(TableHeader(tr("Titel")))
                    add(TableHeader(tr("Beschreibung")))
                    if (editable) add(TableHeader(tr("Aktionen")))
                }
            val table = tableHost.standardTable(headers)
            table.caption = tr("Vorlagepunkte")
            table.addCssClass(REPORT_CAPTION_HIDDEN_CLASS)
            items.forEachIndexed { index, item ->
                table.row {
                    textCell(index + 1)
                    val titleCell = HeaderCell(scope = Scope.ROW) { addCssClass("fw-normal") }
                    add(titleCell)
                    titleCell.content = sanitizeUntrustedI18nText(item.title)
                    textCell(item.description)
                    if (editable) {
                        cell {
                            actionGroup {
                                val name = sanitizeUntrustedI18nText(item.title)
                                val up = tableActionButton(ActionIcon.MOVE_UP, resolvedAttributeText(gettext("„%1“ nach oben", name)))
                                val down = tableActionButton(ActionIcon.MOVE_DOWN, resolvedAttributeText(gettext("„%1“ nach unten", name)))
                                val remove =
                                    tableActionButton(
                                        ActionIcon.REMOVE,
                                        resolvedAttributeText(gettext("„%1“ entfernen", name)),
                                        ButtonStyle.OUTLINEDANGER,
                                    )
                                if (index == 0) up.setAttribute("aria-disabled", "true")
                                if (index == items.size - 1) down.setAttribute("aria-disabled", "true")
                                up.onClick { if (index > 0) change(moveListItem(items, index, -1)) }
                                down.onClick { if (index < items.size - 1) change(moveListItem(items, index, 1)) }
                                remove.onClick { change(items.filterIndexed { i, _ -> i != index }) }
                            }
                        }
                    }
                }
            }
        }
        saveButtonHost.removeAll()
        if (editable && items != savedItems) {
            val save = saveButtonHost.actionButton(ActionIcon.SAVE, tr("Vorlagepunkte speichern"), style = ButtonStyle.PRIMARY)
            save.onClick {
                runGuardedAction(save) {
                    val saved = guarded { rpcService<IMeetingSeriesService>().setMeetingSeriesTemplateItems(series.id, items.toInputs()) }
                    if (saved != null) {
                        dirty.items = { false }
                        notifySuccess(tr("Die Vorlagepunkte wurden gespeichert."))
                        reload()
                    }
                }
            }
        }
    }
    rebuild()
    otherBusinessBox?.subscribe { checked ->
        val has = items.any { it.kind == AgendaItemKind.OTHER_BUSINESS }
        if (checked == "true" && !has) {
            change(addTemplateItem(items, TemplateItemDraft(otherBusinessTemplateTitle(), "", AgendaItemKind.OTHER_BUSINESS)))
        } else if (checked != "true" && has) {
            change(items.filterNot { it.kind == AgendaItemKind.OTHER_BUSINESS })
        }
    }

    if (!editable) return
    val addHost = host.vPanel(spacing = 6)
    addHost.disclosure(tr("Vorlagepunkt hinzufügen"), "lapis-series-add-item") {
        val form = lapisForm()
        val itemTitle = form.textField(label = tr("Titel des Punkts"), required = true)
        val itemDescription = form.textAreaField(label = tr("Beschreibung (optional)"))
        val add = newActionButton(ActionIcon.ADD, tr("Punkt hinzufügen"), ButtonStyle.PRIMARY)
        form.buttons(primary = add)
        add.onClick {
            form.submit(add) {
                val draft = TemplateItemDraft(itemTitle.value.trim(), itemDescription.value.trim())
                when {
                    items.size >= MEETING_SERIES_MAX_TEMPLATE_ITEMS ->
                        form.showFormError(gettext("Höchstens %1 Vorlagepunkte sind möglich.", MEETING_SERIES_MAX_TEMPLATE_ITEMS))
                    !isValidTemplateItem(draft) -> itemTitle.showError(tr("Der Titel muss 1 bis 300 Zeichen lang sein."))
                    else -> {
                        items = addTemplateItem(items, draft)
                        itemTitle.reset()
                        itemDescription.reset()
                        rebuild()
                    }
                }
            }
        }
    }
}

// ------------------------------------------------------------------------------------------------------------------ status actions

private fun renderSeriesStatusActions(
    host: SimplePanel,
    series: MeetingSeriesDto,
    reload: () -> Unit,
) {
    host.h2(tr("Status der Reihe")) { addCssClass("h5") }
    val row = host.buttonRow()

    fun transition(
        call: suspend () -> MeetingSeriesDto,
        done: String,
    ) {
        AppScope.launch {
            if (guarded { call() } != null) {
                notifySuccess(done)
                reload()
            }
        }
    }
    when (series.status) {
        MeetingSeriesStatus.ACTIVE ->
            row.actionButton(ActionIcon.PAUSE, tr("Pausieren")).onClick {
                transition({ rpcService<IMeetingSeriesService>().pauseMeetingSeries(series.id) }, tr("Die Sitzungsreihe ist pausiert."))
            }
        MeetingSeriesStatus.PAUSED ->
            row.actionButton(ActionIcon.RESUME, tr("Fortsetzen")).onClick {
                transition({ rpcService<IMeetingSeriesService>().resumeMeetingSeries(series.id) }, tr("Die Sitzungsreihe läuft wieder."))
            }
        MeetingSeriesStatus.ENDED -> Unit
    }
    row.actionButton(ActionIcon.END_SERIES, tr("Reihe beenden"), style = ButtonStyle.OUTLINEDANGER).onClick {
        confirmDialog(
            title = tr("Sitzungsreihe beenden"),
            message = tr("Nach dem Beenden plant die Reihe keine Sitzungen mehr. Bereits angelegte Sitzungen bleiben bestehen."),
            confirmLabel = tr("Reihe beenden"),
            focusCancel = true,
            dangerNote = tr("Das Beenden ist endgültig und kann nicht rückgängig gemacht werden."),
        ) {
            transition({ rpcService<IMeetingSeriesService>().endMeetingSeries(series.id) }, tr("Die Sitzungsreihe wurde beendet."))
        }
    }
    AppScope.launch {
        val hasMeetings =
            guarded { rpcService<IGovernanceService>().listMeetings(committeeId = series.committeeId) }
                ?.any { it.seriesId == series.id }
                ?: return@launch
        if (hasMeetings) return@launch
        row.actionButton(ActionIcon.DELETE, tr("Reihe löschen"), style = ButtonStyle.OUTLINEDANGER).onClick {
            confirmDialog(
                title = tr("Sitzungsreihe löschen"),
                message = tr("Die Sitzungsreihe und ihre Vorlagepunkte werden gelöscht. Es gibt noch keine Sitzung dieser Reihe."),
                confirmLabel = tr("Reihe löschen"),
                focusCancel = true,
            ) {
                AppScope.launch {
                    if (guarded { rpcService<IMeetingSeriesService>().deleteMeetingSeries(series.id) } != null) {
                        notifySuccess(tr("Die Sitzungsreihe wurde gelöscht."))
                        navigateTo(detailRoute(Routes.COMMITTEES, series.committeeId))
                    }
                }
            }
        }
    }
}

// ------------------------------------------------------------------------------------------------------------------ the Sitzungen of the series

private fun renderSeriesMeetings(
    host: SimplePanel,
    series: MeetingSeriesDto,
) {
    host.h2(tr("Sitzungen dieser Reihe")) { addCssClass("h5") }
    val panel = host.vPanel(spacing = 6)
    AppScope.launch {
        val meetings =
            guarded { rpcService<IGovernanceService>().listMeetings(committeeId = series.committeeId) }
                ?.filter { it.seriesId == series.id }
                ?.sortedByDescending { it.scheduledAt }
                ?: return@launch
        if (meetings.isEmpty()) {
            panel.p(tr("Noch keine Sitzung aus dieser Reihe."), className = "mb-0")
            return@launch
        }
        val today = organizationToday()
        val headers = listOf(TableHeader(tr("Termin")), TableHeader(tr("Titel")), TableHeader(tr("Status")))
        val table = panel.masterTable(tr("Sitzungen dieser Reihe"), headers)
        meetings.forEach { meeting ->
            table.row {
                masterRow()
                textCell(trusted(formatDateTime(meeting.scheduledAt)))
                val titleCell = HeaderCell(scope = Scope.ROW) { addCssClass("fw-normal") }
                add(titleCell)
                titleCell.recordLink(meeting.title, Routes.MEETINGS, meeting.id)
                cell {
                    statusBadge(meetingStatusLabel(meeting.status), meetingStatusColor(meeting.status))
                    invitationDeadlineBadge(meeting, today)?.addCssClass("ms-1")
                }
            }
        }
    }
}

// ------------------------------------------------------------------------------------------------------------------ the card on the committee page

/**
 * V1.9.373 -- the short card "Sitzungsreihe" on the page of a committee: shown only to those who may record for the committee's Sitzungen. It
 * names the running series (status, rhythm, next slot) with a link to its page, offers the setup where there is none (leadership, BOARD/ADMIN, and only
 * while the instance switch is on) and lists ended series in a table of links. No details here -- the series is a page of its own.
 */
internal fun renderMeetingSeriesSummary(
    root: SimplePanel,
    committee: CommitteeDto,
    roster: List<CommitteeMembershipDto>,
) {
    val session = AppState.session ?: return
    val isBoardOrAdmin = AppState.hasRole(AccountRole.BOARD, AccountRole.ADMIN)
    if (!GovernanceAuthzUi.canRecordForMeeting(isBoardOrAdmin, session.memberId, committee.id, roster)) return
    val canManage = GovernanceAuthzUi.canManageCommittee(isBoardOrAdmin, session.memberId, committee.id, roster)
    val switchOn = meetingSeriesEnabledNow()
    root.h2(tr("Sitzungsreihe")) { addCssClass("h5") }
    val host = root.vPanel(spacing = 6)
    AppScope.launch {
        val all = guarded { rpcService<IMeetingSeriesService>().listMeetingSeries(committee.id) } ?: return@launch
        val running = all.firstOrNull { it.status != MeetingSeriesStatus.ENDED }
        val ended = all.filter { it.status == MeetingSeriesStatus.ENDED }.sortedByDescending { it.updatedAt }
        if (!switchOn) {
            val note = host.div(className = "alert alert-warning mb-0")
            note.setAttribute("role", "note")
            note.content = tr("Die Sitzungsreihen sind in dieser Organisation ausgeschaltet.")
            if (AppState.hasRole(AccountRole.ADMIN)) {
                host.link(tr("Zu den Organisationseinstellungen"), url = "#${Routes.ORGANIZATION}?section=sitzungsreihen")
            }
        }
        if (running != null) {
            val card = host.div(className = "border rounded p-3")
            val head = card.hPanel(spacing = 8) { addCssClasses("align-items-center flex-wrap") }
            head.statusBadge(meetingSeriesStatusLabel(running.status), meetingSeriesStatusColor(running.status))
            head.untrustedSpan(running.titleTemplate, className = "fw-bold")
            if (running.ruleSentence.isNotBlank()) card.untrustedDiv(running.ruleSentence)
            running.nextSlot?.let { card.div(gettext("Nächste Sitzung: %1", formatDateTime(it))) }
            card.link(tr("Zur Sitzungsreihe"), url = "#${meetingSeriesRoute(running.id)}")
        } else if (canManage && switchOn) {
            host.p(tr("Für dieses Gremium ist noch keine Sitzungsreihe eingerichtet."), className = "mb-0")
            host.actionButton(ActionIcon.ADD, tr("Sitzungsreihe einrichten"), style = ButtonStyle.PRIMARY).onClick {
                navigateTo(newMeetingSeriesRoute(committee.id))
            }
        } else {
            host.p(tr("Für dieses Gremium ist keine Sitzungsreihe eingerichtet."), className = "mb-0")
        }
        if (ended.isNotEmpty()) {
            host.h3Small(tr("Frühere Sitzungsreihen"))
            val table =
                host.masterTable(
                    tr("Frühere Sitzungsreihen"),
                    listOf(TableHeader(tr("Titelvorlage")), TableHeader(tr("Turnus")), TableHeader(tr("Beendet"))),
                )
            ended.forEach { series ->
                table.row {
                    masterRow()
                    val titleCell = HeaderCell(scope = Scope.ROW) { addCssClass("fw-normal") }
                    add(titleCell)
                    titleCell.recordLink(series.titleTemplate, Routes.MEETING_SERIES, series.id)
                    textCell(series.ruleSentence)
                    textCell(trusted(formatDate(series.updatedAt.date)))
                }
            }
        }
    }
}

private fun Container.h3Small(text: String) = h3(text, className = "h6 mt-2")
