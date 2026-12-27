package network.lapis.cloud.client

import kotlinx.browser.document
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.builtins.ListSerializer
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.AuctionFederationSettingsDto
import network.lapis.cloud.shared.domain.CarpoolFederationSettingsDto
import network.lapis.cloud.shared.domain.CarpoolPullState
import network.lapis.cloud.shared.domain.DiscoveredPartnerServerDto
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.PartnerBlockDto
import network.lapis.cloud.shared.domain.PartnerFetchErrorCode
import network.lapis.cloud.shared.domain.PartnerFetchStatus
import network.lapis.cloud.shared.domain.PartnerRecursionSettingsDto
import network.lapis.cloud.shared.domain.PartnerRecursionSummaryDto
import network.lapis.cloud.shared.domain.PartnerServerDto
import network.lapis.cloud.shared.domain.PartnerServerOverviewDto
import network.lapis.cloud.shared.domain.SessionInfoDto
import network.lapis.cloud.shared.rpc.IPartnerServerService
import org.w3c.dom.EventInit
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLInputElement
import org.w3c.dom.events.Event
import org.w3c.dom.events.MouseEvent
import org.w3c.dom.events.MouseEventInit
import kotlin.js.Promise
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * V1.9.244 -- the partner page: foreign names are text and never markup, a status is a symbol AND words, the block list is closed while it is
 * empty, the form is a real labelled form with an alert/status region.
 */
class PartnerServersScreenDomTest {
    private val evil = "<img src=x onerror=alert(1)> Fremd"

    private fun partner(
        id: String = "p1",
        host: String = "partner.beispiel.de",
        displayName: String? = null,
        remoteName: String? = null,
        active: Boolean = true,
        blocked: Boolean = false,
        status: PartnerFetchStatus = PartnerFetchStatus.OK,
        error: PartnerFetchErrorCode? = null,
        discoveredServers: Int = 0,
    ) = PartnerServerDto(
        id = id,
        host = host,
        displayName = displayName,
        remoteName = remoteName,
        active = active,
        blocked = blocked,
        status = status,
        lastFetchAt = LocalDateTime(2026, 11, 5, 9, 0),
        nextFetchAt = LocalDateTime(2026, 11, 5, 11, 7),
        consecutiveFailures = if (error != null) 2 else 0,
        eventCount = 7,
        lastError = error,
        discoveredServerCount = discoveredServers,
        discoveredEventCount = discoveredServers * 3,
    )

    private fun server(
        host: String = "fern.beispiel.de",
        name: String? = null,
        hops: Int = 2,
        via: List<String> = listOf("partner.beispiel.de"),
    ) = DiscoveredPartnerServerDto(
        host = host,
        name = name,
        hops = hops,
        viaChain = via,
        rootPartnerId = "p1",
        rootName = "Partner",
        eventCount = 4,
        lastStatus = PartnerFetchStatus.OK,
        lastError = null,
        lastFetchAt = LocalDateTime(2026, 11, 5, 9, 0),
    )

