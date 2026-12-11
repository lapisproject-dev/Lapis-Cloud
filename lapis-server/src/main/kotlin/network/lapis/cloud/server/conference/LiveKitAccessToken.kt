package network.lapis.cloud.server.conference

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jose.crypto.MACVerifier
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import network.lapis.cloud.server.encounter.EncounterEgressGuard
import java.util.Date
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.toJavaInstant
import kotlin.uuid.Uuid

/**
 * V1.0 Videokonferenzen (Kleinsitzung), Wave 1 -- mints LiveKit access tokens (HS256 JWS,
 * `nimbus-jose-jwt`'s [MACSigner]) in exactly the two shapes this wave ever needs. See
 * `gradle/libs.versions.toml` for why nimbus (already a dependency, see
 * [network.lapis.cloud.server.federation.OidcJwt]) rather than the `io.livekit:livekit-server`
 * SDK's own `AccessToken` builder: here we only ever SIGN, with ONE fixed algorithm (HS256), never
 * verify an incoming, attacker-controlled `alg` header -- exactly the narrow case
 * [network.lapis.cloud.server.federation.OidcJwt]'s own "why a library, not hand-rolled" KDoc says
 * does NOT need a JOSE library's alg-confusion defenses (this is a signer, not a verifier).
 *
 * **The four shapes are never mixed, and are structurally distinguishable by their `video` grant
 * alone**: [mintTableParticipantToken] (V1.9.80, encounter table audio) sets `roomJoin`/`canSubscribe`/`canPublish` plus a
 * `canPublishSources` list of exactly `microphone` and NEVER `canPublishData`; [mintParticipantToken] sets `roomJoin`/`canPublish`/`canSubscribe`/`canPublishData` and
 * NEVER `roomCreate`/`roomAdmin`/`roomList`/`roomRecord`; [mintAdminToken] sets `roomCreate`/
 * `roomAdmin`/`roomList` and NEVER `roomJoin`/`roomRecord`; [mintEgressToken] (V1.0 Wave 2
 * "Aufzeichnung") sets EXACTLY `roomRecord` (+ `room`) and NEVER `roomJoin`/`roomCreate`/
 * `roomAdmin`/`roomList` -- the narrowest possible grant for the one thing
 * [LiveKitEgressClient]'s Twirp calls (`StartTrackEgress`/`StopEgress`/`ListEgress`) need, matching
 * this class's own least-privilege posture for the other two shapes. Only [mintParticipantToken]'s
 * output is ever serialized into a DTO reaching a browser (a future wave's
 * `ConferenceJoinTokenDto.token`) -- [mintAdminToken]'s and [mintEgressToken]'s outputs both live
 * exclusively server-internal ([LiveKitAdminClient]/[LiveKitEgressClient] respectively), one mint
 * per Twirp call, never cached, never reused.
 *
 * **Empirically verified against a live LiveKit v1.13.5 instance (2026-08-09, via
 * `deploy/local/docker-compose.yml`)**, correcting an assumption from the LiveKit server-API docs
 * alone: a `roomAdmin: true` grant WITHOUT a matching `room` claim is REJECTED (`401
 * "permissions denied"`) by `ListParticipants`/`RemoveParticipant` -- the admin token must carry
 * `video.room` equal to the target room name for those two calls. `CreateRoom`/`DeleteRoom`
 * (gated on `roomCreate`, not `roomAdmin`) succeeded in the same live test with NO `room` claim at
 * all. [mintAdminToken]'s `room` parameter is therefore REQUIRED (not merely advisory) for any
 * [LiveKitAdminClient] call that ends up permission-checked against `roomAdmin` -- see
 * [LiveKitAdminClient]'s own call sites for which methods pass it.
 */
object LiveKitAccessToken {
    /**
     * Admin (server-internal) tokens are minted fresh per Twirp call, never cached or reused --
     * 60 seconds is ample for one HTTP round-trip and keeps the blast radius of a
     * theoretically-leaked admin token (e.g. via a logging bug elsewhere) to almost nothing. Never
     * confused with [network.lapis.cloud.server.conference.ConferenceConfig.tokenTtlMinutes], which
     * governs the much longer-lived participant join token.
     */
    const val ADMIN_TOKEN_TTL_SECONDS = 60L

    /**
     * V1.9.282 -- the publish-source policy of a participant token. [MEMBER] keeps the historic shape byte for byte (no `canPublishSources`
     * key while the microphone is allowed = every source). [EVENT_GUEST] always sets a non-empty `canPublishSources` that never contains
     * `screen_share`/`screen_share_audio`: before V1.9.282 an accountless guest token with the microphone allowed carried no source list
     * and therefore allowed a screen share to anyone with their own LiveKit client. A moderator grants it later at runtime.
     */
    enum class ParticipantSourcePolicy { MEMBER, EVENT_GUEST }

