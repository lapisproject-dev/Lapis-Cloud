package network.lapis.cloud.client

import io.kvision.core.onClick
import io.kvision.form.check.radioGroup
import io.kvision.html.ButtonStyle
import io.kvision.html.div
import io.kvision.html.h2
import io.kvision.html.link
import io.kvision.html.p
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import io.kvision.panel.hPanel
import io.kvision.panel.vPanel
import kotlinx.coroutines.launch
import network.lapis.cloud.shared.domain.ElectionAnswer
import network.lapis.cloud.shared.domain.WrittenResolutionCommitteeDto
import network.lapis.cloud.shared.domain.WrittenResolutionDto
import network.lapis.cloud.shared.domain.WrittenResolutionInput
import network.lapis.cloud.shared.domain.WrittenResolutionMajority
import network.lapis.cloud.shared.domain.WrittenResolutionRule
import network.lapis.cloud.shared.domain.WrittenResolutionStatus
import network.lapis.cloud.shared.domain.WrittenResolutionSummaryDto
import network.lapis.cloud.shared.rpc.IWrittenResolutionService

private const val MIN_DEADLINE_HOURS = 24
private const val DEFAULT_DEADLINE_DAYS = 7
private const val MAX_TITLE = 300
private const val MAX_TEXT = 4000

/**
 * V1.9.402 "Umlaufbeschlüsse" -- list, start (input, then review) and detail. The screen never shows a result or a figure of an open
 * resolution: the server does not send one.
 */
fun renderWrittenResolutionsScreen(
    container: SimplePanel,
    initialId: String? = null,
) {
    if (AppState.session == null) {
        navigateTo(Routes.LOGIN)
        return
    }
    val root = container.pageShell(PageWidth.WIDE, spacing = 14)
    root.pageHeader(
        tr("Umlaufbeschlüsse"),
        intro = if (initialId == null) PageIntros.forRoute(Routes.WRITTEN_RESOLUTIONS) else null,
    )
    if (initialId != null) {
        root.backButton(tr("Zur Übersicht der Umlaufbeschlüsse")) { navigateTo(Routes.WRITTEN_RESOLUTIONS) }
        val detail = root.vPanel(spacing = 10)
        detail.p(tr("Wird geladen …"))
        AppScope.launch {
            val dto = guarded { rpcService<IWrittenResolutionService>().getWrittenResolution(initialId) }
            detail.removeAll()
            if (dto == null) {
                detail.p(tr("Der Umlaufbeschluss konnte nicht geladen werden."))
            } else {
                detail.renderWrittenResolutionDetail(dto)
            }
        }
        return
    }
    val startHost = root.vPanel(spacing = 6)
    val section =
        root.dataSection<List<WrittenResolutionSummaryDto>>(
            emptyText =
                gettext(
                    "Noch keine Umlaufbeschlüsse. Ein Umlaufbeschluss ist möglich, wenn er beim Gremium eingeschaltet ist; " +
                        "starten können ihn Vorsitz, Stellvertretung, Schriftführung und Vorstand.",
                ),
            isEmpty = { it.isEmpty() },
            load = { guarded { rpcService<IWrittenResolutionService>().listWrittenResolutions(null) } },
            render = { panel, rows -> renderWrittenResolutionTable(panel, rows) },
        )
    AppScope.launch {
        val committees = guarded { rpcService<IWrittenResolutionService>().listWrittenResolutionCommittees() }.orEmpty()
        if (committees.isNotEmpty()) {
            startHost.disclosure(tr("Umlaufbeschluss starten"), "lapis-start-written") { writtenStartForm(committees) }
        }
    }
    section.reload()
}

internal fun renderWrittenResolutionTable(
    panel: SimplePanel,
    rows: List<WrittenResolutionSummaryDto>,
) {
    panel.dataTable(
        columns =
            listOf(
                textColumn<WrittenResolutionSummaryDto>(title = tr("Titel"), primary = true, cssClasses = "fw-bold") { it.title },
                textColumn(title = tr("Gremium")) { it.committeeName },
                DataColumn(
                    title = tr("Status"),
                    cell = { container, r -> container.statusBadge(writtenStatusLabel(r.status), writtenStatusColor(r.status)) },
                ),
                textColumn(title = tr("Fristende")) { formatDateTime(it.closesAt) },
                textColumn(title = tr("Ihre Stimme")) { if (it.ownAnswerMissing) gettext("Fehlt noch") else "" },
            ),
        rows = rows,
        actions = { container, r ->
            container
                .tableActionButton(ActionIcon.VIEW, gettext("Umlaufbeschluss öffnen"))
                .onClick { navigateTo("${Routes.WRITTEN_RESOLUTIONS}/${r.id}") }
        },
    )
}

