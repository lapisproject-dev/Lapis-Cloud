package network.lapis.cloud.client

import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.FederationRelationshipDirection
import network.lapis.cloud.shared.domain.FederationRelationshipDto
import network.lapis.cloud.shared.domain.FederationRelationshipPageDto
import network.lapis.cloud.shared.domain.FederationRelationshipStatus
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.SessionInfoDto
import network.lapis.cloud.shared.rpc.IFederationService
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLInputElement
import org.w3c.dom.events.Event
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * V1.9.403 -- the federation page: the deep link opens its tab, rejecting needs no dialog, accepting puts the focus on "Abbrechen" and warns
 * about a look-alike name, ending asks twice (dialog, then password), a missing confirmation is told at the row, a foreign name is text, and
 * the buttons and badges are readable in every theme.
 */
class FederationScreenDomTest {
    private val stylesLoaded = loadA11yStyles()
    private val evilHost = "<img src=x onerror=alert(1)>.example"

    private fun relationship(
        id: String,
        direction: FederationRelationshipDirection,
        status: FederationRelationshipStatus,
        host: String = "partner.example",
        unicode: String? = null,
    ) = FederationRelationshipDto(
        id = id,
        direction = direction,
        status = status,
        remoteActorUri = "https://$host/federation/actor",
        remoteInboxUri = "https://$host/federation/inbox",
        createdAt = LocalDateTime(2026, 12, 1, 10, 0),
        updatedAt = LocalDateTime(2026, 12, 1, 10, 0),
        remoteHostAscii = host,
        remoteHostUnicode = unicode,
    )

    private fun session(stepUp: Boolean) =
        SessionInfoDto(
            memberId = "admin-1",
            displayName = "Ada Admin",
            role = AccountRole.ADMIN,
            status = MemberStatus.ACTIVE,
            expiresAt = LocalDateTime(2099, 1, 1, 0, 0),
            isAdmin = true,
            stepUpAvailable = stepUp,
        )

    private class Calls {
        val rejected = mutableListOf<String>()
        val undone = mutableListOf<String>()
        val stepUps = mutableListOf<String>()
    }

    private suspend fun scenario(
        inbound: List<FederationRelationshipDto> = emptyList(),
        outbound: List<FederationRelationshipDto> = emptyList(),
        truncated: Boolean = false,
        stepUp: Boolean = true,
        undoRefused: Boolean = false,
        block: suspend (HTMLElement, Calls) -> Unit,
    ) {
        val listRoute = routeOf { rpcService<IFederationService>().listFederationRelationships(null, null, 1) }
        val countRoute = routeOf { rpcService<IFederationService>().countPendingInbound() }
        val getRoute = routeOf { rpcService<IFederationService>().getFederationRelationship("x") }
        val rejectRoute = routeOf { rpcService<IFederationService>().rejectInboundFollow("x") }
        val undoRoute = routeOf { rpcService<IFederationService>().undoRelationship("x") }
        val calls = Calls()
        AppState.setSession(session(stepUp))
        val all = inbound + outbound
        withFetchStub(
            respond = { request ->
                when {
                    !request.isRpc -> {
                        calls.stepUps += request.body
                        StubResponse(status = 204)
                    }
                    request.rpcRoute == listRoute -> {
                        val status = request.rpcParam(0) as String?
                        val direction = request.rpcParam(1) as String?
                        val items =
                            (if (direction == "INBOUND") inbound else outbound).filter { status == null || it.status.name == status }
                        request.answerWith(
                            jsonOf(FederationRelationshipPageDto.serializer(), FederationRelationshipPageDto(items, truncated)),
                        )
                    }
                    request.rpcRoute == countRoute -> request.answerWith(inbound.size.toString())
                    request.rpcRoute == getRoute ->
                        request.answerWith(
                            jsonOf(FederationRelationshipDto.serializer(), all.first { it.id == request.rpcParam(0) as String }),
                        )
                    request.rpcRoute == rejectRoute -> {
                        calls.rejected += request.rpcParam(0) as String
                        request.answerWith(jsonOf(FederationRelationshipDto.serializer(), inbound.first()))
                    }
                    request.rpcRoute == undoRoute -> {
                        calls.undone += request.rpcParam(0) as String
                        if (undoRefused) {
                            serviceExceptionResult(
                                request.json.id as Int,
                                "network.lapis.cloud.shared.rpc.StepUpRequiredException",
                            )
                        } else {
                            request.answerWith(jsonOf(FederationRelationshipDto.serializer(), all.first()))
                        }
                    }
                    else -> request.answerWith("null")
                }
            },
        ) { _ ->
            mountedForm("federation-screen") { root, element ->
                renderFederationScreen(root, "verbindungen")
                awaitAppScopeIdle("the page finished loading")
                block(element(), calls)
            }
        }
    }

