package network.lapis.cloud.client

import io.kvision.html.Button
import io.kvision.html.ButtonStyle
import io.kvision.html.Div
import io.kvision.html.TAG
import io.kvision.html.Tag
import io.kvision.html.button
import io.kvision.html.div
import io.kvision.html.p
import io.kvision.html.span
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import io.kvision.panel.hPanel
import io.kvision.panel.simplePanel
import io.kvision.panel.vPanel
import kotlinx.coroutines.launch
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.ArticleBulkSkipReason
import network.lapis.cloud.shared.domain.ArticleBylineKind
import network.lapis.cloud.shared.domain.ArticleDto
import network.lapis.cloud.shared.domain.ArticleStatus
import network.lapis.cloud.shared.domain.ArticleSummaryDto
import network.lapis.cloud.shared.rpc.IArticleImportService
import network.lapis.cloud.shared.rpc.IArticleService

private enum class ArticlesTab { MINE, REVIEW, PUBLISHED }

/**
 * Welle V1.4.36 "Nachrichten-/Artikel-Modul, Folgewelle" -- `Routes.ARTICLES`. Reiter "Meine
 * Artikel" für jedes ORGANIZATION_MEMBER, "Freigabe"/"Veröffentlicht" zusätzlich für BOARD/ADMIN
 * (Rollenprüfung innerhalb des Bildschirms, nicht über eine zweite Route -- siehe `Routes.ARTICLES`
 * KDoc). Der Editor ([renderArticleEditor]) ist ein Zustand INNERHALB dieses Bildschirms.
 */
fun renderArticlesScreen(container: SimplePanel) {
    val root = container.dataScreenRoot(spacing = 14)
    // V1.9.50 (R36): the one primary action sits in the title row, built ONCE (not with every load of the list). It is visible only in
    // the tab "Meine Artikel" and never while the editor is open; the tab hands it the function that opens a new editor.
    lateinit var newButton: Button
    root.pageHeader(tr("Artikel"), primaryAction = {
        newButton = actionButton(ActionIcon.ADD, tr("Neuer Artikel"), style = ButtonStyle.PRIMARY)
    }, intro = PageIntros.forRoute(Routes.ARTICLES))
    var openNewEditor: (() -> Unit)? = null
    var openEditor: ArticleEditorHandle? = null
    var activeTab = ArticlesTab.MINE

    fun syncNewButton() {
        newButton.visible = activeTab == ArticlesTab.MINE && openEditor == null
    }
    newButton.onClick { openNewEditor?.invoke() }

    val isBoard = AppState.hasRole(AccountRole.BOARD, AccountRole.ADMIN)
    // V1.9.105: secondary action of the page, BOARD/ADMIN only (the route itself is gated the same way).
    if (isBoard) {
        root.actionButton(ActionIcon.UPLOAD, tr("Frühere Artikel importieren"), style = ButtonStyle.OUTLINESECONDARY) {
            onClick { navigateTo(Routes.ARTICLE_IMPORT) }
        }
    }

    val tabRow =
        root.hPanel(spacing = 8) {
            addCssClasses("flex-wrap")
            setAttribute("role", "tablist")
        }
    val contentPanel = root.vPanel(spacing = 10)

    val mineButton = tabRow.button(tr("Meine Artikel"), style = ButtonStyle.OUTLINEPRIMARY) { setAttribute("role", "tab") }
    val reviewButton =
        if (isBoard) tabRow.button(tr("Freigabe"), style = ButtonStyle.OUTLINEPRIMARY) { setAttribute("role", "tab") } else null
    val publishedButton =
        if (isBoard) tabRow.button(tr("Veröffentlicht"), style = ButtonStyle.OUTLINEPRIMARY) { setAttribute("role", "tab") } else null

    fun markActive(active: Button) {
        listOfNotNull(mineButton, reviewButton, publishedButton).forEach {
            it.setAttribute("aria-selected", (it == active).toString())
        }
    }

    fun renderTab(tab: ArticlesTab) {
        activeTab = tab
        openEditor = null
        openNewEditor = null
        syncNewButton()
        contentPanel.removeAll()
        when (tab) {
            ArticlesTab.MINE -> {
                markActive(mineButton)
                renderMyArticlesTab(
                    contentPanel,
                    bindNew = { openNewEditor = it },
                    onEditorChanged = {
                        openEditor = it
                        syncNewButton()
                    },
                )
            }
            ArticlesTab.REVIEW -> {
                reviewButton?.let(::markActive)
                renderReviewTab(contentPanel)
            }
            ArticlesTab.PUBLISHED -> {
                publishedButton?.let(::markActive)
                renderPublishedTab(contentPanel)
            }
        }
    }

    // A tab change leaves an open editor through the editor's own exit: it saves first and asks only about unsaved input.
    fun showTab(tab: ArticlesTab) {
        val editor = openEditor
        if (editor == null) renderTab(tab) else editor.requestLeave { renderTab(tab) }
    }
    mineButton.onClick { showTab(ArticlesTab.MINE) }
    reviewButton?.onClick { showTab(ArticlesTab.REVIEW) }
    publishedButton?.onClick { showTab(ArticlesTab.PUBLISHED) }
    renderTab(ArticlesTab.MINE)
}

