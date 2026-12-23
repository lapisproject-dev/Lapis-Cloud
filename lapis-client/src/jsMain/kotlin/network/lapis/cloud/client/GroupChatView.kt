package network.lapis.cloud.client

import io.kvision.core.onClick
import io.kvision.html.Button
import io.kvision.html.ButtonStyle
import io.kvision.html.H2
import io.kvision.html.div
import io.kvision.html.span
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import io.kvision.panel.hPanel
import io.kvision.panel.simplePanel
import io.kvision.panel.vPanel
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.ChatGroupDetailDto
import network.lapis.cloud.shared.domain.ChatGroupInvitationDto
import network.lapis.cloud.shared.domain.ChatGroupMessageDto
import network.lapis.cloud.shared.domain.ChatGroupMessageKind
import network.lapis.cloud.shared.domain.ChatGroupReportDto
import network.lapis.cloud.shared.domain.ChatGroupRole
import network.lapis.cloud.shared.domain.GroupChatRules
import network.lapis.cloud.shared.rpc.GroupChatUnavailableException
import org.w3c.dom.HTMLElement

/** Messages per page: the size of the direct-message page. */
internal const val GROUP_CHAT_PAGE_SIZE = 50

internal const val GROUP_CHAT_HEADING_ID = "lapis-group-chat-heading"
internal const val GROUP_CHAT_LOG_ID = "lapis-group-chat-log"

/**
 * Is the end of the log in view? The page scrolls (there is no inner scroller): the bottom edge of the log is inside the viewport. A scroll-position
 * check (no timer, no observer); a seam so tests can say "yes" or "no".
 */
internal fun logIsAtEnd(log: HTMLElement?): Boolean = log == null || log.getBoundingClientRect().bottom <= window.innerHeight + 4

/** Brings the last message into view (the page scrolls). */
internal fun scrollLogToEnd(log: HTMLElement?) {
    (log?.lastElementChild as? HTMLElement)?.let { it.asDynamic().scrollIntoView(js("({ block: 'end', behavior: 'auto' })")) }
}

/** What the view shows: the oldest message first. */
private class GroupChatState {
    var detail: ChatGroupDetailDto? = null
    val messages = mutableListOf<ChatGroupMessageDto>()
    var nextBeforeSentAt: LocalDateTime? = null
    var nextBeforeId: String? = null
    var pending = 0

    /** The sentences ('gemeldet', the frozen sentence) per message id: they survive a rebuild of the log. */
    val notices = mutableMapOf<String, String>()
    var reports: List<ChatGroupReportDto> = emptyList()
    var invitations: List<ChatGroupInvitationDto> = emptyList()
    var lastMarkedId: String? = null
}

/**
 * V1.9.382 -- one group chat: heading, the members (a closed disclosure), the reports (leadership, only when there are some), the history (oldest
 * on top, "Ältere Nachrichten laden"), the input and the foot ("Verlassen" / "Auflösen"). No id or name travels in the address; leaving the view
 * returns to the list and gives the focus back to the row ([onBack] gets the group id).
 *
 * The live signal ([MessagingEvents]) reloads the newest page and merges it by id. A new message is appended only while the end of the log is in
 * view ([isAtEnd]); otherwise a button "%1 neue Nachrichten" appears (the focus then goes to the first new message). One polite live region says
 * only the NUMBER. The value of the input is never touched by a reload. The read pointer advances only for a visible tab with the end in view.
 */
