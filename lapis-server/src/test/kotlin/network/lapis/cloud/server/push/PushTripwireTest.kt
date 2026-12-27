package network.lapis.cloud.server.push

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.generated.PushDeviceTable
import network.lapis.cloud.server.routes.registerPushServiceWorkerRoute
import network.lapis.cloud.server.rpc.insertDirectMessage
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.slf4j.LoggerFactory
import java.io.File
import kotlin.reflect.full.primaryConstructor
import kotlin.uuid.Uuid

private fun projectDir(relative: String): File =
    listOf(File(relative), File("lapis-server/$relative")).first { it.isDirectory }.absoluteFile

/** V1.9.379 -- the architecture rules of push, read from the sources, plus "no content and no token leaves where it must not". */
class PushTripwireTest :
    FunSpec({
        val main = projectDir("src/main/kotlin/network/lapis/cloud/server")
        val sources by lazy {
            main
                .walkTopDown()
                .filter { it.extension == "kt" }
                .associate { it.relativeTo(main).invariantSeparatorsPath to it.readText() }
        }

        fun filesMatching(pattern: Regex) = sources.filter { pattern.containsMatchIn(it.value) }.keys

        test("push_device and push_outbox are written by PushDeviceStore only, push_enabled by PushEnabledSwitch only") {
            filesMatching(Regex("""Push(Device|Outbox)Table\s*\.\s*(insert|insertIgnore|update|upsert|deleteWhere|batchInsert)\b"""))
                .shouldHaveSize(1)
                .single() shouldBe "push/PushDeviceStore.kt"
            filesMatching(Regex("""it\[(OrganizationSettingsTable\.)?pushEnabled]\s*=""")).single() shouldBe "push/PushEnabledSwitch.kt"
        }

        test("transient results never count against a device") {
            val store = sources.getValue("push/PushDeviceStore.kt")
            val body =
                store
                    .substringAfter("fun finishTransientInTx(", missingDelimiterValue = "")
                    .substringBefore("fun finishPermanentInTx(", missingDelimiterValue = "")
                    .lines()
                    .filterNot { line -> line.trim().let { it.startsWith("*") || it.startsWith("/") } }
                    .joinToString("\n")
            body.contains("PushOutboxTable") shouldBe true
            listOf("countFailureInTx", "failureCount", "disabledAt", "PushDeviceTable").forEach { body shouldNotContain it }
        }

        test("every caller of insertDirectMessageRow also calls the push trigger") {
            val callers = sources.filterValues { it.contains("insertDirectMessageRow(") }
            callers.isNotEmpty() shouldBe true
            callers.filterValues { !it.contains("PushTrigger.onDirectMessageInTx(") }.keys.shouldBeEmpty()
        }

        test("every caller of GroupChatStore.insertText also calls the group push trigger, and only the service does") {
            val callers = sources.filterValues { it.contains("GroupChatStore.insertText(") }
            callers.isNotEmpty() shouldBe true
            callers.filterValues { !it.contains("PushTrigger.onGroupMessageInTx(") }.keys.shouldBeEmpty()
            filesMatching(Regex("""PushTrigger\.onGroupMessageInTx\(""")).single() shouldBe "rpc/GroupChatService.kt"
        }

        test("a group push event carries exactly the group and the sender, never a name or a text") {
            PushEvent.GroupMessage::class.primaryConstructor!!.parameters.map { it.name } shouldBe listOf("groupId", "senderId")
        }

        test("the after-commit hook does no database work and the senders never touch a transaction") {
            for (file in listOf("push/WebPushSender.kt", "push/FcmSender.kt", "push/PushHttpClient.kt", "push/PushTrigger.kt")) {
                val code =
                    sources
                        .getValue(file)
                        .lines()
                        .filterNot { line -> line.trim().let { it.startsWith("*") || it.startsWith("/") } }
                        .joinToString("\n")
                code shouldNotContain "transaction {"
            }
        }

        test(
            "the service worker is not a client resource and IPushService is registered third to last (IGroupChatService and INotificationSettingsService follow)",
        ) {
            val client =
                projectDir("src/main/kotlin")
                    .parentFile.parentFile.parentFile.parentFile
                    .resolve("lapis-client/src")
            client.isDirectory shouldBe true
            client
                .walkTopDown()
                .filter { it.name == "sw.js" }
                .toList()
                .shouldBeEmpty()
            val application = sources.getValue("Application.kt")
            Regex("""registerService\((I\w+)::class\)""")
                .findAll(application)
                .toList()
                // V1.9.400: ICashAuditService and IDonationReceiptService follow.
                .let { it[it.size - 5] }
                .groupValues[1] shouldBe "IPushService"
        }

        test("the worker has exactly the push and notificationclick listeners and no cache or fetch") {
            val worker = projectDir("src/main/resources/push").resolve("sw.js").readText()
            Regex("""addEventListener\('(\w+)'""").findAll(worker).map { it.groupValues[1] }.toList() shouldBe
                listOf("push", "notificationclick")
            listOf("fetch(", "caches", "importScripts", "skipWaiting", "event.data").forEach { worker shouldNotContain it }
        }

        test("/app/sw.js is served with strict headers when configured and is a 404 otherwise") {
            testApplication {
                application { routing { registerPushServiceWorkerRoute(enabled = true) } }
                val response = client.get("/app/sw.js?t=x")
                response.status shouldBe HttpStatusCode.OK
                response.headers[HttpHeaders.ContentType]!!.lowercase() shouldBe "text/javascript; charset=utf-8"
                response.headers[HttpHeaders.CacheControl] shouldBe "no-cache"
                response.headers["X-Content-Type-Options"] shouldBe "nosniff"
                response.headers["Content-Security-Policy"] shouldBe "default-src 'none'"
                response.headers["Service-Worker-Allowed"] shouldBe null
                response.bodyAsText().contains("showNotification") shouldBe true
            }
            testApplication {
                application { routing { registerPushServiceWorkerRoute(enabled = false) } }
                client.get("/app/sw.js").status shouldBe HttpStatusCode.NotFound
            }
        }

        test("no message content reaches the push service and no token or endpoint reaches the log") {
            DatabaseConfig.connect()
            val fx = PushFixture()
            val vapid = TestVapid()
            val http = FakePushHttp()
            val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            val previous = root.level
            val marker = "Geheimtext-${Uuid.random()}"
            val secretPath = "secret-token-${Uuid.random()}"
            try {
                root.addAppender(appender)
                root.level = Level.DEBUG
                fx.setPushEnabled(true)
                val a = fx.member()
                val b = fx.member()
                val device = fx.device(memberId = b, endpoint = testEndpoint(secretPath))
                val broken = fx.device(memberId = b, endpoint = testEndpoint("$secretPath-broken"))
                // an unreadable sealed value takes the SecretBoxException path
                transaction { PushDeviceTable.update({ PushDeviceTable.id eq broken }) { it[tokenSealed] = "v1:AAAA:BBBB" } }
                val poller =
                    PushOutboxPoller(
                        secretBox = fx.box,
                        webPush =
                            WebPushSender(
                                vapid = vapid.keys,
                                subject = "mailto:admin@example.org",
                                http = http,
                                networkCheck = ALLOWING_NETWORK_CHECK,
                            ),
                        fcm = null,
                    )
                val events = mutableListOf<PushEvent>()
                PushTrigger.sink = PushTriggerSink { events += it }
                transaction { insertDirectMessage(senderId = a, recipientId = b, body = marker) }
                PushTrigger.sink = null
                http.failure = java.io.IOException("cannot reach ${testEndpoint(secretPath)}")
                poller.persist(events)
                poller.tick()
                val request = http.requests.single()
                request.body.size shouldBe 0
                (request.headers.toString() + request.url).let { wire ->
                    wire shouldNotContain marker
                    wire shouldNotContain b.toString()
                    wire shouldNotContain a.toString()
                }
                val log =
                    appender.list.toList().filter { it.loggerName.startsWith("network.lapis.cloud.server.push") }.joinToString("\n") {
                        it.formattedMessage + " " + (it.throwableProxy?.message ?: "")
                    }
                log.contains(device.toString()) shouldBe true
                listOf(secretPath, "fcm.googleapis.com", b.toString(), a.toString(), marker).forEach { log shouldNotContain it }
                // the whole application log, SQL tracing aside, never names the endpoint
                appender.list
                    .toList()
                    .filter { !it.loggerName.startsWith("Exposed") }
                    .forEach { it.formattedMessage shouldNotContain secretPath }
            } finally {
                root.level = previous
                root.detachAppender(appender)
                fx.cleanUp()
            }
        }
    })
