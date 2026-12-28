package network.lapis.cloud.client

import dev.kilua.rpc.types.Decimal
import dev.kilua.rpc.types.toDecimal
import dev.kilua.rpc.types.toDouble
import io.kvision.core.Container
import io.kvision.core.Widget
import io.kvision.core.onEvent
import io.kvision.form.check.CheckBox
import io.kvision.form.check.checkBox
import io.kvision.form.select.Select
import io.kvision.form.text.Text
import io.kvision.form.text.text
import io.kvision.html.Button
import io.kvision.html.ButtonStyle
import io.kvision.html.button
import io.kvision.html.div
import io.kvision.html.h2
import io.kvision.html.link
import io.kvision.html.p
import io.kvision.html.span
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.modal.Modal
import io.kvision.panel.SimplePanel
import io.kvision.panel.hPanel
import io.kvision.panel.simplePanel
import io.kvision.panel.vPanel
import kotlinx.browser.window
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.CostCenterDto
import network.lapis.cloud.shared.domain.DonationReceiptKind
import network.lapis.cloud.shared.domain.DonationReceiptStatusDto
import network.lapis.cloud.shared.domain.DonorCategory
import network.lapis.cloud.shared.domain.ExternalDonorDto
import network.lapis.cloud.shared.domain.FinanceSetupStatusDto
import network.lapis.cloud.shared.domain.FinanceSetupStep
import network.lapis.cloud.shared.domain.GemeinnuetzigkeitSphere
import network.lapis.cloud.shared.domain.GeneralLedgerDto
import network.lapis.cloud.shared.domain.JournalEntryDto
import network.lapis.cloud.shared.domain.JournalEntryInput
import network.lapis.cloud.shared.domain.JournalEntryStatus
import network.lapis.cloud.shared.domain.JournalPageQuery
import network.lapis.cloud.shared.domain.KassenbuchDto
import network.lapis.cloud.shared.domain.LedgerAccountDto
import network.lapis.cloud.shared.domain.LedgerAccountInput
import network.lapis.cloud.shared.domain.LedgerAccountType
import network.lapis.cloud.shared.domain.MemberSummaryDto
import network.lapis.cloud.shared.domain.OrganizationSettingsDto
import network.lapis.cloud.shared.domain.OrganizationSettingsInput
import network.lapis.cloud.shared.domain.PostalDeliveryStatus
import network.lapis.cloud.shared.domain.PostingDto
import network.lapis.cloud.shared.domain.PostingInput
import network.lapis.cloud.shared.domain.PostingSide
import network.lapis.cloud.shared.domain.RegionalChapterRefDto
import network.lapis.cloud.shared.domain.ReserveType
import network.lapis.cloud.shared.domain.VatRate
import network.lapis.cloud.shared.domain.slug
import network.lapis.cloud.shared.domain.suggestedVatRate
import network.lapis.cloud.shared.rpc.IAccountingService
import network.lapis.cloud.shared.rpc.IMemberService
import network.lapis.cloud.shared.rpc.IOrganizationSettingsService
import network.lapis.cloud.shared.rpc.IPostalMailService

/**
 * Accounting UI wave, screen 1 of 5 -- "Kontenplan & Journal" (SKR42 chart of accounts CRUD; the
 * draft/post Journal workflow; per-account Hauptbuch/Kassenbuch drill-down), per the approved plan
 * + UI/UX-Design-Team review on `feature/accounting-ui`. See plan "Screen 1 -- LedgerScreen.kt" and
 * design decisions D1-D3, D5, D6, D8, D9 (LedgerAccountType only -- the other Accounting enums this
 * screen also touches, [GemeinnuetzigkeitSphere]/[ReserveType]/[DonorCategory], get their labels
 * from the shared `AccountingLabels.kt`), D10, D11, D12, D13.
 *
 * Role gating (verified against `AccountingService.kt`, plan's role-gating table): `Routing.kt`
 * already gates the whole `/ledger` route on TREASURER/BOARD/ADMIN. Every mutating action below
 * (createLedgerAccount/deactivateLedgerAccount/saveDraftEntry/postJournalEntry/postDraftEntry) is
 * additionally gated on the narrower `canManage = AppState.hasRole(TREASURER, ADMIN)` -- a BOARD
 * caller reaches this whole screen read-only, mirroring `TREASURY_ROLES` vs `ACCOUNTING_READ_ROLES`
 * server-side exactly (BOARD is never in `TREASURY_ROLES`).
 *
 * Every monetary figure on this screen is either (a) a [Decimal] returned verbatim by
 * `IAccountingService` and rendered through [formatMoney]/`Money.kt` with zero re-rounding, or (b) a
 * *pre-submission* sum this screen computes itself purely so a treasurer can visually verify a new
 * booking balances before confirming it (see [sumPostingLines] KDoc) -- never a re-derivation of a
 * figure the server already computed and returned.
 *
 * First use of a reactive `.subscribe { }` form binding in this client (D11's live disabled-state
 * toggling on the account-creation form's `type` select, and the donor-block's choice select) --
 * `MotionsScreen.kt`'s own KDoc explains why it never needed one (its forms had no field whose
 * validity/visibility depends live on another field's value); D11 explicitly requires exactly that
 * here, so this file is the first to reach for KVision's `ObservableState.subscribe` API. Every
 * subscription's initial state is also applied once immediately after wiring (not solely relied on
 * to fire on subscribe), so the form starts consistent regardless of that timing detail.
 *
 * First use of a dynamic add/remove form-row list in this client (Journal posting lines, see
 * [renderPostingLinesRow]) -- `MotionsScreen.renderOpenVoteForm`'s comma-separated-text shortcut for
 * Vote option labels only works for a flat list of strings; a posting line carries five structured
 * fields (account/side/amount/sphere/cost center) that cannot be flattened the same way.
 *
 * Mail-merge/Postal-Dispatch UI wave, design decision D3: [renderDonorInfo] additionally renders a
 * "Spendenbescheinigung (PDF)" download link ([MailmergeHttp.receiptUrl]) when the journal entry is
 * `POSTED` and has a member-attributed donor (`donorMemberId != null`) -- the receipt route requires
 * a donor's postal address, which only a Member record carries; an external/anonymous donor has no
 * receipt route to link to. No extra in-screen gating needed -- `renderJournalEntryDetail`'s only
 * caller is already TREASURER/BOARD/ADMIN-only via the `/ledger` route, matching
 * `MailmergeRoutes.kt`'s `FINANCIAL_DOC_ROLES` exactly (see [MailmergeHttp] KDoc).
 *
 * Design decision D5: the same block additionally renders a "Per Post versenden" postal-dispatch
 * trigger (`IPostalMailService.dispatchSpendenbescheinigungByPost`, matching
 * `FINANCIAL_DISPATCH_ROLES` -- the same TREASURER/BOARD/ADMIN tier as the route itself), gated by
 * [isPostalMailEnabled] (D7) and confirmed via [postalDispatchConfirmDialog] (D5) -- see
 * `PostalMailScreen.kt`'s file KDoc for the "address never touches the browser" load-bearing
 * finding that shapes that dialog's copy.
 */
fun renderLedgerScreen(
    container: SimplePanel,
    deepLinkHash: String = window.location.hash,
) {
    val canManage = AppState.hasRole(AccountRole.TREASURER, AccountRole.ADMIN)
    // V1.9.289 (R4a): a chapter treasurer books and reads the journal of their chapters, nothing else (no set-up tab, no accounts to maintain).
    val chapterOnly = ledgerChapterOnly()
    val canBook = canManage || chapterOnly
    val access = financeSetupAccessOf(AppState.hasRole(AccountRole.ADMIN), AppState.hasRole(AccountRole.TREASURER))
    val canGrantCashAudit = AppState.hasRole(AccountRole.BOARD, AccountRole.ADMIN)

    val root = container.dataScreenRoot()
    root.pageHeader(tr("Kontenplan & Journal"), intro = PageIntros.forRoute(Routes.LEDGER))
    val loadingRegion = root.dataStatusRegion()
    loadingRegion.showLoading()
    val explicitTab = parseLedgerTab(deepLinkHash)
    val explicitStep = parseSetupStepAnchor(deepLinkHash)

    AppScope.launch {
        val initialStatus = if (chapterOnly) null else guarded { rpcService<IAccountingService>().getFinanceSetupStatus() }
        loadingRegion.clearStatus()
        var setupStatus: FinanceSetupStatusDto? = initialStatus
        val hintHosts = mutableListOf<SimplePanel>()
        var tabsHandle: PageTabsHandle<LedgerTab>? = null

        fun setupTabLabel(): String {
            val open = setupStatus?.openRequiredCount ?: 0
            return if (open > 0) gettext("Einrichtung · %1 offen", open) else tr("Einrichtung")
        }

        val rendered = mutableSetOf<LedgerTab>()
        var pendingStep: FinanceSetupStep? = null

        fun showSetup(step: FinanceSetupStep?) {
            val handle = tabsHandle ?: return
            // A not yet rendered setup tab loads asynchronously: hand the step to its first render instead of looking it up now.
            pendingStep = pendingSetupStep(LedgerTab.SETUP in rendered, step)
            handle.select(LedgerTab.SETUP)
            val target = step?.let { window.document.getElementById("finance-setup-title-${it.slug}") as? org.w3c.dom.HTMLElement }
            target?.scrollIntoView()
            target?.focus()
        }

        fun repaintHints() {
            hintHosts.forEach { host ->
                host.removeAll()
                val status = setupStatus ?: return@forEach
                val missing = status.firstOpenRequired ?: return@forEach
                host.div(className = "alert alert-warning d-flex flex-wrap align-items-center gap-2 mb-2") {
                    span(setupHintText(missing))
                    val link = link(tr("Zur Einrichtung"), url = ledgerHash(LedgerTab.SETUP, missing), dataNavigo = false)
                    link.onEvent {
                        click = { e ->
                            e.preventDefault()
                            showSetup(missing)
                        }
                    }
                }
            }
        }

        fun newHintHost(): SimplePanel = SimplePanel().also { hintHosts += it }

        // V1.9.404: a deep link to the fiscal years without the right falls back silently.
        val allowedTab = explicitTab?.takeIf { it != LedgerTab.FISCAL_YEARS || canManage }
        val initialTab =
            if (chapterOnly) {
                allowedTab?.takeIf { it != LedgerTab.SETUP } ?: LedgerTab.JOURNAL
            } else {
                defaultLedgerTab(allowedTab, initialStatus, canManage)
            }
        var initialSelectionDone = false
        val handle =
            root.pageTabs(
                tabs =
                    listOfNotNull(
                        if (chapterOnly) null else PageTab(LedgerTab.SETUP, setupTabLabel(), "ledger-tab-setup", "ledger-panel-setup"),
                        PageTab(LedgerTab.ACCOUNTS, tr("Konten"), "ledger-tab-accounts", "ledger-panel-accounts"),
                        PageTab(LedgerTab.JOURNAL, tr("Journal"), "ledger-tab-journal", "ledger-panel-journal"),
                        if (canGrantCashAudit) {
                            PageTab(LedgerTab.CASH_AUDIT, tr("Kassenprüfung"), "ledger-tab-audit", "ledger-panel-audit")
                        } else {
                            null
                        },
                        if (canManage) {
                            PageTab(LedgerTab.FISCAL_YEARS, tr("Geschäftsjahre"), "ledger-tab-fiscal", "ledger-panel-fiscal")
                        } else {
                            null
                        },
                    ),
                selected = initialTab,
                ariaLabel = tr("Bereiche von Kontenplan und Journal"),
            ) { tab, panel ->
                // The address follows the tab without a re-render: `replaceState` raises no `hashchange`, so the router stays out.
                if (initialSelectionDone) {
                    runCatching { window.history.replaceState(null, "", "#" + ledgerTabRoute(tab)) }
                }
                if (rendered.add(tab)) {
                    when (tab) {
                        LedgerTab.SETUP ->
                            renderFinanceSetupTab(panel, access, pendingStep ?: explicitStep) { status ->
                                setupStatus = status
                                tabsHandle?.setLabel(LedgerTab.SETUP, setupTabLabel())
                                repaintHints()
                            }
                        LedgerTab.ACCOUNTS -> renderLedgerAccountsTab(panel, canManage, newHintHost(), deepLinkHash)
                        LedgerTab.JOURNAL -> renderLedgerJournalTab(panel, canBook, newHintHost(), deepLinkHash)
                        LedgerTab.CASH_AUDIT -> renderCashAuditGrantsTab(panel)
                        LedgerTab.FISCAL_YEARS -> renderFiscalYearsTab(panel)
                    }
                    repaintHints()
                }
            }
        tabsHandle = handle
        initialSelectionDone = true
    }
}

/** The route of a tab as it is written on a tab switch: with the filters that tab had last. */
private fun ledgerTabRoute(tab: LedgerTab): String =
    if (tab == LedgerTab.SETUP || tab == LedgerTab.CASH_AUDIT) ledgerHash(tab).removePrefix("#") else ledgerListRoute(tab)

/** V1.9.355: "Als neuen Entwurf duplizieren" on a detail page; the journal tab opens its form with this entry, once. */
private var pendingJournalDuplicate: JournalEntryDto? = null

/**
 * V1.9.206: the "Konten" tab -- the chart of accounts (search, inactive toggle, table, drill-down, "Neues Konto"). Moved out of
 * [renderLedgerScreen] unchanged in behaviour; the create button now sits in this tab's own action row. [hintHost] receives the
 * "setup incomplete" hint.
 */