/** Step 1: the input. "Weiter zur Prüfung" leads to a confirmation that names the size of the circle. */
private fun SimplePanel.writtenStartForm(committees: List<WrittenResolutionCommitteeDto>) {
    val form = lapisForm()
    val committee =
        form.selectField(
            label = tr("Gremium"),
            options = untrustedOptions(committees.map { it.id to it.name }),
            value = committees.first().id,
            required = true,
        )
    val title =
        form.textField(label = tr("Titel"), required = true, rule = { FormRules.maxLength(value = it, max = MAX_TITLE) })
    val text =
        form.textAreaField(
            label = tr("Beschlusstext"),
            rows = 6,
            required = true,
            rule = { FormRules.maxLength(value = it, max = MAX_TEXT) },
        )
    val rule =
        form.selectField(
            label = tr("Regel"),
            options = WrittenResolutionRule.entries.map { it.name to writtenRuleLabel(it) },
            value = committees.first().defaultRule.name,
            required = true,
        )
    val majorityHost = form.panel.vPanel()
    val majority =
        form.selectField(
            label = tr("Mehrheit"),
            options = WrittenResolutionMajority.entries.map { it.name to writtenMajorityLabel(it) },
            value = (committees.first().defaultMajority ?: WrittenResolutionMajority.SIMPLE).name,
            host = majorityHost,
        )
    val deadline =
        form.deadlineChoice(allowNoDeadline = false, minimumHours = MIN_DEADLINE_HOURS, defaultDays = DEFAULT_DEADLINE_DAYS)

    fun update() {
        majorityHost.visible = rule.value == WrittenResolutionRule.ALL_VOTE_MAJORITY.name
    }
    rule.subscribe { update() }
    update()

    val next = newActionButton(ActionIcon.APPROVE, tr("Weiter zur Prüfung"), ButtonStyle.PRIMARY)
    form.buttons(primary = next)
    next.onClick {
        form.submit(next) {
            val selectedRule = parseOptionalEnum<WrittenResolutionRule>(rule.value) ?: return@submit
            val closesAt = deadline.selected() ?: return@submit
            val count =
                guarded { rpcService<IWrittenResolutionService>().previewWrittenResolutionElectorate(committee.value) }
                    ?: return@submit
            val input =
                WrittenResolutionInput(
                    committeeId = committee.value,
                    title = title.value.trim(),
                    text = text.value.trim(),
                    rule = selectedRule,
                    majority =
                        if (selectedRule == WrittenResolutionRule.ALL_VOTE_MAJORITY) {
                            parseOptionalEnum<WrittenResolutionMajority>(majority.value)
                        } else {
                            null
                        },
                    closesAt = closesAt,
                )
            confirmDialog(
                title = tr("Umlaufbeschluss starten"),
                message = sanitizeUntrustedI18nText(input.title),
                extraLines =
                    listOf(
                        writtenRuleLabel(selectedRule),
                        deadlineText(closesAt),
                        ngettext(
                            "Der Kreis wird jetzt festgeschrieben: %1 Mitglied.",
                            "Der Kreis wird jetzt festgeschrieben: %1 Mitglieder.",
                            count,
                            count,
                        ),
                        gettext("Text, Regel und Frist können danach nicht mehr geändert werden."),
                    ),
                confirmLabel = tr("Umlaufbeschluss starten"),
                confirmStyle = ButtonStyle.PRIMARY,
                focusCancel = true,
            ) {
                AppScope.launch {
                    val started = guarded { rpcService<IWrittenResolutionService>().startWrittenResolution(input) }
                    if (started != null) {
                        notifySuccess(tr("Der Umlaufbeschluss wurde gestartet."))
                        navigateTo("${Routes.WRITTEN_RESOLUTIONS}/${started.id}")
                    }
                }
            }
        }
    }
}

