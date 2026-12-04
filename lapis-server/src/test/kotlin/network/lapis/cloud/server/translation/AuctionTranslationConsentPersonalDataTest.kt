package network.lapis.cloud.server.translation

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import network.lapis.cloud.server.ai.AiTestFixtures
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.generated.AuctionTable
import network.lapis.cloud.server.dsgvo.AuctionPersonalData
import network.lapis.cloud.shared.domain.AuctionStatus
import network.lapis.cloud.shared.domain.ErasureMode
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.math.BigDecimal
import kotlin.uuid.Uuid

/** V1.9.346 (T5) -- the seller's translation-consent decision on an auction: DSGVO export (Art. 15) and retention on erasure (Art. 7(1)). */
class AuctionTranslationConsentPersonalDataTest :
    FunSpec({
        val ai = AiTestFixtures()
        val auctionIds = mutableListOf<Uuid>()
        val decidedAt = LocalDateTime(2031, 3, 1, 12, 0)

        beforeSpec { DatabaseConfig.connect() }
        afterTest {
            transaction { if (auctionIds.isNotEmpty()) AuctionTable.deleteWhere { id inList auctionIds } }
            auctionIds.clear()
            ai.cleanup()
        }

        fun auction(
            seller: Uuid,
            title: String,
            consent: Boolean,
            consentBy: Uuid?,
        ): Uuid {
            val auctionId = Uuid.random()
            transaction {
                AuctionTable.insert {
                    it[id] = auctionId
                    it[AuctionTable.title] = title
                    it[description] = "desc"
                    it[startingBidLtr] = BigDecimal("1.00")
                    it[buyNowPriceLtr] = null
                    it[status] = AuctionStatus.OPEN
                    it[sellerMemberId] = seller
                    it[winnerMemberId] = null
                    it[finalPriceLtr] = null
                    it[listingFeeLtr] = BigDecimal("0.01")
                    it[createdAt] = LocalDateTime(2026, 1, 1, 0, 0)
                    it[endsAt] = LocalDateTime(2031, 6, 1, 0, 0)
                    it[settledAt] = null
                    it[translationConsent] = consent
                    it[translationConsentBy] = consentBy
                    it[translationConsentAt] = if (consentBy != null) decidedAt else null
                    it[translationConsentTextVersion] = if (consent) 2 else 1
                }
            }
            auctionIds += auctionId
            return auctionId
        }

        test("the member's own consent decision is exported with auction, title, consent and time; another member's is not") {
            val seller = ai.member()
            val other = ai.member()
            val mine = auction(seller = seller, title = "Mein Fahrrad", consent = true, consentBy = seller)
            val notMine = auction(seller = other, title = "Fremdes Boot", consent = true, consentBy = other)

            val export = transaction { AuctionPersonalData.exportMember(seller) }
            val decisions = export["translationConsentDecisions"]!!.jsonArray.map { it.jsonObject }
            decisions shouldHaveSize 1
            val entry = decisions.single()
            entry["auctionId"]!!.jsonPrimitive.content shouldBe mine.toString()
            entry["title"]!!.jsonPrimitive.content shouldBe "Mein Fahrrad"
            entry["consent"]!!.jsonPrimitive.boolean shouldBe true
            entry["decidedAt"]!!.jsonPrimitive.content shouldBe decidedAt.toString()
            entry["consentTextVersion"]!!.jsonPrimitive.content shouldBe "2"
            decisions.none { it["auctionId"]!!.jsonPrimitive.content == notMine.toString() } shouldBe true
        }

        test("a revoked decision is exported as consent=false (the trail survives)") {
            val seller = ai.member()
            auction(seller = seller, title = "Widerruf", consent = false, consentBy = seller)
            val export = transaction { AuctionPersonalData.exportMember(seller) }
            export["translationConsentDecisions"]!!
                .jsonArray
                .single()
                .jsonObject["consent"]!!
                .jsonPrimitive.boolean shouldBe false
        }

        test(
            "erasure retains the row, ends the consent, names an Art. 7 retention reason and leaves translation_consent_by and _at untouched",
        ) {
            val seller = ai.member()
            val id = auction(seller = seller, title = "Behalten", consent = true, consentBy = seller)

            val outcomes = transaction { AuctionPersonalData.eraseMember(memberId = seller, mode = ErasureMode.ANONYMIZE) }
            val consentOutcome = outcomes.single { it.retentionReason?.contains("Art. 7(1)") == true }
            consentOutcome.table shouldBe "auction"
            consentOutcome.rowsRetained shouldBe 1
            outcomes.map { it.table } shouldContain "auction"

            val row = transaction { AuctionTable.selectAll().where { AuctionTable.id eq id }.single() }
            row[AuctionTable.translationConsentBy] shouldBe seller
            // V1.9.348 (T5b): the consent ENDS with the erasure (no further outflow of the text), who decided and when stays as the proof
            row[AuctionTable.translationConsent] shouldBe false
            row[AuctionTable.translationConsentAt] shouldBe decidedAt
            // V1.9.351: the text version stays as part of the proof of what was agreed to
            row[AuctionTable.translationConsentTextVersion] shouldBe 2.toShort()
        }

        test("without any consent decision no consent retention outcome is reported") {
            val seller = ai.member()
            auction(seller = seller, title = "Ohne", consent = false, consentBy = null)
            val outcomes = transaction { AuctionPersonalData.eraseMember(memberId = seller, mode = ErasureMode.ANONYMIZE) }
            outcomes.none { it.retentionReason?.contains("Art. 7(1)") == true } shouldBe true
        }
    })