internal fun renderLedgerAccountsTab(
    root: SimplePanel,
    canManage: Boolean,
    hintHost: SimplePanel,
    deepLinkHash: String = "",
) {
    root.add(hintHost)
    val accountSlot = if (canManage) root.div() else null
    val accountHost = if (canManage) root.simplePanel() else null

    val accountsHeading = root.h2(tr("Konten (SKR42 Kontenplan)")) { addCssClass("h5") }
    // Design-Team-Welle 2026-09-18, Punkt 3: bis dahin gab es hier NUR die
    // "Inaktive Konten anzeigen"-Checkbox -- ein SKR42-Kontenplan hat aber von Anfang an dutzende
    // Zeilen, und wer ein bestimmtes Konto sucht, hat bisher gescrollt oder Strg+F benutzt. Muster
    // uebernommen von der Dokumentenablage-Suchwelle (`DocumentsScreen.kt`, 2026-09-16): rein
    // clientseitige Live-Filterung ohne RPC-Roundtrip pro Tastendruck, kein Server-Pagination-
    // Aufwand -- ein Kontenplan bleibt ueberschaubar gross.
    //
    // ANDERS als in `DocumentsScreen` gibt es hier bewusst KEINE Sichtbarkeitsschwelle
    // (`shouldShowDocumentSearch(count) = count >= 5`): das Suchfeld liegt in der Filterzeile, die
    // -- anders als `accountListPanel` -- bei `refreshAccounts()` NICHT geleert wird. Genau das ist
    // der Grund, warum es ausserhalb des Listen-Panels sitzt: sonst risse jeder Tastendruck das
    // eigene Eingabefeld ab und wuerfe den Fokus heraus (dieselbe Falle, die `DocumentsScreen.kt`
    // in seinem eigenen Kommentar beschreibt). Ein bedingt sichtbares Feld haette zusaetzlich nach
    // jedem Ladevorgang umgeschaltet werden muessen -- Ein leerer Kontenplan ist dagegen
    // der Normalfall einer neuen Organisation (V1.9.206: es gibt keine automatische Grundausstattung -- der Leertext verweist auf
    // den Reiter "Einrichtung").
    val accountsFilterRow = root.inlineFieldRow {}
    val accountSearchInput =
        accountsFilterRow.text(value = MasterDetailFocus.textOf(LEDGER_ACCOUNTS_BASE), label = tr("Konto suchen (Nummer oder Name)"))
    val showInactiveAccounts = parseHashQueryParam(deepLinkHash, "inactive") == "1"
    if (showInactiveAccounts) MasterDetailFocus.rememberQuery(LEDGER_ACCOUNTS_BASE, "inactive=1")
    val includeInactiveAccountsCheck =
        accountsFilterRow.checkBox(value = showInactiveAccounts, label = tr("Inaktive Konten anzeigen"))
    val accountsRefreshButton =
        accountsFilterRow.actionButton(
            ActionIcon.REFRESH,
            tr("Aktualisieren"),
            style = ButtonStyle.OUTLINESECONDARY,
        )
    val accountsCountsLabel = root.div().apply { addCssClasses("text-muted small") }
    val accountsStatusRegion = root.dataStatusRegion()
    val accountListPanel = root.vPanel(spacing = 6)

    // Zuletzt geladene, ungefilterte Kontenliste -- die Live-Suche filtert auf dieser Kopie, statt
    // pro Tastendruck erneut `listLedgerAccounts` zu rufen.
    var loadedAccounts: List<LedgerAccountDto> = emptyList()

    // Vorwaertsreferenz: `renderAccountList` reicht das Neuladen als `onChanged` an jede Zeile
    // weiter, `refreshAccounts` ruft seinerseits `renderAccountList` -- eine echte Zyklus-Beziehung,
    // die sich mit zwei lokalen `fun`s nicht ausdruecken laesst (die zweite waere im Rumpf der
    // ersten noch nicht sichtbar).
    var refreshAccounts: () -> Unit = {}

    var accountsGeneration = 0
    var accountsLoading = false
    // Fehlerzustand des Abrufs: solange er steht, darf die Suche ihn weder wegzeichnen noch die Liste des
    // vorigen Filters darüber malen.
    var accountsFailed = false
    // Welle V1.4.26 (W2): der eine aktive Sortierzustand der Kontenliste. Startwert Kontonummer
    // aufsteigend -- genau die Ordnung, die `refreshAccounts` bisher fest verdrahtet hatte.
    var accountSort = SortState(key = ACCOUNT_SORT_NUMBER, direction = SortDirection.ASC)
    // Welche Spaltenkopf-Schaltfläche nach dem nächsten Rendern den Tastaturfokus bekommt. Bewusst ein
    // schlichtes `var` statt `SortFocusRequest`: dort löst ein ASYNCHRONER Ladevorgang das Rendern aus
    // (Mitgliederverzeichnis), hier ist das Sortieren rein clientseitig und synchron -- es gibt kein
    // Zeitfenster, in dem ein überholter Ladevorgang den Wunsch ins nächste Rendern schleppen könnte,
    // solange jedes Rendern ihn genau einmal verbraucht (siehe `renderAccountList` unten).
    var pendingAccountSortFocus: String? = null

    fun renderAccountList(query: String) {
        // Genau EIN ablesbarer Zustand (Richtlinie P7): während eines laufenden Abrufs sagt allein die
        // Live-Region „Wird geladen …". Ohne diesen Riegel malte ein Tastendruck im Suchfeld die zuletzt
        // geladene (jetzt veraltete) Liste unter den Ladehinweis -- zwei Zustände gleichzeitig.
        if (accountsLoading) return
        // Der Fehlerkasten mit `Erneut versuchen` bleibt stehen.
        if (accountsFailed) return
        accountListPanel.removeAll()
        // Genau einmal verbraucht -- auch wenn dieses Rendern in einem Leer-/Fehlerzweig endet, sonst
        // würde der Fokuswunsch in ein späteres, unverwandtes Rendern durchschlagen.
        val sortFocusKey = pendingAccountSortFocus
        pendingAccountSortFocus = null
        if (loadedAccounts.isEmpty()) {
            accountsCountsLabel.content = ""
            // Welle V1.4.26 (W2): der Leertext nennt den gewählten Ausschnitt -- eine leere Liste bei
            // aktivem „nur aktive" heisst nicht „noch keine Konten angelegt".
            val text =
                if (includeInactiveAccountsCheck.value) {
                    if (canManage) {
                        tr("Noch keine Konten. Mit \"Neues Konto\" legen Sie eines an.")
                    } else {
                        tr("Noch keine Konten angelegt.")
                    }
                } else {
                    tr("Kein aktives Konto vorhanden. Inaktive Konten einblenden, um auch stillgelegte zu sehen.")
                }
            accountListPanel.p(text) { addCssClasses("text-muted") }
            if (canManage && !includeInactiveAccountsCheck.value) {
                accountListPanel.p(tr("Mit \"Neues Konto\" legen Sie eines an.")) { addCssClasses("text-muted") }
            }
            return
        }
        val filtered = filterLedgerAccounts(loadedAccounts, query)
        // Trefferzähler jetzt IMMER, nicht nur bei nicht-leerer Suche (Richtlinie 2.4).
        accountsCountsLabel.content = gettext("%1 von %2 Konten", filtered.size, loadedAccounts.size)
        if (filtered.isEmpty()) {
            accountListPanel.p(gettext("Kein Konto passt zu \"%1\".", query.trim())) { addCssClasses("text-muted") }
            return
        }
        // UI theme redesign wave (2026-08-20): real Bootstrap table, Welle V1.4.26 (W2): `dataTable` --
        // kompakte Dichte, Kartenliste unter 768 px, klickbare Sortierköpfe für Kontonummer, Typ und
        // Name. Die Kontenliste ist VOLLSTÄNDIG geladen, deshalb sortiert sie clientseitig über eine
        // reine, testbare Funktion ([sortLedgerAccounts]) -- `listLedgerAccounts` kennt keinen
        // Sortierparameter, ein Server-Sortieren wäre hier eine Schnittstellenänderung.
        accountListPanel.dataTable(
            columns = ledgerAccountColumns(),
            rows = sortLedgerAccounts(filtered, accountSort),
            sort = accountSort,
            onSort = { clicked ->
                val next = clicked ?: accountSort
                accountSort = next
                pendingAccountSortFocus = next.key
                // Rein clientseitig: kein Nachladen, also direkt neu rendern.
                renderAccountList(accountSearchInput.value.orEmpty())
            },
            // R58: without a write right the actions column would be empty and is left out.
            actions =
                if (canManage) {
                    { actions, account -> actions.renderAccountActions(account) { refreshAccounts() } }
                } else {
                    null
                },
            focusSortKey = sortFocusKey,
            label = gettext("Konten"),
        )
    }

    refreshAccounts = {
        accountsGeneration++
        val mine = accountsGeneration
        accountListPanel.removeAll()
        accountsCountsLabel.content = ""
        accountsStatusRegion.showLoading()
        accountsLoading = true
        accountsFailed = false
        AppScope.launch {
            val accounts =
                guarded {
                    rpcService<IAccountingService>().listLedgerAccounts(activeOnly = !includeInactiveAccountsCheck.value)
                }
            if (mine != accountsGeneration) return@launch // ein neuerer Ladevorgang hat übernommen
            accountsStatusRegion.clearStatus()
            accountsLoading = false
            if (accounts == null) {
                // Vorher blieb hier ein stumm leeres Panel zurück (`?: return@launch`).
                accountsFailed = true
                loadedAccounts = emptyList()
                accountListPanel.dataErrorState(onRetry = { refreshAccounts() })
                return@launch
            }
            loadedAccounts = accounts.sortedBy { it.accountNumber }
            renderAccountList(accountSearchInput.value.orEmpty())
            MasterDetailFocus.finishRestore(LEDGER_ACCOUNTS_BASE) { accountsHeading.getElement() }
        }
    }
    accountsRefreshButton.onClick { refreshAccounts() }
    // Der Inaktiv-Filter wirkt sofort (Server-Abfrage) -- Guard gegen das synthetische erste Ereignis.
    var isInitialInactiveEvent = true
    includeInactiveAccountsCheck.subscribe {
        if (isInitialInactiveEvent) {
            isInitialInactiveEvent = false
            return@subscribe
        }
        writeLedgerFilters(LedgerTab.ACCOUNTS, mapOf("inactive" to if (includeInactiveAccountsCheck.value) "1" else null))
        refreshAccounts()
    }

    // Kein Debounce -- rein clientseitige Filterung, kein RPC pro Tastendruck (gleiche Entscheidung
    // wie in `DocumentsScreen.kt`). Der `isInitialSearchEvent`-Guard ist noetig, weil KVisions
    // `subscribe` bei der Registrierung sofort einmal synthetisch mit dem aktuellen Wert feuert --
    // ohne den Guard wuerde die Liste einmal gerendert, bevor `refreshAccounts()` ueberhaupt Daten
    // geladen hat.
    var isInitialSearchEvent = true
    accountSearchInput.subscribe { value ->
        if (isInitialSearchEvent) {
            isInitialSearchEvent = false
            return@subscribe
        }
        MasterDetailFocus.rememberText(LEDGER_ACCOUNTS_BASE, value.orEmpty())
        renderAccountList(value.orEmpty())
    }

    refreshAccounts()

    if (accountSlot != null && accountHost != null) {
        collapsibleCreateForm<Unit>(
            actionSlot = accountSlot,
            formHost = accountHost,
            buttonLabel = tr("Neues Konto"),
            formId = "lapis-create-ledger-account",
        ) { _, close -> renderAccountCreationForm(this, close) { refreshAccounts() } }
    }
}

/** Loads the units the caller may book into or filter by (V1.9.289, R4a); an empty list on failure or while there are no chapters. */
internal suspend fun loadLedgerUnits(): List<RegionalChapterRefDto> =
    guarded { rpcService<IAccountingService>().listBookingUnits() } ?: emptyList()

/**
 * V1.9.206: the "Journal" tab -- filter row, list, details and "Neue Buchung". Moved out of [renderLedgerScreen]; the filter row is one
 * [inlineFieldRow] (no nested toolbar), so search, status, dates and the refresh button share one centre line.
 */