    private fun test(block: suspend () -> Unit): Promise<Unit> = formTest { block() }

    private fun HTMLElement.text() = textContent.orEmpty()

    private fun openModals(): List<HTMLElement> {
        val modals = document.querySelectorAll(".modal.show")
        return (0 until modals.length).map { modals.item(it) as HTMLElement }
    }

    @Test
    fun theDeepLinkOpensTheTab_andTheTabNamesTheOpenRequests(): Promise<Unit> =
        test {
            val request = relationship("in-1", FederationRelationshipDirection.INBOUND, FederationRelationshipStatus.PENDING)
            scenario(inbound = listOf(request)) { page, _ ->
                val tab = assertNotNull(page.querySelector("#federation-tab-verbindungen") as? HTMLElement)
                assertEquals("true", tab.getAttribute("aria-selected"))
                awaitUntil("the count is in the tab") { tab.textContent?.contains("(1 offen)") == true }
                assertEquals("uebersicht", resolveFederationTab("../x"))
                assertEquals("schluessel", resolveFederationTab(" Schluessel "))
            }
        }

    @Test
    fun rejectingNeedsNoDialog(): Promise<Unit> =
        test {
            val request = relationship("in-1", FederationRelationshipDirection.INBOUND, FederationRelationshipStatus.PENDING)
            scenario(inbound = listOf(request)) { page, calls ->
                page.buttonNamed("Ablehnen").click()
                awaitUntil("rejected") { calls.rejected == listOf("in-1") }
                assertTrue(openModals().isEmpty(), "no dialog for a rejection")
            }
        }

    @Test
    fun acceptingAsksWithTheFocusOnCancel_andWarnsAboutLookAlikeNames(): Promise<Unit> =
        test {
            val request =
                relationship(
                    "in-1",
                    FederationRelationshipDirection.INBOUND,
                    FederationRelationshipStatus.PENDING,
                    host = "xn--bcher-kva.example",
                    unicode = "bücher.example",
                )
            scenario(inbound = listOf(request)) { page, _ ->
                page.buttonNamed("Annehmen").click()
                awaitUntil("dialog") { openModals().isNotEmpty() }
                val modal = openModals().last()
                assertTrue(modal.text().contains("Sonderzeichen"))
                assertTrue(modal.text().contains("xn--bcher-kva.example (bücher.example)"))
                awaitUntil("focus on cancel") { document.activeElement?.textContent?.trim() == "Abbrechen" }
            }
        }

