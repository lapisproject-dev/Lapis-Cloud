package network.lapis.cloud.server.encounter

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.conference.ConferenceConfig
import network.lapis.cloud.server.conference.LiveKitAdminClient
import network.lapis.cloud.server.conference.LiveKitAdminException
import network.lapis.cloud.server.conference.LiveKitParticipantInfo
import network.lapis.cloud.server.conference.LiveKitParticipantPermissionUpdate
import network.lapis.cloud.server.conference.LiveKitRoomInfo
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.AccountTable
import network.lapis.cloud.server.db.generated.AuditLogEntryTable
import network.lapis.cloud.server.db.generated.ConferenceGuestConsentAcknowledgmentTable
import network.lapis.cloud.server.db.generated.ConferenceParticipationTable
import network.lapis.cloud.server.db.generated.ConferenceRoomTable
import network.lapis.cloud.server.db.generated.EncounterConsentAcknowledgmentTable
import network.lapis.cloud.server.db.generated.EncounterSpaceRoleTable
import network.lapis.cloud.server.db.generated.EncounterSpaceTable
import network.lapis.cloud.server.db.generated.MemberStatusHistoryTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.mail.FakeEncounterEntryNoticeMailer
import network.lapis.cloud.server.rpc.EncounterSpaceService
import network.lapis.cloud.server.testdb.legacyAccountRole
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.EncounterGuestPolicy
import network.lapis.cloud.shared.domain.EncounterNotifyMode
import network.lapis.cloud.shared.domain.EncounterProfile
import network.lapis.cloud.shared.domain.EncounterReactionOption
import network.lapis.cloud.shared.domain.EncounterRoomLayout
import network.lapis.cloud.shared.domain.EncounterSpaceRole
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.defaultRoomLayout
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

/** A [ConferenceConfig] with `enabled = true` and the production defaults (25 participants, 20 non-members). */
internal val ENCOUNTER_CONFIG: ConferenceConfig =
    ConferenceConfig.load { key ->
        when (key) {
            "LAPIS_LIVEKIT_URL" -> "ws://localhost:7880"
            "LAPIS_LIVEKIT_API_KEY" -> "test-livekit-key"
            "LAPIS_LIVEKIT_API_SECRET" -> "test-livekit-secret-at-least-32-bytes-long!!"
            "LAPIS_LIVEKIT_TOKEN_TTL_MINUTES" -> "240"
            "LAPIS_CONFERENCE_MAX_PARTICIPANTS" -> "25"
            else -> null
        }
    }

/** A small instance: 6 participants, at most 2 non-members -- makes the ceilings reachable in a test. */
internal val ENCOUNTER_CONFIG_SMALL: ConferenceConfig =
    ConferenceConfig.load { key ->
        when (key) {
            "LAPIS_LIVEKIT_URL" -> "ws://localhost:7880"
            "LAPIS_LIVEKIT_API_KEY" -> "test-livekit-key"
            "LAPIS_LIVEKIT_API_SECRET" -> "test-livekit-secret-at-least-32-bytes-long!!"
            "LAPIS_CONFERENCE_MAX_PARTICIPANTS" -> "6"
            "LAPIS_CONFERENCE_MAX_NON_MEMBER_PARTICIPANTS" -> "2"
            else -> null
        }
    }

/** `enabled = false`. */
internal val ENCOUNTER_CONFIG_DISABLED: ConferenceConfig = ConferenceConfig.load { null }

/** Hermetic, thread-safe stand-in for [LiveKitAdminClient]: no LiveKit container, with call logs and failure injection. */
internal class FakeEncounterLiveKit : LiveKitAdminClient {
    private val rooms = ConcurrentHashMap<String, LiveKitRoomInfo>()
    private val live = ConcurrentHashMap<String, MutableSet<String>>()
    val createdRooms: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
    val deletedRooms: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
    val removed: MutableList<Pair<String, String>> = java.util.Collections.synchronizedList(mutableListOf())
    val createRoomArgs: MutableList<Triple<String, Int, Int>> = java.util.Collections.synchronizedList(mutableListOf())

    val createRoomDepartureTimeouts: MutableList<Int?> = java.util.Collections.synchronizedList(mutableListOf())

    @Volatile var failAll = false

    @Volatile var failDeleteRoom = false

    /** `createRoom` alone fails (`failAll` would also break the cleanup calls). */
    @Volatile var failCreateRoom = false

    @Volatile var failRemoveParticipant = false

    /** V1.9.363: runs inside every `removeParticipant` (a test advances its controlled clock here). */
    @Volatile var onRemoveParticipant: (() -> Unit)? = null

