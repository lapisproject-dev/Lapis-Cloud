package network.lapis.cloud.server.mail

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.ConnectException
import java.net.UnknownHostException
import java.nio.file.Files
import java.util.Base64
import java.util.Random

private const val KEY = "SG.leakcheck-KEY-123"
private const val RECIPIENT = "alice@leak.example"

private fun sender(replyTo: String? = null) =
    MailSenderIdentity(fromAddress = "noreply@lapis.example", fromDisplayName = "Lapis Test", replyTo = replyTo)

private fun config(
    region: SendGridRegion = SendGridRegion.GLOBAL,
    replyTo: String? = null,
    requestTimeoutMs: Long = 5_000,
) = SendGridConfig.create(
    apiKey = KEY,
    region = region,
    sender = sender(replyTo),
    connectTimeoutMs = 1_000,
    socketTimeoutMs = 5_000,
    baseRequestTimeoutMs = requestTimeoutMs,
)

private fun client(engine: MockEngine) =
    HttpClient(engine) {
        install(HttpTimeout)
        expectSuccess = false
        followRedirects = false
    }

private class Rig(
    cfg: SendGridConfig = config(),
    handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
) {
    val bodies = mutableListOf<ByteArray>()
    val engine =
        MockEngine { request ->
            bodies += request.body.toByteArray()
            handler(request)
        }
    val transport = SendGridMailTransport(config = cfg, httpClient = client(engine), ownsClient = true)
    val json: JsonObject get() = Json.parseToJsonElement(bodies.last().decodeToString()).jsonObject
}

private fun accepted(): suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData = { respond("", HttpStatusCode.Accepted) }

private fun status(code: Int): suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData =
    { respond("""{"errors":[{"message":"$KEY $RECIPIENT"}]}""", HttpStatusCode.fromValue(code), headersOf("X-Echo", "$KEY $RECIPIENT")) }

private fun failed(outcome: MailSendOutcome) = outcome as MailSendOutcome.Failed