// -- "Meine Artikel" --

private fun renderMyArticlesTab(
    panel: SimplePanel,
    bindNew: (open: () -> Unit) -> Unit,
    onEditorChanged: (ArticleEditorHandle?) -> Unit,
) {
    val listPanel = panel.simplePanel { addCssClass("lapis-card-list") }
    val editorHost = panel.vPanel(spacing = 10) { hide() }
    lateinit var openEditorFor: (ArticleDto?) -> Unit

    fun load() {
        onEditorChanged(null)
        listPanel.removeAll()
        listPanel.show()
        editorHost.hide()
        editorHost.removeAll()
        AppScope.launch {
            val articles = guarded { rpcService<IArticleService>().listMyArticles() }
            if (articles == null) {
                listPanel.dataErrorState(onRetry = ::load)
                return@launch
            }
            if (articles.isEmpty()) {
                listPanel.p(tr("Noch keine Artikel.")) { addCssClasses("text-muted") }
                return@launch
            }
            articles.forEach { article -> renderMyArticleCard(listPanel, article, openEditor = { openEditorFor(it) }, onChanged = ::load) }
        }
    }
    openEditorFor = { article ->
        listPanel.hide()
        editorHost.show()
        onEditorChanged(renderArticleEditor(editorHost, article) { load() })
    }
    bindNew { openEditorFor(null) }
    load()
}