    /** V1.9.363: while set, `deleteRoom` / `listRooms` suspend on it (hanging LiveKit). */
    @Volatile var deleteRoomGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    @Volatile var listRoomsGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    /** V1.9.363: `sendDataTo` throws this (an unexpected, non-LiveKit exception). */
    @Volatile var sendDataToThrows: Exception? = null

    /** V1.9.95: every `sendData` call (room, topic, payload), in order. */
    val sentData: MutableList<Triple<String, String, ByteArray>> = java.util.Collections.synchronizedList(mutableListOf())

    @Volatile var failSendData = false

    /** V1.9.138: every `muteMicrophone` call (room, identity, track sid), in order. */
    val muted: MutableList<Triple<String, String, String>> = java.util.Collections.synchronizedList(mutableListOf())

    /** V1.9.138: every `updateParticipantPermission` call (room, identity, permission), in order. */
    val permissionUpdates: MutableList<Triple<String, String, LiveKitParticipantPermissionUpdate>> =
        java.util.Collections.synchronizedList(mutableListOf())

    /** V1.9.138: every `sendDataTo` call (room, topic, payload, destinations), in order. */
    val sentDataTo: MutableList<SentTo> = java.util.Collections.synchronizedList(mutableListOf())

    data class SentTo(
        val room: String,
        val topic: String,
        val payload: ByteArray,
        val destinations: List<String>,
    )

    /** V1.9.362: every `updateSubscriptions` call, in order. */
    val subscriptionCalls: MutableList<SubscriptionCall> = java.util.Collections.synchronizedList(mutableListOf())

    data class SubscriptionCall(
        val room: String,
        val identity: String,
        val trackSids: List<String>,
        val subscribe: Boolean,
    )

    @Volatile var failUpdateSubscriptions = false

    /** V1.9.363: decides per call whether it fails (and how); `null` = succeeds. */
    @Volatile var failUpdateSubscriptionsWith: ((SubscriptionCall) -> LiveKitAdminException?)? = null

    /** V1.9.363: the next N `updateSubscriptions` calls answer HTTP 429 (with `Retry-After` 1 s). */
    @Volatile var rateLimitNext = 0

    /** V1.9.363: while set, `listParticipants` / `updateSubscriptions` suspend on it (race and hang tests). */
    @Volatile var listParticipantsGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    @Volatile var updateSubscriptionsGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    /** V1.9.363: when set, [updateSubscriptionsGate] holds only the calls of this room. */
    @Volatile var updateSubscriptionsGateRoom: String? = null

    /** V1.9.363: how many calls are suspended on a gate right now (a test waits for it before it races something against them). */
    val gateWaiters =
        java.util.concurrent.atomic
            .AtomicInteger()

    /** V1.9.363: `listParticipants` alone fails with this. */
    @Volatile var failListParticipantsWith: LiveKitAdminException? = null