internal fun SimplePanel.groupChatView(
    groupId: String,
    rpc: GroupChatRpc,
    onBack: (String) -> Unit,
    openInviteOnLoad: Boolean = false,
    isAtEnd: (HTMLElement?) -> Boolean = ::logIsAtEnd,
    isTabVisible: () -> Boolean = { document.asDynamic().visibilityState == "visible" },
) {
    val state = GroupChatState()
    val listenerKey = "group-chat-view"
    val host = this
    val head = simplePanel()
    val body = simplePanel()
    var gone = false
    var forceRebuild = false
    var membersOpen = openInviteOnLoad
    var reportsOpen = false
    var logDirty = false
    var renderedNewestId: String? = null
    lateinit var render: () -> Unit
    lateinit var catchUpLog: () -> Unit

    fun leave() {
        MessagingEvents.unregister(listenerKey)
        onBack(groupId)
    }

    head.backButton(tr("Zur Liste")) { leave() }

    fun showUnavailable() {
        MessagingEvents.unregister(listenerKey)
        gone = true
        body.removeAll()
        body.div(tr("Dieser Gruppenchat ist nicht verfügbar."), className = "text-muted my-2").setAttribute("role", "status")
    }

    suspend fun loadDetail(): Boolean {
        val detail =
            guardedCatching<GroupChatUnavailableException, ChatGroupDetailDto>(onRefused = { showUnavailable() }) {
                rpc.getGroup(groupId)
            } ?: return false
        state.detail = detail
        val leads = detail.myRole != ChatGroupRole.MEMBER
        state.invitations =
            if (leads) {
                guarded { rpc.listGroupPendingInvitations(groupId) } ?: emptyList()
            } else {
                emptyList()
            }
        state.reports =
            if (leads) {
                guarded { rpc.listGroupReports(groupId) } ?: emptyList()
            } else {
                emptyList()
            }
        return true
    }

    fun logElement(): HTMLElement? = document.getElementById(GROUP_CHAT_LOG_ID) as? HTMLElement

    suspend fun markReadIfSeen() {
        // Only what is actually on the screen counts as read (a merged but not yet rendered message does not).
        val newest = renderedNewestId ?: return
        if (newest == state.lastMarkedId || !isTabVisible() || !isAtEnd(logElement())) return
        if (guarded { rpc.markGroupRead(groupId, newest) } != null) {
            state.lastMarkedId = newest
            UnreadMessages.refresh()
        }
    }

    /** Merges a freshly loaded newest page: known ids are replaced (their state may have changed), unknown ones are appended. */
    fun mergeNewest(items: List<ChatGroupMessageDto>): List<ChatGroupMessageDto> {
        val known = state.messages.map { it.id }.toSet()
        val added = items.filter { it.id !in known }
        val byId = items.associateBy { it.id }
        for (i in state.messages.indices) byId[state.messages[i].id]?.let { state.messages[i] = it }
        state.messages += added.sortedWith(compareBy({ it.sentAt }, { it.id }))
        return added
    }

    suspend fun reloadNewest(initial: Boolean) {
        val limit = if (initial) GROUP_CHAT_PAGE_SIZE else minOf(maxOf(state.messages.size, GROUP_CHAT_PAGE_SIZE), GroupChatRules.PAGE_MAX)
        val page =
            guardedCatching<GroupChatUnavailableException, network.lapis.cloud.shared.domain.ChatGroupMessagePageDto>(
                onRefused = { showUnavailable() },
            ) { rpc.listGroupMessages(groupId, null, null, limit) } ?: return
        if (initial) {
            state.messages.clear()
            state.messages += page.items.reversed()
            state.nextBeforeSentAt = page.nextBeforeSentAt
            state.nextBeforeId = page.nextBeforeId
            return
        }
        val wasAtEnd = isAtEnd(logElement())
        val added = mergeNewest(page.items.reversed())
        if (added.isNotEmpty() && !wasAtEnd) state.pending += added.count { it.kind == ChatGroupMessageKind.TEXT }
    }

    fun renderMessages(log: SimplePanel) {
        state.messages.forEach { message ->
            val row = log.vPanel(spacing = 2) { addCssClasses("py-1") }
            row.setAttribute("data-message-id", message.id)
            if (message.kind == ChatGroupMessageKind.SYSTEM) {
                row.groupSystemLine(message)
            } else {
                row.addCssClasses(if (message.mine) "ms-auto text-end" else "me-auto")
                row.groupMessageBubble(message)
                row.groupMessageActions(
                    groupId = groupId,
                    message = message,
                    myRole = state.detail?.myRole ?: ChatGroupRole.MEMBER,
                    rpc = rpc,
                    notice = state.notices[message.id].orEmpty(),
                    onNotice = { text -> if (text.isBlank()) state.notices.remove(message.id) else state.notices[message.id] = text },
                    onClosed = { catchUpLog() },
                    onChanged = {
                        AppScope.launch {
                            reloadNewest(initial = false)
                            forceRebuild = true
                            render()
                        }
                    },
                )
            }
        }
    }

    // The skeleton (heading, toolbar, composer) is built once; a live signal only refreshes the parts the person is not working in, so a
    // half-typed message, the invite search and open confirmations survive a reload.
    var skeletonBuilt = false
    var footRole: ChatGroupRole? = null
    lateinit var title: H2
    lateinit var live: io.kvision.html.Div
    lateinit var reportsToggle: Button
    lateinit var membersHost: SimplePanel
    lateinit var reportsHost: SimplePanel
    lateinit var logHost: SimplePanel
    lateinit var footHost: SimplePanel

    fun hasFocus(panel: SimplePanel): Boolean {
        val active = document.activeElement ?: return false
        return panel.getElement()?.contains(active) == true
    }

    // A live reload must not tear down what the person is operating inside the log: an open action panel ("Melden", a confirmation). Only an
    // OPEN panel counts (neither a status sentence nor the focus does: both stay for good). The state is merged anyway; the log is caught up
    // when the panel closes ([catchUpLog]).
    fun logIsBusy(): Boolean = logHost.getElement()?.querySelector("[aria-expanded=\"true\"]") != null

    fun hasOpenConfirm(panel: SimplePanel): Boolean = panel.getElement()?.querySelector(".$INLINE_CONFIRM_CLASS") != null

    fun renderLogArea() {
        // The focus on a "..." survives the rebuild (the row is found again by the id of its message).
        val focusedId = (document.activeElement as? HTMLElement)?.closest("[data-message-id]")?.getAttribute("data-message-id")
        logHost.removeAll()
        if (state.nextBeforeId != null) {
            val older = newActionButton(ActionIcon.REFRESH, tr("Ältere Nachrichten laden"), ButtonStyle.OUTLINESECONDARY, small = true)
            older.onClick {
                val before = document.documentElement?.scrollHeight ?: 0
                AppScope.launch {
                    val page =
                        guarded { rpc.listGroupMessages(groupId, state.nextBeforeSentAt, state.nextBeforeId, GROUP_CHAT_PAGE_SIZE) }
                            ?: return@launch
                    state.messages.addAll(0, page.items.reversed())
                    state.nextBeforeSentAt = page.nextBeforeSentAt
                    state.nextBeforeId = page.nextBeforeId
                    forceRebuild = true
                    render()
                    // Keep what the person was looking at where it was.
                    val after = document.documentElement?.scrollHeight ?: before
                    window.scrollBy(0.0, (after - before).toDouble())
                }
            }
            logHost.add(older)
        }
        val log = logHost.vPanel(spacing = 2) { addCssClasses("border rounded p-2 my-2") }
        log.setAttribute("id", GROUP_CHAT_LOG_ID)
        log.setAttribute("role", "log")
        log.setAttribute("aria-label", gettext("Nachrichten"))
        if (state.messages.isEmpty()) log.div(tr("Noch keine Nachrichten."), className = "text-muted")
        renderMessages(log)
        if (state.pending > 0) {
            val jump =
                newActionButton(ActionIcon.REFRESH, groupNewMessagesText(state.pending), ButtonStyle.OUTLINEPRIMARY, small = true)
            jump.onClick {
                state.pending = 0
                forceRebuild = true
                render()
                scrollLogToEnd(logElement())
                AppScope.launch { markReadIfSeen() }
            }
            logHost.add(jump)
        }
        renderedNewestId = state.messages.lastOrNull()?.id
        logDirty = false
        if (focusedId != null) {
            (logHost.getElement()?.querySelector("[data-message-id=\"$focusedId\"] .lapis-group-chat-more") as? HTMLElement)?.focus()
        }
    }

    // An action panel was closed: what a live signal merged meanwhile is drawn now.
    catchUpLog = {
        if (logDirty && !logIsBusy()) {
            val atEnd = isAtEnd(logElement())
            renderLogArea()
            if (atEnd) {
                scrollLogToEnd(logElement())
                AppScope.launch { markReadIfSeen() }
            }
        }
    }

    render = {
        val detail = state.detail
        if (detail != null && !gone) {
            val force = forceRebuild
            forceRebuild = false
            val leads = detail.myRole != ChatGroupRole.MEMBER
            if (!skeletonBuilt) {
                skeletonBuilt = true
                body.removeAll()
                title = H2(content = "", className = "h5")
                title.setAttribute("id", GROUP_CHAT_HEADING_ID)
                title.setAttribute("tabindex", "-1")
                body.add(title)
                live = body.div(className = "visually-hidden") { setAttribute("role", "status") }
                val toolbar = body.hPanel(spacing = 8) { addCssClass("flex-wrap") }
                val membersToggle = Button(tr("Mitglieder"), style = ButtonStyle.OUTLINESECONDARY)
                membersToggle.onClick {
                    membersOpen = !membersOpen
                    membersToggle.setAttribute("aria-expanded", membersOpen.toString())
                    forceRebuild = true
                    render()
                }
                membersToggle.setAttribute("aria-expanded", membersOpen.toString())
                toolbar.add(membersToggle)
                reportsToggle = Button(tr("Meldungen"), style = ButtonStyle.OUTLINESECONDARY)
                reportsToggle.setAttribute("aria-expanded", reportsOpen.toString())
                reportsToggle.onClick {
                    reportsOpen = !reportsOpen
                    reportsToggle.setAttribute("aria-expanded", reportsOpen.toString())
                    forceRebuild = true
                    render()
                }
                toolbar.add(reportsToggle)
                membersHost = body.simplePanel()
                reportsHost = body.simplePanel()
                logHost = body.simplePanel()
                groupChatComposer(body, groupId, rpc) { sent ->
                    state.messages += sent
                    state.pending = 0
                    // Only the log is rebuilt: the composer keeps its own (now empty) field and its focus.
                    renderLogArea()
                    scrollLogToEnd(logElement())
                }
                footHost = body.simplePanel()
            }
            title.content = sanitizeUntrustedI18nText(detail.name)
            live.content = if (state.pending > 0) groupNewMessagesText(state.pending) else ""
            reportsToggle.visible = leads && state.reports.isNotEmpty()
            if (force || !(hasFocus(membersHost) || hasOpenConfirm(membersHost))) {
                membersHost.removeAll()
                if (membersOpen) {
                    membersHost.vPanel(spacing = 4) { addCssClasses("border rounded p-2 my-2") }.groupMembersPanel(
                        detail = detail,
                        pendingInvitations = state.invitations,
                        rpc = rpc,
                        reload = {
                            AppScope.launch {
                                if (loadDetail()) {
                                    forceRebuild = true
                                    render()
                                }
                            }
                        },
                    )
                }
            }
            if (force || !(hasFocus(reportsHost) || hasOpenConfirm(reportsHost))) {
                reportsHost.removeAll()
                if (leads && reportsOpen) {
                    reportsHost.groupReportsPanel(groupId = groupId, reports = state.reports, rpc = rpc) {
                        AppScope.launch {
                            loadDetail()
                            forceRebuild = true
                            render()
                        }
                    }
                }
            }
            if (force || !logIsBusy()) renderLogArea() else logDirty = true
            if (footRole != detail.myRole || (force && !hasFocus(footHost))) {
                footRole = detail.myRole
                footHost.removeAll()
                groupChatFoot(footHost, detail, groupId, rpc) { leave() }
            }
        }
    }

    AppScope.launch {
        if (!loadDetail()) return@launch
        reloadNewest(initial = true)
        render()
        scrollLogToEnd(logElement())
        markReadIfSeen()
    }
    // The live signal: reload the newest page and the members (also after "removed" or "dissolved": then the view says so).
    MessagingEvents.register(listenerKey) {
        if (host.getElement()?.isConnected != true) {
            MessagingEvents.unregister(listenerKey)
        } else {
            AppScope.launch {
                if (!loadDetail()) return@launch
                reloadNewest(initial = false)
                render()
                markReadIfSeen()
            }
        }
    }
}

