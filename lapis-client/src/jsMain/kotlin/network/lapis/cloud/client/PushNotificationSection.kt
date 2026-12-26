package network.lapis.cloud.client

import io.kvision.core.onClick
import io.kvision.html.Button
import io.kvision.html.ButtonStyle
import io.kvision.html.div
import io.kvision.html.h2
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import io.kvision.panel.simplePanel
import io.kvision.panel.vPanel
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.await
import kotlinx.coroutines.launch
import network.lapis.cloud.shared.domain.PushConfigDto
import network.lapis.cloud.shared.domain.PushDeviceDto
import network.lapis.cloud.shared.rpc.IPushService
import org.w3c.dom.HTMLElement

internal const val PUSH_SECTION_ID = "lapis-push-section"
private const val PUSH_HEADING_ID = "lapis-push-heading"
private const val PUSH_TOGGLE_ID = "lapis-push-toggle"
private const val FOCUS_RETRIES = 30
private const val FOCUS_RETRY_MS = 16

/** The RPC surface of the push UI -- an interface so DOM tests can drive it without a server. Exceptions propagate. */
internal interface PushApi {
    suspend fun config(): PushConfigDto

    suspend fun devices(): List<PushDeviceDto>

    suspend fun register(
        endpoint: String,
        p256dh: String,
        auth: String,
    ): PushDeviceDto

    suspend fun remove(deviceId: String)
}

internal object RpcPushApi : PushApi {
    override suspend fun config() = rpcService<IPushService>().getPushConfig()

    override suspend fun devices() = rpcService<IPushService>().listOwnPushDevices()

    override suspend fun register(
        endpoint: String,
        p256dh: String,
        auth: String,
    ) = rpcService<IPushService>().registerWebPushDevice(endpoint = endpoint, p256dh = p256dh, auth = auth)

    override suspend fun remove(deviceId: String) = rpcService<IPushService>().removePushDevice(deviceId)
}

private class PushState(
    val config: PushConfigDto,
    val devices: List<PushDeviceDto>,
    val permission: String,
    val thisDeviceHash: String?,
) {
    val thisDevice: PushDeviceDto? = thisDeviceHash?.let { hash -> devices.firstOrNull { it.endpointHash == hash } }
}