    /** V1.9.363: the order of the calls that matter for a switch-off (`sendDataTo`, `deleteRoom`). */
    val events: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())

    /** V1.9.363: what each listener is subscribed to after the calls so far: (room, identity) -> track sids. */
    val subscribed = java.util.concurrent.ConcurrentHashMap<Pair<String, String>, MutableSet<String>>()

    override suspend fun updateSubscriptions(
        room: String,
        identity: String,
        trackSids: List<String>,
        subscribe: Boolean,
    ) {
        if (updateSubscriptionsGateRoom == null || updateSubscriptionsGateRoom == room) {
            updateSubscriptionsGate?.let {
                gateWaiters.incrementAndGet()
                try {
                    it.await()
                } finally {
                    gateWaiters.decrementAndGet()
                }
            }
        }
        val call = SubscriptionCall(room = room, identity = identity, trackSids = trackSids, subscribe = subscribe)
        if (rateLimitNext > 0) {
            rateLimitNext--
            throw LiveKitAdminException(message = "simulated 429", httpStatus = 429, retryAfterMs = 1_000L)
        }
        failUpdateSubscriptionsWith?.invoke(call)?.let { throw it }
        if (failAll || failUpdateSubscriptions) throw LiveKitAdminException(message = "simulated LiveKit failure")
        require(trackSids.isNotEmpty()) { "an empty track list" }
        subscriptionCalls += call
        val set =
            subscribed.getOrPut(room to identity) {
                java.util.concurrent.ConcurrentHashMap
                    .newKeySet()
            }
        if (subscribe) set += trackSids else set -= trackSids.toSet()
    }

    @Volatile var failUpdatePermission = false

    @Volatile var failMute = false

    /** V1.9.365: every `muteCameraTrack` call (room, identity, track sid), in order. */
    val mutedCameras: MutableList<Triple<String, String, String>> = java.util.Collections.synchronizedList(mutableListOf())

    override suspend fun muteCameraTrack(
        room: String,
        identity: String,
        trackSid: String,
    ) {
        if (failAll || failMute) throw LiveKitAdminException(message = "simulated LiveKit failure")
        mutedCameras += Triple(room, identity, trackSid)
        tracks[room to identity] = tracks[room to identity].orEmpty().map { if (it.sid == trackSid) it.copy(muted = true) else it }
    }

    override suspend fun muteMicrophone(
        room: String,
        identity: String,
        trackSid: String,
    ) {
        if (failAll || failMute) throw LiveKitAdminException(message = "simulated LiveKit failure")
        muted += Triple(room, identity, trackSid)
        tracks[room to identity] = tracks[room to identity].orEmpty().map { if (it.sid == trackSid) it.copy(muted = true) else it }
    }

    /** Like LiveKit: replaces the WHOLE permission of a connected participant; an unknown participant is a failure. */
    override suspend fun updateParticipantPermission(
        room: String,
        identity: String,
        permission: LiveKitParticipantPermissionUpdate,
    ) {
        if (failAll || failUpdatePermission) throw LiveKitAdminException(message = "simulated LiveKit failure")
        if (live[room]?.contains(identity) != true) throw LiveKitAdminException(message = "participant not found")
        permissionUpdates += Triple(room, identity, permission)
        permissions[room to identity] =
            network.lapis.cloud.server.conference.LiveKitParticipantPermission(
                canPublish = permission.canPublish,
                canPublishData = permission.canPublishData,
                canSubscribe = permission.canSubscribe,
                canPublishSources = permission.canPublishSources,
            )
    }

    override suspend fun sendDataTo(
        room: String,
        topic: String,
        payload: ByteArray,
        destinationIdentities: List<String>,
    ) {
        sendDataToThrows?.let { throw it }
        if (failSendData || failAll) throw LiveKitAdminException(message = "simulated SendData failure")
        sentDataTo += SentTo(room = room, topic = topic, payload = payload, destinations = destinationIdentities)
        events += "sendDataTo"
    }

    override suspend fun sendData(
        room: String,
        topic: String,
        payload: ByteArray,
    ) {
        if (failSendData || failAll) throw LiveKitAdminException(message = "simulated SendData failure")
        sentData += Triple(room, topic, payload)
    }

    /** Milliseconds `createRoom` sleeps -- widens the race window of a concurrent open. */
    @Volatile var createDelayMillis = 0L

    override suspend fun createRoom(
        name: String,
        maxParticipants: Int,
        emptyTimeoutSeconds: Int,
        departureTimeoutSeconds: Int?,
    ): LiveKitRoomInfo {
        if (failAll || failCreateRoom) throw LiveKitAdminException(message = "simulated LiveKit failure")
        if (createDelayMillis > 0) kotlinx.coroutines.delay(createDelayMillis)
        createdRooms += name
        createRoomArgs += Triple(name, maxParticipants, emptyTimeoutSeconds)
        createRoomDepartureTimeouts += departureTimeoutSeconds
        val info = LiveKitRoomInfo(sid = "RM_$name", name = name, maxParticipants = maxParticipants)
        rooms[name] = info
        live.getOrPut(name) {
            java.util.concurrent.ConcurrentHashMap
                .newKeySet()
        }
        return info
    }

    override suspend fun deleteRoom(name: String) {
        deleteRoomGate?.await()
        if (failAll || failDeleteRoom) throw LiveKitAdminException(message = "simulated LiveKit failure")
        deletedRooms += name
        events += "deleteRoom"
        rooms.remove(name)
        live.remove(name)
    }

    override suspend fun listRooms(): List<LiveKitRoomInfo> {
        listRoomsGate?.await()
        if (failAll) throw LiveKitAdminException(message = "simulated LiveKit failure")
        return rooms.values.toList()
    }

    /** Runs once, right after the roster snapshot of the next `listParticipants` (something happening while the call is in flight). */
    var afterNextListSnapshot: (suspend () -> Unit)? = null

    override suspend fun listParticipants(room: String): List<LiveKitParticipantInfo> {
        listParticipantsGate?.let {
            gateWaiters.incrementAndGet()
            try {
                it.await()
            } finally {
                gateWaiters.decrementAndGet()
            }
        }
        failListParticipantsWith?.let { throw it }
        if (failAll) throw LiveKitAdminException(message = "simulated LiveKit failure")
        val snapshot =
            live[room].orEmpty().map {
                LiveKitParticipantInfo(
                    identity = it,
                    name = it,
                    permission = permissions[room to it],
                    tracks = tracks[room to it].orEmpty(),
                )
            }
        afterNextListSnapshot?.let {
            afterNextListSnapshot = null
            it()
        }
        return snapshot
    }

    override suspend fun removeParticipant(
        room: String,
        identity: String,
    ) {
        onRemoveParticipant?.invoke()
        if (failAll || failRemoveParticipant) throw LiveKitAdminException(message = "simulated LiveKit failure")
        removed += room to identity
        live[room]?.remove(identity)
        subscribed.remove(room to identity)
    }

    /** Grants LiveKit reports per connected (room, identity); absent = `null` permission like an unreported one. */
    val permissions =
        java.util.concurrent
            .ConcurrentHashMap<Pair<String, String>, network.lapis.cloud.server.conference.LiveKitParticipantPermission>()

    /** Tracks LiveKit reports per connected (room, identity) -- empty by default. */
    val tracks =
        java.util.concurrent
            .ConcurrentHashMap<Pair<String, String>, List<network.lapis.cloud.server.conference.LiveKitTrackInfo>>()

    /** Connects [identity] with the grants of its token (what a reconnect with an OLD token looks like). */
    fun connect(
        room: String,
        identity: String,
        canPublish: Boolean,
        canPublishData: Boolean,
    ) {
        connect(room = room, identity = identity)
        permissions[room to identity] =
            network.lapis.cloud.server.conference
                .LiveKitParticipantPermission(canPublish = canPublish, canPublishData = canPublishData)
    }

    fun connect(
        room: String,
        identity: String,
    ) {
        live
            .getOrPut(room) {
                java.util.concurrent.ConcurrentHashMap
                    .newKeySet()
            }.add(identity)
    }

    fun forgetParticipant(
        room: String,
        identity: String,
    ) {
        live[room]?.remove(identity)
    }

    fun hasRoom(name: String): Boolean = rooms.containsKey(name)

    fun forgetRoom(name: String) {
        rooms.remove(name)
        live.remove(name)
    }

    fun isConnected(
        room: String,
        identity: String,
    ): Boolean = live[room]?.contains(identity) == true
}