private fun renderMyArticleCard(
    panel: SimplePanel,
    article: ArticleDto,
    openEditor: (ArticleDto) -> Unit,
    onChanged: () -> Unit,
) {
    val displayStatus = ArticleLabels.displayStatus(article)
    val card = panel.vPanel(spacing = 6) { addCssClass("lapis-data-card") }
    val headerRow = card.hPanel(spacing = 8) { addCssClasses("align-items-center flex-wrap") }
    headerRow.statusBadge(ArticleLabels.label(displayStatus), ArticleLabels.badgeColor(displayStatus))
    headerRow.untrustedCardTitle(article.title)
    article.mcpAgentLabel?.let { headerRow.agentOriginLine(it) }
    card.untrustedDiv(article.excerpt) { addCssClasses("text-muted small") }
    card.articleBylineLine(article.byline)
    if (article.status == ArticleStatus.REJECTED && article.rejectionReason != null) {
        card.untrustedDiv(gettext("Begründung: %1", article.rejectionReason), className = "text-muted small")
    }

    val buttonRow = card.hPanel(spacing = 8)
    // V1.9.105: once the article can no longer be edited, the author's consent is withdrawn from here (while editing, un-ticking does it).
    if (article.bylineKind == ArticleBylineKind.PERSONAL &&
        (article.status == ArticleStatus.SUBMITTED || article.status == ArticleStatus.PUBLISHED)
    ) {
        buttonRow.actionButton(ActionIcon.REVOKE, tr("Namensnennung widerrufen"), style = ButtonStyle.OUTLINEDANGER) {
            onClick { confirmRevokeOwnByline(article.id, onRevoked = onChanged) }
        }
    }
    when (article.status) {
        ArticleStatus.DRAFT, ArticleStatus.REJECTED -> {
            val editButton = buttonRow.actionButton(ActionIcon.EDIT, tr("Bearbeiten"), style = ButtonStyle.OUTLINEPRIMARY)
            editButton.onClick { openEditor(article) }
            val submitButton = buttonRow.actionButton(ActionIcon.SEND, tr("Zur Freigabe einreichen"), style = ButtonStyle.PRIMARY)
            submitButton.onClick {
                AppScope.launch {
                    val result = guarded { rpcService<IArticleService>().submitArticle(article.id) }
                    if (result != null) {
                        notifySuccess(tr("Artikel zur Freigabe eingereicht."))
                        onChanged()
                    }
                }
            }
            if (article.status == ArticleStatus.DRAFT) {
                val deleteButton = buttonRow.actionButton(ActionIcon.DELETE, tr("Löschen"), style = ButtonStyle.OUTLINEDANGER)
                deleteButton.onClick {
                    confirmDialog(
                        title = tr("Entwurf löschen"),
                        message = tr("Möchten Sie diesen Entwurf wirklich löschen?"),
                        confirmLabel = tr("Löschen"),
                        confirmIcon = ActionIcon.DELETE,
                    ) {
                        AppScope.launch {
                            val result = guarded { rpcService<IArticleService>().deleteDraft(article.id) }
                            if (result != null) {
                                notifySuccess(tr("Entwurf gelöscht."))
                                onChanged()
                            }
                        }
                    }
                }
            }
        }
        ArticleStatus.SUBMITTED -> {
            val withdrawButton = buttonRow.actionButton(ActionIcon.UNDO, tr("Zurückziehen"), style = ButtonStyle.OUTLINESECONDARY)
            withdrawButton.onClick {
                AppScope.launch {
                    val result = guarded { rpcService<IArticleService>().withdrawArticle(article.id) }
                    if (result != null) {
                        notifySuccess(tr("Artikel zurückgezogen."))
                        onChanged()
                    }
                }
            }
        }
        ArticleStatus.PUBLISHED -> {
            if (article.slug != null) {
                buttonRow.untrustedLink(tr("Auf der Webseite ansehen"), url = "/aktuelles/${article.slug}", target = "_blank")
            }
        }
    }
}

// -- "Freigabe" (BOARD/ADMIN) --

private fun renderReviewTab(panel: SimplePanel) {
    // The live region is part of the page from the first render on (a region inserted together with its message is often not announced) and is
    // never cleared by a reload of the queue.
    val liveRegion =
        panel.div {
            addCssClasses("small")
            setAttribute("role", "status")
            setAttribute("aria-live", "polite")
        }
    val bulkPanel = panel.simplePanel()
    val listPanel = panel.simplePanel { addCssClass("lapis-card-list") }

    fun load() {
        listPanel.removeAll()
        bulkPanel.removeAll()
        AppScope.launch {
            val queue = guarded { rpcService<IArticleService>().listSubmittedArticles() }
            if (queue == null) {
                listPanel.dataErrorState(onRetry = ::load)
                return@launch
            }
            renderBulkApproval(bulkPanel, queue, liveRegion, ::load)
            if (queue.isEmpty()) {
                listPanel.p(tr("Keine Artikel zur Freigabe.")) { addCssClasses("text-muted") }
                return@launch
            }
            queue.forEach { summary -> renderReviewSummaryCard(listPanel, summary, ::load) }
        }
    }
    load()
}

/** Mirrors `ArticleBulkApprover.MAX_IDS_PER_CALL`: the call refuses more, so the client sends exactly what it shows. */
internal const val ARTICLE_BULK_APPROVE_MAX = 100

/** The imported articles of [queue] that the calling member may approve in bulk: imported, and not imported by themselves (four-eyes). */
internal fun bulkApprovable(queue: List<ArticleSummaryDto>): List<ArticleSummaryDto> = queue.filter { it.imported && !it.importedBySelf }

/**
 * Welle V1.9.106 -- the bulk approval of imported articles above the review list. Shown only while imported articles wait. The member who ran
 * the import sees no button, only the reason; everybody else gets one button for AT MOST [ARTICLE_BULK_APPROVE_MAX] articles -- exactly the
 * ones the button names, oldest first -- and a confirmation that says so. The server skips what it must (own import, already decided) and
 * reports it: the result is announced in [liveRegion] and every skipped article is listed in plain words.
 */
