package network.lapis.cloud.server.http

import dev.kilua.rpc.applyRoutes
import dev.kilua.rpc.getAllServiceManagers
import dev.kilua.rpc.initRpc
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.util.AttributeKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.DevSeedData
import network.lapis.cloud.server.db.generated.SessionTable
import network.lapis.cloud.server.module
import network.lapis.cloud.server.rpc.MemberStatisticsFixtures
import network.lapis.cloud.server.rpc.installRpcErrorSanitizer
import network.lapis.cloud.server.security.SESSION_COOKIE_NAME
import network.lapis.cloud.server.security.SessionStore
import network.lapis.cloud.server.security.resolveCurrentMember
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.rpc.IPingService
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.time.Duration.Companion.seconds

private const val PING = "/rpc/routePingServiceManager0"
private val ATTRIBUTE = AttributeKey<String>("lapis.test.attribute")

private class LambdaPingService(
    private val body: suspend () -> String,
) : IPingService {
    override suspend fun ping(message: String?): String = body()
}

private fun Application.pingRpc(body: suspend (ApplicationCall) -> String) {
    initRpc { registerService(IPingService::class) { call -> LambdaPingService { body(call) } } }
    routing { getAllServiceManagers().forEach { applyRoutes(it) } }
}

private suspend fun HttpClient.ping(
    base: String = "",
    headers: List<Pair<String, String>> = emptyList(),
): HttpResponse =
    post("$base$PING") {
        contentType(ContentType.Application.Json)
        headers.forEach { (k, v) -> header(k, v) }
        setBody("""{"id":1,"method":"$PING","params":["null"],"jsonrpc":"2.0"}""")
    }

/** Real Netty (with `lapisEmbeddedServer`) on a free port. */
private fun withNetty(
    module: Application.() -> Unit,
    body: suspend (HttpClient, String) -> Unit,
) {
    val server = lapisEmbeddedServer(port = 0, host = "127.0.0.1", module = module)
    server.start(wait = false)
    val client = HttpClient(CIO) { engine { requestTimeout = 0 } }
    try {
        runBlocking {
            val port =
                server.engine
                    .resolvedConnectors()
                    .first()
                    .port
            body(client, "http://127.0.0.1:$port")
        }
    } finally {
        client.close()
        server.stop(gracePeriodMillis = 0, timeoutMillis = 5_000)
    }
}