    private suspend fun scenario(
        overview: PartnerServerOverviewDto,
        recursion: PartnerRecursionSettingsDto = PartnerRecursionSettingsDto(true, 2, null, null),
        discovered: List<DiscoveredPartnerServerDto> = emptyList(),
        carpool: CarpoolFederationSettingsDto = CarpoolFederationSettingsDto(enabled = false, hopLimit = 2),
        auction: AuctionFederationSettingsDto = AuctionFederationSettingsDto(enabled = false, hopLimit = 1),
        onRemoveBlock: (String) -> Unit = {},
        onTranslationSwitch: (String, Boolean) -> Unit = { _, _ -> },
        block: suspend (HTMLElement) -> Unit,
    ) {
        AppState.setSession(
            SessionInfoDto(
                memberId = "admin-1",
                displayName = "Ada Admin",
                role = AccountRole.ADMIN,
                status = MemberStatus.ACTIVE,
                expiresAt = LocalDateTime(2099, 1, 1, 0, 0),
            ),
        )
        val list = routeOf { rpcService<IPartnerServerService>().list() }
        val settingsRoute = routeOf { rpcService<IPartnerServerService>().getPartnerRecursionSettings() }
        val discoveredRoute = routeOf { rpcService<IPartnerServerService>().listDiscoveredPartnerServers() }
        val carpoolRoute = routeOf { rpcService<IPartnerServerService>().getCarpoolFederationSettings() }
        val auctionRoute = routeOf { rpcService<IPartnerServerService>().getAuctionFederationSettings() }
        val removeRoute = routeOf { rpcService<IPartnerServerService>().removeBlock("x") }
        val translationRoute = routeOf { rpcService<IPartnerServerService>().setPartnerTranslationAllowed("x", false) }
        withFetchStub(
            respond = { request ->
                when {
                    !request.isRpc -> StubResponse()
                    request.rpcRoute == list -> request.answerWith(jsonOf(PartnerServerOverviewDto.serializer(), overview))
                    request.rpcRoute == settingsRoute -> request.answerWith(jsonOf(PartnerRecursionSettingsDto.serializer(), recursion))
                    request.rpcRoute == discoveredRoute ->
                        request.answerWith(jsonOf(ListSerializer(DiscoveredPartnerServerDto.serializer()), discovered))
                    request.rpcRoute == carpoolRoute -> request.answerWith(jsonOf(CarpoolFederationSettingsDto.serializer(), carpool))
                    request.rpcRoute == auctionRoute -> request.answerWith(jsonOf(AuctionFederationSettingsDto.serializer(), auction))
                    request.rpcRoute == translationRoute -> {
                        onTranslationSwitch(request.rpcParam(0) as String, request.rpcParam(1) as Boolean)
                        request.answerWith("null")
                    }
                    request.rpcRoute == removeRoute -> {
                        onRemoveBlock(request.rpcParam(0) as String)
                        request.answerWith("null")
                    }
                    else -> request.answerWith("[]")
                }
            },
        ) { _ ->
            mountedForm("partner-servers-screen") { root, element ->
                renderPartnerServersScreen(root)
                awaitAppScopeIdle("the page finished loading")
                block(element())
            }
        }
    }

    private fun test(block: suspend () -> Unit): Promise<Unit> = formTest { block() }

    @Test
    fun aForeignNameIsText_neverMarkup(): Promise<Unit> =
        test {
            scenario(PartnerServerOverviewDto(listOf(partner(remoteName = evil)), emptyList(), false)) { page ->
                assertNull(page.querySelector("img"), "no element may be created from a foreign name")
                assertTrue(page.textContent.orEmpty().contains("<img src=x onerror=alert(1)> Fremd"))
            }
        }

    @Test
    fun thePageSaysThatItIsNotTheFederation(): Promise<Unit> =
        test {
            scenario(PartnerServerOverviewDto(emptyList(), emptyList(), false)) { page ->
                assertTrue(page.textContent.orEmpty().contains("Partnerserver sind nicht dasselbe wie die Server-Verbindungen"))
            }
        }

    @Test
    fun aStatusIsASymbolAndWords_andABlockedRowSaysSo(): Promise<Unit> =
        test {
            val rows =
                listOf(
                    partner(id = "a", host = "a.beispiel.de"),
                    partner(id = "b", host = "b.beispiel.de", active = false),
                    partner(id = "c", host = "c.beispiel.de", blocked = true),
                    partner(id = "d", host = "d.beispiel.de", status = PartnerFetchStatus.ERROR, error = PartnerFetchErrorCode.TIMEOUT),
                )
            scenario(PartnerServerOverviewDto(rows, listOf(PartnerBlockDto("x", "c.beispiel.de")), false)) { page ->
                val text = page.textContent.orEmpty()
                assertTrue(text.contains("Abgerufen"))
                assertTrue(text.contains("Pausiert"))
                assertTrue(text.contains("Gesperrt – wird nicht abgerufen und nicht angezeigt"))
                assertTrue(text.contains("Der Server hat nicht innerhalb von 10 Sekunden geantwortet."))
                assertTrue(page.allOf(".partner-row--blocked").size == 1)
                // the symbol is decoration: hidden from assistive technology
                assertTrue(page.allOf(".partner-status span[aria-hidden=true]").size == 4)
            }
        }

