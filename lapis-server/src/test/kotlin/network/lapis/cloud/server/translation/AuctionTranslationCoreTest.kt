package network.lapis.cloud.server.translation

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldNotContain
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import network.lapis.cloud.shared.domain.AuctionStatus

private fun commerce(
    title: String,
    answer: String,
): String? {
    val masked = LinkPlaceholders.mask(text = title, maskPhones = true)
    val source = mapOf(TranslatableField.TITLE to TranslationValidator.SourceField(original = title, masked = masked))
    val raw = buildJsonObject { put("title", answer) }.toString()
    return TranslationValidator.validate(source = source, raw = raw, policy = StructurePolicy.COMMERCE)?.get(TranslatableField.TITLE)
}

class AuctionTranslationValidatorTest :
    FunSpec({
        test("a faithful translation with number, unit and currency is accepted") {
            commerce(title = "Bike, 2,5 kg, 20 €", answer = "Fahrrad, 2.5 kg, €20") shouldBe "Fahrrad, 2.5 kg, €20"
        }
        test("changed unit, number or currency is discarded") {
            commerce(title = "Bike 2,5 kg", answer = "Bike 2.5 lb") shouldBe null
            commerce(title = "Bike 2,5 kg", answer = "Bike 25 kg") shouldBe null
            commerce(title = "Bike 2,5 kg", answer = "Bike 2,5 g") shouldBe null
            commerce(title = "Preis 20 €", answer = "Price 20 $") shouldBe null
            commerce(title = "Preis 20 €", answer = "Price 20 EUR") shouldBe null
        }
        test("an ISO code added or removed is discarded") {
            commerce(title = "Preis 20 EUR", answer = "Price 20") shouldBe null
            commerce(title = "Verkauf EUR", answer = "Sale") shouldBe null
        }
        test("a changed multiplication sign operand is discarded") {
            commerce(title = "Brett 3×4 m", answer = "Board 3x5 m") shouldBe null
            commerce(title = "Brett 3×4 m", answer = "Board 3 x 4 m") shouldBe "Board 3 x 4 m"
        }
        test("foreign digits and invisible controls in the answer are discarded") {
            commerce(title = "Bike 5", answer = "Bike ٥") shouldBe null
            commerce(title = "Bike 5", answer = "Bike ５") shouldBe null
            commerce(title = "Bike", answer = "Bi​ke") shouldBe null
            commerce(title = "Bike", answer = "Bi‮ke") shouldBe null
        }
        test("a homoglyph digit in the source is not acceptable for translation") {
            AuctionCommerceCheck.sourceAcceptable("Preis ٥ Euro") shouldBe false
            AuctionCommerceCheck.sourceAcceptable("Preis 5 Euro") shouldBe true
        }
        test("known limit: a number word change is not detected") {
            commerce(title = "two bikes", answer = "three bikes") shouldBe "three bikes"
        }
        test("a unit prefix of a longer word is not a unit") {
            commerce(title = "5 min Fussweg", answer = "5 min walk") shouldBe "5 min walk"
        }
        test("a changed unit behind a masked phone-like run is discarded (the unit is checked on the restored text)") {
            val dims = "\u27E6T1\u27E7"
            commerce(title = "Masse 120/80/45 cm", answer = "Size $dims in") shouldBe null
            commerce(title = "Masse 120/80/45 cm", answer = "Size $dims cm") shouldBe "Size 120/80/45 cm"
            commerce(title = "Laufleistung 1 250 000 km", answer = "Mileage $dims mi") shouldBe null
            commerce(title = "Laufleistung 1 250 000 km", answer = "Mileage $dims km") shouldBe "Mileage 1 250 000 km"
        }
        test("emoji glue (ZWJ, variation selector) that the source has is accepted, an added one is discarded") {
            commerce(title = "Sofa \u2764\uFE0F top", answer = "Sofa \u2764\uFE0F nice") shouldBe "Sofa \u2764\uFE0F nice"
            commerce(title = "Sofa top", answer = "Sofa \u2764\uFE0F nice") shouldBe null
            commerce(title = "Sofa \u2764\uFE0F top", answer = "Sofa \u2764 nice") shouldBe null
        }
        test("the event policy stays unchanged") {
            StructurePolicy.PLAIN_TEXT.commerceStrict shouldBe false
        }
    })

class AuctionPhonePlaceholderTest :
    FunSpec({
        test("phone numbers are masked for auctions only and come back byte for byte") {
            for (phone in listOf("+49 531 123456", "0531/123-456", "0531 123456")) {
                val text = "Anruf $phone bitte"
                val masked = LinkPlaceholders.mask(text = text, maskPhones = true)
                masked.text shouldNotContain phone
                masked.placeholders.keys.single() shouldBe "⟦T1⟧"
                LinkPlaceholders.restore(maskedText = masked.text, placeholders = masked.placeholders) shouldBe text
                LinkPlaceholders.mask(text = text).text shouldBe text
            }
        }
        test("fewer than seven digits are not a phone number, an e-mail stays an e-mail") {
            LinkPlaceholders.mask(text = "Baujahr 2019 und 12 345", maskPhones = true).placeholders.size shouldBe 0
            LinkPlaceholders
                .mask(text = "a@b.de", maskPhones = true)
                .placeholders.keys
                .single() shouldBe "⟦E1⟧"
        }
        test("a model that invents a phone token is discarded") {
            commerce(title = "Bike", answer = "Bike ⟦T1⟧") shouldBe null
        }
    })

class AuctionTranslationEligibilityTest :
    FunSpec({
        val now = LocalDateTime(2026, 11, 29, 12, 0)
        val later = LocalDateTime(2026, 11, 30, 12, 0)
        test("open and not yet ended is translatable; lazy-closed (status OPEN, endsAt passed) is not") {
            AuctionTranslationEligibility.isTranslatable(status = AuctionStatus.OPEN, endsAt = later, now = now) shouldBe true
            AuctionTranslationEligibility.isTranslatable(status = AuctionStatus.OPEN, endsAt = now, now = now) shouldBe false
            AuctionTranslationEligibility.isTranslatable(
                status = AuctionStatus.OPEN,
                endsAt = LocalDateTime(2026, 11, 28, 0, 0),
                now = now,
            ) shouldBe
                false
            AuctionTranslationEligibility.isTranslatable(status = AuctionStatus.CLOSED_NO_SALE, endsAt = later, now = now) shouldBe false
        }
    })

class PartnerAuctionKeyTest :
    FunSpec({
        test("the auction key is deterministic, origin scoped and differs from the event key space") {
            val a = PartnerTranslationKey.ofAuction(originHost = "a.example", teaserId = "t1")
            a shouldBe PartnerTranslationKey.ofAuction(originHost = "a.example", teaserId = "t1")
            a shouldNotBe PartnerTranslationKey.ofAuction(originHost = "b.example", teaserId = "t1")
            a shouldNotBe PartnerTranslationKey.ofAuction(originHost = "a.example", teaserId = "t2")
            ((a.toByteArray()[6].toInt() shr 4) and 0x0F) shouldBe 8
        }
    })
