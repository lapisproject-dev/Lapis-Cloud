package network.lapis.cloud.client

import io.kvision.form.check.checkBox
import io.kvision.form.select.select
import io.kvision.form.text.text
import io.kvision.form.text.textArea
import io.kvision.html.ButtonStyle
import io.kvision.html.button
import io.kvision.html.div
import io.kvision.html.h2
import io.kvision.html.link
import io.kvision.html.p
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.modal.Modal
import io.kvision.panel.SimplePanel
import io.kvision.panel.hPanel
import io.kvision.panel.vPanel
import kotlinx.coroutines.launch
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.DsgvoAuditLogEntryDto
import network.lapis.cloud.shared.domain.ErasureMode
import network.lapis.cloud.shared.domain.ErasureRequestDto
import network.lapis.cloud.shared.domain.ErasureStatus
import network.lapis.cloud.shared.domain.ExportManifestDto
import network.lapis.cloud.shared.domain.PeerAction
import network.lapis.cloud.shared.domain.PeerDenyReason
import network.lapis.cloud.shared.domain.PublicRankingConsentDisclaimerDto
import network.lapis.cloud.shared.domain.PublicRankingConsentStateDto
import network.lapis.cloud.shared.domain.PublicRankingKind
import network.lapis.cloud.shared.domain.isLeaderboard
import network.lapis.cloud.shared.rpc.IDsgvoService

/**
 * Compliance UI wave, screen 4 of 5 -- "Meine Daten" (member-facing DSGVO rights: Auskunft/Export
 * Art. 15/20 DSGVO, Löschung/Recht auf Vergessenwerden Art. 17 DSGVO) PLUS an ADMIN-only
 * decide/execute workflow for erasure requests and the DSGVO-specific audit trail, per the approved
 * plan + UI/UX-Design-Team review on `feature/compliance-ui`. See plan "Screen 4 --
 * DsgvoRightsScreen.kt" and design decisions D4 (three-step workflow visualization), D5 (erasure
 * mode disclosure), D6 (`legalHold`), D10 (stacked-sections layout, not tabs), D10(b) (the
 * un-fetchable prior-request-status gap, made honest rather than hidden).
 *
 * D10: self-service always renders first; the ADMIN "Anträge verwalten" queue is appended below,
 * conditionally, when [AppState.hasRole] ADMIN -- the exact `if (canManage) { root.h2(...) ; ... }`
 * idiom [LedgerScreen]/[DocumentsScreen] already establish, NOT a second tab. An ADMIN is very
 * likely to also want to exercise their own member rights on this same screen, so hiding self-
 * service behind a tab switch for that user would be actively worse than just always showing it.
 *
 * Role gating (verified against `DsgvoService.kt`'s actual `requireSelfOrAdmin`/`requireRole` call
 * sites, plan "Role-gating per action"): `Routing.kt` gates the whole `/dsgvo-rights` route on plain
 * `requireAuth` -- [IDsgvoService.exportManifest]/[IDsgvoService.requestErasure] are `requireSelfOrAdmin`
 * (any authenticated member acting on themselves, which is the only case this screen's self-service
 * tier ever calls -- an ADMIN exercising another member's rights on their behalf is out of scope for
 * this wave's UI, same reasoning "Anträge verwalten" exists as a *separate*, narrower ADMIN-only
 * surface, not a generalized on-behalf-of tool). [IDsgvoService.listErasureRequests]/
 * [IDsgvoService.decideErasure]/[IDsgvoService.executeErasure]/[IDsgvoService.listAuditLog] are all
 * `requireRole(ADMIN)`, uniformly, no BOARD exception anywhere on this interface -- gated inside the
 * screen via `AppState.hasRole(AccountRole.ADMIN)`.
 *
 * D10(b): [IDsgvoService] has no self-facing "get my own erasure request" read method
 * (`listErasureRequests` is ADMIN-only) -- adding one is a backend change this "standard frontend"
 * wave should not make on its own initiative (task brief: backend changes only for a genuine bug).
 * So the status card a member sees after calling [requestErasure] lives ONLY in this screen's local
 * in-memory state for the rest of that visit -- [ERASURE_SELF_STATUS_VISIBILITY_CAPTION] says this
 * out loud, permanently, directly under the submit button, rather than silently vanishing on reload
 * and looking like a bug. Flagged in CHANGELOG.md as a known follow-up.
 */