internal fun renderLedgerJournalTab(
    root: SimplePanel,
    canManage: Boolean,
    hintHost: SimplePanel,
    deepLinkHash: String = "",
) {
    root.add(hintHost)
    val entrySlot = if (canManage) root.div() else null
    val entryHost = if (canManage) root.simplePanel() else null

    // ---- Journal (Grundbuch) --------------------------------------------------------------
    val journalHeading = root.h2(tr("Journal (Grundbuch)")) { addCssClass("h5") }
    // V1.9.206: ONE inline row (V1.9.200) instead of a toolbar with a nested toolbar -- every control is a direct child, so the search
    // field, the status group, both dates and the button share one centre line. The status group gets a visible label.
    val journalFilterRow = root.inlineFieldRow {}
    val journalSearchInput =
        journalFilterRow.text(value = MasterDetailFocus.textOf(LEDGER_JOURNAL_BASE), label = tr("Buchung suchen (Beschreibung)"))
    val journalStatusSegmentHost =
        journalFilterRow.inlineFieldGroup {
            span(tr("Status"), className = "fw-semibold")
        }
    val journalDateFilter = journalFilterRow.dateRangeFields(fromLabel = tr("Von"), toLabel = tr("Bis"))
    // V1.9.355: structural filters from the address (anything that does not parse is ignored).
    val initialStatus =
        parseHashQueryParam(deepLinkHash, "status")?.let { name ->
            JournalEntryStatus.entries.firstOrNull { it.name == name }
        }
    val initialFrom = parseHashQueryParam(deepLinkHash, "from")?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
    val initialTo = parseHashQueryParam(deepLinkHash, "to")?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
    val initialUnit = parseHashQueryParam(deepLinkHash, "unit")?.takeIf { it == LEDGER_UNIT_FEDERAL || looksLikeUuid(it) }
    if (initialFrom != null) journalDateFilter.setFrom(initialFrom)
    if (initialTo != null) journalDateFilter.setTo(initialTo)
    // V1.9.289 (R4a): the filter "Gliederung" is added as soon as the units are known (and only if there are any)
    val journalUnitHost = journalFilterRow.simplePanel()
    var journalHideReversed = parseHashQueryParam(deepLinkHash, "hideReversed") == "1"
    val hideReversedCheck =
        journalFilterRow.checkBox(
            value = journalHideReversed,
            label = tr("Stornierte Buchungen und Stornos ausblenden"),
        )
    val journalRefreshButton = journalFilterRow.actionButton(ActionIcon.REFRESH, tr("Aktualisieren"), style = ButtonStyle.OUTLINESECONDARY)
    val journalCountsLabel = root.div().apply { addCssClasses("text-muted small") }
    val journalStatusRegion = root.dataStatusRegion()
    val journalListPanel = root.vPanel(spacing = 6)
    // V1.9.393: the journal is paged. The button is created ONCE and only shown/hidden, so it keeps the keyboard focus while a page loads.
    val loadMoreJournalButton =
        root.button(tr("Mehr laden"), style = ButtonStyle.OUTLINESECONDARY) {
            addCssClass("align-self-start")
        }
    loadMoreJournalButton.hide()

    var newEntryPrefill: ((JournalEntryDto) -> Unit)? = null
    var refreshJournalFn: (() -> Unit)? = null
    val duplicateRequest = pendingJournalDuplicate
    pendingJournalDuplicate = null

    // Welle V1.4.26 (W2): die geladene Journal-Seite wird gehalten, damit Suche und Sortierung
    // clientseitig darauf wirken können, ohne pro Tastendruck erneut `listJournal` zu rufen.
    var loadedJournal: List<JournalEntryDto> = emptyList()
    var journalTotal = 0L
    var journalPages = 0
    var journalHasMore = false
    var journalLoadingMore = false
    // V1.9.393: the date direction of the sort is the server's (page 1 is the newest or the oldest end of the whole journal).
    var journalLoadedOldestFirst = false
    // The query of page 1. Later pages change only its offset: the date fields may already hold a range that was not applied yet.
    var journalLoadedQuery = JournalPageQuery()
    var journalStatusFilter: JournalEntryStatus? = initialStatus
    var journalUnitFilter: String? = ledgerUnitFilterArgument(initialUnit)
    var journalUnits: List<RegionalChapterRefDto> = emptyList()
    var journalSearchTerm = MasterDetailFocus.textOf(LEDGER_JOURNAL_BASE)
    var journalSort = SortState(key = JOURNAL_SORT_DATE, direction = SortDirection.DESC)
    var pendingJournalSortFocus: String? = null
    var journalGeneration = 0
    var journalLoading = false
    // Fehlerzustand des Abrufs: siehe `accountsFailed`.
    var journalFailed = false

    fun journalOldestFirst(): Boolean = journalWantsOldestFirst(journalSort)

    fun renderJournalList() {
        // Genau EIN ablesbarer Zustand (Richtlinie P7): während eines laufenden Abrufs sagt allein die
        // Live-Region „Wird geladen …". Ohne diesen Riegel malte ein Tastendruck im Suchfeld die zuletzt
        // geladene (jetzt veraltete) Liste unter den Ladehinweis -- zwei Zustände gleichzeitig.
        if (journalLoading) return
        // Der Fehlerkasten mit `Erneut versuchen` bleibt stehen.
        if (journalFailed) return
        journalListPanel.removeAll()
        val sortFocusKey = pendingJournalSortFocus
        pendingJournalSortFocus = null
        if (journalHasMore) loadMoreJournalButton.show() else loadMoreJournalButton.hide()
        if (loadedJournal.isEmpty()) {
            journalCountsLabel.content = ""
            journalListPanel.p(journalEmptyText(journalStatusFilter, journalDateFilter.hasRange())) {
                addCssClasses("text-muted")
            }
            return
        }
        val filtered = filterJournalEntries(loadedJournal, journalSearchTerm)
        journalCountsLabel.content =
            dataCountText(
                shown = filtered.size,
                loaded = loadedJournal.size,
                total = journalTotal.toInt(),
                hasMore = journalHasMore,
                filtered = journalSearchTerm.isNotBlank(),
            )
        if (filtered.isEmpty()) {
            val noMatch =
                if (journalHasMore) {
                    loadedSubsetNoMatchText(term = journalSearchTerm.trim(), hasMore = true)
                } else {
                    gettext("Keine Buchung passt zu \"%1\".", journalSearchTerm.trim())
                }
            journalListPanel.p(noMatch) {
                addCssClasses("text-muted")
            }
            return
        }
        // UI theme redesign wave (2026-08-20): real Bootstrap table, Welle V1.4.26 (W2): `dataTable`
        // mit kompakter Dichte, Kartenliste unter 768 px und clientseitig sortierbaren Spaltenköpfen
        // (Datum, Beschreibung). V1.9.393: die Liste ist seitenweise geladen; die Datumsrichtung geht an den
        // Server (`oldestFirst`), die Sortierung nach Beschreibung wirkt nur auf die geladenen Zeilen.
        journalListPanel.dataTable(
            columns = journalEntryColumns(showUnit = journalUnits.isNotEmpty(), depth = { journalPages }),
            rows = sortJournalEntries(filtered, journalSort),
            sort = journalSort,
            onSort = { clicked ->
                val next = clicked ?: journalSort
                journalSort = next
                pendingJournalSortFocus = next.key
                if (journalSortNeedsReload(next, journalLoadedOldestFirst)) {
                    refreshJournalFn?.invoke()
                } else {
                    renderJournalList()
                }
            },
            // Erster Klick auf „Datum" zeigt die neuesten Buchungen zuerst -- die Reihenfolge, in der
            // ein Schatzmeister ein Journal liest (gleiche Entscheidung wie „Beitritt" im Roster).
            sortOptions = JOURNAL_SORT_OPTIONS,
            focusSortKey = sortFocusKey,
            label = gettext("Journal"),
        )
    }

    fun writeFilters() {
        writeLedgerFilters(
            LedgerTab.JOURNAL,
            mapOf(
                "status" to journalStatusFilter?.name,
                "from" to journalDateFilter.parseFrom()?.toString(),
                "to" to journalDateFilter.parseTo()?.toString(),
                "unit" to journalUnitFilter,
                "hideReversed" to if (journalHideReversed) "1" else null,
            ),
        )
    }

    /** Loads one page (page 1 for [reset]); false = failed or superseded. */
    suspend fun fetchJournal(reset: Boolean): Boolean {
        val mine = journalGeneration
        val query =
            if (reset) {
                JournalPageQuery(
                    from = journalDateFilter.parseFrom(),
                    to = journalDateFilter.parseTo(),
                    status = journalStatusFilter,
                    unitFilter = journalUnitFilter,
                    oldestFirst = journalOldestFirst(),
                    limit = JOURNAL_PAGE_SIZE,
                    offset = 0,
                    hideReversed = journalHideReversed,
                )
            } else {
                journalLoadedQuery.copy(offset = loadedJournal.size)
            }
        val page = guarded { rpcService<IAccountingService>().listJournalPage(query) }
        if (mine != journalGeneration) return false // ein neuerer Ladevorgang hat übernommen
        if (reset) {
            journalStatusRegion.clearStatus()
            journalLoading = false
        }
        if (page == null) {
            if (reset) {
                // Vorher blieb hier ein stumm leeres Panel zurück (`?: return@launch`).
                journalFailed = true
                loadedJournal = emptyList()
                journalListPanel.dataErrorState(onRetry = { refreshJournalFn?.invoke() })
            }
            return false
        }
        loadedJournal = if (reset) page.entries else (loadedJournal + page.entries).distinctBy { it.id }
        journalLoadedOldestFirst = query.oldestFirst
        journalLoadedQuery = query
        journalTotal = page.totalCount
        journalPages = if (reset) 1 else journalPages + 1
        journalHasMore = page.entries.isNotEmpty() && loadedJournal.size < page.totalCount
        renderJournalList()
        return true
    }

    /** "Mehr laden": appends the next page. The button only gets `aria-disabled` meanwhile, a disabled button would lose the focus. */
    suspend fun loadMoreJournal(): Boolean {
        if (journalLoading || journalLoadingMore || !journalHasMore) return false
        journalLoadingMore = true
        loadMoreJournalButton.markLoading(true)
        val generation = journalGeneration
        val loaded = fetchJournal(reset = false)
        if (generation == journalGeneration) {
            journalLoadingMore = false
            loadMoreJournalButton.markLoading(false)
        }
        return loaded
    }

    fun refreshJournal() {
        journalGeneration++
        journalListPanel.removeAll()
        journalCountsLabel.content = ""
        journalStatusRegion.showLoading()
        journalLoading = true
        journalFailed = false
        journalHasMore = false
        journalLoadingMore = false
        loadMoreJournalButton.markLoading(false)
        loadMoreJournalButton.hide()
        AppScope.launch {
            if (!fetchJournal(reset = true)) return@launch
            restoreListDepth(
                base = LEDGER_JOURNAL_BASE,
                screenCap = MASTER_DETAIL_MAX_RESTORE_PAGES,
                loadNextPage = { loadMoreJournal() },
                fallback = { journalHeading.getElement() },
            )
        }
    }
    loadMoreJournalButton.onClick { AppScope.launch { loadMoreJournal() } }
    refreshJournalFn = ::refreshJournal

    // Der Status-`select` mit „Alle Status" + drei Lebenszyklus-Werten ist ein `segmentedControl`
    // geworden: gegenseitig ausschliessend, mit Aktivzustand und `aria-pressed` (R20/R48).
    journalStatusSegmentHost.segmentedControl(
        options = listOf(null to tr("Alle")) + JournalEntryStatus.entries.map { it to journalEntryStatusLabel(it) },
        selected = journalStatusFilter,
        ariaLabel = tr("Status"),
    ) { status ->
        journalStatusFilter = status
        writeFilters()
        refreshJournal()
    }
    journalRefreshButton.onClick {
        writeFilters()
        refreshJournal()
    }
    AppScope.launch {
        journalUnits = loadLedgerUnits()
        if (journalUnits.isNotEmpty()) {
            var firstUnitEvent = true
            journalUnitHost.ledgerUnitFilter(journalUnits, ledgerChapterOnly(), initial = initialUnit) { argument ->
                // KVision fires once on subscribe with the preselected value: that is not a change.
                val synthetic = firstUnitEvent
                firstUnitEvent = false
                if (synthetic && argument == journalUnitFilter) return@ledgerUnitFilter
                journalUnitFilter = argument
                writeFilters()
                refreshJournal()
            }
            renderJournalList()
        }
    }

    var isInitialHideReversedEvent = true
    hideReversedCheck.subscribe { checked ->
        if (isInitialHideReversedEvent) {
            isInitialHideReversedEvent = false
            return@subscribe
        }
        journalHideReversed = checked
        writeFilters()
        refreshJournal()
    }

    var isInitialJournalSearchEvent = true
    journalSearchInput.subscribe { value ->
        if (isInitialJournalSearchEvent) {
            isInitialJournalSearchEvent = false
            return@subscribe
        }
        // Kein Debounce -- rein clientseitige Filterung über die bereits geladene Seite, gleiche
        // Entscheidung wie bei der Kontensuche darüber.
        journalSearchTerm = value.orEmpty()
        MasterDetailFocus.rememberText(LEDGER_JOURNAL_BASE, journalSearchTerm)
        renderJournalList()
    }
    refreshJournal()

    if (entrySlot != null && entryHost != null) {
        AppScope.launch {
            val accounts = guarded { rpcService<IAccountingService>().listLedgerAccounts(activeOnly = true) } ?: emptyList()
            val costCenters = guarded { rpcService<IAccountingService>().listCostCenters(activeOnly = true) } ?: emptyList()
            val members = guarded { rpcService<IMemberService>().listMembers() } ?: emptyList()
            val externalDonors = guarded { rpcService<IAccountingService>().listExternalDonors(activeOnly = true) } ?: emptyList()
            val settings = guarded { rpcService<IOrganizationSettingsService>().getOrganizationSettings() }
            val bookingUnits = journalUnits.ifEmpty { loadLedgerUnits() }

            if (accounts.isEmpty()) {
                root.p(tr("Noch keine aktiven Konten -- zuerst mit \"Neues Konto\" mindestens zwei Konten anlegen.")) {
                    addCssClasses("text-muted")
                }
                return@launch
            }
            val entryForm =
                collapsibleCreateForm<JournalEntryDto>(
                    actionSlot = entrySlot,
                    formHost = entryHost,
                    buttonLabel = tr("Neue Buchung"),
                    formId = "lapis-create-journal-entry",
                ) { prefill, close ->
                    val handle =
                        renderNewEntryForm(
                            this,
                            accounts,
                            costCenters,
                            members,
                            externalDonors,
                            settings?.isPoliticalParty ?: false,
                            settings?.vatEnabled ?: false,
                            settings?.isKleinunternehmer ?: false,
                            collapse = close,
                            onSaved = { refreshJournal() },
                            bookingUnits = bookingUnits,
                        )
                    prefill?.let(handle.prefill)
                    handle.snapshot
                }
            newEntryPrefill = { entry -> entryForm.open(entry) }
            duplicateRequest?.let(entryForm::open)
        }
    }
}

/**
 * Result of parsing ONE DATEV-Berater-/Mandantennummer text field -- distinguishes "field left
 * empty" ([Empty], a valid state: the number is simply not configured yet) from "field contains
 * something that is not a whole number" ([Invalid], an error the user must be told about instead
 * of silently saving `null`). `internal` (not `private`) so [LedgerScreenTest] can cover this
 * directly without a DOM harness -- same testability reasoning [toInputWithPaymentAccountMapping]'s
 * own KDoc gives.
 */
internal sealed interface DatevNumberInput {
    data object Empty : DatevNumberInput

    data class Valid(
        val value: Int,
    ) : DatevNumberInput

    data object Invalid : DatevNumberInput
}

/** See [DatevNumberInput] KDoc. Trims first so a value that is only whitespace counts as [DatevNumberInput.Empty],
 * not [DatevNumberInput.Invalid]. */
internal fun parseDatevNumberInput(raw: String?): DatevNumberInput {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) return DatevNumberInput.Empty
    val parsed = trimmed.toIntOrNull() ?: return DatevNumberInput.Invalid
    return DatevNumberInput.Valid(parsed)
}

/**
 * `internal` (not `private`) so [LedgerScreenTest] can cover the "never silently drop/reset a
 * field" contract directly -- same testability reasoning [PoliticianScreen.kt]'s own
 * `toInputWithPoliticianRankingEnabled` KDoc gives for its `internal` visibility.
 *
 * Audit-Fund M2: baut [OrganizationSettingsInput] nicht mehr selbst Feld für Feld, sondern über
 * [toInput] plus `copy(...)` der Felder, die dieser Bildschirm wirklich bearbeitet. Damit kann ein
 * NEUES Settings-Feld hier nicht mehr vergessen werden -- siehe [toInput] KDoc für die fünf
 * Vorfälle, die genau daran lagen.
 */
internal fun OrganizationSettingsDto.toInputWithPaymentAccountMapping(
    paymentBankAccountId: String?,
    paymentFeeAccountId: String?,
    contributionIncomeAccountId: String?,
    donationIncomeAccountId: String?,
    eventIncomeAccountId: String?,
    eventIncomeSphere: GemeinnuetzigkeitSphere,
    datevBeraterNummer: Int?,
    datevMandantNummer: Int?,
    travelExpenseAccountId: String?,
    volunteerAllowanceAccountId: String?,
    receivablesAccountId: String?,
    payablesAccountId: String?,
) = toInput().copy(
    // Genau die Felder, die die "Kontenzuordnung Zahlungsverkehr"-Sektion dieses Bildschirms selbst
    // bearbeitet (eigene Selects/Textfelder). Alles andere -- inklusive `isKleinunternehmer` und
    // `receivableDunningEnabled`, die hier KEIN Formularfeld haben -- kommt unverändert aus [toInput].
    paymentBankAccountId = paymentBankAccountId,
    paymentFeeAccountId = paymentFeeAccountId,
    contributionIncomeAccountId = contributionIncomeAccountId,
    donationIncomeAccountId = donationIncomeAccountId,
    eventIncomeAccountId = eventIncomeAccountId,
    eventIncomeSphere = eventIncomeSphere,
    datevBeraterNummer = datevBeraterNummer,
    datevMandantNummer = datevMandantNummer,
    travelExpenseAccountId = travelExpenseAccountId,
    volunteerAllowanceAccountId = volunteerAllowanceAccountId,
    receivablesAccountId = receivablesAccountId,
    payablesAccountId = payablesAccountId,
)

// ============================================================================================
// Accounts (Kontenplan)
// ============================================================================================

/**
 * Reines, DOM-unabhaengiges Filter-Praedikat der Kontenplan-Live-Suche -- testbar ohne
 * Rendering-Harness (analog [filterDocuments] in `DocumentsScreen.kt`).
 *
 * Gesucht wird ueber **Kontonummer UND Kontoname**, weil beide Zugriffswege real vorkommen: wer den
 * SKR42 kennt, tippt "4200"; wer ihn nicht kennt, tippt "Spenden". `accountNumber` ist ein `String`
 * (nicht `Int`), Teiltreffer wie "42" auf "4200" funktionieren deshalb ohne Sonderbehandlung.
 *
 * `ignoreCase = true`: der Gelegenheitsnutzer (Schatzmeister, einmal im Monat) tippt nicht auf
 * Grossschreibung.
 */
internal fun filterLedgerAccounts(
    accounts: List<LedgerAccountDto>,
    query: String,
): List<LedgerAccountDto> {
    val trimmed = query.trim()
    if (trimmed.isEmpty()) return accounts
    return accounts.filter {
        it.accountNumber.contains(trimmed, ignoreCase = true) || it.name.contains(trimmed, ignoreCase = true)
    }
}

/** Sortierschlüssel der Kontenliste (Welle V1.4.26 / W2) -- die drei Spalten, die eine Ordnung tragen. */
internal const val ACCOUNT_SORT_NUMBER = "accountNumber"
internal const val ACCOUNT_SORT_NAME = "name"
internal const val ACCOUNT_SORT_TYPE = "type"

/**
 * Clientseitige Sortierung der VOLLSTÄNDIG geladenen Kontenliste -- pur und testbar (siehe
 * `LedgerScreenTest`). Kontonummern werden als **Text** verglichen, nicht als Zahl: ein SKR42-Konto ist
 * eine Kontonummer, keine Menge, und kann führende Nullen tragen (`0400`) -- eine numerische Sortierung
 * würde `0400` und `400` zusammenwerfen und bei nicht rein numerischen Nummern gar nicht greifen. Der
 * Typ wird über sein übersetztes Label sortiert, damit die Reihenfolge der Sprache des Lesers folgt und
 * nicht der Deklarationsreihenfolge des Enums. Sekundärschlüssel ist immer die Kontonummer, damit die
 * Ordnung bei gleichen Werten stabil bleibt.
 */
internal fun sortLedgerAccounts(
    accounts: List<LedgerAccountDto>,
    sort: SortState,
): List<LedgerAccountDto> {
    val byKey: Comparator<LedgerAccountDto> =
        when (sort.key) {
            ACCOUNT_SORT_NAME -> compareBy(String.CASE_INSENSITIVE_ORDER) { it.name }
            ACCOUNT_SORT_TYPE -> compareBy(String.CASE_INSENSITIVE_ORDER) { ledgerAccountTypeLabel(it.type) }
            else -> compareBy(String.CASE_INSENSITIVE_ORDER) { it.accountNumber }
        }
    val comparator = byKey.thenBy(String.CASE_INSENSITIVE_ORDER) { it.accountNumber }
    return accounts.sortedWith(if (sort.direction == SortDirection.ASC) comparator else comparator.reversed())
}

/**
 * Spalten der Kontenliste / Kartenliste. Konto (Nummer · Name) ist die Identität der Zeile und damit der
 * Kartentitel; es ist nach Nummer sortierbar, weil das die Ordnung ist, in der ein Schatzmeister einen
 * Kontenplan liest. Der Name bekommt eine eigene, alphabetisch sortierbare Spalte -- vorher steckte er
 * mit der Nummer in einer Zelle und war damit gar nicht sortierbar.
 */