/** Every throttle and the moderation state of one test, constructed ONCE (the service is built per request, see its KDoc). */
internal class EncounterRig(
    val liveKit: FakeEncounterLiveKit = FakeEncounterLiveKit(),
    val config: ConferenceConfig = ENCOUNTER_CONFIG,
    val moderationState: EncounterModerationState = EncounterModerationState(),
    /** V1.9.95: the in-memory blessing throttle -- ONE per test. */
    val blessingState: EncounterBlessingState = EncounterBlessingState(),
    /** V1.9.96: the in-memory bell throttle -- ONE per test. */
    val bellState: EncounterBellState = EncounterBellState(),
    /** V1.9.79: the in-memory seat plan -- ONE per test, like the moderation state. */
    val seatState: EncounterSeatState = EncounterSeatState(),
    /** V1.9.166: the in-memory grid map -- ONE per test; the clock is injectable so that tests need no sleeping. */
    val mapClock: kotlin.time.TestTimeSource = kotlin.time.TestTimeSource(),
    /** V1.9.79: `null` = as permissive as every other throttle; a test of the 1-per-second throttle passes its own. */
    seatLimiterOverride: FederationInboxRateLimiter? = null,
    /** V1.9.80: the in-memory table plan -- ONE per test. */
    val tableState: EncounterTableState = EncounterTableState(),
    /** V1.9.80: `null` = permissive; a throttle test passes its own. */
    tableLimiterOverride: FederationInboxRateLimiter? = null,
    tableTokenLimiterOverride: FederationInboxRateLimiter? = null,
    /** V1.9.138: the floor clock -- tests advance it instead of sleeping. */
    val floorTime: kotlin.time.TestTimeSource = kotlin.time.TestTimeSource(),
    /** V1.9.138: `null` = permissive; the throttle tests pass their own. */
    floorLimiterOverride: FederationInboxRateLimiter? = null,
    floorBurstLimiterOverride: FederationInboxRateLimiter? = null,
    /** V1.9.362: the proximity audio instance switch; default OFF like production. */
    val proximityConfig: EncounterProximityConfig = EncounterProximityConfig(enabled = false),
    /** V1.9.365: the video bubble instance switch; default OFF like production (no test, compose file or example environment ever sets it to true outside a test body). */
    val videoConfig: EncounterVideoBubbleConfig = EncounterVideoBubbleConfig(enabled = false),
    private val limiter: () -> FederationInboxRateLimiter = { FederationInboxRateLimiter(maxRequests = 1_000, window = 1.minutes) },
) {
    /** V1.9.76: the entry notice -- ONE state and ONE fake mailer per test, like the moderation state. */
    val entryMailer = FakeEncounterEntryNoticeMailer()
    val entryState = EncounterEntryNoticeState()
    val entryNotifier = EncounterEntryNotifier(state = entryState, mailer = entryMailer)

    /** V1.9.138: ONE floor state and ONE enforcer per test (no background ticker -- tests call `tick()`), the sleeper does not sleep. */
    val floorState = EncounterFloorState(timeSource = floorTime)
    val floorEnforcer =
        EncounterFloorEnforcer(liveKit = liveKit, floorState = floorState, liveKitEnabled = true, sleeper = { })

    private val list = limiter()
    private val enter = limiter()
    private val leave = limiter()
    private val openClose = limiter()
    private val moderation = limiter()
    private val configLimiter = limiter()
    private val seatLimiter = seatLimiterOverride ?: limiter()
    private val tableLimiter = tableLimiterOverride ?: limiter()
    private val tableTokenLimiter = tableTokenLimiterOverride ?: limiter()
    private val floorLimiter = floorLimiterOverride ?: limiter()
    private val floorBurstLimiter = floorBurstLimiterOverride ?: limiter()
    private val floorStateLimiter = limiter()
    private val mapEnterLimiter = limiter()
    private val mapMoveLimiter = limiter()
    private val mapSnapshotLimiter = limiter()
    private val knockLimiter = limiter()
    private val knockStateLimiter = limiter()

    /** V1.9.366: ONE knock state and ONE counter set per test; a test moves the clock of the knock state with [knockClockOffset]. */
    @Volatile var knockClockOffset: kotlin.time.Duration = kotlin.time.Duration.ZERO
    val knockState =
        EncounterKnockState(clock = {
            kotlin.time.Clock.System
                .now() + knockClockOffset
        })
    val knockStats = EncounterKnockStats()

    /** V1.9.166: ONE map state per test; its token-bucket clock is [mapClock]. */
    private val mapClockOrigin = mapClock.markNow()
    val mapState = EncounterMapState(monoMs = { mapClockOrigin.elapsedNow().inWholeMilliseconds })

    /** V1.9.362: ONE proximity state, planner (injected clock = [mapClock]) and coordinator per test (no background ticker -- tests call `tick()`). */
    val proximityState = EncounterProximityState(roomSecret = ByteArray(32) { it.toByte() })
    val proximityPlanner = EncounterProximityPlanner(monoMs = { mapClockOrigin.elapsedNow().inWholeMilliseconds })
    val proximityCoordinator =
        EncounterProximityCoordinator(
            liveKit = liveKit,
            mapState = mapState,
            tableState = tableState,
            moderationState = moderationState,
            proximityState = proximityState,
            planner = proximityPlanner,
            liveKitEnabled = true,
            instanceEnabled = proximityConfig.enabled,
            listEveryTicks = 1,
        )
    private val proximityTokenLimiter = limiter()

    /** V1.9.143: what the service asked the pulpit-recording engine to do (it stops nothing here). */
    val pulpitRecording = RecordingControlSpy()

    fun service(
        call: ApplicationCall,
        config: ConferenceConfig = this.config,
    ) = EncounterSpaceService(
        call = call,
        liveKitAdminClient = liveKit,
        moderationState = moderationState,
        blessingState = blessingState,
        bellState = bellState,
        floorState = floorState,
        floorEnforcer = floorEnforcer,
        pulpitRecording = pulpitRecording,
        seatState = seatState,
        tableState = tableState,
        entryNotifier = entryNotifier,
        listRateLimiter = list,
        enterRateLimiter = enter,
        leaveRateLimiter = leave,
        openCloseRateLimiter = openClose,
        moderationRateLimiter = moderation,
        configRateLimiter = configLimiter,
        seatRateLimiter = seatLimiter,
        tableRateLimiter = tableLimiter,
        tableTokenRateLimiter = tableTokenLimiter,
        floorRateLimiter = floorLimiter,
        floorBurstRateLimiter = floorBurstLimiter,
        floorStateRateLimiter = floorStateLimiter,
        mapState = mapState,
        mapEnterRateLimiter = mapEnterLimiter,
        mapMoveRateLimiter = mapMoveLimiter,
        mapSnapshotRateLimiter = mapSnapshotLimiter,
        proximityConfig = proximityConfig,
        proximityRuntime = proximityState,
        proximityCoordinator = proximityCoordinator,
        proximityTokenRateLimiter = proximityTokenLimiter,
        knockState = knockState,
        knockStats = knockStats,
        knockRateLimiter = knockLimiter,
        knockStateRateLimiter = knockStateLimiter,
        videoConfig = videoConfig,
        config = config,
    )

    /** Runs [block] as [member] against a fresh [EncounterSpaceService] inside the test application behind [client]. */
    suspend fun <T> asMember(
        client: HttpClient,
        member: Uuid,
        block: suspend (EncounterSpaceService) -> T,
    ): Result<T> = client.runAs(member = member) { call -> block(service(call = call)) }
}

