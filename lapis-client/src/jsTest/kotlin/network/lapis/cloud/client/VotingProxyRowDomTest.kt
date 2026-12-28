package network.lapis.cloud.client

import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.ProxyAdmissionDto
import network.lapis.cloud.shared.domain.ProxyAdmissionMode
import network.lapis.cloud.shared.domain.VotingProxyChannel
import network.lapis.cloud.shared.domain.VotingProxyDto
import network.lapis.cloud.shared.domain.VotingProxyOverviewDto
import network.lapis.cloud.shared.domain.VotingProxyStatus
import network.lapis.cloud.shared.domain.VotingProxyStatusReason
import org.w3c.dom.HTMLElement
import org.w3c.dom.asList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * V1.9.405 -- the voting proxy section after the design review: the revoke button names the action ("Übertragung widerrufen"), never the
 * status word "Widerrufen" the badge of a revoked row shows; the three disclosure toggles each sit on a line of their own.
 */
class VotingProxyRowDomTest {
    private fun proxy(
        id: String,
        status: VotingProxyStatus,
        canRevoke: Boolean,
        reason: VotingProxyStatusReason? = null,
    ) = VotingProxyDto(
        id = id,
        meetingId = "meeting-1",
        grantorMemberId = "g-$id",
        grantorDisplayName = "Amara Okafor",
        holderMemberId = "h-$id",
        holderDisplayName = "Kofi Mensah",
        status = status,
        statusReason = reason,
        channel = VotingProxyChannel.PORTAL,
        declaredAt = LocalDateTime(2026, 12, 20, 10, 0),
        paperPresentedAt = null,
        canRevoke = canRevoke,
    )

    private fun overview() =
        VotingProxyOverviewDto(
            meetingId = "meeting-1",
            enabled = true,
            maxPerHolder = 2,
            admissionMode = ProxyAdmissionMode.PER_MEETING,
            admission =
                ProxyAdmissionDto(
                    decision = null,
                    max = null,
                    resolutionId = null,
                    resolutionNumber = null,
                    withoutResolution = false,
                    decidedAt = null,
                ),
            meetingOpened = false,
            meetingFinished = false,
            proxies =
                listOf(
                    proxy("p1", VotingProxyStatus.WAITING, canRevoke = true),
                    proxy("p2", VotingProxyStatus.REVOKED, canRevoke = false, reason = VotingProxyStatusReason.REVOKED_BY_GRANTOR),
                ),
            canDeclare = true,
            canRecordPaper = true,
            canDecideAdmission = true,
            ownHeldCount = 0,
        )

    private fun HTMLElement.buttons(): List<HTMLElement> = querySelectorAll("button").asList().map { it as HTMLElement }

    @Test
    fun revokeButton_namesTheAction_badgeKeepsTheStatus() {
        withMountedRoot("voting-proxy-row") { root, element ->
            root.renderVotingProxies(overview()) {}
            val labels = element().buttons().map { it.textContent?.trim().orEmpty() }
            assertEquals(1, labels.count { it == "Übertragung widerrufen" }, "one revoke button with the action label: $labels")
            assertTrue(labels.none { it == "Widerrufen" }, "no button reads as the status: $labels")
            val badges = element().querySelectorAll(".badge").asList().map { (it as HTMLElement).textContent?.trim() }
            assertTrue("Widerrufen" in badges, "the revoked row keeps its status badge: $badges")
        }
    }

    @Test
    fun disclosureToggles_eachOnItsOwnLine() {
        withMountedRoot("voting-proxy-disclosures") { root, element ->
            root.renderVotingProxies(overview()) {}
            val toggles = element().buttons().filter { it.hasAttribute("aria-expanded") }
            assertEquals(3, toggles.size, "declare, paper and admission toggles")
            toggles.forEach { toggle ->
                assertTrue(toggle.classList.contains("d-block"), "toggle '${toggle.textContent}' is a block: ${toggle.className}")
            }
        }
    }
}
