package network.lapis.cloud.client

import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.delay
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.PushAdminStateDto
import network.lapis.cloud.shared.domain.PushConfigDto
import network.lapis.cloud.shared.domain.PushDeviceDto
import network.lapis.cloud.shared.domain.SessionInfoDto
import org.w3c.dom.HTMLElement
import kotlin.js.Promise
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class FakePushBrowser(
    override var supported: Boolean = true,
    override var permission: String = "default",
    private val answer: String = "granted",
) : PushBrowser {
    val calls = mutableListOf<String>()
    var subscription: PushSubscriptionData? = null

    override fun requestPermission(): Promise<String> {
        calls += "permission"
        permission = answer
        return Promise.resolve(answer)
    }

    override suspend fun registrationScriptUrl(): String? = null

    override suspend fun register(scriptUrl: String) {
        calls += "register $scriptUrl"
    }

    override suspend fun currentSubscription() = subscription

    override suspend fun subscribe(applicationServerKey: String): PushSubscriptionData {
        calls += "subscribe $applicationServerKey"
        return PushSubscriptionData("https://fcm.googleapis.com/e1", "p", "a").also { subscription = it }
    }

    override suspend fun unsubscribe() {
        calls += "unsubscribe"
        subscription = null
    }

    override suspend fun sha256Hex(text: String) = "hash:$text"

    override fun onOpenDashboard(handler: () -> Unit) = Unit
}

private fun device(
    id: String,
    hash: String? = null,
) = PushDeviceDto(id = id, label = "FIREFOX", createdAt = LocalDateTime(2026, 12, 1, 10, 0), endpointHash = hash)

private class FakePushApi(
    var config: PushConfigDto = PushConfigDto(available = true, vapidPublicKey = "KEY"),
    val devices: MutableList<PushDeviceDto> = mutableListOf(),
) : PushApi {
    val removed = mutableListOf<String>()

    override suspend fun config() = config

    override suspend fun devices() = devices.toList()

    override suspend fun register(
        endpoint: String,
        p256dh: String,
        auth: String,
    ): PushDeviceDto = device("new", "hash:$endpoint").also { devices.add(0, it) }

    override suspend fun remove(deviceId: String) {
        removed += deviceId
        devices.removeAll { it.id == deviceId }
    }
}

/** V1.9.379 -- the push UI in a real mounted KVision root, against a fake browser and a fake API (no worker, no push service). */
class PushUiDomTest {
    private companion object {
        val stylesLoaded: Boolean =
            run {
                js("require('bootstrap/dist/css/bootstrap.min.css')")
                js("require('./theme.css')")
                true
            }
    }

    private val session =
        SessionInfoDto(
            memberId = "member-1",
            displayName = "Dana Keller",
            role = AccountRole.MEMBER,
            status = MemberStatus.ACTIVE,
            expiresAt = LocalDateTime(2099, 1, 1, 0, 0),
        )

    private fun HTMLElement.hasText(fragment: String) = textContent.orEmpty().contains(fragment)

    private fun withSection(
        browser: FakePushBrowser,
        api: FakePushApi,
        id: String,
        block: suspend (() -> HTMLElement) -> Unit,
    ): Promise<Unit> =
        formTest {
            AppState.setSession(session)
            mountedForm(id) { root, element ->
                renderPushNotificationSection(root, browser, api, {}, "#/dsgvo")
                block(element)
            }
        }

    @Test
    fun nothingIsShown_whenPushIsUnavailableAndThereIsNoDevice(): Promise<Unit> {
        val browser = FakePushBrowser()
        return withSection(browser, FakePushApi(config = PushConfigDto()), "push-none") { el ->
            delay(100)
            assertFalse(el().hasText("Benachrichtigungen"))
            assertEquals(emptyList(), browser.calls)
        }
    }

    @Test
    fun switchingOn_asksOnlyOnClick_inTheRightOrder_andMarksThisDevice(): Promise<Unit> {
        val browser = FakePushBrowser()
        return withSection(browser, FakePushApi(), "push-on") { el ->
            awaitUntil("section") { el().hasText("Auf diesem Gerät ausgeschaltet.") }
            assertEquals(emptyList(), browser.calls, "no permission prompt on load")
            assertEquals("polite", el().querySelector("[role=status][aria-live]")?.getAttribute("aria-live"))
            el().buttonNamed("Benachrichtigungen auf diesem Gerät einschalten").click()
            awaitUntil("switched on") { el().hasText("Auf diesem Gerät eingeschaltet.") }
            assertEquals("permission", browser.calls[0])
            assertTrue(browser.calls[1].startsWith("register /app/sw.js?t="))
            assertEquals("subscribe KEY", browser.calls[2])
            assertTrue(el().hasText("(dieses Gerät)"))
            awaitUntil("focus on the toggle") { document.activeElement?.id == "lapis-push-toggle" }
        }
    }

    @Test
    fun aDisabledDevice_isShownAsSuch_andOffersToSwitchOnAgain(): Promise<Unit> {
        val browser = FakePushBrowser(permission = "granted")
        browser.subscription = PushSubscriptionData("https://fcm.googleapis.com/e1", "p", "a")
        val api =
            FakePushApi(
                config = PushConfigDto(available = true, vapidPublicKey = "KEY", hasDevices = true),
                devices = mutableListOf(device("d1", "hash:https://fcm.googleapis.com/e1").copy(disabled = true)),
            )
        return withSection(browser, api, "push-disabled") { el ->
            awaitUntil("disabled text") { el().hasText("abgeschaltet") }
            assertFalse(el().hasText("Auf diesem Gerät eingeschaltet."))
            assertTrue(el().hasText("Abgeschaltet nach wiederholten Zustellfehlern"))
            el().buttonNamed("Benachrichtigungen auf diesem Gerät einschalten")
        }
    }