class SendGridMailTransportTest :
    FunSpec({
        test("happy path: POST to the global endpoint with bearer key, plain before html, all tracking off, no attachments key") {
            val rig = Rig(handler = accepted())
            rig.transport.send(to = RECIPIENT, subject = "Hallo äöü", plainTextBody = "plain", htmlBody = "<p>html</p>") shouldBe
                MailSendOutcome.Sent
            val req = rig.engine.requestHistory.single()
            req.method shouldBe HttpMethod.Post
            req.url.toString() shouldBe "https://api.sendgrid.com/v3/mail/send"
            req.headers[HttpHeaders.Authorization] shouldBe "Bearer $KEY"
            val j = rig.json
            j["personalizations"]!!
                .jsonArray[0]
                .jsonObject["to"]!!
                .jsonArray[0]
                .jsonObject["email"]!!
                .jsonPrimitive.content shouldBe
                RECIPIENT
            j["subject"]!!.jsonPrimitive.content shouldBe "Hallo äöü"
            j["from"]!!.jsonObject["email"]!!.jsonPrimitive.content shouldBe "noreply@lapis.example"
            j["from"]!!.jsonObject["name"]!!.jsonPrimitive.content shouldBe "Lapis Test"
            val content = j["content"]!!.jsonArray.map { it.jsonObject }
            content.map { it["type"]!!.jsonPrimitive.content } shouldBe listOf("text/plain", "text/html")
            content.map { it["value"]!!.jsonPrimitive.content } shouldBe listOf("plain", "<p>html</p>")
            val t = j["tracking_settings"]!!.jsonObject
            t["click_tracking"]!!.jsonObject["enable"]!!.jsonPrimitive.boolean shouldBe false
            t["click_tracking"]!!.jsonObject["enable_text"]!!.jsonPrimitive.boolean shouldBe false
            t["open_tracking"]!!.jsonObject["enable"]!!.jsonPrimitive.boolean shouldBe false
            t["subscription_tracking"]!!.jsonObject["enable"]!!.jsonPrimitive.boolean shouldBe false
            t["ganalytics"]!!.jsonObject["enable"]!!.jsonPrimitive.boolean shouldBe false
            j.containsKey("attachments") shouldBe false
            j.containsKey("reply_to") shouldBe false
        }

        test("EU region uses the EU host") {
            val rig = Rig(cfg = config(region = SendGridRegion.EU), handler = accepted())
            rig.transport.send(to = RECIPIENT, subject = "s", plainTextBody = "p", htmlBody = "h") shouldBe MailSendOutcome.Sent
            rig.engine.requestHistory
                .single()
                .url.host shouldBe "api.eu.sendgrid.com"
        }

        test("reply-to is sent when configured") {
            val rig = Rig(cfg = config(replyTo = "board@lapis.example"), handler = accepted())
            rig.transport.send(to = RECIPIENT, subject = "s", plainTextBody = "p", htmlBody = "h")
            rig.json["reply_to"]!!
                .jsonObject["email"]!!
                .jsonPrimitive.content shouldBe "board@lapis.example"
        }

        test("an empty plain or html part is omitted; both empty is refused without a request") {
            val rig = Rig(handler = accepted())
            rig.transport.send(to = RECIPIENT, subject = "s", plainTextBody = "", htmlBody = "<p>only html</p>") shouldBe
                MailSendOutcome.Sent
            rig.json["content"]!!.jsonArray.size shouldBe 1
            rig.transport.send(to = RECIPIENT, subject = "s", plainTextBody = "only plain", htmlBody = "") shouldBe MailSendOutcome.Sent
            rig.json["content"]!!
                .jsonArray[0]
                .jsonObject["type"]!!
                .jsonPrimitive.content shouldBe "text/plain"
            val before = rig.engine.requestHistory.size
            failed(rig.transport.send(to = RECIPIENT, subject = "s", plainTextBody = "", htmlBody = "")).errorClass shouldBe "EMPTY_BODY"
            rig.engine.requestHistory.size shouldBe before
        }

        test("attachments are Base64-encoded from disk in order, also across a block boundary and with a non-ASCII name") {
            val dir = Files.createTempDirectory("sg-att")
            val big = ByteArray(SendGridMailBody.BLOCK_BYTES * 20 + 1).also { Random(7).nextBytes(it) }
            val a = dir.resolve("big.bin").toFile().also { it.writeBytes(big) }
            val small = "Grüße".toByteArray()
            val b = dir.resolve("small.txt").toFile().also { it.writeBytes(small) }
            try {
                val rig = Rig(handler = accepted())
                val out =
                    rig.transport.sendWithAttachments(
                        to = RECIPIENT,
                        subject = "s",
                        plainTextBody = "p",
                        htmlBody = "h",
                        attachments =
                            listOf(
                                MailAttachment(
                                    fileName = "große Datei.bin",
                                    contentType = "application/octet-stream",
                                    file = a,
                                    sizeBytes = big.size.toLong(),
                                ),
                                MailAttachment(
                                    fileName = "Übersicht.txt",
                                    contentType = "text/plain; charset=UTF-8",
                                    file = b,
                                    sizeBytes = small.size.toLong(),
                                ),
                            ),
                    )
                out shouldBe MailSendOutcome.Sent
                rig.engine.requestHistory
                    .single()
                    .body.contentLength shouldBe
                    rig.bodies
                        .single()
                        .size
                        .toLong()
                val atts = rig.json["attachments"]!!.jsonArray.map { it.jsonObject }
                atts.size shouldBe 2
                atts[0]["filename"]!!.jsonPrimitive.content shouldBe "große Datei.bin"
                atts[0]["type"]!!.jsonPrimitive.content shouldBe "application/octet-stream"
                atts[0]["disposition"]!!.jsonPrimitive.content shouldBe "attachment"
                Base64.getDecoder().decode(atts[0]["content"]!!.jsonPrimitive.content).contentEquals(big) shouldBe true
                atts[1]["filename"]!!.jsonPrimitive.content shouldBe "Übersicht.txt"
                Base64.getDecoder().decode(atts[1]["content"]!!.jsonPrimitive.content).contentEquals(small) shouldBe true
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("attachment limits and integrity are refused before any connection") {
            val dir = Files.createTempDirectory("sg-att2")
            val f = dir.resolve("a.txt").toFile().also { it.writeBytes(ByteArray(10)) }
            try {
                val rig = Rig(handler = accepted())

                suspend fun errorOf(atts: List<MailAttachment>) =
                    failed(
                        rig.transport.sendWithAttachments(
                            to = RECIPIENT,
                            subject = "s",
                            plainTextBody = "p",
                            htmlBody = "h",
                            attachments = atts,
                        ),
                    )

                val ok = MailAttachment(fileName = "a.txt", contentType = "text/plain", file = f, sizeBytes = 10)
                errorOf(List(SendGridMailTransport.MAX_ATTACHMENTS + 1) { ok }).errorClass shouldBe "ATTACHMENTS_TOO_MANY"
                errorOf(listOf(ok.copy(sizeBytes = 9))).errorClass shouldBe "ATTACHMENT_IO"
                errorOf(listOf(ok.copy(file = dir.resolve("missing").toFile()))).errorClass shouldBe "ATTACHMENT_IO"
                errorOf(listOf(ok.copy(fileName = "a\r\nBcc: x"))).errorClass shouldBe "ATTACHMENT_NAME"
                errorOf(listOf(ok.copy(sizeBytes = SendGridMailTransport.MAX_REQUEST_BYTES + 1))).errorClass shouldBe
                    "ATTACHMENTS_TOO_LARGE"
                rig.engine.requestHistory.size shouldBe 0
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("a bad recipient or subject is refused without a request") {
            val rig = Rig(handler = accepted())
            failed(
                rig.transport.send(to = "a@b.example\r\nBcc: x@y.example", subject = "s", plainTextBody = "p", htmlBody = "h"),
            ).errorClass shouldBe
                "INVALID_RECIPIENT"
            failed(rig.transport.send(to = RECIPIENT, subject = "s\nX: y", plainTextBody = "p", htmlBody = "h")).errorClass shouldBe
                "INVALID_RECIPIENT"
            failed(rig.transport.send(to = "not-an-address", subject = "s", plainTextBody = "p", htmlBody = "h")).errorClass shouldBe
                "INVALID_RECIPIENT"
            rig.engine.requestHistory.size shouldBe 0
        }

        test("429 is transient and throttled; 5xx transient; other 4xx permanent and NOT throttled") {
            val r429 = failed(Rig(handler = status(429)).transport.send(to = RECIPIENT, subject = "s", plainTextBody = "p", htmlBody = "h"))
            r429.kind shouldBe MailFailureKind.TRANSIENT
            r429.providerThrottled shouldBe true
            r429.errorClass shouldBe "HTTP_429"
            r429.deliveryUncertain shouldBe false
            r429.smtpReplyCode shouldBe null
            for (code in listOf(500, 502, 503)) {
                val r =
                    failed(Rig(handler = status(code)).transport.send(to = RECIPIENT, subject = "s", plainTextBody = "p", htmlBody = "h"))
                r.kind shouldBe MailFailureKind.TRANSIENT
                r.providerThrottled shouldBe false
                r.errorClass shouldBe "HTTP_5XX"
                r.smtpReplyCode shouldBe null
            }
            for (code in listOf(400, 401, 403, 404, 413)) {
                val r =
                    failed(Rig(handler = status(code)).transport.send(to = RECIPIENT, subject = "s", plainTextBody = "p", htmlBody = "h"))
                r.kind shouldBe MailFailureKind.PERMANENT
                r.providerThrottled shouldBe false
                r.errorClass shouldBe "HTTP_4XX"
                r.smtpReplyCode shouldBe null
            }
        }

        test("a redirect is never followed") {
            val rig =
                Rig(handler = {
                    respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://evil.example/"))
                })
            val r = failed(rig.transport.send(to = RECIPIENT, subject = "s", plainTextBody = "p", htmlBody = "h"))
            r.errorClass shouldBe "HTTP_3XX"
            r.kind shouldBe MailFailureKind.PERMANENT
            rig.engine.requestHistory.size shouldBe 1
        }

        test("a request timeout is transient and delivery-uncertain; connect problems are transient and certain") {
            val slow =
                Rig(cfg = config(requestTimeoutMs = 200), handler = {
                    delay(5_000)
                    respond("", HttpStatusCode.Accepted)
                })
            val t = failed(slow.transport.send(to = RECIPIENT, subject = "s", plainTextBody = "p", htmlBody = "h"))
            t.errorClass shouldBe "TIMEOUT"
            t.deliveryUncertain shouldBe true
            t.kind shouldBe MailFailureKind.TRANSIENT
            val throwers: List<() -> Throwable> =
                listOf(
                    { ConnectTimeoutException("x") },
                    { ConnectException("boom $KEY $RECIPIENT") },
                    { UnknownHostException("$KEY $RECIPIENT") },
                )
            for (make in throwers) {
                val c =
                    failed(
                        Rig(handler = { throw make() }).transport.send(to = RECIPIENT, subject = "s", plainTextBody = "p", htmlBody = "h"),
                    )
                c.errorClass shouldBe "CONNECT"
                c.deliveryUncertain shouldBe false
                c.kind shouldBe MailFailureKind.TRANSIENT
            }
        }

        test("an unknown failure is permanent") {
            val r =
                failed(
                    Rig(handler = {
                        throw IllegalStateException("weird")
                    }).transport.send(to = RECIPIENT, subject = "s", plainTextBody = "p", htmlBody = "h"),
                )
            r.errorClass shouldBe "UNKNOWN"
            r.kind shouldBe MailFailureKind.PERMANENT
        }

        test("an outer withTimeout still cancels: the cancellation is not swallowed") {
            val rig =
                Rig(cfg = config(requestTimeoutMs = 10_000), handler = {
                    delay(5_000)
                    respond("", HttpStatusCode.Accepted)
                })
            shouldThrow<TimeoutCancellationException> {
                withTimeout(150) { rig.transport.send(to = RECIPIENT, subject = "s", plainTextBody = "p", htmlBody = "h") }
            }
        }

        test("a huge error body does not matter") {
            val rig = Rig(handler = { respond(ByteArray(10_000_000), HttpStatusCode.InternalServerError) })
            failed(rig.transport.send(to = RECIPIENT, subject = "s", plainTextBody = "p", htmlBody = "h")).errorClass shouldBe "HTTP_5XX"
        }

        test(
            "no failure path leaks the key, the bearer header, the recipient, the subject or the text -- not in the outcome, not in any log",
        ) {
            val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
            val appender = ListAppender<ILoggingEvent>().also { it.start() }
            root.addAppender(appender)
            val oldLevel = root.level
            root.level = ch.qos.logback.classic.Level.TRACE
            try {
                val handlers: List<suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData> =
                    listOf(
                        status(400),
                        status(401),
                        status(429),
                        status(500),
                        { throw IOException("boom $KEY Bearer $KEY $RECIPIENT SUBJECT-MARKER BODY-MARKER") },
                        { throw ConnectException("$KEY $RECIPIENT") },
                        { throw javax.net.ssl.SSLException("$KEY $RECIPIENT") },
                    )
                for (h in handlers) {
                    val r =
                        failed(
                            Rig(
                                handler = h,
                            ).transport.send(
                                to = RECIPIENT,
                                subject = "SUBJECT-MARKER",
                                plainTextBody = "BODY-MARKER",
                                htmlBody = "<p>BODY-MARKER</p>",
                            ),
                        )
                    val shown = listOf(r.toString(), r.sanitizedErrorMessage, r.errorClass).joinToString("|")
                    for (secret in listOf(KEY, "Bearer", RECIPIENT, "alice", "SUBJECT-MARKER", "BODY-MARKER")) shown shouldNotContain secret
                }
            } finally {
                root.level = oldLevel
                root.detachAppender(appender)
            }
            val logged = appender.list.joinToString("\n") { it.formattedMessage + (it.throwableProxy?.message ?: "") }
            for (secret in listOf(KEY, "Bearer", RECIPIENT, "SUBJECT-MARKER", "BODY-MARKER")) logged shouldNotContain secret
        }

        test("close() closes an owned client and leaves a foreign one open") {
            val engineOwned = MockEngine { respond("", HttpStatusCode.Accepted) }
            val owned = client(engineOwned)
            SendGridMailTransport(config = config(), httpClient = owned, ownsClient = true).close()
            owned.coroutineContext[kotlinx.coroutines.Job]!!.isActive shouldBe false
            val engineForeign = MockEngine { respond("", HttpStatusCode.Accepted) }
            val foreign = client(engineForeign)
            SendGridMailTransport(config = config(), httpClient = foreign, ownsClient = false).close()
            foreign.coroutineContext[kotlinx.coroutines.Job]!!.isActive shouldBe true
            foreign.close()
        }

        test("the config's toString redacts the key") {
            config().toString() shouldNotContain KEY
        }
    })
