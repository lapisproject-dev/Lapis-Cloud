package network.lapis.cloud.client

import dev.kilua.rpc.types.toDecimal
import kotlinx.browser.document
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.builtins.serializer
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.AuctionDto
import network.lapis.cloud.shared.domain.AuctionStatus
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.SessionInfoDto
import network.lapis.cloud.shared.rpc.IAuctionService
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLInputElement
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** V1.9.348 (T5b) -- the auction card with a machine translation: marking, one switch, `lang`, pending line, focus lock, dialog basis, consent box. */
class AuctionTranslationDomTest {
    private val member =
        SessionInfoDto(
            memberId = "member-1",
            displayName = "Mira Mitglied",
            role = AccountRole.MEMBER,
            status = MemberStatus.ACTIVE,
            expiresAt = LocalDateTime(2099, 1, 1, 0, 0),
        )

    private fun auction(
        translated: Boolean = false,
        pending: Boolean = false,
        seller: Boolean = false,
        consent: Boolean = false,
        lang: String? = "en",
        sourceLang: String? = "de",
    ) = AuctionDto(
        id = "a1",
        title = "Lastenrad",
        description = "Gut erhalten",
        sellerMemberId = if (seller) "member-1" else "member-2",
        sellerDisplayName = "Sven Seller",
        startingBidLtr = 5.0.toDecimal(),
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
        createdAt = LocalDateTime(2026, 1, 1, 10, 0),
        endsAt = LocalDateTime(2099, 1, 2, 10, 0),
        settledAt = null,
        titleTranslated = if (translated) "Cargo bike" else null,
        descriptionTranslated = if (translated) "Well kept" else null,
        machineTranslated = translated,
        lang = if (translated || pending) lang else null,
        sourceLang = if (translated || pending) sourceLang else null,
        translationPending = pending,
        translationConsent = seller && consent,
    )

    private fun HTMLElement.shows(text: String): Boolean = textContent.orEmpty().contains(text)

    @Test
    fun aTranslatedCardIsMarked_withOneSwitch_andTheSwapNeedsNoServerCall(): Promise<Unit> =
        formTest {
            AppState.setSession(member)
            mountedForm("t5b-card-translated") { root, element ->
                renderAuctionCard(root, auction(translated = true), "member-1") {}
                val card = element()
                assertTrue(card.shows("Cargo bike") && card.shows("Well kept"))
                assertFalse(card.shows("Gut erhalten"), "the original is not shown at the same time")
                assertTrue(card.shows("Maschinell übersetzt · Original maßgeblich"), "the marking says the original is binding")
                assertTrue(card.allOf(".border.rounded.px-1").isNotEmpty(), "the marking is boxed (a second, non-colour channel)")
                assertEquals(1, card.allOf("button").count { it.textContent?.trim() == "Original anzeigen" }, "ONE switch per card")
                val titleNode = card.allOf("[lang]").first { it.textContent.orEmpty().contains("Cargo bike") }
                assertEquals("en", titleNode.getAttribute("lang"))
                val switch = card.buttonNamed("Original anzeigen")
                assertEquals("false", switch.getAttribute("aria-pressed"))
                switch.click()
                assertTrue(card.shows("Lastenrad") && card.shows("Gut erhalten"))
                assertFalse(card.shows("Cargo bike"))
                assertEquals("de", card.allOf("[lang]").first { it.textContent.orEmpty().contains("Lastenrad") }.getAttribute("lang"))
                val back = card.buttonNamed("Übersetzung anzeigen")
                assertEquals("true", back.getAttribute("aria-pressed"))
                assertTrue(card.shows("Maschinell übersetzt"), "the marking stays in both views")
            }
        }

    @Test
    fun aForgedLanguageCodeNeverReachesTheLangAttribute(): Promise<Unit> =
        formTest {
            AppState.setSession(member)
            mountedForm("t5b-card-forged") { root, element ->
                renderAuctionCard(root, auction(translated = true, lang = "\"><x", sourceLang = "xx"), "member-1") {}
                val card = element()
                assertTrue(card.shows("Cargo bike"))
                assertTrue(card.allOf("[lang]").none { it.getAttribute("lang") == "\"><x" })
                card.buttonNamed("Original anzeigen").click()
                assertTrue(card.allOf("[lang]").none { it.getAttribute("lang") == "xx" })
            }
        }

    @Test
    fun aPlainCardHasNoMarkingLine_andAPendingOneSaysSo(): Promise<Unit> =
        formTest {
            AppState.setSession(member)
            mountedForm("t5b-card-plain") { root, element ->
                renderAuctionCard(root, auction(), "member-1") {}
                val card = element()
                assertFalse(card.shows("Maschinell übersetzt"))
                assertFalse(card.shows("Übersetzung folgt"))
                assertTrue(card.shows("Gut erhalten"))
            }
            mountedForm("t5b-card-pending") { root, element ->
                val handle = renderAuctionCard(root, auction(pending = true), "member-1") {}
                val card = element()
                assertTrue(card.shows("Übersetzung folgt"))
                assertTrue(card.shows("Gut erhalten"), "the original is shown meanwhile")
                assertNotNull(card.allOf("[role=status]").firstOrNull { it.textContent.orEmpty().contains("Übersetzung folgt") })
                assertTrue(handle.isPending())
                // still nothing after the follow-up: the line goes away, the original stays
                handle.applyTranslation(auction(pending = false))
                assertFalse(card.shows("Übersetzung folgt"))
                assertTrue(card.shows("Gut erhalten"))
                // a translation arrives for a card that was pending
                handle.applyTranslation(auction(translated = true))
                assertTrue(card.shows("Cargo bike"))
            }
        }