private val pendingActions = ConcurrentHashMap<String, suspend (ApplicationCall) -> Any?>()
private val finishedActions = ConcurrentHashMap<String, Result<Any?>>()

/** One test application with a single `/run` route that executes an action registered by [runAs] with the request's [ApplicationCall]. */
internal fun encounterApp(block: suspend ApplicationTestBuilder.() -> Unit) {
    testApplication {
        application {
            routing {
                post("/run") {
                    val id = call.request.headers["X-Action"]!!
                    val action = pendingActions.remove(id)!!
                    finishedActions[id] = runCatching { action(call) }
                    call.respondText("ok")
                }
            }
        }
        block()
    }
}

/** Executes [block] with the [ApplicationCall] of an authenticated (trusted-header test mode) request made as [member]. */
@Suppress("UNCHECKED_CAST")
internal suspend fun <T> HttpClient.runAs(
    member: Uuid,
    block: suspend (ApplicationCall) -> T,
): Result<T> {
    val id = Uuid.random().toString()
    pendingActions[id] = block
    post("/run") {
        header("X-Member-Id", member.toString())
        header("X-Action", id)
    }
    return finishedActions.remove(id) as Result<T>
}

internal inline fun <reified E : Throwable> Result<*>.failure(): E {
    val e = exceptionOrNull() ?: error("expected ${E::class.simpleName} but the call succeeded with ${getOrNull()}")
    check(e is E) { "expected ${E::class.simpleName} but got $e" }
    return e
}