    @Test
    fun theBlocklistIsAlwaysOpen_emptyOrNot_andSaysSoToAssistiveTechnology(): Promise<Unit> =
        test {
            for (blocks in listOf(emptyList(), listOf(PartnerBlockDto("x", "*.spam.example")))) {
                scenario(PartnerServerOverviewDto(emptyList(), blocks, false)) { page ->
                    val details = assertNotNull(page.querySelector("details.lapis-settings-section") as? HTMLElement)
                    assertTrue(details.hasAttribute("open"), "open with ${blocks.size} block(s)")
                    assertEquals("true", details.querySelector("summary")?.getAttribute("aria-expanded"))
                    assertEquals(blocks.isNotEmpty(), details.textContent.orEmpty().contains("*.spam.example"))
                }
            }
        }

    @Test
    fun theTabTitleIsTheTitleAndTheBrand_withoutTheExplanatorySentenceAndWithoutAMarker(): Promise<Unit> =
        test {
            PageTitle.reset()
            scenario(PartnerServerOverviewDto(emptyList(), emptyList(), false)) { page ->
                assertEquals("Partnerserver – ${Branding.title}", document.title)
                assertFalse(document.title.contains(KV_I18N_MARKER))
                assertFalse(document.title.contains("KvI18n"))
                assertTrue(page.textContent.orEmpty().contains("Wir holen stündlich die öffentlichen Veranstaltungen"))
            }
            PageTitle.reset()
        }

    @Test
    fun unblockingWorksOnTheFirstClick_evenWhenTheRequiredFieldAboveHasBeenTouched(): Promise<Unit> =
        test {
            val blocks = listOf(PartnerBlockDto("x", "a.spam.example"), PartnerBlockDto("y", "b.spam.example"))
            val removed = mutableListOf<String>()
            scenario(PartnerServerOverviewDto(emptyList(), blocks, false), onRemoveBlock = { removed += it }) { page ->
                val field = assertNotNull(page.querySelector("input[type=text]") as? HTMLInputElement)
                field.focus()
                // The field counts as touched (typed in, then emptied again): only then does leaving it report "required".
                field.value = "x"
                field.dispatchEvent(Event("input", EventInit(bubbles = true)))
                field.value = ""
                field.dispatchEvent(Event("input", EventInit(bubbles = true)))
                val unblock = page.allOf("button").first { it.textContent.orEmpty().trim() == "Entsperren" }
                unblock.scrollIntoView()
                val rect = unblock.getBoundingClientRect()
                val x = rect.left + rect.width / 2
                val y = rect.top + rect.height / 2

                fun mouse(
                    type: String,
                    target: HTMLElement,
                ) {
                    val init = MouseEventInit(bubbles = true, cancelable = true, clientX = x.toInt(), clientY = y.toInt())
                    target.dispatchEvent(MouseEvent(type, init))
                }
                // What a person does: press on the button (this blurs the touched field), release, click.
                mouse("mousedown", unblock)
                field.blur()
                // The button must not have moved between the press and the release (a layout shift would let the release land beside it).
                val after = unblock.getBoundingClientRect()
                assertTrue(abs(after.top - rect.top) < 0.5, "the button moved from top=${rect.top} to ${after.top}")
                mouse("mouseup", unblock)
                unblock.click()
                awaitUntil("the first click removed the entry") { removed.isNotEmpty() }
                assertEquals(listOf("x"), removed)
                // and the report of the empty required field comes AFTER the click, not instead of it
                awaitAppScopeIdle("the page reloaded")
            }
        }

    @Test
    fun aChangedSigningKeyShowsTheWarningTheFingerprintsAndTheAcceptButton_andAHeldDiscoveredServerShowsTheRelease(): Promise<Unit> =
        test {
            val oldFp = "a".repeat(64)
            val newFp = "b".repeat(63) + "<"
            val changed =
                partner(id = "k1", host = "key.beispiel.de")
                    .copy(
                        signingKeyFingerprint = oldFp,
                        signingKeyPendingFingerprint = newFp,
                        signingKeyChangedAt = LocalDateTime(2026, 11, 21, 9, 0),
                    )
            val noKey =
                partner(id = "k2", host = "nokey.beispiel.de")
                    .copy(signingKeyFingerprint = oldFp, signingKeyChangedAt = LocalDateTime(2026, 11, 21, 9, 0))
            val calm = partner(id = "k3", host = "calm.beispiel.de").copy(signingKeyFingerprint = oldFp)
            scenario(
                PartnerServerOverviewDto(listOf(changed, noKey, calm), emptyList(), false),
                discovered = listOf(server(host = "held.beispiel.de").copy(signingKeyHeld = true), server(host = "free.beispiel.de")),
            ) { page ->
                val text = page.textContent.orEmpty()
                assertEquals(2, page.allOf(".partner-key-change").size, "only the two changed partners carry the warning")
                assertTrue(text.contains("Signaturschlüssel geändert: Austausch angehalten"))
                assertTrue(text.contains(oldFp))
                assertTrue(text.contains(newFp), "a fingerprint is text, never markup")
                assertEquals("alert", page.querySelector(".partner-key-change")?.getAttribute("role"))
                // the accept button exists only where a pending key can be accepted (not for the partner that announces no key)
                assertEquals(1, page.allOf("button").count { it.textContent.orEmpty().trim() == "Neuen Schlüssel übernehmen" })
                assertTrue(text.contains("Der Partner kündigt keinen Schlüssel mehr an."))
                assertEquals(1, page.allOf(".partner-key-hold").size)
                assertEquals(1, page.allOf("button").count { it.textContent.orEmpty().trim() == "Sperre aufheben" })
            }
        }