/** The input at the foot: a labelled text area and "Senden". A reload of the log never rebuilds it. */
private fun groupChatComposer(
    parent: SimplePanel,
    groupId: String,
    rpc: GroupChatRpc,
    onSent: (ChatGroupMessageDto) -> Unit,
) {
    val form = parent.lapisForm()
    val field = form.textAreaField(label = tr("Nachricht"), rows = 3, required = true)
    val send = newActionButton(ActionIcon.SEND, tr("Senden"), ButtonStyle.OUTLINEPRIMARY)
    form.buttons(primary = send)
    send.onClick {
        form.submit(send) {
            val message = guarded { rpc.sendGroupMessage(groupId, field.value.trim()) }
            if (message != null) {
                field.setValue("")
                onSent(message)
            }
        }
    }
}

/** "Verlassen" for everybody, "Auflösen" for the leadership of the group; both with an inline confirmation. */
private fun groupChatFoot(
    parent: SimplePanel,
    detail: ChatGroupDetailDto,
    groupId: String,
    rpc: GroupChatRpc,
    onGone: () -> Unit,
) {
    val foot = parent.simplePanel()
    val row = foot.hPanel(spacing = 8) { addCssClasses("mt-2") }
    val confirmHost = foot.simplePanel()
    val leave = newActionButton(ActionIcon.LEAVE, tr("Verlassen"), ButtonStyle.OUTLINESECONDARY, small = true)
    leave.onClick {
        confirmHost.removeAll()
        confirmHost.inlineConfirm(
            question = tr("Möchten Sie den Gruppenchat wirklich verlassen?"),
            confirmLabel = tr("Verlassen"),
            icon = ActionIcon.LEAVE,
            onCancel = { confirmHost.removeAll() },
            onConfirm = { AppScope.launch { if (guarded { rpc.leaveGroup(groupId) } != null) onGone() } },
        )
    }
    row.add(leave)
    if (detail.myRole == ChatGroupRole.OWNER) {
        val dissolve = newActionButton(ActionIcon.DELETE, tr("Gruppenchat auflösen"), ButtonStyle.OUTLINESECONDARY, small = true)
        dissolve.onClick {
            confirmHost.removeAll()
            confirmHost.inlineConfirm(
                question = tr("Möchten Sie den Gruppenchat für alle auflösen? Das lässt sich nicht rückgängig machen."),
                confirmLabel = tr("Auflösen"),
                icon = ActionIcon.DELETE,
                onCancel = { confirmHost.removeAll() },
                onConfirm = { AppScope.launch { if (guarded { rpc.dissolveGroup(groupId) } != null) onGone() } },
            )
        }
        row.add(dissolve)
    }
}