fun renderDsgvoRightsScreen(container: SimplePanel) {
    val root =
        container.pageShell(PageWidth.WIDE, spacing = 14)
    root.pageHeader(tr("Meine Daten"), intro = PageIntros.forRoute(Routes.DSGVO_RIGHTS))

    renderSelfServiceSection(root)

    // D10: additive, not exclusive -- appended below the self-service section, never a second tab.
    if (AppState.hasRole(AccountRole.ADMIN)) {
        root.h2(tr("Anträge verwalten")) { addCssClass("h5") }
        root.div(
            tr("Alle Löschanträge -- genehmigen/ablehnen, und einen genehmigten Antrag endgültig ausführen."),
        ) { addCssClasses("text-muted small") }
        renderAdminQueueSection(root)

        root.h2(tr("DSGVO-Prüfprotokoll")) { addCssClass("h5") }
        root.div(
            tr("Metadaten aller Auskunfts-/Löschvorgänge -- rein informativ, keine Aktionen auf dieser Liste."),
        ) { addCssClasses("text-muted small") }
        renderDsgvoAuditLogSection(root)
    }
}

// ================================================================================================
// Self-service tier -- "Meine Daten": Auskunft + Löschung beantragen, own data only
// ================================================================================================

private fun renderSelfServiceSection(root: SimplePanel) {
    // Defensive only: the route already requires an authenticated session (`requireAuth`), so
    // `AppState.session` is always non-null by the time this screen renders -- see Routing.kt.
    val myMemberId = AppState.session?.memberId ?: return

    // Welle V1.9.19 "Mitglieder-Foto" -- the FIRST section: a member-controlled, voluntary profile photo.
    root.h2(tr("Mein Foto")) { addCssClass("h5") }
    renderMemberPhotoSection(root)

    // Welle V1.9.20 "Öffentliche Seiten" -- directly below the photo: the short introduction and the
    // politician listing consent. The card renders nothing for a member who is neither board member
    // nor politician and has no stored text.
    renderMemberPublicProfileSection(root)
    renderMcpAccessSection(root)
    // V1.9.400: the member's own collective donation receipts.
    renderCollectiveReceiptsCard(root)
    renderMemberEmailSection(root)
    renderInvitationConsentSection(root)
    renderPushNotificationSection(root)
    renderNotificationSettingsSection(root)
    renderMemberTitleSection(root)
    renderMemberFoundingMemberSection(root)
    renderOwnExternalMemberIdSection(root)
    renderMemberAddressSection(root)
    renderChangePassword(root)
    AppState.session?.status?.let { renderMemberCardSection(root, it) }

    root.h2(tr("Auskunft")) { addCssClass("h5") }
    root.div(
        tr(
            "Übersicht, wie viele Datensätze in welchem Bereich zu Ihrer Person gespeichert sind, sowie " +
                "ein vollständiger, maschinenlesbarer Export Ihrer Daten.",
        ),
    ) { addCssClasses("text-muted small") }
    val manifestPanel = root.vPanel(spacing = 4)
    val manifestButton = root.actionButton(ActionIcon.VIEW, tr("Auskunftsübersicht anzeigen"), style = ButtonStyle.OUTLINEPRIMARY)
    manifestButton.onClick {
        manifestPanel.removeAll()
        manifestPanel.p(tr("Wird geladen …")) { addCssClasses("text-muted small") }
        AppScope.launch {
            val manifest = guarded { rpcService<IDsgvoService>().exportManifest(myMemberId) }
            manifestPanel.removeAll()
            if (manifest != null) renderExportManifest(manifestPanel, manifest)
        }
    }
    root.link(tr("Vollständigen Datenexport herunterladen (JSON)"), url = dsgvoExportUrl(myMemberId), target = "_blank")
    root.div(
        tr(
            "Enthält Ihre eigenen Texte sowie an Sie gerichtete Direktnachrichten. Fremde Beiträge in Gruppenchats sind nur als Anzahl enthalten.",
        ),
    ) { addCssClasses("text-muted small") }

    // V1.9.388: every export of the own data made by an administrator is listed (without naming the administrator).
    root.h2(tr("Auskünfte durch Administratoren")) { addCssClass("h5") }
    val adminExportsPanel = root.vPanel(spacing = 2)
    AppScope.launch {
        val notices = guarded { rpcService<IDsgvoService>().listExportsAboutMe() } ?: return@launch
        if (notices.isEmpty()) {
            adminExportsPanel.p(tr("Bisher hat kein Administrator eine Auskunft über Sie erstellt.")) { addCssClasses("text-muted small") }
        } else {
            notices.forEach { adminExportsPanel.div(formatSystemDateTime(it.occurredAt)) { addCssClass("small") } }
        }
    }

    // V1.3.0 "Öffentliche Transparenz-Startseite" -- additive, stacked BETWEEN "Auskunft" and
    // "Löschung beantragen" (D10 idiom: never a second tab).
    root.h2(tr("Öffentliche Ranglisten")) { addCssClass("h5") }
    root.div(
        tr(
            "Sie können freiwillig zustimmen, dass Ihr Anzeigename zusammen mit Ihrem freien LTR-Guthaben " +
                "bzw. Ihrer Spendensumme dieses Jahres auf der öffentlichen Transparenzseite erscheint. Beide " +
                "Einwilligungen sind unabhängig voneinander und jederzeit mit einem Klick widerrufbar.",
        ),
    ) { addCssClasses("text-muted small") }
    renderPublicRankingConsentSection(root)

    // V1.9.221: the request form starts closed; one button in the title row opens it (R36B).
    val erasureTitleSlot = root.sectionTitleRow(tr("Löschung beantragen"))
    val formHolder = root.vPanel(spacing = 6)
    val statusPanel = root.vPanel(spacing = 6)
    collapsibleCreateForm<Unit>(
        actionSlot = erasureTitleSlot,
        formHost = formHolder,
        buttonLabel = tr("Antrag stellen"),
        formId = "dsgvo-erasure-request",
    ) { _, close ->
        renderErasureRequestForm(this, myMemberId, close) { request -> renderOwnErasureStatusCard(statusPanel, request) }
    }

    // V1.9.220: the last self-service block, before the admin areas.
    renderLeaveMembership(root)
}

