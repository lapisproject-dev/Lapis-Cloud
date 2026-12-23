package network.lapis.cloud.client

import io.kvision.form.select.select
import io.kvision.html.Button
import io.kvision.html.ButtonStyle
import io.kvision.html.button
import io.kvision.html.div
import io.kvision.html.h2
import io.kvision.html.p
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.modal.Modal
import io.kvision.panel.SimplePanel
import io.kvision.panel.hPanel
import io.kvision.panel.vPanel
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.SocialPostErasureDto
import network.lapis.cloud.shared.domain.SocialPostErasureStatus
import network.lapis.cloud.shared.domain.SocialPostReportCategory
import network.lapis.cloud.shared.domain.SocialPostReportDto
import network.lapis.cloud.shared.domain.SocialPostReportStatus
import network.lapis.cloud.shared.rpc.ISocialNetworkService

/**
 * Welle V1.1.5 -- neuer Screen, ausschließlich für die BOARD/ADMIN-Moderationswarteschlangen dieser
 * Welle: DSA-Art.-16-Meldungen ([ISocialNetworkService.listReports]/`.decideReport`) und
 * post-bezogene DSGVO-Art.-17-Löschanträge ([ISocialNetworkService.listContentErasures]/
 * `.decideContentErasure`/`.executeContentErasure`). **Entscheidungspunkt E-E**: die
 * Löschantrags-Warteschlange lebt hier, NICHT als dritter Abschnitt in `DsgvoRightsScreen` --
 * eine Content-Löschung entsteht fast immer aus einer `PERSONAL_DATA`-Meldung, und der Kontext
 * (Post-Ausschnitt, Meldung) liegt hier bereits vor.
 *
 * Aufbau nach dem Vorbild [renderDsgvoRightsScreen] (`DsgvoRightsScreen.kt`): Statusfilter-`select`
 * + "Filtern" + `listPanel` + lokales `refreshList()` + status-bedingter Entscheidungs-Block, ein
 * hand-gebautes [Modal] für den irreversiblen "Inhalt endgültig entfernen"-Schritt (analog
 * `executeErasureConfirmDialog`).
 *
 * **Rollen-Split innerhalb des Screens** (verifiziert gegen `SocialNetworkService.kt`'s Rollen-
 * Gates): Meldungen (`listReports`/`decideReport`) sind BOARD ODER ADMIN;
 * Löschanträge (`listContentErasures`/`decideContentErasure`/`executeContentErasure`) sind ADMIN
 * ALLEIN (E-E) -- ein BOARD-Mitglied sieht deshalb nur den Meldungs-Abschnitt.
 */
fun renderSocialModerationScreen(container: SimplePanel) {
    val root =
        container.pageShell(PageWidth.WIDE, spacing = 14)
    root.pageHeader(tr("Moderation"), intro = PageIntros.forRoute(Routes.SOCIAL_MODERATION))

    root.h2(tr("Meldungen")) { addCssClass("h5") }
    renderReportQueueSection(root)

    // V1.9.382: escalated group chat reports -- the BOARD (base role) works them; the server checks again.
    if (groupChatBoardReportsVisible()) {
        root.h2(tr("Gruppenchat-Meldungen an den Vorstand")) { addCssClass("h5") }
        root.groupChatBoardReportsSection(liveGroupChatRpc())
    }

    if (AppState.hasRole(AccountRole.ADMIN)) {
        root.h2(tr("Beitrags-Löschanträge")) { addCssClass("h5") }
        root.div(
            tr("Post-bezogene Löschanträge nach Art. 17 DSGVO -- Entscheidung und endgültige Ausführung sind ADMIN-only."),
        ) { addCssClasses("text-muted small") }
        renderErasureQueueSection(root)
    }
}

// ================================================================================================
// Meldungen (DSA Art. 16) -- BOARD oder ADMIN
// ================================================================================================

/**
 * Security-Audit-Fund MAJOR-2 (Runde 1, 2026-08-19): real server-side keyset pagination via
 * [ISocialNetworkService.listReports]'s `beforeReportedAt`/`beforeId` cursor -- the queue was
 * previously hard-capped at 200 rows with no way to page past that. "Mehr laden"/reset pattern
 * copied verbatim from `AuditLogScreen.renderAuditLogScreen`'s own keyset pagination (see that
 * function's KDoc "Pagination is real server-side keyset pagination"). Unlike
 * `AuditLogListQuery.limit`, the server-side page size here is NOT client-configurable --
 * `SocialNetworkService.MAX_MODERATION_PAGE_SIZE` is a fixed, private server constant -- so this
 * mirrors that exact number (200) purely for the "does a next page likely exist" heuristic below,
 * the same role `AUDIT_LOG_PAGE_SIZE` plays in `AuditLogScreen.kt`.
 */