/** Rows a test created, deleted in foreign-key order by [cleanUp]. */
internal class EncounterFixtures {
    val memberIds = mutableListOf<Uuid>()
    val spaceIds = mutableListOf<Uuid>()

    fun createMember(
        status: MemberStatus = MemberStatus.ACTIVE,
        role: AccountRole = AccountRole.MEMBER,
        name: String = "Begegnungsraum Testmitglied",
    ): Uuid {
        val id = Uuid.random()
        transaction {
            MemberTable.insert {
                it[MemberTable.id] = id
                it[displayName] = "$name ${id.toString().take(8)}"
                it[email] = "encounter-$id@example.org"
                it[MemberTable.status] = status
                it[joinedAt] = LocalDate(2026, 1, 1)
                it[membershipTierId] = null
                if (status == MemberStatus.FRIEND) it[friendSince] = LocalDate(2026, 1, 1)
            }
            AccountTable.insert {
                it[AccountTable.id] = Uuid.random()
                it[memberId] = id
                it.legacyAccountRole(role = role)
            }
        }
        memberIds += id
        return id
    }

    /** Inserts a space directly (the service's own create path is tested separately). */
    fun createSpace(
        createdBy: Uuid,
        title: String = "Gottesdienst",
        guestPolicy: EncounterGuestPolicy = EncounterGuestPolicy.MEMBERS_ONLY,
        maxParticipants: Int? = null,
        archived: Boolean = false,
        profile: EncounterProfile = EncounterProfile.CHURCH_SERVICE,
        reactions: List<EncounterReactionOption> = EncounterReactionOption.defaultsFor(profile),
        notifyMode: EncounterNotifyMode = EncounterNotifyMode.NONE,
        tablesEnabled: Boolean = false,
        tableCount: Int = 4,
        tableSeats: Int = 6,
        pulpitRecordingAllowed: Boolean = false,
        roomLayout: EncounterRoomLayout = defaultRoomLayout(profile),
        mapEnabled: Boolean = false,
        videoBubblesEnabled: Boolean = false,
        knockingEnabled: Boolean = false,
    ): Uuid {
        val id = Uuid.random()
        val now = DbClock.nowLocalDateTime()
        transaction {
            EncounterSpaceTable.insert {
                it[EncounterSpaceTable.id] = id
                it[EncounterSpaceTable.title] = title
                it[description] = ""
                it[themeKey] = "CHURCH"
                it[EncounterSpaceTable.profile] = profile.name
                it[EncounterSpaceTable.roomLayout] = roomLayout.name
                it[reactionSet] = reactionSetCsv(reactions)
                it[EncounterSpaceTable.notifyMode] = notifyMode.name
                it[EncounterSpaceTable.tablesEnabled] = tablesEnabled
                it[EncounterSpaceTable.tableCount] = tableCount.toShort()
                it[EncounterSpaceTable.tableSeats] = tableSeats.toShort()
                it[mode] = "SERVICE"
                it[EncounterSpaceTable.guestPolicy] = guestPolicy.name
                it[EncounterSpaceTable.pulpitRecordingAllowed] = pulpitRecordingAllowed
                it[EncounterSpaceTable.mapEnabled] = mapEnabled
                it[EncounterSpaceTable.videoBubblesEnabled] = videoBubblesEnabled
                it[EncounterSpaceTable.knockingEnabled] = knockingEnabled
                it[EncounterSpaceTable.maxParticipants] = maxParticipants
                it[closedNotice] = null
                it[createdAt] = now
                it[createdByMemberId] = createdBy
                it[updatedAt] = null
                it[archivedAt] = if (archived) now else null
            }
        }
        spaceIds += id
        return id
    }