// ================================================================================================
// V1.3.0 "Öffentliche Transparenz-Startseite" -- opt-in consent for the two public leaderboards
// ================================================================================================

/**
 * Loads the caller's own current consent state once, then renders one toggle card per
 * [PublicRankingKind]. No confirmation dialog on WIDERRUF (D9/D10 wording: "ein Klick, ohne
 * Bestätigungsdialog-Hürde") -- a friction point here would work AGAINST the member's own privacy
 * interest, unlike the erasure-execution confirmation dialog above (D3(b)-style bar), which guards
 * an irreversible action working IN their favor.
 */
private fun renderPublicRankingConsentSection(root: SimplePanel) {
    val panel = root.vPanel(spacing = 10)
    AppScope.launch {
        val states = guarded { rpcService<IDsgvoService>().getPublicRankingConsents() } ?: return@launch
        // Welle V1.9.20: POLITICIAN_LISTING is not a leaderboard -- it lives on the "Mein öffentliches Profil" card.
        PublicRankingKind.entries.filter { it.isLeaderboard }.forEach { kind ->
            renderPublicRankingConsentToggle(panel, kind, states.firstOrNull { it.kind == kind })
        }
    }
}

/**
 * One consent toggle card with the two-layer disclosure. `internal` since Welle V1.9.20: the
 * "Mein öffentliches Profil" card reuses it for [PublicRankingKind.POLITICIAN_LISTING]. [onChanged]
 * runs after a successful grant/revoke (the profile card refreshes its status line there).
 */
internal fun renderPublicRankingConsentToggle(
    root: SimplePanel,
    kind: PublicRankingKind,
    initialState: PublicRankingConsentStateDto?,
    onChanged: () -> Unit = {},
) {
    val card = root.vPanel(spacing = 4) { addCssClasses("border rounded p-3") }
    val headerRow = card.hPanel(spacing = 8) { addCssClasses("align-items-center") }
    headerRow.div(publicRankingKindLabel(kind)) { addCssClasses("fw-bold flex-grow-1") }
    val toggle = headerRow.checkBox(value = initialState?.effective == true, label = tr("Sichtbar"))

    if (initialState?.supersededByNewVersion == true) {
        card.div(
            tr("Der Hinweistext wurde seither aktualisiert -- bitte erneut zustimmen, damit Ihr Name wieder erscheint."),
        ) { addCssClasses("text-warning small") }
    }

    // D9/D10: two-layer disclosure, ALWAYS visible next to the toggle -- never behind a
    // "Details anzeigen" link. Filled in once the disclaimer has loaded (below); the toggle stays
    // disabled until then, so a member can never grant based on a text they have not yet seen.
    val disclosurePanel = card.vPanel(spacing = 3)
    toggle.disabled = true

    var currentDisclaimer: PublicRankingConsentDisclaimerDto? = null
    AppScope.launch {
        val disclaimer = guarded { rpcService<IDsgvoService>().getPublicRankingConsentDisclaimer(kind) }
        toggle.disabled = false
        if (disclaimer == null) return@launch
        currentDisclaimer = disclaimer
        disclosurePanel.untrustedDiv(disclaimer.headline, className = "small fw-bold")
        disclaimer.keyPoints.forEach { point -> disclosurePanel.div(point) { addCssClasses("text-muted small") } }
        disclosurePanel.untrustedDiv(disclaimer.text) {
            addCssClasses("text-muted small border rounded p-2 lapis-legal-text")
        }
    }

    if (kind.isLeaderboard) {
        card.div(tr("Ihr Name erscheint nur, wenn mindestens fünf Mitglieder in diese Rangliste eingewilligt haben.")) {
            addCssClasses("text-muted small")
        }
    }

    toggle.onClick {
        val wantsGranted = toggle.value == true
        val disclaimer = currentDisclaimer
        if (wantsGranted && disclaimer == null) {
            toggle.value = false
            notifyError(tr("Einwilligungstext konnte nicht geladen werden -- bitte erneut versuchen."))
            return@onClick
        }
        toggle.disabled = true
        AppScope.launch {
            val result =
                if (wantsGranted) {
                    guarded { rpcService<IDsgvoService>().grantPublicRankingConsent(kind, disclaimer!!.version, disclaimer.sha256) }
                } else {
                    guarded { rpcService<IDsgvoService>().revokePublicRankingConsent(kind) }
                }
            toggle.disabled = false
            if (result != null) {
                toggle.value = result.effective
                notifySuccess(if (wantsGranted) tr("Einwilligung gespeichert.") else tr("Einwilligung widerrufen."))
                onChanged()
            } else {
                toggle.value = !wantsGranted
            }
        }
    }
}