/** V1.9.392 -- the thread switch of [installRequestOffload] must not change anything a handler can observe. */
class RequestOffloadTest :
    FunSpec({
        val fixtures = MemberStatisticsFixtures()

        beforeSpec {
            DatabaseConfig.connect()
            DevSeedData.seedIfEmpty(force = true)
        }
        afterSpec {
            transaction { SessionTable.deleteWhere { SessionTable.memberId inList fixtures.memberIds } }
            fixtures.cleanUp()
        }

        test("the parallelism is twice the pool, at least 16, at most 256") {
            RequestOffload.parallelismFor(1) shouldBe 16
            RequestOffload.parallelismFor(8) shouldBe 16
            RequestOffload.parallelismFor(10) shouldBe 20
            RequestOffload.parallelismFor(128) shouldBe 256
            RequestOffload.parallelismFor(Int.MAX_VALUE) shouldBe 256
            RequestOffload.parallelismFor(-5) shouldBe 16
        }

        test("transactions work in the offloaded body, also nested and across a suspension, and none leaks to the thread") {
            testApplication {
                application {
                    installRequestOffload()
                    routing {
                        get("/probe/tx") {
                            val thread = Thread.currentThread().name
                            val nested = transaction { TransactionManager.current() === transaction { TransactionManager.current() } }
                            val first = transaction { exec("SELECT 1") { it.next() } }
                            delay(1)
                            val second = transaction { exec("SELECT 2") { it.next() } }
                            val leaked = TransactionManager.currentOrNull() != null
                            call.respondText("$thread|$nested|$first|$second|$leaked")
                        }
                    }
                }
                val parts = client.get("/probe/tx").bodyAsText().split('|')
                parts[0] shouldStartWith "DefaultDispatcher-worker-"
                parts.drop(1) shouldBe listOf("true", "true", "true", "false")
            }
        }

        test("an RPC body still sees the session cookie, the headers and attributes set by an earlier interceptor") {
            val member = fixtures.member(role = AccountRole.MEMBER)
            val raw = SessionStore.createSession(member).rawToken
            testApplication {
                application {
                    intercept(ApplicationCallPipeline.Setup) { call.attributes.put(ATTRIBUTE, "set-before") }
                    installRequestOffload()
                    pingRpc { call ->
                        val who = resolveCurrentMember(call).memberId
                        "who=$who header=${call.request.headers["X-Probe"]} attribute=${call.attributes[ATTRIBUTE]}"
                    }
                }
                val text =
                    client
                        .ping(
                            headers = listOf(HttpHeaders.Cookie to "$SESSION_COOKIE_NAME=$raw", "X-Probe" to "here"),
                        ).bodyAsText()
                text shouldContain "who=$member header=here attribute=set-before"
            }
        }

        test("the real module on real Netty keeps the security headers and still refuses a cross-site write") {
            withNetty(module = { module() }) { client, base ->
                val ok = client.ping(base = base, headers = listOf("Sec-Fetch-Site" to "same-origin"))
                ok.status shouldBe HttpStatusCode.OK
                ok.bodyAsText() shouldContain "pong"
                ok.headers["X-Content-Type-Options"] shouldBe "nosniff"
                val refused = client.ping(base = base, headers = listOf("Sec-Fetch-Site" to "cross-site"))
                refused.status shouldBe HttpStatusCode.Forbidden
                refused.headers["X-Content-Type-Options"] shouldBe "nosniff"
            }
        }

        // The sanitizer blanks a plain message only if the per-call holder saw the SQL error -- so this proves the holder crossed the switch.
        val provoke: suspend (ApplicationCall) -> String = {
            delay(1)
            runCatching { transaction { exec("SELECT * FROM no_such_table_v1_9_392") } }
            error("secret marker message")
        }
        val plain: suspend (ApplicationCall) -> String = { error("plain marker message") }

        test("the DbFailureContext of the error sanitizer reaches the offloaded body (test engine and real Netty)") {
            fun sanitized(body: suspend (ApplicationCall) -> String): Application.() -> Unit =
                {
                    installRpcErrorSanitizer()
                    installRequestOffload()
                    pingRpc(body)
                }
            testApplication {
                application(sanitized(provoke))
                client.ping().bodyAsText() shouldNotContain "secret marker"
            }
            testApplication {
                application(sanitized(plain))
                client.ping().bodyAsText() shouldContain "plain marker"
            }
            withNetty(module = sanitized(provoke)) { client, base ->
                client.ping(base = base).bodyAsText() shouldNotContain "secret marker"
            }
        }

        test("cancelling the call cancels the offloaded body at its next suspension point") {
            val entered = CompletableDeferred<Job>()
            val outcome = CompletableDeferred<String>()
            testApplication {
                var callJob: Job? = null
                application {
                    intercept(ApplicationCallPipeline.Setup) { callJob = coroutineContext[Job] }
                    installRequestOffload()
                    routing {
                        get("/probe/cancel") {
                            entered.complete(coroutineContext[Job]!!)
                            try {
                                delay(60.seconds)
                                outcome.complete("completed")
                            } catch (e: CancellationException) {
                                outcome.complete("cancelled")
                                throw e
                            }
                        }
                    }
                }
                startApplication()
                coroutineScope {
                    val request = async(Dispatchers.IO) { runCatching { client.get("/probe/cancel") } }
                    withContext(Dispatchers.Default) {
                        withTimeout(30.seconds) {
                            entered.await() shouldNotBe null
                            callJob!!.cancel()
                            outcome.await() shouldBe "cancelled"
                        }
                    }
                    request.cancel()
                }
            }
        }
    })
