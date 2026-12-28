package network.lapis.cloud.client

import io.kvision.core.Container
import io.kvision.form.select.Select
import io.kvision.form.select.select
import io.kvision.form.text.text
import io.kvision.html.Button
import io.kvision.html.ButtonStyle
import io.kvision.html.InputType
import io.kvision.html.button
import io.kvision.html.div
import io.kvision.html.h2
import io.kvision.html.icon
import io.kvision.html.link
import io.kvision.html.p
import io.kvision.html.span
import io.kvision.i18n.I18n
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.modal.Modal
import io.kvision.panel.SimplePanel
import io.kvision.panel.hPanel
import io.kvision.panel.vPanel
import kotlinx.browser.window
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.DeathDateRules
import network.lapis.cloud.shared.domain.FamilyMemberRole
import network.lapis.cloud.shared.domain.LoginMethod
import network.lapis.cloud.shared.domain.MemberAdminPageDto
import network.lapis.cloud.shared.domain.MemberAdminQuery
import network.lapis.cloud.shared.domain.MemberAdminRowDto
import network.lapis.cloud.shared.domain.MemberAdminSort
import network.lapis.cloud.shared.domain.MemberDto
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.MemberStatusSets
import network.lapis.cloud.shared.domain.MemberStatusTransitions
import network.lapis.cloud.shared.domain.MemberTitleRules
import network.lapis.cloud.shared.domain.MembershipTierDto
import network.lapis.cloud.shared.domain.OrganizationSettingsDto
import network.lapis.cloud.shared.domain.PeerAction
import network.lapis.cloud.shared.domain.PeerActionDecisionsDto
import network.lapis.cloud.shared.domain.RegionalChapterRefDto
import network.lapis.cloud.shared.domain.RegionalChapterRules
import network.lapis.cloud.shared.domain.VotingRightSource
import network.lapis.cloud.shared.rpc.DecisionNotificationOutcome
import network.lapis.cloud.shared.rpc.IContributionService
import network.lapis.cloud.shared.rpc.IMemberPhotoService
import network.lapis.cloud.shared.rpc.IMemberPublicProfileService
import network.lapis.cloud.shared.rpc.IMemberService
import network.lapis.cloud.shared.rpc.IRegionalChapterService
import network.lapis.cloud.shared.rpc.IRegistrationService

/**
 * Screen 4 of the V0.7.3 plan -- BOARD/ADMIN only, route-guarded in `Routing.kt` (never even
 * rendered for a plain MEMBER, per the plan). Three sub-sections in this one file, mirroring the
 * existing `renderXSection` grouping convention the old `App.kt` already used: pending
 * applications (approve/reject), the privileged member roster (Welle V1.2.12 -- see
 * [renderMemberRoster]), and direct member creation.
 *
 * **Welle V1.4.4.4 "Familienmitgliedschaften" widened this to also admit TREASURER** -- but only
 * for the roster, and only so a Schatzmeister can reach the "Mitgliedschaftsstufe" section of
 * [openMemberEditorDialog] ([canEditMembershipTierOf] KDoc has the full Rollen-Asymmetrie). The
 * other two sections stay BOARD/ADMIN-exclusive, both server-side (`IRegistrationService
 * .listPendingApplications`/`createMemberDirect` both `requireRole(BOARD, ADMIN)`) and here on the
 * client, so a TREASURER caller is never offered a section the server would reject anyway.
 */
fun renderMemberAdministrationScreen(
    container: SimplePanel,
    requestedMemberId: String? = null,
) {
    val root = container.dataScreenRoot()
    val header = root.pageHeader(tr("Mitgliederverwaltung"), intro = PageIntros.forRoute(Routes.MEMBERS))
    // V1.9.48 (R36B): the host sits directly under the header and exists synchronously; the button is hung in once the sections are built.
    val callerRole = AppState.session?.role
    val isBoardOrAdmin = callerRole == AccountRole.BOARD || callerRole == AccountRole.ADMIN
    val createHost = if (isBoardOrAdmin) root.vPanel(spacing = 6) else null
    // V1.9.226 "LupaBB-Abgleich": ADMIN only (the server gates every call of the sync service on the role as well). A secondary action in its own
    // row under the header -- the action slot of the header holds exactly ONE button, "Mitglied direkt anlegen" (R36).
    // V1.9.401: the same row holds the CSV export (every role of this screen; the server masks what the caller may not see) and, for ADMIN,
    // the import.
    val exportContext = RosterExportContext()
    val secondaryRow = root.buttonRow()
    secondaryRow.actionButton(ActionIcon.DOWNLOAD, tr("CSV exportieren"), style = ButtonStyle.OUTLINESECONDARY) {
        onClick {
            openMemberExportDialog(
                query = exportContext.query(),
                totalCount = exportContext.totalCount,
                privileged = isBoardOrAdmin,
                chapterScoped = false,
            )
        }
    }
    if (callerRole == AccountRole.ADMIN) {
        secondaryRow.actionButton(ActionIcon.UPLOAD, tr("Mitglieder importieren"), style = ButtonStyle.OUTLINESECONDARY) {
            onClick { navigateTo(Routes.MEMBER_IMPORT) }
        }
        secondaryRow.actionButton(ActionIcon.REFRESH, tr("Mit LupaBB abgleichen"), style = ButtonStyle.OUTLINESECONDARY) {
            onClick { navigateTo(Routes.MEMBER_LUPABB_SYNC) }
        }
    }
    // Welle V1.9.14 "Gliederungsverwaltung (Landesverbände), Oberfläche" -- loaded once, BEFORE any
    // of the sections below, and threaded through as a plain parameter (never
    // `session.regionalChaptersExist`, see plan §1 P5: that session flag is stale until the next
    // login/boot-probe, `chapters.isNotEmpty()` is the live source of truth). Not `guarded` -- see
    // `loadRegionalChapterOptionsOrEmpty` KDoc.
    AppScope.launch {
        val chapters = loadRegionalChapterOptionsOrEmpty()
        renderMemberAdministrationSections(
            root,
            chapters,
            callerRole,
            isBoardOrAdmin,
            header,
            createHost,
            requestedMemberId,
            exportContext,
        )
    }
}

/** What the export button above the roster needs from it: the current filter and the number of entries it matches. */
internal class RosterExportContext {
    var query: () -> MemberAdminQuery = { MemberAdminQuery() }
    var totalCount: Int? = null
}

private fun renderMemberAdministrationSections(
    root: SimplePanel,
    chapters: List<RegionalChapterRefDto>,
    callerRole: AccountRole?,
    isBoardOrAdmin: Boolean,
    header: PageHeader,
    createHost: SimplePanel?,
    requestedMemberId: String? = null,
    exportContext: RosterExportContext = RosterExportContext(),
) {
    // Welle V1.9.57 "Admin-Peer-Schutz" -- the card "Ausstehende Freigaben" sits on top, ADMIN only, and exists only while something is
    // in it. A request made from a roster dialog reloads it (`afterChange`); an approval that changed a role/status reloads the roster.
    var reloadCard: () -> Unit = {}
    var reloadRosterOfCard: () -> Unit = {}
    if (callerRole == AccountRole.ADMIN) reloadCard = renderPrivilegedActionsCard(root, onExecuted = { reloadRosterOfCard() })
    // Welle V1.9.134 -- ADMIN only, invisible unless a registration text is still the built-in placeholder.
    if (callerRole == AccountRole.ADMIN) renderAgreementPlaceholderHint(root)
    if (isBoardOrAdmin) renderPendingApplications(root, chapters)
    // Welle V1.9.121: the reconciliation of the legacy country / nationality texts (self-gated: BOARD/ADMIN).
    if (isBoardOrAdmin) renderCountryLegacyMappingCard(root)
    val reloadRoster =
        renderMemberRoster(
            root,
            chapters,
            isBoardOrAdmin = isBoardOrAdmin,
            afterChange = { reloadCard() },
            requestedMemberId = requestedMemberId,
            exportContext = exportContext,
        )
    reloadRosterOfCard = reloadRoster
    // Built exactly once: the sections are assembled once, after the chapter options loaded (or fell back to an empty list).
    if (createHost != null) {
        collapsibleCreateForm<Unit>(
            actionSlot = header.actionSlot,
            formHost = createHost,
            buttonLabel = tr("Mitglied direkt anlegen"),
            formId = "lapis-create-member-direct",
        ) { _, close -> renderDirectMemberCreation(this, chapters, close, reloadRoster) }
    }
    // V1.7.2 sub-wave 2b "Keycloak als externe Benutzerverwaltung -- UI": ADMIN-only (mirrors
    // IKeycloakLinkService's own role gate), and only in Keycloak mode -- see KeycloakLinkScreen.kt
    // class KDoc "house rule ... never offer an action the server rejects anyway".
    if (callerRole == AccountRole.ADMIN && AppState.session?.keycloakMode == true) renderKeycloakLinkSection(root)
    // V1.9.221: the organization-wide settings (time zone, video conference, recording, member finder, tenders and the switch for the public
    // member count) moved to the ADMIN page Organisation (OrganizationScreen.kt). What stays here: a pointer for the ADMIN and the READ-ONLY
    // status line of the public member count, which TREASURER/BOARD/ADMIN alike may see (the same read gate as getOrganizationSettings).
    if (callerRole == AccountRole.ADMIN) renderOrganizationMovedHint(root)
    renderPublicMemberCountStatusLine(root, canAdmin = callerRole == AccountRole.ADMIN)
    // V1.9.145: the bands of the member finder per region (BOARD/ADMIN; draws nothing while the finder is off).
    if (isBoardOrAdmin) renderMemberFinderBoardCard(root)
}

private fun renderPendingApplications(
    root: SimplePanel,
    chapters: List<RegionalChapterRefDto>,
) {
    // V1.9.336: the instance mail language preselects the decision dialogs; loaded once per render, quietly, German until it arrives.
    var instanceMailLanguage = "de"
    AppScope.launch { instanceMailLanguage = loadDecisionMailLanguage() }
    root.h2(tr("Offene Anträge")) { addCssClass("h5") }
    // Welle V1.4.25: `dataSection` + `dataTable` replace the hand-built table -- the same density,
    // loading/error/empty grammar and narrow-viewport card list as the roster below, so the two tables of
    // this screen no longer follow two different conventions. The role column keeps the semantic
    // [accountRoleBadge] (UI theme redesign wave 2026-08-20); `MemberDto.role` (unlike `MemberSummaryDto`)
    // IS available here.
    lateinit var section: DataSection
    section =
        root.dataSection<List<MemberDto>>(
            emptyText = tr("Keine offenen Anträge."),
            isEmpty = { it.isEmpty() },
            load = { guarded { rpcService<IRegistrationService>().listPendingApplications() } },
            render = { panel, applications ->
                panel.dataTable(
                    columns = pendingApplicationColumns(chapters),
                    rows = applications,
                    actions = {
                        actions,
                        application,
                        ->
                        renderPendingApplicationActions(
                            actions,
                            application,
                            chapters,
                            mailLanguage = { instanceMailLanguage },
                            onChanged = { section.reload() },
                        )
                    },
                )
            },
        )
    section.reload()
}

private fun pendingApplicationColumns(chapters: List<RegionalChapterRefDto>): List<DataColumn<MemberDto>> =
    listOf<DataColumn<MemberDto>>(
        DataColumn(
            title = tr("Antragsteller"),
            primary = true,
            cell = { container, application -> container.span(pendingApplicationLabel(application)) },
        ),
        DataColumn(title = tr("Rolle"), cell = { container, application -> container.accountRoleBadge(application.role) }),
    ) +
        if (chapters.isNotEmpty()) {
            listOf(
                DataColumn(
                    title = tr("Landesverband"),
                    cell = { container, application ->
                        val name = chapters.firstOrNull { it.id == application.regionalChapterId }?.name
                        if (name !=
                            null
                        ) {
                            container.untrustedSpan(name)
                        } else {
                            container.span(tr("nicht zugeordnet")) { addCssClass("text-body-secondary") }
                        }
                    },
                ),
            )
        } else {
            emptyList()
        }

private fun pendingApplicationLabel(application: MemberDto): String {
    val friendSince = application.friendSince
    val summary =
        gettext(
            "%1 (%2) -- eingereicht am %3",
            application.displayName,
            application.email,
            formatDate(application.joinedAt),
        )
    // V0.11.0: shows the board that this applicant came from an existing FRIEND account
    // (see MemberDto.friendSince KDoc "load-bearing") -- FriendUpgradePathTest covers the
    // applyForMembership transition itself; this is purely informational.
    return if (friendSince != null) gettext("%1 (Freund-Konto seit %2)", summary, friendSince) else summary
}

private fun renderPendingApplicationActions(
    actionsContainer: Container,
    application: MemberDto,
    chapters: List<RegionalChapterRefDto>,
    mailLanguage: () -> String,
    onChanged: () -> Unit,
) {
    val actionsRow = actionsContainer.hPanel(spacing = 8)
    val approveButton = actionsRow.actionButton(ActionIcon.APPROVE, tr("Annehmen"), style = ButtonStyle.SUCCESS)
    approveButton.onClick {
        approveApplicationDialog(application.displayName, mailLanguage()) { notify, language ->
            AppScope.launch {
                // Welle V1.9.14: RegionalChapterRequiredException is possible here when the enforcement
                // flag is on and no chapter is assigned yet -- regionalChapterGuarded (not guarded) shows
                // the right toast for that case too. V1.9.118: all parameters are passed explicitly (no RPC defaults).
                val result =
                    regionalChapterGuarded {
                        rpcService<IRegistrationService>().approveApplication(application.id, notify, language)
                    }
                if (result != null) {
                    showDecisionToast(
                        toast = decisionToast(name = application.displayName, outcome = result.notification, approved = true),
                    )
                    onChanged()
                }
            }
        }
    }
    val rejectButton = actionsRow.actionButton(ActionIcon.REJECT, tr("Ablehnen"), style = ButtonStyle.OUTLINEDANGER)
    rejectButton.onClick {
        rejectApplicationDialog(application.displayName, mailLanguage()) { reason, notify, language ->
            AppScope.launch {
                val result = guarded { rpcService<IRegistrationService>().rejectApplication(application.id, reason, notify, language) }
                if (result != null) {
                    showDecisionToast(
                        toast = decisionToast(name = application.displayName, outcome = result.notification, approved = false),
                    )
                    onChanged()
                }
            }
        }
    }
    // Welle V1.9.14 -- only offered when chapters exist at all AND the caller may assign one for
    // this row's role/status (same peer-protection predicate the roster editor uses).
    if (chapters.isNotEmpty() &&
        canAssignChapterOf(AppState.session?.role, AppState.session?.memberId, application.role, application.status, false, application.id)
    ) {
        val assignButton = actionsRow.button(tr("Landesverband zuordnen"), style = ButtonStyle.OUTLINESECONDARY)
        assignButton.onClick {
            // Security audit follow-up (untrusted-text sanitization gaps): application.displayName is a member
            // display name, free text -- Modal.caption is a widget-content sink, sanitize the composed result.
            val modal = Modal(caption = sanitizeUntrustedI18nText(gettext("Landesverband für %1", application.displayName)))
            val legendGroup = LegendGroup()
            renderChapterAssignmentSection(modal, application.id, application.regionalChapterId, chapters, legendGroup) {
                modal.hide()
                onChanged()
            }
            modal.addButton(newActionButton(ActionIcon.CLOSE, tr("Schließen"), ButtonStyle.SECONDARY).apply { onClick { modal.hide() } })
            modal.show()
        }
    }
}

/** V1.9.118 -- how a decision toast is shown. */
internal enum class DecisionToastKind { SUCCESS, INFO, WARNING }

/** V1.9.118 -- the text and kind of the toast after a membership decision; one whole sentence per case (no stitched fragments). */
internal data class DecisionToast(
    val message: String,
    val kind: DecisionToastKind,
)

