package network.lapis.cloud.client

import dev.kilua.rpc.types.toDecimal
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.AuctionDto
import network.lapis.cloud.shared.domain.AuctionStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** V1.9.348 (T5b) -- the pure decisions behind the auction translation UI, and the unchanged carpool marking. */
class AuctionTranslationUiLogicTest {
    private fun dto(
        id: String = "a",
        pending: Boolean = false,
        translated: Boolean = false,
    ) = AuctionDto(
        id = id,
        title = "Rad",
        description = "Gut",
        sellerMemberId = "s",
        sellerDisplayName = "S",
        startingBidLtr = 1.0.toDecimal(),
        buyNowPriceLtr = null,
        status = AuctionStatus.OPEN,
        effectiveStatus = AuctionStatus.OPEN,
        currentPriceLtr = null,
        currentLeaderDisplayName = null,
        leaderIsMe = false,
        bidCount = 0,
        winnerMemberId = null,
        winnerDisplayName = null,
        finalPriceLtr = null,
        listingFeeLtr = 0.01.toDecimal(),
        createdAt = LocalDateTime(2026, 1, 1, 0, 0),
        endsAt = LocalDateTime(2099, 1, 1, 0, 0),
        settledAt = null,
        titleTranslated = if (translated) "Bike" else null,
        descriptionTranslated = if (translated) "Good" else null,
        machineTranslated = translated,
        lang = if (translated || pending) "en" else null,
        sourceLang = if (translated || pending) "de" else null,
        translationPending = pending,
    )

    @Test
    fun theBoxIsShown_whenTheInstanceCanTranslate_orAConsentMustStayWithdrawable() {
        assertFalse(AuctionTranslationUiLogic.shown(available = null, stored = true))
        assertFalse(AuctionTranslationUiLogic.shown(available = false, stored = false))
        assertTrue(AuctionTranslationUiLogic.shown(available = true, stored = false))
        assertTrue(AuctionTranslationUiLogic.shown(available = false, stored = true))
    }

    @Test
    fun aSaveHappensOnlyWhenTheValueChanged() {
        assertNull(AuctionTranslationUiLogic.valueToSave(stored = false, checked = false))
        assertNull(AuctionTranslationUiLogic.valueToSave(stored = true, checked = true))
        assertEquals(true, AuctionTranslationUiLogic.valueToSave(stored = false, checked = true))
        assertEquals(false, AuctionTranslationUiLogic.valueToSave(stored = true, checked = false))
    }

    @Test
    fun theRequestLanguageIsOneOfTheEightCodes() {
        assertEquals("en", AuctionTranslationUiLogic.requestLanguage("en-US"))
        assertNull(AuctionTranslationUiLogic.requestLanguage("xx"))
        assertNull(AuctionTranslationUiLogic.requestLanguage(null))
    }

    @Test
    fun aTranslationIsOnOffer_whenTranslatedOrPending() {
        assertTrue(AuctionTranslationUiLogic.offersTranslation(dto(translated = true)))
        assertTrue(AuctionTranslationUiLogic.offersTranslation(dto(pending = true)))
        assertFalse(AuctionTranslationUiLogic.offersTranslation(dto()))
    }

    @Test
    fun theBasisSentencesNameTheOriginal() {
        AuctionBasisKind.entries.forEach { assertTrue(AuctionTranslationUiLogic.bidBasisNotice(it).endsWith("im Original.")) }
        assertEquals(
            3,
            AuctionBasisKind.entries
                .map { AuctionTranslationUiLogic.bidBasisNotice(it) }
                .toSet()
                .size,
        )
    }

    @Test
    fun theViewsToggleBetweenTranslationAndOriginal() {
        val d = dto(translated = true)
        val first = AuctionTranslationUiLogic.initialTexts(d)!!
        assertEquals("Bike", first.title)
        assertEquals("en", first.lang)
        assertFalse(first.pressed)
        val original = AuctionTranslationUiLogic.toggle(first, d)
        assertEquals("Rad", original.title)
        assertEquals("de", original.lang)
        assertTrue(original.pressed)
        assertEquals(first, AuctionTranslationUiLogic.toggle(original, d))
        assertTrue(AuctionTranslationUiLogic.initialTexts(d, startWithOriginal = true)!!.pressed)
        assertNull(AuctionTranslationUiLogic.initialTexts(dto()))
        assertNull(AuctionTranslationUiLogic.initialTexts(dto(pending = true)))
    }

    @Test
    fun merging_replacesOnlyThePendingCardsThatAreNotLocked() {
        val old =
            listOf(dto(id = "p1", pending = true), dto(id = "p2", pending = true), dto(id = "plain"), dto(id = "done", translated = true))
        val fresh =
            listOf(
                dto(id = "p1", translated = true),
                dto(id = "p2", translated = true),
                dto(id = "plain", translated = true),
                dto(id = "done"),
            )
        val merged = AuctionTranslationUiLogic.mergeTranslations(old = old, fresh = fresh, lockedIds = setOf("p2"))
        assertEquals("Bike", merged[0].titleTranslated)
        assertFalse(merged[0].translationPending)
        assertTrue(merged[1].translationPending, "a locked card keeps its state")
        assertNull(merged[2].titleTranslated, "a card that was not pending is never touched")
        assertEquals("Bike", merged[3].titleTranslated)
        assertEquals(old.map { it.id }, merged.map { it.id })
    }

    @Test
    fun theCarpoolMarkingStaysUnchanged_theCommerceMarkingNamesTheOriginal() {
        assertEquals("Maschinell übersetzt", MachineTranslatedTextUi.markingText())
        assertEquals("text-muted small", MachineTranslatedTextUi.markingClasses())
        assertEquals("Maschinell übersetzt · Original maßgeblich", MachineTranslatedTextUi.markingText(MachineTranslationMarking.Commerce))
        assertTrue(MachineTranslatedTextUi.markingClasses(MachineTranslationMarking.Commerce).contains("border"))
    }

    @Test
    fun v351_theUpgradeIsOfferedOnlyForAnOldConsentWhileTranslationIsAvailable() {
        val logic = AuctionTranslationUiLogic
        assertTrue(logic.showPartnerUpgrade(stored = true, storedVersion = 1, available = true))
        assertFalse(logic.showPartnerUpgrade(stored = true, storedVersion = 2, available = true))
        assertFalse(logic.showPartnerUpgrade(stored = false, storedVersion = 1, available = true))
        assertFalse(logic.showPartnerUpgrade(stored = true, storedVersion = 0, available = true))
        assertFalse(logic.showPartnerUpgrade(stored = true, storedVersion = 1, available = null))
        assertFalse(logic.showPartnerUpgrade(stored = true, storedVersion = 1, available = false))
    }
}