private const val REPORT_PAGE_SIZE = 200

private fun renderReportQueueSection(root: SimplePanel) {
    val filterRow = root.lapisToolbar()
    val statusOptions = listOf("" to tr("Alle Status")) + SocialPostReportStatus.entries.map { it.name to socialPostReportStatusLabel(it) }
    val statusSelect = filterRow.select(options = statusOptions, value = "", label = tr("Status"))
    val filterButton = filterRow.actionButton(ActionIcon.FILTER, tr("Filtern"), style = ButtonStyle.OUTLINESECONDARY)

    val listPanel = root.vPanel(spacing = 8)
    val loadMoreButton = root.button(tr("Mehr laden"), style = ButtonStyle.OUTLINESECONDARY) { hide() }

    var lastReportedAt: LocalDateTime? = null
    var lastId: String? = null

    fun loadPage(reset: Boolean) {
        if (reset) {
            listPanel.removeAll()
            lastReportedAt = null
            lastId = null
        }
        val status = parseOptionalEnum<SocialPostReportStatus>(statusSelect.value)
        AppScope.launch {
            val reports =
                guarded {
                    rpcService<ISocialNetworkService>().listReports(
                        status = status,
                        beforeReportedAt = lastReportedAt,
                        beforeId = lastId,
                    )
                } ?: return@launch
            if (reports.isEmpty()) {
                if (reset) listPanel.p(tr("Keine Meldungen für diese Filter gefunden."))
                loadMoreButton.hide()
                return@launch
            }
            reports.forEach { report -> renderReportRow(listPanel, report) { loadPage(reset = true) } }
            lastReportedAt = reports.last().reportedAt
            lastId = reports.last().id
            if (reports.size < REPORT_PAGE_SIZE) loadMoreButton.hide() else loadMoreButton.show()
        }
    }
    filterButton.onClick { loadPage(reset = true) }
    loadMoreButton.onClick { loadPage(reset = false) }
    loadPage(reset = true)
}

private fun renderReportRow(
    panel: SimplePanel,
    report: SocialPostReportDto,
    onChanged: () -> Unit,
) {
    val row = panel.vPanel(spacing = 6) { addCssClasses("border rounded p-2") }
    val headerRow = row.hPanel(spacing = 8) { addCssClasses("align-items-center flex-wrap") }
    headerRow.typeBadge(socialPostReportCategoryLabel(report.category), "secondary")
    headerRow.statusBadge(socialPostReportStatusLabel(report.status), socialPostReportStatusColor(report.status))
    headerRow.div(
        gettext("gemeldet am %1", formatSystemDateTime(report.reportedAt)),
    ) { addCssClasses("flex-grow-1 text-muted small") }

    row.div(gettext("Beitrag: %1", report.postExcerpt)) { addCssClasses("small") }
    row.div(gettext("Begründung: %1", report.description)) { addCssClasses("small") }
    report.reporterMemberId?.let { row.div(gettext("Gemeldet von: %1", it)) { addCssClasses("text-muted small") } }
        ?: row.div(tr("Anonyme öffentliche Meldung")) { addCssClasses("text-muted small") }
    // MINOR-4 (Security-Audit Runde 1, 2026-08-19): reporterContact is collected (and the public
    // report form promises it will be used to follow up with the reporter, Art. 16 Abs. 4/5 DSA)
    // but was previously invisible on this screen -- no code path could actually fulfil that
    // promise. Shown only when present -- absent for anonymous reports with no contact given.
    report.reporterContact?.takeIf { it.isNotBlank() }?.let {
        row.div(gettext("Kontakt für Rückmeldung: %1", it)) { addCssClasses("text-muted small") }
    }
    report.decisionNote?.takeIf { it.isNotBlank() }?.let {
        row.div(gettext("Entscheidungsnotiz: %1", it)) { addCssClasses("text-muted small") }
    }

    if (report.status == SocialPostReportStatus.OPEN || report.status == SocialPostReportStatus.UNDER_REVIEW) {
        renderReportDecidePanel(row, report, onChanged)
    }
}

