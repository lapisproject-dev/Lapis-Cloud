package network.lapis.cloud.server.push

import com.nimbusds.jose.crypto.ECDSAVerifier
import com.nimbusds.jose.crypto.RSASSAVerifier
import com.nimbusds.jwt.SignedJWT
import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import network.lapis.cloud.server.federation.SafeFederationTarget
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

class WebPushSenderTest :
    FunSpec({
        val vapid = TestVapid()
        val http = FakePushHttp()
        var now = Instant.parse("2026-12-20T12:00:00Z")

        fun sender(check: PushNetworkCheck = ALLOWING_NETWORK_CHECK) =
            WebPushSender(
                vapid = vapid.keys,
                subject = "mailto:admin@example.org",
                http = http,
                networkCheck = check,
                clock = { now },
            )

        beforeTest {
            http.requests.clear()
            http.status = 201
        }

        test("an empty POST with VAPID authorization, TTL and urgency") {
            val endpoint = testEndpoint("abc")
            sender().send(endpoint = endpoint) shouldBe PushOutcome.SUCCESS
            val request = http.requests.single()
            request.url shouldBe endpoint
            request.body.size shouldBe 0
            request.contentType shouldBe null
            request.headers["TTL"] shouldBe "86400"
            request.headers["Urgency"] shouldBe "normal"
            val authorization = request.headers.getValue("Authorization")
            val match = Regex("^vapid t=([^,]+), k=(.+)$").find(authorization)!!
            match.groupValues[2] shouldBe vapid.publicB64
            val jwt = SignedJWT.parse(match.groupValues[1])
            jwt.header.algorithm.name shouldBe "ES256"
            jwt.verify(ECDSAVerifier(vapid.publicKey)) shouldBe true
            jwt.jwtClaimsSet.audience shouldBe listOf("https://fcm.googleapis.com")
            jwt.jwtClaimsSet.subject shouldBe "mailto:admin@example.org"
            jwt.jwtClaimsSet.expirationTime.toInstant() shouldBe now.plusSeconds(12 * 3600)
        }

        test("the token is cached per audience until one hour before it expires") {
            val sender = sender()
            val start = now
            val first = sender.vapidJwt("https://fcm.googleapis.com")
            sender.vapidJwt("https://web.push.apple.com") shouldNotBe first
            now = start.plusSeconds(10 * 3600)
            sender.vapidJwt("https://fcm.googleapis.com") shouldBe first
            now = start.plusSeconds(11 * 3600 + 1)
            sender.vapidJwt("https://fcm.googleapis.com") shouldNotBe first
            now = start
        }

        test("the status decides the outcome; only a device-specific rejection is permanent") {
            mapOf(
                201 to PushOutcome.SUCCESS,
                202 to PushOutcome.SUCCESS,
                404 to PushOutcome.GONE,
                410 to PushOutcome.GONE,
                400 to PushOutcome.PERMANENT,
                200 to PushOutcome.TRANSIENT,
                204 to PushOutcome.TRANSIENT,
                301 to PushOutcome.TRANSIENT,
                307 to PushOutcome.TRANSIENT,
                401 to PushOutcome.TRANSIENT,
                403 to PushOutcome.TRANSIENT,
                408 to PushOutcome.TRANSIENT,
                413 to PushOutcome.TRANSIENT,
                418 to PushOutcome.TRANSIENT,
                429 to PushOutcome.TRANSIENT,
                500 to PushOutcome.TRANSIENT,
                503 to PushOutcome.TRANSIENT,
            ).forEach { (status, outcome) ->
                http.status = status
                withClue(status) { sender().send(endpoint = testEndpoint()) shouldBe outcome }
            }
        }

        test("401 and 403 drop the cached VAPID token") {
            fun token(index: Int) =
                http.requests[index]
                    .headers
                    .getValue("Authorization")
                    .substringAfter("t=")
                    .substringBefore(",")

            for (refusal in listOf(401, 403)) {
                http.requests.clear()
                val sender = sender()
                http.status = 201
                sender.send(endpoint = testEndpoint())
                sender.send(endpoint = testEndpoint())
                token(1) shouldBe token(0)
                http.status = refusal
                sender.send(endpoint = testEndpoint())
                http.status = 201
                sender.send(endpoint = testEndpoint())
                // ES256 signatures are randomized: a different value means a new signature
                withClue(refusal) { token(3) shouldNotBe token(2) }
            }
        }

        test("a stored endpoint outside the allowlist is never contacted; one with no public address is retried, not dropped") {
            sender().send(endpoint = "https://evil.example/x") shouldBe PushOutcome.PERMANENT
            sender().send(endpoint = "http://fcm.googleapis.com/x") shouldBe PushOutcome.PERMANENT
            sender(check = { null }).send(endpoint = testEndpoint()) shouldBe PushOutcome.TRANSIENT
            http.requests.shouldBeEmpty()
        }

        test("the real network check refuses inward addresses of an allowlisted host") {
            for (address in listOf("127.0.0.1", "10.1.2.3", "192.168.1.1", "169.254.169.254", "0.0.0.0", "::1", "fd00::1")) {
                val check =
                    network.lapis.cloud.server.webhook.checkWebhookUrl(
                        raw = testEndpoint(),
                        allowInsecureHttp = false,
                        resolve = { arrayOf(InetAddress.getByName(address)) },
                    )
                withClue(address) { (check is network.lapis.cloud.server.webhook.WebhookUrlCheck.Rejected) shouldBe true }
            }
        }

        test("the live client does not follow a redirect") {
            val hits = AtomicInteger()
            val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
            server.createContext("/") { exchange ->
                hits.incrementAndGet()
                exchange.responseHeaders.add("Location", "http://127.0.0.1:${server.address.port}/elsewhere")
                exchange.sendResponseHeaders(307, -1)
                exchange.close()
            }
            server.start()
            try {
                val response =
                    KtorPushHttp().post(
                        target = SafeFederationTarget(originalHost = "127.0.0.1", pinnedAddress = InetAddress.getByName("127.0.0.1")),
                        url = "http://127.0.0.1:${server.address.port}/push",
                        headers = emptyMap(),
                        contentType = null,
                        body = ByteArray(0),
                    )
                response.status shouldBe 307
                hits.get() shouldBe 1
            } finally {
                server.stop(0)
            }
        }
    })