private fun ledgerAccountColumns(): List<DataColumn<LedgerAccountDto>> =
    listOf(
        DataColumn(
            title = tr("Konto"),
            primary = true,
            sortKey = ACCOUNT_SORT_NUMBER,
            cell = { container, account ->
                container.recordLink(gettext("%1 · %2", account.accountNumber, account.name), LEDGER_ACCOUNTS_BASE, account.id)
            },
        ),
        textColumn(title = tr("Name"), sortKey = ACCOUNT_SORT_NAME) { account: LedgerAccountDto -> account.name },
        DataColumn(
            title = tr("Typ"),
            sortKey = ACCOUNT_SORT_TYPE,
            cell = { container, account ->
                container.typeBadge(ledgerAccountTypeLabel(account.type), ledgerAccountTypeColor(account.type))
            },
        ),
        DataColumn(
            title = tr("Status"),
            cell = { container, account -> container.activeStatusBadge(account.active) },
        ),
        textColumn(title = tr("Details")) { account: LedgerAccountDto -> ledgerAccountMetaText(account) },
    )

/** Die Meta-Zeile eines Kontos („Kontenklasse 4 · Kasse") -- pur, siehe `LedgerScreenTest`. */
internal fun ledgerAccountMetaText(account: LedgerAccountDto): String {
    val metaParts = mutableListOf(gettext("Kontenklasse %1", account.accountClass))
    account.reserveType?.let { metaParts.add(reserveTypeLabel(it)) }
    if (account.isCashRegister) metaParts.add(gettext("Kasse"))
    return metaParts.joinToString(" · ")
}

/**
 * Zeilenaktionen der Kontenliste. Rollen-Gate (`canManage`) und Statusbedingung (`account.active`) sowie
 * der Bestätigungsdialog sind gegenüber der Welle vom 2026-09-18 unverändert.
 *
 * Design-Team-Welle 2026-09-18: vorher zwei Volltext-Knoepfe in einem `flex-wrap`-hPanel,
 * die in der schmalen Aktionsspalte untereinander umbrachen und jede Kontenzeile auf zwei
 * Knopfhoehen aufblaehten. Jetzt Icon-Knoepfe nebeneinander -- Tooltip/`aria-label` tragen
 * die Bedeutung (siehe `DataScreenLayout.tableActionButton` KDoc zu Don Normans Einwand).
 */
private fun Container.renderAccountActions(
    account: LedgerAccountDto,
    onChanged: () -> Unit,
) {
    if (!account.active) return
    val actionRow = tableActionGroup()
    val deactivateButton = actionRow.tableActionButton(ActionIcon.REVOKE, tr("Deaktivieren"), ButtonStyle.OUTLINEDANGER)
    deactivateButton.onClick {
        confirmDialog(
            title = tr("Konto deaktivieren"),
            message =
                gettext(
                    "\"%1 · %2\" wirklich deaktivieren? Bestehende Buchungen bleiben erhalten, das Konto steht " +
                        "aber für neue Buchungen nicht mehr zur Verfügung.",
                    account.accountNumber,
                    account.name,
                ),
            confirmLabel = tr("Deaktivieren"),
        ) {
            // Der Zeilenknopf sperrt sich für die Dauer des Aufrufs (vorher `runGuardedAction(null)`: ein Schutz nur über die Einmal-Sperre des Dialogs).
            runGuardedAction(deactivateButton) {
                val result = guarded { rpcService<IAccountingService>().deactivateLedgerAccount(account.id) }
                if (result != null) {
                    notifyInfo(tr("Konto wurde deaktiviert."))
                    onChanged()
                }
            }
        }
    }
}

/**
 * D11: `reserveType`/`isCashRegister` are disabled-not-hidden and reset when [type] leaves the
 * Kontotyp they apply to, kept live via the account-type select's `.subscribe { }` -- the initial
 * state is additionally applied once right after wiring, so the form starts consistent regardless
 * of whether `subscribe` itself fires immediately on subscription.
 */
internal fun renderAccountCreationForm(
    root: SimplePanel,
    collapse: ((saved: Boolean) -> Unit)? = null,
    onCreated: () -> Unit,
): FormSnapshot {
    val typeOptions = LedgerAccountType.entries.map { it.name to ledgerAccountTypeLabel(it) }
    val form = root.lapisForm()
    val numberField = form.textField(label = tr("Kontonummer (SKR42)"), required = true)
    val nameField = form.textField(label = tr("Name"), required = true)
    // Die Grenze steht als Platzhalter im Hinweis, nie im msgid (W4c): eine Konstante im msgid sagte sie in acht Katalogen.
    val classField =
        form.textField(
            label = tr("Kontenklasse"),
            required = true,
            hint = tr("Erste Ziffer der Kontonummer."),
            rule = { FormRules.intInRange(it, min = 0, max = 9) },
        )
    val typeField =
        form.selectField(label = tr("Kontotyp"), options = typeOptions, value = LedgerAccountType.ASSET.name, required = true)
    val reserveOptions = listOf("" to tr("-- keine Rücklage --")) + ReserveType.entries.map { it.name to reserveTypeLabel(it) }
    val reserveField =
        form.selectField(
            label = tr("Rücklagenart"),
            options = reserveOptions,
            value = "",
            hint = tr("Nur bei Kontotyp „Eigenkapitalkonto\" wählbar."),
        )
    val cashField =
        form.checkField(label = tr("Kasse (Kassenbuch-fähig)"), hint = tr("Nur bei Kontotyp „Aktivkonto\" wählbar."))

    // D11: gesperrt-statt-versteckt, und zurückgesetzt, sobald der Kontotyp verlassen wird. Werte laufen über LapisField, nie am
    // Control vorbei (`setValue` / `reset` räumen auch einen stehenden Fehler).
    fun applyTypeGating(typeValue: String?) {
        val isEquity = typeValue == LedgerAccountType.EQUITY.name
        val isAsset = typeValue == LedgerAccountType.ASSET.name
        (reserveField.control as Select).disabled = !isEquity
        if (!isEquity) {
            reserveField.setValue("")
            reserveField.validate(force = false)
        }
        (cashField.control as CheckBox).disabled = !isAsset
        if (!isAsset) cashField.reset()
    }
    applyTypeGating(typeField.value)
    typeField.subscribe { applyTypeGating(it) }

    val createButton = newActionButton(ActionIcon.ADD, tr("Konto anlegen"), ButtonStyle.PRIMARY)
    form.buttons(primary = createButton, cancel = collapse?.let { collapseCancelButton(it) })
    createButton.onClick {
        form.submit(createButton) {
            val accountNumber = numberField.value.trim()
            val name = nameField.value.trim()
            val accountClass = classField.value.trim().toInt()
            val type = LedgerAccountType.valueOf(typeField.value)
            val reserveType =
                if (type == LedgerAccountType.EQUITY) {
                    reserveField.value.takeIf { it.isNotBlank() }?.let { ReserveType.valueOf(it) }
                } else {
                    null
                }
            val isCashRegister = type == LedgerAccountType.ASSET && (cashField.control as CheckBox).value
            val result =
                guarded {
                    rpcService<IAccountingService>().createLedgerAccount(
                        LedgerAccountInput(
                            accountNumber = accountNumber,
                            name = name,
                            accountClass = accountClass,
                            type = type,
                            active = true,
                            reserveType = reserveType,
                            isCashRegister = isCashRegister,
                        ),
                    )
                }
            if (result != null) {
                notifySuccess(gettext("Konto \"%1 · %2\" wurde angelegt.", accountNumber, name))
                numberField.reset()
                nameField.reset()
                classField.reset()
                reserveField.setValue("")
                cashField.reset()
                onCreated()
                collapse?.invoke(true)
            }
        }
    }
    return form.snapshot()
}

// ============================================================================================
// Account drill-down: Hauptbuch (general ledger) / Kassenbuch (cash book)
// ============================================================================================

/** V1.9.355: the page of one ledger account (`/ledger/accounts/:id`): general ledger / cash book. */
internal fun renderLedgerAccountDetailScreen(
    container: SimplePanel,
    id: String,
) {
    container.detailPage(
        listRoute = ledgerListRoute(LedgerTab.ACCOUNTS),
        load = { rpcService<IAccountingService>().listLedgerAccounts(activeOnly = false).firstOrNull { it.id == id } },
    ) { body, account ->
        body.pageHeader(sanitizeUntrustedI18nText(gettext("%1 · %2", account.accountNumber, account.name)))
        renderAccountDrillDown(body.vPanel(spacing = 10), account)
    }
}

/**
 * V1.9.355: the page of one journal entry (`/ledger/journal/:id`). Booking a draft reloads the page; "Als neuen Entwurf duplizieren" goes to
 * the journal tab, which opens the prefilled form there.
 */
internal fun renderLedgerJournalDetailScreen(
    container: SimplePanel,
    id: String,
) {
    val canBook = AppState.hasRole(AccountRole.TREASURER, AccountRole.ADMIN) || ledgerChapterOnly()
    var section: DataSection? = null
    section =
        container.detailPage(
            listRoute = ledgerListRoute(LedgerTab.JOURNAL),
            load = { rpcService<IAccountingService>().getJournalEntry(id) },
        ) { body, entry ->
            body.pageHeader(sanitizeUntrustedI18nText(entry.description))
            renderJournalEntryDetailBody(body, entry, canBook, onChanged = { section?.reload() }) { duplicate ->
                pendingJournalDuplicate = duplicate
                navigateTo(ledgerListRoute(LedgerTab.JOURNAL))
            }
        }
}

/** D10: the Kassenbuch toggle is entirely ABSENT (not disabled) unless [LedgerAccountDto
 * .isCashRegister] -- `getKassenbuch` rejects a non-cash-register account with a
 * `ConflictException` server-side, and this screen must never offer a call the server will reject. */
private fun renderAccountDrillDown(
    panel: SimplePanel,
    account: LedgerAccountDto,
) {
    panel.removeAll()
    val headerRow = panel.hPanel(spacing = 8) { addCssClasses("align-items-center") }
    headerRow.div(gettext("%1 · %2", account.accountNumber, account.name)) { addCssClasses("flex-grow-1 fw-bold") }
    headerRow.typeBadge(ledgerAccountTypeLabel(account.type), ledgerAccountTypeColor(account.type))
    account.reserveType?.let { headerRow.typeBadge(reserveTypeLabel(it), reserveTypeColor(it)) }
    headerRow.activeStatusBadge(account.active)

    val toggleRow = panel.hPanel(spacing = 8)
    val hauptbuchButton = toggleRow.button(tr("Hauptbuch"), style = ButtonStyle.OUTLINEPRIMARY)
    val kassenbuchButton = if (account.isCashRegister) toggleRow.button(tr("Kassenbuch"), style = ButtonStyle.OUTLINEPRIMARY) else null
    val contentPanel = panel.vPanel(spacing = 8)

    // V1.9.289 (R4a): the units are loaded once; the views get the filter "Gliederung" as soon as there are any
    var units: List<RegionalChapterRefDto> = emptyList()
    var showingKassenbuch = false

    fun showHauptbuch() {
        showingKassenbuch = false
        contentPanel.removeAll()
        renderHauptbuchView(contentPanel, account, units)
    }

    fun showKassenbuch() {
        showingKassenbuch = true
        contentPanel.removeAll()
        renderKassenbuchView(contentPanel, account, units)
    }
    hauptbuchButton.onClick { showHauptbuch() }
    kassenbuchButton?.onClick { showKassenbuch() }
    showHauptbuch()
    AppScope.launch {
        units = loadLedgerUnits()
        if (units.isNotEmpty()) {
            if (showingKassenbuch) showKassenbuch() else showHauptbuch()
        }
    }
}

internal fun renderHauptbuchView(
    panel: SimplePanel,
    account: LedgerAccountDto,
    units: List<RegionalChapterRefDto> = emptyList(),
) {
    var unitFilter: String? = null
    lateinit var reloadSection: () -> Unit
    panel.ledgerUnitFilter(units, ledgerChapterOnly()) { argument ->
        unitFilter = argument
        reloadSection()
    }
    val filterControls = panel.dateRangeFilter(fromLabel = tr("Von"), toLabel = tr("Bis"))
    panel.div(gettext("Format: %1", localeDatePattern())) { addCssClasses("text-muted small") }
    val loadButton = panel.button(tr("Laden"), style = ButtonStyle.OUTLINESECONDARY)
    // Welle V1.4.27 (W3): dataSection instead of a stuck "Wird geladen ..." when the load fails.
    val section =
        panel.dataSection<GeneralLedgerDto>(
            isEmpty = { false },
            load = {
                guarded {
                    rpcService<IAccountingService>().getGeneralLedgerAccount(
                        account.id,
                        filterControls.parseFrom(),
                        filterControls.parseTo(),
                        unitFilter,
                    )
                }
            },
            render = { body, ledger -> renderHauptbuchLines(body, ledger) },
        )
    reloadSection = { section.reload() }
    loadButton.onClick { section.reload() }
    section.reload()
}

private val HAUPTBUCH_HEADERS =
    listOf(
        TableHeader(title = tr("Datum")),
        TableHeader(title = tr("Beschreibung")),
        TableHeader(title = tr("Soll"), numeric = true),
        TableHeader(title = tr("Haben"), numeric = true),
        TableHeader(title = tr("Saldo"), numeric = true),
    )

/**
 * The Hauptbuch as a DOCUMENT (Welle V1.4.27, W3): a [reportTable] with the running balance -- a row means
 * nothing without its neighbours, so no sort, no card list. Opening and closing balance are balance rows.
 */
internal fun renderHauptbuchLines(
    linesPanel: Container,
    ledger: GeneralLedgerDto,
) {
    // The account header ("1200 · Bank" + badges) stands right above: the caption stays the table's accessible name
    // but is not shown a second time (audit MINOR-2).
    val report =
        linesPanel.reportTable(
            caption = gettext("%1 · %2", ledger.accountNumber, ledger.name),
            headers = HAUPTBUCH_HEADERS,
            captionVisible = false,
            stickyFirstColumn = true,
        )
    report.reportRows(generalLedgerRows(ledger), HAUPTBUCH_HEADERS)
}

internal fun renderKassenbuchView(
    panel: SimplePanel,
    account: LedgerAccountDto,
    units: List<RegionalChapterRefDto> = emptyList(),
) {
    var unitFilter: String? = null
    lateinit var reloadSection: () -> Unit
    panel.ledgerUnitFilter(units, ledgerChapterOnly()) { argument ->
        unitFilter = argument
        reloadSection()
    }
    val filterControls = panel.dateRangeFilter(fromLabel = tr("Von"), toLabel = tr("Bis"))
    panel.div(gettext("Format: %1", localeDatePattern())) { addCssClasses("text-muted small") }
    val loadButton = panel.button(tr("Laden"), style = ButtonStyle.OUTLINESECONDARY)
    val section =
        panel.dataSection<KassenbuchDto>(
            isEmpty = { false },
            load = {
                guarded {
                    rpcService<IAccountingService>().getKassenbuch(
                        account.id,
                        filterControls.parseFrom(),
                        filterControls.parseTo(),
                        unitFilter,
                    )
                }
            },
            render = { body, kassenbuch -> renderKassenbuchLines(body, kassenbuch) },
        )
    reloadSection = { section.reload() }
    loadButton.onClick { section.reload() }
    section.reload()
}

private val KASSENBUCH_HEADERS =
    listOf(
        TableHeader(title = tr("Nr.")),
        TableHeader(title = tr("Gliederung")),
        TableHeader(title = tr("Datum")),
        TableHeader(title = tr("Beschreibung")),
        TableHeader(title = tr("Beleg")),
        TableHeader(title = tr("Einnahme"), numeric = true),
        TableHeader(title = tr("Ausgabe"), numeric = true),
        TableHeader(title = tr("Saldo"), numeric = true),
    )

/** The Kassenbuch as a document: **Nr.** is the GoBD sequence, so the table is rendered in server order, never sorted. */
internal fun renderKassenbuchLines(
    linesPanel: Container,
    kassenbuch: KassenbuchDto,
) {
    val report =
        linesPanel.reportTable(
            caption = gettext("%1 · %2", kassenbuch.accountNumber, kassenbuch.name),
            headers = KASSENBUCH_HEADERS,
            captionVisible = false,
            stickyFirstColumn = true,
        )
    report.reportRows(kassenbuchRows(kassenbuch), KASSENBUCH_HEADERS)
}

// ============================================================================================
// Journal (Grundbuch): list, detail, posting/duplicate actions
// ============================================================================================