internal fun renderReportDecidePanel(
    row: SimplePanel,
    report: SocialPostReportDto,
    onChanged: () -> Unit,
) {
    val decidePanel = row.vPanel(spacing = 6) { addCssClasses("border-top pt-2 mt-2") }
    // Formular-Grammatik (V1.4.29, W4b), zwei Formulare mit je eigener Knopfzeile: (1) die interne Entscheidung ("In Prüfung
    // nehmen" als Primäraktion, "Abgelehnt" in der Gefahrenzone), (2) die öffentliche Begründung der Beitragsentfernung.
    val form = decidePanel.lapisForm()
    val noteField = form.textAreaField(label = tr("Entscheidungsnotiz"), rows = 2, hint = tr("Rein intern."))
    val reviewButton =
        if (report.status == SocialPostReportStatus.OPEN) Button(tr("In Prüfung nehmen"), style = ButtonStyle.SUCCESS) else null
    val dismissButton = Button(tr("Abgelehnt"), style = ButtonStyle.OUTLINEDANGER)
    form.buttons(primary = reviewButton, destructive = dismissButton)

    fun decide(
        status: SocialPostReportStatus,
        pressed: Button,
    ) {
        form.submit(pressed) {
            val note = noteField.value.trim().takeIf { it.isNotBlank() }
            val result = guarded { rpcService<ISocialNetworkService>().decideReport(report.id, status, note) }
            if (result != null) {
                notifySuccess(tr("Meldung aktualisiert."))
                onChanged()
            }
        }
    }
    reviewButton?.onClick { decide(SocialPostReportStatus.UNDER_REVIEW, reviewButton) }
    dismissButton.onClick { decide(SocialPostReportStatus.DISMISSED, dismissButton) }

    // "Beitrag entfernen" ruft removePostForLegalReason mit einer eigenen Pflicht-Begründung auf --
    // schließt die Meldung dabei automatisch (siehe removePostForLegalReason KDoc), ein separates
    // "ACTION_TAKEN" hier wäre redundant/inkonsistent.
    val removePanel = decidePanel.vPanel(spacing = 6) { addCssClasses("border-top pt-2 mt-1") }
    val removeForm = removePanel.lapisForm()
    val reasonField = removeForm.textAreaField(label = tr("Begründung für Beitragsentfernung"), rows = 2, required = true)
    removeForm.panel.div(tr("Diese Begründung wird öffentlich sichtbar -- auch für nicht angemeldete Besucher.")) {
        addCssClasses("text-danger small fw-bold")
    }
    val removeButton = newActionButton(ActionIcon.DELETE, tr("Beitrag entfernen"), style = ButtonStyle.OUTLINEDANGER)
    // Die Entfernung ist die einzige Aktion dieses Formulars und destruktiv: kein `PRIMARY`, Gefahrenzone.
    removeForm.buttons(primary = null, destructive = removeButton)
    removeButton.onClick {
        if (!removeForm.validateAndReport()) return@onClick
        val reason = reasonField.value.trim()
        confirmDialog(
            title = tr("Beitrag rechtlich entfernen"),
            message = tr("Diese Begründung wird öffentlich sichtbar -- auch für nicht angemeldete Besucher."),
            confirmLabel = tr("Entfernen"),
            confirmIcon = ActionIcon.REMOVE,
        ) {
            removeForm.runBusy(removeButton) {
                val result = guarded { rpcService<ISocialNetworkService>().removePostForLegalReason(report.postId, reason) }
                if (result != null) {
                    notifySuccess(tr("Beitrag entfernt."))
                    onChanged()
                }
            }
        }
    }
}

// ================================================================================================
// Post-bezogene DSGVO-Löschanträge (E-E: ADMIN allein)
// ================================================================================================

/** Security-Audit-Fund MAJOR-2 (Runde 1, 2026-08-19) -- see [REPORT_PAGE_SIZE] KDoc, same mirroring of `MAX_MODERATION_PAGE_SIZE`. */
private const val ERASURE_PAGE_SIZE = 200