internal fun publicRankingKindLabel(kind: PublicRankingKind): String =
    when (kind) {
        PublicRankingKind.LTR_HOLDINGS -> gettext("LTR-Guthaben")
        PublicRankingKind.DONATIONS -> gettext("Spenden")
        PublicRankingKind.POLITICIAN_LISTING -> gettext("Öffentliche Politiker-Seite")
    }

private fun renderExportManifest(
    panel: SimplePanel,
    manifest: ExportManifestDto,
) {
    panel.div(gettext("Stand: %1", formatSystemDateTime(manifest.generatedAt))) { addCssClasses("text-muted small") }
    if (manifest.sectionCounts.isEmpty()) {
        panel.div(tr("Keine Daten in den registrierten Bereichen gefunden.")) { addCssClasses("text-muted small") }
        return
    }
    manifest.sectionCounts.entries.sortedBy { it.key }.forEach { (section, count) ->
        val row = panel.hPanel(spacing = 8) { addCssClasses("small") }
        row.div(section) { addCssClasses("flex-grow-1") }
        row.div(count.toString())
    }
}

/**
 * D5: erasure-mode disclosure as a `select` + a reactive caption beneath it that updates on
 * `.subscribe { }`, per [LedgerScreen]'s D11 reactive-gating idiom -- this is the FIRST of the
 * three times this workflow shows the mode's plain-language consequence (request time; read-only
 * again in the ADMIN queue row; a third and final time in [executeErasureConfirmDialog] at the
 * point of irrevocable commitment).
 */
private fun renderErasureRequestForm(
    root: SimplePanel,
    myMemberId: String,
    collapse: (saved: Boolean) -> Unit,
    onRequested: (ErasureRequestDto) -> Unit,
): FormSnapshot {
    val panel = root.vPanel(spacing = 6) { addCssClasses("border rounded p-3") }

    val modeOptions = ErasureMode.entries.map { it.name to erasureModeLabel(it) }
    val modeSelect = panel.select(options = modeOptions, value = ErasureMode.ANONYMIZE.name, label = tr("Art der Löschung"))
    val modeCaption = panel.div(erasureModeDescription(ErasureMode.ANONYMIZE)) { addCssClasses("text-muted small") }
    modeSelect.subscribe { value ->
        modeCaption.content = value?.let { erasureModeDescription(ErasureMode.valueOf(it)) } ?: ""
    }

    val reasonInput = panel.textArea(label = tr("Begründung"), rows = 2)
    val errorBox =
        panel.div().apply {
            addCssClass("text-danger")
            hide()
        }

    val buttons = panel.hPanel(spacing = 8)
    val submitButton = buttons.actionButton(ActionIcon.SEND, tr("Löschung beantragen"), style = ButtonStyle.PRIMARY)
    buttons.add(collapseCancelButton(collapse))
    // D10(b): permanent, always visible directly under the submit button -- not conditional on
    // whether a request was just made this visit.
    panel.div(tr(ERASURE_SELF_STATUS_VISIBILITY_CAPTION)) { addCssClasses("text-muted small") }

    submitButton.onClick {
        errorBox.hide()
        val reason = reasonInput.value.orEmpty().trim()
        val modeValue = modeSelect.value

        if (!Validation.isNonBlank(reason) || modeValue == null) {
            errorBox.content = tr("Bitte eine Begründung angeben.")
            errorBox.show()
            return@onClick
        }

        submitButton.disabled = true
        AppScope.launch {
            val result =
                guarded { rpcService<IDsgvoService>().requestErasure(myMemberId, reason, ErasureMode.valueOf(modeValue)) }
            submitButton.disabled = false
            if (result != null) {
                notifySuccess(tr("Löschung wurde beantragt."))
                reasonInput.value = null
                onRequested(result)
                collapse(true)
            }
        }
    }
    return FormSnapshot { listOf(modeSelect.value.orEmpty(), reasonInput.value.orEmpty()) }
}

