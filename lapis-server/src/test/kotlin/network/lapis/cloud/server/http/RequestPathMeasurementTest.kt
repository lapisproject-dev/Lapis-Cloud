package network.lapis.cloud.server.http

import dev.kilua.rpc.applyRoutes
import dev.kilua.rpc.getAllServiceManagers
import dev.kilua.rpc.initRpc
import io.github.oshai.kotlinlogging.KotlinLogging
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.application.call
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.shared.rpc.IPingService
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

private val logger = KotlinLogging.logger {}

private const val WAIT_SECONDS = 60L

/** Counts what happens inside the probe handlers. One instance per started server. */
private class Probe {
    val latch = CountDownLatch(1)
    val threads: MutableSet<String> =
        java.util.concurrent.ConcurrentHashMap
            .newKeySet()
    private val inHandler = AtomicInteger()
    private val inTransaction = AtomicInteger()
    val maxInHandler = AtomicInteger()
    val maxInTransaction = AtomicInteger()
    val entered = CountDownLatch(1)
    val cancellation = CompletableFuture<String>()

    /** The blocking body of a typical handler: a database transaction that holds its thread. */
    fun block() {
        threads += Thread.currentThread().name
        maxInHandler.accumulateAndGet(inHandler.incrementAndGet(), ::maxOf)
        try {
            transaction {
                exec("SELECT 1")
                maxInTransaction.accumulateAndGet(inTransaction.incrementAndGet(), ::maxOf)
                entered.countDown()
                try {
                    check(latch.await(WAIT_SECONDS, TimeUnit.SECONDS)) { "probe latch never released" }
                } finally {
                    inTransaction.decrementAndGet()
                }
            }
        } finally {
            inHandler.decrementAndGet()
        }
    }

    fun current(): Int = inHandler.get()
}

private class ProbePingService(
    private val probe: Probe,
) : IPingService {
    override suspend fun ping(message: String?): String {
        probe.block()
        return "pong"
    }
}

/**
 * Starts the REAL Netty engine of the server (not `TestApplicationEngine`, which has no call group) with a probe module, and runs [body]
 * with its base URL. `offload = false` is the server as it was before V1.9.392.
 */
private fun <T> withServer(
    offload: Boolean,
    callGroupSize: Int?,
    body: suspend (probe: Probe, port: Int) -> T,
): T {
    val probe = Probe()
    val server =
        lapisEmbeddedServer(
            port = 0,
            host = "127.0.0.1",
            extraConfig = { if (callGroupSize != null) this.callGroupSize = callGroupSize },
        ) {
            if (offload) installRequestOffload()
            initRpc { registerService(IPingService::class) { ProbePingService(probe) } }
            routing {
                getAllServiceManagers().forEach { applyRoutes(it) }
                get("/probe/block") {
                    probe.block()
                    call.respondText("ok")
                }
                get("/probe/fast") {
                    probe.threads += "fast:" + Thread.currentThread().name
                    call.respondText("fast")
                }
                get("/probe/delay") {
                    probe.entered.countDown()
                    try {
                        delay(8.seconds)
                        probe.cancellation.complete("completed")
                        call.respondText("ok")
                    } catch (e: CancellationException) {
                        probe.cancellation.complete("cancelled")
                        throw e
                    }
                }
                get("/probe/sleep") {
                    probe.entered.countDown()
                    try {
                        Thread.sleep(2000)
                        coroutineContext.ensureActive()
                        probe.cancellation.complete("completed")
                        call.respondText("ok")
                    } catch (e: CancellationException) {
                        probe.cancellation.complete("cancelled")
                        throw e
                    }
                }
            }
        }
    server.start(wait = false)
    return try {
        runBlocking {
            body(
                probe,
                server.engine
                    .resolvedConnectors()
                    .first()
                    .port,
            )
        }
    } finally {
        probe.latch.countDown()
        server.stop(gracePeriodMillis = 0, timeoutMillis = 2_000)
    }
}