private fun renderBulkApproval(
    host: SimplePanel,
    queue: List<ArticleSummaryDto>,
    liveRegion: Div,
    onChanged: () -> Unit,
) {
    val imported = queue.filter { it.imported }
    if (imported.isEmpty()) return
    val approvable = bulkApprovable(queue)
    val own = imported.size - approvable.size
    val region =
        host.vPanel(spacing = 6) {
            addCssClass("lapis-data-card")
            setAttribute("role", "region")
            setAttribute("aria-labelledby", "article-bulk-heading")
        }
    region.div(gettext("Importierte Artikel zur Freigabe: %1", imported.size)) {
        setAttribute("id", "article-bulk-heading")
        addCssClasses("fw-bold")
    }
    if (approvable.isEmpty()) {
        region.div(
            tr("Diese Artikel haben Sie importiert. Ein anderes Vorstandsmitglied muss sie freigeben."),
        ) { addCssClasses("text-muted") }
        return
    }
    val batch = approvable.take(ARTICLE_BULK_APPROVE_MAX)
    val count = batch.size
    val moreThanShown = approvable.size > ARTICLE_BULK_APPROVE_MAX
    val button =
        region.actionButton(
            ActionIcon.APPROVE,
            if (moreThanShown) {
                gettext(
                    "Die ersten importierten Artikel freigeben (%1)",
                    count,
                )
            } else {
                gettext("Alle importierten Artikel freigeben (%1)", count)
            },
            style = ButtonStyle.OUTLINESUCCESS,
        )
    button.setStyle("min-height", "44px")
    if (moreThanShown) {
        region.div(gettext("Weitere folgen nach dieser Freigabe: %1", approvable.size - count)) { addCssClasses("text-muted small") }
    }
    if (own > 0) {
        region.div(gettext("Von Ihnen importiert und deshalb nicht von Ihnen freigebbar: %1", own)) { addCssClasses("text-muted small") }
    }
    button.onClick {
        confirmDialog(
            title = tr("Importierte Artikel freigeben?"),
            message =
                tr(
                    "Die Artikel erscheinen öffentlich mit ihrem ursprünglichen Datum. Sie können einzelne Artikel später depublizieren.",
                ),
            confirmLabel = gettext("Freigeben (%1)", count),
            confirmIcon = ActionIcon.APPROVE,
            confirmStyle = ButtonStyle.SUCCESS,
            extraLines = listOf(gettext("Anzahl der Artikel: %1", count)),
            focusCancel = true,
        ) {
            // The button stays out of reach until the call is answered (a double click must not send the same ids twice).
            button.disabled = true
            AppScope.launch {
                val result = guarded { rpcService<IArticleImportService>().approveImportedArticles(batch.map { it.id }) }
                if (result == null) {
                    button.disabled = false
                    return@launch
                }
                liveRegion.removeAll()
                liveRegion.div(gettext("Freigegeben: %1, übersprungen: %2.", result.approvedCount, result.skipped.size))
                if (result.skipped.isNotEmpty()) {
                    val details = Tag(TAG.DETAILS)
                    details.add(Tag(TAG.SUMMARY, content = tr("Übersprungene Artikel anzeigen")))
                    val list = SimplePanel()
                    result.skipped.forEach { skip ->
                        // The title is untrusted text, the reason a translated sentence: two elements, never one glued string.
                        val line = list.div { addCssClasses("text-muted") }
                        skip.title?.takeIf { it.isNotBlank() }?.let {
                            line.untrustedSpan(it)
                            line.span(" – ")
                        }
                        line.span(bulkSkipReasonText(skip.reason))
                    }
                    details.add(list)
                    liveRegion.add(details)
                }
                if (result.approvedCount >
                    0
                ) {
                    notifySuccess(gettext("Freigegeben: %1, übersprungen: %2.", result.approvedCount, result.skipped.size))
                }
                onChanged()
            }
        }
    }
}

private fun bulkSkipReasonText(reason: ArticleBulkSkipReason): String =
    when (reason) {
        ArticleBulkSkipReason.OWN_IMPORT -> tr("Von Ihnen importiert")
        ArticleBulkSkipReason.NOT_IMPORTED -> tr("Kein importierter Artikel")
        ArticleBulkSkipReason.NOT_SUBMITTED -> tr("Bereits entschieden")
        ArticleBulkSkipReason.NOT_FOUND -> tr("Nicht mehr vorhanden")
    }

