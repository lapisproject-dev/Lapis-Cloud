package network.lapis.cloud.client

import network.lapis.cloud.shared.domain.ChatGroupMessageVisibility
import network.lapis.cloud.shared.domain.ChatGroupReportReason
import network.lapis.cloud.shared.domain.ChatGroupRole
import network.lapis.cloud.shared.domain.ChatGroupSystemEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** V1.9.382 -- the fixed sentences: every state has one, none reveals a report, a hidden name never breaks the markup. */
class GroupChatTextsTest {
    @Test
    fun everyVisibilityHasASentence_exceptVisible() {
        assertEquals("", visibilityText(ChatGroupMessageVisibility.VISIBLE))
        ChatGroupMessageVisibility.entries.filter { it != ChatGroupMessageVisibility.VISIBLE }.forEach {
            assertTrue(visibilityText(it).isNotBlank(), "$it")
        }
    }

    @Test
    fun theFrozenSentence_neverMentionsAReport() {
        val text = groupFrozenText().lowercase()
        assertFalse(text.contains("meld") || text.contains("report") || text.contains("einfr") || text.contains("gesperrt"))
    }

    @Test
    fun systemEvents_nameThePerson_andNullIsEmpty() {
        assertTrue(systemEventText(ChatGroupSystemEvent.JOINED, "Ole").contains("Ole"))
        ChatGroupSystemEvent.entries.forEach { assertTrue(systemEventText(it, "Ole").isNotBlank()) }
        assertEquals("", systemEventText(null, "Ole"))
    }

    @Test
    fun rolesAndReasons_haveDistinctLabels() {
        assertEquals(
            ChatGroupRole.entries.size,
            ChatGroupRole.entries
                .map(::groupRoleLabel)
                .toSet()
                .size,
        )
        assertEquals(
            ChatGroupReportReason.entries.size,
            ChatGroupReportReason.entries
                .map(::reportReasonLabel)
                .toSet()
                .size,
        )
    }

    @Test
    fun unreadBadge_capsAt99Plus() {
        assertTrue(unreadGroupBadge(3).contains("3"))
        assertTrue(unreadGroupBadge(150).contains("99+"))
    }
}