/**
 * V1.9.118 -- what the board is told after approving ([approved] = true) or rejecting an application. The decision always went
 * through; the notification outcome only decides how it is reported: `QUEUED` is "in the outbox", never "delivered", and every
 * outcome in which the person was NOT told is a warning, so the board knows to reach out another way.
 */
internal fun decisionToast(
    name: String,
    outcome: DecisionNotificationOutcome,
    approved: Boolean,
): DecisionToast =
    if (approved) {
        when (outcome) {
            DecisionNotificationOutcome.QUEUED ->
                DecisionToast(
                    message = gettext("%1 wurde aufgenommen. Die Benachrichtigung ist unterwegs.", name),
                    kind = DecisionToastKind.SUCCESS,
                )
            DecisionNotificationOutcome.NOT_REQUESTED ->
                DecisionToast(
                    message = gettext("%1 wurde aufgenommen.", name),
                    kind = DecisionToastKind.SUCCESS,
                )
            DecisionNotificationOutcome.MAIL_DISABLED ->
                DecisionToast(
                    message =
                        gettext(
                            "%1 wurde aufgenommen. Es ist kein E-Mail-Versand eingerichtet, die Person wurde nicht benachrichtigt.",
                            name,
                        ),
                    kind = DecisionToastKind.WARNING,
                )
            DecisionNotificationOutcome.NO_VALID_ADDRESS ->
                DecisionToast(
                    message =
                        gettext(
                            "%1 wurde aufgenommen. Es liegt keine gültige E-Mail-Adresse vor, die Person wurde nicht benachrichtigt.",
                            name,
                        ),
                    kind = DecisionToastKind.WARNING,
                )
            DecisionNotificationOutcome.FAILED ->
                DecisionToast(
                    message = gettext("%1 wurde aufgenommen. Die Benachrichtigung konnte nicht versendet werden.", name),
                    kind = DecisionToastKind.WARNING,
                )
        }
    } else {
        when (outcome) {
            DecisionNotificationOutcome.QUEUED ->
                DecisionToast(
                    message = gettext("%1 wurde abgelehnt. Die Benachrichtigung ist unterwegs.", name),
                    kind = DecisionToastKind.INFO,
                )
            DecisionNotificationOutcome.NOT_REQUESTED ->
                DecisionToast(
                    message = gettext("%1 wurde abgelehnt.", name),
                    kind = DecisionToastKind.INFO,
                )
            DecisionNotificationOutcome.MAIL_DISABLED ->
                DecisionToast(
                    message =
                        gettext(
                            "%1 wurde abgelehnt. Es ist kein E-Mail-Versand eingerichtet, die Person wurde nicht benachrichtigt.",
                            name,
                        ),
                    kind = DecisionToastKind.WARNING,
                )
            DecisionNotificationOutcome.NO_VALID_ADDRESS ->
                DecisionToast(
                    message =
                        gettext(
                            "%1 wurde abgelehnt. Es liegt keine gültige E-Mail-Adresse vor, die Person wurde nicht benachrichtigt.",
                            name,
                        ),
                    kind = DecisionToastKind.WARNING,
                )
            DecisionNotificationOutcome.FAILED ->
                DecisionToast(
                    message = gettext("%1 wurde abgelehnt. Die Benachrichtigung konnte nicht versendet werden.", name),
                    kind = DecisionToastKind.WARNING,
                )
        }
    }

private fun showDecisionToast(toast: DecisionToast) =
    when (toast.kind) {
        DecisionToastKind.SUCCESS -> notifySuccess(toast.message)
        DecisionToastKind.INFO -> notifyInfo(toast.message)
        DecisionToastKind.WARNING -> notifyWarning(toast.message)
    }

/** V1.9.118 -- the "notify the person by e-mail" tick box and the mail-language choice of a decision dialog. */
internal class DecisionNotifyControls(
    private val notifyField: LapisField,
    private val languageField: LapisField,
    private val fallbackLanguage: String,
) {
    /** Whether the person is to be told by e-mail. */
    val notify: Boolean get() = notifyField.value == "true"

    /** The language of the first mail block; the preselected one when nothing is chosen. */
    val language: String get() = languageField.value.ifBlank { fallbackLanguage }
}

/**
 * V1.9.118 -- adds the notification fields to the decision [form]: a tick box (on by default, shown for every decision) with the
 * one-line [help] text, and below it the language choice (only while ticked, preselected with the instance mail language, German if unknown).
 * The language names are shown in their own language and never translated, like the language switcher.
 */
internal fun LapisForm.addDecisionNotifyControls(
    help: String,
    defaultMailLanguage: String = "de",
): DecisionNotifyControls {
    val preselected = decisionMailLanguageOf(defaultMailLanguage)
    var languageSelect: Select? = null
    val notifyField =
        checkField(label = tr("Person per E-Mail benachrichtigen"), value = true, hint = help) { box ->
            box.subscribe { checked -> if (checked) languageSelect?.show() else languageSelect?.hide() }
        }
    val languageField =
        selectField(label = tr("Sprache der E-Mail"), options = MAIL_LANGUAGES, value = preselected) { languageSelect = it }
    return DecisionNotifyControls(notifyField = notifyField, languageField = languageField, fallbackLanguage = preselected)
}

/** V1.9.118 -- approving asks whether (and in which language) to tell the person; the decision itself needs no further input. */
internal fun approveApplicationDialog(
    applicantName: String,
    defaultMailLanguage: String = "de",
    onConfirm: (notify: Boolean, language: String) -> Unit,
) {
    // applicantName is a member display name, free text -- sanitize the composed caption like rejectApplicationDialog does.
    val modal = Modal(caption = sanitizeUntrustedI18nText(gettext("Antrag von %1 annehmen", applicantName)))
    val form = modal.lapisForm()
    val controls =
        form.addDecisionNotifyControls(
            help = tr("Die Person erhält eine kurze Standardnachricht mit Anmeldelink."),
            defaultMailLanguage = defaultMailLanguage,
        )
    form.finish()
    val approveButton = newActionButton(ActionIcon.APPROVE, tr("Annehmen"), ButtonStyle.SUCCESS)
    approveButton.onClick {
        modal.hide()
        onConfirm(controls.notify, controls.language)
    }
    modal.addButton(newActionButton(ActionIcon.CANCEL, tr("Abbrechen"), ButtonStyle.SECONDARY).apply { onClick { modal.hide() } })
    modal.addButton(approveButton)
    modal.show()
}

/** Reject requires a non-blank reason -- see `IRegistrationService.rejectApplication` KDoc, a real
 * modal input rather than a bare confirm, since [confirmDialog] has no input field of its own.
 * V1.9.118: also asks whether the person is told (a neutral mail without the reason) and in which language. */
internal fun rejectApplicationDialog(
    applicantName: String,
    defaultMailLanguage: String = "de",
    onConfirm: (reason: String, notify: Boolean, language: String) -> Unit,
) {
    // Security audit follow-up (untrusted-text sanitization gaps): applicantName is a member display name, free
    // text -- Modal.caption is a widget-content sink like div/span/p, sanitize the whole composed result.
    val modal = Modal(caption = sanitizeUntrustedI18nText(gettext("Antrag von %1 ablehnen", applicantName)))
    modal.p(tr("Bitte geben Sie einen Ablehnungsgrund an. Er wird nur intern gespeichert und nicht an die Person gesendet."))
    // Formular-Grammatik (V1.4.29): das früher UNBESCHRIFTETE Pflichtfeld hat jetzt ein Label, einen Feldfehler und einen
    // Fokus dorthin. Die Serverregel (nicht leer) bleibt unverändert; die Regel hier spiegelt sie nur früher.
    val form = modal.lapisForm()
    val reasonField =
        form.textAreaField(
            label = tr("Begründung"),
            rows = 3,
            required = true,
            requiredMessage = gettext("Bitte einen Grund angeben."),
        )
    val controls =
        form.addDecisionNotifyControls(
            help = tr("Die Person erhält eine kurze, neutrale Nachricht ohne Begründung."),
            defaultMailLanguage = defaultMailLanguage,
        )
    form.finish()
    val rejectButton = newActionButton(ActionIcon.REJECT, tr("Ablehnen"), ButtonStyle.DANGER)
    rejectButton.onClick {
        if (!form.validateAndReport()) return@onClick
        val reason = reasonField.value.trim()
        modal.hide()
        onConfirm(reason, controls.notify, controls.language)
    }
    modal.addButton(newActionButton(ActionIcon.CANCEL, tr("Abbrechen"), ButtonStyle.SECONDARY).apply { onClick { modal.hide() } })
    modal.addButton(rejectButton)
    modal.show()
}

// ── Welle V1.2.12 -- privilegiertes Roster + vollständige Bearbeitung ──────────────────────────

/**
 * Client-side filter/sort/paging state for [renderMemberRoster] -- bundled into one data class so
 * "reload the same page with the filter/search/offset preserved" after a save (Jobs/Atkinson
 * review point: never drop the operator back to page 1 / an unfiltered view just because they
 * edited one row) is a single `copy()`, not five scattered `var`s to keep in sync by hand.
 */
internal data class RosterState(
    val search: String = "",
    val statuses: Set<MemberStatus> = emptySet(),
    val sort: MemberAdminSort = MemberAdminSort.NAME_ASC,
    val offset: Int = 0,
    /** Welle V1.9.14 -- see [ChapterFilter]. */
    val chapterFilter: ChapterFilter = ChapterFilter.All,
    /** V1.9.141 -- country filter (BOARD/ADMIN only); `null` = all countries. */
    val countryCode: String? = null,
    /** The `?member=` deep link: the roster shows exactly this member (and opens the editor once). */
    val memberId: String? = null,
    /** V154 -- roster filter "Nur Gründungsmitglieder". */
    val foundingMemberOnly: Boolean = false,
)

private val STATUS_CHIPS: List<MemberStatus?> =
    listOf(null, MemberStatus.ACTIVE, MemberStatus.WITHDRAWN, MemberStatus.DONOR, MemberStatus.DECEASED)

/**
 * Welle V1.9.14 "Gliederungsverwaltung (Landesverbände), Oberfläche" -- the roster's chapter
 * filter, kept as a closed set rather than a bare `String?` so [toQueryFields] can guarantee
 * `regionalChapterId`/`unassignedOnly` are NEVER both set at once (the server throws
 * `BadRequestException` if they are, see `MemberAdminQuery.regionalChapterId` KDoc).
 */
internal sealed interface ChapterFilter {
    data object All : ChapterFilter

    data object Unassigned : ChapterFilter

    data class Chapter(
        val id: String,
    ) : ChapterFilter
}

/** `(regionalChapterId, unassignedOnly)` -- never both set. */
internal fun ChapterFilter.toQueryFields(): Pair<String?, Boolean> =
    when (this) {
        ChapterFilter.All -> null to false
        ChapterFilter.Unassigned -> null to true
        is ChapterFilter.Chapter -> id to false
    }

/** Sentinel select value for [ChapterFilter.Unassigned] -- never collides with a real chapter UUID. */
internal const val CHAPTER_FILTER_UNASSIGNED_VALUE = "__unassigned__"

/** Parses a `selectField` value into a [ChapterFilter]: `""` -> [ChapterFilter.All], the sentinel -> [ChapterFilter.Unassigned], else a chapter id. */
internal fun chapterFilterFromSelectValue(value: String?): ChapterFilter =
    when {
        value.isNullOrBlank() -> ChapterFilter.All
        value == CHAPTER_FILTER_UNASSIGNED_VALUE -> ChapterFilter.Unassigned
        else -> ChapterFilter.Chapter(value)
    }

/** Extracted from [renderMemberRoster]'s inline `load` so [ChapterFilterTest] can cover it without a DOM. */
internal fun rosterQuery(state: RosterState): MemberAdminQuery {
    val (chapterId, unassignedOnly) = state.chapterFilter.toQueryFields()
    return MemberAdminQuery(
        search = state.search.ifBlank { null },
        statuses = state.statuses,
        sort = state.sort,
        offset = state.offset,
        regionalChapterId = chapterId,
        unassignedOnly = unassignedOnly,
        countryCode = state.countryCode?.takeIf { it.isNotBlank() },
        memberId = state.memberId,
        foundingMemberOnly = state.foundingMemberOnly,
    )
}

/**
 * Replaces the old `renderMemberDirectory` -- that function's own KDoc ("dafür existiert aktuell
 * keine privilegierte Leseschnittstelle") is, as of this wave, no longer true:
 * `IMemberService.listMembersForAdministration` is exactly that interface. BOARD/ADMIN/TREASURER
 * (Welle V1.4.4.4 widened `listMembersForAdministration`'s own server-side gate from `isPrivileged`
 * to also admit TREASURER, purely so a Schatzmeister can reach the "Mitgliedschaftsstufe" section --
 * see this file's class KDoc and [canEditMembershipTierOf]) -- server-side re-enforces this
 * independently, this is not the only gate.
 */
