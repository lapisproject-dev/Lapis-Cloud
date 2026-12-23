package network.lapis.cloud.server.clientversion

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.io.File

// V1.9.382: the group chat screens. None of them owns a timer -- the ONLY file of the messaging that does is `MessagingEvents.kt` (one
// EventSource, a debounce, a watchdog and a visible-tab poll); the name search debounces with one `setTimeout` in `MemberPersonSearch.kt`.
private val GROUP_FILES =
    listOf(
        "GroupChatRpc.kt",
        "GroupChatTexts.kt",
        "GroupChatListRows.kt",
        "GroupChatSection.kt",
        "GroupChatView.kt",
        "GroupChatMessageActions.kt",
        "GroupChatMembersPanel.kt",
        "GroupChatCreateForm.kt",
        "GroupChatBoardReportsSection.kt",
        "OrganizationGroupChatSettings.kt",
    )

/**
 * V1.9.34 -- direct messages and volunteer-allowance declarations are personal data. A tripwire on the source of the three new client
 * files (same heuristic as [ClientSelfServicePiiTripwireTest]; behavioural evidence is in the Karma tests `DirectMessageConversationDomTest`,
 * `UnreadMessagesCounterTest`, `VolunteerAllowanceDeclarationsCardDomTest`):
 *
 * - (a) no console, no browser storage, no exception `message`;
 * - (b) no message body, name or recorder reaches a toast, the route, the document title or the history;
 * - (c) no timer in the counter or the conversation view (the counter refreshes on events only -- no polling);
 * - (d) `CommunicationScreen.kt` never combines `unreadCount` with a timer API;
 * - (e) V1.9.36: the tab-return listeners of the counter exist only together with the timestamp throttle (no timer), and no navigation
 *   target built from a message/person field (the `SINK` already covers `navigateTo`/`window.location`).
 */

private val PII_FILES =
    listOf(
        "DirectMessageConversation.kt",
        "UnreadMessagesCounter.kt",
        "VolunteerAllowanceDeclarationsCard.kt",
        // V1.9.36
        "NavbarUnreadIndicator.kt",
        "DirectMessagePartnerList.kt",
        "DirectMessageReplyForm.kt",
        // V1.9.233
        "DirectMessageComposerAttachments.kt",
        "DirectMessageHttp.kt",
        // V1.9.237: the search term, the typed text and file names never reach a log, a storage, an address or a toast. (Not in NO_TIMER_FILES:
        // the name search debounces with ONE setTimeout per keystroke burst -- a timeout, never a polling timer.)
        "DirectMessageComposeView.kt",
        "DirectMessageDiscoverabilitySection.kt",
        "MessagesScreen.kt",
        // V1.9.382: group chats. Names and texts of the groups never reach a log, a storage, an address, a title or a toast.
        "MessagingEvents.kt",
        "MemberPersonSearch.kt",
    ) + GROUP_FILES
private val NO_TIMER_FILES =
    listOf(
        "UnreadMessagesCounter.kt",
        "DirectMessageConversation.kt",
        "NavbarUnreadIndicator.kt",
        "DirectMessagePartnerList.kt",
        "DirectMessageReplyForm.kt",
        // V1.9.233
        "DirectMessageComposerAttachments.kt",
        "DirectMessageHttp.kt",
    ) + GROUP_FILES

private val SOURCES =
    File("../lapis-client/src/jsMain/kotlin")
        .let { if (it.exists()) it else File("lapis-client/src/jsMain/kotlin") }

private fun codeLines(file: File): List<String> =
    file.readLines().filterNot { it.trimStart().let { l -> l.startsWith("//") || l.startsWith("*") || l.startsWith("/*") } }

private fun sourceOf(name: String): File = SOURCES.walkTopDown().first { it.isFile && it.name == name }

private val FORBIDDEN_API = Regex("""\bconsole\.|\blocalStorage\b|\bsessionStorage\b|\.message\b""")
private val PII_FIELDS =
    "body|senderDisplayName|recipientDisplayName|recordedByDisplayName|otherDisplayName|partnerDisplayName|displayName|" +
        "fileName|fileLabel|groupName|inviterDisplayName|inviteeDisplayName|subjectDisplayName"
private val SINK = Regex("""(?:notify\w*|toast\w*|navigateTo|document\.title|window\.location|history\.).*\b(?:$PII_FIELDS)\b""")
private val TIMER =
    Regex("""\bsetInterval\b|\bsetTimeout\b|window\.setTimeout\b|window\.setInterval\b|\brequestAnimationFrame\b|\bdelay\(""")
private val UNREAD_WITH_TIMER = Regex("""unreadCount.*(?:setInterval|setTimeout|delay\()|(?:setInterval|setTimeout|delay\().*unreadCount""")

