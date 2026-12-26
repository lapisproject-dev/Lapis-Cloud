package network.lapis.cloud.client

import kotlinx.browser.window
import kotlinx.coroutines.await
import org.khronos.webgl.ArrayBuffer
import org.khronos.webgl.Uint8Array
import org.khronos.webgl.get
import org.khronos.webgl.set
import kotlin.js.Promise

internal const val PUSH_WORKER_PATH = "/app/sw.js"
private const val PUSH_WORKER_SCOPE = "/app/"
private const val PUSH_ACTIVATION_TIMEOUT_MS = 10_000

internal data class PushSubscriptionData(
    val endpoint: String,
    val p256dh: String,
    val auth: String,
)

/**
 * V1.9.379 -- everything the push UI needs from the browser; an interface so DOM tests run without a service worker or a push service.
 * Deliberately never uses `navigator.serviceWorker.ready`, which never settles without a registration.
 */
internal interface PushBrowser {
    val supported: Boolean

    /** `default`, `granted` or `denied`. */
    val permission: String

    /** Returns the promise itself: the call must happen inside the click handler (user activation). Never call it on load. */
    fun requestPermission(): Promise<String>

    /** The script URL of the registered push worker, or `null` without a registration. */
    suspend fun registrationScriptUrl(): String?

    suspend fun register(scriptUrl: String)

    suspend fun currentSubscription(): PushSubscriptionData?

    suspend fun subscribe(applicationServerKey: String): PushSubscriptionData

    suspend fun unsubscribe()

    suspend fun sha256Hex(text: String): String

    fun onOpenDashboard(handler: () -> Unit)
}

/** The worker URL carries the notification title in the current language; the push itself carries nothing. */
internal fun pushWorkerUrl(title: String): String = "$PUSH_WORKER_PATH?t=" + js("encodeURIComponent")(title).unsafeCast<String>()

internal fun base64UrlToBytes(value: String): Uint8Array {
    val padded = value.replace('-', '+').replace('_', '/') + "=".repeat((4 - value.length % 4) % 4)
    val raw = window.atob(padded)
    val bytes = Uint8Array(raw.length)
    for (i in raw.indices) bytes[i] = raw[i].code.toByte()
    return bytes
}

internal object DefaultPushBrowser : PushBrowser {
    override val supported: Boolean
        get() =
            js(
                "typeof navigator !== 'undefined' && 'serviceWorker' in navigator && typeof window !== 'undefined' && " +
                    "'PushManager' in window && 'Notification' in window && window.isSecureContext === true",
            ).unsafeCast<Boolean>()

    override val permission: String
        get() = if (supported) js("Notification.permission").unsafeCast<String>() else "default"

    override fun requestPermission(): Promise<String> = js("Notification.requestPermission()").unsafeCast<Promise<String>>()

    private suspend fun registration(): dynamic {
        if (!supported) return null
        val container: dynamic = window.navigator.asDynamic().serviceWorker
        return container.getRegistration(PUSH_WORKER_SCOPE).unsafeCast<Promise<dynamic>>().await()
    }

    override suspend fun registrationScriptUrl(): String? {
        val current = registration() ?: return null
        val worker = current.active ?: current.waiting ?: current.installing ?: return null
        val url = worker.scriptURL.unsafeCast<String>()
        return url.takeIf { it.contains(PUSH_WORKER_PATH) }
    }

    override suspend fun register(scriptUrl: String) {
        val container: dynamic = window.navigator.asDynamic().serviceWorker
        val options = js("({})")
        options.scope = PUSH_WORKER_SCOPE
        options.updateViaCache = "none"
        val registration = container.register(scriptUrl, options).unsafeCast<Promise<dynamic>>().await()
        val worker: dynamic = registration.installing ?: registration.waiting ?: registration.active ?: return
        if (worker.state == "activated") return
        Promise<Unit> { resolve, reject ->
            val timer = window.setTimeout({ reject(IllegalStateException("service worker not activated")) }, PUSH_ACTIVATION_TIMEOUT_MS)
            val onChange: () -> Unit = {
                if (worker.state == "activated") {
                    window.clearTimeout(timer)
                    resolve(Unit)
                }
            }
            worker.addEventListener("statechange", onChange)
            onChange()
        }.await()
    }

    private suspend fun browserSubscription(): dynamic {
        val current = registration() ?: return null
        return current.pushManager
            .getSubscription()
            .unsafeCast<Promise<dynamic>>()
            .await()
    }

    private fun toData(subscription: dynamic): PushSubscriptionData {
        val json: dynamic = subscription.toJSON()
        return PushSubscriptionData(
            endpoint = subscription.endpoint.unsafeCast<String>(),
            p256dh = json.keys.p256dh.unsafeCast<String>(),
            auth = json.keys.auth.unsafeCast<String>(),
        )
    }

    override suspend fun currentSubscription(): PushSubscriptionData? {
        val subscription = browserSubscription() ?: return null
        return toData(subscription)
    }

    /** A subscription made for another server key (rotated operator key) is replaced. */
    private fun sameKey(
        subscription: dynamic,
        key: Uint8Array,
    ): Boolean {
        val buffer = subscription.options?.applicationServerKey ?: return true
        val existing = Uint8Array(buffer.unsafeCast<ArrayBuffer>())
        return existing.length == key.length && (0 until key.length).all { existing[it] == key[it] }
    }

    override suspend fun subscribe(applicationServerKey: String): PushSubscriptionData {
        val current = registration() ?: error("no service worker registration")
        val key = base64UrlToBytes(applicationServerKey)
        val existing = browserSubscription()
        if (existing != null) {
            if (sameKey(existing, key)) return toData(existing)
            existing.unsubscribe().unsafeCast<Promise<Boolean>>().await()
        }
        val options = js("({})")
        options.userVisibleOnly = true
        options.applicationServerKey = key
        return toData(
            current.pushManager
                .subscribe(options)
                .unsafeCast<Promise<dynamic>>()
                .await(),
        )
    }

    override suspend fun unsubscribe() {
        val subscription = browserSubscription() ?: return
        subscription.unsubscribe().unsafeCast<Promise<Boolean>>().await()
    }

    override suspend fun sha256Hex(text: String): String {
        val encoder: dynamic = js("new TextEncoder()")
        val buffer =
            window
                .asDynamic()
                .crypto.subtle
                .digest("SHA-256", encoder.encode(text))
                .unsafeCast<Promise<ArrayBuffer>>()
                .await()
        val bytes = Uint8Array(buffer)
        return (0 until bytes.length).joinToString("") { (bytes[it].toInt() and 0xFF).toString(16).padStart(2, '0') }
    }

    override fun onOpenDashboard(handler: () -> Unit) {
        if (!supported) return
        val listener: (dynamic) -> Unit = { event -> if (event.data?.type == "lapis-open-dashboard") handler() }
        val container: dynamic = window.navigator.asDynamic().serviceWorker
        container.addEventListener("message", listener)
        // Without onmessage assignment the queued messages of a freshly focused window stay held back.
        if (container.startMessages != null) container.startMessages()
    }
}
