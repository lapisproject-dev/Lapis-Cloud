package network.lapis.cloud.server.routes

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.plugin
import io.ktor.server.routing.HttpMethodRouteSelector
import io.ktor.server.routing.RoutingNode
import io.ktor.server.routing.RoutingRoot
import io.ktor.server.testing.testApplication
import network.lapis.cloud.server.db.SourceScan
import network.lapis.cloud.server.module

/**
 * V1.9.389 (SEC-04) -- nobody can add a cookie-reachable write route without deciding how it is protected.
 *
 * Every write route (POST, PUT, PATCH, DELETE) of the real application, found twice -- by scanning the source for route literals (also
 * finds conditionally registered routes) and by walking the live routing tree (also finds Kilua's generated `/rpc` routes) -- must be
 * exactly one of: (a) under `/api` or `/rpc` and therefore protected by [SameOriginGuard]; (b) in [SameOriginExemptions.ALL]; (c) in
 * [OUTSIDE_GUARD] with the protection that stands in for the guard. For class (a) the test also PROVES the guard acts: a request with a
 * foreign `Origin` and a session cookie gets `403 CROSS_ORIGIN_REFUSED`.
 */
class SameOriginCoverageTripwireTest :
    FunSpec({
        val writeMethods = setOf(HttpMethod.Post, HttpMethod.Put, HttpMethod.Patch, HttpMethod.Delete)
        val exempt =
            SameOriginExemptions.ALL.keys
                .map { it.template }
                .toSet()

        fun isGuardedPrefix(path: String) = path.startsWith("/api/") || path.startsWith("/rpc/")

        fun runtimeWriteRoutes(app: Application): Set<RouteKey> {
            val root = app.plugin(RoutingRoot)
            return root
                .descendants()
                .filterIsInstance<RoutingNode>()
                .mapNotNull { node ->
                    val selector = node.selector as? HttpMethodRouteSelector ?: return@mapNotNull null
                    val method = selector.method
                    if (method in writeMethods) RouteKey(method = method, template = routeTemplate(node.parent!!)) else null
                }.toSet()
        }

        fun sourceWriteLiterals(): Set<String> {
            val pattern = Regex("""^\s*(?:post|put|patch|delete)\("(/[^"]*)"\)""", RegexOption.MULTILINE)
            return SourceScan
                .mainFiles()
                .flatMap { file -> pattern.findAll(file.readText()).map { it.groupValues[1] }.toList() }
                .toSet()
        }

        test("every write route found in the source or at runtime is protected, exempted, or listed as outside with its own protection") {
            lateinit var runtime: Set<RouteKey>
            testApplication {
                application {
                    module()
                    runtime = runtimeWriteRoutes(this)
                }
                startApplication()
            }
            val runtimePaths = runtime.map { it.template }.toSet()
            val unclassified =
                (runtimePaths + sourceWriteLiterals())
                    .filterNot { isGuardedPrefix(it) || it in exempt || it in OUTSIDE_GUARD.keys }
                    .sorted()
            unclassified.shouldBeEmpty()
            // the Kilua routes are generated, not literals -- they must be seen at runtime or the check silently covers nothing
            runtime.count { it.template.startsWith("/rpc/") && it.method == HttpMethod.Post } shouldBeGreaterThan 20
            runtime.count { it.template.startsWith("/api/") } shouldBeGreaterThan 40
        }

        test("no stale entry: every exemption and every outside-guard route still exists") {
            lateinit var runtime: Set<RouteKey>
            testApplication {
                application {
                    module()
                    runtime = runtimeWriteRoutes(this)
                }
                startApplication()
            }
            val sources = sourceWriteLiterals()
            val known = runtime.map { it.template }.toSet() + sources
            // exempted routes may be registered conditionally (embed, payment webhooks), so the source literal counts too
            SameOriginExemptions.ALL.keys
                .filterNot { it in runtime || it.template in sources }
                .map { "exemption without a route: $it" }
                .shouldBeEmpty()
            OUTSIDE_GUARD.keys
                .filterNot { it in known }
                .map { "outside-guard entry without a route: $it" }
                .shouldBeEmpty()
        }

        test("every protected route answers a cross-origin write with 403 CROSS_ORIGIN_REFUSED, whatever the method") {
            lateinit var runtime: Set<RouteKey>
            val failures = mutableListOf<String>()
            testApplication {
                application {
                    module()
                    runtime = runtimeWriteRoutes(this)
                }
                startApplication()
                val protected = runtime.filter { isGuardedPrefix(it.template) && it.template !in exempt }
                protected.size shouldBeGreaterThan 60
                for (route in protected) {
                    val path = route.template.replace(Regex("""\{[^}]*\}"""), "1")
                    val response =
                        client.request(path) {
                            method = route.method
                            header(HttpHeaders.Origin, "https://evil.example")
                            header(HttpHeaders.Cookie, "lapis_session=stolen-or-not")
                        }
                    val body = response.bodyAsText()
                    if (response.status != HttpStatusCode.Forbidden || !body.contains(CROSS_ORIGIN_REFUSED_CODE)) {
                        failures += "${route.method.value} ${route.template}: ${response.status} ${body.take(80)}"
                    }
                }
            }
            failures.shouldBeEmpty()
        }

        test("the exemption list is explicit and reasoned") {
            SameOriginExemptions.ALL.size shouldBe 4
            SameOriginExemptions.ALL.values.forEach { it.isNotBlank() shouldBe true }
        }
    })

/**
 * Write routes OUTSIDE `/api` and `/rpc`: they never get the guard, so each names what protects it instead. Keyed by the route template.
 */
internal val OUTSIDE_GUARD: Map<String, String> =
    mapOf(
        "/federation/inbox" to "Signed server-to-server messages; the signature is verified, no cookie is read.",
        "/federation/oidc/token" to "OIDC token endpoint: client authentication and a one-time code, no session cookie.",
        "/federation/oidc/register" to "OIDC dynamic client registration: machine endpoint, no session cookie.",
        "/federation/oidc/backchannel-logout" to "Signed logout token from a peer, no session cookie.",
        "/federation/oidc/rp/login" to "Checks the origin of its own form post itself.",
        "/federation/oidc/authorize/consent" to
            "OPEN QUESTION (Q5): cookie-authenticated consent form that checks neither Origin nor a token. Proposed: isStrictSameOriginFormPost.",
        "/mcp" to "API-key authenticated, never a session cookie.",
        "/auth/keycloak/logout-redirect" to "Redirect endpoint of the external identity provider.",
        "/s/{id}/report" to "Public, rate limited, acts as nobody.",
        "/veranstaltung/{slug}/anmeldung" to "Own strict same-origin form check or an unguessable token.",
        "/veranstaltung/{slug}/anmeldung/konto" to "Own strict same-origin form check or an unguessable token.",
        "/veranstaltung/{slug}/storno" to "Own strict same-origin form check or an unguessable token.",
        "/veranstaltung/{slug}/zahlung" to "Own strict same-origin form check or an unguessable token.",
    )