/** One client per request: every request has its own connection (Ktor pins a connection to a call thread). */
private suspend fun <T> withClient(body: suspend (HttpClient) -> T): T {
    val client = HttpClient(CIO) { engine { requestTimeout = 0 } }
    return try {
        body(client)
    } finally {
        client.close()
    }
}

private suspend fun blockingPlain(port: Int): String = withClient { it.get("http://127.0.0.1:$port/probe/block").bodyAsText() }

/** The Kilua route of `IPingService.ping` (service name + position of the method; the same pattern other tests use). */
private const val PING_ROUTE = "/rpc/routePingServiceManager0"

private suspend fun blockingRpc(port: Int): String =
    withClient { client ->
        client
            .post("http://127.0.0.1:$port$PING_ROUTE") {
                contentType(ContentType.Application.Json)
                setBody("""{"id":1,"method":"$PING_ROUTE","params":["null"],"jsonrpc":"2.0"}""")
            }.bodyAsText()
    }

/** Waits until the number of requests inside a handler stops growing (at least one, then 500 ms of quiet; at most 10 s). */
private suspend fun awaitPlateau(probe: Probe) {
    val deadline = System.nanoTime() + 10_000_000_000L
    var last = -1
    var quietSince = System.nanoTime()
    while (System.nanoTime() < deadline) {
        val now = probe.current()
        if (now != last) {
            last = now
            quietSince = System.nanoTime()
        } else if (now > 0 && System.nanoTime() - quietSince > 500_000_000L) {
            return
        }
        delay(20)
    }
}

private data class Concurrency(
    val inHandler: Int,
    val inTransaction: Int,
    val threads: Set<String>,
)

private fun measureConcurrency(
    offload: Boolean,
    callGroupSize: Int?,
    requests: Int,
): Concurrency =
    withServer(offload = offload, callGroupSize = callGroupSize) { probe, port ->
        coroutineScope {
            val calls: List<Deferred<String>> =
                (1..requests).map { async(Dispatchers.IO) { if (it % 2 == 0) blockingRpc(port) else blockingPlain(port) } }
            awaitPlateau(probe)
            val result =
                Concurrency(
                    inHandler = probe.maxInHandler.get(),
                    inTransaction = probe.maxInTransaction.get(),
                    threads = probe.threads.toSet(),
                )
            probe.latch.countDown()
            // Nobody fails: the ones that waited for a thread or for a Hikari connection are served afterwards.
            withTimeout(WAIT_SECONDS.seconds) {
                for (call in calls) {
                    val body = call.await()
                    check("ok" == body || "pong" in body) { body }
                }
            }
            result
        }
    }