/** Pure rendering of one resolution; a successful answer redraws with what the server returned. */
internal fun SimplePanel.renderWrittenResolutionDetail(dto: WrittenResolutionDto) {
    val head = hPanel(spacing = 8) { addCssClasses("align-items-center flex-wrap") }
    head.untrustedHeading(dto.title, level = 2, className = "h5 flex-grow-1")
    head.statusBadge(writtenStatusLabel(dto.status), writtenStatusColor(dto.status))
    untrustedP(dto.committeeName, className = "text-muted small mb-0")
    untrustedP(dto.text, className = "mb-0")
    val ruleText =
        dto.majority?.let { "${writtenRuleLabel(dto.rule)} (${writtenMajorityLabel(it)})" } ?: writtenRuleLabel(dto.rule)
    div(ruleText) { addCssClasses("small") }
    div(
        sanitizeUntrustedI18nText(
            gettext("Gestartet von %1 am %2", dto.startedByDisplayName, formatSystemDateTime(dto.startedAt)),
        ),
    ) { addCssClasses("text-muted small") }
    renderDeadlineLine(this, dto.closesAt)
    div(gettext("Festgeschriebener Kreis: %1", dto.electorateCount)) { addCssClasses("text-muted small") }
    dto.participationCount?.let { count ->
        div(gettext("Beteiligung: %1 von %2", count, dto.electorateCount)) { addCssClasses("fw-bold") }
    }
    if (dto.status != WrittenResolutionStatus.OPEN) writtenResult(dto)
    dto.ownAnswer?.let { answer -> div(gettext("Ihre Stimme: %1", answerLabel(answer))) { addCssClasses("fw-bold") } }
    if (dto.canVote) writtenBallot(dto)
    p(tr("Ob dieses Verfahren zulässig ist, richtet sich nach der Satzung und dem Gesetz.")) {
        addCssClasses("text-muted small mb-0")
    }
}

private fun SimplePanel.writtenResult(dto: WrittenResolutionDto) {
    h2(tr("Ergebnis")) { addCssClass("h5") }
    dto.notReachedReason?.let { reason -> p(writtenNotReachedLabel(reason)) { addCssClasses("mb-0") } }
    div(
        gettext(
            "Ja %1, Nein %2, Enthaltung %3, keine Stimme %4",
            dto.votesYes ?: 0,
            dto.votesNo ?: 0,
            dto.votesAbstain ?: 0,
            dto.votesMissing ?: 0,
        ),
    )
    dto.resolutionNumber?.let { number -> div(gettext("Beschlussnummer: %1", number)) { addCssClasses("fw-bold") } }
    link(tr("Niederschrift als PDF"), "/api/written-resolutions/${dto.id}/protocol.pdf", target = "_blank")
}

private fun SimplePanel.writtenBallot(dto: WrittenResolutionDto) {
    h2(tr("Ihre Stimme")) { addCssClass("h5") }
    if (dto.rule == WrittenResolutionRule.UNANIMOUS_CONSENT) {
        p(tr("Eine Enthaltung zählt hier wie ein Nein: Der Umlaufbeschluss kommt dann nicht zustande.")) {
            addCssClasses("alert alert-warning mb-0")
        }
    }
    val form = lapisForm()
    val radio =
        form.panel.radioGroup(
            options = ElectionAnswer.entries.map { it.name to answerLabel(it) },
            label = tr("Stimmen Sie diesem Beschlusstext zu?"),
        )
    val field =
        form.register(
            control = radio,
            label = tr("Ihre Stimme"),
            required = true,
            requiredMessage = gettext("Bitte treffen Sie eine Auswahl."),
        )
    val send = newActionButton(ActionIcon.APPROVE, tr("Stimme abgeben"), ButtonStyle.PRIMARY)
    form.buttons(primary = send)
    val host = this
    send.onClick {
        form.submit(send) {
            val answer = parseOptionalEnum<ElectionAnswer>(field.value) ?: return@submit
            confirmDialog(
                title = tr("Auswahl prüfen"),
                message = answerLabel(answer),
                extraLines = listOf(gettext("Nach der Abgabe kann Ihre Stimme nicht mehr geändert oder zurückgezogen werden.")),
                confirmLabel = tr("Stimme endgültig abgeben"),
                confirmStyle = ButtonStyle.PRIMARY,
                focusCancel = true,
            ) {
                AppScope.launch {
                    val updated = guarded { rpcService<IWrittenResolutionService>().castWrittenResolutionBallot(dto.id, answer) }
                    if (updated != null) {
                        host.removeAll()
                        host.renderWrittenResolutionDetail(updated)
                    }
                }
            }
        }
    }
}