/** Sortierschlüssel der Journal-Liste (Welle V1.4.26 / W2). */
internal const val JOURNAL_SORT_DATE = "entryDate"

/** V1.9.393: entries per page of the journal. */
internal const val JOURNAL_PAGE_SIZE = 100
internal const val JOURNAL_SORT_DESCRIPTION = "description"

/** Erster Klick auf „Datum" zeigt die neuesten Buchungen zuerst; jede andere Spalte beginnt aufsteigend. */
private val JOURNAL_SORT_OPTIONS =
    SortOptions(
        allowUnsorted = false,
        firstDirection = { key -> if (key == JOURNAL_SORT_DATE) SortDirection.DESC else SortDirection.ASC },
    )

/** Clientseitige Suche über die geladene Journal-Seite (pur, siehe `LedgerScreenTest`): Beschreibung. */
internal fun filterJournalEntries(
    entries: List<JournalEntryDto>,
    search: String,
): List<JournalEntryDto> {
    val term = search.trim()
    if (term.isEmpty()) return entries
    return entries.filter { it.description.contains(term, ignoreCase = true) }
}

/** V1.9.393: the server order a sort asks for -- oldest first only for the ascending date sort. */
internal fun journalWantsOldestFirst(sort: SortState): Boolean = sort.key == JOURNAL_SORT_DATE && sort.direction == SortDirection.ASC

/**
 * V1.9.393: `true` when the pages on screen are from the wrong end of the journal for [next]. Only a change of the DATE direction reloads;
 * sorting by description keeps the loaded rows and sorts them on the client.
 */
internal fun journalSortNeedsReload(
    next: SortState,
    loadedOldestFirst: Boolean,
): Boolean = next.key == JOURNAL_SORT_DATE && journalWantsOldestFirst(next) != loadedOldestFirst

/**
 * Clientseitige Sortierung der geladenen Journal-Seite -- pur und testbar (siehe `LedgerScreenTest`).
 * Sekundärschlüssel ist immer das Buchungsdatum, damit die Ordnung bei gleichen Beschreibungen stabil
 * bleibt. Das Datum wird über seine ISO-Textform verglichen (`LocalDate.toString()` ist `JJJJ-MM-TT` und
 * damit lexikografisch = chronologisch) -- so braucht diese reine Funktion keine Datumsarithmetik.
 */
internal fun sortJournalEntries(
    entries: List<JournalEntryDto>,
    sort: SortState,
): List<JournalEntryDto> {
    val byKey: Comparator<JournalEntryDto> =
        when (sort.key) {
            JOURNAL_SORT_DESCRIPTION -> compareBy(String.CASE_INSENSITIVE_ORDER) { it.description }
            else -> compareBy { it.entryDate.toString() }
        }
    val comparator = byKey.thenBy { it.entryDate.toString() }
    return entries.sortedWith(if (sort.direction == SortDirection.ASC) comparator else comparator.reversed())
}

/**
 * „Noch keine Daten" der Journal-Liste, getrennt nach dem Ausschnitt, den der Leser gewählt hat (R41):
 * ein leeres Journal ist eine andere Aussage als „in diesem Zeitraum" oder „mit diesem Status". Pur,
 * siehe `LedgerScreenTest`.
 */
internal fun journalEmptyText(
    status: JournalEntryStatus?,
    hasDateRange: Boolean,
): String =
    when {
        status != null && hasDateRange ->
            gettext("Keine Buchung mit dem Status \"%1\" im gewählten Zeitraum.", journalEntryStatusLabel(status))
        status != null -> gettext("Keine Buchung mit dem Status \"%1\".", journalEntryStatusLabel(status))
        hasDateRange -> gettext("Keine Buchungen im gewählten Zeitraum.")
        else -> gettext("Noch keine Buchungen erfasst.")
    }

/**
 * Die Meta-Zeile einer Buchung („01.03.2026 · 2 Buchungszeilen · erfasst von …") -- pur, siehe
 * `LedgerSortAndEmptyStateTest`.
 *
 * Deliberately shows a posting-line COUNT, not a Σ amount -- the plan's own suggested "Σamount"
 * column would require this screen to sum already-persisted [Decimal] figures purely for a
 * read-only list display, which is exactly the kind of client-side re-derivation of backend-owned
 * monetary data this wave's brief warns against (see file KDoc). [sumPostingLines] intentionally
 * stays scoped to the pre-submission confirm dialog, where the sum is the whole point of the step,
 * not an incidental display convenience.
 */
internal fun journalEntryMetaText(entry: JournalEntryDto): String {
    val postingsCount = entry.postings.size
    val postingsNoun = if (postingsCount == 1) gettext("1 Buchungszeile") else gettext("%1 Buchungszeilen", postingsCount)
    return gettext("%1 · %2 · erfasst von %3", formatDate(entry.entryDate), postingsNoun, entry.createdByDisplayName)
}

/**
 * Spalten der Journal-Liste / Kartenliste. Die Beschreibung ist die Identität der Buchung (Kartentitel);
 * das Buchungsdatum bekommt eine eigene, sortierbare Spalte -- vorher steckte es in der Meta-Zelle und war
 * damit weder sortierbar noch als Datum erkennbar. Die Aktion ist ein Icon-Knopf statt des vorherigen
 * Volltext-Knopfes „Details anzeigen" in der Tabellenzeile (R38).
 */
private fun journalEntryColumns(
    showUnit: Boolean = false,
    depth: (() -> Int)? = null,
): List<DataColumn<JournalEntryDto>> =
    listOfNotNull(
        DataColumn(
            title = tr("Buchung"),
            primary = true,
            sortKey = JOURNAL_SORT_DESCRIPTION,
            cell = { container, entry ->
                // The list shows UUIDs shortened; the full text stays in the title and in the detail page.
                val full = sanitizeUntrustedI18nText(entry.description)
                container.recordLink(abbreviateUuids(full), LEDGER_JOURNAL_BASE, entry.id, depth = depth).title = full
            },
        ),
        dateColumn(title = tr("Datum"), numeric = true, sortKey = JOURNAL_SORT_DATE) { entry: JournalEntryDto -> entry.entryDate },
        DataColumn(
            title = tr("Status"),
            cell = { container, entry ->
                container.statusBadge(journalEntryStatusLabel(entry.status), journalEntryStatusColor(entry.status))
                renderPairBadge(container, entry)
            },
        ),
        if (showUnit) {
            DataColumn(
                title = tr("Gliederung"),
                cell = { container, entry -> container.untrustedSpan(ledgerUnitLabel(entry), className = "small") },
            )
        } else {
            null
        },
        DataColumn(
            title = tr("Details"),
            cell = { container, entry -> container.cellText(journalEntryMetaText(entry), "text-muted small") },
        ),
    )

/**
 * D1: the lifecycle caption states the irreversibility difference in plain text beneath the header
 * (the [statusBadge] pill itself stays terse, per that design decision).
 */
internal fun renderJournalEntryDetailBody(
    panel: SimplePanel,
    entry: JournalEntryDto,
    canManage: Boolean,
    onChanged: () -> Unit,
    onDuplicate: (JournalEntryDto) -> Unit,
) {
    val headerRow = panel.hPanel(spacing = 8) { addCssClasses("align-items-center") }
    headerRow.untrustedCardTitle(entry.description)
    headerRow.statusBadge(journalEntryStatusLabel(entry.status), journalEntryStatusColor(entry.status))

    val caption =
        if (entry.status == JournalEntryStatus.DRAFT) {
            gettext(
                "Entwurf von %1 am %2 -- noch nicht Teil offizieller Berichte.",
                entry.createdByDisplayName,
                formatSystemDateTime(entry.createdAt),
            )
        } else {
            gettext("Gebucht am %1 von %2 -- unveränderlich.", formatSystemDateTime(entry.postedAt!!), entry.createdByDisplayName)
        }
    panel.div(caption) { addCssClasses("text-muted small") }
    panel.div(gettext("Datum: %1", formatDate(entry.entryDate))) { addCssClasses("text-muted small") }
    entry.voucherReference?.let { panel.div(gettext("Beleg: %1", it)) { addCssClasses("text-muted small") } }

    renderDonorInfo(panel, entry)

    renderPostingsTable(panel, entry.postings)

    renderReversalSection(panel, entry, canManage, onChanged)

    if (entry.status == JournalEntryStatus.DRAFT && canManage) {
        // D3: the no-edit-draft gap -- `saveDraftEntry`/`postDraftEntry` offer no update/delete
        // path, so a wrong draft can only be superseded, never corrected in place.
        val callout = panel.vPanel(spacing = 4) { addCssClasses("alert alert-light border") }
        callout.div(
            tr(
                "Entwürfe können nicht nachträglich geändert oder gelöscht werden. Ist dieser Entwurf " +
                    "fehlerhaft, nutzen Sie „Als neuen Entwurf duplizieren\" unten, um eine korrigierte Kopie zu " +
                    "erstellen, und lassen Sie diesen Entwurf ungebucht liegen.",
            ),
        )

        val actionRow = panel.hPanel(spacing = 8)
        val postButton = actionRow.button(tr("Buchen"), style = ButtonStyle.PRIMARY)
        // Mounted empty: a live region that only appears together with its text is not announced.
        val refusal = panel.vPanel(spacing = 4) { setAttribute("role", "alert") }

        fun confirmPosting() {
            postingConfirmDialog(entry.entryDate, entry.description, entry.voucherReference, postingDtosToDisplay(entry.postings)) {
                // The confirm modal hides on the first click of "Endgültig buchen" (one-shot, see [postingConfirmDialog]), which
                // removes its backdrop and leaves this now-stale detail view's "Buchen" button clickable again while the RPC call
                // is still in flight -- `runGuardedAction` locks it for the round trip. `postDraftEntry` itself is idempotent
                // (status-checked server-side), so this is defense in depth against a confusing double toast.
                runGuardedAction(postButton) {
                    val result = guarded { rpcService<IAccountingService>().postDraftEntry(entry.id) }
                    if (result != null) {
                        notifySuccess(tr("Buchung wurde gebucht."))
                        onChanged()
                    }
                }
            }
        }
        postButton.onClick {
            if (!entry.voucherReference.isNullOrBlank()) {
                confirmPosting()
                return@onClick
            }
            // V0.63.1: a draft without voucher number on a cash account can never be posted, and drafts cannot be edited.
            runGuardedAction(postButton) {
                val accounts =
                    guarded { rpcService<IAccountingService>().listLedgerAccounts(activeOnly = false) } ?: return@runGuardedAction
                val problem =
                    journalVoucherProblem(
                        voucherReference = entry.voucherReference,
                        postingAccountIds = entry.postings.map { it.ledgerAccountId },
                        accounts = accounts,
                    )
                refusal.removeAll()
                if (problem == null) {
                    confirmPosting()
                } else {
                    refusal.div(problem) { addCssClasses("text-danger") }
                    refusal.div(
                        tr(
                            "Entwürfe lassen sich nicht ändern: Duplizieren Sie diesen Entwurf und tragen Sie die " +
                                "Belegnummer in der Kopie ein.",
                        ),
                    ) { addCssClasses("text-muted small") }
                }
            }
        }
        val duplicateButton =
            actionRow.actionButton(
                ActionIcon.COPY,
                tr("Als neuen Entwurf duplizieren"),
                style = ButtonStyle.OUTLINESECONDARY,
            )
        duplicateButton.onClick { onDuplicate(entry) }
    }
}

private fun renderDonorInfo(
    panel: SimplePanel,
    entry: JournalEntryDto,
) {
    val label =
        when {
            entry.donorMemberId != null -> gettext("Spender: Mitglied %1", entry.donorMemberDisplayName)
            entry.externalDonorId != null -> gettext("Spender: %1 (extern)", entry.externalDonorDisplayName)
            entry.donorCategory == DonorCategory.ANONYMOUS -> tr("Spender: ausdrücklich anonym")
            else -> null
        }
    if (label != null) {
        val row = panel.hPanel(spacing = 8) { addCssClasses("align-items-center") }
        // Security audit follow-up (untrusted-text sanitization gaps): label carries
        // entry.donorMemberDisplayName/externalDonorDisplayName, member-/donor-controlled free text composed
        // into a gettext(...) string above -- sanitize the whole composed result before rendering.
        row.div(sanitizeUntrustedI18nText(label)) { addCssClasses("flex-grow-1") }
        entry.donorCategory?.let { row.typeBadge(donorCategoryLabel(it), donorCategoryColor(it)) }
    }

    // D3: receipt route requires a POSTED entry with a member-attributed donor (external-donor-only
    // or anonymous entries have no `/api/mailmerge/donations/{id}/receipt.pdf` route to link to).
    // V1.9.400: a donation in a collective receipt gets no second (individual) receipt, only the sentence.
    val collective = entry.receiptStatus?.takeIf { it.kind == DonationReceiptKind.COLLECTIVE }
    // V1.9.404: neither half of a reversal pair gets a receipt (the server refuses it too).
    val paired = entry.reversedByEntryId != null || entry.reversalOfEntryId != null
    if (paired && label != null) {
        panel.div(tr("Storniert – keine Spendenbescheinigung.")) { addCssClasses("text-muted small") }
    } else if (paired) {
        return
    } else if (collective != null) {
        panel.div(collectiveReceiptSentence(collective)) { addCssClasses("text-muted small") }
    } else if (entry.status == JournalEntryStatus.POSTED && entry.donorMemberId != null) {
        val actionRow = panel.hPanel(spacing = 8) { addCssClasses("align-items-center") }
        actionRow.link(tr("Spendenbescheinigung (PDF)"), url = MailmergeHttp.receiptUrl(entry.id), target = "_blank")
        val outcomePanel = panel.vPanel(spacing = 2)

        // D5/D7: postal dispatch trigger next to the PDF link, same TREASURER/BOARD/ADMIN tier as
        // the route itself -- fetched once here rather than threaded down from the caller, since
        // this block only exists for a POSTED entry with a donor attribution in the first place.
        actionRow.renderPostalMailGate { host ->
            val postalButton = host.actionButton(ActionIcon.SEND, tr("Per Post versenden"), style = ButtonStyle.OUTLINEDANGER)
            postalButton.onClick {
                postalDispatchConfirmDialog(
                    caption = tr("Spendenbescheinigung per Post versenden"),
                    recipientDisplayName = entry.donorMemberDisplayName ?: entry.donorMemberId.orEmpty(),
                    documentLabel = gettext("Spendenbescheinigung %1", formatDate(entry.entryDate)),
                ) {
                    outcomePanel.removeAll()
                    runGuardedAction(postalButton) {
                        val result = guarded { rpcService<IPostalMailService>().dispatchSpendenbescheinigungByPost(entry.id) }
                        if (result != null) {
                            if (result.status == PostalDeliveryStatus.SENT) {
                                notifySuccess(gettext("Brief an %1 wurde an Letterxpress übergeben.", result.recipientDisplayName))
                            } else {
                                notifyError(tr("Postversand fehlgeschlagen."))
                            }
                            outcomePanel.renderPostalDispatchOutcome(result)
                        }
                    }
                }
            }
        }
    }
}

/**
 * D8: two-column Soll/Haben layout -- the amount lands in exactly one of the two columns per its
 * [PostingDto.side], never a single "Betrag" column plus a side badge.
 *
 * Audit V1.4.27 (E): a [reportTable], not a `dataTable`. The posting lines of an entry are a DOCUMENT (the
 * Soll/Haben pairing only makes sense across the rows, the order is the order of the entry) and
 * `renderPostingConfirmTable` / the audit log's snapshot show the very same lines as a report table -- one grammar
 * for the same object; a `dataTable` here turned unconditionally into a card list below 768 px. The caption
 * ("Buchungszeilen") names the table, so the detail view has no heading of its own above it.
 */
internal fun renderPostingsTable(
    panel: Container,
    postings: List<PostingDto>,
) {
    if (postings.isEmpty()) {
        panel.p(tr("Keine Buchungszeilen.")) { addCssClasses("text-muted") }
        return
    }
    val report = panel.reportTable(caption = tr("Buchungszeilen"), headers = JOURNAL_POSTING_HEADERS, stickyFirstColumn = true)
    report.reportRows(journalPostingRows(postings), JOURNAL_POSTING_HEADERS)
}