private fun renderOwnErasureStatusCard(
    panel: SimplePanel,
    request: ErasureRequestDto,
) {
    panel.removeAll()
    val card = panel.vPanel(spacing = 6) { addCssClasses("border rounded p-3") }
    card.div(tr("Ihr Löschantrag")) { addCssClass("fw-bold") }
    card.erasureStepTracker(request)
    card.div(gettext("Gewählter Modus: %1", erasureModeLabel(request.mode))) { addCssClasses("small") }
    card.div(erasureModeDescription(request.mode)) { addCssClasses("text-muted small") }
    card.div(gettext("Begründung: %1", request.reason)) { addCssClasses("text-muted small") }
}

// ================================================================================================
// ADMIN tier -- "Anträge verwalten": listErasureRequests / decideErasure / executeErasure
// ================================================================================================

private fun renderAdminQueueSection(root: SimplePanel) {
    val filterRow = root.lapisToolbar()
    val statusOptions = listOf("" to tr("Alle Status")) + ErasureStatus.entries.map { it.name to erasureStatusLabel(it) }
    val statusSelect = filterRow.select(options = statusOptions, value = "", label = tr("Status"))
    val filterButton = filterRow.actionButton(ActionIcon.FILTER, tr("Filtern"), style = ButtonStyle.OUTLINESECONDARY)

    val listPanel = root.vPanel(spacing = 8)

    fun refreshList() {
        listPanel.removeAll()
        val status = parseOptionalEnum<ErasureStatus>(statusSelect.value)
        AppScope.launch {
            val requests = guarded { rpcService<IDsgvoService>().listErasureRequests(status) } ?: return@launch
            if (requests.isEmpty()) {
                listPanel.p(tr("Keine Anträge für diese Filter gefunden."))
                return@launch
            }
            requests.forEach { request -> renderAdminRequestRow(listPanel, request, ::refreshList) }
        }
    }
    filterButton.onClick { refreshList() }
    refreshList()
}

private fun renderAdminRequestRow(
    panel: SimplePanel,
    request: ErasureRequestDto,
    onChanged: () -> Unit,
) {
    val row = panel.vPanel(spacing = 6) { addCssClasses("border rounded p-2") }
    val headerRow = row.hPanel(spacing = 8) { addCssClasses("align-items-center flex-wrap") }
    headerRow.untrustedCardTitle(request.subjectDisplayName)
    headerRow.typeBadge(erasureModeLabel(request.mode), erasureModeColor(request.mode))

    row.erasureStepTracker(request)
    row.div(gettext("Begründung: %1", request.reason)) { addCssClasses("small") }
    // D5: the same plain-language consequence line the requesting member saw, read-only, verbatim
    // -- a deciding ADMIN sees exactly what the requester saw, not a re-paraphrased version.
    row.div(erasureModeDescription(request.mode)) { addCssClasses("text-muted small") }
    row.legalHoldIndicator(request.legalHold)

    if (request.status == ErasureStatus.REQUESTED) {
        renderDecidePanel(row, request, onChanged)
    }
    if (request.status == ErasureStatus.APPROVED && request.subjectIsAdmin) {
        // Welle V1.9.57 "Admin-Peer-Schutz": an administrator's account is erased only after the role was taken away. The button stays
        // visible and disabled; the reason is text next to it.
        val executeButton = row.actionButton(ActionIcon.DELETE, tr("Endgültig löschen"), style = ButtonStyle.DANGER)
        executeButton.disabled = true
        row.peerProtectionNotice(peerDenyText(PeerDenyReason.TARGET_IS_ADMIN, PeerAction.ERASE))
    } else if (request.status == ErasureStatus.APPROVED) {
        val executeButton = row.actionButton(ActionIcon.DELETE, tr("Endgültig löschen"), style = ButtonStyle.DANGER)
        executeButton.onClick {
            executeErasureConfirmDialog(request) {
                executeButton.disabled = true
                AppScope.launch {
                    val result = guarded { rpcService<IDsgvoService>().executeErasure(request.id) }
                    executeButton.disabled = false
                    if (result != null) {
                        notifySuccess(tr("Löschung wurde ausgeführt."))
                        onChanged()
                    }
                }
            }
        }
    }
}

private fun renderDecidePanel(
    row: SimplePanel,
    request: ErasureRequestDto,
    onDecided: () -> Unit,
) {
    val decidePanel = row.vPanel(spacing = 6) { addCssClasses("border-top pt-2 mt-2") }
    val noteInput = decidePanel.textArea(label = tr("Entscheidungsnotiz (optional)"), rows = 2)
    val buttonsRow = decidePanel.hPanel(spacing = 8)
    val approveButton = buttonsRow.actionButton(ActionIcon.APPROVE, tr("Genehmigen"), style = ButtonStyle.SUCCESS)
    val rejectButton = buttonsRow.actionButton(ActionIcon.REJECT, tr("Ablehnen"), style = ButtonStyle.OUTLINEDANGER)

    fun decide(approve: Boolean) {
        approveButton.disabled = true
        rejectButton.disabled = true
        val note = noteInput.value?.trim()?.takeIf { it.isNotBlank() }
        AppScope.launch {
            val result = guarded { rpcService<IDsgvoService>().decideErasure(request.id, approve, note) }
            approveButton.disabled = false
            rejectButton.disabled = false
            if (result != null) {
                notifySuccess(if (approve) tr("Antrag wurde genehmigt.") else tr("Antrag wurde abgelehnt."))
                onDecided()
            }
        }
    }
    approveButton.onClick { decide(true) }
    rejectButton.onClick { decide(false) }
}