    fun setRole(
        spaceId: Uuid,
        memberId: Uuid,
        role: EncounterSpaceRole,
    ) {
        transaction {
            EncounterSpaceRoleTable.insert {
                it[EncounterSpaceRoleTable.spaceId] = spaceId
                it[EncounterSpaceRoleTable.memberId] = memberId
                it[EncounterSpaceRoleTable.role] = role.name
            }
        }
    }

    fun setStatus(
        memberId: Uuid,
        status: MemberStatus,
    ) {
        transaction { MemberTable.update({ MemberTable.id eq memberId }) { it[MemberTable.status] = status } }
    }

    fun sessionRoomIds(spaceId: Uuid): List<Uuid> =
        transaction {
            ConferenceRoomTable.selectAll().where { ConferenceRoomTable.encounterSpaceId eq spaceId }.map { it[ConferenceRoomTable.id] }
        }

    fun openSessionRoom(spaceId: Uuid): Uuid? =
        transaction {
            ConferenceRoomTable
                .selectAll()
                .where { (ConferenceRoomTable.encounterSpaceId eq spaceId) and ConferenceRoomTable.endedAt.isNull() }
                .map { it[ConferenceRoomTable.id] }
                .singleOrNull()
        }

    fun livekitName(roomId: Uuid): String =
        transaction {
            ConferenceRoomTable.selectAll().where { ConferenceRoomTable.id eq roomId }.single()[ConferenceRoomTable.livekitRoomName]
        }

    /** Inserts a session room + a presence row directly, as `openSpace`/`enterSpace` would have left them. */
    fun insertSession(
        spaceId: Uuid,
        openedBy: Uuid,
        endedAt: LocalDateTime? = null,
        createdAt: LocalDateTime = DbClock.nowLocalDateTime(),
    ): Uuid {
        val roomId = Uuid.random()
        transaction {
            ConferenceRoomTable.insert {
                it[ConferenceRoomTable.id] = roomId
                it[title] = "Sitzung"
                it[description] = ""
                it[livekitRoomName] = "lc-$roomId"
                it[createdByMemberId] = openedBy
                it[ConferenceRoomTable.createdAt] = createdAt
                it[ConferenceRoomTable.endedAt] = endedAt
                it[maxParticipants] = 25
                it[allowFederationGuests] = false
                it[encounterSpaceId] = spaceId
            }
        }
        return roomId
    }

    fun insertParticipation(
        roomId: Uuid,
        memberId: Uuid,
        joinedAt: LocalDateTime = DbClock.nowLocalDateTime(),
    ) {
        transaction {
            ConferenceParticipationTable.insert {
                it[ConferenceParticipationTable.id] = Uuid.random()
                it[ConferenceParticipationTable.roomId] = roomId
                it[ConferenceParticipationTable.memberId] = memberId
                it[role] = network.lapis.cloud.shared.domain.ConferenceRole.PARTICIPANT
                it[ConferenceParticipationTable.joinedAt] = joinedAt
                it[leftAt] = null
            }
        }
    }

    /** Removes one presence row directly (what the poller or a crashed client leaves behind). */
    fun deleteParticipation(
        roomId: Uuid,
        memberId: Uuid,
    ) {
        transaction {
            ConferenceParticipationTable.deleteWhere {
                (ConferenceParticipationTable.roomId eq roomId) and (ConferenceParticipationTable.memberId eq memberId)
            }
        }
    }

    fun participationCount(roomId: Uuid): Long =
        transaction { ConferenceParticipationTable.selectAll().where { ConferenceParticipationTable.roomId eq roomId }.count() }

    fun auditCount(): Long = transaction { AuditLogEntryTable.selectAll().count() }