class ClientDirectMessagePiiTripwireTest :
    FunSpec({
        test("the files never use console, browser storage or an exception message") {
            val findings =
                PII_FILES.flatMap { name ->
                    codeLines(sourceOf(name)).filter { FORBIDDEN_API.containsMatchIn(it) }.map { "$name: ${it.trim()}" }
                }
            findings shouldBe emptyList()
        }

        test("no personal-data field reaches a toast, the route, the title or the history") {
            val findings =
                PII_FILES.flatMap { name ->
                    codeLines(sourceOf(name)).filter { SINK.containsMatchIn(it) }.map { "$name: ${it.trim()}" }
                }
            findings shouldBe emptyList()
        }

        test("the counter and the conversation view have no timer (no polling)") {
            val findings =
                NO_TIMER_FILES.flatMap { name ->
                    codeLines(sourceOf(name)).filter { TIMER.containsMatchIn(it) }.map { "$name: ${it.trim()}" }
                }
            findings shouldBe emptyList()
        }

        test("CommunicationScreen never combines unreadCount with a timer API") {
            val findings = codeLines(sourceOf("CommunicationScreen.kt")).filter { UNREAD_WITH_TIMER.containsMatchIn(it) }
            findings shouldBe emptyList()
        }

        test("the counter's tab-return listeners come with the throttle constant and without any timer") {
            val lines = codeLines(sourceOf("UnreadMessagesCounter.kt"))
            val text = lines.joinToString("\n")
            text.contains("addEventListener(\"visibilitychange\"") shouldBe true
            text.contains("addEventListener(\"focus\"") shouldBe true
            text.contains("TAB_RETURN_REFRESH_THROTTLE_MS") shouldBe true
            lines.filter { TIMER.containsMatchIn(it) } shouldBe emptyList()
        }

        test("MessagingEvents is the only messaging file with timers; its address is one fixed string") {
            val lines = codeLines(sourceOf("MessagingEvents.kt"))
            lines.any { TIMER.containsMatchIn(it) } shouldBe true
            val url = lines.filter { it.contains("const val MESSAGING_EVENTS_URL") }
            url.size shouldBe 1
            url.single().contains("\"/api/messaging/events\"") shouldBe true
            lines.any { it.contains("MESSAGING_EVENTS_URL +") || it.contains("\"/api/messaging/events?") } shouldBe false
            val text = lines.joinToString("\n")
            text.contains("MESSAGING_DEBOUNCE_MS = 500") shouldBe true
            text.contains("MESSAGING_WATCHDOG_MS = 60_000") shouldBe true
            text.contains("MESSAGING_POLL_MS = 60_000") shouldBe true
            // the poll runs only while the tab is visible
            text.contains("if (isTabVisible()) fire()") shouldBe true
            // every timer API of the other messaging files is the known debounce of the name searches
            val others =
                PII_FILES.filterNot {
                    it == "MessagingEvents.kt" ||
                        it == "MemberPersonSearch.kt" ||
                        it == "DirectMessageComposeView.kt"
                }
            others.flatMap { name -> codeLines(sourceOf(name)).filter { TIMER.containsMatchIn(it) }.map { "$name: ${it.trim()}" } } shouldBe
                emptyList()
        }

        test("the group chat screens put foreign text only through the untrusted-text helpers") {
            val direct =
                Regex(
                    """\b(?:div|span|p|h\d|add)\(\s*(?:\w+\.)*(?:body|senderDisplayName|groupName|inviterDisplayName|inviteeDisplayName|subjectDisplayName|displayName|name)\b""",
                )
            val raw =
                Regex(
                    """\.content\s*=\s*(?:\w+\.)*(?:body|senderDisplayName|groupName|inviterDisplayName|inviteeDisplayName|subjectDisplayName|displayName|name)\b""",
                )
            GROUP_FILES.flatMap { name ->
                codeLines(sourceOf(name))
                    .filter { direct.containsMatchIn(it) || raw.containsMatchIn(it) }
                    .map { "$name: ${it.trim()}" }
            } shouldBe emptyList()
        }

        test("the navbar envelope links to a fixed section target without any id or personal field") {
            val lines = codeLines(sourceOf("NavbarUnreadIndicator.kt"))
            // V1.9.231: the target is the plain route (no parameter at all)
            lines.any { it.contains("section=") } shouldBe false
            val target = lines.filter { it.contains("setAttribute(\"href\"") }
            target.size shouldBe 1
            target.single().contains("Routes.MESSAGES") shouldBe true
            target.single().contains("memberId") shouldBe false
            lines.filter { SINK.containsMatchIn(it) } shouldBe emptyList()
        }

        test("the detectors see what they are meant to see") {
            TIMER.containsMatchIn("""window.setInterval(f, 10)""") shouldBe true
            TIMER.containsMatchIn("""requestAnimationFrame(f)""") shouldBe true
            SINK.containsMatchIn("""notifyError(partner.partnerDisplayName)""") shouldBe true
            FORBIDDEN_API.containsMatchIn("""notify(e.message)""") shouldBe true
            FORBIDDEN_API.containsMatchIn("""console.log(x)""") shouldBe true
            FORBIDDEN_API.containsMatchIn("""val message = x""") shouldBe false
            SINK.containsMatchIn("""notifyError(dto.body)""") shouldBe true
            SINK.containsMatchIn("""navigateTo("/m/" + message.recipientDisplayName)""") shouldBe true
            SINK.containsMatchIn("""notifySuccess(tr("Antwort wurde gesendet."))""") shouldBe false
            SINK.containsMatchIn("""notifyError(attachmentRefusalText(code, draft.fileLabel))""") shouldBe true
            TIMER.containsMatchIn("""window.setTimeout({ refresh() }, 5000)""") shouldBe true
            TIMER.containsMatchIn("""delay(1000)""") shouldBe true
            TIMER.containsMatchIn("""UnreadMessages.refresh()""") shouldBe false
            UNREAD_WITH_TIMER.containsMatchIn("""delay(100); rpc.unreadCount()""") shouldBe true
            UNREAD_WITH_TIMER.containsMatchIn("""markReadThenRefreshCounter(ids)""") shouldBe false
        }
    })