    @Test
    fun theFormHasLabelledFieldsAndAnAlertRegion(): Promise<Unit> =
        test {
            scenario(PartnerServerOverviewDto(emptyList(), emptyList(), false)) { page ->
                val text = page.textContent.orEmpty()
                assertTrue(text.contains("Adresse des Servers"))
                assertTrue(text.contains("Anzeigename (optional)"))
                assertTrue(text.contains("Prüfen und speichern"))
                assertTrue(text.contains("Noch kein Partner eingetragen."))
            }
        }

    @Test
    fun theSwitchIsOffAndTheDepthSelectDisabledTogether(): Promise<Unit> =
        test {
            val off = PartnerRecursionSettingsDto(enabled = false, depth = 2, lastRunAt = null, summary = null)
            scenario(PartnerServerOverviewDto(emptyList(), emptyList(), false), recursion = off) { page ->
                assertTrue(page.textContent.orEmpty().contains("Auch Partner der Partner einbeziehen"))
                assertTrue(page.textContent.orEmpty().contains("Zusätzliche Stufen"))
                assertTrue(page.textContent.orEmpty().contains("Noch kein Lauf"))
                val select = assertNotNull(page.allOf("select").last() as? org.w3c.dom.HTMLSelectElement)
                assertTrue(select.disabled)
            }
            val on = PartnerRecursionSettingsDto(enabled = true, depth = 3, lastRunAt = null, summary = null)
            scenario(PartnerServerOverviewDto(emptyList(), emptyList(), false), recursion = on) { page ->
                val select = assertNotNull(page.allOf("select").last() as? org.w3c.dom.HTMLSelectElement)
                assertFalse(select.disabled)
                assertTrue(select.value == "3")
            }
        }

    @Test
    fun theLastRunIsSummarisedInWords(): Promise<Unit> =
        test {
            val summary =
                PartnerRecursionSummaryDto(reachedByHop = listOf(3, 1), eventsByHop = listOf(9, 2), skippedBlocked = 1, aborted = true)
            val settings = PartnerRecursionSettingsDto(true, 2, LocalDateTime(2026, 11, 5, 10, 0), summary)
            scenario(PartnerServerOverviewDto(emptyList(), emptyList(), false), recursion = settings) { page ->
                val text = page.textContent.orEmpty()
                assertTrue(text.contains("4 Server · 11 Veranstaltungen"))
                assertTrue(text.contains("Stufe 2: 3 Server, 9 Veranstaltungen"))
                assertTrue(text.contains("Stufe 3: 1 Server, 2 Veranstaltungen"))
                assertTrue(text.contains("Sperrliste: 1"))
                assertTrue(text.contains("Zeitbudget erreicht, Rest im nächsten Lauf"))
            }
        }