/** The hash of this browser's subscription, or `null`. A browser error reads as "not subscribed". */
internal suspend fun thisBrowserEndpointHash(browser: PushBrowser): String? =
    try {
        if (!browser.supported) null else browser.currentSubscription()?.let { browser.sha256Hex(it.endpoint) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        null
    }

private fun focusByIdWhenRendered(
    id: String,
    fallbackId: String,
    attempt: Int = 0,
) {
    val element = document.getElementById(id) as? HTMLElement
    when {
        element != null -> element.focus()
        attempt < FOCUS_RETRIES -> window.setTimeout({ focusByIdWhenRendered(id, fallbackId, attempt + 1) }, FOCUS_RETRY_MS)
        else -> (document.getElementById(fallbackId) as? HTMLElement)?.focus()
    }
}

/**
 * V1.9.379 -- "Benachrichtigungen" on "Meine Daten". Nothing is shown while push is unavailable and the member has no device; with devices
 * the list stays, so that they can be removed. The permission prompt is opened only by the click on the switch-on button.
 */
internal class PushNotificationSection(
    private val host: SimplePanel,
    private val browser: PushBrowser,
    private val api: PushApi,
    private val toastSuccess: (String) -> Unit,
    private val focusOnFirstRender: Boolean,
) {
    private var body: SimplePanel? = null
    private var status: io.kvision.html.Div? = null
    private var firstRender = true

    fun load(focusId: String? = null) {
        AppScope.launch { reload(focusId) }
    }

    private suspend fun reload(focusId: String?) {
        val state =
            guarded {
                val config = api.config()
                val devices = if (config.available || config.hasDevices) api.devices() else emptyList()
                PushState(
                    config = config,
                    devices = devices,
                    permission = browser.permission,
                    thisDeviceHash = if (devices.isEmpty() && !config.available) null else thisBrowserEndpointHash(browser),
                )
            } ?: return
        if (!state.config.available && !state.config.hasDevices) {
            host.removeAll()
            body = null
            return
        }
        render(state)
        if (firstRender && focusOnFirstRender) focusByIdWhenRendered(PUSH_HEADING_ID, PUSH_HEADING_ID)
        firstRender = false
        if (focusId != null) focusByIdWhenRendered(focusId, PUSH_DEVICES_HEADING_ID)
    }

    /** The frame and its live region are created once and stay, so that screen readers announce changes of the state text. */
    private fun frame(): SimplePanel {
        body?.let { return it }
        val root = host.vPanel(spacing = 8) { addCssClasses("border rounded p-3") }
        root.setAttribute("id", PUSH_SECTION_ID)
        val heading = root.h2(tr("Benachrichtigungen")) { addCssClass("h5") }
        heading.setAttribute("id", PUSH_HEADING_ID)
        heading.setAttribute("tabindex", "-1")
        root.div(
            tr(
                "Ihr Gerät kann Sie auf neue Mitteilungen hinweisen. Die Benachrichtigung enthält weder Absender noch Inhalt. Der " +
                    "Push-Dienst Ihres Browser-Herstellers erfährt dabei, dass und wann Ihr Gerät benachrichtigt wird.",
            ),
        ) { addCssClasses("text-muted small") }
        root.div(
            tr(
                "Die Einschaltung gilt nur für die aktuelle Anmeldung. Nach dem Abmelden oder dem Ablauf der Sitzung schalten Sie " +
                    "sie bei Bedarf erneut ein.",
            ),
        ) { addCssClasses("text-muted small") }
        val live = root.div(className = "fw-bold")
        live.setAttribute("role", "status")
        live.setAttribute("aria-live", "polite")
        status = live
        return root.simplePanel().also { body = it }
    }

    private fun render(state: PushState) {
        val panel = frame()
        panel.removeAll()
        val thisDevice = state.thisDevice
        val disabled = thisDevice?.disabled == true
        val active = thisDevice != null && !disabled && state.permission == "granted"
        status?.content =
            when {
                !state.config.available -> gettext("Benachrichtigungen sind derzeit nicht verfügbar.")
                !browser.supported -> gettext("Dieser Browser unterstützt keine Push-Benachrichtigungen.")
                state.permission == "denied" ->
                    gettext(
                        "Benachrichtigungen sind für diese Seite im Browser blockiert. Sie können das in den " +
                            "Website-Einstellungen Ihres Browsers ändern.",
                    )
                disabled ->
                    gettext(
                        "Auf diesem Gerät wurden die Benachrichtigungen nach wiederholten Zustellfehlern abgeschaltet. " +
                            "Schalten Sie sie erneut ein.",
                    )
                active -> gettext("Auf diesem Gerät eingeschaltet.")
                else -> gettext("Auf diesem Gerät ausgeschaltet.")
            }
        if (state.config.available && browser.supported && state.permission != "denied") {
            val buttons = panel.buttonRow()
            if (active) {
                val off =
                    buttons.actionButton(
                        ActionIcon.REMOVE,
                        tr("Auf diesem Gerät ausschalten"),
                        style = ButtonStyle.OUTLINEPRIMARY,
                    )
                off.setAttribute("id", PUSH_TOGGLE_ID)
                off.onClick { switchOff(off, thisDevice!!) }
            } else {
                val on =
                    buttons.actionButton(
                        ActionIcon.APPROVE,
                        tr("Benachrichtigungen auf diesem Gerät einschalten"),
                        style = ButtonStyle.PRIMARY,
                    )
                on.setAttribute("id", PUSH_TOGGLE_ID)
                on.onClick { switchOn(on, state.config) }
            }
        }
        panel.pushDeviceList(devices = state.devices, thisDeviceHash = state.thisDeviceHash, onRemove = { device, button ->
            removeFromList(button, device, state)
        })
    }

    private fun busy(
        button: Button,
        block: suspend () -> Unit,
    ) {
        if (button.disabled) return
        button.setAttribute("aria-busy", "true")
        runGuardedAction(button) {
            try {
                block()
            } finally {
                button.removeAttribute("aria-busy")
            }
        }
    }

    private fun switchOn(
        button: Button,
        config: PushConfigDto,
    ) {
        if (button.disabled) return
        val key = config.vapidPublicKey ?: return
        // Order matters: permission first and inside the click, then worker, subscription and server.
        val permission = browser.requestPermission()
        busy(button) {
            var done = false
            try {
                if (permission.await() == "granted") {
                    browser.register(pushWorkerUrl(gettext("Neue Mitteilung")))
                    val subscription = browser.subscribe(key)
                    done = guarded { api.register(subscription.endpoint, subscription.p256dh, subscription.auth) } != null
                    if (!done) browser.unsubscribe()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                notifyError(tr("Die Anmeldung beim Push-Dienst Ihres Browsers ist fehlgeschlagen."))
            }
            if (done) toastSuccess(tr("Benachrichtigungen sind auf diesem Gerät eingeschaltet."))
            reload(PUSH_TOGGLE_ID)
        }
    }

    private suspend fun unsubscribeQuietly() {
        try {
            browser.unsubscribe()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // The server side is already removed; a left-over browser subscription receives nothing.
        }
    }

    private fun switchOff(
        button: Button,
        device: PushDeviceDto,
    ) {
        busy(button) {
            if (guarded { api.remove(device.id) } != null) {
                unsubscribeQuietly()
                toastSuccess(tr("Benachrichtigungen sind auf diesem Gerät ausgeschaltet."))
            }
            reload(PUSH_TOGGLE_ID)
        }
    }

    private fun removeFromList(
        button: Button,
        device: PushDeviceDto,
        state: PushState,
    ) {
        val index = state.devices.indexOfFirst { it.id == device.id }
        val next = state.devices.getOrNull(index + 1)
        busy(button) {
            val removed = guarded { api.remove(device.id) } != null
            if (removed) {
                if (device.id == state.thisDevice?.id) unsubscribeQuietly()
                toastSuccess(tr("Das Gerät wurde entfernt."))
            }
            val focus =
                when {
                    !removed -> pushRemoveButtonId(device.id)
                    next != null -> pushRemoveButtonId(next.id)
                    else -> PUSH_DEVICES_HEADING_ID
                }
            reload(focus)
        }
    }
}

/** Mounts the section on "Meine Daten". Not shown to a guest session. */
internal fun renderPushNotificationSection(
    root: SimplePanel,
    browser: PushBrowser = DefaultPushBrowser,
    api: PushApi = RpcPushApi,
    toastSuccess: (String) -> Unit = { notifySuccess(it) },
    deepLinkHash: String = window.location.hash,
) {
    val session = AppState.session ?: return
    if (session.isGuest) return
    PushNotificationSection(
        host = root.simplePanel(),
        browser = browser,
        api = api,
        toastSuccess = toastSuccess,
        focusOnFirstRender = parseHashQueryParam(deepLinkHash, "section") == PUSH_SECTION_ID,
    ).load()
}

/**
 * The worker URL carries the notification title; after a language change (or with an old registration) it is registered again under the new
 * URL. Best effort, never a permission prompt.
 */
internal suspend fun syncPushWorkerLanguage(browser: PushBrowser = DefaultPushBrowser) {
    try {
        if (!browser.supported || browser.permission != "granted") return
        val current = browser.registrationScriptUrl() ?: return
        val wanted = pushWorkerUrl(gettext("Neue Mitteilung"))
        if (!current.endsWith(wanted)) browser.register(wanted)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        console.warn("push worker update failed")
    }
}