    /** One minted participant token plus the [expiresAt] instant a caller needs to populate `ConferenceJoinTokenDto.expiresAt` without re-deriving it from [Clock] a second time. */
    data class ParticipantToken(
        val jwt: String,
        val expiresAt: Instant,
    )

    /**
     * Mints a room-pinned participant join token -- the ONLY LiveKit token shape ever sent to a
     * browser. Grants exactly `roomJoin`/`canPublish`/`canSubscribe`/`canPublishData` on
     * [roomName] (`canPublish`/`canPublishData` as passed by the caller -- the "Gemeinde" form of an encounter space is the same shape
     * with `canPublish = false`); never `canUpdateOwnMetadata`, never `hidden`, never `recorder`, never any
     * `room*Create/Admin/List` admin grant. Because the grant is pinned to one room name, holding
     * this token grants nothing beyond the room the caller (a future wave's `ConferenceService`)
     * already authorized -- there is no broader capability to escalate to.
     *
     * @param identity the LiveKit participant identity -- always the member's UUID string (never a
     *   display name or email), matching `ConferenceJoinTokenDto.identity`'s documented contract so
     *   a receiving client can trust `RemoteParticipant.identity` as a server-verified member id.
     * @param displayName rendered as the JWT `name` claim, which `livekit-client` surfaces as
     *   `RemoteParticipant.name` -- purely cosmetic, never used for any authorization decision.
     * @param canPublish whether the holder may publish audio/video. REQUIRED, with no default, so the compiler forces every call
     *   site to decide: an ordinary conference passes `true`; the "Gemeinde" form of an encounter space (V1.9.61) passes `false` for
     *   the congregation, which can then only listen. (Whether LiveKit also hides a non-publisher from other clients is NOT relied
     *   upon: `hidden` is never set.)
     * @param canPublishData whether the holder may send data-channel messages (chat, reactions). REQUIRED for the same reason; `false`
     *   for a person a steward silenced.
     * @param microphoneAllowed (V1.9.108) REQUIRED, no default, so the compiler forces every call site to decide. `true` leaves the grant
     *   byte-for-byte as before (no `canPublishSources` key = every source). `false` adds `canPublishSources = [camera, screen_share,
     *   screen_share_audio]` -- the microphone of a participant in a room the moderators locked. (JWT grants use the lower-case source
     *   names, `UpdateParticipant` uses the enum names, see [LiveKitAdminClient.updateParticipantPermission].)
     * @param sourcePolicy (V1.9.282) REQUIRED, no default: [ParticipantSourcePolicy.EVENT_GUEST] for an accountless event guest (never a
     *   screen share in the token), [ParticipantSourcePolicy.MEMBER] for everybody else.
     */
    fun mintParticipantToken(
        apiKey: String,
        apiSecret: String,
        roomName: String,
        identity: String,
        displayName: String,
        ttl: Duration,
        canPublish: Boolean,
        canPublishData: Boolean,
        microphoneAllowed: Boolean,
        sourcePolicy: ParticipantSourcePolicy,
        now: Instant = Clock.System.now(),
    ): ParticipantToken {
        val expiresAt = now + ttl
        val videoGrant =
            linkedMapOf<String, Any>(
                "room" to roomName,
                "roomJoin" to true,
                "canPublish" to canPublish,
                "canSubscribe" to true,
                "canPublishData" to canPublishData,
                "canUpdateOwnMetadata" to false,
            )
        when (sourcePolicy) {
            ParticipantSourcePolicy.MEMBER ->
                if (!microphoneAllowed) videoGrant["canPublishSources"] = listOf("camera", "screen_share", "screen_share_audio")
            ParticipantSourcePolicy.EVENT_GUEST ->
                videoGrant["canPublishSources"] = if (microphoneAllowed) listOf("microphone", "camera") else listOf("camera")
        }
        val claims =
            JWTClaimsSet
                .Builder()
                .issuer(apiKey)
                .subject(identity)
                .notBeforeTime(toJavaDate(now))
                .expirationTime(toJavaDate(expiresAt))
                .jwtID(Uuid.random().toString())
                .claim("name", displayName)
                .claim("video", videoGrant)
                .build()
        return ParticipantToken(jwt = sign(claims = claims, apiSecret = apiSecret), expiresAt = expiresAt)
    }