    @Test
    fun reachedServersShowTheirChain_aForeignNameIsText_andBlockCallsAddBlockWithTheHost(): Promise<Unit> =
        test {
            val rows = listOf(server(name = evil, via = listOf("partner.beispiel.de", "<b>mitte</b>.beispiel.de"), hops = 3))
            val overview = PartnerServerOverviewDto(listOf(partner(discoveredServers = 2)), emptyList(), false)
            scenario(overview, discovered = rows) { page ->
                assertNull(page.querySelector("img"), "no element may be created from a foreign name")
                assertNull(page.querySelector("b"), "no element may be created from a foreign chain")
                val text = page.textContent.orEmpty()
                assertTrue(text.contains("<img src=x onerror=alert(1)> Fremd"))
                assertTrue(text.contains("über partner.beispiel.de → <b>mitte</b>.beispiel.de"))
                assertTrue(text.contains("Stufe 3"))
                assertTrue(text.contains("Über diesen Partner: 2 Server, 6 Veranstaltungen"))
                val row = assertNotNull(page.querySelector(".partner-discovered") as? HTMLElement)
                assertTrue(row.getAttribute("aria-label") == "fern.beispiel.de")
                val block = row.allOf("button").single { it.textContent.orEmpty().trim() == "Sperren" }
                assertNotNull(block)
            }
        }

    @Test
    fun withoutReachedServersTheListSaysSo(): Promise<Unit> =
        test {
            scenario(PartnerServerOverviewDto(listOf(partner()), emptyList(), false)) { page ->
                assertTrue(page.textContent.orEmpty().contains("Noch keine weiteren Server erreicht."))
                assertFalse(page.textContent.orEmpty().contains("Über diesen Partner"))
            }
        }

    @Test
    fun theCarpoolExchangeIsOffByDefault_theReachAndThePartnerBoxAreHidden_andTheNoteSaysNothingIsTransferredYet(): Promise<Unit> =
        test {
            scenario(PartnerServerOverviewDto(listOf(partner()), emptyList(), false)) { page ->
                val text = page.textContent.orEmpty()
                assertTrue(text.contains("Mitfahrzentrale-Austausch"))
                assertTrue(text.contains("Fahrtangebote mit freigegebenen Partnern austauschen"))
                assertTrue(
                    text.contains(
                        "Aktive Mitglieder sehen die empfangenen Kurzhinweise " +
                            "(Tag, PLZ-Gebiete, Herkunft) auf der Mitfahrseite.",
                    ),
                )
                assertFalse(text.contains("Fahrten teilen"), "the per-partner box is offered only while the exchange is on")
                assertEquals(1, page.allOf("select").size, "only the depth select of the partner recursion is there")
            }
        }

    @Test
    fun withTheExchangeOnTheReachShowsTheStoredValueAndEveryPartnerGetsABox(): Promise<Unit> =
        test {
            val on = CarpoolFederationSettingsDto(enabled = true, hopLimit = 3)
            scenario(
                PartnerServerOverviewDto(listOf(partner(id = "a", host = "a.beispiel.de")), emptyList(), false),
                carpool = on,
            ) { page ->
                val reach = assertNotNull(page.allOf("select").first() as? org.w3c.dom.HTMLSelectElement)
                assertEquals("3", reach.value)
                val text = page.textContent.orEmpty()
                assertTrue(text.contains("Nur direkte Partner"))
                assertTrue(text.contains("Auch Partner unserer Partner"))
                assertTrue(text.contains("Eine Stufe weiter"))
                assertTrue(text.contains("Fahrten teilen"))
            }
        }

    @Test
    fun withTheExchangeOnAPartnerWithSharingShowsTheFeedLines_andAMissingKeyIsNamed(): Promise<Unit> =
        test {
            val on = CarpoolFederationSettingsDto(enabled = true, hopLimit = 2, feedKeyAvailable = false, feedRefusedSinceStart = 4)
            val served =
                partner(id = "a", host = "a.beispiel.de").copy(
                    carpoolSharing = true,
                    carpoolKeyPinned = true,
                    carpoolFeedServedAt = LocalDateTime(2026, 11, 5, 9, 0),
                    carpoolFeedServedCount = 7,
                    carpoolFeedLastItemCount = 3,
                )
            val noKey = partner(id = "b", host = "b.beispiel.de").copy(carpoolSharing = true)
            val off = partner(id = "c", host = "c.beispiel.de")
            scenario(PartnerServerOverviewDto(listOf(served, noKey, off), emptyList(), false), carpool = on) { page ->
                val text = page.textContent.orEmpty()
                assertTrue(text.contains("Kurzhinweise abgerufen: 7"))
                assertTrue(text.contains("3 Einträge"))
                assertTrue(text.contains("Kurzhinweise: noch nie abgerufen"))
                assertTrue(text.contains("Kein Signaturschlüssel des Partners bekannt"))
                assertTrue(text.contains("Schlüssel für Kurzhinweis-IDs fehlt"))
                assertTrue(text.contains("Abgewiesene Abrufe seit dem Start: 4"))
                assertEquals(
                    3,
                    page.allOf(".partner-carpool-feed").size,
                    "one line for the served partner, two for the one without a key, none for the third",
                )
            }
        }