private val JOURNAL_POSTING_HEADERS =
    listOf(
        TableHeader(title = tr("Konto")),
        TableHeader(title = tr("Soll"), numeric = true),
        TableHeader(title = tr("Haben"), numeric = true),
        TableHeader(title = tr("Sphäre")),
        TableHeader(title = tr("Kostenstelle")),
        // Welle V1.4.13 "USt-Voranmeldung" -- Text, nie eine Farbe (siehe vatRateLabel KDoc).
        // Bewusst ohne Betrag zusaetzlich -- der Betrag oben ist BRUTTO inkl. USt, siehe
        // NonprofitComplianceReportsScreen.kt fuer den ausdruecklichen Brutto-Hinweis.
        TableHeader(title = tr("USt")),
    )

// ============================================================================================
// New Journal entry form (posting-lines editor + D13 donor block)
// ============================================================================================

private class PostingLineRow(
    val panel: SimplePanel,
    val accountSelect: Select,
    val sideSelect: Select,
    val amountInput: Text,
    val sphereSelect: Select,
    val costCenterSelect: Select,
    /** Welle V1.4.13 -- `null` when USt is not usable for this organization (`!vatEnabled ||
     *  isKleinunternehmer`), matching the server's own [VatRate.UNCLASSIFIED] normalization for
     *  that case (`AccountingService.insertJournalEntry`'s `vatActive` gate). */
    val vatRateSelect: Select?,
    /** V1.4.30 (W4c): alle Felder dieser Zeile in Rendering-Reihenfolge -- der Entfernen-Knopf meldet sie ALLE ab
     *  ([LapisForm.unregister]), sonst blockierte das Feld einer entfernten Zeile das Absenden unsichtbar für immer. */
    val fields: List<LapisField>,
    /** Das Betragsfeld -- Quelle des Saldostreifens. */
    val amountField: LapisField,
    /** Feld und aufgelöster Basistext ("Betrag"), für die Neu-Nummerierung nach Hinzufügen/Entfernen ("Betrag · Zeile 2"). */
    val labelled: List<Pair<LapisField, String>>,
    /** Welle V1.4.13 -- `true` once the treasurer has touched [vatRateSelect] themselves; the
     *  sphere-change auto-suggestion (see [renderPostingLinesRow]) then stops overwriting their
     *  choice. */
    var vatRateUserTouched: Boolean = false,
)

/** "Betrag · Zeile 2": der Zeilenteil ist ein Platzhalter, nie eine Zahl im msgid. */
private fun postingFieldLabel(
    base: String,
    line: Int,
): String = gettext("%1 · Zeile %2", base, line)

private const val DASH = "—"

/** Ganze Cent eines Betragstextes; `null`, wenn er leer oder nach [FormRules.postingAmount] ungültig ist. */
private fun amountTextCents(text: String): Long? {
    // Ein Betrag über der Obergrenze ist ungültig (das Feld zeigt den Fehler) und darf nie in eine Summe eingehen -- sonst sättigt
    // `centsOf` bei 1.0E20 auf Long.MAX_VALUE und der Streifen behauptete einen ausgeglichenen Saldo mit einer erfundenen Zahl.
    if (FormRules.postingAmount(text) !is FieldCheck.Ok) return null
    return (parseAmountInput(text, allowZero = false, enforceMaxAmount = false) as? AmountInput.Valid)?.let { centsOf(it.value) }
}

/**
 * `Decimal` ist auf JS ein `Double`: `0.1 + 0.2` ergibt `0.30000000000000004`. Summen und Vergleiche laufen deshalb in ganzen Cent
 * (jeder Betrag hat höchstens zwei Nachkommastellen, siehe [FormRules.postingAmount]), STRING-basiert über [scaledUnitsOf]; erst die
 * Anzeige geht zurück zu Euro. Nur für einen ungültigen Betrag mit mehr als zwei Nachkommastellen (den das Formular ohnehin
 * ablehnt) rundet der Rückfall auf ganze Cent.
 */
private fun centsOf(amount: Decimal): Long = scaledUnitsOf(amount, 2) ?: kotlin.math.round(amount.toDouble() * 100.0).toLong()

/**
 * Ganze Cent als Geldtext -- über [formatMoney], dasselbe Format wie der Bestätigungsdialog und die Journaltabelle: IM SELBEN
 * Buchungsablauf gilt EIN Format (Audit V1.4.30, M3). Seit W6a formatiert das globale [formatMoney] lokalisiert und auf zwei Stellen
 * aufgefüllt ("1.200,00 €"), Saldostreifen und Bestätigungsdialog stimmen also von selbst überein. Die Summe läuft in ganzen Cent
 * ([centsToDecimal] ist die einzige Brücke zurück).
 */
internal fun moneyFromCents(cents: Long): String = formatMoney(centsToDecimal(cents))

/**
 * Reine Anzeige unter dem Zeilenblock (V1.4.30, W4c): "informieren, nicht sperren". **Nie eine alte Summe**: sobald irgendein
 * Betrag leer oder ungültig ist, steht überall ein Gedankenstrich (dieselbe Lehre wie der grüne Türbanner der W4b-Audits). Kein
 * `role="alert"`, kein Blocker, keine Ampelfarbe. Rein und DOM-frei: bekommt die Rohtexte der Betragsfelder und die Seiten.
 */
internal fun postingBalanceText(
    amounts: List<String>,
    sides: List<PostingSide>,
): String {
    val cents = amounts.map { amountTextCents(it) }
    // Ohne Zeile gibt es nichts zu bilanzieren: ein "Soll 0,00 · Haben 0,00" behauptete einen ausgeglichenen Nullsaldo.
    if (cents.isEmpty() || cents.any { it == null }) return gettext("Soll %1 · Haben %2 · Differenz %3", DASH, DASH, DASH)
    var debit = 0L
    var credit = 0L
    cents.zip(sides).forEach { (value, side) -> if (side == PostingSide.DEBIT) debit += value ?: 0L else credit += value ?: 0L }
    return gettext(
        "Soll %1 · Haben %2 · Differenz %3",
        moneyFromCents(debit),
        moneyFromCents(credit),
        moneyFromCents(
            kotlin.math.abs(
                debit - credit,
            ),
        ),
    )
}

/**
 * Spiegel der Serverbedingungen von `JournalEntryBalance.validateBalanced`, die `saveDraftEntry` NICHT prüft: mindestens zwei
 * Zeilen, mindestens eine Soll- und eine Habenzeile, Σ Soll = Σ Haben (auf Cent). Rein, DOM-frei, testbar. Der Server bleibt die
 * Autorität; das hier spart den Round-Trip und nennt die Differenz. **Nur vor "Direkt buchen"**: ein Entwurf darf unausgeglichen
 * sein (der Server erlaubt es) -- eine Bilanzregel im Formular verböte eine heute erlaubte Handlung. `null` = ausgeglichen.
 */
internal fun journalPostingBalanceProblem(postings: List<PostingInput>): String? {
    if (postings.size < 2) return gettext("Eine Buchung braucht mindestens zwei Buchungszeilen.")
    val debitLines = postings.filter { it.side == PostingSide.DEBIT }
    val creditLines = postings.filter { it.side == PostingSide.CREDIT }
    if (debitLines.isEmpty() || creditLines.isEmpty()) {
        return gettext("Eine Buchung braucht mindestens eine Sollzeile und eine Habenzeile.")
    }
    val difference = debitLines.sumOf { centsOf(it.amount) } - creditLines.sumOf { centsOf(it.amount) }
    if (difference != 0L) {
        return gettext("Soll und Haben stimmen nicht überein (Differenz %1).", moneyFromCents(kotlin.math.abs(difference)))
    }
    return null
}

/**
 * V0.63.1: the client mirror of the server's `CashRegisterGuard.requireVoucherForCashPostings` ("kein Buchen ohne Beleg"). `null` = fine.
 * The server stays the authority; this only says at the field what the generic conflict toast cannot. Never applied to saving a draft.
 */
internal fun journalVoucherProblem(
    voucherReference: String?,
    postingAccountIds: List<String>,
    accounts: List<LedgerAccountDto>,
): String? {
    if (!voucherReference.isNullOrBlank()) return null
    val cashAccounts = accounts.filter { it.isCashRegister && it.id in postingAccountIds }
    if (cashAccounts.isEmpty()) return null
    return sanitizeUntrustedI18nText(
        gettext(
            "Für Buchungen auf ein Kassenkonto (%1) ist eine Belegnummer erforderlich.",
            cashAccounts.joinToString(", ") { gettext("%1 · %2", it.accountNumber, it.name) },
        ),
    )
}

/** Die reine Kopie von `buildInput()` des Formulars (V1.4.30): erreichbar für Tests, ohne DOM. `null` bei ungültigem Datum/leerer Beschreibung. */
internal fun buildJournalEntryInput(
    dateText: String,
    description: String,
    voucherText: String?,
    postings: List<PostingInput>,
    donor: Triple<String?, String?, DonorCategory?>,
    regionalChapterId: String? = null,
): JournalEntryInput? {
    val entryDate = parseLocalDateOrNull(dateText) ?: return null
    val trimmedDescription = description.trim()
    if (!Validation.isNonBlank(trimmedDescription)) return null
    val (donorMemberId, externalDonorId, donorCategory) = donor
    return JournalEntryInput(
        entryDate = entryDate,
        description = trimmedDescription,
        voucherReference = voucherText?.trim()?.takeIf { it.isNotBlank() },
        postings = postings,
        donorMemberId = donorMemberId,
        externalDonorId = externalDonorId,
        donorCategory = donorCategory,
        regionalChapterId = regionalChapterId,
    )
}

/**
 * Returns a prefill function ([onDuplicate] in the caller) so the D3 "Als neuen Entwurf
 * duplizieren" action on an existing draft's detail view can populate this same, already-rendered
 * form rather than opening a second one.
 *
 * V1.4.30 (W4c): the form is a [LapisForm]. Posting lines are a table for the eyes (one visible column-header row, the field
 * NAME stays on every control for screen readers) and a form for everything else; the balance strip below them informs, it does
 * not block.
 */
