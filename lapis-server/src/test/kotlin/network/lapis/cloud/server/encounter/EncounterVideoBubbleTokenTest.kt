package network.lapis.cloud.server.encounter

import com.nimbusds.jwt.SignedJWT
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import network.lapis.cloud.server.conference.HttpLiveKitEgressClient
import network.lapis.cloud.server.conference.LiveKitAccessToken
import network.lapis.cloud.server.conference.tableParticipantPermission
import network.lapis.cloud.shared.domain.ConferenceStreamLatencyMode
import network.lapis.cloud.shared.domain.ConferenceStreamLayout
import kotlin.time.Duration.Companion.seconds

/** V1.9.365 -- the camera in the table token, the permission builder and the egress guard (table and proximity rooms can never be recorded). */
class EncounterVideoBubbleTokenTest :
    FunSpec({
        val secret = "test-livekit-secret-at-least-32-bytes-long!!"

        fun grant(
            canPublish: Boolean,
            cameraAllowed: Boolean,
        ): Map<String, Any?> {
            val jwt =
                LiveKitAccessToken
                    .mintTableParticipantToken(
                        apiKey = "k",
                        apiSecret = secret,
                        roomName = "lc-et-x",
                        identity = "i",
                        displayName = "AB",
                        ttl = 30.seconds,
                        canPublish = canPublish,
                        cameraAllowed = cameraAllowed,
                    ).jwt
            return SignedJWT.parse(jwt).jwtClaimsSet.getJSONObjectClaim("video")
        }

        test("the table token carries the camera only when it is allowed AND the person may publish") {
            (grant(canPublish = true, cameraAllowed = true)["canPublishSources"] as List<*>) shouldBe listOf("microphone", "camera")
            (grant(canPublish = true, cameraAllowed = false)["canPublishSources"] as List<*>) shouldBe listOf("microphone")
            (grant(canPublish = false, cameraAllowed = true)["canPublishSources"] as List<*>) shouldBe listOf("microphone")
        }

        test("a camera token still never grants data, screen share, hidden, recorder or metadata updates") {
            val g = grant(canPublish = true, cameraAllowed = true)
            g["canPublishData"] shouldBe false
            g["canUpdateOwnMetadata"] shouldBe false
            (g["canPublishSources"] as List<*>).contains("screen_share") shouldBe false
            listOf("hidden", "recorder", "roomAdmin", "roomCreate", "roomRecord").forEach { g.containsKey(it) shouldBe false }
        }

        test("the permission builder lists the microphone, the camera only when allowed, never data or screen") {
            tableParticipantPermission(canPublish = true, cameraAllowed = true).canPublishSources shouldBe listOf("MICROPHONE", "CAMERA")
            tableParticipantPermission(canPublish = true, cameraAllowed = false).canPublishSources shouldBe listOf("MICROPHONE")
            tableParticipantPermission(canPublish = false, cameraAllowed = true).canPublishSources shouldBe listOf("MICROPHONE")
            tableParticipantPermission(canPublish = true, cameraAllowed = true).canPublishData shouldBe false
        }

        test("the egress token is refused for a table room and a proximity room, and granted for an ordinary room") {
            shouldThrow<IllegalStateException> { LiveKitAccessToken.mintEgressToken(apiKey = "k", apiSecret = secret, room = "lc-et-abc") }
            shouldThrow<IllegalStateException> {
                LiveKitAccessToken.mintEgressToken(
                    apiKey = "k",
                    apiSecret = secret,
                    room = "enc-prox-abc",
                )
            }
            LiveKitAccessToken.mintEgressToken(apiKey = "k", apiSecret = secret, room = "lc-plenum").isNotEmpty() shouldBe true
        }

        test("every egress call on a private encounter room fails before any HTTP request") {
            var requests = 0
            val client =
                HttpClient(
                    MockEngine {
                        requests++
                        respond("{}", HttpStatusCode.OK)
                    },
                )
            val egress =
                HttpLiveKitEgressClient(apiUrl = "https://livekit.example.test", apiKey = "k", apiSecret = secret, httpClient = client)
            runBlocking {
                listOf("lc-et-abc", "enc-prox-abc").forEach { room ->
                    val failures =
                        listOf<suspend () -> Unit>(
                            { egress.startTrackEgress(roomName = room, trackId = "TR_1", outputFilepathWithoutExtension = "/x/y") },
                            { egress.stopEgress(roomName = room, egressId = "EG_1") },
                            { egress.listEgress(roomName = room) },
                            {
                                egress.startRoomCompositeEgress(
                                    roomName = room,
                                    layout = ConferenceStreamLayout.GRID,
                                    latencyMode = ConferenceStreamLatencyMode.STANDARD,
                                    rtmpUrls = listOf("rtmp://example.test/live"),
                                )
                            },
                            {
                                egress.startParticipantEgress(
                                    roomName = room,
                                    identity = "i",
                                    latencyMode = ConferenceStreamLatencyMode.STANDARD,
                                    rtmpUrls = listOf("rtmp://example.test/live"),
                                )
                            },
                            { egress.updateStream(roomName = room, egressId = "EG_1", addUrls = emptyList(), removeUrls = emptyList()) },
                            { egress.startParticipantFileEgress(roomName = room, identity = "i", outputFilepath = "/x/y.mp4") },
                        )
                    failures.forEach { call ->
                        val e = shouldThrow<IllegalStateException> { call() }
                        e.message!! shouldNotContain room
                    }
                }
            }
            requests shouldBe 0
        }
    })
