package network.lapis.cloud.client

import io.kvision.i18n.gettext
import network.lapis.cloud.shared.domain.ChatGroupMessageVisibility
import network.lapis.cloud.shared.domain.ChatGroupReportReason
import network.lapis.cloud.shared.domain.ChatGroupRole
import network.lapis.cloud.shared.domain.ChatGroupSystemEvent

// V1.9.382 -- the fixed sentences of the group chat screens, as pure functions (testable without a DOM). Names that come from a person are
// passed through [sanitizeUntrustedI18nText] before they reach a catalog placeholder.

/**
 * The only answer to a refused retraction. The same sentence for "frozen by a report" and "unknown": the screen never tells the person
 * that a report exists, who filed it or what happens next.
 */
internal fun groupFrozenText(): String =
    gettext("Diese Nachricht lässt sich gerade nicht zurückziehen. Bitte versuchen Sie es später erneut.")

internal fun visibilityText(visibility: ChatGroupMessageVisibility): String =
    when (visibility) {
        ChatGroupMessageVisibility.VISIBLE -> ""
        ChatGroupMessageVisibility.RETRACTED -> gettext("Diese Nachricht wurde zurückgezogen.")
        ChatGroupMessageVisibility.MODERATED -> gettext("Diese Nachricht wurde ausgeblendet.")
        ChatGroupMessageVisibility.BLOCKED_BY_ME -> gettext("Nachricht einer blockierten Person")
        ChatGroupMessageVisibility.ERASED -> gettext("Diese Nachricht wurde gelöscht.")
    }

internal fun systemEventText(
    event: ChatGroupSystemEvent?,
    name: String?,
): String {
    val who = sanitizeUntrustedI18nText(name.orEmpty())
    return when (event) {
        ChatGroupSystemEvent.CREATED -> gettext("%1 hat den Gruppenchat angelegt.", who)
        ChatGroupSystemEvent.JOINED -> gettext("%1 ist beigetreten.", who)
        ChatGroupSystemEvent.LEFT -> gettext("%1 hat den Gruppenchat verlassen.", who)
        ChatGroupSystemEvent.REMOVED -> gettext("%1 wurde entfernt.", who)
        ChatGroupSystemEvent.OWNER_TRANSFERRED -> gettext("%1 leitet den Gruppenchat jetzt.", who)
        null -> ""
    }
}

internal fun groupRoleLabel(role: ChatGroupRole): String =
    when (role) {
        ChatGroupRole.OWNER -> gettext("Leitung")
        ChatGroupRole.MODERATOR -> gettext("Moderation")
        ChatGroupRole.MEMBER -> gettext("Mitglied")
    }

internal fun reportReasonLabel(reason: ChatGroupReportReason): String =
    when (reason) {
        ChatGroupReportReason.SPAM -> gettext("Spam")
        ChatGroupReportReason.HARASSMENT -> gettext("Belästigung")
        ChatGroupReportReason.ILLEGAL -> gettext("Rechtswidriger Inhalt")
        ChatGroupReportReason.OTHER -> gettext("Anderer Grund")
    }

/** "n neu" for 1..99, "99+ neu" from 100 -- the same badge as the conversations. */
internal fun unreadGroupBadge(n: Int): String = unreadPartnerBadge(n)

/** The member line of a list row. */
internal fun groupMemberCountText(count: Int): String = gettext("Mitglieder: %1", count)

/**
 * Runs [block] through [guarded], but a refusal of type [E] is answered by [onRefused] (an inline sentence) instead of a toast; the result is
 * then `null`. Every other failure keeps the normal handling of [guarded].
 */
internal suspend inline fun <reified E : Throwable, T> guardedCatching(
    crossinline onRefused: (E) -> Unit,
    crossinline block: suspend () -> T,
): T? =
    guarded {
        try {
            block()
        } catch (e: Throwable) {
            if (e is E) {
                onRefused(e)
                null
            } else {
                throw e
            }
        }
    }