    @Test
    fun aCardWithAFocusedBidField_isLocked_andKeepsTheOriginalWithTheTranslationAsTheSwitch(): Promise<Unit> =
        formTest {
            AppState.setSession(member)
            mountedForm("t5b-card-locked") { root, element ->
                val handle = renderAuctionCard(root, auction(pending = true), "member-1") {}
                val card = element()
                assertFalse(handle.isLocked())
                val input = card.allOf("input").filterIsInstance<HTMLInputElement>().first()
                input.focus()
                assertTrue(handle.isLocked(), "a focused bid field blocks the swap")
                handle.applyTranslation(auction(translated = true), startWithOriginal = true)
                assertTrue(card.shows("Gut erhalten"), "the original stays on screen")
                assertFalse(card.shows("Cargo bike"))
                assertEquals("true", card.buttonNamed("Übersetzung anzeigen").getAttribute("aria-pressed"))
                input.blur()
            }
        }

    @Test
    fun theBidDialog_namesTheOriginalAndTheSentence_onlyWhenATranslationWasOffered(): Promise<Unit> =
        formTest {
            AppState.setSession(member)
            mountedForm("t5b-bid-dialog") { root, element ->
                renderAuctionCard(root, auction(translated = true), "member-1") {}
                val card = element()
                card.typeInto("Ihr Höchstgebot (LTR)", "6")
                card.buttonNamed("Bieten").click()
                awaitUntil("the dialog is shown") { document.querySelector(".modal.show") != null }
                val dialog = document.querySelector(".modal.show") as HTMLElement
                assertTrue(dialog.shows("Ihr Gebot bezieht sich auf das Angebot im Original."))
                val title = dialog.allOf("[lang]").first { it.textContent.orEmpty().contains("Lastenrad") }
                assertEquals("de", title.getAttribute("lang"))
                assertFalse(dialog.shows("Cargo bike"), "the translation never appears in a confirmation")
            }
            closeOpenModals(timeoutMs = 600)
            mountedForm("t5b-bid-dialog-plain") { root, element ->
                renderAuctionCard(root, auction(), "member-1") {}
                val card = element()
                card.typeInto("Ihr Höchstgebot (LTR)", "6")
                card.buttonNamed("Bieten").click()
                awaitUntil("the dialog is shown") { document.querySelector(".modal.show") != null }
                val dialog = document.querySelector(".modal.show") as HTMLElement
                assertFalse(dialog.shows("im Original."))
            }
        }

    @Test
    fun theSellersConsentBox_isInvisibleWithoutAvailability_andOfferedWhenAvailable(): Promise<Unit> =
        formTest {
            AppState.setSession(member)
            val route = routeOf { rpcService<IAuctionService>().auctionTranslationAvailable() }
            for (available in listOf(false, true)) {
                AuctionTranslationAvailability.reset()
                withFetchStub(
                    respond = { request ->
                        if (request.isRpc && request.rpcRoute == route) {
                            request.answerWith(jsonOf(Boolean.serializer(), available))
                        } else {
                            request.answerWith("[]")
                        }
                    },
                ) { _ ->
                    mountedForm("t5b-consent-$available") { root, element ->
                        renderAuctionCard(root, auction(seller = true), "member-1") {}
                        val card = element()
                        if (available) {
                            awaitUntil("the box is offered") { card.shows("Übersetzung erlauben") }
                            val box = card.allOf("input[type=checkbox]").filterIsInstance<HTMLInputElement>().first()
                            assertFalse(box.checked, "starts without consent")
                            assertNotNull(box.getAttribute("aria-describedby"))
                            assertTrue(card.shows("Verbindlich ist immer das Original."))
                        } else {
                            settleAppScope()
                            assertTrue(card.allOf("input[type=checkbox]").none { it.offsetParent != null }, "no visible box")
                            assertNull(card.allOf("button").firstOrNull { it.textContent?.trim() == "Übersetzung erlauben" })
                        }
                    }
                }
            }
        }

    @Test
    fun aStoredConsent_staysVisibleEvenWhenTheInstanceCannotTranslate_andAWithdrawalWarns(): Promise<Unit> =
        formTest {
            AppState.setSession(member)
            AuctionTranslationAvailability.reset()
            val route = routeOf { rpcService<IAuctionService>().auctionTranslationAvailable() }
            withFetchStub(
                respond = { request ->
                    if (request.isRpc && request.rpcRoute == route) {
                        request.answerWith(jsonOf(Boolean.serializer(), false))
                    } else {
                        request.answerWith("[]")
                    }
                },
            ) { _ ->
                mountedForm("t5b-consent-stored") { root, element ->
                    renderAuctionCard(root, auction(seller = true, consent = true), "member-1") {}
                    val card = element()
                    awaitUntil("the box stays so the consent can be withdrawn") { card.shows("Übersetzung erlauben") }
                    val box = card.allOf("input[type=checkbox]").filterIsInstance<HTMLInputElement>().first()
                    assertTrue(box.checked)
                    box.click()
                    awaitUntil("the warning") { card.shows("Beim Speichern werden die gespeicherten Übersetzungen gelöscht.") }
                }
            }
        }
}