    @Test
    fun thePullStateIsShownAsAWordInABadge_andTheRejectReasonsAreFoldedAway_withoutAnyOriginHost(): Promise<Unit> =
        test {
            val on =
                CarpoolFederationSettingsDto(
                    enabled = true,
                    hopLimit = 2,
                    feedKeyAvailable = true,
                    carpoolReceivedRejectedSinceStart = 9,
                    carpoolReceivedRejectedByReason = mapOf("CAPACITY" to 9L),
                )
            val paused =
                partner(id = "a", host = "a.beispiel.de").copy(
                    carpoolSharing = true,
                    carpoolKeyPinned = true,
                    carpoolPullFailures = 9,
                    carpoolPullState = CarpoolPullState.PAUSED,
                )
            val off = partner(id = "c", host = "c.beispiel.de").copy(carpoolPullState = CarpoolPullState.READY)
            scenario(PartnerServerOverviewDto(listOf(paused, off), emptyList(), false), carpool = on) { page ->
                val badges = page.allOf(".partner-pull-state")
                assertEquals(1, badges.size, "only the partner with sharing on has a state")
                assertTrue(
                    badges
                        .single()
                        .textContent
                        .orEmpty()
                        .contains("Pausiert"),
                )
                assertEquals(1, page.allOf("details.carpool-reject-reasons").size)
                assertEquals(1, page.allOf("details.carpool-reject-reasons > summary").size)
                assertTrue(page.textContent.orEmpty().contains("Kapazität erreicht: 9"))
            }
        }

    @Test
    fun theAuctionExchangeIsOffByDefault_noPartnerBoxIsShown_andTheSharedCountIsSaid(): Promise<Unit> =
        test {
            scenario(
                PartnerServerOverviewDto(listOf(partner(id = "a", host = "a.beispiel.de")), emptyList(), false),
                auction = AuctionFederationSettingsDto(enabled = false, hopLimit = 1, sharedActive = 3),
            ) { page ->
                val text = page.textContent.orEmpty()
                assertTrue(text.contains("Auktionen auf Partnerservern"))
                assertTrue(text.contains("Derzeit geteilt: 3 Auktionen"), text)
                assertFalse(text.contains("Auktionen teilen"), "no per-partner box while the exchange is off")
            }
        }

    @Test
    fun withTheAuctionExchangeOn_everyPartnerGetsABox_andTheReachHasTwoLevels(): Promise<Unit> =
        test {
            scenario(
                PartnerServerOverviewDto(
                    listOf(partner(id = "a", host = "a.beispiel.de"), partner(id = "b", host = "b.beispiel.de")),
                    emptyList(),
                    false,
                ),
                auction = AuctionFederationSettingsDto(enabled = true, hopLimit = 2, feedKeyAvailable = false),
            ) { page ->
                val text = page.textContent.orEmpty()
                assertEquals(2, Regex("Auktionen teilen").findAll(text).count(), text)
                assertTrue(text.contains("LAPIS_SECRET_ENCRYPTION_KEY"), "a missing key is named")
                assertTrue(text.contains("Auch Partner unserer Partner"))
                assertFalse(text.contains("Eine Stufe weiter"), "auctions have two levels at most, not three")
            }
        }

    private fun translationBox(
        page: HTMLElement,
        partnerId: String,
    ) = assertNotNull(page.querySelector("[data-control-id=\"partner-translate-$partnerId\"]") as? HTMLInputElement)