private fun renderMemberRoster(
    root: SimplePanel,
    chapters: List<RegionalChapterRefDto>,
    isBoardOrAdmin: Boolean = false,
    afterChange: () -> Unit = {},
    requestedMemberId: String? = null,
    exportContext: RosterExportContext = RosterExportContext(),
): () -> Unit {
    root.h2(tr("Mitgliederverzeichnis")) { addCssClass("h5") }
    if (requestedMemberId != null) {
        root.div {
            addCssClasses("alert alert-info d-flex flex-wrap gap-2 align-items-center mb-2")
            setAttribute("role", "status")
            span(tr("Gefiltert auf ein Mitglied."))
            link(tr("Alle Mitglieder anzeigen"), url = "#${Routes.MEMBERS}")
        }
    }
    var openRequestedOnce = requestedMemberId == null

    var state = RosterState(memberId = requestedMemberId)
    exportContext.query = { rosterQuery(state) }
    // Set by a sort click, consumed by the render of THAT click's load: hands the keyboard focus back to
    // the header button of the clicked column (the re-render destroys the one the user just pressed).
    // Expires when that load fails, is superseded or renders no table (see [SortFocusRequest]).
    val sortFocus = SortFocusRequest()

    val filterRow = root.lapisToolbar()
    val searchInput = filterRow.text(label = tr("Suche nach Name, E-Mail oder Personennummer"))
    // Welle V1.9.14 -- only rendered once chapters actually exist (mirrors every other chapter-UI
    // element's `chapters.isNotEmpty()` gate, plan §1 P5).
    val chapterFilterSelect =
        if (chapters.isNotEmpty()) {
            filterRow.select(
                label = tr("Landesverband"),
                options =
                    listOf("" to tr("Alle Landesverbände"), CHAPTER_FILTER_UNASSIGNED_VALUE to tr("Nicht zugeordnet")) +
                        untrustedOptions(chapters.map { it.id to it.name }),
                value = "",
            )
        } else {
            null
        }
    // V1.9.141 -- country filter, BOARD/ADMIN only (the server rejects it for anyone else, and the column is not shown to them).
    val countryFilterSelect =
        if (isBoardOrAdmin) {
            filterRow.countrySelect(value = null, label = tr("Land")) {
                options = listOf("" to tr("Alle Länder")) + options.orEmpty().filter { it.first.isNotEmpty() }
            }
        } else {
            null
        }
    // V154 -- founding-member filter (a fact about the membership, visible to every roster caller; the server filters).
    val foundingFilterSelect =
        filterRow.select(
            label = tr("Gründungsmitglied"),
            options = listOf("" to tr("Alle"), "yes" to tr("Nur Gründungsmitglieder")),
            value = "",
        )
    // V1.9.405: the chips wrap onto a second line on a phone instead of shrinking until their labels overlap.
    val chipsRow = root.hPanel(spacing = 6) { addCssClasses("flex-wrap") }

    lateinit var section: DataSection
    lateinit var chipButtons: Map<MemberStatus?, Button>
    lateinit var pagerRow: SimplePanel

    fun refresh() {
        // Hidden until the new page has settled: a pager for the previous page next to a new "loading"
        // state would offer navigation from an offset that no longer matches what is shown.
        pagerRow.hide()
        sortFocus.beginLoad()
        section.reload()
    }

    fun renderPager(page: MemberAdminPageDto) {
        pagerRow.removeAll()
        if (page.totalCount == 0) return // the section already says "no members" / "no match"
        pagerRow.span(pagerLabel(page.offset, page.limit, page.totalCount))
        val backButton = pagerRow.button(tr("‹ Zurück"), style = ButtonStyle.OUTLINESECONDARY)
        backButton.disabled = page.offset <= 0
        backButton.onClick {
            state = state.copy(offset = (state.offset - page.limit).coerceAtLeast(0))
            refresh()
        }
        val nextButton = pagerRow.button(tr("Weiter ›"), style = ButtonStyle.OUTLINESECONDARY)
        nextButton.disabled = page.offset + page.rows.size >= page.totalCount
        nextButton.onClick {
            state = state.copy(offset = state.offset + page.limit)
            refresh()
        }
        pagerRow.show()
    }

    val chapterFilterTermLabel: (ChapterFilter) -> String? = { filter ->
        when (filter) {
            ChapterFilter.All -> null
            ChapterFilter.Unassigned -> tr("Nicht zugeordnet")
            is ChapterFilter.Chapter -> chapters.firstOrNull { it.id == filter.id }?.name
        }
    }

    section =
        root.dataSection<MemberAdminPageDto>(
            emptyText = tr("Noch keine Mitglieder vorhanden."),
            filterTerm = {
                rosterFilterTerm(
                    state.search,
                    state.statuses,
                    chapterFilterTermLabel(state.chapterFilter) ?: state.countryCode?.let { countryDisplayName(it, I18n.language) },
                )
            },
            noMatchText = { term -> gettext("Kein Mitglied passt zu \"%1\".", term) },
            isEmpty = { it.rows.isEmpty() },
            onSettled = { page ->
                sortFocus.settled(rendersTable = page != null && page.rows.isNotEmpty())
                // Also for an empty page: the status counters must reflect an empty result, too.
                exportContext.totalCount = page?.totalCount
                if (page != null) {
                    chipButtons.forEach { (status, button) ->
                        val count = if (status == null) page.statusCounts.values.sum() else page.statusCounts[status] ?: 0
                        // gettext (not `"${tr("Alle")} ($count)"`): a `tr()` marker inside a composed string looks up the
                        // whole composed text in the catalog and finds nothing, so "Alle" stayed German (audit minor 2).
                        button.text = if (status == null) gettext("Alle (%1)", count) else "${memberStatusLabel(status)} ($count)"
                    }
                    renderPager(page)
                    // the deep link: the existing editor dialog is the detail view, opened once
                    if (!openRequestedOnce && page.rows.size == 1 && !page.rows.single().anonymized) {
                        openRequestedOnce = true
                        openMemberEditorDialog(page.rows.single(), { refresh() }, chapters, onRequested = afterChange)
                    }
                }
            },
            load = { guarded { rpcService<IMemberService>().listMembersForAdministration(rosterQuery(state)) } },
            render = { panel, page ->
                panel.dataTable(
                    columns =
                        rosterColumns(
                            showChapter = chapters.isNotEmpty(),
                            showCountry = isBoardOrAdmin,
                            // V1.9.207 -- ADMIN only (an ADMIN is never chapter-scoped); the server nulls the value for everyone else.
                            showLastLogin = AppState.session?.role == AccountRole.ADMIN,
                        ),
                    rows = page.rows,
                    sort = state.sort.toSortState(),
                    onSort = { clicked ->
                        sortFocus.request((clicked ?: state.sort.toSortState()).key)
                        state = state.withSortClick(clicked)
                        refresh()
                    },
                    sortOptions = ROSTER_SORT_OPTIONS,
                    actions = {
                        actions,
                        row,
                        ->
                        renderRosterActions(actions, row, chapters, onChanged = { refresh() }, afterChange = afterChange)
                    },
                    focusSortKey = sortFocus.takeForRender(),
                )
            },
        )
    pagerRow = root.hPanel(spacing = 8)

    // Review fix (efficiency): KVision's `subscribe` invokes the observer immediately with the
    // field's current value on registration -- same trap `searchInput.subscribe` below already
    // documents and guards against with `isInitialSearchEvent`. Without this guard, EVERY mount of
    // a roster with at least one chapter fired `refresh()` twice (the synthetic first `subscribe`
    // event, then the explicit `refresh()` call at the end of this function): two identical
    // `listMembersForAdministration` round trips. Harmless for correctness (`DataLoadController`'s
    // generation guard already discards the stale one), but avoidable load.
    var isInitialChapterFilterEvent = true
    chapterFilterSelect?.subscribe { value ->
        if (isInitialChapterFilterEvent) {
            isInitialChapterFilterEvent = false
            return@subscribe
        }
        // No debounce (Design-Team decision, same as every other `select` filter): a select change is
        // one discrete event, not a keystroke stream.
        state = state.copy(chapterFilter = chapterFilterFromSelectValue(value), offset = 0)
        refresh()
    }

    var isInitialFoundingFilterEvent = true
    foundingFilterSelect.subscribe { value ->
        if (isInitialFoundingFilterEvent) {
            isInitialFoundingFilterEvent = false
            return@subscribe
        }
        state = state.copy(foundingMemberOnly = value == "yes", offset = 0)
        refresh()
    }

    var isInitialCountryFilterEvent = true
    countryFilterSelect?.subscribe { value ->
        if (isInitialCountryFilterEvent) {
            isInitialCountryFilterEvent = false
            return@subscribe
        }
        // Back to the first page, like every other filter: the old offset means nothing for a different result set.
        state = state.copy(countryCode = value?.takeIf { it.isNotBlank() }, offset = 0)
        refresh()
    }

    chipButtons =
        STATUS_CHIPS.associateWith { status ->
            val isAll = status == null
            val label = if (isAll) tr("Alle") else memberStatusLabel(status)
            val chip = chipsRow.button(label, style = ButtonStyle.OUTLINESECONDARY)
            chip.onClick {
                state = state.copy(statuses = if (isAll) emptySet() else setOf(status), offset = 0)
                refresh()
            }
            chip
        }

    // 300ms debounce -- no search button (Jobs/Raskin review: one fewer click for the single most
    // frequent action on this screen). Same `.subscribe { }` reactive idiom `ConfirmDialog.kt`'s
    // reason field already establishes, just debounced.
    // KVision's `subscribe` invokes the observer immediately with the field's current value on
    // registration (not just on subsequent user input) -- without this guard, that synthetic
    // first call would ALSO register a 300ms debounce that fires `refresh()` a second time, on
    // top of the explicit `refresh()` call below: two identical `listMembersForAdministration`
    // roundtrips per screen mount plus a second, delayed re-render. Skipping just that first,
    // synthetic invocation keeps every real user keystroke debounced as before.
    var isInitialSearchEvent = true
    var debounceHandle: Int? = null
    searchInput.subscribe { value ->
        if (isInitialSearchEvent) {
            isInitialSearchEvent = false
            return@subscribe
        }
        debounceHandle?.let { window.clearTimeout(it) }
        debounceHandle =
            window.setTimeout({
                state = state.copy(search = value.orEmpty(), offset = 0)
                refresh()
            }, 300)
    }

    refresh()
    return { refresh() }
}

/**
 * The roster state after a sort-header click: the new sort, back on the first page (a new order makes the
 * old offset meaningless). `null` cannot come from the roster's [ROSTER_SORT_OPTIONS] (`allowUnsorted =
 * false`, and `MemberAdminSort` has no "unsorted" value) -- it keeps the current sort defensively.
 */
internal fun RosterState.withSortClick(clicked: SortState?): RosterState =
    copy(sort = (clicked ?: sort.toSortState()).toMemberAdminSort(), offset = 0)

/** First click on the "Beitritt" column shows the newest members first; every other column starts ascending. */
private val ROSTER_SORT_OPTIONS =
    SortOptions(
        allowUnsorted = false,
        firstDirection = { key -> if (key == ROSTER_SORT_JOINED) SortDirection.DESC else SortDirection.ASC },
    )

private const val ROSTER_SORT_NAME = "name"
private const val ROSTER_SORT_JOINED = "joined"
private const val ROSTER_SORT_LAST_LOGIN = "lastLogin"

/** The columns of the roster table / card list; Name is the card title. [showChapter] mirrors every other chapter-UI element's `chapters.isNotEmpty()` gate (Welle V1.9.14). */
private fun rosterColumns(
    showChapter: Boolean,
    showCountry: Boolean = false,
    showLastLogin: Boolean = false,
): List<DataColumn<MemberAdminRowDto>> =
    listOf<DataColumn<MemberAdminRowDto>>(
        DataColumn(
            title = tr("Name"),
            primary = true,
            sortKey = ROSTER_SORT_NAME,
            cell = { container, row -> container.renderRosterName(row) },
        ),
        textColumn(title = tr("E-Mail")) { row: MemberAdminRowDto -> row.email },
        DataColumn(title = tr("Status"), cell = { container, row -> container.renderRosterStatus(row) }),
        DataColumn(title = tr("Rolle"), cell = { container, row -> container.renderRosterRole(row) }),
    ) +
        if (showChapter) {
            listOf(
                DataColumn(
                    title = tr("Landesverband"),
                    cell = { container, row ->
                        val name = row.regionalChapterName
                        if (name !=
                            null
                        ) {
                            container.untrustedSpan(name)
                        } else {
                            container.span(tr("nicht zugeordnet")) { addCssClass("text-body-secondary") }
                        }
                    },
                ),
            )
        } else {
            emptyList()
        } +
        // V1.9.141 -- BOARD/ADMIN only; NOT sortable (no sort key, so no sort button). A missing value ("not recorded", and also a
        // peer-masked ADMIN row) shows a dash with an accessible text.
        if (showCountry) {
            listOf(
                DataColumn(
                    title = tr("Land"),
                    cell = { container, row ->
                        val code = row.countryCode
                        when {
                            code == null ->
                                container.cellText("—", "text-body-secondary").apply {
                                    setAttribute("role", "img")
                                    setAttribute("aria-label", gettext("Keine Angabe"))
                                }
                            CountryFlag.hasFlag(code) -> {
                                // V1.9.235: flag + ISO code; the full name is the tooltip and the accessible name.
                                val name = countryDisplayName(code, I18n.language)
                                container.countryFlag(code)?.title = name
                                container.cellText(code.uppercase()).apply {
                                    setAttribute("role", "img")
                                    setAttribute("aria-label", resolvedAttributeText(name))
                                    title = name
                                }
                            }
                            else -> {
                                container.add(flagSpacer())
                                container.cellText(countryDisplayName(code, I18n.language))
                            }
                        }
                    },
                ),
            )
        } else {
            emptyList()
        } +
        listOf(
            DataColumn(
                title = tr("Beitritt"),
                numeric = true,
                sortKey = ROSTER_SORT_JOINED,
                cell = { container, row -> container.cellText(trusted(dateToken(row.joinedAt))) },
            ),
        ) +
        // V1.9.207 -- ADMIN only; sortable (never-signed-in first when ascending).
        if (showLastLogin) {
            listOf(
                DataColumn(
                    title = tr("Letzte Anmeldung"),
                    sortKey = ROSTER_SORT_LAST_LOGIN,
                    cell = { container, row -> container.lastLoginCell(row.lastLoginAt, row.lastLoginMethod) },
                ),
            )
        } else {
            emptyList()
        }

/** V1.9.207 -- plain-text label of a [LoginMethod]; `gettext` (resolved now), because it is embedded in a composed string. */
internal fun loginMethodLabel(method: LoginMethod): String =
    when (method) {
        LoginMethod.PASSWORD -> gettext("Passwort")
        LoginMethod.KEYCLOAK -> gettext("Zentrale Anmeldung")
        LoginMethod.OIDC_FEDERATION -> gettext("Partner-Server")
    }

/** V1.9.235 -- the status icon of a [LoginMethod]; exhaustive on purpose (no `else`): a new method must break the build here. */
internal fun loginMethodIcon(method: LoginMethod): ActionIcon =
    when (method) {
        LoginMethod.PASSWORD -> ActionIcon.PASSWORD
        LoginMethod.KEYCLOAK -> ActionIcon.SIGN_IN_CENTRAL
        LoginMethod.OIDC_FEDERATION -> ActionIcon.SIGN_IN_PARTNER
    }

/** V1.9.212 -- plain text of the cell (tests, export fallback): "24.10.2026, 20:11 · Passwort"; `null` = never signed in. */
internal fun lastLoginPlainText(
    at: LocalDateTime?,
    method: LoginMethod?,
): String? {
    if (at == null) return null
    val stamp = formatSystemDateTime(at)
    return if (method == null) stamp else "$stamp · ${loginMethodLabel(method)}"
}

/**
 * V1.9.212 -- renders the cell on one line: the date through the live-resolving span. V1.9.235: the method follows as a muted icon
 * with tooltip and accessible name (no text). Tokens stand alone as a widget's whole text (V1.9.207 composed one into a template and
 * leaked the raw ISO string).
 */
internal fun Container.lastLoginCell(
    at: LocalDateTime?,
    method: LoginMethod?,
) {
    if (at == null) {
        cellText(tr("nie angemeldet"), "text-body-secondary")
        return
    }
    systemDateTimeSpan(at)
    if (method != null) {
        val label = loginMethodLabel(method)
        icon("${loginMethodIcon(method).css} fa-fw text-body-secondary ms-2") {
            setAttribute("role", "img")
            setAttribute("aria-label", label)
            title = label
        }
    }
}

/**
 * The term the "no match" sentence quotes: the search text, or -- with only a status chip active -- that
 * chip's label, or -- with a chapter filter active and no other filter -- that chapter's label (Welle
 * V1.9.14, [chapterFilterLabel]). `null` when nothing filters (an empty page then means "no members yet").
 * [chapterFilterLabel] defaults to `null` so every pre-existing two-argument call site stays
 * source-compatible.
 */
internal fun rosterFilterTerm(
    search: String,
    statuses: Set<MemberStatus>,
    chapterFilterLabel: String? = null,
): String? =
    search.trim().takeIf { it.isNotEmpty() }
        ?: statuses.singleOrNull()?.let { memberStatusLabel(it) }
        ?: chapterFilterLabel

/** `MemberAdminSort` <-> the generic [SortState] of `dataTable` (all six values, both directions). */
internal fun MemberAdminSort.toSortState(): SortState =
    when (this) {
        MemberAdminSort.NAME_ASC -> SortState(key = ROSTER_SORT_NAME, direction = SortDirection.ASC)
        MemberAdminSort.NAME_DESC -> SortState(key = ROSTER_SORT_NAME, direction = SortDirection.DESC)
        MemberAdminSort.JOINED_ASC -> SortState(key = ROSTER_SORT_JOINED, direction = SortDirection.ASC)
        MemberAdminSort.JOINED_DESC -> SortState(key = ROSTER_SORT_JOINED, direction = SortDirection.DESC)
        MemberAdminSort.LAST_LOGIN_ASC -> SortState(key = ROSTER_SORT_LAST_LOGIN, direction = SortDirection.ASC)
        MemberAdminSort.LAST_LOGIN_DESC -> SortState(key = ROSTER_SORT_LAST_LOGIN, direction = SortDirection.DESC)
    }

internal fun SortState.toMemberAdminSort(): MemberAdminSort {
    val ascending = direction == SortDirection.ASC
    return when (key) {
        ROSTER_SORT_JOINED -> if (ascending) MemberAdminSort.JOINED_ASC else MemberAdminSort.JOINED_DESC
        ROSTER_SORT_LAST_LOGIN -> if (ascending) MemberAdminSort.LAST_LOGIN_ASC else MemberAdminSort.LAST_LOGIN_DESC
        else -> if (ascending) MemberAdminSort.NAME_ASC else MemberAdminSort.NAME_DESC
    }
}