    /**
     * V1.9.80 -- the token of a table audio room of an encounter space. Same room-pinned shape as [mintParticipantToken] but with the
     * narrowest possible publish grant: `canPublishSources = ["microphone"]` (no screen), `canPublishData = false` (no chat,
     * no reactions at a table), `canUpdateOwnMetadata = false`, never `hidden`/`recorder`. [canPublish] is `false` while the table is quieted.
     * V1.9.365: `["microphone", "camera"]` ONLY when [cameraAllowed] (instance switch, room option, an ACTIVE member, not quieted/silenced/barred --
     * decided by the caller) AND [canPublish]. [cameraAllowed] is mandatory and has no default on purpose: every caller must decide.
     * The TTL is meant to be short (30 s, only for connecting) -- but LiveKit refreshes the token of a connected client by itself, so
     * the TTL is NOT a revocation: the table room is rotated instead (see `EncounterTableState`).
     */
    fun mintTableParticipantToken(
        apiKey: String,
        apiSecret: String,
        roomName: String,
        identity: String,
        displayName: String,
        ttl: Duration,
        canPublish: Boolean,
        cameraAllowed: Boolean,
        now: Instant = Clock.System.now(),
    ): ParticipantToken {
        val expiresAt = now + ttl
        val videoGrant =
            linkedMapOf<String, Any>(
                "room" to roomName,
                "roomJoin" to true,
                "canPublish" to canPublish,
                "canSubscribe" to true,
                "canPublishData" to false,
                "canPublishSources" to (if (cameraAllowed && canPublish) listOf("microphone", "camera") else listOf("microphone")),
                "canUpdateOwnMetadata" to false,
            )
        val claims =
            JWTClaimsSet
                .Builder()
                .issuer(apiKey)
                .subject(identity)
                .notBeforeTime(toJavaDate(now))
                .expirationTime(toJavaDate(expiresAt))
                .jwtID(Uuid.random().toString())
                .claim("name", displayName)
                .claim("video", videoGrant)
                .build()
        return ParticipantToken(jwt = sign(claims = claims, apiSecret = apiSecret), expiresAt = expiresAt)
    }

    /**
     * V1.9.362 -- the token of the proximity-audio room ("Hoeren in der Naehe") of an encounter session. Narrowest possible grant:
     * `canPublishSources = ["microphone"]`, `canPublishData = false`, `canUpdateOwnMetadata = false`, never `hidden`/`recorder`, and
     * `canSubscribe = false`: what a person hears is decided ONLY by the server (`UpdateSubscriptions`, see EncounterProximityPlanner), never by
     * the client. The TTL is meant to be short (30 s, only for connecting); LiveKit refreshes a connected client's token by itself, so the
     * TTL is NOT a revocation -- revocation is `removeParticipant` or deleting the room.
     */
    fun mintProximityParticipantToken(
        apiKey: String,
        apiSecret: String,
        roomName: String,
        identity: String,
        displayName: String,
        ttl: Duration = 30.seconds,
        now: Instant = Clock.System.now(),
    ): ParticipantToken {
        val expiresAt = now + ttl
        val videoGrant =
            linkedMapOf<String, Any>(
                "room" to roomName,
                "roomJoin" to true,
                "canPublish" to true,
                "canSubscribe" to false,
                "canPublishData" to false,
                "canPublishSources" to listOf("microphone"),
                "canUpdateOwnMetadata" to false,
            )
        val claims =
            JWTClaimsSet
                .Builder()
                .issuer(apiKey)
                .subject(identity)
                .notBeforeTime(toJavaDate(now))
                .expirationTime(toJavaDate(expiresAt))
                .jwtID(Uuid.random().toString())
                .claim("name", displayName)
                .claim("video", videoGrant)
                .build()
        return ParticipantToken(jwt = sign(claims = claims, apiSecret = apiSecret), expiresAt = expiresAt)
    }

    /**
     * Mints a server-internal admin token for exactly one [LiveKitAdminClient] Twirp call. Grants
     * `roomCreate`/`roomAdmin`/`roomList` together (this wave's five Twirp methods span all three,
     * and a 60-second TTL makes over-granting a single call harmless) but NEVER `roomJoin`.
     *
     * @param room REQUIRED for any call permission-checked against `roomAdmin`
     *   (`ListParticipants`/`RemoveParticipant`) -- see class KDoc "Empirically verified". Optional
     *   (and ignored by the LiveKit server) for `CreateRoom`/`DeleteRoom`/`ListRooms`, but
     *   [LiveKitAdminClient] passes it whenever a target room is known regardless, so this function
     *   never has to guess which call site needs it.
     */
    fun mintAdminToken(
        apiKey: String,
        apiSecret: String,
        room: String? = null,
        ttlSeconds: Long = ADMIN_TOKEN_TTL_SECONDS,
        now: Instant = Clock.System.now(),
    ): String {
        val expiresAt = now + ttlSeconds.seconds
        val videoGrant =
            linkedMapOf<String, Any>(
                "roomCreate" to true,
                "roomAdmin" to true,
                "roomList" to true,
            )
        if (room != null) videoGrant["room"] = room
        val claims =
            JWTClaimsSet
                .Builder()
                .issuer(apiKey)
                .notBeforeTime(toJavaDate(now))
                .expirationTime(toJavaDate(expiresAt))
                .jwtID(Uuid.random().toString())
                .claim("video", videoGrant)
                .build()
        return sign(claims = claims, apiSecret = apiSecret)
    }