private fun renderReviewSummaryCard(
    panel: SimplePanel,
    summary: ArticleSummaryDto,
    onChanged: () -> Unit,
) {
    val card = panel.vPanel(spacing = 6) { addCssClass("lapis-data-card") }
    val headerRow = card.hPanel(spacing = 8) { addCssClasses("align-items-center flex-wrap") }
    headerRow.untrustedCardTitle(summary.title)
    summary.mcpAgentLabel?.let { headerRow.agentOriginLine(it) }
    card.untrustedDiv(summary.excerpt) { addCssClasses("text-muted small") }
    card.articleBylineLine(summary.byline)

    if (summary.authorIsSelf) {
        card.div(tr("Eigener Artikel — Freigabe durch ein anderes Vorstandsmitglied.")) {
            addCssClasses("text-muted small fst-italic")
        }
        return
    }

    val detailPanel = card.vPanel(spacing = 8) { hide() }
    val openButton = card.actionButton(ActionIcon.VIEW, tr("Ansehen"), style = ButtonStyle.OUTLINEPRIMARY)
    var loaded = false
    openButton.onClick {
        if (detailPanel.visible) {
            detailPanel.hide()
            return@onClick
        }
        detailPanel.show()
        if (loaded) return@onClick
        loaded = true
        AppScope.launch {
            val review = guarded { rpcService<IArticleService>().getArticleForReview(summary.id) }
            if (review == null) return@launch
            review.mcpAgentLabel?.let { label ->
                detailPanel.hPanel(spacing = 8) { addCssClasses("align-items-center flex-wrap") }.agentOriginLine(label)
            }
            articlePreviewFrame(detailPanel, review.title, review.excerpt, review.coverImageUrl, review.renderedBodyHtml)
            val actionRow = detailPanel.hPanel(spacing = 8)
            val approveButton = actionRow.actionButton(ActionIcon.APPROVE, tr("Genehmigen"), style = ButtonStyle.SUCCESS)
            val rejectButton = actionRow.actionButton(ActionIcon.REJECT, tr("Ablehnen"), style = ButtonStyle.OUTLINEDANGER)
            actionRow.actionButton(ActionIcon.EDIT, tr("Autorenzeile ändern"), style = ButtonStyle.OUTLINESECONDARY) {
                onClick { changeBylineAsBoard(summary, onChanged) }
            }
            approveButton.onClick {
                confirmDialog(
                    title = tr("Artikel genehmigen"),
                    message = tr("Möchten Sie diesen Artikel wirklich veröffentlichen?"),
                    confirmLabel = tr("Genehmigen"),
                    confirmIcon = ActionIcon.APPROVE,
                    // The author line goes public with the article: the approver sees exactly what will be shown.
                    extraLines = listOf(sanitizeUntrustedI18nText(articleBylineSummary(summary.byline))),
                ) {
                    AppScope.launch {
                        val result = guarded { rpcService<IArticleService>().approveArticle(summary.id) }
                        if (result != null) {
                            notifySuccess(tr("Artikel veröffentlicht."))
                            onChanged()
                        }
                    }
                }
            }
            rejectButton.onClick {
                confirmWithReasonDialog(
                    title = tr("Artikel ablehnen"),
                    message = tr("Möchten Sie diesen Artikel ablehnen?"),
                    reasonLabel = tr("Begründung (optional)"),
                    reasonRequired = false,
                    confirmLabel = tr("Ablehnen"),
                    confirmIcon = ActionIcon.REJECT,
                    reasonMaxLength = 1000,
                    reasonPlaceholder = tr("z. B. Thema ist bereits abgedeckt"),
                ) { reason ->
                    AppScope.launch {
                        val result = guarded { rpcService<IArticleService>().rejectArticle(summary.id, reason) }
                        if (result != null) {
                            notifySuccess(tr("Artikel abgelehnt."))
                            onChanged()
                        }
                    }
                }
            }
        }
    }
}

// -- "Veröffentlicht" (BOARD/ADMIN) --