/** Name column: display name plus the (BOARD/ADMIN-only) family badge -- also the title of the narrow card. */
private fun Container.renderRosterName(row: MemberAdminRowDto) {
    untrustedSpan(row.displayName)
    // Welle V1.4.4.4 "Familienmitgliedschaften" -- unaufdringliches Badge, NUR wenn eine
    // Familienverknüpfung existiert (kein Pixel für ein Mitglied ohne Familie). Kein
    // eigener Knopf/Schalter -- der Badge selbst öffnet die gefilterte Familienansicht.
    // Zusätzlich BOARD/ADMIN-only (Review-Fix, Regression): Ziel-Route
    // `Routes.MEMBER_FAMILIES` (Routing.kt) und der Server (`MemberFamilyService.
    // FAMILY_ROLES`) verlangen beide BOARD/ADMIN -- die V1.4.4.4-Erweiterung von
    // `Routes.MEMBERS` auf TREASURER erlaubt einem Schatzmeister nur das Roster selbst zu
    // sehen, nicht die Familienverwaltung dahinter. Ohne dieses Gate wuerde JEDE Zeile mit
    // Familienbezug einem TREASURER einen Link anbieten, den Route-Guard und Server
    // ohnehin ablehnen (Hausregel: kein Client-Angebot für eine vom Server ohnehin
    // abgelehnte Aktion).
    val familyId = row.familyId
    if (familyId != null && AppState.hasRole(AccountRole.BOARD, AccountRole.ADMIN)) {
        // `link` (not a manual onClick) -- the app's hash-based routing already intercepts
        // href="#..." navigation, same idiom every other cross-screen link in this codebase
        // uses (see e.g. MemberHonorsScreen's "Alle Ehrungen anzeigen").
        div { addCssClasses("small mt-1") }.link("", url = "#${memberFamiliesRoute(familyId)}") {
            addCssClass("text-decoration-none")
            typeBadge(
                familyRosterBadgeText(row.familyName.orEmpty(), row.familyRole),
                familyRoleBadgeColor(row.familyRole ?: FamilyMemberRole.DEPENDENT),
            )
        }
    }
}

/** Status column: role-coloured status badge plus the recorded date of death, if any. */
private fun Container.renderRosterStatus(row: MemberAdminRowDto) {
    memberStatusRoleBadge(row.status)
    // V154: a neutral outline text chip (no fill, no icon, no gold) -- the label itself is the information, never a colour alone.
    if (row.foundingMember) {
        span(tr("Gründungsmitglied")) { addCssClasses("badge border text-body-secondary ms-1") }
    }
    // V1.9.298: a text badge, only for a member WITHOUT voting right (the default needs no mark); never a colour alone
    if (row.status in MemberStatusSets.ORGANIZATION_MEMBER && !row.votingRight) {
        span(tr("ohne Stimmrecht")) { addCssClasses("badge bg-secondary-subtle text-secondary-emphasis ms-1") }
    }
    // V156: the right is set but suspended because the instance requires an external member id and none is stored (BOARD/ADMIN rows only)
    if (row.votingSuspendedForMissingExternalId) {
        span(tr("Stimmrecht ruht: externe ID fehlt")) { addCssClasses("badge bg-secondary-subtle text-secondary-emphasis ms-1") }
    }
    // Welle V1.4.4.5 -- zeigt hinter dem "Verstorben"-Badge, ob (und ggf. welches)
    // Sterbedatum erfasst ist.
    deceasedDateNote(row.status, row.dateOfDeath)?.let { note ->
        span(note) { addCssClasses("text-muted small ms-1") }
    }
}

/** Role column: the account role badge, or a muted note for a CSV-imported member without account. */
private fun Container.renderRosterRole(row: MemberAdminRowDto) {
    val role = row.role
    if (role != null) {
        accountRoleBadge(role)
    } else {
        span(tr("— (kein Konto)")) {
            title = tr("Kein Login-Konto -- CSV-importiertes Mitglied ohne Account-Zeile.")
            addCssClass("text-muted")
        }
    }
}

/**
 * Actions of one roster row. [actionsCell] is the actions cell of the table row or, in the narrow card
 * list, the card's action group -- the buttons are identical in both (Welle V1.4.25: `dataTable` owns the
 * container, this function owns the content, unchanged from the former `renderMemberRosterRow`).
 */
private fun renderRosterActions(
    actionsCell: Container,
    row: MemberAdminRowDto,
    chapters: List<RegionalChapterRefDto>,
    onChanged: () -> Unit,
    afterChange: () -> Unit = {},
) {
    // GitHub issue #1 -- icon instead of text, so the actions column stays narrow at any table
    // width; `title` is set unconditionally right below and is KVision's own `Widget.title`
    // property (not a raw DOM write), so no `###KvI18nS###` marker-leak risk -- see
    // `ConferenceScreen.kt`'s own KDoc on that bug class for why the distinction matters.
    val editButton = actionsCell.tableActionButton(ActionIcon.EDIT, tr("Bearbeiten"), ButtonStyle.OUTLINEPRIMARY)
    val callerRole = AppState.session?.role
    val callerMemberId = AppState.session?.memberId
    if (row.anonymized) {
        editButton.disabled = true
        editButton.tableActionTooltip(tr("DSGVO-gelöscht"))
    } else if (!hasAnyEditableSectionFor(callerRole, callerMemberId, row, chaptersExist = chapters.isNotEmpty())) {
        // Regression fix (Review Runde 3): before the per-section gating in openMemberEditorDialog
        // existed, "Stammdaten" was rendered UNCONDITIONALLY, so the modal could never be empty.
        // Now that all five sections are individually gated (Peer-Schutz), a BOARD caller on an
        // escalated-role target (or their OWN row, which is itself BOARD/ADMIN/TREASURER-scoped)
        // can hit a state where NONE of the five predicates allow anything -- opening the dialog
        // would show only a title and a "Schließen" button. Same house rule this file's own KDoc
        // on ESCALATED_ROLES already states: "the client does not OFFER an action the server's
        // peer-protection rejects anyway" -- consequently applied here to the button itself, not
        // just to the sections inside a dialog the caller would otherwise be free to open.
        // Review fix (Welle V1.4.4.4, MAJOR finding): `hasAnyEditableSectionFor` did NOT
        // originally include `canEditMembershipTierOf` -- a BOARD caller on an escalated-role
        // target (TREASURER/BOARD/ADMIN, including their own row) with a removable tier
        // (`row.membershipTierId != null`) has all four OTHER predicates false, so the button
        // was wrongly disabled even though `canEditMembershipTierOf` alone would allow the
        // "Mitgliedschaftsstufe entfernen" action -- see [canEditMembershipTierOf] KDoc.
        editButton.disabled = true
        editButton.tableActionTooltip(
            tr(
                "Keine Bearbeitung möglich -- Peer-Schutz: Vorstand darf Vorstands-/Schatzmeister-/" +
                    "Admin-Konten (auch das eigene) nicht bearbeiten, das ist Admin vorbehalten.",
            ),
        )
    } else {
        editButton.onClick { openMemberEditorDialog(row, onChanged, chapters, onRequested = afterChange) }
    }

    // Welle V1.4.4.1 "Beitragshistorie" -- der erste von zwei Einstiegen in
    // MemberFinancialHistoryScreen.kt (der zweite ist der Link in ContributionsScreen.kt für
    // die eigene Historie). Seit Welle V1.4.4.4 erreicht ein TREASURER `/members` tatsächlich
    // (Routing.kt lässt TREASURER inzwischen zusätzlich zu BOARD/ADMIN zu, siehe dieser Datei
    // Klassen-KDoc) -- der Rollen-Check hier ist also kein reines Zukunfts-Dokument mehr,
    // sondern der tatsächlich wirksame Gate für diesen Knopf.
    if (AppState.hasRole(AccountRole.TREASURER, AccountRole.BOARD, AccountRole.ADMIN)) {
        val financesButton = actionsCell.tableActionButton("fas fa-receipt", tr("Beitragshistorie"))
        financesButton.onClick { navigateTo(memberFinancesRoute(row.id)) }
    }

    // Welle V1.4.4.3 "Mitgliederlebenszyklus: Ehrungsverwaltung" -- der zweite von zwei
    // Einstiegen in MemberHonorsScreen.kt (der erste ist die board-weite Liste unter
    // `Routes.MEMBER_HONORS` ohne Parameter). Anders als `financesButton` oben bleibt dieser
    // Knopf bewusst BOARD/ADMIN-only: Ziel-Route `Routes.MEMBER_HONORS` (Routing.kt) und der
    // Server (`MemberHonorService.HONOR_READ_WRITE_ROLES`) verlangen beide weiterhin BOARD/ADMIN,
    // die V1.4.4.4-Erweiterung von `Routes.MEMBERS`/`updateMemberMembershipTier` auf TREASURER
    // hat daran nichts geändert -- ein TREASURER erreicht `/members` seit Welle V1.4.4.4 zwar
    // tatsächlich, aber NICHT die Ehrungsverwaltung. Review-Fix (Regression): dieser Knopf war
    // versehentlich auf TREASURER erweitert worden, obwohl weder Route noch Server das erlauben
    // (Hausregel: kein Client-Angebot für eine vom Server ohnehin abgelehnte Aktion).
    // Anders als `financesButton`
    // (der KEIN `row.anonymized`-Gate hat, weil `MemberFinancialHistoryScreen` selbst mit einem
    // "DSGVO-gelöscht"-Badge umgehen kann) wird dieser Knopf für ein anonymisiertes Mitglied
    // deaktiviert -- `MemberHonorsScreen` hat keine eigene Anzeige-Logik für einen
    // anonymisierten Zielmember (Welle-Plan §13 "S5").
    if (AppState.hasRole(AccountRole.BOARD, AccountRole.ADMIN)) {
        val honorsButton = actionsCell.tableActionButton("fas fa-medal", tr("Ehrungen"))
        if (row.anonymized) {
            honorsButton.disabled = true
            honorsButton.tableActionTooltip(tr("DSGVO-gelöscht"))
        } else {
            honorsButton.onClick { navigateTo(memberHonorsRoute(row.id)) }
        }
    }

    // Welle "Digitaler Mitgliedsausweis (PDF)" -- fuenfter Einstieg der Aktionsspalte,
    // BOARD/ADMIN (NICHT TREASURER: ein Mitgliedsausweis ist ein Identitaets-, kein
    // Finanzdokument -- dieselbe Stufe, die `registerMemberCardRoutes` serverseitig erzwingt).
    // Gleiches Icon-Knopf-Muster wie die vier Knoepfe darueber (Icon + Pflicht-Tooltip, siehe
    // `DataScreenLayout.tableActionButton`).
    //
    // Nur fuer Mitglieder mit ausweisfaehigem Status sichtbar -- der Server lehnt alles andere
    // mit 409 ab (`MemberCardEligibility`), und die Hausregel dieser Datei ist ausdruecklich:
    // kein Client-Angebot fuer eine vom Server ohnehin abgelehnte Aktion. Deshalb wird der
    // Knopf hier NICHT deaktiviert angeboten, sondern gar nicht erst gerendert -- anders als
    // bei `row.anonymized`, wo ein sichtbarer, deaktivierter Knopf mit Begruendung dem
    // Vorstand die Ursache erklaert, waehrend "Gast hat keinen Mitgliedsausweis" keine
    // Erklaerung braucht.
    if (AppState.hasRole(AccountRole.BOARD, AccountRole.ADMIN) && row.status in MemberStatusSets.ORGANIZATION_MEMBER) {
        val cardButton = actionsCell.tableActionButton("fas fa-id-card", tr("Mitgliedsausweis ausstellen"))
        if (row.anonymized) {
            cardButton.disabled = true
            cardButton.tableActionTooltip(tr("DSGVO-gelöscht"))
        } else {
            cardButton.onClick {
                confirmDialog(
                    title = tr("Neuen Mitgliedsausweis ausstellen"),
                    message =
                        gettext(
                            "Für %1 wird ein neuer Ausweis ausgestellt und als PDF heruntergeladen. Ein zuvor " +
                                "ausgestellter Ausweis dieses Mitglieds verliert damit seine Gültigkeit.",
                            row.displayName,
                        ),
                    confirmLabel = tr("Ausstellen und herunterladen"),
                ) {
                    MemberCardHttp.submitCardPdfDownload(row.id)
                }
            }
        }
    }

    // Welle V1.9.20 "Öffentliche Seiten" -- Moderation: BOARD/ADMIN können ein Mitgliedsfoto bzw. eine
    // öffentliche Kurzvorstellung entfernen. Die Knöpfe erscheinen nur, wenn das Roster-DTO die
    // Anwesenheit meldet (`hasPhoto`/`hasPublicBio`, server-seitig nur für BOARD/ADMIN befüllt) -- kein
    // Angebot für eine Aktion ohne Gegenstand. Die Bestätigung nennt keinen Inhalt (es wird nie ein Bild
    // oder Text geladen). Danach wird die Liste an Ort und Stelle neu geladen (`onChanged`).
    if (AppState.hasRole(AccountRole.BOARD, AccountRole.ADMIN) && !row.anonymized) {
        if (row.hasPhoto) {
            val removePhotoButton = actionsCell.tableActionButton("fas fa-image", tr("Foto entfernen"), ButtonStyle.OUTLINEDANGER)
            removePhotoButton.onClick {
                confirmDialog(
                    title = tr("Foto entfernen"),
                    message = gettext("Das Foto von %1 wird endgültig gelöscht.", row.displayName),
                    confirmLabel = tr("Entfernen"),
                    confirmIcon = ActionIcon.REMOVE,
                ) {
                    runGuardedAction(button = null) {
                        var done = false
                        guarded {
                            rpcService<IMemberPhotoService>().moderationRemovePhoto(row.id)
                            done = true
                        }
                        if (!done) return@runGuardedAction
                        notifySuccess(tr("Foto entfernt."))
                        onChanged()
                    }
                }
            }
        }
        if (row.hasPublicBio) {
            val removeBioButton =
                actionsCell.tableActionButton("fas fa-comment-slash", tr("Kurzvorstellung entfernen"), ButtonStyle.OUTLINEDANGER)
            removeBioButton.onClick {
                confirmDialog(
                    title = tr("Kurzvorstellung entfernen"),
                    message = gettext("Die öffentliche Kurzvorstellung von %1 wird endgültig gelöscht.", row.displayName),
                    confirmLabel = tr("Entfernen"),
                    confirmIcon = ActionIcon.REMOVE,
                ) {
                    runGuardedAction(button = null) {
                        var done = false
                        guarded {
                            rpcService<IMemberPublicProfileService>().moderationRemoveBio(row.id)
                            done = true
                        }
                        if (!done) return@runGuardedAction
                        notifySuccess(tr("Kurzvorstellung entfernt."))
                        onChanged()
                    }
                }
            }
        }
    }

    // Welle V1.4.9 "Admin-Passwort-Reset" -- vierter Einstieg der Aktionsspalte, ADMIN-exklusiv.
    // BEWUSST NICHT als siebter Abschnitt im Editor-Dialog und BEWUSST NICHT in
    // hasAnyEditableSectionFor aufgenommen (die ODER-Kette bleibt bei sechs): ein Zugriffs-Akt
    // ist kategorial etwas anderes als Stammdatenpflege, und diese Kette hat in dieser Datei
    // bereits zweimal Regressionen produziert (V1.4.4.4-MAJOR, Review Runde 3). Ein eigenes
    // Prädikat berührt sie nicht. Icon `fa-key`, nicht `fa-user-lock`: ein Schloss hieße
    // "gesperrt" -- das ist der Zustand DANACH gerade nicht.
    // V1.7.2 sub-wave 2b: not rendered at all in Keycloak mode -- an admin-initiated LOCAL password
    // reset is meaningless for a member whose login is Keycloak-managed (see `MemberPasswordResetDialog.kt`
    // KDoc "V1.7.2 sub-wave 2b"). `AppState.hasRole(ADMIN)` alone left this button ENABLED in Keycloak
    // mode -- it opened a dialog that could still set an unreachable local password.
    if (AppState.hasRole(AccountRole.ADMIN) && AppState.session?.keycloakMode != true) {
        val accessButton =
            actionsCell.tableActionButton("fas fa-key", tr("Zugang zurücksetzen"), ButtonStyle.OUTLINEWARNING)
        val block = passwordResetBlockReason(callerRole, callerMemberId, row)
        if (block != null) {
            accessButton.disabled = true
            accessButton.tableActionTooltip(block)
        } else {
            accessButton.onClick { openMemberPasswordResetDialog(row, onChanged, onRequested = afterChange) }
        }
    }

    renderMemberAddressAdminAction(actionsCell, row) // V1.9.35, self-gated (BOARD/ADMIN, not anonymized)
    renderMemberInvitationConsentAdminAction(actionsCell, row) // V1.9.378, self-gated (BOARD/ADMIN, not anonymized)

    // V1.7.2 sub-wave 2b -- self-gated (returns immediately outside Keycloak mode / for a non-ADMIN
    // caller), see KeycloakLinkScreen.kt KDoc "renderKeycloakUnlinkAction".
    renderKeycloakUnlinkAction(actionsCell, row, onChanged)
}