internal fun renderNewEntryForm(
    root: SimplePanel,
    accounts: List<LedgerAccountDto>,
    costCenters: List<CostCenterDto>,
    members: List<MemberSummaryDto>,
    externalDonors: List<ExternalDonorDto>,
    isPoliticalParty: Boolean,
    // Welle V1.4.13 "USt-Voranmeldung" -- mirrors the server's own `vatActive` gate
    // (`AccountingService.insertJournalEntry`): the per-line USt control is only rendered while
    // both hold, exactly the condition under which the server would keep a sent rate anyway.
    vatEnabled: Boolean,
    isKleinunternehmer: Boolean,
    // V1.9.289 (R4a): the units the person may book into (`listBookingUnits`); empty = no chapters = no field. Before `collapse`/`onSaved`, so the
    // trailing lambda of existing callers still binds to `onSaved`.
    bookingUnits: List<RegionalChapterRefDto> = emptyList(),
    collapse: ((saved: Boolean) -> Unit)? = null,
    onSaved: () -> Unit,
): NewEntryFormHandle {
    val vatUsable = vatEnabled && !isKleinunternehmer
    val form = root.lapisForm()
    val panel = form.panel
    val dateField =
        form.localDateField(
            label = tr("Buchungsdatum"),
            value = organizationToday(),
            required = true,
        )
    val descriptionField =
        form.textField(
            label = tr("Beschreibung"),
            required = true,
            rule = { FormRules.maxLength(it, MAX_JOURNAL_DESCRIPTION_LENGTH) },
        )
    val voucherField =
        form.textField(
            label = tr("Belegnummer"),
            hint = if (accounts.any { it.isCashRegister }) tr("Pflicht beim Buchen auf ein Kassenkonto.") else null,
            rule = { FormRules.maxLength(it, MAX_JOURNAL_VOUCHER_LENGTH) },
        )
    val chapterOnly = ledgerChapterOnly()
    val unitOptions = ledgerUnitFormOptions(bookingUnits, chapterOnly)
    val unitField =
        if (unitOptions.isEmpty()) {
            null
        } else {
            form.selectField(
                label = tr("Gliederung"),
                options = unitOptions,
                value = ledgerUnitFormDefault(bookingUnits, chapterOnly),
                required = chapterOnly,
                init = { select -> if (ledgerUnitFormLocked(bookingUnits, chapterOnly)) select.disabled = true },
            )
        }

    panel.p(tr("Buchungszeilen")) { addCssClass("fw-bold") }
    // Die EINE sichtbare Spaltenkopfzeile über dem Block (unter 768 px ausgeblendet, dort trägt jede Karte ihre Beschriftung selbst).
    // `aria-hidden`: die echte Beschriftung hängt am Steuerelement.
    val headerRow =
        panel.hPanel(spacing = 8) {
            addCssClasses("lapis-posting-header text-muted small")
            setAttribute("aria-hidden", "true")
        }

    fun headerCell(
        text: String,
        required: Boolean,
    ) {
        headerRow.div {
            addCssClass("lapis-posting-cell")
            span(text)
            if (required) span(" *") { addCssClass("lapis-required-mark") }
        }
    }
    headerCell(tr("Konto"), required = true)
    headerCell(tr("Soll/Haben"), required = true)
    headerCell(tr("Betrag"), required = true)
    headerCell(tr("Sphäre"), required = true)
    headerCell(tr("Kostenstelle"), required = false)
    if (vatUsable) headerCell(tr("USt"), required = false)
    headerRow.div { addCssClass("lapis-posting-remove") }

    val rowsPanel = panel.vPanel(spacing = 4)
    val rows = mutableListOf<PostingLineRow>()

    val accountOptions =
        listOf("" to tr("-- Konto wählen --")) + accounts.map { it.id to gettext("%1 · %2", it.accountNumber, it.name) }
    val sideOptions = PostingSide.entries.map { it.name to postingSideLabel(it) }
    // GemeinnuetzigkeitSphere KDoc: no escape-hatch literal, no default -- the blank placeholder
    // option makes "not yet chosen" visible in the actual rendered <select>, not just internally.
    val sphereOptions = listOf("" to tr("-- Sphäre wählen --")) + GemeinnuetzigkeitSphere.entries.map { it.name to sphereLabel(it) }
    val costCenterOptions = listOf("" to tr("-- keine --")) + costCenters.map { it.id to gettext("%1 · %2", it.code, it.name) }
    // UNCLASSIFIED is NEVER offered here -- see VatRate KDoc "kein Guard, aber auch keine
    // Wahlmoeglichkeit fuer 'nie klassifiziert'". A treasurer either names a real classification
    // or the sphere-derived suggestion pre-fills one; there is no user-facing "unset" choice.
    val vatRateOptions = listOf(VatRate.NOT_SUBJECT, VatRate.ZERO, VatRate.REDUCED, VatRate.STANDARD).map { it.name to vatRateLabel(it) }

    val addRowButton = panel.actionButton(ActionIcon.ADD, tr("Buchungszeile hinzufügen"), style = ButtonStyle.OUTLINESECONDARY)
    val balanceStrip = panel.div { addCssClass("lapis-balance-strip") }

    // Erst nach `form.buttons(...)` entscheidet die Grammatik über die Sterne; eine später hinzugefügte Zeile markiert ihre Pflicht-
    // Labels selbst -- sonst fehlte der Stern genau dort, wo der Behandler ihn braucht.
    var formFinished = false

    fun updateBalance() {
        balanceStrip.content =
            postingBalanceText(
                amounts = rows.map { it.amountField.value },
                sides =
                    rows.map { row ->
                        row.sideSelect.value?.let { runCatching { PostingSide.valueOf(it) }.getOrNull() }
                            ?: PostingSide.DEBIT
                    },
            )
    }

    fun rowsChanged() {
        rows.forEachIndexed { index, row ->
            row.labelled.forEach { (field, base) -> field.relabel(postingFieldLabel(base, index + 1)) }
        }
        updateBalance()
    }

    fun addRow(
        accountId: String = "",
        side: PostingSide = if (rows.size % 2 == 0) PostingSide.DEBIT else PostingSide.CREDIT,
        amount: String = "",
        sphere: GemeinnuetzigkeitSphere? = null,
        costCenterId: String = "",
        vatRate: VatRate? = null,
    ) {
        renderPostingLinesRow(
            form,
            rowsPanel,
            accountOptions,
            sideOptions,
            sphereOptions,
            costCenterOptions,
            vatRateOptions,
            vatUsable,
            accountId,
            side,
            amount,
            sphere,
            costCenterId,
            vatRate,
            rows,
            markRequiredNow = formFinished,
            onBalanceChanged = ::updateBalance,
            onRowRemoved = ::rowsChanged,
        )
        rowsChanged()
    }

    /** Alle Zeilen abmelden UND entfernen: ohne `unregister` sammelte jeder Speichervorgang tote Felder an, und das Formular ließe
     *  sich nach dem zweiten Speichern nie wieder absenden. */
    fun clearRows() {
        rows.forEach { row -> row.fields.forEach { form.unregister(it) } }
        rowsPanel.removeAll()
        rows.clear()
    }
    addRow()
    addRow()
    addRowButton.onClick { addRow() }

    // D13 donor block
    panel.p(tr("Spender-Zuordnung")) { addCssClass("fw-bold") }
    panel.div(
        if (isPoliticalParty) {
            tr("Bei Zuordnung greifen die §25-PartG-Spendenannahme-Prüfungen dieser Partei.")
        } else {
            tr("Für Spendenbescheinigungen.")
        },
    ) { addCssClasses("text-muted small") }
    val donorChoiceOptions =
        listOf(
            "" to tr("-- kein Spender --"),
            "MEMBER" to tr("Mitglied"),
            "EXTERNAL" to tr("Externer Spender"),
            "ANONYMOUS" to tr("Ausdrücklich anonym"),
        )
    val donorChoiceField = form.selectField(label = tr("Spendertyp"), options = donorChoiceOptions, value = "")

    // Die Auswahlfelder des Spenderblocks werden über ihren CONTAINER ein-/ausgeblendet (`LapisField.setVisible` kann nur Text). Ihre
    // Pflicht gilt nur, wenn der Spendertyp sie braucht: eine Feldpflicht (`required`) blockierte das Absenden mit einem unsichtbaren
    // Fehler -- deshalb Querregeln unten, die den Spendertyp mitlesen.
    val memberPanel = panel.vPanel(spacing = 4)
    // Die Pflicht dieser drei Felder hängt am Spendertyp (Querregeln unten) -- ohne Hinweis läse ein sternloses Feld unter der sichtbaren
    // Legende "* Pflichtfeld" wie "freiwillig", obwohl es das Absenden blockiert.
    val donorRequiredHint = tr("Pflichtangabe für diesen Spendertyp.")
    val memberField =
        form.searchableSelectField(
            label = tr("Mitglied"),
            options = untrustedOptions(members.map { it.id to it.displayName }),
            hint = donorRequiredHint,
            host = memberPanel,
        )
    val naturalPersonFirst =
        listOf(DonorCategory.GERMAN_NATURAL_PERSON, DonorCategory.EU_NATURAL_PERSON, DonorCategory.NON_EU_FOREIGN_NATURAL_PERSON)
    val donorCategoryOrder = naturalPersonFirst + (DonorCategory.entries - naturalPersonFirst.toSet())
    val memberCategoryOptions =
        listOf("" to tr("-- Spenderkategorie wählen --")) + donorCategoryOrder.map { it.name to donorCategoryLabel(it) }
    val memberCategoryField =
        form.selectField(
            label = tr("Spenderkategorie"),
            options = memberCategoryOptions,
            value = "",
            hint = donorRequiredHint,
            host = memberPanel,
        )

    val externalPanel = panel.vPanel(spacing = 4)
    val externalField =
        form.searchableSelectField(
            label = tr("Externer Spender"),
            options = untrustedOptions(externalDonors.map { it.id to it.displayName }),
            hint = donorRequiredHint,
            host = externalPanel,
        )

    fun applyDonorGating(choice: String?) {
        if (choice == "MEMBER") memberPanel.show() else memberPanel.hide()
        if (choice == "EXTERNAL") externalPanel.show() else externalPanel.hide()
    }
    applyDonorGating(donorChoiceField.value)
    donorChoiceField.subscribe { applyDonorGating(it) }

    val donorWidgets = listOf(donorChoiceField, memberField, memberCategoryField, externalField).mapNotNull { it.control.input as? Widget }
    form.crossFieldRule(focusOn = memberField.control.input as? Widget, watch = donorWidgets) {
        if (donorChoiceField.value == "MEMBER" && memberField.value.isBlank()) {
            FieldCheck.Invalid(gettext("Bitte ein Mitglied wählen."))
        } else {
            FieldCheck.Ok
        }
    }
    form.crossFieldRule(focusOn = memberCategoryField.control.input as? Widget, watch = donorWidgets) {
        when {
            donorChoiceField.value != "MEMBER" -> FieldCheck.Ok
            memberCategoryField.value.isBlank() -> FieldCheck.Invalid(gettext("Bitte eine Spenderkategorie wählen."))
            memberCategoryField.value == DonorCategory.ANONYMOUS.name ->
                FieldCheck.Invalid(gettext("Für ein Mitglied kann die Spenderkategorie nicht anonym sein."))
            else -> FieldCheck.Ok
        }
    }
    form.crossFieldRule(focusOn = externalField.control.input as? Widget, watch = donorWidgets) {
        if (donorChoiceField.value == "EXTERNAL" && externalField.value.isBlank()) {
            FieldCheck.Invalid(gettext("Bitte einen externen Spender wählen."))
        } else {
            FieldCheck.Ok
        }
    }

    fun collectPostings(): List<PostingInput>? {
        val result = mutableListOf<PostingInput>()
        for (row in rows) {
            val accountId = row.accountSelect.value?.takeIf { it.isNotBlank() } ?: return null
            val side = row.sideSelect.value?.let { runCatching { PostingSide.valueOf(it) }.getOrNull() } ?: return null
            val parsedAmount =
                parseAmountInput(row.amountField.value, allowZero = false, enforceMaxAmount = false) as? AmountInput.Valid ?: return null
            val sphere = row.sphereSelect.value?.let { runCatching { GemeinnuetzigkeitSphere.valueOf(it) }.getOrNull() } ?: return null
            val costCenterId = row.costCenterSelect.value?.takeIf { it.isNotBlank() }
            // Welle V1.4.13: hidden control (row.vatRateSelect == null, USt not usable for this
            // organization) -> UNCLASSIFIED, exactly the server's own vatActive-gate normalization
            // -- see AccountingService.insertJournalEntry KDoc.
            val vatRate =
                row.vatRateSelect?.value?.let { runCatching { VatRate.valueOf(it) }.getOrNull() } ?: VatRate.UNCLASSIFIED
            result.add(
                PostingInput(
                    ledgerAccountId = accountId,
                    side = side,
                    // V1.4.30 (W4c): die Feldregel ([FormRules.postingAmount]) lehnt mehr als zwei Nachkommastellen jetzt VORHER ab
                    // ("10,005" wurde bisher still zu 10,01 gebucht). Diese Rundung kann nur noch ein Rundungsartefakt glätten --
                    // sie bleibt als Netz stehen, weil auch `prefill()` diesen Pfad nimmt.
                    amount = Validation.roundToTwoDecimalPlaces(parsedAmount.value.toDouble()).toDecimal(),
                    sphere = sphere,
                    costCenterId = costCenterId,
                    vatRate = vatRate,
                ),
            )
        }
        return result
    }

    fun collectDonor(): Triple<String?, String?, DonorCategory?>? =
        when (donorChoiceField.value) {
            "MEMBER" -> {
                val memberId = memberField.value.takeIf { it.isNotBlank() } ?: return null
                val categoryValue = memberCategoryField.value.takeIf { it.isNotBlank() } ?: return null
                val category = runCatching { DonorCategory.valueOf(categoryValue) }.getOrNull() ?: return null
                if (category == DonorCategory.ANONYMOUS) return null
                Triple(memberId, null, category)
            }
            "EXTERNAL" -> {
                val externalId = externalField.value.takeIf { it.isNotBlank() } ?: return null
                Triple(null, externalId, null)
            }
            "ANONYMOUS" -> Triple(null, null, DonorCategory.ANONYMOUS)
            else -> Triple(null, null, null)
        }

    fun buildInput(): JournalEntryInput? {
        val postings = collectPostings() ?: return null
        val donor = collectDonor() ?: return null
        return buildJournalEntryInput(
            dateField.value,
            descriptionField.value,
            voucherField.value,
            postings,
            donor,
            ledgerUnitInputId(unitField?.value),
        )
    }

    // V1.9.399: the idempotency key of "Direkt buchen". It stays while the content is unchanged (cancel, timeout, retry), so the server
    // books the entry only once; it changes with the content and after a success.
    val requestIds = JournalRequestIds()

    fun resetForm() {
        requestIds.reset()
        dateField.reset()
        dateField.setDate(organizationToday())
        descriptionField.reset()
        voucherField.reset()
        clearRows()
        addRow()
        addRow()
        donorChoiceField.setValue("")
        donorChoiceField.validate(force = false)
        applyDonorGating("")
        form.clearFormError()
    }

    val saveDraftButton = newActionButton(ActionIcon.SAVE, tr("Als Entwurf speichern"), ButtonStyle.PRIMARY)
    // "Direkt buchen" ist unwiderruflich: eigene Zone UNTER der Knopfzeile (Richtlinie 2.5 / R27).
    val postDirectButton = Button(tr("Direkt buchen"), style = ButtonStyle.OUTLINEDANGER)
    form.buttons(primary = saveDraftButton, cancel = collapse?.let { collapseCancelButton(it) }, destructive = postDirectButton)
    formFinished = true

    saveDraftButton.onClick {
        // Ein Entwurf darf unausgeglichen sein (der Server erlaubt es): KEINE Bilanzregel hier.
        form.submit(saveDraftButton) {
            val input = buildInput() ?: return@submit
            val result = guarded { rpcService<IAccountingService>().saveDraftEntry(input) }
            if (result != null) {
                notifySuccess(tr("Entwurf gespeichert."))
                resetForm()
                onSaved()
                collapse?.invoke(true)
            }
        }
    }

    postDirectButton.onClick {
        if (!form.validateAndReport()) return@onClick
        val built = buildInput() ?: return@onClick
        val input = built.copy(requestId = requestIds.forContent(built))
        // V0.63.1: only for posting -- a draft may be saved without a voucher number.
        val voucherProblem =
            journalVoucherProblem(
                voucherReference = input.voucherReference,
                postingAccountIds = input.postings.map { it.ledgerAccountId },
                accounts = accounts,
            )
        if (voucherProblem != null) {
            voucherField.showError(voucherProblem)
            voucherField.focus()
            form.showFormError(voucherProblem)
            return@onClick
        }
        // Die drei Serverbedingungen, die `saveDraftEntry` nicht prüft, VOR dem Bestätigungsdialog: kein Dialog, kein RPC.
        val problem = journalPostingBalanceProblem(input.postings)
        if (problem != null) {
            form.showFormError(problem)
            return@onClick
        }
        val lines = postingInputsToDisplay(input.postings, accounts, costCenters)
        postingConfirmDialog(input.entryDate, input.description, input.voucherReference, lines) {
            // `postJournalEntry` answers a repeated request id with the entry booked first. The confirm modal hides on the first click of "Endgültig buchen" (removing
            // its backdrop) while this RPC call is still in flight -- `runBusy` locks the button for the round trip (an impatient
            // double-click would otherwise open a second confirm dialog for the identical input and create a genuine duplicate).
            form.runBusy(postDirectButton) {
                val result = guarded { rpcService<IAccountingService>().postJournalEntry(input) }
                if (result != null) {
                    notifySuccess(tr("Buchung wurde gebucht."))
                    resetForm()
                    onSaved()
                    collapse?.invoke(true)
                }
            }
        }
    }

    fun prefill(entry: JournalEntryDto) {
        form.clearFormError()
        dateField.setDate(entry.entryDate)
        descriptionField.setValue(entry.description)
        voucherField.setValue(entry.voucherReference)
        clearRows()
        entry.postings.forEach { posting ->
            addRow(
                accountId = posting.ledgerAccountId,
                side = posting.side,
                amount = posting.amount.toString(),
                sphere = posting.sphere,
                costCenterId = posting.costCenterId.orEmpty(),
                vatRate = posting.vatRate.takeIf { it != VatRate.UNCLASSIFIED },
            )
        }
        if (entry.postings.isEmpty()) {
            addRow()
            addRow()
        }
        when {
            entry.donorMemberId != null -> {
                donorChoiceField.setValue("MEMBER")
                memberField.setValue(entry.donorMemberId)
                memberCategoryField.setValue(entry.donorCategory?.name.orEmpty())
            }
            entry.externalDonorId != null -> {
                donorChoiceField.setValue("EXTERNAL")
                externalField.setValue(entry.externalDonorId)
            }
            entry.donorCategory == DonorCategory.ANONYMOUS -> donorChoiceField.setValue("ANONYMOUS")
            else -> donorChoiceField.setValue("")
        }
        applyDonorGating(donorChoiceField.value)
        // Ein gesetzter Wert räumt einen stehenden Fehler nicht von selbst (siehe `LapisField.setValue`).
        form.fields.forEach { it.validate(force = false) }
        notifyInfo(gettext("Entwurf \"%1\" als neuer Entwurf übernommen -- bitte prüfen und speichern.", entry.description))
    }

    return NewEntryFormHandle(prefill = ::prefill, snapshot = form.snapshot())
}

/** What [renderNewEntryForm] hands back: [prefill] fills the form from an existing draft ("Als neuen Entwurf duplizieren"), [snapshot] feeds the collapsible shell. */
internal class NewEntryFormHandle(
    val prefill: (JournalEntryDto) -> Unit,
    val snapshot: FormSnapshot,
)

/** Factored out of [renderNewEntryForm] purely to keep that function's length manageable -- adds
 * one posting-line row to [rowsPanel] and registers it in [rows], with a self-removing "Entfernen"
 * button (first dynamic add/remove-row pattern in this client, see file KDoc).
 *
 * V1.4.30 (W4c): six [LapisField]s per row. Each control sits in its own cell (`host`), but the error slots of the selects sit in ONE
 * full-width row beneath the cells (`slotHost`): `.invalid-feedback` has `width: 100%` and would squash six controls into one column. */