    /**
     * V1.0 Wave 2 "Aufzeichnung" -- mints a server-internal token for exactly one
     * [LiveKitEgressClient] Twirp call (`StartTrackEgress`/`StopEgress`/`ListEgress`). Grants
     * EXACTLY `roomRecord` (+ `room`, always required here -- unlike [mintAdminToken]'s optional
     * `room`, every [LiveKitEgressClient] call is inherently room-scoped) and NEVER `roomJoin`/
     * `roomCreate`/`roomAdmin`/`roomList` -- see class KDoc "The three shapes are never mixed".
     * Same 60-second TTL as [mintAdminToken] (via the shared [ADMIN_TOKEN_TTL_SECONDS] default),
     * freshly minted per call, never cached.
     */
    fun mintEgressToken(
        apiKey: String,
        apiSecret: String,
        room: String,
        ttlSeconds: Long = ADMIN_TOKEN_TTL_SECONDS,
        now: Instant = Clock.System.now(),
    ): String {
        EncounterEgressGuard.requireRecordableRoom(room)
        val expiresAt = now + ttlSeconds.seconds
        val videoGrant =
            linkedMapOf<String, Any>(
                "room" to room,
                "roomRecord" to true,
            )
        val claims =
            JWTClaimsSet
                .Builder()
                .issuer(apiKey)
                .notBeforeTime(toJavaDate(now))
                .expirationTime(toJavaDate(expiresAt))
                .jwtID(Uuid.random().toString())
                .claim("video", videoGrant)
                .build()
        return sign(claims = claims, apiSecret = apiSecret)
    }

    /**
     * The single choke point every mint in this file signs through -- [MACSigner]'s own
     * constructor is what throws `com.nimbusds.jose.KeyLengthException` for a sub-256-bit secret
     * (see [network.lapis.cloud.server.conference.ConferenceConfig]'s KDoc for why that case is
     * meant to be caught earlier, at config-load time, with a clearer message than this raw
     * exception would give).
     */
    private fun sign(
        claims: JWTClaimsSet,
        apiSecret: String,
    ): String {
        val header = JWSHeader.Builder(JWSAlgorithm.HS256).build()
        val signedJwt = SignedJWT(header, claims)
        signedJwt.sign(MACSigner(apiSecret.toByteArray(Charsets.UTF_8)))
        return signedJwt.serialize()
    }

    /** V1.9.280 -- what [verifyParticipantToken] read out of a token that THIS server minted. */
    data class VerifiedParticipant(
        val identity: String,
        val roomName: String,
    )

    /**
     * V1.9.280 -- verifies a participant token this server minted ([mintParticipantToken]): HS256 only (any other `alg` is refused before the signature
     * is looked at), a NEW verifier per call, signature, issuer = [apiKey], not expired (unless [allowExpired]: the caller then has to prove by other means that the holder is still inside) and not before [now], a subject and a `video.room` claim.
     * `null` for everything else -- the caller answers a uniform refusal and must not tell which check failed. Never throws.
     */
    fun verifyParticipantToken(
        jwt: String,
        apiKey: String,
        apiSecret: String,
        now: Instant,
        allowExpired: Boolean = false,
    ): VerifiedParticipant? =
        try {
            val signed = SignedJWT.parse(jwt)
            if (signed.header.algorithm != JWSAlgorithm.HS256) return null
            if (!signed.verify(MACVerifier(apiSecret.toByteArray(Charsets.UTF_8)))) return null
            val claims = signed.jwtClaimsSet
            val expires = claims.expirationTime ?: return null
            val notBefore = claims.notBeforeTime
            val nowDate = toJavaDate(now)
            when {
                claims.issuer != apiKey -> null
                !allowExpired && !expires.after(nowDate) -> null
                notBefore != null && notBefore.after(nowDate) -> null
                else -> {
                    val subject = claims.subject?.takeIf { it.isNotBlank() }
                    val room = (claims.getClaim("video") as? Map<*, *>)?.get("room") as? String
                    if (subject == null || room.isNullOrBlank()) null else VerifiedParticipant(identity = subject, roomName = room)
                }
            }
        } catch (e: Exception) {
            null
        }

    private fun toJavaDate(instant: Instant): Date = Date.from(instant.toJavaInstant())
}