/**
 * Editor-Modal, drei unabhängig gespeicherte Abschnitte (Stammdaten/Status/Rolle) -- Muster:
 * `rejectApplicationDialog` in dieser Datei. Kein gemeinsamer "Speichern"-Knopf, weil die drei
 * Abschnitte drei unterschiedlich autorisierte, unabhängige RPCs sind (siehe `IMemberService`).
 */
internal fun openMemberEditorDialog(
    row: MemberAdminRowDto,
    onChanged: () -> Unit,
    chapters: List<RegionalChapterRefDto> = emptyList(),
    onRequested: () -> Unit = {},
    rpc: PrivilegedActionRpc = livePrivilegedActionRpc(),
) {
    val callerRole = AppState.session?.role
    val callerMemberId = AppState.session?.memberId
    // Security audit follow-up (untrusted-text sanitization gaps): row.displayName is a member display name,
    // free text -- Modal.caption is a widget-content sink like div/span/p, sanitize the whole composed result.
    val modal = Modal(caption = sanitizeUntrustedI18nText(gettext("%1 bearbeiten", row.displayName)))
    // Sechs Formulare in einem Modal: die Legende "* Pflichtfeld" steht nur einmal (beim ersten Formular, das sie braucht).
    val legendGroup = LegendGroup()

    // Welle V1.9.57 "Admin-Peer-Schutz" -- against ANOTHER ADMIN's account an ADMIN does not demote or block directly: both sections below
    // then ask for the approval of a second administrator ("Freigabe beantragen"). Which path exists (and why not) is decided by the server
    // (`getPeerActionDecisions`); the sections are built at once, disabled, and updated when the decision arrives.
    val adminTarget = callerRole == AccountRole.ADMIN && row.role == AccountRole.ADMIN && row.id != callerMemberId
    var peerDecisions: PeerActionDecisionsDto? = null
    var peerDecisionsLoaded = false
    val peerWatchers = mutableListOf<() -> Unit>()
    if (adminTarget) {
        AppScope.launch {
            peerDecisions = memberAdminGuarded { rpc.decisions(row.id) }
            peerDecisionsLoaded = true
            peerWatchers.forEach { it() }
        }
    }

    // Formular-Grammatik (V1.4.29, W4b): jeder Abschnitt ist ein EIGENES Formular mit eigener Knopfzeile -- die Abschnitte sind
    // unabhängig gespeicherte, unterschiedlich autorisierte RPCs. R28 (genau ein `PRIMARY`) gilt deshalb je FORMULAR, nicht je
    // Modal. Die Knöpfe stehen im Modal-KÖRPER (nicht in der Fußleiste), also `buttons()`, nicht `finish()`. Fehler stehen am
    // Feld; die sechs handgebauten `text-danger`-Boxen sind entfallen, Serverfehler meldet `memberAdminGuarded`.

    // ── Stammdaten ──
    // V1.9.226: ADMIN only (the server sends the two values to nobody else): the link to the LupaBB record and the "missing" hint.
    row.lupabbPersonNumber?.let { number ->
        modal.div(gettext("Mit LupaBB verknüpft (Personennummer %1).", number)) { addCssClasses("text-muted small") }
    }
    row.lupabbMissingSince?.let { since ->
        modal.div(gettext("Der letzte Abgleich fand dieses Mitglied nicht mehr in LupaBB (seit %1).", formatDate(since))) {
            addCssClasses("alert alert-warning small")
            setAttribute("role", "note")
        }
    }
    if (canEditCoreDataOf(callerRole, row)) {
        modal.h2(tr("Stammdaten")) { addCssClass("h6") }
        val form = modal.lapisForm(legendGroup)
        // V151: the title comes BEFORE the name (it is printed before the name in letters); narrow, free text with suggestions.
        val titleField =
            form.textField(
                label = tr("Titel"),
                value = row.title.orEmpty(),
                hint = tr("z. B. Dr. oder Dipl.-Ing., erscheint in Briefen vor dem Namen"),
                rule = ::memberTitleRule,
                init = ::initMemberTitleControl,
            )
        val nameField = form.textField(label = tr("Name"), value = row.displayName, required = true)
        // Welle V1.9.56 "E-Mail-Änderung absichern": the address is the login identity and is shown read-only here; it changes only through
        // the proposal section below (or the member's own "Meine Daten"), never by overwriting it in this form.
        form.textField(
            label = tr("E-Mail"),
            type = InputType.EMAIL,
            value = row.email,
            init = { it.readonly = true },
        )
        val saveCoreDataButton = newActionButton(ActionIcon.SAVE, tr("Stammdaten speichern"), ButtonStyle.PRIMARY)
        form.buttons(primary = saveCoreDataButton)
        saveCoreDataButton.onClick {
            form.submit(saveCoreDataButton) {
                val name = nameField.value.trim()
                val newTitle = MemberTitleRules.normalize(titleField.value)
                val nameChanged = name != row.displayName
                val titleChanged = newTitle != MemberTitleRules.normalize(row.title)
                var ok = true
                if (nameChanged || !titleChanged) {
                    ok = memberAdminGuarded { rpcService<IMemberService>().updateMemberCoreData(row.id, name, row.email) } != null
                }
                if (ok && titleChanged) {
                    ok = memberAdminGuarded { rpcService<IMemberService>().updateMemberTitle(row.id, newTitle) } != null
                }
                if (ok) {
                    notifySuccess(tr("Stammdaten gespeichert."))
                    modal.hide()
                    onChanged()
                }
            }
        }
    }

    if (canProposeEmailChangeOf(callerRole, callerMemberId, row)) {
        modal.div { addCssClass("mt-3") }
        renderEmailChangeProposalSection(modal, row, callerRole, legendGroup, onChanged = {})
    }

    if (canChangeStatusOf(callerRole, callerMemberId, row)) {
        modal.div { addCssClass("mt-3") }
        modal.h2(tr("Status")) { addCssClass("h6") }
        val form = modal.lapisForm(legendGroup)
        // V1.9.298: a donor never holds an administrative role -- the target is not offered, and the reason is said instead of left to a server error.
        val donorBlockedByRole = row.role != null && row.role in ESCALATED_ROLES
        val targets =
            MemberStatusTransitions
                .allowedTargets(row.status)
                .filter { !(it == MemberStatus.DONOR && donorBlockedByRole) }
                .toList()
        if (donorBlockedByRole && MemberStatus.DONOR in MemberStatusTransitions.allowedTargets(row.status)) {
            modal.div(tr("Für Spender ist keine Verwaltungsrolle möglich. Bitte zuerst die Rolle auf Mitglied setzen.")) {
                addCssClasses("small text-muted")
            }
        }
        val statusField =
            form.selectField(
                label = tr("Neuer Status"),
                options = targets.map { it.name to memberStatusLabel(it) },
                value = targets.firstOrNull()?.name,
                required = true,
            )
        // Bug fix (live user report after V1.2.12 deploy): addCssClass() only ever adds a single
        // literal token (classList.add() throws InvalidCharacterError on a space-containing
        // string) -- addCssClass("alert alert-secondary") crashed uncaught inside this onClick
        // handler, aborting openMemberEditorDialog() before modal.show() ever ran. Use
        // addCssClasses() (see CssClasses.kt) for any multi-class string.
        val consequenceBox = form.panel.div { addCssClasses("alert alert-secondary") }
        val warningBox =
            form.panel.div {
                addCssClasses("alert alert-warning")
                hide()
            }

        // Welle V1.4.4.5 -- nur sichtbar, wenn der Zielstatus "Verstorben" ist. BEWUSST NICHT mit
        // todayLocalDate() vorbefüllt (anders als BoardMembershipScreen): ein
        // vorbefülltes heutiges Datum in einem Sterbedatumsfeld ist eine Behauptung, die die
        // Software aufstellt und der Mensch nur noch bestätigt -- übersieht er das Feld, hat dieses
        // System aus eigenem Antrieb einen Todestag erfunden und in eine GoBD-unveränderliche
        // Buchhaltung geschrieben. Leer. Immer leer.
        fun deceasedSelected(): Boolean = statusField.value == MemberStatus.DECEASED.name
        val deathDateField =
            form.localDateField(
                label = tr("Sterbedatum"),
                extraHint = gettext("Leer lassen, wenn das genaue Datum noch nicht feststeht — später korrigierbar."),
                // Ein ausgeblendetes Feld darf das Absenden nicht durch einen unsichtbaren Fehler blockieren.
                rule = { date -> if (deceasedSelected()) deathDateCheck(date) else FieldCheck.Ok },
            )
        // V1.9.57: against another ADMIN the reason also feeds a four-eyes request, which the server bounds to 10..500 characters.
        val reasonField =
            if (adminTarget) {
                memberReasonField(form, min = PEER_REASON_MIN_LENGTH, max = PEER_REASON_MAX_LENGTH)
            } else {
                memberReasonField(form)
            }
        // Bug fix (live user report): hPanel is a non-wrapping flex row by default -- four chip
        // buttons together exceed the modal's width, so the last one got clipped -- "flex-wrap"
        // (same fix as ConferenceScreen.kt's controlsRow).
        val statusChipsRow = form.panel.hPanel(spacing = 6) { addCssClasses("flex-wrap") }
        listOf(
            tr("Austrittserklärung liegt vor"),
            tr("Sterbefall gemeldet"),
            tr("Datenkorrektur CSV-Import"),
            tr("Sonstiges"),
        ).forEach { suggestion ->
            statusChipsRow.button(suggestion, style = ButtonStyle.OUTLINESECONDARY).onClick {
                // Über das Feld, nie am Control vorbei: ein stehender "zu kurz"-Fehler muss am neuen Wert verschwinden.
                reasonField.setValue(resolvedAttributeText(suggestion))
                reasonField.validate(force = false)
            }
        }

        fun refreshConsequence() {
            val target = statusField.value.takeIf { it.isNotBlank() }?.let { MemberStatus.valueOf(it) } ?: return
            consequenceBox.content =
                statusChangeConsequence(row.status, target, hasAccount = row.role != null, familyRole = row.familyRole)
            // Welle V1.4.4.5 -- das Sterbedatumsfeld erscheint nur, wenn der Zielstatus DECEASED ist.
            deathDateField.setVisible(target == MemberStatus.DECEASED)
            if (MemberStatusTransitions.requiresAdmin(row.status)) {
                warningBox.content =
                    tr(
                        "Datenkorrektur -- diese Person ist im System als verstorben geführt. Ein widerrufenes " +
                            "SEPA-Mandat wird dadurch nicht wiederhergestellt.",
                    )
                warningBox.show()
            } else {
                warningBox.hide()
            }
        }
        statusField.subscribe { refreshConsequence() }
        refreshConsequence()

        val statusButtonStyle = if (MemberStatusTransitions.requiresAdmin(row.status)) ButtonStyle.WARNING else ButtonStyle.PRIMARY
        val saveStatusButton = newActionButton(ActionIcon.SAVE, tr("Status ändern"), statusButtonStyle)
        form.buttons(primary = saveStatusButton)
        // V1.9.57: a login-blocking status against another ADMIN is a request ("Freigabe beantragen"), never a direct change.
        val statusPeerNotice = form.panel.div()

        fun statusNeedsApproval(): Boolean {
            val target = statusField.value.takeIf { it.isNotBlank() }?.let { MemberStatus.valueOf(it) } ?: return false
            return adminTarget && target in MemberStatusSets.LOGIN_BLOCKED
        }

        fun refreshStatusButton() {
            statusPeerNotice.removeAll()
            if (!statusNeedsApproval()) {
                saveStatusButton.text = tr("Status ändern")
                saveStatusButton.disabled = false
                return
            }
            saveStatusButton.text = tr("Freigabe beantragen")
            val target = MemberStatus.valueOf(statusField.value)
            val decision = peerDecisions.of(PeerAction.SUSPEND)
            when {
                target == MemberStatus.DECEASED -> {
                    saveStatusButton.disabled = true
                    statusPeerNotice.peerProtectionNotice(
                        tr(
                            "Nicht möglich: Entziehen Sie zuerst die Administratorrolle (Freigabe), danach kann der Status auf Verstorben gesetzt werden.",
                        ),
                    )
                }
                !peerDecisionsLoaded -> saveStatusButton.disabled = true
                decision.needsApproval() -> {
                    saveStatusButton.disabled = false
                    statusPeerNotice.peerProtectionNotice(peerApprovalHint())
                }
                else -> {
                    saveStatusButton.disabled = true
                    statusPeerNotice.peerProtectionNotice(
                        if (peerDecisions == null) {
                            tr("Die Schutzprüfung konnte nicht geladen werden. Bitte öffnen Sie den Dialog erneut.")
                        } else {
                            peerDenyText(decision?.denyReason, PeerAction.SUSPEND)
                        },
                    )
                }
            }
        }
        statusField.subscribe { refreshStatusButton() }
        peerWatchers += { refreshStatusButton() }
        refreshStatusButton()
        saveStatusButton.onClick {
            form.submit(saveStatusButton) {
                val target = MemberStatus.valueOf(statusField.value)
                val reason = reasonField.value.trim()
                if (statusNeedsApproval()) {
                    val request = memberAdminGuarded { rpc.requestSuspension(memberId = row.id, newStatus = target, reason = reason) }
                    if (request != null) {
                        notifySuccess(tr("Freigabe beantragt. Sie finden den Antrag unter „Ausstehende Freigaben“."))
                        modal.hide()
                        onRequested()
                    }
                    return@submit
                }
                // Welle V1.4.4.5 -- nur relevant, wenn der Zielstatus DECEASED ist; leer bleibt erlaubt
                // ("Datum noch nicht bekannt", siehe Kommentar oben). Die Feldregel hat das Datum bereits geprüft.
                val deathDate = if (target == MemberStatus.DECEASED) deathDateField.localDateOrNull() else null
                val result =
                    memberAdminGuarded { rpcService<IMemberService>().updateMemberStatus(row.id, target, reason, deathDate) }
                if (result != null) {
                    notifySuccess(tr("Status geändert."))
                    modal.hide()
                    onChanged()
                }
            }
        }
    }

    // ── Sterbedatum (Welle V1.4.4.5) ──
    // Datenkorrektur, ADMIN-exklusiv, eigener RPC-Aufruf (correctDateOfDeath). Bewusst getrennt von
    // "Status ändern": updateMemberStatus ist für newStatus == from ein zugesagtes No-op (siehe
    // IMemberService KDoc) und kann eine Datumskorrektur strukturell nicht ausführen. Direkt NACH
    // der Status-Sektion, damit Feld und Begriff optisch an derselben Stelle stehen.
    if (canCorrectDateOfDeathOf(callerRole, callerMemberId, row)) {
        modal.div { addCssClass("mt-3") }
        modal.h2(tr("Sterbedatum")) { addCssClass("h6") }
        val form = modal.lapisForm(legendGroup)
        val correctionField =
            form.localDateField(
                label = tr("Sterbedatum"),
                value = row.dateOfDeath,
                extraHint = gettext("Leer lassen nimmt ein irrtümlich erfasstes Datum zurück."),
                rule = { date -> deathDateCheck(date) },
            )
        val correctionReason = memberReasonField(form)
        val correctButton = newActionButton(ActionIcon.SAVE, tr("Sterbedatum korrigieren"), ButtonStyle.WARNING)
        form.buttons(primary = correctButton)
        correctButton.onClick {
            form.submit(correctButton) {
                val reason = correctionReason.value.trim()
                val parsedDate = correctionField.localDateOrNull()
                val result =
                    memberAdminGuarded { rpcService<IMemberService>().correctDateOfDeath(row.id, parsedDate, reason) }
                if (result != null) {
                    notifySuccess(tr("Sterbedatum korrigiert."))
                    modal.hide()
                    onChanged()
                }
            }
        }
    }

    if (canEditRoleOf(callerRole, callerMemberId, row)) {
        modal.div { addCssClass("mt-3") }
        modal.h2(tr("Rolle")) { addCssClass("h6") }
        // V155: against an ADMIN this section is the request to REVOKE the right (no role choice: the target falls back to its base role);
        // otherwise it changes the BASE role and offers the administrator right as a separate action.
        val form = modal.lapisForm(legendGroup)
        if (adminTarget) {
            val fallbackRole = row.baseRole ?: AccountRole.MEMBER
            form.panel.div(
                gettext("Nach dem Entzug des Administratorrechts hat das Mitglied wieder die Rolle %1.", accountRoleLabel(fallbackRole)),
            )
            val roleReasonField = memberReasonField(form, min = PEER_REASON_MIN_LENGTH, max = PEER_REASON_MAX_LENGTH)
            val saveRoleButton = newActionButton(ActionIcon.SAVE, tr("Freigabe beantragen"), ButtonStyle.PRIMARY)
            form.buttons(primary = saveRoleButton)
            val rolePeerNotice = form.panel.div()

            fun refreshRoleButton() {
                rolePeerNotice.removeAll()
                val decision = peerDecisions.of(PeerAction.DEMOTE)
                when {
                    !peerDecisionsLoaded -> saveRoleButton.disabled = true
                    decision.needsApproval() -> {
                        saveRoleButton.disabled = false
                        rolePeerNotice.peerProtectionNotice(peerApprovalHint())
                    }
                    else -> {
                        saveRoleButton.disabled = true
                        rolePeerNotice.peerProtectionNotice(
                            if (peerDecisions == null) {
                                tr("Die Schutzprüfung konnte nicht geladen werden. Bitte öffnen Sie den Dialog erneut.")
                            } else {
                                peerDenyText(decision?.denyReason, PeerAction.DEMOTE)
                            },
                        )
                    }
                }
            }
            peerWatchers += { refreshRoleButton() }
            refreshRoleButton()
            saveRoleButton.onClick {
                form.submit(saveRoleButton) {
                    val request =
                        memberAdminGuarded {
                            rpc.requestDemotion(memberId = row.id, newRole = fallbackRole, reason = roleReasonField.value.orEmpty().trim())
                        }
                    if (request != null) {
                        notifySuccess(tr("Freigabe beantragt. Sie finden den Antrag unter „Ausstehende Freigaben“."))
                        modal.hide()
                        onRequested()
                    }
                }
            }
        } else {
            val roleField =
                form.selectField(
                    label = tr("Rolle"),
                    options = roleOptionsFor(row.status),
                    value = (row.baseRole ?: row.role)?.name,
                    required = true,
                )
            val saveRoleButton = newActionButton(ActionIcon.SAVE, tr("Rolle ändern"), ButtonStyle.PRIMARY)
            // V155: the administrator right is granted separately (immediately, every other administrator is notified); not for donors.
            val grantAdminButton =
                if (row.status != MemberStatus.DONOR) {
                    newActionButton(ActionIcon.SAVE, tr("Administratorrecht erteilen"), ButtonStyle.SECONDARY)
                } else {
                    null
                }
            form.buttons(primary = saveRoleButton)
            grantAdminButton?.let { form.panel.add(it) }
            saveRoleButton.onClick {
                form.submit(saveRoleButton) {
                    val newRole = AccountRole.valueOf(roleField.value)
                    val result = memberAdminGuarded { rpcService<IMemberService>().updateMemberRole(row.id, newRole) }
                    if (result != null) {
                        notifySuccess(tr("Rolle geändert."))
                        modal.hide()
                        onChanged()
                    }
                }
            }
            grantAdminButton?.onClick {
                form.submit(grantAdminButton) {
                    val result = memberAdminGuarded { rpcService<IMemberService>().setAdminRights(row.id, true) }
                    if (result != null) {
                        notifySuccess(tr("Administratorrecht erteilt."))
                        modal.hide()
                        onChanged()
                    }
                }
            }
        }
    }

    // ── Mitgliedschaftsstufe (Welle V1.4.4.4, umbenannt V1.9.18 von "Beitragstarif") ──
    if (canEditMembershipTierOf(callerRole, callerMemberId, row)) {
        modal.div { addCssClass("mt-3") }
        modal.h2(tr("Mitgliedschaftsstufe")) { addCssClass("h6") }
        val form = modal.lapisForm(legendGroup)
        val tierWarning =
            form.panel.div {
                addCssClasses("alert alert-warning")
                hide()
            }

        fun showTierConsequence(assigningRealTier: Boolean) {
            if (assigningRealTier) {
                tierWarning.content =
                    tr(
                        "Ab der nächsten Beitragserzeugung entsteht für dieses Mitglied eine Forderung. Bereits " +
                            "erzeugte Beiträge werden nicht rückwirkend berührt.",
                    )
                tierWarning.show()
            } else {
                tierWarning.hide()
            }
        }

        if (callerRole == AccountRole.ADMIN) {
            val tierField =
                form.selectField(
                    label = tr("Mitgliedschaftsstufe"),
                    options = listOf("" to tr("— beitragsfrei / keine Mitgliedschaftsstufe —")),
                    value = row.membershipTierId ?: "",
                )
            val tierSelect = tierField.control as Select
            AppScope.launch {
                val tiers: List<MembershipTierDto> = guarded { rpcService<IContributionService>().listMembershipTiers() } ?: emptyList()
                tierSelect.options =
                    listOf("" to tr("— beitragsfrei / keine Mitgliedschaftsstufe —")) + tierSelectOptions(tiers, row.membershipTierId)
                // Über das Feld (Select-fähiges `setValue`), dann `validate(force = false)`: ein Fehler kann hier noch nicht stehen.
                tierField.setValue(row.membershipTierId ?: "")
                tierField.validate(force = false)
            }
            tierField.subscribe { value -> showTierConsequence(value.isNotBlank()) }
            val tierReasonField = memberReasonField(form)
            val saveTierButton = newActionButton(ActionIcon.SAVE, tr("Mitgliedschaftsstufe speichern"), ButtonStyle.PRIMARY)
            form.buttons(primary = saveTierButton)
            saveTierButton.onClick {
                form.submit(saveTierButton) {
                    val reason = tierReasonField.value.trim()
                    val chosenTierId = tierField.value.takeIf { it.isNotBlank() }
                    val result =
                        memberAdminGuarded { rpcService<IMemberService>().updateMemberMembershipTier(row.id, chosenTierId, reason) }
                    if (result != null) {
                        notifySuccess(tr("Mitgliedschaftsstufe gespeichert."))
                        modal.hide()
                        onChanged()
                    }
                }
            }
        } else if (callerRole == AccountRole.TREASURER) {
            // TREASURER (Welle V1.4.4.4 review fix, MAJOR finding): nur die Zuweisung eines ECHTEN
            // Tarifs -- KEIN "— beitragsfrei / keine Mitgliedschaftsstufe —"-Eintrag, weil der Server
            // (`updateMemberMembershipTier`, `membershipTierId == null`-Zweig) das Entfernen einem
            // TREASURER-Aufrufer verweigert (nur `isPrivileged`, also BOARD/ADMIN) -- siehe
            // [canEditMembershipTierOf] KDoc. Anders als beim ADMIN-Zweig oben ist die Select-Liste
            // deshalb NIE leer wählbar; ein Absenden ohne geladene Tarife meldet der Feldfehler.
            form.panel.p(gettext("Aktuelle Mitgliedschaftsstufe: %1", row.membershipTierName ?: gettext("beitragsfrei")))
            val tierField =
                form.selectField(
                    label = tr("Neue Mitgliedschaftsstufe"),
                    options = emptyList(),
                    required = true,
                    requiredMessage = gettext("Bitte eine Mitgliedschaftsstufe auswählen."),
                )
            val tierSelect = tierField.control as Select
            AppScope.launch {
                val tiers: List<MembershipTierDto> = guarded { rpcService<IContributionService>().listMembershipTiers() } ?: emptyList()
                val offered = tierSelectOptions(tiers, row.membershipTierId)
                tierSelect.options = offered
                tierField.setValue(row.membershipTierId ?: offered.firstOrNull()?.first)
                tierField.validate(force = false)
            }
            tierField.subscribe { value -> showTierConsequence(value.isNotBlank()) }
            val tierReasonField = memberReasonField(form)
            val saveTierButton = newActionButton(ActionIcon.SAVE, tr("Mitgliedschaftsstufe zuweisen"), ButtonStyle.PRIMARY)
            form.buttons(primary = saveTierButton)
            saveTierButton.onClick {
                form.submit(saveTierButton) {
                    val chosenTierId = tierField.value
                    val reason = tierReasonField.value.trim()
                    val result =
                        memberAdminGuarded { rpcService<IMemberService>().updateMemberMembershipTier(row.id, chosenTierId, reason) }
                    if (result != null) {
                        notifySuccess(tr("Mitgliedschaftsstufe zugewiesen."))
                        modal.hide()
                        onChanged()
                    }
                }
            }
        } else {
            // BOARD: nur die Schaltfläche "Mitgliedschaftsstufe entfernen" -- siehe canEditMembershipTierOf KDoc.
            form.panel.p(gettext("Aktuelle Mitgliedschaftsstufe: %1", row.membershipTierName ?: gettext("beitragsfrei")))
            val tierReasonField = memberReasonField(form)
            val removeTierButton = newActionButton(ActionIcon.REMOVE, tr("Mitgliedschaftsstufe entfernen"), ButtonStyle.WARNING)
            form.buttons(primary = removeTierButton)
            removeTierButton.onClick {
                form.submit(removeTierButton) {
                    val reason = tierReasonField.value.trim()
                    val result = memberAdminGuarded { rpcService<IMemberService>().updateMemberMembershipTier(row.id, null, reason) }
                    if (result != null) {
                        notifySuccess(tr("Mitgliedschaftsstufe entfernt."))
                        modal.hide()
                        onChanged()
                    }
                }
            }
        }
    }

    // ── Stimmrecht (Welle V1.9.298) ──
    if (canEditVotingRightOf(callerRole, callerMemberId, row)) {
        modal.div { addCssClass("mt-3") }
        renderVotingRightSection(modal, row, legendGroup, onChanged)
    }

    // ── Gründungsmitglied (V154) ──
    if (canEditFoundingMemberOf(callerRole, callerMemberId, row)) {
        modal.div { addCssClass("mt-3") }
        renderFoundingMemberSection(modal, row, legendGroup, onChanged)
    }

    // ── Externe Mitglieds-ID (V156): unsichtbar, solange die Instanz keine Quelle konfiguriert hat ──
    renderMemberExternalIdSection(
        modal = modal,
        row = row,
        callerRole = callerRole,
        callerMemberId = callerMemberId,
        legendGroup = legendGroup,
        onChanged = onChanged,
    )

    // ── Landesverband (Welle V1.9.14) ──
    if (chapters.isNotEmpty() && canAssignChapterOf(callerRole, callerMemberId, row.role, row.status, row.anonymized, row.id)) {
        modal.div { addCssClass("mt-3") }
        modal.h2(tr("Landesverband")) { addCssClass("h6") }
        renderChapterAssignmentSection(modal, row.id, row.regionalChapterId, chapters, legendGroup) {
            modal.hide()
            onChanged()
        }
    }

    // ── Konto anlegen (Welle V1.2.13) ──
    if (canGrantAccountTo(callerRole, row)) {
        modal.div { addCssClass("mt-3") }
        modal.h2(tr("Konto anlegen")) { addCssClass("h6") }
        modal.p(
            tr(
                "Legt für dieses Mitglied ein Login-Konto an. Das vorläufige Passwort wird NICHT per " +
                    "E-Mail versendet -- geben Sie es der Person persönlich weiter; sie kann es danach " +
                    "selbst ändern.",
            ),
        )
        grantAccountConsequence(row.status)?.let { hint ->
            modal.div(hint) { addCssClasses("alert alert-secondary") }
        }
        val form = modal.lapisForm(legendGroup)
        // Ein Passwort für einen ANDEREN Menschen: keine Passwortmanager-Angebote (`suppressManagers`), aber aufdeckbar.
        val grantPasswordField =
            form.passwordField(
                label = gettext("Vorläufiges Passwort (mind. %1 Zeichen)", Validation.PASSWORD_MIN_LENGTH),
                required = true,
                suppressManagers = true,
                reveal = true,
                rule = { FormRules.newPassword(value = it, email = row.email) },
            )
        val grantRoleField =
            form.selectField(
                label = tr("Rolle"),
                options = roleOptionsFor(row.status),
                value = AccountRole.MEMBER.name,
                required = true,
            )
        val grantButton = newActionButton(ActionIcon.ADD, tr("Konto anlegen"), ButtonStyle.PRIMARY)
        form.buttons(primary = grantButton)
        grantButton.onClick {
            form.submit(grantButton) {
                // Ein Passwort wird NIE getrimmt: ein getrimmtes wäre ein anderes als das gewählte.
                val password = grantPasswordField.value
                val selectedRole = AccountRole.valueOf(grantRoleField.value)
                val updated =
                    memberAdminGuarded {
                        rpcService<IMemberService>().grantMemberAccount(
                            memberId = row.id,
                            temporaryPassword = password,
                            role = selectedRole,
                        )
                    }
                if (updated != null) {
                    notifySuccess(gettext("Login-Konto für %1 angelegt.", row.displayName))
                    modal.hide()
                    onChanged()
                    reopenMemberEditorAfterHide(updated, onChanged)
                }
            }
        }
    }

    modal.addButton(newActionButton(ActionIcon.CLOSE, tr("Schließen"), ButtonStyle.SECONDARY).apply { onClick { modal.hide() } })
    modal.show()
}