    fun cleanUp() {
        if (memberIds.isEmpty() && spaceIds.isEmpty()) return
        transaction {
            AuditLogEntryTable.update({ AuditLogEntryTable.actorMemberId inList memberIds }) { it[actorMemberId] = null }
            val roomIds =
                ConferenceRoomTable
                    .selectAll()
                    .where {
                        (ConferenceRoomTable.encounterSpaceId inList spaceIds) or
                            (ConferenceRoomTable.createdByMemberId inList memberIds)
                    }.map { it[ConferenceRoomTable.id] }
            ConferenceGuestConsentAcknowledgmentTable.deleteWhere {
                (ConferenceGuestConsentAcknowledgmentTable.roomId inList roomIds) or
                    (ConferenceGuestConsentAcknowledgmentTable.memberId inList memberIds)
            }
            ConferenceParticipationTable.deleteWhere {
                (ConferenceParticipationTable.roomId inList roomIds) or (ConferenceParticipationTable.memberId inList memberIds)
            }
            ConferenceRoomTable.deleteWhere { ConferenceRoomTable.id inList roomIds }
            EncounterSpaceRoleTable.deleteWhere {
                (EncounterSpaceRoleTable.spaceId inList spaceIds) or (EncounterSpaceRoleTable.memberId inList memberIds)
            }
            EncounterConsentAcknowledgmentTable.deleteWhere { EncounterConsentAcknowledgmentTable.memberId inList memberIds }
            // V1.9.143: stored pulpit recordings of these spaces (marker, versions, document) go before the spaces
            val recordingDocuments =
                network.lapis.cloud.server.db.generated.PulpitRecordingDocumentTable
                    .selectAll()
                    .where { network.lapis.cloud.server.db.generated.PulpitRecordingDocumentTable.spaceId inList spaceIds }
                    .map { it[network.lapis.cloud.server.db.generated.PulpitRecordingDocumentTable.documentId] }
            network.lapis.cloud.server.db.generated.PulpitRecordingDocumentTable.deleteWhere {
                network.lapis.cloud.server.db.generated.PulpitRecordingDocumentTable.spaceId inList spaceIds
            }
            network.lapis.cloud.server.db.generated.DocumentVersionTable.deleteWhere {
                network.lapis.cloud.server.db.generated.DocumentVersionTable.documentId inList recordingDocuments
            }
            network.lapis.cloud.server.db.generated.DocumentTable.deleteWhere {
                network.lapis.cloud.server.db.generated.DocumentTable.id inList recordingDocuments
            }
            EncounterSpaceTable.deleteWhere {
                (EncounterSpaceTable.id inList spaceIds) or
                    (EncounterSpaceTable.createdByMemberId inList memberIds)
            }
            AccountTable.deleteWhere { AccountTable.memberId inList memberIds }
            MemberStatusHistoryTable.deleteWhere { MemberStatusHistoryTable.memberId inList memberIds }
            MemberTable.deleteWhere { MemberTable.id inList memberIds }
        }
    }
}

/** The `video` grant of a LiveKit join token (the signature is verified by `LiveKitAccessTokenTest`, not here). */
internal fun videoGrantOf(jwt: String): Map<String, Any> =
    com.nimbusds.jwt.SignedJWT
        .parse(jwt)
        .jwtClaimsSet
        .getJSONObjectClaim("video")

/** The token's lifetime in seconds (`exp - nbf`). */
internal fun tokenLifetimeSeconds(jwt: String): Long {
    val claims =
        com.nimbusds.jwt.SignedJWT
            .parse(jwt)
            .jwtClaimsSet
    return (claims.expirationTime.time - claims.notBeforeTime.time) / 1000
}

/** The audit entries of an encounter space, oldest first, as (action, after-snapshot, actor). */
internal fun auditEntriesOf(spaceId: Uuid): List<Triple<String, String?, Uuid?>> =
    transaction {
        AuditLogEntryTable
            .selectAll()
            .where {
                (AuditLogEntryTable.entityId eq spaceId) and
                    (AuditLogEntryTable.entityType eq network.lapis.cloud.shared.domain.AuditEntityType.ENCOUNTER_SPACE)
            }.orderBy(AuditLogEntryTable.sequenceNumber)
            .map { Triple(it[AuditLogEntryTable.action].name, it[AuditLogEntryTable.afterSnapshot], it[AuditLogEntryTable.actorMemberId]) }
    }

/** Runs [block] with a logback appender on the root logger and returns every formatted message logged meanwhile (V1.9.166 privacy tests). */
internal suspend fun captureLogs(block: suspend () -> Unit): List<String> {
    val root = org.slf4j.LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as ch.qos.logback.classic.Logger
    val appender =
        ch.qos.logback.core.read
            .ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>()
    appender.start()
    root.addAppender(appender)
    try {
        block()
    } finally {
        root.detachAppender(appender)
    }
    return appender.list.map { it.formattedMessage }
}
