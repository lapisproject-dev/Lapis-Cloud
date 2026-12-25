package network.lapis.cloud.server.routes

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import network.lapis.cloud.server.ops.HealthCheck

/**
 * V1.9.390 -- anonymous container health endpoint: `200 ok` or `503 not ok`, nothing else (no detail, no cookies). Registered outside
 * every `authenticate {}` block, next to `/robots.txt`. See docs/architecture/container-operations.adoc.
 */
internal fun Route.healthRoutes(health: HealthCheck) {
    get("/healthz") {
        val ok = health.isHealthy()
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.respondText(
            if (ok) "ok" else "not ok",
            ContentType.Text.Plain,
            if (ok) HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable,
        )
    }
}
