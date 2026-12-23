package network.lapis.cloud.client

import network.lapis.cloud.shared.domain.CarpoolParticipationInitiator
import network.lapis.cloud.shared.domain.CarpoolParticipationStatus
import network.lapis.cloud.shared.domain.PartgDeadlineLevel
import network.lapis.cloud.shared.domain.PartgReviewerInvitationStatus
import network.lapis.cloud.shared.domain.PartgVersionStatus
import org.w3c.dom.HTMLElement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Every badge colour is a Bootstrap hue name, never a hex literal (a `text-bg-#6B7280` class is dead CSS). */
class BadgeHueTest {
    @Test
    fun badgeHue_unknownValuesFallBackToSecondary() {
        assertEquals("secondary", badgeHue("#6B7280"))
        assertEquals("secondary", badgeHue(""))
        assertEquals("success", badgeHue("success"))
    }

    @Test
    fun articleColors_areHues() {
        for (s in ArticleDisplayStatus.entries) assertTrue(ArticleLabels.badgeColor(s) in BADGE_HUES, "$s")
    }

    @Test
    fun partyReportColors_areHues() {
        for (s in PartgVersionStatus.entries) assertTrue(partgVersionStatusLook(s).color in BADGE_HUES, "$s")
        for (l in PartgDeadlineLevel.entries) partgDeadlineLook(l)?.let { assertTrue(it.color in BADGE_HUES, "$l") }
        for (s in PartgReviewerInvitationStatus.entries) assertTrue(reviewerStatusColor(s) in BADGE_HUES, "$s")
    }

    @Test
    fun carpoolColors_areHues() {
        for (st in CarpoolParticipationStatus.entries) {
            for (i in CarpoolParticipationInitiator.entries) {
                for (driver in listOf(true, false)) {
                    assertTrue(carpoolBadgeSpec(st, i, driver).color in BADGE_HUES, "$st $i $driver")
                }
            }
        }
    }

    @Test
    fun articleBadge_rendersBootstrapClassWithoutHash() {
        withMountedRoot("badge-hue-article") { root, element ->
            root.statusBadge("Veröffentlicht", ArticleLabels.badgeColor(ArticleDisplayStatus.PUBLISHED))
            val badge = element().querySelector("span.badge") as HTMLElement
            assertTrue(badge.classList.contains("text-bg-success"), badge.className)
            assertFalse(badge.className.contains("#"), badge.className)
        }
    }
}