private fun renderErasureQueueSection(root: SimplePanel) {
    val filterRow = root.lapisToolbar()
    val statusOptions =
        listOf("" to tr("Alle Status")) + SocialPostErasureStatus.entries.map { it.name to socialPostErasureStatusLabel(it) }
    val statusSelect = filterRow.select(options = statusOptions, value = "", label = tr("Status"))
    val filterButton = filterRow.actionButton(ActionIcon.FILTER, tr("Filtern"), style = ButtonStyle.OUTLINESECONDARY)

    val listPanel = root.vPanel(spacing = 8)
    val loadMoreButton = root.button(tr("Mehr laden"), style = ButtonStyle.OUTLINESECONDARY) { hide() }

    var lastRequestedAt: LocalDateTime? = null
    var lastId: String? = null

    fun loadPage(reset: Boolean) {
        if (reset) {
            listPanel.removeAll()
            lastRequestedAt = null
            lastId = null
        }
        val status = parseOptionalEnum<SocialPostErasureStatus>(statusSelect.value)
        AppScope.launch {
            val erasures =
                guarded {
                    rpcService<ISocialNetworkService>().listContentErasures(
                        status = status,
                        beforeRequestedAt = lastRequestedAt,
                        beforeId = lastId,
                    )
                } ?: return@launch
            if (erasures.isEmpty()) {
                if (reset) listPanel.p(tr("Keine Löschanträge für diese Filter gefunden."))
                loadMoreButton.hide()
                return@launch
            }
            erasures.forEach { erasure -> renderErasureRow(listPanel, erasure) { loadPage(reset = true) } }
            lastRequestedAt = erasures.last().requestedAt
            lastId = erasures.last().id
            if (erasures.size < ERASURE_PAGE_SIZE) loadMoreButton.hide() else loadMoreButton.show()
        }
    }
    filterButton.onClick { loadPage(reset = true) }
    loadMoreButton.onClick { loadPage(reset = false) }
    loadPage(reset = true)
}

private fun renderErasureRow(
    panel: SimplePanel,
    erasure: SocialPostErasureDto,
    onChanged: () -> Unit,
) {
    val row = panel.vPanel(spacing = 6) { addCssClasses("border rounded p-2") }
    val headerRow = row.hPanel(spacing = 8) { addCssClasses("align-items-center flex-wrap") }
    headerRow.statusBadge(socialPostErasureStatusLabel(erasure.status), socialPostErasureStatusColor(erasure.status))
    headerRow.div(
        gettext("beantragt am %1", formatSystemDateTime(erasure.requestedAt)),
    ) { addCssClasses("flex-grow-1 text-muted small") }

    row.div(gettext("Begründung: %1", erasure.reason)) { addCssClasses("small") }
    erasure.subjectMemberId?.let { row.div(gettext("Betroffene Person: %1", it)) { addCssClasses("text-muted small") } }
    erasure.decisionNote?.takeIf { it.isNotBlank() }?.let {
        row.div(gettext("Entscheidungsnotiz: %1", it)) { addCssClasses("text-muted small") }
    }

    if (erasure.status == SocialPostErasureStatus.REQUESTED) {
        renderErasureDecidePanel(row, erasure, onChanged)
    }
    if (erasure.status == SocialPostErasureStatus.APPROVED) {
        val executeButton = row.actionButton(ActionIcon.DELETE, tr("Inhalt endgültig entfernen"), style = ButtonStyle.DANGER)
        executeButton.onClick {
            executeErasureConfirmDialog(erasure) {
                AppScope.launch {
                    val result = guarded { rpcService<ISocialNetworkService>().executeContentErasure(erasure.id) }
                    if (result != null) {
                        notifySuccess(tr("Inhalt wurde entfernt."))
                        onChanged()
                    }
                }
            }
        }
    }
}

internal fun renderErasureDecidePanel(
    row: SimplePanel,
    erasure: SocialPostErasureDto,
    onChanged: () -> Unit,
) {
    val decidePanel = row.vPanel(spacing = 6) { addCssClasses("border-top pt-2 mt-2") }
    val form = decidePanel.lapisForm()
    val noteField = form.textAreaField(label = tr("Entscheidungsnotiz"), rows = 2)
    val approveButton = newActionButton(ActionIcon.APPROVE, tr("Genehmigen"), ButtonStyle.SUCCESS)
    val rejectButton = newActionButton(ActionIcon.REJECT, tr("Ablehnen"), ButtonStyle.OUTLINEDANGER)
    form.buttons(primary = approveButton, destructive = rejectButton)

    fun decide(
        approve: Boolean,
        pressed: Button,
    ) {
        form.submit(pressed) {
            val note = noteField.value.trim().takeIf { it.isNotBlank() }
            val result = guarded { rpcService<ISocialNetworkService>().decideContentErasure(erasure.id, approve, note) }
            if (result != null) {
                notifySuccess(if (approve) tr("Antrag genehmigt.") else tr("Antrag abgelehnt."))
                onChanged()
            }
        }
    }
    approveButton.onClick { decide(true, approveButton) }
    rejectButton.onClick { decide(false, rejectButton) }
}

