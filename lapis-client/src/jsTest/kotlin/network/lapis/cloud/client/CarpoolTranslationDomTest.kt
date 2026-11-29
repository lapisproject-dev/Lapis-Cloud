package network.lapis.cloud.client

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.CarpoolPostingDto
import network.lapis.cloud.shared.domain.CarpoolPostingInput
import network.lapis.cloud.shared.domain.CarpoolPostingType
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.SessionInfoDto
import network.lapis.cloud.shared.rpc.ICarpoolService
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLInputElement
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * V1.9.347 (T6) -- the Mitfahrzentrale with machine translated notes: the marking line, the switch to the original on the same spot without a
 * server call, the `lang` attribute, a plain card for a note without translation, the plain list while translation is unavailable, and the
 * consent box in the trip form.
 */
class CarpoolTranslationDomTest {
    private val formId = "carpool-create-form"

    private fun posting(
        id: String,
        notes: String?,
        translated: String? = null,
        own: Boolean = false,
        consent: Boolean = false,
    ) = CarpoolPostingDto(
        id = id,
        type = CarpoolPostingType.OFFER,
        fromPlace = "Ort-$id",
        toPlace = "Ziel-$id",
        departureDate = LocalDate(2099, 5, 1),
        departureTime = LocalTime(8, 30, 0),
        seatsOffered = 3,
        notes = notes,
        authorDisplayName = "Vera Vorstand",
        isOwn = own,
        isPast = false,
        createdAt = LocalDateTime(2026, 1, 1, 10, 0),
        notesTranslated = translated,
        notesMachineTranslated = translated != null,
        notesSourceLang = if (translated != null) "de" else null,
        notesTargetLang = if (translated != null) "en" else null,
        translationConsent = consent,
    )

    private class Routes(
        val available: String,
        val plain: String,
        val inLanguage: String,
        val setConsent: String,
        val create: String,
    )

    private fun session() =
        SessionInfoDto(
            memberId = "member-1",
            displayName = "Dana Keller",
            role = AccountRole.MEMBER,
            status = MemberStatus.ACTIVE,
            expiresAt = LocalDateTime(2099, 1, 1, 0, 0),
        )

    private suspend fun withStub(
        available: Boolean,
        feed: List<CarpoolPostingDto>,
        block: suspend (List<RecordedRequest>, Routes) -> Unit,
    ) {
        val routes =
            Routes(
                available = routeOf { rpcService<ICarpoolService>().carpoolTranslationAvailable() },
                plain = routeOf { rpcService<ICarpoolService>().listPostings(null) },
                inLanguage = routeOf { rpcService<ICarpoolService>().listPostingsInLanguage(null, "de") },
                setConsent = routeOf { rpcService<ICarpoolService>().setCarpoolPostingTranslationConsent("x", true) },
                create =
                    routeOf {
                        rpcService<ICarpoolService>().createPosting(
                            CarpoolPostingInput(CarpoolPostingType.OFFER, "a", "b", LocalDate(2099, 1, 1)),
                        )
                    },
            )
        val serializer = ListSerializer(CarpoolPostingDto.serializer())
        withFetchStub(
            respond = { request ->
                when {
                    !request.isRpc -> StubResponse()
                    request.rpcRoute == routes.available -> request.answerWith(jsonOf(Boolean.serializer(), available))
                    request.rpcRoute == routes.plain || request.rpcRoute == routes.inLanguage ->
                        request.answerWith(
                            jsonOf(serializer, feed),
                        )
                    request.rpcRoute == routes.create ->
                        request.answerWith(jsonOf(CarpoolPostingDto.serializer(), posting("new", notes = "n", own = true)))
                    request.rpcRoute == routes.setConsent ->
                        request.answerWith(jsonOf(CarpoolPostingDto.serializer(), posting("new", notes = "n", own = true, consent = true)))
                    else -> request.answerWith("[]")
                }
            },
        ) { calls -> block(calls, routes) }
    }

    private fun HTMLElement.shows(text: String): Boolean = textContent.orEmpty().contains(text)

    @Test
    fun aTranslatedNoteIsMarked_andTheSwitchSwapsTheTextOnTheSameSpotWithoutAServerCall(): Promise<Unit> =
        formTest {
            AppState.setSession(session())
            val feed = listOf(posting("a", notes = "Abfahrt 18:30 Uhr", translated = "Departure 18:30"))
            withStub(available = true, feed = feed) { calls, routes ->
                mountedForm("t6-carpool-translated") { root, element ->
                    renderCarpoolScreen(root)
                    awaitUntil("the translation is shown") { element().shows("Departure 18:30") }
                    val screen = element()
                    assertTrue(calls.toRoute(routes.inLanguage).isNotEmpty(), "asked in the UI language")
                    assertTrue(screen.shows("Maschinell übersetzt"), "marked as machine translated")
                    assertFalse(screen.shows("Abfahrt 18:30 Uhr"), "the original is not shown at the same time")
                    val text = screen.allOf("[lang]").first { it.textContent.orEmpty().contains("Departure 18:30") }
                    assertEquals("en", text.getAttribute("lang"))
                    val switch = screen.buttonNamed("Original anzeigen")
                    assertEquals("false", switch.getAttribute("aria-pressed"))
                    val rpcBefore = calls.count { it.isRpc }

                    switch.click()
                    awaitUntil("the original is shown") { element().shows("Abfahrt 18:30 Uhr") }
                    assertFalse(screen.shows("Departure 18:30"))
                    assertEquals("de", text.getAttribute("lang"), "the lang attribute follows the shown language")
                    val back = screen.buttonNamed("Übersetzung anzeigen")
                    assertEquals("true", back.getAttribute("aria-pressed"))
                    assertTrue(screen.shows("Maschinell übersetzt"), "the marking stays in both views")
                    assertEquals(rpcBefore, calls.count { it.isRpc }, "no server call for the switch")

                    back.click()
                    awaitUntil("the translation is back") { element().shows("Departure 18:30") }
                    assertEquals(rpcBefore, calls.count { it.isRpc })
                }
            }
        }