/**
 * The open reports of one group (leadership only): reason, time, sender and text (foreign text, sanitized), "Meldung schließen". An escalated
 * report (against a member of the leadership) shows the badge "Beim Vorstand" and NO action. Never the reporter.
 */
internal fun SimplePanel.groupReportsPanel(
    groupId: String,
    reports: List<ChatGroupReportDto>,
    rpc: GroupChatRpc,
    onChanged: () -> Unit,
) {
    val panel = vPanel(spacing = 4) { addCssClasses("border rounded p-2 my-2") }
    reports.forEach { report ->
        val card = panel.vPanel(spacing = 2) { addCssClasses("border-bottom pb-2") }
        val line = card.hPanel(spacing = 8) { addCssClass("align-items-center") }
        line.span(reportReasonLabel(report.reason), className = "fw-bold small")
        line.span(formatSystemDateTime(report.createdAt), className = "text-muted small")
        if (report.escalated) line.statusBadge(tr("Beim Vorstand"), "secondary")
        card.untrustedDiv(report.senderDisplayName, className = "small")
        val text = report.body
        if (text !=
            null
        ) {
            card.untrustedDiv(text, className = "text-break")
        } else {
            card.div(visibilityText(report.visibility), className = "text-muted")
        }
        if (!report.escalated) {
            val close = newActionButton(ActionIcon.CLOSE, tr("Meldung schließen"), ButtonStyle.OUTLINESECONDARY, small = true)
            close.onClick {
                AppScope.launch {
                    if (guarded { rpc.resolveGroupReport(groupId, report.id) } != null) onChanged()
                }
            }
            card.add(close)
        }
    }
}
