package network.lapis.cloud.client

import kotlinx.browser.window
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.SessionInfoDto
import kotlin.js.Date
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** V1.9.398 -- the owner of a remembered page is inherited from a valid entry, so one account never lands on another's page. */
class PendingRouteOwnerTest {
    private val meeting = "0b7e2f10-1111-4222-8333-444455556666"
    private val motion = "0b7e2f10-9999-4222-8333-444455556666"

    private fun hash(value: String) = window.history.replaceState(null, "", value)

    private fun owner(): String? =
        window.sessionStorage
            .getItem(PendingRoute.KEY)
            ?.split("|")
            ?.get(2)

    @AfterTest
    fun cleanUp() {
        AppState.setSession(null)
        PendingRoute.clear()
        hash("#/")
    }

    @Test
    fun theRedirectAfterAnExpiredSession_keepsTheOwner() {
        PendingRoute.remember(PendingRoute.Kind.MEETING, meeting, "member-a")
        hash("#/motions/$motion")
        PendingRoute.rememberCurrentRoute()
        assertEquals("member-a", owner())
        assertEquals("/motions/$motion", PendingRoute.take("member-a")?.route)

        PendingRoute.remember(PendingRoute.Kind.MEETING, meeting, "member-a")
        PendingRoute.rememberCurrentRoute()
        assertNull(PendingRoute.take("member-b"), "B never lands on the page of A's session")
    }

    @Test
    fun anExpiredOrMalformedEntry_givesNoOwner() {
        hash("#/motions/$motion")
        listOf(
            "MEETING|$meeting|member-a|${Date.now() - PendingRoute.MAX_AGE_MS - 1000}",
            "MEETING|$meeting|member-a|${Date.now() + 60_000}",
            "NOPE|$meeting|member-a|${Date.now()}",
            "MEETING|$meeting|member-a",
            "junk",
        ).forEach { stored ->
            window.sessionStorage.setItem(PendingRoute.KEY, stored)
            PendingRoute.rememberCurrentRoute()
            assertEquals("", owner(), stored)
        }
    }

    @Test
    fun anExplicitOwner_wins() {
        PendingRoute.remember(PendingRoute.Kind.MEETING, meeting, "member-a")
        hash("#/motions/$motion")
        PendingRoute.rememberCurrentRoute("member-b")
        assertEquals("member-b", owner())
    }

    @Test
    fun sessionExpired_storesTheAllowedPageForTheAccount_andLeavesOtherPagesAlone() {
        AppState.setSession(sessionOf("member-a"))
        hash("#/meetings/$meeting")
        sessionExpired()
        assertEquals("member-a", owner())
        assertEquals("/meetings/$meeting", PendingRoute.take("member-a")?.route)

        AppState.setSession(sessionOf("member-a"))
        hash("#/members")
        sessionExpired()
        assertNull(window.sessionStorage.getItem(PendingRoute.KEY))
    }

    private fun sessionOf(memberId: String) =
        SessionInfoDto(memberId = memberId, displayName = "Vera", role = AccountRole.MEMBER, expiresAt = LocalDateTime(2099, 1, 1, 0, 0))
}
