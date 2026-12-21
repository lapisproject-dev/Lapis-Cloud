package network.lapis.cloud.server.routes

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Route
import io.ktor.server.routing.get

private const val SERVICE_WORKER_RESOURCE = "/push/sw.js"

private object ServiceWorkerAsset {
    val bytes: ByteArray =
        checkNotNull(ServiceWorkerAsset::class.java.getResourceAsStream(SERVICE_WORKER_RESOURCE)) {
            "The push service worker is missing from the server resources."
        }.use { it.readBytes() }
}

/**
 * V1.9.379 -- the service worker of the web push notifications. Served from the server's own resources under `/app/sw.js` (never from the
 * client resources), so its scope is `/app/` and no `Service-Worker-Allowed` header is needed. 404 while Web Push is not configured.
 */
fun Route.registerPushServiceWorkerRoute(enabled: Boolean) {
    val script = ServiceWorkerAsset.bytes
    get("/app/sw.js") {
        if (!enabled) {
            call.respond(HttpStatusCode.NotFound)
            return@get
        }
        call.response.header(HttpHeaders.CacheControl, "no-cache")
        call.response.header("X-Content-Type-Options", "nosniff")
        call.response.header("Content-Security-Policy", "default-src 'none'")
        call.respondBytes(bytes = script, contentType = ContentType.Text.JavaScript.withParameter("charset", "utf-8"))
    }
}