/** Begründung mit Protokollwirkung (3..1000 Zeichen, spiegelt die Servergrenze) -- ein Feld, fünfmal im Editor-Dialog. */
private fun memberReasonField(
    form: LapisForm,
    min: Int = FormRules.REASON_MIN_LENGTH,
    max: Int = FormRules.REASON_MAX_LENGTH,
): LapisField =
    form.textAreaField(
        label = tr("Begründung"),
        rows = 2,
        required = true,
        hint = gettext("%1 bis %2 Zeichen.", min, max),
        rule = { FormRules.reasonText(value = it, min = min, max = max) },
    )

/**
 * Sterbedatum: ein echtes Kalenderdatum, das nicht in der Zukunft liegt ([DeathDateRules], gleiche Regel wie der Server). Leer
 * ist gültig (die Prüfung sieht nur nicht-leere Werte). Der Text nennt KEIN Format -- das Beispiel steht im Hinweis des Feldes.
 */
internal fun deathDateCheck(value: String): FieldCheck {
    val parsed = parseLocalDateOrNull(value)
    return if (parsed ==
        null
    ) {
        FieldCheck.Invalid(gettext("Bitte ein gültiges Datum angeben, das nicht in der Zukunft liegt."))
    } else {
        deathDateCheck(parsed)
    }
}