/**
 * `executeErasure`'s irreversibility -- matches or exceeds Backup-restore's D3(b) bar, per the
 * task's own explicit requirement. Every line of copy below is the design review's exact wording;
 * the mode's plain-language consequence line is repeated here a third and final time (D5), right at
 * the point of irrevocable commitment (Rams: "as little as possible, but not less than needed").
 */
private fun executeErasureConfirmDialog(
    request: ErasureRequestDto,
    onConfirm: () -> Unit,
) {
    val modal = Modal(caption = tr("Löschung endgültig ausführen"))
    modal.div(tr("Diese Löschung ist ENDGÜLTIG und kann nicht rückgängig gemacht werden.")) { addCssClasses("fw-bold text-danger") }
    modal.div(gettext("Betroffenes Mitglied: %1", request.subjectDisplayName))
    modal.div(gettext("Gewählter Modus: %1", erasureModeLabel(request.mode))) { addCssClasses("fw-bold mt-1") }
    modal.div(erasureModeDescription(request.mode))
    request.decisionNote?.takeIf { it.isNotBlank() }?.let { note ->
        modal.div(gettext("Entscheidungsnotiz: %1", note)) { addCssClasses("small text-muted mt-1") }
    }

    modal.addButton(newActionButton(ActionIcon.CANCEL, tr("Abbrechen"), ButtonStyle.SECONDARY).apply { onClick { modal.hide() } })
    modal.addButton(
        newActionButton(ActionIcon.DELETE, tr("Endgültig löschen"), ButtonStyle.DANGER).apply {
            onClick {
                modal.hide()
                onConfirm()
            }
        },
    )
    modal.show()
}

/**
 * D6: read-only, always rendered -- `false` (today's only real value, see [ErasureRequestDto]
 * KDoc/`ErasureRequestTable.legalHold` column: no RPC method anywhere ever sets this to `true`)
 * shown quietly, no badge; `true` would render as a blocking banner. This branch is dead until a
 * future wave adds a `setLegalHold`-shaped method -- do not delete it as unreachable, it is a
 * deliberate guard so the code path exists and is correct even though it cannot fire today.
 */
private fun SimplePanel.legalHoldIndicator(legalHold: Boolean) {
    if (legalHold) {
        div(tr("Legal Hold aktiv -- Löschung darf nicht ausgeführt werden.")) { addCssClasses("alert alert-danger") }
    } else {
        div(tr("Kein Legal Hold")) { addCssClasses("text-muted small") }
    }
}

// ================================================================================================
// D4: three-step workflow visualization -- shared by the self-service status card and every ADMIN
// queue row, so a member and an ADMIN looking at the same request see the identical tracker.
// ================================================================================================

private fun SimplePanel.erasureStepTracker(request: ErasureRequestDto) {
    val states = erasureStepStates(request.status)
    val pillRow = hPanel(spacing = 8) { addCssClasses("align-items-center flex-wrap") }

    fun pill(
        label: String,
        state: ErasureStepState,
        color: String,
    ) {
        if (state == ErasureStepState.FUTURE) pillRow.typeBadge(label, "secondary") else pillRow.statusBadge(label, color)
    }
    pill(tr("Beantragt"), states[0], "secondary")
    pill(erasureStep2Label(request.status), states[1], erasureStep2Color(request.status))
    pill(tr("Ausgeführt"), states[2], "danger")

    val captionPanel = vPanel(spacing = 2) { addCssClasses("small text-muted") }
    captionPanel.div(erasureRequestedCaption(request))
    erasureDecidedCaption(request)?.let { captionPanel.div(it) }
    erasureExecutedCaption(request)?.let { captionPanel.div(it) }
}

// ================================================================================================
// DSGVO-specific audit trail (ADMIN only) -- rein informativ, keine Aktionen auf dieser Liste
// ================================================================================================

