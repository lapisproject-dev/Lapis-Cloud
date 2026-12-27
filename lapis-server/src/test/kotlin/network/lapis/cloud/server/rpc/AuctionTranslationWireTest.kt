package network.lapis.cloud.server.rpc

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import network.lapis.cloud.shared.domain.AuctionDto
import network.lapis.cloud.shared.domain.CreateAuctionListingInput
import network.lapis.cloud.shared.domain.OrganizationSettingsDto
import java.io.File

/** V1.9.348 (T5b) -- the route numbers of [network.lapis.cloud.shared.rpc.IAuctionService] only grow at the END, and old JSON still decodes. */
class AuctionTranslationWireTest :
    FunSpec({
        val sharedRoot =
            File("../lapis-shared/src/commonMain/kotlin/network/lapis/cloud/shared/rpc").let {
                if (it.isDirectory) it else File("lapis-shared/src/commonMain/kotlin/network/lapis/cloud/shared/rpc")
            }

        fun methods(file: String): List<String> =
            Regex(
                """^\s*suspend fun (\w+)\(""",
                RegexOption.MULTILINE,
            ).findAll(sharedRoot.resolve(file).readText()).map { it.groupValues[1] }.toList()

        test("the four translation methods are appended at the END of IAuctionService, after the last method of the earlier waves") {
            val names = methods("IAuctionService.kt")
            names.takeLast(6) shouldBe
                listOf(
                    "hidePartnerAuctionHint",
                    "auctionTranslationAvailable",
                    "listAuctionsInLanguage",
                    "getAuctionInLanguage",
                    "setAuctionTranslationConsent",
                    "listPartnerAuctionHintsInLanguage",
                )
            names.first() shouldBe "createListing"
            names.indexOf("listAuctions") shouldBe 4
        }

        test("updateAuctionTranslationEnabled is appended at the END of IOrganizationSettingsService") {
            // V1.9.357 appended updateOrganizationCountryCode after it, V1.9.372 updateMeetingSeriesEnabled, V1.9.379 updatePushEnabled, V1.9.380 updateGroupChatEnabled,
            // V1.9.396 updateDecisionNoticesEnabled and updateAppointmentRemindersEnabled.
            methods("IOrganizationSettingsService.kt").takeLast(8) shouldBe
                listOf(
                    "updateAuctionTranslationEnabled",
                    "updateOrganizationCountryCode",
                    "updateMeetingSeriesEnabled",
                    "updatePushEnabled",
                    "updateGroupChatEnabled",
                    "updateDecisionNoticesEnabled",
                    "updateAppointmentRemindersEnabled",
                    "updateCollectiveReceiptsEnabled",
                )
        }

        test("a JSON written before V1.9.348 decodes with the defaults") {
            val old =
                listOf(
                    """{"id":"a","title":"T","description":"D","sellerMemberId":"s","sellerDisplayName":"X",""",
                    """"startingBidLtr":null,"buyNowPriceLtr":null,"status":"OPEN","effectiveStatus":"OPEN",""",
                    """"currentPriceLtr":null,"currentLeaderDisplayName":null,"leaderIsMe":false,"bidCount":0,""",
                    """"winnerMemberId":null,"winnerDisplayName":null,"finalPriceLtr":null,"listingFeeLtr":"0.01",""",
                    """"createdAt":"2026-10-01T10:00:00","endsAt":"2026-10-02T10:00:00","settledAt":null}""",
                ).joinToString("")
            val json = Json { ignoreUnknownKeys = true }
            val dto = json.decodeFromString(AuctionDto.serializer(), old)
            dto.titleTranslated shouldBe null
            dto.descriptionTranslated shouldBe null
            dto.machineTranslated shouldBe false
            dto.lang shouldBe null
            dto.sourceLang shouldBe null
            dto.translationPending shouldBe false
            dto.translationConsent shouldBe false
            val input =
                json.decodeFromString(
                    CreateAuctionListingInput.serializer(),
                    """{"title":"t","description":"d","startingBidLtr":"1.00","durationHours":24}""",
                )
            input.translationConsent shouldBe false
            OrganizationSettingsDto::class.java.getDeclaredField("auctionTranslationEnabled").name shouldBe "auctionTranslationEnabled"
        }
    })