    @Test
    fun aNoteWithoutATranslation_andAnOwnTrip_areShownPlainWithoutAMarkingLine(): Promise<Unit> =
        formTest {
            AppState.setSession(session())
            val feed =
                listOf(
                    posting("a", notes = "Nur Original"),
                    posting("b", notes = "Eigene Notiz", own = true, consent = true),
                )
            withStub(available = true, feed = feed) { _, _ ->
                mountedForm("t6-carpool-plain") { root, element ->
                    renderCarpoolScreen(root)
                    awaitUntil("both notes are shown") { element().shows("Nur Original") && element().shows("Eigene Notiz") }
                    assertFalse(element().shows("Maschinell übersetzt"))
                    assertTrue(element().allOf("button").none { it.textContent?.trim() == "Original anzeigen" })
                }
            }
        }

    @Test
    fun whileTranslationIsUnavailable_thePlainListIsRequested_asBefore(): Promise<Unit> =
        formTest {
            AppState.setSession(session())
            withStub(available = false, feed = listOf(posting("a", notes = "Notiz"))) { calls, routes ->
                mountedForm("t6-carpool-unavailable") { root, element ->
                    renderCarpoolScreen(root)
                    awaitUntil("the list is loaded") { element().shows("Notiz") }
                    assertTrue(calls.toRoute(routes.plain).isNotEmpty())
                    assertTrue(calls.toRoute(routes.inLanguage).isEmpty(), "no translation request while it is unavailable")
                }
            }
        }

    @Test
    fun theConsentBoxIsOfferedOnlyWhenAvailable_andSavingCallsTheSetterOnlyWhenTicked(): Promise<Unit> =
        formTest {
            AppState.setSession(session())
            withStub(available = true, feed = emptyList()) { calls, routes ->
                mountedForm("t6-carpool-consent") { root, element ->
                    renderCarpoolScreen(root)
                    awaitUntil("the page is built") { element().shows("Fahrten") }
                    val host = openCreateForm(element(), formId)
                    awaitUntil("the consent box is visible") {
                        host.allOf("label").any {
                            it.textContent.orEmpty().trim() == "Notiz automatisch übersetzen lassen" &&
                                it.isRendered()
                        }
                    }
                    val box = host.controlOf("Notiz automatisch übersetzen lassen") as HTMLInputElement
                    assertFalse(box.checked, "a new trip starts without consent")
                    assertTrue(host.shows("Orte, Uhrzeiten, Treffpunkt, Kontaktdaten und Ihr Name werden nie gesendet"))
                    assertNotNull(box.getAttribute("aria-describedby"))
                    host.typeInto("Von (Ort oder PLZ)", "Wolfsburg")
                    host.typeInto("Nach (Ort oder PLZ)", "Berlin")
                    host.typeInto("Freie Plätze", "2")
                    (host.controlOf("Abfahrtsdatum") as HTMLInputElement).let {
                        it.value = "2099-06-01"
                        it.dispatchEvent(
                            org.w3c.dom.events
                                .Event("input"),
                        )
                        it.dispatchEvent(
                            org.w3c.dom.events
                                .Event("blur"),
                        )
                    }
                    box.click()
                    host.buttonNamed("Speichern").click()
                    awaitUntil("the consent call is made") { calls.toRoute(routes.setConsent).size == 1 }
                    assertEquals(true, calls.singleCall(routes.setConsent).rpcParam(1) as Boolean)
                }
            }
        }

    @Test
    fun theConsentBoxIsHidden_whileTranslationIsUnavailable(): Promise<Unit> =
        formTest {
            AppState.setSession(session())
            withStub(available = false, feed = emptyList()) { _, _ ->
                mountedForm("t6-carpool-consent-hidden") { root, element ->
                    renderCarpoolScreen(root)
                    awaitUntil("the page is built") { element().shows("Fahrten") }
                    val host = openCreateForm(element(), formId)
                    awaitAppScopeIdle("the availability read finished")
                    assertTrue(
                        host.allOf("label").none {
                            it.textContent.orEmpty().trim() == "Notiz automatisch übersetzen lassen" &&
                                it.isRendered()
                        },
                    )
                }
            }
        }
}
