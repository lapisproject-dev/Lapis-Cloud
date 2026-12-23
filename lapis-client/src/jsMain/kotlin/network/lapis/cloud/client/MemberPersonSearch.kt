package network.lapis.cloud.client

import io.kvision.core.onClick
import io.kvision.html.Button
import io.kvision.html.ButtonStyle
import io.kvision.html.div
import io.kvision.html.span
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import io.kvision.panel.simplePanel
import kotlinx.browser.window
import kotlinx.coroutines.launch
import network.lapis.cloud.shared.domain.DirectMessageRecipientDto
import network.lapis.cloud.shared.domain.DirectMessageRules

/**
 * V1.9.382 -- the person search of the group chats (invitations): at least [DirectMessageRules.RECIPIENT_QUERY_MIN] characters, ONE
 * `setTimeout` per burst of keystrokes ([RECIPIENT_SEARCH_DEBOUNCE_MS]), shorter input makes NO call. The hits are buttons; [onPick] gets the
 * chosen person. The term and the names never reach a log, a storage, an address or a toast. The direct-message compose view keeps its own copy
 * of this logic (unchanged on purpose in this wave: a refactor there would only add risk).
 */
internal fun SimplePanel.memberPersonSearch(
    search: suspend (String) -> List<DirectMessageRecipientDto>,
    onPick: (DirectMessageRecipientDto) -> Unit,
    hitLabel: String,
) {
    val form = lapisForm()
    val field = form.textField(label = tr("Name des Mitglieds"), hint = tr("Mindestens 3 Zeichen"))
    val results = simplePanel()
    val status = div(className = "visually-hidden") { setAttribute("role", "status") }
    var timer: Int? = null
    var serial = 0

    fun renderHits(hits: List<DirectMessageRecipientDto>) {
        results.removeAll()
        hits.forEach { hit ->
            val name = sanitizeUntrustedI18nText(hit.displayName)
            val button = Button("", style = ButtonStyle.OUTLINESECONDARY, className = "lapis-dm-hit mb-1")
            button.setAttribute("type", "button")
            button.span(nameInitials(name), className = "lapis-dm-avatar") { setAttribute("aria-hidden", "true") }
            button.span(name)
            button.span(hitLabel, className = "text-muted small ms-auto")
            button.onClick { onPick(hit) }
            results.add(button)
        }
        status.content = if (hits.isEmpty()) tr("Keine Treffer.") else ""
        if (hits.isEmpty()) results.div(tr("Keine Treffer."), className = "text-muted")
    }

    fun runSearch(term: String) {
        val mine = ++serial
        AppScope.launch {
            val hits = guarded { search(term) } ?: return@launch
            if (mine == serial) renderHits(hits)
        }
    }
    field.subscribe { raw ->
        timer?.let { window.clearTimeout(it) }
        serial++
        val term = raw.trim()
        if (term.length < DirectMessageRules.RECIPIENT_QUERY_MIN) {
            results.removeAll()
            timer = null
        } else {
            timer = window.setTimeout({ runSearch(term) }, RECIPIENT_SEARCH_DEBOUNCE_MS)
        }
    }
}