    @Test
    fun aBlockedOrUnsupportedBrowser_getsATextAndNoButton(): Promise<Unit> {
        val browser = FakePushBrowser(permission = "denied")
        return withSection(browser, FakePushApi(), "push-denied") { el ->
            awaitUntil("denied text") { el().hasText("blockiert") }
            assertTrue(el().allOf("button").isEmpty())
        }
    }

    @Test
    fun removingADevice_needsNoDialog_andMovesTheFocus(): Promise<Unit> {
        val api = FakePushApi(config = PushConfigDto(hasDevices = true), devices = mutableListOf(device("d1"), device("d2")))
        return withSection(FakePushBrowser(), api, "push-list") { el ->
            awaitUntil("list") { el().querySelectorAll("li").length == 2 }
            assertTrue(el().hasText("derzeit nicht verfügbar"))
            assertTrue(el().hasText("noch keine Zustellung"))
            (document.getElementById("lapis-push-remove-d1") as HTMLElement).click()
            awaitUntil("removed") { el().querySelectorAll("li").length == 1 }
            assertEquals(listOf("d1"), api.removed)
            awaitUntil("focus on the next remove button") { document.activeElement?.id == "lapis-push-remove-d2" }
            (document.getElementById("lapis-push-remove-d2") as HTMLElement).click()
            awaitUntil("empty") { el().querySelectorAll("li").length == 0 }
            awaitUntil("focus on the heading") { document.activeElement?.id == PUSH_DEVICES_HEADING_ID }
        }
    }

    @Test
    fun theButtonsMeetTargetSizeAndTextContrast(): Promise<Unit> {
        assertTrue(stylesLoaded)
        val api = FakePushApi(devices = mutableListOf(device("d1")))
        return withSection(FakePushBrowser(), api, "push-a11y") { el ->
            awaitUntil("list") { el().querySelectorAll("li").length == 1 }
            delay(300)
            val buttons = el().allOf("button")
            assertEquals(2, buttons.size)
            buttons.forEach {
                val box = it.getBoundingClientRect()
                console.log("push target ${it.textContent?.trim()}: ${box.width} x ${box.height}")
                assertTrue(box.height >= 24.0 && box.width >= 24.0)
            }
            val texts = el().allOf("button") + el().allOf(".text-muted") + el().allOf("h2") + el().allOf("h3")
            texts.forEach {
                val ratio = contrast(rgb(window.getComputedStyle(it).color), backgroundOf(it))
                console.log("push contrast ${it.textContent?.trim()?.take(30)}: $ratio")
                assertTrue(ratio >= 4.5, "contrast $ratio for '${it.textContent}'")
            }
        }
    }

    @Test
    fun theAdminSwitch_isAbsentWithoutOperatorConfiguration_andOtherwiseSaves(): Promise<Unit> =
        formTest {
            mountedForm("push-admin") { root, element ->
                renderOrganizationPushSwitch(root, load = { PushAdminStateDto(operatorConfigured = false) }, toastSuccess = {})
                delay(100)
                assertNull(element().querySelector("[role=switch]"))
                var saved: Boolean? = null
                renderOrganizationPushSwitch(
                    root,
                    load = { PushAdminStateDto(operatorConfigured = true, enabled = false) },
                    save = { wanted -> wanted.also { saved = it } },
                    toastSuccess = {},
                )
                awaitUntil("switch") { element().querySelector("[role=switch]") != null }
                val switch = element().querySelector("[role=switch]") as HTMLElement
                assertEquals("false", switch.getAttribute("aria-checked"))
                assertTrue(document.getElementById(switch.getAttribute("aria-labelledby")!!) != null)
                assertTrue(document.getElementById(switch.getAttribute("aria-describedby")!!) != null)
                switch.click()
                awaitUntil("saved") { switch.getAttribute("aria-checked") == "true" }
                assertEquals(true, saved)
            }
        }

    private fun rgb(css: String): List<Double> = Regex("""[\d.]+""").findAll(css).map { it.value.toDouble() }.toList()

    /** The first opaque background of the element or an ancestor; white if none paints one. */
    private fun backgroundOf(element: HTMLElement): List<Double> {
        var current: HTMLElement? = element
        while (current != null) {
            val value = rgb(window.getComputedStyle(current).backgroundColor)
            if (value.size == 3 || (value.size == 4 && value[3] >= 1.0)) return value
            current = current.parentElement as? HTMLElement
        }
        return listOf(255.0, 255.0, 255.0)
    }

    private fun contrast(
        one: List<Double>,
        other: List<Double>,
    ): Double {
        fun luminance(c: List<Double>): Double {
            val (r, g, b) =
                c.take(3).map {
                    val v = it / 255.0
                    if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
                }
            return 0.2126 * r + 0.7152 * g + 0.0722 * b
        }
        val (high, low) = listOf(luminance(one), luminance(other)).sortedDescending()
        return (high + 0.05) / (low + 0.05)
    }
}