private fun renderPostingLinesRow(
    form: LapisForm,
    rowsPanel: SimplePanel,
    accountOptions: List<Pair<String, String>>,
    sideOptions: List<Pair<String, String>>,
    sphereOptions: List<Pair<String, String>>,
    costCenterOptions: List<Pair<String, String>>,
    vatRateOptions: List<Pair<String, String>>,
    vatUsable: Boolean,
    accountId: String,
    side: PostingSide,
    amount: String,
    sphere: GemeinnuetzigkeitSphere?,
    costCenterId: String,
    vatRate: VatRate?,
    rows: MutableList<PostingLineRow>,
    markRequiredNow: Boolean,
    onBalanceChanged: () -> Unit,
    onRowRemoved: () -> Unit,
): PostingLineRow {
    val line = rows.size + 1
    val rowBlock = rowsPanel.simplePanel()
    val rowPanel =
        rowBlock.hPanel(spacing = 8) {
            addCssClasses("lapis-posting-row lapis-posting-row--headed align-items-end border-bottom pb-2")
        }
    val slotRow = rowBlock.simplePanel()

    fun cell(): SimplePanel = rowPanel.simplePanel { addCssClass("lapis-posting-cell") }
    val labelled = mutableListOf<Pair<LapisField, String>>()

    val accountBase = gettext("Konto")
    val sideBase = gettext("Soll/Haben")
    val amountBase = gettext("Betrag")
    val sphereBase = gettext("Sphäre")
    val costCenterBase = gettext("Kostenstelle")
    val vatBase = gettext("USt")
    val accountField =
        form.selectField(
            label = postingFieldLabel(accountBase, line),
            options = accountOptions,
            value = accountId,
            required = true,
            host = cell(),
            slotHost = slotRow,
        )
    val sideField =
        form.selectField(
            label = postingFieldLabel(sideBase, line),
            options = sideOptions,
            value = side.name,
            required = true,
            host = cell(),
            slotHost = slotRow,
        )
    // Kein Vorzeichen: die Richtung ist und bleibt allein das Soll/Haben-Feld. Höchstens zwei Nachkommastellen (Servergrenze).
    val amountField =
        form.textField(
            label = postingFieldLabel(amountBase, line),
            value = amount.ifBlank { null },
            required = true,
            host = cell(),
            rule = { FormRules.postingAmount(it) },
        )
    val sphereField =
        form.selectField(
            label = postingFieldLabel(sphereBase, line),
            options = sphereOptions,
            value = sphere?.name ?: "",
            required = true,
            host = cell(),
            slotHost = slotRow,
        )
    val costCenterField =
        form.selectField(
            label = postingFieldLabel(costCenterBase, line),
            options = costCenterOptions,
            value = costCenterId,
            host = cell(),
            slotHost = slotRow,
        )
    labelled += accountField to accountBase
    labelled += sideField to sideBase
    labelled += amountField to amountBase
    labelled += sphereField to sphereBase
    labelled += costCenterField to costCenterBase
    // Welle V1.4.13 "USt-Voranmeldung" -- sechstes Control, NUR gerendert wenn USt fuer diese
    // Organisation nutzbar ist (vatUsable). UNCLASSIFIED ist absichtlich nicht waehlbar (siehe
    // vatRateOptions KDoc am Aufrufer) -- ein Vorschlag aus der Sphaere ist vorausgewaehlt, siehe
    // unten.
    val vatCell = if (vatUsable) cell() else null
    val vatField =
        vatCell?.let {
            form
                .selectField(
                    label = postingFieldLabel(vatBase, line),
                    options = vatRateOptions,
                    value = (vatRate ?: sphere?.let { suggestedVatRate(it) })?.name,
                    host = it,
                    slotHost = slotRow,
                ).also { field -> labelled += field to vatBase }
        }
    val removeButton =
        newActionButton(ActionIcon.REMOVE, tr("Entfernen"), ButtonStyle.OUTLINEDANGER) { addCssClass("lapis-posting-remove") }
    rowPanel.add(removeButton)

    val fields = listOfNotNull(accountField, sideField, amountField, sphereField, costCenterField, vatField)
    if (markRequiredNow) fields.filter { it.required }.forEach { it.appendRequiredMark() }
    val vatRateSelect = vatField?.control as? Select
    val row =
        PostingLineRow(
            panel = rowBlock,
            accountSelect = accountField.control as Select,
            sideSelect = sideField.control as Select,
            amountInput = amountField.control as Text,
            sphereSelect = sphereField.control as Select,
            costCenterSelect = costCenterField.control as Select,
            vatRateSelect = vatRateSelect,
            fields = fields,
            amountField = amountField,
            labelled = labelled,
        )
    rows.add(row)
    // Der Saldostreifen folgt Betrag UND Seite (`subscribe` feuert auch bei `setValue`; der Streifen hat keine Nebenwirkung).
    amountField.subscribe { onBalanceChanged() }
    sideField.subscribe { onBalanceChanged() }

    if (vatField != null && vatCell != null && vatRateSelect != null) {
        // Duarte-Ruling: die USt-Auswahl folgt der Sphaere nur so lange, wie der Behandler sie
        // nicht selbst angefasst hat -- danach nie wieder ueberschrieben, auch nicht bei einem
        // weiteren Sphaerenwechsel. Ein sichtbarer Kurzhinweis erklaert die Herkunft des
        // Vorschlags; er verschwindet in dem Moment, in dem die Person selbst waehlt.
        val suggestionHint =
            vatCell.div(tr("Vorschlag aus der Sphäre -- jederzeit überschreibbar")) {
                addCssClasses("text-muted small")
            }
        if (vatRate != null) suggestionHint.hide()
        // Guards against the programmatic write below itself firing `vatField`'s own `subscribe` callback -- KVision's reactive
        // `.value` setter cannot distinguish "the user picked this" from "code just set this", so without this flag the
        // very first auto-suggestion would immediately mark itself as user-touched and the suggestion would never update again
        // on a later sphere change.
        var applyingSuggestion = false
        sphereField.subscribe {
            if (row.vatRateUserTouched) return@subscribe
            val newSphere =
                it
                    .takeIf { name ->
                        name.isNotBlank()
                    }?.let { name -> runCatching { GemeinnuetzigkeitSphere.valueOf(name) }.getOrNull() }
            applyingSuggestion = true
            vatField.setValue(newSphere?.let { s -> suggestedVatRate(s) }?.name)
            applyingSuggestion = false
            if (newSphere != null) suggestionHint.show() else suggestionHint.hide()
        }
        vatField.subscribe {
            if (applyingSuggestion) return@subscribe
            row.vatRateUserTouched = true
            suggestionHint.hide()
        }
    }

    removeButton.onClick {
        // ZUERST abmelden, dann das Widget entfernen: das Feld einer entfernten Zeile darf `validateAndReport()` nicht mehr blockieren.
        fields.forEach { form.unregister(it) }
        rowsPanel.remove(rowBlock)
        rows.remove(row)
        onRowRemoved()
    }
    return row
}

// ============================================================================================
// D2: bespoke posting-confirmation modal -- shared by both post call sites
// ============================================================================================

internal data class PostingLineDisplay(
    val accountLabel: String,
    val side: PostingSide,
    val amount: Decimal,
    val sphereLabel: String,
    val costCenterLabel: String?,
    /** Welle V1.4.13. `null` only when USt is not usable for this organization at all (every line
     *  would show UNCLASSIFIED, a column of nothing but "Keine USt-Einordnung" adds noise without
     *  information) -- see [postingConfirmDialog]'s own column-visibility check. */
    val vatRateLabel: String? = null,
    /** Welle V1.4.13. Only ever set from an already-loaded [PostingDto] ([postingDtosToDisplay]) --
     *  [postingInputsToDisplay] leaves this `null` on principle: a not-yet-posted [PostingInput]
     *  has no server-computed `vatAmount` yet, and this modal never re-derives a persisted
     *  monetary figure on its own (see [sumPostingLines] KDoc for the one narrow exception this
     *  file already documents, which does not apply here). */
    val vatAmount: Decimal? = null,
)

private fun postingDtosToDisplay(postings: List<PostingDto>): List<PostingLineDisplay> =
    postings.map { posting ->
        PostingLineDisplay(
            accountLabel = gettext("%1 · %2", posting.ledgerAccountNumber, posting.ledgerAccountName),
            side = posting.side,
            amount = posting.amount,
            sphereLabel = sphereLabel(posting.sphere),
            costCenterLabel = posting.costCenterCode?.let { gettext("%1 · %2", it, posting.costCenterName) },
            // null (both fields together) for UNCLASSIFIED -- see PostingLineDisplay KDoc: a set
            // of lines where every single one reads "Keine USt-Einordnung" (USt not usable for
            // this organization at all) should not even show the column, not show it full of that
            // one repeated label. Kept paired (never one null, the other set) so the rendering
            // code never has to handle a "label missing but amount present" half-state.
            vatRateLabel = posting.vatRate.takeIf { it != VatRate.UNCLASSIFIED }?.let { vatRateLabel(it) },
            vatAmount = posting.vatAmount.takeIf { posting.vatRate != VatRate.UNCLASSIFIED },
        )
    }

private fun postingInputsToDisplay(
    postings: List<PostingInput>,
    accounts: List<LedgerAccountDto>,
    costCenters: List<CostCenterDto>,
): List<PostingLineDisplay> =
    postings.map { posting ->
        val account = accounts.find { it.id == posting.ledgerAccountId }
        val costCenter = posting.costCenterId?.let { id -> costCenters.find { it.id == id } }
        PostingLineDisplay(
            accountLabel = account?.let { gettext("%1 · %2", it.accountNumber, it.name) } ?: posting.ledgerAccountId,
            side = posting.side,
            amount = posting.amount,
            sphereLabel = sphereLabel(posting.sphere),
            costCenterLabel = costCenter?.let { gettext("%1 · %2", it.code, it.name) },
            vatRateLabel = posting.vatRate.takeIf { it != VatRate.UNCLASSIFIED }?.let { vatRateLabel(it) },
        )
    }

/**
 * A genuinely new, client-side-only computation for THIS about-to-be-submitted set of lines -- not
 * a re-derivation of any figure the server has already returned (no such figure exists yet: the
 * entry has not been posted). This is the actual point of the D2 confirm dialog (Steve Jobs' review:
 * "Making the treasurer look at the actual Soll/Haben table, balanced, before they can even press
 * the button -- that's the product"), so summing here is required, not a violation of this wave's
 * "never re-derive a persisted monetary figure" rule -- see file KDoc.
 */
internal fun sumPostingLines(
    lines: List<PostingLineDisplay>,
    side: PostingSide,
): Decimal = sumExact(lines.filter { it.side == side }.map { it.amount })

/**
 * The Soll/Haben table of the posting confirmation as a [reportTable]: the treasurer sees the actual postings,
 * balanced, before the entry becomes immutable. The Σ row takes the caller's sums ([sumPostingLines]).
 */
internal fun renderPostingConfirmTable(
    container: Container,
    lines: List<PostingLineDisplay>,
    showVatColumn: Boolean,
) {
    val headers =
        buildList {
            add(TableHeader(title = tr("Konto")))
            add(TableHeader(title = tr("Soll"), numeric = true))
            add(TableHeader(title = tr("Haben"), numeric = true))
            add(TableHeader(title = tr("Sphäre")))
            add(TableHeader(title = tr("Kostenstelle")))
            if (showVatColumn) add(TableHeader(title = tr("USt")))
        }
    val report = container.reportTable(caption = tr("Buchungszeilen"), headers = headers, stickyFirstColumn = true)
    // sumExact fails loud on unrepresentable amounts; show the failure instead of a silent no-op click.
    val sums =
        try {
            sumPostingLines(lines, PostingSide.DEBIT) to sumPostingLines(lines, PostingSide.CREDIT)
        } catch (e: IllegalArgumentException) {
            notifyError(tr("Die Summe der Buchungszeilen kann nicht exakt berechnet werden."))
            null
        } catch (e: IllegalStateException) {
            notifyError(tr("Die Summe der Buchungszeilen kann nicht exakt berechnet werden."))
            null
        }
    val rows =
        postingConfirmRows(
            lines = lines,
            showVatColumn = showVatColumn,
            debitSum = sums?.first,
            creditSum = sums?.second,
        )
    report.reportRows(rows, headers)
}

/**
 * D2: one bespoke modal, two call sites ([renderJournalEntryDetail]'s "Buchen" on an existing draft,
 * [renderNewEntryForm]'s "Direkt buchen"). Shows the full postings exactly as they will be posted,
 * plus a bold Σ-Soll/Σ-Haben footer -- the actual re-verification step, not decoration.
 */
private fun postingConfirmDialog(
    entryDate: LocalDate,
    description: String,
    voucherReference: String?,
    lines: List<PostingLineDisplay>,
    onConfirm: () -> Unit,
) {
    val modal = Modal(caption = tr("Buchung buchen -- unveränderlich"))
    modal.div(
        tr(
            "Diese Buchung wird nach dem Bestätigen unveränderlich und Teil der offiziellen Bücher. Ändern oder löschen " +
                "lässt sie sich nicht. Ein Fehler kann nur durch eine Stornobuchung korrigiert werden (Schatzmeister oder " +
                "Administrator). Spenden lassen sich nicht mehr stornieren, sobald sie bescheinigt sind oder ihr Jahr " +
                "abgeschlossen ist.",
        ),
    ) { addCssClass("fw-bold") }
    val entrySummary =
        if (voucherReference != null) {
            gettext("%1 -- %2 (Beleg: %3)", formatDate(entryDate), description, voucherReference)
        } else {
            gettext("%1 -- %2", formatDate(entryDate), description)
        }
    modal.div(entrySummary) {
        addCssClasses("text-muted small mb-2")
    }

    // Welle V1.4.13: the USt column only earns its place when at least one line actually carries a
    // real classification -- an all-UNCLASSIFIED set (USt not usable for this organization) would
    // otherwise add a column of pure noise. `vatRateLabel` is only ever non-null when USt is
    // usable (see PostingLineDisplay KDoc), so this also doubles as the "is USt usable here" check.
    val showVatColumn = lines.any { it.vatRateLabel != null }
    if (showVatColumn) {
        modal.div(tr("Beträge oben sind BRUTTO (inkl. USt).")) { addCssClasses("text-muted small") }
    }

    renderPostingConfirmTable(modal, lines, showVatColumn)

    modal.addButton(newActionButton(ActionIcon.CANCEL, tr("Abbrechen"), ButtonStyle.SECONDARY).apply { onClick { modal.hide() } })
    // Einmal-Objekt (R29): ohne die Sperre feuerte "Endgültig buchen" beliebig oft, bis das Modal weg ist -- bei `postJournalEntry`
    // (kein Idempotenzschlüssel) eine echte Doppelbuchung.
    val once = ConfirmOnce()
    val confirmButton = Button(tr("Endgültig buchen"), style = ButtonStyle.DANGER)
    confirmButton.onClick {
        once.run(confirmButton) {
            modal.hide()
            onConfirm()
        }
    }
    modal.addButton(confirmButton)
    modal.show()
}

// ============================================================================================
// German label/badge-color tables -- LedgerAccountType/PostingSide/JournalEntryStatus stay local
// to this file (single-screen enums), per `AccountingLabels.kt`'s own posture; GemeinnuetzigkeitSphere/
// ReserveType/DonorCategory (shared with later screens) come from that shared file instead.
// ============================================================================================

fun ledgerAccountTypeLabel(type: LedgerAccountType): String =
    when (type) {
        LedgerAccountType.ASSET -> gettext("Aktivkonto")
        LedgerAccountType.LIABILITY -> gettext("Passivkonto")
        LedgerAccountType.EQUITY -> gettext("Eigenkapitalkonto")
        LedgerAccountType.INCOME -> gettext("Ertragskonto")
        LedgerAccountType.EXPENSE -> gettext("Aufwandskonto")
    }

fun ledgerAccountTypeColor(type: LedgerAccountType): String =
    when (type) {
        LedgerAccountType.ASSET -> "primary"
        LedgerAccountType.LIABILITY -> "secondary"
        LedgerAccountType.EQUITY -> "dark"
        LedgerAccountType.INCOME -> "success"
        LedgerAccountType.EXPENSE -> "warning"
    }

/** D8: literal "Soll"/"Haben" everywhere, never "Debit"/"Credit" or the raw enum names. */
fun postingSideLabel(side: PostingSide): String =
    when (side) {
        PostingSide.DEBIT -> gettext("Soll")
        PostingSide.CREDIT -> gettext("Haben")
    }

fun postingSideColor(side: PostingSide): String =
    when (side) {
        PostingSide.DEBIT -> "primary"
        PostingSide.CREDIT -> "secondary"
    }

/** D1: `statusBadge` grammar -- a lifecycle status, not a fixed classification. */
fun journalEntryStatusLabel(status: JournalEntryStatus): String =
    when (status) {
        JournalEntryStatus.DRAFT -> gettext("Entwurf")
        JournalEntryStatus.POSTED -> gettext("Gebucht")
    }

fun journalEntryStatusColor(status: JournalEntryStatus): String =
    when (status) {
        JournalEntryStatus.DRAFT -> "warning"
        JournalEntryStatus.POSTED -> "success"
    }

/** V1.9.400: "certified in the collective receipt <year> of <date>". */
internal fun collectiveReceiptSentence(status: DonationReceiptStatusDto): String =
    gettext(
        "In der Sammelbestätigung %1 vom %2 bescheinigt.",
        status.collectiveReceiptYear?.toString().orEmpty(),
        formatDate(status.date),
    )