class FcmSenderTest :
    FunSpec({
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val account =
            FcmServiceAccount(
                projectId = "lapis-test-project",
                clientEmail = "push@lapis.example",
                privateKey = pair.private as RSAPrivateKey,
            )

        class GoogleFake : PushHttp {
            val delegate = FakePushHttp()
            var sendStatus = 200
            var sendBody = "{}"
            var tokenStatus = 200

            override suspend fun post(
                target: SafeFederationTarget,
                url: String,
                headers: Map<String, String>,
                contentType: String?,
                body: ByteArray,
            ): PushHttpResponse {
                delegate.post(target = target, url = url, headers = headers, contentType = contentType, body = body)
                return if (url == FcmSender.TOKEN_URL) {
                    PushHttpResponse(status = tokenStatus, body = """{"access_token":"ya29.test-access","expires_in":3600}""")
                } else {
                    PushHttpResponse(status = sendStatus, body = sendBody)
                }
            }

            val tokenRequests get() = delegate.requests.filter { it.url == FcmSender.TOKEN_URL }
            val sends get() = delegate.requests.filter { it.url != FcmSender.TOKEN_URL }
        }

        fun sender(
            google: GoogleFake,
            clock: () -> Instant = { Instant.parse("2026-12-20T12:00:00Z") },
        ) = FcmSender(account = account, http = google, networkCheck = ALLOWING_NETWORK_CHECK, clock = clock)

        test("constant URLs, a signed assertion, a data-only message and a cached access token") {
            val google = GoogleFake()
            var now = Instant.parse("2026-12-20T12:00:00Z")
            val sender = sender(google) { now }
            sender.send(token = "device-token-1") shouldBe PushOutcome.SUCCESS
            sender.send(token = "device-token-2") shouldBe PushOutcome.SUCCESS
            google.tokenRequests shouldHaveSize 1
            val form =
                google.tokenRequests
                    .single()
                    .body
                    .decodeToString()
            val assertion = URLDecoder.decode(form.substringAfter("&assertion="), Charsets.UTF_8)
            val jwt = SignedJWT.parse(assertion)
            jwt.verify(RSASSAVerifier(pair.public as RSAPublicKey)) shouldBe true
            jwt.jwtClaimsSet.getStringClaim("scope") shouldBe FcmSender.SCOPE
            jwt.jwtClaimsSet.audience shouldBe listOf(FcmSender.TOKEN_URL)
            val send = google.sends.first()
            send.url shouldBe "https://fcm.googleapis.com/v1/projects/lapis-test-project/messages:send"
            send.headers["Authorization"] shouldBe "Bearer ya29.test-access"
            Json.parseToJsonElement(send.body.decodeToString()).jsonObject shouldBe
                Json
                    .parseToJsonElement(
                        """{"message":{"token":"device-token-1","data":{"t":"new_message"},""" +
                            """"android":{"priority":"HIGH","ttl":"86400s","collapse_key":"lapis-msg"}}}""",
                    ).jsonObject
            now = now.plusSeconds(3600 - 200)
            sender.send(token = "device-token-3")
            google.tokenRequests shouldHaveSize 2
        }

        test("the answer decides the outcome; 401 drops the cached token") {
            val google = GoogleFake()
            val sender = sender(google)

            suspend fun outcome(
                status: Int,
                body: String = "{}",
            ): PushOutcome {
                google.sendStatus = status
                google.sendBody = body
                return sender.send(token = "t")
            }

            fun error(code: String) = """{"error":{"details":[{"errorCode":"$code"}]}}"""

            outcome(404, error("UNREGISTERED")) shouldBe PushOutcome.GONE
            outcome(400, error("UNREGISTERED")) shouldBe PushOutcome.GONE
            // a wrong project id also answers 404: must never delete devices
            outcome(404, "") shouldBe PushOutcome.TRANSIENT
            outcome(404, error("NOT_FOUND")) shouldBe PushOutcome.TRANSIENT
            outcome(400) shouldBe PushOutcome.PERMANENT
            outcome(400, error("INVALID_ARGUMENT")) shouldBe PushOutcome.PERMANENT
            outcome(403, error("SENDER_ID_MISMATCH")) shouldBe PushOutcome.PERMANENT
            outcome(403, "not json") shouldBe PushOutcome.TRANSIENT
            outcome(403, error("PERMISSION_DENIED")) shouldBe PushOutcome.TRANSIENT
            outcome(418) shouldBe PushOutcome.TRANSIENT
            outcome(429) shouldBe PushOutcome.TRANSIENT
            outcome(500) shouldBe PushOutcome.TRANSIENT
            outcome(503) shouldBe PushOutcome.TRANSIENT
            google.tokenRequests shouldHaveSize 1
            outcome(401) shouldBe PushOutcome.TRANSIENT
            outcome(200) shouldBe PushOutcome.SUCCESS
            google.tokenRequests shouldHaveSize 2
            outcome(401, error("THIRD_PARTY_AUTH_ERROR")) shouldBe PushOutcome.TRANSIENT
        }

        test("the error code is the first errorCode of the details, or null") {
            val sender = sender(GoogleFake())
            sender.fcmErrorCode("not json") shouldBe null
            sender.fcmErrorCode("{}") shouldBe null
            sender.fcmErrorCode("""{"error":{"code":404}}""") shouldBe null
            sender.fcmErrorCode("""{"error":{"details":[{"errorCode":null}]}}""") shouldBe null
            sender.fcmErrorCode(
                """{"error":{"details":[{"@type":"other"},{"errorCode":"SENDER_ID_MISMATCH"},{"errorCode":"UNREGISTERED"}]}}""",
            ) shouldBe "SENDER_ID_MISMATCH"
        }

        test("a failing token exchange is transient and sends nothing") {
            val google = GoogleFake().apply { tokenStatus = 400 }
            sender(google).send(token = "t") shouldBe PushOutcome.TRANSIENT
            google.sends.shouldBeEmpty()
        }
    })