/** Aborts the request on the socket level (like a browser tab that is closed) while the handler is busy, and reports what it saw. */
private fun measureCancellation(
    offload: Boolean,
    path: String,
): String =
    withServer(offload = offload, callGroupSize = null) { probe, port ->
        val socket = Socket("127.0.0.1", port)
        socket.getOutputStream().apply {
            write("GET $path HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
            flush()
        }
        check(probe.entered.await(WAIT_SECONDS, TimeUnit.SECONDS)) { "handler never entered" }
        socket.setSoLinger(true, 0)
        socket.close()
        withContext(Dispatchers.IO) { probe.cancellation.get(WAIT_SECONDS, TimeUnit.SECONDS) }
    }

/**
 * V1.9.392 -- the measurement behind `docs/architecture/request-path.adoc`: on which thread a request body runs, how many run at once, and
 * whether a blocked request stalls an unrelated one. Every mode runs twice: without the offload (the server before V1.9.392) and with it.
 * Real Netty, latches instead of timing assertions.
 */
class RequestPathMeasurementTest :
    FunSpec({
        lateinit var cores: Number
        var poolSize = 0
        var parallelism = 0

        beforeSpec {
            DatabaseConfig.connect()
            cores = Runtime.getRuntime().availableProcessors()
            poolSize = DatabaseConfig.poolSize()
            parallelism = RequestOffload.parallelismFor(poolSize)
        }

        test("M1: without the offload a body runs on the call group, with it on the bounded IO dispatcher (RPC and plain route)") {
            for (offload in listOf(false, true)) {
                for ((name, call) in listOf("rpc" to ::blockingRpc, "plain" to ::blockingPlain)) {
                    withServer(offload = offload, callGroupSize = null) { probe, port ->
                        probe.latch.countDown()
                        val body = call(port)
                        if (name == "rpc") body shouldContain "pong" else body shouldBe "ok"
                        val thread = probe.threads.single()
                        logger.info { "M1 offload=$offload path=$name thread=$thread" }
                        thread shouldStartWith if (offload) "DefaultDispatcher-worker-" else "eventLoopGroupProxy-"
                    }
                }
            }
        }

        test("M2: without the offload the call group bounds the concurrency, with it the dispatcher and the pool do") {
            for (callGroup in listOf<Int?>(2, null)) {
                val n = callGroup ?: cores.toInt()
                val k = 3 * n
                val before = measureConcurrency(offload = false, callGroupSize = callGroup, requests = k)
                val after = measureConcurrency(offload = true, callGroupSize = callGroup, requests = k)
                logger.info {
                    "M2 cores=$cores callGroupSize=$n requests=$k pool=$poolSize parallelism=$parallelism " +
                        "without: inHandler=${before.inHandler} inTx=${before.inTransaction}; " +
                        "with: inHandler=${after.inHandler} inTx=${after.inTransaction}"
                }
                before.inHandler shouldBe minOf(n, k)
                after.inHandler shouldBe minOf(k, parallelism)
                after.inTransaction shouldBe minOf(k, poolSize)
            }
        }

        test("M3: a blocked request stalls a fast one on another connection without the offload, not with it") {
            for (offload in listOf(false, true)) {
                withServer(offload = offload, callGroupSize = 1) { probe, port ->
                    coroutineScope {
                        val blocked = async(Dispatchers.IO) { blockingPlain(port) }
                        check(withContext(Dispatchers.IO) { probe.entered.await(WAIT_SECONDS, TimeUnit.SECONDS) })
                        val started = System.nanoTime()
                        val fast = async(Dispatchers.IO) { withClient { it.get("http://127.0.0.1:$port/probe/fast").bodyAsText() } }
                        if (offload) {
                            // Served while the other request is still blocked.
                            withTimeout(WAIT_SECONDS.seconds) { fast.await() } shouldBe "fast"
                            blocked.isCompleted shouldBe false
                        } else {
                            delay(2.seconds)
                            fast.isCompleted shouldBe false
                        }
                        val millis = (System.nanoTime() - started) / 1_000_000
                        val outcome = if (offload) "answered, the other one still blocked," else "still waiting"
                        logger.info { "M3 offload=$offload callGroupSize=1: fast request $outcome after $millis ms" }
                        probe.latch.countDown()
                        withTimeout(WAIT_SECONDS.seconds) {
                            fast.await() shouldBe "fast"
                            blocked.await() shouldBe "ok"
                        }
                    }
                }
            }
        }

        test("M4: more requests than connections wait for Hikari and all succeed") {
            val requests = poolSize + 5
            val result = measureConcurrency(offload = true, callGroupSize = null, requests = requests)
            logger.info { "M4 requests=$requests pool=$poolSize inHandler=${result.inHandler} inTx=${result.inTransaction}" }
            result.inTransaction shouldBe poolSize
            result.inHandler shouldBe minOf(requests, parallelism)
        }

        test("M5: a client that disconnects is seen the same way with and without the offload") {
            for (path in listOf("/probe/delay", "/probe/sleep")) {
                val before = measureCancellation(offload = false, path = path)
                val after = measureCancellation(offload = true, path = path)
                logger.info { "M5 $path: without offload handler=$before, with offload handler=$after" }
                after shouldBe before
            }
        }
    })