/** [deathDateCheck] for an already parsed date. */
internal fun deathDateCheck(date: LocalDate): FieldCheck =
    if (DeathDateRules.violation(dateOfDeath = date, dateOfBirth = null, today = todayLocalDate()) != null) {
        FieldCheck.Invalid(gettext("Bitte ein gültiges Datum angeben, das nicht in der Zukunft liegt."))
    } else {
        FieldCheck.Ok
    }

/**
 * Welle V1.2.13 -- öffnet den Editor-Dialog nach einer erfolgreichen Kontoanlage sofort mit der
 * AKTUALISIERTEN Zeile neu, damit der "Rolle"-Abschnitt genau an der Stelle steht, an der eben
 * noch das Anlege-Formular stand (kein "bitte Dialog neu öffnen"-Hinweistext).
 *
 * Bewusst um einen Tick verzögert: `Modal.hide()` startet Bootstraps Fade-Transition (~150 ms);
 * ein `show()` im SELBEN Tick lässt das `hidden.bs.modal`-Event des ALTEN Dialogs nachträglich
 * `body.modal-open` und den `.modal-backdrop` des NEUEN Dialogs abräumen -- der neue Dialog steht
 * dann ohne Backdrop und ohne Scroll-Lock da. Dieselbe `window.setTimeout`-Entkopplung, die
 * [renderMemberRoster]s Such-Debounce in dieser Datei bereits verwendet.
 */
private fun reopenMemberEditorAfterHide(
    row: MemberAdminRowDto,
    onChanged: () -> Unit,
) {
    window.setTimeout({ openMemberEditorDialog(row, onChanged) }, MODAL_FADE_MS)
}

/** Bootstrap-5-Default für `.modal.fade` (`transition: opacity .15s linear`), plus Reserve. */
private const val MODAL_FADE_MS = 250

/**
 * Mirrors the server-internal `network.lapis.cloud.server.security.ESCALATED_ROLES` (JVM-only,
 * not reachable from this JS module) -- purely so the client does not OFFER an action the
 * server's peer-protection (`MemberService.updateMemberCoreData`/`updateMemberStatus`) rejects
 * anyway. The server remains the sole authority; this set only mirrors its boundary for UI gating.
 */
internal val ESCALATED_ROLES: Set<AccountRole> = setOf(AccountRole.BOARD, AccountRole.TREASURER, AccountRole.ADMIN)

/**
 * BOARD/ADMIN, but never for the caller's own row (`MemberService.updateMemberCoreData` has no
 * such restriction for a bare name correction, but its Peer-Schutz check applies here too: a
 * BOARD caller may not edit an ADMIN/BOARD/TREASURER account's core data, including their own).
 */
fun canEditCoreDataOf(
    callerRole: AccountRole?,
    row: MemberAdminRowDto,
): Boolean {
    if (row.anonymized) return false
    if (row.role != null && row.role in ESCALATED_ROLES && callerRole != AccountRole.ADMIN) return false
    return callerRole == AccountRole.BOARD || callerRole == AccountRole.ADMIN
}

/**
 * Whether [openMemberEditorDialog] would render AT LEAST ONE of its sections for [row] -- i.e.
 * whether the "Bearbeiten" button in [renderMemberRosterRow] should be enabled at all. Purely
 * `canEditCoreDataOf(...) || canChangeStatusOf(...) || canEditRoleOf(...) || canGrantAccountTo(...)
 * || canEditMembershipTierOf(...) || canCorrectDateOfDeathOf(...) || (chaptersExist &&
 * canAssignChapterOf(...))` (the sixth predicate, added V1.4.4.5, and the seventh, added V1.9.14,
 * follow the exact same reasoning as the first five), kept as its own named function (rather than
 * inlined at the one call site) so the predicates this depends on stay a single, obviously-in-sync
 * list with the `if`-gates inside [openMemberEditorDialog] -- see this file's ESCALATED_ROLES KDoc
 * for why the client mirrors the server's Peer-Schutz boundary at all: an escalated-role target
 * (or, for a BOARD caller, their OWN row -- BOARD/ADMIN/TREASURER is itself an escalated role) can
 * leave every predicate `false` at once, which without this check would previously open a modal
 * with a title, an empty body, and only a "Schließen" button.
 *
 * Review fix (Welle V1.4.4.4, MAJOR finding): `canEditMembershipTierOf` was originally left OUT of
 * this OR-chain, so a BOARD caller on an escalated-role target (TREASURER/BOARD/ADMIN, including
 * their own row) with a removable tier (`row.membershipTierId != null`) saw a disabled "Bearbeiten"
 * button even though `canEditMembershipTierOf` alone would have allowed the "Mitgliedschaftsstufe entfernen"
 * action -- the newly added "Mitgliedschaftsstufe" section was, for exactly the rows it was built for,
 * unreachable.
 *
 * Security fix (Welle V1.4.4.4 review, MAJOR finding, follow-up): `canEditMembershipTierOf` itself
 * now applies the SAME self-target/Peer-Schutz gate as the other four predicates (see its own
 * KDoc), so the specific scenario the paragraph above describes -- an escalated-role target with a
 * removable tier -- is once again correctly `false` for a non-ADMIN caller across ALL FIVE
 * predicates: the earlier fix had accidentally re-opened exactly the self-/peer-benefit hole this
 * function exists to close, just through the newest of the five sections instead of one of the
 * original four.
 *
 * [chaptersExist] (Welle V1.9.14, default `false`) additionally ORs in [canAssignChapterOf] --
 * default `false` keeps every pre-existing call site byte-for-byte unchanged (plan §2.7 "S3").
 * **Keep the OR-chain and this KDoc in sync** -- this exact chain has already caused two
 * regressions (V1.4.4.4 MAJOR, Review Runde 3), see [canEditMembershipTierOf]'s own KDoc.
 */
fun hasAnyEditableSectionFor(
    callerRole: AccountRole?,
    callerMemberId: String?,
    row: MemberAdminRowDto,
    chaptersExist: Boolean = false,
): Boolean =
    canEditCoreDataOf(callerRole, row) ||
        canChangeStatusOf(callerRole, callerMemberId, row) ||
        canEditRoleOf(callerRole, callerMemberId, row) ||
        canGrantAccountTo(callerRole, row) ||
        canEditMembershipTierOf(callerRole, callerMemberId, row) ||
        canCorrectDateOfDeathOf(callerRole, callerMemberId, row) ||
        (chaptersExist && canAssignChapterOf(callerRole, callerMemberId, row.role, row.status, row.anonymized, row.id))

/**
 * Welle V1.9.14 "Gliederungsverwaltung (Landesverbände), Oberfläche" -- mirrors
 * `IRegionalChapterService.assignMemberToChapter`'s own KDoc exactly: BOARD or ADMIN may assign,
 * the target's [MemberStatus] must be in [network.lapis.cloud.shared.domain.RegionalChapterRules
 * .ASSIGNABLE_STATUSES], the row must not be anonymized, and -- the peer-protection boundary --
 * an ESCALATED target role (BOARD/TREASURER/ADMIN) requires ADMIN specifically. [targetMemberId]
 * is unused today (the server has no "not your own row" special case for THIS action, unlike
 * [canEditCoreDataOf]/[canChangeStatusOf]: a BOARD caller assigning their OWN chapter is allowed,
 * as long as their own role -- BOARD -- does not already trip the escalated-role branch above,
 * which it does, so ADMIN is required anyway) -- kept as a parameter purely for documentation and
 * call-site symmetry with the escalated-role predicates above.
 */
fun canAssignChapterOf(
    callerRole: AccountRole?,
    @Suppress("UNUSED_PARAMETER") callerMemberId: String?,
    targetRole: AccountRole?,
    targetStatus: MemberStatus,
    anonymized: Boolean,
    @Suppress("UNUSED_PARAMETER") targetMemberId: String,
): Boolean {
    if (anonymized) return false
    if (targetStatus !in RegionalChapterRules.ASSIGNABLE_STATUSES) return false
    if (targetRole != null && targetRole in ESCALATED_ROLES) return callerRole == AccountRole.ADMIN
    return callerRole == AccountRole.BOARD || callerRole == AccountRole.ADMIN
}

/**
 * The chapter-picker section shared by [openMemberEditorDialog], the pending-applications
 * "Landesverband zuordnen" action and (indirectly, via its own form) `RegistrationScreen.kt`'s
 * optional picker. [onSaved] is called after a successful `assignMemberToChapter` (the caller
 * decides whether that means closing a modal, reloading a section, or both).
 */
internal fun renderChapterAssignmentSection(
    host: Container,
    memberId: String,
    currentChapterId: String?,
    chapters: List<RegionalChapterRefDto>,
    legendGroup: LegendGroup,
    onSaved: () -> Unit,
) {
    val form = host.lapisForm(legendGroup)
    val chapterField =
        form.selectField(
            label = tr("Landesverband"),
            options = listOf("" to tr("— nicht zugeordnet —")) + untrustedOptions(chapters.map { it.id to it.name }),
            value = currentChapterId ?: "",
        )
    form.panel.p(tr("Ein bestehender Landesvorstand-Zugang für einen anderen Landesverband endet dabei automatisch.")) {
        addCssClasses("text-muted small")
    }
    val saveButton = newActionButton(ActionIcon.SAVE, tr("Zuordnung speichern"), ButtonStyle.PRIMARY)
    form.buttons(primary = saveButton)
    saveButton.onClick {
        form.submit(saveButton) {
            val result =
                regionalChapterGuarded {
                    rpcService<IRegionalChapterService>().assignMemberToChapter(memberId, chapterField.value.ifBlank { null })
                }
            if (result != null) {
                notifySuccess(tr("Landesverband-Zuordnung gespeichert."))
                onSaved()
            }
        }
    }
}

/**
 * Welle V1.4.4.4 "Familienmitgliedschaften" -- ob der Abschnitt "Mitgliedschaftsstufe" in
 * [openMemberEditorDialog] erscheint, gespiegelt an `IMemberService.updateMemberMembershipTier`s
 * eigener Rollen-Asymmetrie (siehe dessen KDoc/`MemberService`-Implementierung): Zuweisen eines
 * ECHTEN Tarifs braucht TREASURER/ADMIN, Entfernen (Tarif = `null`) braucht nur `isPrivileged`
 * (BOARD/ADMIN) -- TREASURER darf also zuweisen, aber NICHT entfernen, und BOARD darf entfernen,
 * aber NICHT zuweisen. ADMIN sieht den Abschnitt immer (beide Aktionen); TREASURER immer (nur
 * Zuweisen -- KEIN `row.membershipTierId != null`-Gate, weil TREASURER unabhängig vom aktuellen
 * Tarif jederzeit einen anderen zuweisen darf); BOARD nur, wenn ein Tarif zum Entfernen existiert
 * (die einzige Aktion, die dieser Rolle erlaubt ist). Nie für ein anonymisiertes Mitglied.
 */
fun canEditMembershipTierOf(
    callerRole: AccountRole?,
    callerMemberId: String?,
    row: MemberAdminRowDto,
): Boolean {
    if (row.anonymized) return false
    // Security fix (Welle V1.4.4.4 review, MAJOR finding) -- self-target and Peer-Schutz, mirroring
    // canChangeStatusOf/canEditCoreDataOf: never for the caller's OWN row (unconditionally, mirrors
    // MemberService.updateMemberMembershipTier's own self-target ForbiddenException, checked
    // regardless of role/direction), and never for a fellow ADMIN/BOARD/TREASURER account unless the
    // caller is themselves ADMIN (mirrors that same method's ESCALATED_ROLES peer gate). Without
    // these, a BOARD caller could remove their OWN membership tier (a self-benefit -- no payment
    // obligation from the next contribution run) or a peer's.
    if (row.id == callerMemberId) return false
    if (row.role != null && row.role in ESCALATED_ROLES && callerRole != AccountRole.ADMIN) return false
    return when (callerRole) {
        AccountRole.ADMIN -> true
        AccountRole.TREASURER -> true
        AccountRole.BOARD -> row.membershipTierId != null
        else -> false
    }
}

/**
 * Welle V1.2.13 -- ob der Abschnitt "Konto anlegen" in [openMemberEditorDialog] erscheint.
 * ADMIN-exklusiv (spiegelt `MemberService.grantMemberAccount`s unbedingten
 * `requireRole(ADMIN)`-Gate), nur für Zeilen OHNE Konto (`role == null`, siehe
 * [MemberAdminRowDto.role] KDoc -- die 407 CSV-Importe), nie für ein anonymisiertes Mitglied
 * (dessen `account`-Zeile hat `FoundationPersonalData.erase` hart gelöscht, `role == null` heißt
 * hier also NICHT "kontenlos importiert") und nie für DECEASED (Statuskorrektur zuerst -- siehe
 * `IMemberService.grantMemberAccount` KDoc). Ein Selbstziel ist strukturell ausgeschlossen: die
 * aufrufende Person hat per Definition ein Konto, ihre eigene Zeile trägt also `role != null`.
 */
fun canGrantAccountTo(
    callerRole: AccountRole?,
    row: MemberAdminRowDto,
): Boolean =
    callerRole == AccountRole.ADMIN &&
        row.role == null &&
        !row.anonymized &&
        row.status != MemberStatus.DECEASED

/**
 * Welle V1.2.13 -- analog zu [statusChangeConsequence]: was die Kontoanlage für DIESEN Status
 * bedeutet, live vor dem Anlegen gerendert. `null` = nichts Besonderes zu sagen.
 */
fun grantAccountConsequence(status: MemberStatus): String? =
    when (status) {
        MemberStatus.DONOR ->
            tr(
                "Spender dürfen sich anmelden, aber nicht abstimmen und keine Verwaltungsrolle erhalten. " +
                    "Das Konto wird mit der Rolle Mitglied angelegt.",
            )
        MemberStatus.WITHDRAWN, MemberStatus.REJECTED ->
            tr("Für diesen Status ist der Login gesperrt. Das Konto bleibt bis zu einer Statusänderung wirkungslos.")
        else -> null
    }

/**
 * Nur ADMIN, und nur wenn das Mitglied überhaupt ein Login-Konto hat (siehe
 * [MemberAdminRowDto.role] KDoc). Nie für die eigene Zeile -- `MemberService.updateMemberRole`
 * lehnt ein Selbstziel unconditional mit `ForbiddenException` ab (siehe dort).
 */
fun canEditRoleOf(
    callerRole: AccountRole?,
    callerMemberId: String?,
    row: MemberAdminRowDto,
): Boolean = callerRole == AccountRole.ADMIN && row.role != null && !row.anonymized && row.id != callerMemberId

/**
 * BOARD/ADMIN, aber der Rückweg aus DECEASED ist ADMIN-exklusiv (Datenkorrektur, kein
 * Lebenszyklus-Ereignis). Nie für die eigene Zeile -- `MemberService.updateMemberStatus` lehnt
 * ein Selbstziel unconditional mit `ForbiddenException` ab, unabhängig von Rolle/Richtung (siehe
 * dort). Und nie, wenn das Ziel ein ADMIN/BOARD/TREASURER-Konto hat und die aufrufende Person
 * nicht selbst ADMIN ist -- derselbe Peer-Schutz wie [canEditCoreDataOf].
 */
fun canChangeStatusOf(
    callerRole: AccountRole?,
    callerMemberId: String?,
    row: MemberAdminRowDto,
): Boolean {
    if (row.anonymized) return false
    if (row.id == callerMemberId) return false
    if (MemberStatusTransitions.allowedTargets(row.status).isEmpty()) return false
    if (MemberStatusTransitions.requiresAdmin(row.status) && callerRole != AccountRole.ADMIN) return false
    if (row.role != null && row.role in ESCALATED_ROLES && callerRole != AccountRole.ADMIN) return false
    return callerRole == AccountRole.BOARD || callerRole == AccountRole.ADMIN
}

