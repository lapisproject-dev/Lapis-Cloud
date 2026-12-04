package network.lapis.cloud.client

import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.SessionInfoDto
import org.w3c.dom.HTMLElement
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** V1.9.355: shared helpers of the `*MasterDetailDomTest` files of the converted screens. */
internal fun signIn(role: AccountRole) {
    MasterDetailFocus.clearAll()
    AppState.setSession(
        SessionInfoDto(memberId = "caller-1", displayName = "Test", role = role, expiresAt = LocalDateTime(2099, 1, 1, 0, 0)),
    )
}

internal const val NOT_FOUND_EXCEPTION = "network.lapis.cloud.shared.rpc.NotFoundException"

internal fun HTMLElement.recordLinks(): List<HTMLElement> = allOf("a[data-record-id]")

/** A record list: a real, URL-encoded link, no "Details anzeigen", no detail section below, an accessible name. */
internal fun HTMLElement.assertRecordList(
    base: String,
    id: String,
    label: String,
) {
    val link = recordLinks().single { it.getAttribute(RECORD_ID_ATTRIBUTE) == id }
    assertEquals("#${detailRoute(base, id)}", link.getAttribute("href"))
    assertTrue(
        allOf("button").none {
            it.getAttribute("aria-label") == "Details anzeigen" ||
                it.getAttribute("title") == "Details anzeigen" ||
                it.textContent.orEmpty().trim() == "Details anzeigen"
        },
        "no 'Details anzeigen' button",
    )
    assertTrue(!textContent.orEmpty().contains("oben auswählen"), "no placeholder panel below the list")
    val named =
        allOf("[aria-label]").any { it.getAttribute("aria-label") == label } ||
            allOf("table > caption").any { it.textContent?.trim() == label }
    assertTrue(named, "the list is named \"$label\"")
}

/** An unknown id: the back button and exactly the one sentence. */
internal suspend fun HTMLElement.assertNotFoundPage(sentence: String) {
    awaitUntil("the not-found sentence") { textContent.orEmpty().contains(sentence) }
    buttonNamed("Zur Übersicht")
    assertTrue(!textContent.orEmpty().contains("Die Daten konnten nicht geladen werden."))
}