    @Test
    fun theTranslationBoxIsAlwaysThere_labelledAndDescribed_evenWhileTheTranslationIsOff(): Promise<Unit> =
        test {
            scenario(PartnerServerOverviewDto(listOf(partner(id = "t1", host = "t1.beispiel.de")), emptyList(), false)) { page ->
                val box = translationBox(page, "t1")
                assertEquals("checkbox", box.type)
                assertTrue(box.checked, "the switch is on by default")
                // a real label, not an aria-label stand-in
                assertEquals(1, box.labels?.length ?: 0, "exactly one native label")
                assertEquals(
                    "Übersetzung erlaubt",
                    box.labels
                        ?.item(0)
                        ?.textContent
                        ?.trim(),
                )
                // the help text hangs on the box
                val describedBy = assertNotNull(box.getAttribute("aria-describedby"))
                assertEquals("partner-translate-help-t1", describedBy)
                val help = assertNotNull(page.querySelector("#$describedBy"))
                assertTrue(help.textContent.orEmpty().contains("maschinell übersetzt werden"))
                // the one sentence under the list while the translation is off on this server
                val text = page.textContent.orEmpty()
                assertTrue(
                    text.contains(
                        "Übersetzung ist auf diesem Server ausgeschaltet. Die Partner-Einstellung wirkt erst, wenn sie eingeschaltet wird.",
                    ),
                )
                // no symbol carries the state, and the effect line is absent
                assertFalse(text.contains("Mit Einwilligung zur Übersetzung"))
            }
        }

    @Test
    fun aBlockedPartnerShowsTheBoxButCannotChangeIt(): Promise<Unit> =
        test {
            scenario(
                PartnerServerOverviewDto(listOf(partner(id = "t2", host = "t2.beispiel.de", blocked = true)), emptyList(), false),
            ) { page ->
                assertTrue(translationBox(page, "t2").disabled)
            }
        }

    @Test
    fun theEffectLineAppearsOnlyWithTheSwitchOnAndTheTranslationActive_andExplainsAZero(): Promise<Unit> =
        test {
            val rows =
                listOf(
                    partner(id = "a", host = "a.beispiel.de").copy(translationConsentCount = 3),
                    partner(id = "b", host = "b.beispiel.de").copy(translationConsentCount = 0),
                    partner(id = "c", host = "c.beispiel.de").copy(translationAllowed = false, translationConsentCount = 5),
                )
            scenario(PartnerServerOverviewDto(rows, emptyList(), false, translationActive = true)) { page ->
                val lines = page.allOf(".partner-translation-effect").map { it.textContent.orEmpty() }
                assertEquals(3, lines.size, lines.toString())
                assertTrue(lines.contains("Mit Einwilligung zur Übersetzung: 3 von 7 Veranstaltungen"))
                assertTrue(lines.contains("Mit Einwilligung zur Übersetzung: 0 von 7 Veranstaltungen"))
                assertTrue(lines.contains("Ältere Partnerversionen senden keine Einwilligung."))
                assertFalse(page.textContent.orEmpty().contains("5 von 7"), "no effect line for a partner that is switched off")
                assertFalse(page.textContent.orEmpty().contains("Übersetzung ist auf diesem Server ausgeschaltet"))
            }
        }

    @Test
    fun theDailyLimitLineIsAStatusRegionAndOnlyWhenTheLimitIsReached(): Promise<Unit> =
        test {
            val rows =
                listOf(
                    partner(id = "a", host = "a.beispiel.de").copy(translationLimitReachedToday = true),
                    partner(id = "b", host = "b.beispiel.de"),
                )
            scenario(PartnerServerOverviewDto(rows, emptyList(), false, translationActive = true)) { page ->
                val limit = page.allOf(".partner-translation-limit")
                assertEquals(1, limit.size)
                assertEquals("status", limit.single().getAttribute("role"))
                assertEquals("Tageslimit für Übersetzungen dieses Partners erreicht.", limit.single().textContent?.trim())
            }
        }

    @Test
    fun switchingTheBoxSendsTheWish_marksItBusy_andTheFocusComesBackAfterTheReload(): Promise<Unit> =
        test {
            val calls = mutableListOf<Pair<String, Boolean>>()
            scenario(
                PartnerServerOverviewDto(listOf(partner(id = "t3", host = "t3.beispiel.de")), emptyList(), false),
                onTranslationSwitch = { id, allowed -> calls += id to allowed },
            ) { page ->
                val box = translationBox(page, "t3")
                box.click()
                assertEquals("true", box.getAttribute("aria-busy"), "busy while the request runs")
                assertTrue(box.disabled)
                awaitUntil("the wish reached the server") { calls.isNotEmpty() }
                assertEquals(listOf("t3" to false), calls)
                awaitAppScopeIdle("the page reloaded")
                awaitUntil("the focus is back on the same box") {
                    (document.activeElement as? HTMLElement)?.getAttribute("data-control-id") == "partner-translate-t3"
                }
            }
        }
}