private fun renderDsgvoAuditLogSection(root: SimplePanel) {
    val filterRow = root.lapisToolbar()
    val subjectInput = filterRow.text(label = tr("Betroffenes Mitglied (ID, optional)"))
    val filterButton = filterRow.actionButton(ActionIcon.FILTER, tr("Filtern"), style = ButtonStyle.OUTLINESECONDARY)
    val statusRegion = root.dataStatusRegion()
    val listPanel = root.vPanel(spacing = 6)
    // V1.9.393: keyset pages, newest first. The counter and the button are created once, outside the rebuilt list.
    val countsLabel = root.div().apply { addCssClasses("text-muted small") }
    val loadMoreButton =
        root.button(tr("Mehr laden"), style = ButtonStyle.OUTLINESECONDARY) {
            addCssClass("align-self-start")
        }
    loadMoreButton.hide()

    var generation = 0
    var loading = false
    var loadedCount = 0
    var cursor: DsgvoAuditLogEntryDto? = null
    var subjectId: String? = null

    fun loadPage(reset: Boolean) {
        if (!reset && loading) return
        if (reset) {
            generation++
            loadedCount = 0
            cursor = null
            subjectId = subjectInput.value?.trim()?.takeIf { it.isNotBlank() }
            listPanel.removeAll()
            countsLabel.content = ""
            loadMoreButton.hide()
            statusRegion.showLoading()
        }
        val mine = generation
        val last = cursor
        loading = true
        loadMoreButton.markLoading(true)
        AppScope.launch {
            val entries =
                guarded {
                    rpcService<IDsgvoService>().listAuditLogPage(
                        subjectMemberId = subjectId,
                        beforeOccurredAt = last?.occurredAt,
                        beforeId = last?.id,
                        limit = DSGVO_AUDIT_PAGE_SIZE,
                    )
                }
            if (mine != generation) return@launch
            loading = false
            loadMoreButton.markLoading(false)
            statusRegion.clearStatus()
            if (entries == null) {
                if (reset) listPanel.dataErrorState(onRetry = { loadPage(true) })
                return@launch
            }
            if (reset && entries.isEmpty()) {
                listPanel.p(tr("Keine Einträge gefunden."))
                return@launch
            }
            entries.forEach { entry -> renderDsgvoAuditLogRow(listPanel, entry) }
            loadedCount += entries.size
            cursor = entries.lastOrNull() ?: cursor
            val hasMore = entries.size == DSGVO_AUDIT_PAGE_SIZE
            countsLabel.content = dataCountText(shown = loadedCount, loaded = loadedCount, hasMore = hasMore)
            if (hasMore) loadMoreButton.show() else loadMoreButton.hide()
        }
    }
    filterButton.onClick { loadPage(true) }
    loadMoreButton.onClick { loadPage(false) }
    loadPage(true)
}

/** V1.9.393: entries per page of the DSGVO log. */
private const val DSGVO_AUDIT_PAGE_SIZE = 100

private fun renderDsgvoAuditLogRow(
    panel: SimplePanel,
    entry: DsgvoAuditLogEntryDto,
) {
    val row = panel.vPanel(spacing = 4) { addCssClasses("border rounded p-2") }
    val headerRow = row.hPanel(spacing = 8) { addCssClasses("align-items-center") }
    headerRow.statusBadge(dsgvoAuditActionLabel(entry.action), dsgvoAuditActionColor(entry.action))
    headerRow.div(formatSystemDateTime(entry.occurredAt)) { addCssClasses("flex-grow-1 text-muted small") }

    row.div(gettext("Akteur: %1 · Betroffenes Mitglied: %2", dsgvoAuditActorDisplayText(entry), entry.subjectMemberId)) {
        addCssClasses("text-muted small")
    }
    entry.legalBasis?.let { row.div(gettext("Rechtsgrundlage: %1", it)) { addCssClasses("text-muted small") } }
    if (entry.outcome.isNotEmpty()) {
        row.div(tr("Ergebnis:")) { addCssClasses("small mt-1") }
        entry.outcome.forEach { outcome ->
            val retentionSuffix = outcome.retentionReason?.let { gettext(" (%1)", it) } ?: ""
            row.div(
                gettext(
                    "%1: %2 anonymisiert, %3 gelöscht, %4 beibehalten",
                    outcome.table,
                    outcome.rowsAnonymized,
                    outcome.rowsDeleted,
                    outcome.rowsRetained,
                ) + retentionSuffix,
            ) { addCssClasses("small text-muted") }
        }
    }
}

/** No display-name resolution exists for [DsgvoAuditLogEntryDto.actorMemberId] server-side (unlike
 * `AuditLogEntryDto.actorMemberDisplayName` on the GoBD ledger audit log) -- shown as the raw
 * member ID, honestly, rather than fabricating a lookup this wave's scope does not cover. */
fun dsgvoAuditActorDisplayText(entry: DsgvoAuditLogEntryDto): String {
    val actorId = entry.actorMemberId ?: return gettext("Systemvorgang (kein Akteur hinterlegt)")
    return if (entry.actorRole != null) gettext("%1 (%2)", actorId, entry.actorRole) else actorId
}

// ================================================================================================
// Pure helpers -- covered by DsgvoRightsScreenTest.kt
// ================================================================================================