/** Irreversibel -- analog `DsgvoRightsScreen.executeErasureConfirmDialog`, inkl. Hinweis auf den manuellen Google-Search-Console-Schritt (Plan § 6.3). */
private fun executeErasureConfirmDialog(
    erasure: SocialPostErasureDto,
    onConfirm: () -> Unit,
) {
    val modal = Modal(caption = tr("Inhalt endgültig entfernen"))
    modal.div(tr("Diese Löschung ist ENDGÜLTIG und kann nicht rückgängig gemacht werden.")) { addCssClasses("fw-bold text-danger") }
    modal.div(gettext("Begründung: %1", erasure.reason))
    modal.div(
        tr(
            "Nach der Löschung: prüfen Sie, ob die Beitrags-URL zusätzlich über die Google-Search-" +
                "Console als „Entfernung“ gemeldet werden sollte -- die Sitemap-Aktualisierung allein " +
                "garantiert keine schnelle Entfernung aus dem Suchmaschinen-Index.",
        ),
    ) { addCssClasses("small text-muted mt-1") }

    modal.addButton(newActionButton(ActionIcon.CANCEL, tr("Abbrechen"), ButtonStyle.SECONDARY).apply { onClick { modal.hide() } })
    modal.addButton(
        newActionButton(ActionIcon.DELETE, tr("Endgültig entfernen"), style = ButtonStyle.DANGER).apply {
            onClick {
                modal.hide()
                onConfirm()
            }
        },
    )
    modal.show()
}

// ================================================================================================
// Reine Label-/Farbtabellen -- exportiert für SocialModerationScreenTest
// ================================================================================================

fun socialPostReportCategoryLabel(category: SocialPostReportCategory): String =
    when (category) {
        SocialPostReportCategory.ILLEGAL_CONTENT -> gettext("Rechtswidriger Inhalt")
        SocialPostReportCategory.DEFAMATION -> gettext("Üble Nachrede/Verleumdung")
        SocialPostReportCategory.COPYRIGHT -> gettext("Urheberrechtsverletzung")
        SocialPostReportCategory.PERSONAL_DATA -> gettext("Personenbezogene Daten")
        SocialPostReportCategory.HATE_SPEECH -> gettext("Hassrede")
        SocialPostReportCategory.SPAM -> gettext("Spam")
        SocialPostReportCategory.OTHER -> gettext("Sonstiges")
    }

fun socialPostReportStatusLabel(status: SocialPostReportStatus): String =
    when (status) {
        SocialPostReportStatus.OPEN -> gettext("Offen")
        SocialPostReportStatus.UNDER_REVIEW -> gettext("In Prüfung")
        SocialPostReportStatus.ACTION_TAKEN -> gettext("Maßnahme ergriffen")
        SocialPostReportStatus.DISMISSED -> gettext("Abgelehnt")
    }

fun socialPostReportStatusColor(status: SocialPostReportStatus): String =
    when (status) {
        SocialPostReportStatus.OPEN -> "warning"
        SocialPostReportStatus.UNDER_REVIEW -> "info"
        SocialPostReportStatus.ACTION_TAKEN -> "danger"
        SocialPostReportStatus.DISMISSED -> "secondary"
    }

fun socialPostErasureStatusLabel(status: SocialPostErasureStatus): String =
    when (status) {
        SocialPostErasureStatus.REQUESTED -> gettext("Beantragt")
        SocialPostErasureStatus.APPROVED -> gettext("Genehmigt")
        SocialPostErasureStatus.REJECTED -> gettext("Abgelehnt")
        SocialPostErasureStatus.EXECUTED -> gettext("Ausgeführt")
    }

fun socialPostErasureStatusColor(status: SocialPostErasureStatus): String =
    when (status) {
        SocialPostErasureStatus.REQUESTED -> "secondary"
        SocialPostErasureStatus.APPROVED -> "warning"
        SocialPostErasureStatus.REJECTED -> "dark"
        SocialPostErasureStatus.EXECUTED -> "danger"
    }