/**
 * Welle V1.4.4.5 -- die Liste zeigt hinter dem "Verstorben"-Badge, ob ein Sterbedatum erfasst ist.
 * `null` für jeden anderen Status. **Kein †-Zeichen** -- dieses Haus hat sich bewusst für eine
 * Schleife statt eines Kreuzes entschieden (religiöse Neutralität, siehe MemberStatusLabels.kt).
 */
fun deceasedDateNote(
    status: MemberStatus,
    dateOfDeath: LocalDate?,
): String? =
    when {
        status != MemberStatus.DECEASED -> null
        dateOfDeath == null -> tr("Sterbedatum fehlt")
        else -> gettext("verstorben am %1", formatDate(dateOfDeath))
    }

/**
 * Welle V1.4.4.5 -- ob die neue "Sterbedatum"-Sektion in [openMemberEditorDialog] erscheint.
 * ADMIN-exklusiv (spiegelt `MemberService.correctDateOfDeath`s unbedingten
 * `requireRole(ADMIN)`-Gate), nur für eine bereits als verstorben geführte, nicht anonymisierte
 * Fremdzeile -- nie für die eigene Zeile (strukturell ohnehin ausgeschlossen: ein ADMIN kann sich
 * selbst nicht auf DECEASED setzen, siehe [canChangeStatusOf]s Selbstziel-Sperre, aber die Prüfung
 * steht trotzdem hier, spiegelbildlich zu [canEditRoleOf]/[canEditMembershipTierOf]).
 */
fun canCorrectDateOfDeathOf(
    callerRole: AccountRole?,
    callerMemberId: String?,
    row: MemberAdminRowDto,
): Boolean =
    callerRole == AccountRole.ADMIN &&
        !row.anonymized &&
        row.id != callerMemberId &&
        row.status == MemberStatus.DECEASED

/**
 * Reine, DOM-freie Funktion -- der Konsequenztext des Editor-Dialogs, live vor dem Speichern
 * gerendert.
 *
 * Welle V1.4.4.5 "Sterbefall-Workflow" hat [MemberStatus.DECEASED] von [MemberStatus.WITHDRAWN]
 * getrennt: beide teilten sich vorher denselben Text (Sitzungen/Gremien/SEPA-Mandat), aber ein
 * Todesfall ist rechtlich etwas anderes als ein Austritt -- § 38 BGB beendet die Mitgliedschaft
 * AUTOMATISCH, dieser Dialog dokumentiert das nur, er bewirkt es nicht. Der DECEASED-Text nennt
 * deshalb zusätzlich die Rechtsgrundlage, macht ausdrücklich klar, dass NIEMAND benachrichtigt
 * wird (kein Automatisierungsziel dieser Welle), und -- wenn [familyRole] bekannt ist -- weist
 * bei einem Familien-Zahler auf den fehlenden neuen Zahler hin.
 */
fun statusChangeConsequence(
    from: MemberStatus,
    to: MemberStatus,
    hasAccount: Boolean,
    familyRole: FamilyMemberRole? = null,
): String {
    // gettext, not tr(): the sentences are joined into ONE string below, and KVision resolves a `tr()` marker only at the very
    // start of a widget's content -- mid-string it leaked as `###KvI18nS###` into the status dialog.
    val base =
        when {
            to == MemberStatus.DECEASED ->
                listOfNotNull(
                    gettext("Die Mitgliedschaft endete mit dem Tod (§ 38 BGB). Dieser Eintrag hält das fest, er beendet sie nicht."),
                    gettext(
                        "Sitzungen werden beendet, offene Gremienzeiten enden automatisch zum heutigen Tag, ein " +
                            "aktives SEPA-Mandat wird widerrufen. Bereits offene Forderungen bleiben bestehen — sie " +
                            "sind eine Nachlassangelegenheit.",
                    ),
                    gettext("Es wird niemand benachrichtigt."),
                    if (familyRole == FamilyMemberRole.PAYER) {
                        gettext("Diese Person ist Beitragszahler einer Familie — die Angehörigen brauchen einen neuen Zahler.")
                    } else {
                        null
                    },
                ).joinToString(separator = " ")
            to == MemberStatus.WITHDRAWN ->
                gettext(
                    "Alle Sitzungen werden sofort beendet, offene Gremienzeiten enden automatisch zum heutigen " +
                        "Tag, ein aktives SEPA-Mandat wird widerrufen.",
                )
            // V1.9.102 -- a donor is no member: committee seats end (the SEPA mandate stays, hence no mandate sentence here).
            to == MemberStatus.DONOR ->
                listOf(
                    gettext("Der Login wird gesperrt. Kein Beitrag, keine Governance-Rechte."),
                    gettext("Offene Gremienzeiten enden automatisch zum heutigen Tag."),
                ).joinToString(separator = " ")
            to == MemberStatus.REJECTED ->
                listOf(
                    gettext("Status wird von %1 auf %2 geändert.", memberStatusLabel(from), memberStatusLabel(to)),
                    gettext("Offene Gremienzeiten enden automatisch zum heutigen Tag."),
                ).joinToString(separator = " ")
            to == MemberStatus.ACTIVE && !hasAccount ->
                gettext(
                    "Dieses Mitglied hat kein Login-Konto -- ein Statuswechsel erzeugt keines. Ohne zugeordnete " +
                        "Mitgliedschaftsstufe entstehen außerdem keine Beiträge.",
                )
            else -> gettext("Status wird von %1 auf %2 geändert.", memberStatusLabel(from), memberStatusLabel(to))
        }
    // V1.9.102 -- coming back from a seat-ending status never restores the seats that ended automatically.
    return if (from in MemberStatusSets.COMMITTEE_SEAT_ENDING && to == MemberStatus.ACTIVE) {
        listOf(base, gettext("Gremienzeiten werden nicht automatisch wiederhergestellt.")).joinToString(separator = " ")
    } else {
        base
    }
}

/** Reine Funktion für das Pager-Label, z. B. "26–50 von 407". */
fun pagerLabel(
    offset: Int,
    pageSize: Int,
    totalCount: Int,
): String {
    if (totalCount == 0) return gettext("Keine Treffer")
    val from = offset + 1
    val to = minOf(offset + pageSize, totalCount)
    return gettext("%1–%2 von %3", from, to, totalCount)
}

/**
 * Wholesale-replace helper (see [renderPublicMemberCountSwitch] KDoc) -- copies every field of an
 * already-fetched [OrganizationSettingsDto] unchanged except
 * [OrganizationSettingsDto.showPublicMemberCount]. `internal` (not `private`), same visibility
 * rationale [toInputWithPoliticianRankingEnabled] KDoc gives, so a client test can cover the
 * "never silently drop/reset a field" contract directly.
 */
internal fun OrganizationSettingsDto.toInputWithShowPublicMemberCount(newValue: Boolean) = toInput().copy(showPublicMemberCount = newValue)

/**
 * The options of the tier select of the roster dialog (V1.9.18). A CLOSED tier (`active = false`) takes no new
 * assignments -- the server refuses it ([network.lapis.cloud.shared.rpc.MembershipTierClosedException]) -- so it is
 * offered ONLY when it is the member's current one, marked "(geschlossen)", so that the select can still show
 * where the member stands. The label goes through [untrustedOptions]: a tier name is treasurer-written text, and
 * `gettext` with a `%1` is fine, a `tr()`/string concatenation would not be.
 */
internal fun tierSelectOptions(
    tiers: List<MembershipTierDto>,
    currentTierId: String?,
): List<Pair<String, String>> =
    untrustedOptions(
        tiers
            .filter { it.active || it.id == currentTierId }
            .map { tier -> tier.id to if (tier.active) tier.name else gettext("%1 (geschlossen)", tier.name) },
    )

/**
 * V1.9.298 -- the roles a login account of a member with [status] may get: a donor only MEMBER (BOARD/TREASURER/ADMIN presuppose
 * membership, the server refuses them with a Conflict); every other status the whole list.
 */
internal fun roleOptionsFor(status: MemberStatus): List<Pair<String, String>> =
    // V155: ADMIN is a right, not a selectable role (granted by its own action)
    AccountRole.entries
        .filter { it != AccountRole.ADMIN }
        .filter { status != MemberStatus.DONOR || it == AccountRole.MEMBER }
        .map { it.name to accountRoleLabel(it) }

/** V1.9.298 -- ADMIN only, for a real organization member (the voting right belongs to the membership), never anonymised. */
internal fun canEditVotingRightOf(
    callerRole: AccountRole?,
    callerMemberId: String?,
    row: MemberAdminRowDto,
): Boolean =
    callerRole == AccountRole.ADMIN && row.status in MemberStatusSets.ORGANIZATION_MEMBER && !row.anonymized && row.id != callerMemberId

/** V1.9.298 -- the origin line under the voting-right field; the date is a system timestamp (UTC, shown in the organization zone). */
internal fun votingRightOriginText(row: MemberAdminRowDto): String =
    when (row.votingRightSource) {
        VotingRightSource.DEFAULT -> tr("Standardwert")
        VotingRightSource.LUPABB ->
            if (row.votingRight) tr("Aus LupaBB übernommen (Status: Mitglied)") else tr("Aus LupaBB übernommen (Status: Neumitglied)")
        VotingRightSource.MANUAL ->
            row.votingRightChangedAt?.let { gettext("Von Hand gesetzt am %1", formatSystemDateTime(it)) } ?: tr("Von Hand gesetzt")
    }

/** The "Stimmrecht" section of the editor dialog: its own form, its own RPC, no second dialog. */
private fun renderVotingRightSection(
    modal: Modal,
    row: MemberAdminRowDto,
    legendGroup: LegendGroup,
    onChanged: () -> Unit,
) {
    modal.h2(tr("Stimmrecht")) { addCssClass("h6") }
    val form = modal.lapisForm(legendGroup)
    val yes = "true"
    val no = "false"
    val field =
        form.selectField(
            label = tr("Stimmrecht"),
            options = listOf(yes to tr("Ja – darf abstimmen"), no to tr("Nein – darf nicht abstimmen")),
            value = if (row.votingRight) yes else no,
            required = true,
            hint =
                tr(
                    "Das Stimmrecht ist unabhängig von der Mitgliedschaftsstufe. Ohne Stimmrecht bleibt die Person Mitglied, " +
                        "steht aber in keinem Wählerverzeichnis.",
                ),
        )
    form.panel.div(votingRightOriginText(row)) { addCssClasses("text-body-secondary small") }
    val consequence =
        form.panel.div(
            tr(
                "Wird das Stimmrecht nach dem Start einer Abstimmung entzogen, zählt das Mitglied dort weiter zur Beschlussfähigkeit, " +
                    "kann aber nicht mehr abstimmen.",
            ),
        ) {
            addCssClasses("alert alert-secondary small")
            if (row.votingRight) hide()
        }
    field.subscribe { if (field.value == no) consequence.show() else consequence.hide() }
    val saveButton = newActionButton(ActionIcon.SAVE, tr("Stimmrecht speichern"), ButtonStyle.PRIMARY)
    form.buttons(primary = saveButton)
    saveButton.onClick {
        form.submit(saveButton) {
            val wanted = field.value == yes
            val result = memberAdminGuarded { rpcService<IMemberService>().setMemberVotingRight(row.id, wanted) }
            if (result != null) {
                notifySuccess(tr("Stimmrecht gespeichert."))
                modal.hide()
                onChanged()
            }
        }
    }
    if (row.votingRightSource == VotingRightSource.MANUAL) {
        val release = modal.button(tr("Wieder dem LupaBB-Abgleich überlassen"), style = ButtonStyle.LINK)
        release.onClick {
            AppScope.launch {
                val result = memberAdminGuarded { rpcService<IMemberService>().releaseMemberVotingRightToSync(row.id) }
                if (result != null) {
                    notifySuccess(tr("Das Stimmrecht wird künftig vom LupaBB-Abgleich gesetzt."))
                    modal.hide()
                    onChanged()
                }
            }
        }
    }
}

/** V154 -- BOARD/ADMIN only (an ADMIN's row only by an ADMIN), for a real organization member, never anonymised, never the caller's own row. */
internal fun canEditFoundingMemberOf(
    callerRole: AccountRole?,
    callerMemberId: String?,
    row: MemberAdminRowDto,
): Boolean {
    if (callerRole != AccountRole.BOARD && callerRole != AccountRole.ADMIN) return false
    if (row.anonymized || row.id == callerMemberId) return false
    if (row.role != null && row.role in ESCALATED_ROLES && callerRole != AccountRole.ADMIN) return false
    // Clearing a stale marker stays possible for a former member; setting one needs a real member.
    return row.status in MemberStatusSets.ORGANIZATION_MEMBER || row.foundingMember
}

/** The confirm dialog appears only when a marker WITH a public consent is removed (the consent expires with it). */
internal fun foundingMemberRemovalNeedsConfirmation(
    row: MemberAdminRowDto,
    wanted: Boolean,
): Boolean = !wanted && row.foundingMember && row.foundingMemberPublicConsent

/** True when the marker may be SET (a real organization member); a former member's stale marker can only be cleared. */
internal fun foundingMemberCanBeSet(row: MemberAdminRowDto): Boolean = row.status in MemberStatusSets.ORGANIZATION_MEMBER

/** The "Gründungsmitglied" section of the editor dialog: its own form, its own RPC. The date is optional and only asked while the marker is on. */
private fun renderFoundingMemberSection(
    modal: Modal,
    row: MemberAdminRowDto,
    legendGroup: LegendGroup,
    onChanged: () -> Unit,
) {
    modal.h2(tr("Gründungsmitglied")) { addCssClass("h6") }
    val form = modal.lapisForm(legendGroup)
    val yes = "true"
    val no = "false"
    // A former member can only be cleared: the server refuses to set the marker on a non-member, so "Ja" is not offered there at all.
    val canSet = foundingMemberCanBeSet(row)
    val field =
        form.selectField(
            label = tr("Gründungsmitglied"),
            options = if (canSet) listOf(yes to tr("Ja"), no to tr("Nein")) else listOf(no to tr("Nein")),
            value = if (row.foundingMember && canSet) yes else no,
            required = true,
            hint =
                tr(
                    "Die Kennzeichnung steht auf dem Mitgliedsausweis. Öffentlich wird sie nur angezeigt, " +
                        "wenn das Mitglied dem selbst zugestimmt hat.",
                ),
        )
    val dateHost = form.panel.div()
    val sinceField =
        form.localDateField(
            label = tr("Gründungsmitglied seit"),
            value = row.foundingMemberSince,
            host = dateHost,
        )
    if (!row.foundingMember || !canSet) dateHost.hide()
    field.subscribe {
        if (field.value == yes) {
            dateHost.show()
        } else {
            sinceField.setDate(null)
            dateHost.hide()
        }
    }
    val saveButton = newActionButton(ActionIcon.SAVE, tr("Gründungsmitglied speichern"), ButtonStyle.PRIMARY)
    form.buttons(primary = saveButton)

    fun save(wanted: Boolean) {
        form.submit(saveButton) {
            val since = if (wanted) sinceField.localDateOrNull() else null
            val result = memberAdminGuarded { rpcService<IMemberService>().setFoundingMember(row.id, wanted, since) }
            if (result != null) {
                notifySuccess(tr("Gründungsmitglied gespeichert."))
                modal.hide()
                onChanged()
            }
        }
    }
    saveButton.onClick {
        val wanted = field.value == yes
        if (foundingMemberRemovalNeedsConfirmation(row, wanted)) {
            // The consent expires with the marker: say so before it happens.
            confirmDialog(
                title = tr("Gründungsmitglied entfernen"),
                message = tr("Das Mitglied hat die öffentliche Anzeige erlaubt. Diese Einwilligung erlischt."),
                confirmLabel = tr("Entfernen"),
                onConfirm = { save(false) },
            )
        } else {
            save(wanted)
        }
    }
}