fun dsgvoExportUrl(memberId: String): String = "/api/dsgvo/members/$memberId/export"

/** D10(b)'s exact permanent caption -- honest about the un-fetchable prior-request-status gap
 * rather than silently losing the status card on a reload. */
const val ERASURE_SELF_STATUS_VISIBILITY_CAPTION =
    "Der Status eines Antrags ist nur für die aktuelle Sitzung sichtbar. Für den Stand eines " +
        "früheren Antrags wenden Sie sich bitte an eine Administratorin oder einen Administrator."

/** D4: which of the three tracker pills is filled-solid ("PAST"/"CURRENT", rendered via
 * [statusBadge]) vs. outlined-and-greyed ("FUTURE", rendered via [typeBadge]). [ErasureStatus.REJECTED]
 * is a terminal state with no execution step -- its third pill still renders, but stays FUTURE
 * forever, which reads correctly as "never reached" without needing a fourth, rejection-specific
 * pill shape. */
enum class ErasureStepState { PAST, CURRENT, FUTURE }

fun erasureStepStates(status: ErasureStatus): List<ErasureStepState> =
    when (status) {
        ErasureStatus.REQUESTED -> listOf(ErasureStepState.CURRENT, ErasureStepState.FUTURE, ErasureStepState.FUTURE)
        ErasureStatus.APPROVED -> listOf(ErasureStepState.PAST, ErasureStepState.CURRENT, ErasureStepState.FUTURE)
        ErasureStatus.REJECTED -> listOf(ErasureStepState.PAST, ErasureStepState.CURRENT, ErasureStepState.FUTURE)
        ErasureStatus.COMPLETED -> listOf(ErasureStepState.PAST, ErasureStepState.PAST, ErasureStepState.CURRENT)
    }

/** The second pill's label changes once a decision exists -- "Entschieden" (still pending) vs. the
 * actual verdict ("Genehmigt"/"Abgelehnt"), never the raw enum name. */
fun erasureStep2Label(status: ErasureStatus): String =
    when (status) {
        ErasureStatus.REQUESTED -> gettext("Entschieden")
        ErasureStatus.APPROVED, ErasureStatus.COMPLETED -> gettext("Genehmigt")
        ErasureStatus.REJECTED -> gettext("Abgelehnt")
    }

/** Mirrors [erasureStatusColor]'s own scale for the equivalent status -- only used while the pill is
 * PAST/CURRENT (i.e. never for [ErasureStatus.REQUESTED], where the second pill is always FUTURE and
 * rendered in outline/grey regardless of this color). */
fun erasureStep2Color(status: ErasureStatus): String =
    when (status) {
        ErasureStatus.REQUESTED -> "secondary"
        ErasureStatus.APPROVED, ErasureStatus.COMPLETED -> "warning"
        ErasureStatus.REJECTED -> "dark"
    }

/**
 * [ErasureRequestDto.requestedBy] is a raw member-ID string, not a display name (only
 * [ErasureRequestDto.subjectDisplayName] is resolved server-side) -- deliberate deviation from the
 * design review's literal wording (which compared `subjectDisplayName == requestedBy`, two values of
 * different shape that can never actually be equal): the real, type-correct comparison is
 * `requestedBy == subjectMemberId`, both UUID strings. When they differ (an ADMIN requested on the
 * member's behalf), the raw ID is shown rather than a fabricated display-name lookup this wave's
 * scope does not cover -- same honesty posture as [dsgvoAuditActorDisplayText].
 */
fun erasureRequestedByDisplayText(request: ErasureRequestDto): String =
    if (request.requestedBy == request.subjectMemberId) gettext("Mitglied selbst") else request.requestedBy

fun erasureRequestedCaption(request: ErasureRequestDto): String =
    gettext("Beantragt von %1 am %2", erasureRequestedByDisplayText(request), formatSystemDateTime(request.requestedAt))

fun erasureDecidedCaption(request: ErasureRequestDto): String? {
    val decidedBy = request.decidedBy ?: return null
    val decidedAt = request.decidedAt ?: return null
    val notePart =
        request.decisionNote
            ?.takeIf { it.isNotBlank() }
            ?.let { gettext(": %1", it) }
            .orEmpty()
    return gettext("Entschieden von %1 am %2", decidedBy, formatSystemDateTime(decidedAt)) + notePart
}

/** [ErasureRequestDto] has no `executedBy` field (only [ErasureRequestDto.executedAt]) --
 * deliberate deviation from the design review's literal wording ("Ausgeführt von ${executedAt}",
 * which uses a timestamp as if it were an actor); `executeErasure` is ADMIN-only by role but the DTO
 * does not record which specific ADMIN pressed the button, so this caption says "am", not "von". */
fun erasureExecutedCaption(request: ErasureRequestDto): String? =
    request.executedAt?.let { gettext("Ausgeführt am %1", formatSystemDateTime(it)) }