    @Test
    fun endingAsksTwice_andAMissingConfirmationIsToldAtTheRow(): Promise<Unit> =
        test {
            val active = relationship("out-1", FederationRelationshipDirection.OUTBOUND, FederationRelationshipStatus.ACTIVE)
            scenario(outbound = listOf(active), undoRefused = true) { page, calls ->
                page.buttonNamed("Beenden").click()
                awaitUntil("first dialog") { openModals().isNotEmpty() }
                assertNull(openModals().last().querySelector("input[type=password]"))
                openModals().last().buttonNamed("Beenden").click()
                awaitUntil("password dialog") { openModals().any { it.querySelector("input[type=password]") != null } }
                assertTrue(calls.undone.isEmpty())
                val modal = openModals().first { it.querySelector("input[type=password]") != null }
                val input = modal.querySelector("input[type=password]") as HTMLInputElement
                input.value = "a-test-password"
                input.dispatchEvent(Event("input"))
                input.dispatchEvent(Event("change"))
                modal.buttonNamed("Bestätigen").click()
                awaitUntil("undo was tried") { calls.undone == listOf("out-1") }
                assertTrue(calls.stepUps.single().contains("FEDERATION_RELATIONSHIP_END"))
                assertTrue(calls.stepUps.single().contains("\"subject\":\"out-1\""))
                val row = assertNotNull(page.querySelector(".federation-row") as? HTMLElement)
                val alert = assertNotNull(row.querySelector("[role=alert]") as? HTMLElement)
                awaitUntil("the sentence is shown") { alert.text().contains("Passwort-Bestätigung ist abgelaufen oder fehlt") }
                awaitUntil("the sentence has the focus") { document.activeElement == alert }
            }
        }

    @Test
    fun aCutListSaysSo_andWithoutAPossibleConfirmationTheConsequentialButtonsAreMarked(): Promise<Unit> =
        test {
            val active = relationship("out-1", FederationRelationshipDirection.OUTBOUND, FederationRelationshipStatus.ACTIVE)
            scenario(outbound = listOf(active), truncated = true, stepUp = false) { page, _ ->
                assertTrue(page.text().contains("Es werden nur die neuesten 200 Einträge angezeigt."))
                assertTrue(page.text().contains("Für Ihr Konto ist keine Passwort-Bestätigung möglich."))
                val end = page.buttonNamed("Beenden")
                assertEquals("true", end.getAttribute("aria-disabled"))
                end.click()
                kotlinx.coroutines.delay(200)
                assertTrue(openModals().isEmpty())
            }
        }

    @Test
    fun aForeignHostIsText_neverMarkup(): Promise<Unit> =
        test {
            val row =
                relationship("out-1", FederationRelationshipDirection.OUTBOUND, FederationRelationshipStatus.ACTIVE, host = evilHost)
            scenario(outbound = listOf(row)) { page, _ ->
                assertNull(page.querySelector("img"), "no element may be created from a foreign name")
                assertTrue(page.text().contains(evilHost))
            }
        }

    @Test
    fun badgesAndButtonsKeepTextContrastAndTargetSizeInEveryTheme(): Promise<Unit> =
        test {
            assertTrue(stylesLoaded)
            val active = relationship("out-1", FederationRelationshipDirection.OUTBOUND, FederationRelationshipStatus.ACTIVE)
            val request = relationship("in-1", FederationRelationshipDirection.INBOUND, FederationRelationshipStatus.PENDING)
            scenario(inbound = listOf(request), outbound = listOf(active)) { page, _ ->
                val buttons = page.allOf(".federation-row button")
                assertTrue(buttons.size >= 3)
                buttons.forEach {
                    val box = it.getBoundingClientRect()
                    assertTrue(box.height >= 24.0 && box.width >= 24.0, "target ${box.width} x ${box.height}")
                    // The 44 px rule for coarse pointers is theme.css `.btn:not(.btn-link)`, not measurable with a mouse.
                    assertTrue(it.classList.contains("btn"))
                    assertFalse(it.classList.contains("btn-link"))
                }
                forEachTheme { theme ->
                    (page.allOf(".federation-row .badge") + page.allOf(".federation-row .btn-outline-danger")).forEach {
                        val ratio = contrast(window.getComputedStyle(it).color, effectiveBackground(it))
                        assertTrue(ratio >= 4.5, "$theme contrast $ratio for '${it.textContent}'")
                    }
                }
            }
        }

    private fun effectiveBackground(element: HTMLElement): String {
        var current: HTMLElement? = element
        while (current != null) {
            val value = window.getComputedStyle(current).backgroundColor
            if (alphaOf(value) >= 1.0) return value
            current = current.parentElement as? HTMLElement
        }
        return window.getComputedStyle(document.body!!).backgroundColor.let { if (alphaOf(it) >= 1.0) it else "rgb(255, 255, 255)" }
    }
}
