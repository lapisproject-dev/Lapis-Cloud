package network.lapis.cloud.server.conference

import com.nimbusds.jwt.SignedJWT
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.content.TextContent
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.io.IOException

private const val API_KEY = "devkey"
private const val API_SECRET = "lapis-dev-livekit-secret-32bytes-min!!"
private const val API_URL = "http://localhost:7880"
private const val ROOM_NAME = "lc-11111111-1111-1111-1111-111111111111"

/** Real, verified sample from a live LiveKit v1.13.5 instance -- see LiveKitRoomInfo/HttpLiveKitAdminClient KDoc. */
private val ROOM_INFO_JSON =
    """
    {"sid":"RM_ZDQHUipfqNzr","name":"$ROOM_NAME","empty_timeout":300,"departure_timeout":20,
     "max_participants":25,"creation_time":"1786241201","creation_time_ms":"1786241201429",
     "turn_password":"XPs7Cp51NrYB28NpWCtgMe90qjv3qreBtMiQKzimiOT","enabled_codecs":[{"mime":"audio/opus","fmtp_line":""}],
     "metadata":"","num_participants":0,"num_publishers":0,"active_recording":false,"version":null}
    """.trimIndent()

/**
 * Exercises [HttpLiveKitAdminClient] against a [MockEngine]-backed [HttpClient] -- never the real
 * LiveKit API, same house rule [LetterxpressPostalMailProviderTest] documents for its own
 * `MockEngine` usage. Wire-shape fixtures above are the ACTUAL verified responses from
 * `deploy/local/docker-compose.yml`'s live LiveKit v1.13.5 (see HttpLiveKitAdminClient KDoc), not
 * guesses.
 */