private fun renderPublishedTab(panel: SimplePanel) {
    val listPanel = panel.simplePanel { addCssClass("lapis-card-list") }

    fun load() {
        listPanel.removeAll()
        AppScope.launch {
            val published = guarded { rpcService<IArticleService>().listPublishedArticles() }
            if (published == null) {
                listPanel.dataErrorState(onRetry = ::load)
                return@launch
            }
            if (published.isEmpty()) {
                listPanel.p(tr("Keine veröffentlichten Artikel.")) { addCssClasses("text-muted") }
                return@launch
            }
            published.forEach { summary -> renderPublishedSummaryCard(listPanel, summary, ::load) }
        }
    }
    load()
}

private fun renderPublishedSummaryCard(
    panel: SimplePanel,
    summary: ArticleSummaryDto,
    onChanged: () -> Unit,
) {
    val card = panel.vPanel(spacing = 6) { addCssClass("lapis-data-card") }
    val headerRow = card.hPanel(spacing = 8) { addCssClasses("align-items-center flex-wrap") }
    headerRow.untrustedCardTitle(summary.title)
    if (summary.imported) headerRow.typeBadge(tr("Importiert"), "secondary")
    if (summary.slug != null) {
        headerRow.untrustedLink(tr("Ansehen"), url = "/aktuelles/${summary.slug}", target = "_blank", className = "small")
    }
    summary.mcpAgentLabel?.let { headerRow.agentOriginLine(it) }
    card.untrustedDiv(summary.excerpt) { addCssClasses("text-muted small") }
    card.articleBylineLine(summary.byline)
    if (!summary.hasCover) {
        card.div(tr("Ohne Titelbild")) { addCssClasses("text-muted small") }
    }

    // V1.9.105: the import brings no image along -- the board adds it here, one by one (same upload card as the editor).
    if (summary.imported) {
        val coverHost = card.div { hide() }
        var coverBuilt = false
        card.actionButton(ActionIcon.UPLOAD, tr("Titelbild"), style = ButtonStyle.OUTLINESECONDARY) {
            onClick {
                if (!coverBuilt) {
                    coverBuilt = true
                    val publicUrl = if (summary.hasCover) "/aktuelles/${summary.slug}/bild" else null
                    renderArticleCoverCard(coverHost, summary.id, publicUrl, summary.title) { onChanged() }
                }
                if (coverHost.visible) coverHost.hide() else coverHost.show()
            }
        }
    }
    val unpublishButton = card.actionButton(ActionIcon.REVOKE, tr("Depublizieren"), style = ButtonStyle.OUTLINEDANGER)
    if (summary.authorIsSelf) {
        unpublishButton.disabled = true
        card.div(tr("Eigener Artikel — Depublizieren durch ein anderes Vorstandsmitglied.")) {
            addCssClasses("text-muted small fst-italic")
        }
        return
    }
    card.actionButton(ActionIcon.EDIT, tr("Autorenzeile ändern"), style = ButtonStyle.OUTLINESECONDARY) {
        onClick { changeBylineAsBoard(summary, onChanged) }
    }
    unpublishButton.onClick {
        confirmWithReasonDialog(
            title = tr("Artikel depublizieren"),
            message = tr("Möchten Sie diesen Artikel wirklich von der Webseite nehmen?"),
            reasonLabel = tr("Begründung (Pflicht, 10–1000 Zeichen)"),
            reasonRequired = true,
            reasonMinLength = 10,
            reasonMaxLength = 1000,
            showCounter = true,
            confirmLabel = tr("Depublizieren"),
            confirmIcon = ActionIcon.REVOKE,
        ) { reason ->
            val safeReason = reason ?: return@confirmWithReasonDialog
            AppScope.launch {
                val result = guarded { rpcService<IArticleService>().unpublishArticle(summary.id, safeReason) }
                if (result != null) {
                    notifySuccess(tr("Artikel depubliziert."))
                    onChanged()
                }
            }
        }
    }
}

/** V1.9.105: the board's author-line dialog -> `setBylineAsBoard`, then reload the list so the card shows the new line. */
private fun changeBylineAsBoard(
    summary: ArticleSummaryDto,
    onChanged: () -> Unit,
) {
    articleBylineBoardDialog(currentByline = summary.byline, currentKind = summary.bylineKind) { input ->
        AppScope.launch {
            val result = guarded { rpcService<IArticleService>().setBylineAsBoard(summary.id, input) }
            if (result != null) {
                notifySuccess(tr("Autorenzeile gespeichert."))
                onChanged()
            }
        }
    }
}