class LiveKitAdminClientTest :
    FunSpec({
        fun mockClient(handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData) =
            HttpClient(MockEngine(handler)) {
                expectSuccess = false
            }

        fun bodyText(request: HttpRequestData): String = (request.body as TextContent).text

        fun bearerToken(request: HttpRequestData): String = request.headers[HttpHeaders.Authorization]!!.removePrefix("Bearer ")

        fun MockRequestHandleScope.jsonResponse(
            body: String,
            status: HttpStatusCode = HttpStatusCode.OK,
        ) = respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))

        test("createRoom POSTs the correct Twirp path/body and parses the verified response shape") {
            var capturedUrl = ""
            var capturedBody = ""
            var capturedToken = ""
            val client =
                mockClient { request ->
                    capturedUrl = request.url.toString()
                    capturedBody = bodyText(request)
                    capturedToken = bearerToken(request)
                    jsonResponse(ROOM_INFO_JSON)
                }
            val admin = HttpLiveKitAdminClient(apiUrl = API_URL, apiKey = API_KEY, apiSecret = API_SECRET, httpClient = client)

            val room = admin.createRoom(name = ROOM_NAME, maxParticipants = 25, emptyTimeoutSeconds = 300)

            capturedUrl shouldBe "$API_URL/twirp/livekit.RoomService/CreateRoom"
            capturedBody shouldContain "\"name\":\"$ROOM_NAME\""
            capturedBody shouldContain "\"max_participants\":25"
            capturedBody shouldContain "\"empty_timeout\":300"
            room.sid shouldBe "RM_ZDQHUipfqNzr"
            room.name shouldBe ROOM_NAME
            room.maxParticipants shouldBe 25
            room.emptyTimeoutSeconds shouldBe 300
            room.numParticipants shouldBe 0
            room.creationTimeEpochSeconds shouldBe "1786241201"

            // The admin token must be a well-formed, verifiable HS256 JWS and must never contain
            // the raw apiSecret as a substring.
            val signed = SignedJWT.parse(capturedToken)
            signed.jwtClaimsSet.issuer shouldBe API_KEY
            capturedToken.shouldNotContain(API_SECRET)
        }

        test("createRoom writes departure_timeout into the body only when given") {
            val bodies = mutableListOf<String>()
            val client =
                mockClient { request ->
                    bodies += bodyText(request)
                    jsonResponse(ROOM_INFO_JSON)
                }
            val admin = HttpLiveKitAdminClient(apiUrl = API_URL, apiKey = API_KEY, apiSecret = API_SECRET, httpClient = client)

            admin.createRoom(name = ROOM_NAME, maxParticipants = 25, emptyTimeoutSeconds = 300, departureTimeoutSeconds = 1800)
            admin.createRoom(name = ROOM_NAME, maxParticipants = 25, emptyTimeoutSeconds = 300)

            bodies[0] shouldContain "\"departure_timeout\":1800"
            bodies[1] shouldNotContain "departure_timeout"
        }

        test("createRoom's admin token carries roomCreate but not room-scoping (empirically CreateRoom needs no room claim)") {
            var capturedToken = ""
            val client =
                mockClient { request ->
                    capturedToken = bearerToken(request)
                    jsonResponse(ROOM_INFO_JSON)
                }
            val admin = HttpLiveKitAdminClient(apiUrl = API_URL, apiKey = API_KEY, apiSecret = API_SECRET, httpClient = client)

            admin.createRoom(name = ROOM_NAME, maxParticipants = 25, emptyTimeoutSeconds = 300)

            val grant = SignedJWT.parse(capturedToken).jwtClaimsSet.getJSONObjectClaim("video")
            grant["roomCreate"] shouldBe true
        }

        test("deleteRoom POSTs {\"room\":...} to DeleteRoom") {
            var capturedUrl = ""
            var capturedBody = ""
            val client =
                mockClient { request ->
                    capturedUrl = request.url.toString()
                    capturedBody = bodyText(request)
                    jsonResponse("{}")
                }
            val admin = HttpLiveKitAdminClient(apiUrl = API_URL, apiKey = API_KEY, apiSecret = API_SECRET, httpClient = client)

            admin.deleteRoom(ROOM_NAME)

            capturedUrl shouldBe "$API_URL/twirp/livekit.RoomService/DeleteRoom"
            capturedBody shouldBe """{"room":"$ROOM_NAME"}"""
        }

        test("listRooms POSTs an empty body and parses a multi-room list") {
            var capturedBody = ""
            val client =
                mockClient { request ->
                    capturedBody = bodyText(request)
                    jsonResponse("""{"rooms":[$ROOM_INFO_JSON,$ROOM_INFO_JSON]}""")
                }
            val admin = HttpLiveKitAdminClient(apiUrl = API_URL, apiKey = API_KEY, apiSecret = API_SECRET, httpClient = client)

            val rooms = admin.listRooms()

            capturedBody shouldBe "{}"
            rooms shouldHaveSize 2
        }

        test("listRooms on an empty deployment returns an empty list, not an error") {
            val client = mockClient { _ -> jsonResponse("""{"rooms":[]}""") }
            val admin = HttpLiveKitAdminClient(apiUrl = API_URL, apiKey = API_KEY, apiSecret = API_SECRET, httpClient = client)

            admin.listRooms().shouldBeEmpty()
        }

        test("listParticipants scopes the admin token's video.room claim to the target room -- required, see LiveKitAccessToken KDoc") {
            var capturedToken = ""
            var capturedBody = ""
            val client =
                mockClient { request ->
                    capturedToken = bearerToken(request)
                    capturedBody = bodyText(request)
                    jsonResponse("""{"participants":[]}""")
                }
            val admin = HttpLiveKitAdminClient(apiUrl = API_URL, apiKey = API_KEY, apiSecret = API_SECRET, httpClient = client)

            val participants = admin.listParticipants(ROOM_NAME)

            capturedBody shouldBe """{"room":"$ROOM_NAME"}"""
            participants.shouldBeEmpty()
            val grant = SignedJWT.parse(capturedToken).jwtClaimsSet.getJSONObjectClaim("video")
            grant["roomAdmin"] shouldBe true
            grant["room"] shouldBe ROOM_NAME
        }

        test("removeParticipant POSTs room+identity and scopes the admin token to the room") {
            var capturedBody = ""
            var capturedToken = ""
            val client =
                mockClient { request ->
                    capturedBody = bodyText(request)
                    capturedToken = bearerToken(request)
                    jsonResponse("{}")
                }
            val admin = HttpLiveKitAdminClient(apiUrl = API_URL, apiKey = API_KEY, apiSecret = API_SECRET, httpClient = client)

            admin.removeParticipant(room = ROOM_NAME, identity = "member-123")

            capturedBody shouldBe """{"room":"$ROOM_NAME","identity":"member-123"}"""
            val grant = SignedJWT.parse(capturedToken).jwtClaimsSet.getJSONObjectClaim("video")
            grant["room"] shouldBe ROOM_NAME
        }

        test(
            "sendData POSTs the SendData path with room, Base64 data, RELIABLE kind, topic and a fresh nonce, and scopes the token to the room",
        ) {
            val bodies = mutableListOf<String>()
            var capturedUrl = ""
            var capturedToken = ""
            val client =
                mockClient { request ->
                    capturedUrl = request.url.toString()
                    capturedToken = bearerToken(request)
                    bodies += bodyText(request)
                    jsonResponse("{}")
                }
            val admin = HttpLiveKitAdminClient(apiUrl = API_URL, apiKey = API_KEY, apiSecret = API_SECRET, httpClient = client)

            admin.sendData(room = ROOM_NAME, topic = "lapis-encounter-blessing", payload = """{"b":1}""".encodeToByteArray())
            admin.sendData(room = ROOM_NAME, topic = "lapis-encounter-blessing", payload = """{"b":1}""".encodeToByteArray())

            capturedUrl shouldBe "$API_URL/twirp/livekit.RoomService/SendData"
            bodies[0] shouldContain "\"room\":\"$ROOM_NAME\""
            bodies[0] shouldContain "\"data\":\"eyJiIjoxfQ==\""
            bodies[0] shouldContain "\"kind\":\"RELIABLE\""
            bodies[0] shouldContain "\"topic\":\"lapis-encounter-blessing\""
            bodies[0] shouldContain "\"nonce\":\""
            val nonce = Regex(""""nonce":"([^"]+)"""")
            (nonce.find(bodies[0])!!.groupValues[1] == nonce.find(bodies[1])!!.groupValues[1]) shouldBe false
            SignedJWT.parse(capturedToken).jwtClaimsSet.getJSONObjectClaim("video")["room"] shouldBe ROOM_NAME
        }

        test("sendData refuses an oversized payload and maps a non-2xx status to an exception without the body text") {
            val admin =
                HttpLiveKitAdminClient(
                    apiUrl = API_URL,
                    apiKey = API_KEY,
                    apiSecret = API_SECRET,
                    httpClient = mockClient { _ -> respondError(HttpStatusCode.Forbidden, "secret-body-text") },
                )
            shouldThrow<IllegalArgumentException> { admin.sendData(room = ROOM_NAME, topic = "t", payload = ByteArray(17)) }
            val exception = shouldThrow<LiveKitAdminException> { admin.sendData(room = ROOM_NAME, topic = "t", payload = ByteArray(7)) }
            exception.message shouldContain "403"
            exception.message?.shouldNotContain("secret-body-text")
        }

        test("a non-2xx HTTP status maps to LiveKitAdminException naming the status code, without leaking the apiSecret") {
            val client = mockClient { _ -> respondError(HttpStatusCode.Unauthorized, "invalid authorization token") }
            val admin = HttpLiveKitAdminClient(apiUrl = API_URL, apiKey = API_KEY, apiSecret = API_SECRET, httpClient = client)

            val exception = shouldThrow<LiveKitAdminException> { admin.listRooms() }

            exception.message shouldContain "401"
            exception.message?.shouldNotContain(API_SECRET)
        }

        test("a network-level exception maps to LiveKitAdminException, no raw exception propagates, apiSecret never leaks") {
            val client = HttpClient(MockEngine { _ -> throw IOException("connection reset") }) { expectSuccess = false }
            val admin = HttpLiveKitAdminClient(apiUrl = API_URL, apiKey = API_KEY, apiSecret = API_SECRET, httpClient = client)

            val exception = shouldThrow<LiveKitAdminException> { admin.listRooms() }

            exception.message?.shouldNotContain(API_SECRET)
            exception.message?.shouldNotContain("connection reset")
        }

        test("a 200 response with an unparseable body maps to LiveKitAdminException, no exception propagates") {
            val client = mockClient { _ -> jsonResponse("not json at all {{{") }
            val admin = HttpLiveKitAdminClient(apiUrl = API_URL, apiKey = API_KEY, apiSecret = API_SECRET, httpClient = client)

            shouldThrow<LiveKitAdminException> { admin.listRooms() }
        }

        test("a response body exceeding MAX_LIVEKIT_RESPONSE_BYTES maps to LiveKitAdminException, body never fully buffered into a DTO") {
            val oversized = "{\"rooms\":[" + "1".repeat(MAX_LIVEKIT_RESPONSE_BYTES + 1024) + "]}"
            val client = mockClient { _ -> jsonResponse(oversized) }
            val admin = HttpLiveKitAdminClient(apiUrl = API_URL, apiKey = API_KEY, apiSecret = API_SECRET, httpClient = client)

            val exception = shouldThrow<LiveKitAdminException> { admin.listRooms() }
            exception.message shouldContain "exceeded"
        }

        test("every call mints a fresh admin token (different jti across two calls)") {
            val tokens = mutableListOf<String>()
            val client =
                mockClient { request ->
                    tokens.add(bearerToken(request))
                    jsonResponse("""{"rooms":[]}""")
                }
            val admin = HttpLiveKitAdminClient(apiUrl = API_URL, apiKey = API_KEY, apiSecret = API_SECRET, httpClient = client)

            admin.listRooms()
            admin.listRooms()

            tokens shouldHaveSize 2
            val firstJti = SignedJWT.parse(tokens[0]).jwtClaimsSet.jwtid
            val secondJti = SignedJWT.parse(tokens[1]).jwtClaimsSet.jwtid
            (firstJti == secondJti) shouldBe false
        }

        // -- V1.9.108: moderator audio controls ---------------------------------------------------------------------------

        test(
            "muteMicrophone POSTs MutePublishedTrack with EXACTLY room, identity, track_sid and muted:true, and scopes the token to the room",
        ) {
            var capturedUrl = ""
            var capturedBody = ""
            var capturedToken = ""
            val client =
                mockClient { request ->
                    capturedUrl = request.url.toString()
                    capturedBody = bodyText(request)
                    capturedToken = bearerToken(request)
                    jsonResponse("""{"track":{"sid":"TR_x","muted":true}}""")
                }
            val admin = HttpLiveKitAdminClient(apiUrl = API_URL, apiKey = API_KEY, apiSecret = API_SECRET, httpClient = client)

            admin.muteMicrophone(room = ROOM_NAME, identity = "member-1", trackSid = "TR_abc")

            capturedUrl shouldBe "$API_URL/twirp/livekit.RoomService/MutePublishedTrack"
            // Pitfall S1: the default value must be on the wire, otherwise LiveKit reads muted=false and the mute silently does nothing.
            capturedBody shouldBe """{"room":"$ROOM_NAME","identity":"member-1","track_sid":"TR_abc","muted":true}"""
            val video = SignedJWT.parse(capturedToken).jwtClaimsSet.getJSONObjectClaim("video")
            video["room"] shouldBe ROOM_NAME
            video["roomAdmin"] shouldBe true
        }

        test("updateSubscriptions POSTs UpdateSubscriptions with room, identity, track_sids and subscribe on the wire, both ways") {
            val bodies = mutableListOf<String>()
            var capturedUrl = ""
            var capturedToken = ""
            val client =
                mockClient { request ->
                    capturedUrl = request.url.toString()
                    bodies += bodyText(request)
                    capturedToken = bearerToken(request)
                    jsonResponse("{}")
                }
            val admin = HttpLiveKitAdminClient(apiUrl = API_URL, apiKey = API_KEY, apiSecret = API_SECRET, httpClient = client)

            admin.updateSubscriptions(room = ROOM_NAME, identity = "member-1", trackSids = listOf("TR_abc", "TR_def9"), subscribe = true)
            admin.updateSubscriptions(room = ROOM_NAME, identity = "member-1", trackSids = listOf("TR_abc"), subscribe = false)

            capturedUrl shouldBe "$API_URL/twirp/livekit.RoomService/UpdateSubscriptions"
            // The field names were checked against a real LiveKit v1.13.5 (200, audio started and stopped); subscribe:false MUST be on the wire.
            bodies[0] shouldBe """{"room":"$ROOM_NAME","identity":"member-1","track_sids":["TR_abc","TR_def9"],"subscribe":true}"""
            bodies[1] shouldBe """{"room":"$ROOM_NAME","identity":"member-1","track_sids":["TR_abc"],"subscribe":false}"""
            val video = SignedJWT.parse(capturedToken).jwtClaimsSet.getJSONObjectClaim("video")
            video["room"] shouldBe ROOM_NAME
            video["roomAdmin"] shouldBe true
        }

        test("updateSubscriptions refuses an empty list, too many tracks and anything that is not a track sid, before any request") {
            var requests = 0
            val client =
                mockClient {
                    requests++
                    jsonResponse("{}")
                }
            val admin = HttpLiveKitAdminClient(apiUrl = API_URL, apiKey = API_KEY, apiSecret = API_SECRET, httpClient = client)

            fun call(sids: List<String>) =
                suspend { admin.updateSubscriptions(room = ROOM_NAME, identity = "m", trackSids = sids, subscribe = true) }

            shouldThrow<IllegalArgumentException> { call(emptyList())() }
            shouldThrow<IllegalArgumentException> { call((1..MAX_UPDATE_SUBSCRIPTION_TRACKS + 1).map { "TR_$it" })() }
            shouldThrow<IllegalArgumentException> { call(listOf("abc"))() }
            shouldThrow<IllegalArgumentException> { call(listOf("TR_ab\"c"))() }
            shouldThrow<IllegalArgumentException> { call(listOf("TR_abc\n"))() }
            requests shouldBe 0
            // the boundary is allowed
            call((1..MAX_UPDATE_SUBSCRIPTION_TRACKS).map { "TR_$it" })()
            requests shouldBe 1
        }

        test("updateSubscriptions maps an unknown identity (LiveKit answers 503) to a sanitized LiveKitAdminException") {
            val client =
                mockClient {
                    respondError(
                        HttpStatusCode.ServiceUnavailable,
                        """{"code":"unavailable","msg":"twirp error unknown: no response from servers"}""",
                    )
                }
            val admin = HttpLiveKitAdminClient(apiUrl = API_URL, apiKey = API_KEY, apiSecret = API_SECRET, httpClient = client)

            val e =
                shouldThrow<LiveKitAdminException> {
                    admin.updateSubscriptions(room = ROOM_NAME, identity = "nobody", trackSids = listOf("TR_abc"), subscribe = true)
                }
            e.message.orEmpty() shouldNotContain "nobody"
        }

        test("the default updateSubscriptions of the interface fails loudly instead of doing nothing") {
            // A class that implements the interface WITHOUT overriding updateSubscriptions gets the throwing default.
            val minimal =
                object : LiveKitAdminClient {
                    override suspend fun createRoom(
                        name: String,
                        maxParticipants: Int,
                        emptyTimeoutSeconds: Int,
                        departureTimeoutSeconds: Int?,
                    ) = error("unused")

                    override suspend fun deleteRoom(name: String) = error("unused")

                    override suspend fun listRooms() = error("unused")

                    override suspend fun listParticipants(room: String) = error("unused")

                    override suspend fun removeParticipant(
                        room: String,
                        identity: String,
                    ) = error("unused")

                    override suspend fun sendData(
                        room: String,
                        topic: String,
                        payload: ByteArray,
                    ) = error("unused")

                    override suspend fun muteMicrophone(
                        room: String,
                        identity: String,
                        trackSid: String,
                    ) = error("unused")

                    override suspend fun updateParticipantPermission(
                        room: String,
                        identity: String,
                        permission: LiveKitParticipantPermissionUpdate,
                    ) = error("unused")

                    override suspend fun sendDataTo(
                        room: String,
                        topic: String,
                        payload: ByteArray,
                        destinationIdentities: List<String>,
                    ) = error("unused")
                }
            shouldThrow<UnsupportedOperationException> {
                minimal.updateSubscriptions(room = ROOM_NAME, identity = "m", trackSids = listOf("TR_a"), subscribe = true)
            }
        }

        test("a MutePublishedTrack request can never be constructed as an unmute") {
            shouldThrow<IllegalArgumentException> {
                LiveKitMutePublishedTrackRequest(room = ROOM_NAME, identity = "member-1", trackSid = "TR_abc", muted = false)
            }
        }

        test("updateParticipantPermission POSTs UpdateParticipant with the COMPLETE permission and nothing else") {
            var capturedBody = ""
            var capturedUrl = ""
            val client =
                mockClient { request ->
                    capturedUrl = request.url.toString()
                    capturedBody = bodyText(request)
                    jsonResponse("""{"identity":"member-1"}""")
                }
            val admin = HttpLiveKitAdminClient(apiUrl = API_URL, apiKey = API_KEY, apiSecret = API_SECRET, httpClient = client)

            admin.updateParticipantPermission(
                room = ROOM_NAME,
                identity = "member-1",
                permission = conferencePermission(microphoneAllowed = false),
            )

            capturedUrl shouldBe "$API_URL/twirp/livekit.RoomService/UpdateParticipant"
            capturedBody shouldBe
                """{"room":"$ROOM_NAME","identity":"member-1","permission":{"can_subscribe":true,""" +
                """"can_publish":true,"can_publish_data":true,""" +
                """"can_publish_sources":["CAMERA","SCREEN_SHARE","SCREEN_SHARE_AUDIO"]}}"""
            capturedBody shouldNotContain "metadata"
            capturedBody shouldNotContain "attributes"
            capturedBody shouldNotContain "\"name\""
        }

        test("V1.9.282: guestConferencePermission never lists an empty source list and the screen share only when granted") {
            guestConferencePermission(microphoneAllowed = false, screenShareGranted = false).canPublishSources shouldBe listOf("CAMERA")
            guestConferencePermission(microphoneAllowed = true, screenShareGranted = false).canPublishSources shouldBe
                listOf("CAMERA", "MICROPHONE")
            guestConferencePermission(microphoneAllowed = false, screenShareGranted = true).canPublishSources shouldBe
                listOf("CAMERA", "SCREEN_SHARE", "SCREEN_SHARE_AUDIO")
            guestConferencePermission(microphoneAllowed = true, screenShareGranted = true).canPublishSources shouldBe
                listOf("CAMERA", "MICROPHONE", "SCREEN_SHARE", "SCREEN_SHARE_AUDIO")
            listOf(true, false).forEach { mic ->
                listOf(true, false).forEach { screen ->
                    val permission = guestConferencePermission(microphoneAllowed = mic, screenShareGranted = screen)
                    permission.canPublishSources.isNotEmpty() shouldBe true
                    permission.canSubscribe shouldBe true
                    permission.canPublish shouldBe true
                    permission.canPublishData shouldBe true
                    permission.canPublishSources.any { it.startsWith("SCREEN") } shouldBe screen
                }
            }
        }

        test("V1.9.282: muteScreenShareTrack POSTs MutePublishedTrack with muted:true on the wire and refuses a malformed track sid") {
            var capturedBody = ""
            var capturedUrl = ""
            val client =
                mockClient { request ->
                    capturedUrl = request.url.toString()
                    capturedBody = bodyText(request)
                    jsonResponse("{}")
                }
            val admin = HttpLiveKitAdminClient(apiUrl = API_URL, apiKey = API_KEY, apiSecret = API_SECRET, httpClient = client)
            admin.muteScreenShareTrack(room = ROOM_NAME, identity = "evg-1", trackSid = "TR_abc")
            capturedUrl shouldBe "$API_URL/twirp/livekit.RoomService/MutePublishedTrack"
            capturedBody shouldBe """{"room":"$ROOM_NAME","identity":"evg-1","track_sid":"TR_abc","muted":true}"""
            capturedBody = ""
            shouldThrow<IllegalArgumentException> {
                admin.muteScreenShareTrack(room = ROOM_NAME, identity = "evg-1", trackSid = "not-a-sid")
            }
            capturedBody shouldBe ""
        }

        test("conferencePermission lists the microphone only when it is allowed, and always keeps subscribe, publish and publish-data") {
            conferencePermission(microphoneAllowed = true).canPublishSources shouldBe
                listOf("CAMERA", "SCREEN_SHARE", "SCREEN_SHARE_AUDIO", "MICROPHONE")
            conferencePermission(microphoneAllowed = false).canPublishSources shouldBe
                listOf("CAMERA", "SCREEN_SHARE", "SCREEN_SHARE_AUDIO")
            listOf(true, false).forEach {
                val permission = conferencePermission(microphoneAllowed = it)
                permission.canSubscribe shouldBe true
                permission.canPublish shouldBe true
                permission.canPublishData shouldBe true
            }
        }

        test("sendDataTo adds destination_identities; the broadcast sendData still omits the key") {
            val bodies = mutableListOf<String>()
            val client =
                mockClient { request ->
                    bodies += bodyText(request)
                    jsonResponse("{}")
                }
            val admin = HttpLiveKitAdminClient(apiUrl = API_URL, apiKey = API_KEY, apiSecret = API_SECRET, httpClient = client)
            val payload = """{"v":1,"k":"muted"}""".encodeToByteArray()

            admin.sendDataTo(
                room = ROOM_NAME,
                topic = "lapis-conference-moderation",
                payload = payload,
                destinationIdentities = listOf("a", "b"),
            )
            admin.sendData(room = ROOM_NAME, topic = "lapis-conference-moderation", payload = payload)

            bodies[0] shouldContain "\"destination_identities\":[\"a\",\"b\"]"
            bodies[0] shouldContain "\"topic\":\"lapis-conference-moderation\""
            bodies[1] shouldNotContain "destination_identities"
        }

        test("sendDataTo refuses no destination (it would mean everybody), too many destinations and an oversized payload") {
            val admin =
                HttpLiveKitAdminClient(
                    apiUrl = API_URL,
                    apiKey = API_KEY,
                    apiSecret = API_SECRET,
                    httpClient = mockClient { _ -> jsonResponse("{}") },
                )
            val small = """{"v":1}""".encodeToByteArray()
            shouldThrow<IllegalArgumentException> {
                admin.sendDataTo(
                    room = ROOM_NAME,
                    topic = "lapis-conference-moderation",
                    payload = small,
                    destinationIdentities = emptyList(),
                )
            }
            shouldThrow<IllegalArgumentException> {
                admin.sendDataTo(
                    room = ROOM_NAME,
                    topic = "lapis-conference-moderation",
                    payload = small,
                    destinationIdentities =
                        List(
                            MAX_SEND_DATA_DESTINATIONS + 1,
                        ) { "m$it" },
                )
            }
            shouldThrow<IllegalArgumentException> {
                admin.sendDataTo(
                    room = ROOM_NAME,
                    topic = "lapis-conference-moderation",
                    payload = ByteArray(129),
                    destinationIdentities = listOf("a"),
                )
            }
            // other topics keep the small blessing cap
            shouldThrow<IllegalArgumentException> {
                admin.sendDataTo(room = ROOM_NAME, topic = "other", payload = ByteArray(17), destinationIdentities = listOf("a"))
            }
        }

        test("the three new calls map failures to LiveKitAdminException without the response body") {
            val admin =
                HttpLiveKitAdminClient(
                    apiUrl = API_URL,
                    apiKey = API_KEY,
                    apiSecret = API_SECRET,
                    httpClient = mockClient { _ -> respondError(HttpStatusCode.Forbidden, "secret-body-text") },
                )
            listOf(
                suspend { admin.muteMicrophone(room = ROOM_NAME, identity = "m", trackSid = "TR_1") },
                suspend { admin.updateParticipantPermission(room = ROOM_NAME, identity = "m", permission = conferencePermission(false)) },
                suspend {
                    admin.sendDataTo(
                        room = ROOM_NAME,
                        topic = "lapis-conference-moderation",
                        payload = """{"v":1}""".encodeToByteArray(),
                        destinationIdentities = listOf("m"),
                    )
                },
            ).forEach { call ->
                val exception = shouldThrow<LiveKitAdminException> { call() }
                exception.message shouldContain "403"
                exception.message?.shouldNotContain("secret-body-text")
            }
        }

        test("the participant permission DTO reads can_publish_sources and can_subscribe from a ListParticipants response") {
            val client =
                mockClient { _ ->
                    jsonResponse(
                        """{"participants":[{"sid":"PA_1","identity":"m","tracks":[],"permission":{"can_subscribe":true,""" +
                            """"can_publish":true,""" +
                            """"can_publish_data":true,"can_publish_sources":["CAMERA","MICROPHONE"]}}]}""",
                    )
                }
            val admin = HttpLiveKitAdminClient(apiUrl = API_URL, apiKey = API_KEY, apiSecret = API_SECRET, httpClient = client)

            val permission = admin.listParticipants(ROOM_NAME).single().permission!!

            permission.canSubscribe shouldBe true
            permission.canPublishSources shouldBe listOf("CAMERA", "MICROPHONE")
        }

        // ---- V1.9.363: HTTP status and Retry-After on the exception ----

        fun deleteWith(
            status: HttpStatusCode,
            retryAfter: String? = null,
            body: String = "",
        ): LiveKitAdminException {
            val client =
                mockClient { _ ->
                    respond(
                        body,
                        status,
                        if (retryAfter != null) headersOf(HttpHeaders.RetryAfter, retryAfter) else headersOf(),
                    )
                }
            val admin = HttpLiveKitAdminClient(apiUrl = API_URL, apiKey = API_KEY, apiSecret = API_SECRET, httpClient = client)
            return shouldThrow<LiveKitAdminException> { kotlinx.coroutines.runBlocking { admin.deleteRoom(ROOM_NAME) } }
        }

        test("HTTP 429 with Retry-After 3 carries the status and 3000 ms") {
            val e = deleteWith(HttpStatusCode.TooManyRequests, retryAfter = "3")
            e.httpStatus shouldBe 429
            e.retryAfterMs shouldBe 3000L
            e.rateLimited shouldBe true
        }

        test("a huge Retry-After is capped at 30 seconds, a non-numeric one is ignored, an HTTP date too") {
            deleteWith(HttpStatusCode.TooManyRequests, retryAfter = "99999").retryAfterMs shouldBe 30_000L
            deleteWith(HttpStatusCode.TooManyRequests, retryAfter = "abc").retryAfterMs shouldBe null
            deleteWith(HttpStatusCode.TooManyRequests, retryAfter = "Wed, 21 Oct 2026 07:28:00 GMT").retryAfterMs shouldBe null
            deleteWith(HttpStatusCode.TooManyRequests, retryAfter = "-5").retryAfterMs shouldBe null
        }

        test("HTTP 503 carries the status and is not rate limited; a Retry-After on it is not read") {
            val e = deleteWith(HttpStatusCode.ServiceUnavailable, retryAfter = "3")
            e.httpStatus shouldBe 503
            e.rateLimited shouldBe false
            e.retryAfterMs shouldBe null
        }

        test("the message never contains the response body (tamper: a body with a secret)") {
            val e = deleteWith(HttpStatusCode.TooManyRequests, retryAfter = "1", body = "secret-token-xyz")
            e.message!! shouldNotContain "secret"
        }

        test("a network failure has no status") {
            val client = mockClient { _ -> throw IOException("boom") }
            val admin = HttpLiveKitAdminClient(apiUrl = API_URL, apiKey = API_KEY, apiSecret = API_SECRET, httpClient = client)
            val e = shouldThrow<LiveKitAdminException> { admin.deleteRoom(ROOM_NAME) }
            e.httpStatus shouldBe null
            e.rateLimited shouldBe false
        }
    })
