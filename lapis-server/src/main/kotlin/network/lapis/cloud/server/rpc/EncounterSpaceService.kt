package network.lapis.cloud.server.rpc

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.CancellationException
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.toLocalDateTime
import network.lapis.cloud.server.agreementtexts.AgreementMarkdown
import network.lapis.cloud.server.agreementtexts.AgreementTextResolver
import network.lapis.cloud.server.agreementtexts.EncounterConsentLabels
import network.lapis.cloud.server.audit.AuditLogRecorder
import network.lapis.cloud.server.conference.ConferenceConfig
import network.lapis.cloud.server.conference.LiveKitAccessToken
import network.lapis.cloud.server.conference.LiveKitAdminClient
import network.lapis.cloud.server.conference.LiveKitAdminException
import network.lapis.cloud.server.conference.TurnCredentialMinter
import network.lapis.cloud.server.conference.encounterFloorPermission
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.AccountTable
import network.lapis.cloud.server.db.generated.ConferenceParticipationTable
import network.lapis.cloud.server.db.generated.ConferenceRoomTable
import network.lapis.cloud.server.db.generated.EncounterConsentAcknowledgmentTable
import network.lapis.cloud.server.db.generated.EncounterSpaceRoleTable
import network.lapis.cloud.server.db.generated.EncounterSpaceTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.isUniqueViolation
import network.lapis.cloud.server.db.withSavepoint
import network.lapis.cloud.server.encounter.EncounterBellState
import network.lapis.cloud.server.encounter.EncounterBlessingState
import network.lapis.cloud.server.encounter.EncounterConsentText
import network.lapis.cloud.server.encounter.EncounterEntryNotifier
import network.lapis.cloud.server.encounter.EncounterFloorEnforcer
import network.lapis.cloud.server.encounter.EncounterFloorState
import network.lapis.cloud.server.encounter.EncounterKnockState
import network.lapis.cloud.server.encounter.EncounterKnockStats
import network.lapis.cloud.server.encounter.EncounterMapState
import network.lapis.cloud.server.encounter.EncounterModerationState
import network.lapis.cloud.server.encounter.EncounterProximityAnnouncer
import network.lapis.cloud.server.encounter.EncounterProximityConfig
import network.lapis.cloud.server.encounter.EncounterProximityCoordinator
import network.lapis.cloud.server.encounter.EncounterProximityState
import network.lapis.cloud.server.encounter.EncounterRoles
import network.lapis.cloud.server.encounter.EncounterSeatState
import network.lapis.cloud.server.encounter.EncounterSessionTeardown
import network.lapis.cloud.server.encounter.EncounterSessions
import network.lapis.cloud.server.encounter.EncounterSpaceViews
import network.lapis.cloud.server.encounter.EncounterTableRooms
import network.lapis.cloud.server.encounter.EncounterTableState
import network.lapis.cloud.server.encounter.EncounterVideoBubbleConfig
import network.lapis.cloud.server.encounter.PulpitRecordingControl
import network.lapis.cloud.server.encounter.PulpitStopReason
import network.lapis.cloud.server.encounter.ResolvedEncounterConsent
import network.lapis.cloud.server.encounter.RevokeReason
import network.lapis.cloud.server.encounter.effectiveMaxParticipants
import network.lapis.cloud.server.encounter.encounterConsentFor
import network.lapis.cloud.server.encounter.notifyModeOf
import network.lapis.cloud.server.encounter.parseReactionSet
import network.lapis.cloud.server.encounter.profileOf
import network.lapis.cloud.server.encounter.reactionSetCsv
import network.lapis.cloud.server.encounter.roomLayoutOf
import network.lapis.cloud.server.encounter.storedTablesOf
import network.lapis.cloud.server.encounter.tablesOf
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.security.AccountRights
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.security.isPrivileged
import network.lapis.cloud.server.security.resolveCurrentMember
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.server.time.ServerClock
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.AgreementTextFormat
import network.lapis.cloud.shared.domain.AgreementTextKind
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.ConferenceJoinTokenDto
import network.lapis.cloud.shared.domain.ConferenceRole
import network.lapis.cloud.shared.domain.ConferenceTurnServer
import network.lapis.cloud.shared.domain.ENCOUNTER_BELL_PAYLOAD
import network.lapis.cloud.shared.domain.ENCOUNTER_BELL_TOPIC
import network.lapis.cloud.shared.domain.ENCOUNTER_BLESSING_PAYLOAD
import network.lapis.cloud.shared.domain.ENCOUNTER_BLESSING_TOPIC
import network.lapis.cloud.shared.domain.ENCOUNTER_FLOOR_EXTEND_STEPS
import network.lapis.cloud.shared.domain.ENCOUNTER_FLOOR_MAX_TOTAL_SECONDS
import network.lapis.cloud.shared.domain.ENCOUNTER_PROXIMITY_FADE_GRACE_MS
import network.lapis.cloud.shared.domain.ENCOUNTER_SEAT_MAX
import network.lapis.cloud.shared.domain.ENCOUNTER_TABLE_MAX_COUNT
import network.lapis.cloud.shared.domain.ENCOUNTER_TABLE_MAX_SEATS
import network.lapis.cloud.shared.domain.ENCOUNTER_TABLE_MIN_SEATS
import network.lapis.cloud.shared.domain.ENCOUNTER_TABLE_QUIET_MINUTES
import network.lapis.cloud.shared.domain.ENCOUNTER_VIDEO_BUBBLE_ROOM_MAX_PARTICIPANTS
import network.lapis.cloud.shared.domain.EncounterConsentDisclaimerDto
import network.lapis.cloud.shared.domain.EncounterConsentInput
import network.lapis.cloud.shared.domain.EncounterConsentLayout
import network.lapis.cloud.shared.domain.EncounterEntryDto
import network.lapis.cloud.shared.domain.EncounterEntryInfoDto
import network.lapis.cloud.shared.domain.EncounterFloorDto
import network.lapis.cloud.shared.domain.EncounterGuestPolicy
import network.lapis.cloud.shared.domain.EncounterKnockAnswerDto
import network.lapis.cloud.shared.domain.EncounterKnockIncomingDto
import network.lapis.cloud.shared.domain.EncounterKnockOutcome
import network.lapis.cloud.shared.domain.EncounterKnockOwnDto
import network.lapis.cloud.shared.domain.EncounterKnockReply
import network.lapis.cloud.shared.domain.EncounterKnockStateDto
import network.lapis.cloud.shared.domain.EncounterKnockStatus
import network.lapis.cloud.shared.domain.EncounterMapAnchor
import network.lapis.cloud.shared.domain.EncounterMapFacing
import network.lapis.cloud.shared.domain.EncounterMapSelfDto
import network.lapis.cloud.shared.domain.EncounterMapSnapshotDto
import network.lapis.cloud.shared.domain.EncounterNotifyMode
import network.lapis.cloud.shared.domain.EncounterPresenceRole
import network.lapis.cloud.shared.domain.EncounterPresentDto
import network.lapis.cloud.shared.domain.EncounterProfile
import network.lapis.cloud.shared.domain.EncounterProximityStateDto
import network.lapis.cloud.shared.domain.EncounterProximityTokenDto
import network.lapis.cloud.shared.domain.EncounterReactionOption
import network.lapis.cloud.shared.domain.EncounterRoomLayout
import network.lapis.cloud.shared.domain.EncounterSpaceDto
import network.lapis.cloud.shared.domain.EncounterSpaceInput
import network.lapis.cloud.shared.domain.EncounterSpaceMode
import network.lapis.cloud.shared.domain.EncounterSpaceRole
import network.lapis.cloud.shared.domain.EncounterSpaceRoleAssignmentInput
import network.lapis.cloud.shared.domain.EncounterSpaceRoleDto
import network.lapis.cloud.shared.domain.EncounterTableDto
import network.lapis.cloud.shared.domain.EncounterTableTokenAnswer
import network.lapis.cloud.shared.domain.EncounterTableTokenDto
import network.lapis.cloud.shared.domain.EncounterTablesConfig
import network.lapis.cloud.shared.domain.EncounterTheme
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.MemberStatusSets
import network.lapis.cloud.shared.domain.allowedFor
import network.lapis.cloud.shared.domain.defaultRoomLayout
import network.lapis.cloud.shared.domain.encounterMapInitials
import network.lapis.cloud.shared.domain.encounterMapWireInitials
import network.lapis.cloud.shared.domain.encounterSeatCapacity
import network.lapis.cloud.shared.rpc.BadRequestException
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.ForbiddenException
import network.lapis.cloud.shared.rpc.IEncounterSpaceService
import network.lapis.cloud.shared.rpc.KnockRequiredException
import network.lapis.cloud.shared.rpc.NotFoundException
import network.lapis.cloud.shared.rpc.ServiceBusyException
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

// Privacy rule of this file (Art. 9 GDPR): never log a member id, identity or display name together with a space or room id above DEBUG.
private val logger = KotlinLogging.logger {}

/** LiveKit `empty_timeout` of an encounter room: a pulpit that is briefly empty (a break) must not tear the session down. */
internal const val ENCOUNTER_EMPTY_TIMEOUT_SECONDS = 1800

/**
 * LiveKit `departure_timeout` of an encounter room. `empty_timeout` only covers a room nobody has joined yet; once
 * someone has joined and the last participant leaves, LiveKit closes the room after `departure_timeout` (default 20 s).
 * Without this, a pulpit that tests audio and disconnects would lose the room before the congregation arrives.
 */
internal const val ENCOUNTER_DEPARTURE_TIMEOUT_SECONDS = 1800

/** Slots of a session that are kept free for office holders, so a full congregation can never lock the pulpit out. */
internal const val ENCOUNTER_OFFICER_RESERVED_SLOTS = 2

/** The epoch the state answer carries while the function is off (opaque, never a room name). */
private const val NO_EPOCH = "0"

private const val MAX_TITLE_LENGTH = 200

/** How long a person sent back to the plenum by a moderator stays away from the tables. */
private const val ENCOUNTER_TABLE_PLENUM_BAN_SECONDS = 120
private const val MAX_DESCRIPTION_LENGTH = 1000
private const val MAX_NOTICE_LENGTH = 200
private const val MAX_ROLE_ASSIGNMENTS = 20
private val MAX_REACTION_OPTIONS = EncounterReactionOption.entries.size
private const val MAX_LIST_RESULTS = 200
private const val MIN_SPACE_PARTICIPANTS = 2

/** V1.9.80: a table token only has to survive the connect; LiveKit refreshes it itself afterwards (so it is NOT a revocation, see EncounterTableState). */
private const val TABLE_TOKEN_TTL_SECONDS = 30L

/** How often a table token is minted again when the table rotated while it was minted. */
private const val TABLE_TOKEN_MINT_ATTEMPTS = 3

/** BOARD/ADMIN, the two roles [network.lapis.cloud.server.security.isPrivileged] treats as privileged. */
private val PRIVILEGED_ACCOUNT_ROLES = listOf(AccountRole.BOARD, AccountRole.ADMIN)

/** The conflict thrown by every call that needs an open session while the space is closed. */
private const val SPACE_CLOSED_MESSAGE = "The encounter space is not open"

/**
 * Welle V1.9.61 "Begegnungsraum" (B1) -- see [IEncounterSpaceService] KDoc for the access matrix and
 * `docs/architecture/encounter-space.adoc` for the architecture and the Art. 9 GDPR decisions. Summary of the rules this class enforces:
 *
 * - **Lock order** (every writer, no exception): (1) `encounter_space FOR UPDATE`, (2) `conference_room FOR UPDATE`, (3) the caller's
 *   status is READ without a lock, (4) inserts/deletes, (5) [AuditLogRecorder.record] LAST. Never `FOR UPDATE` on `member`.
 * - **External calls never inside `transaction {}`** (LiveKit admin calls, token minting): the usual prepare / act / re-verify shape of
 *   [ConferenceService.joinRoom], with the space AND room rows re-locked and the authorization re-derived in the final transaction.
 * - **No lasting attendance trace**: the participation row exists only while the person is present (deleted on leave, on close, by the
 *   poller). The audit log only receives configuration changes and open/close with the office holder as actor -- never entering,
 *   leaving, presence, removing or silencing.
 * - **Listen-only congregation**: only an ACTIVE PULPIT/STEWARD office holder receives a token with `canPublish = true`.
 *
 * - **Entry notice (V1.9.76)**: when a person WITHOUT an office is newly admitted, [entryNotifier] may send the office holders an
 *   anonymous e-mail -- called only AFTER the entry transaction committed, never throwing, never writing a trace.
 *
 * Constructed per RPC request (see `Application.module`'s `registerService`), therefore EVERY throttle, [moderationState], [blessingState], [bellState] and
 * [entryNotifier] are constructor parameters WITHOUT a default and come from module-scoped singletons -- a default would silently give
 * every request a fresh, empty limiter or notice state (the lesson of `conferenceMeetingBindRateLimiter`).
 */
class EncounterSpaceService(
    private val call: ApplicationCall,
    private val liveKitAdminClient: LiveKitAdminClient,
    private val moderationState: EncounterModerationState,
    private val seatState: EncounterSeatState,
    private val tableState: EncounterTableState,
    private val entryNotifier: EncounterEntryNotifier,
    private val blessingState: EncounterBlessingState,
    private val bellState: EncounterBellState,
    private val floorState: EncounterFloorState,
    private val floorEnforcer: EncounterFloorEnforcer,
    /** V1.9.143: stops a running pulpit recording when its preconditions go away (room closed, option off, floor granted, office changed). */
    private val pulpitRecording: PulpitRecordingControl,
    private val listRateLimiter: FederationInboxRateLimiter,
    private val enterRateLimiter: FederationInboxRateLimiter,
    private val leaveRateLimiter: FederationInboxRateLimiter,
    private val openCloseRateLimiter: FederationInboxRateLimiter,
    private val moderationRateLimiter: FederationInboxRateLimiter,
    private val configRateLimiter: FederationInboxRateLimiter,
    private val seatRateLimiter: FederationInboxRateLimiter,
    private val tableRateLimiter: FederationInboxRateLimiter,
    private val tableTokenRateLimiter: FederationInboxRateLimiter,
    private val floorRateLimiter: FederationInboxRateLimiter,
    private val floorBurstRateLimiter: FederationInboxRateLimiter,
    private val floorStateRateLimiter: FederationInboxRateLimiter,
    /** V1.9.166: the in-memory grid map -- positions exist nowhere else. */
    private val mapState: EncounterMapState,
    private val mapEnterRateLimiter: FederationInboxRateLimiter,
    /** Outer flood brake of the steps (the real pace limit is the token bucket inside [EncounterMapState]). */
    private val mapMoveRateLimiter: FederationInboxRateLimiter,
    private val mapSnapshotRateLimiter: FederationInboxRateLimiter,
    /** V1.9.362: the instance switch, the memory-only state and the coordinator of proximity audio -- singletons, like every state above. */
    private val proximityConfig: EncounterProximityConfig,
    private val proximityRuntime: EncounterProximityState,
    private val proximityCoordinator: EncounterProximityCoordinator,
    private val proximityTokenRateLimiter: FederationInboxRateLimiter,
    /** V1.9.366: the memory-only knock state, its four anonymous counters and the throttles -- singletons (a default would give every request an empty state). */
    private val knockState: EncounterKnockState,
    private val knockStats: EncounterKnockStats,
    private val knockRateLimiter: FederationInboxRateLimiter,
    private val knockStateRateLimiter: FederationInboxRateLimiter,
    /** V1.9.365: the instance switch of the voluntary video bubble at tables (default OFF). */
    private val videoConfig: EncounterVideoBubbleConfig = EncounterVideoBubbleConfig(enabled = false),
    private val config: ConferenceConfig = ConferenceConfig.load(),
) : IEncounterSpaceService {
    // ── Reads ─────────────────────────────────────────────────────────────

    override suspend fun listSpaces(): List<EncounterSpaceDto> {
        val current = resolveCurrentMember(call)
        requireWithinRate(limiter = listRateLimiter, memberId = current.memberId)
        return transaction {
            val status = requireConferenceEligibleMembership(memberId = current.memberId)
            val rows =
                EncounterSpaceTable
                    .selectAll()
                    .orderBy(EncounterSpaceTable.createdAt, SortOrder.DESC)
                    .limit(MAX_LIST_RESULTS)
                    .filter { isListable(row = it, current = current, status = status) }
            EncounterSpaceViews.toDtos(rows = rows, current = current, config = config, proximityOffered = proximityConfig.enabled)
        }
    }

    override suspend fun getSpace(spaceId: String): EncounterSpaceDto {
        val current = resolveCurrentMember(call)
        requireWithinRate(limiter = listRateLimiter, memberId = current.memberId)
        val id = spaceId.toSpaceUuid()
        return transaction {
            val status = requireConferenceEligibleMembership(memberId = current.memberId)
            val row = loadVisibleSpace(spaceId = id, current = current, status = status)
            EncounterSpaceViews
                .toDtos(
                    rows = listOf(row),
                    current = current,
                    config = config,
                    proximityOffered = proximityConfig.enabled,
                    videoBubblesOffered = videoConfig.enabled,
                ).single()
        }
    }

    override suspend fun getEntryInfo(spaceId: String): EncounterEntryInfoDto {
        val current = resolveCurrentMember(call)
        requireWithinRate(limiter = listRateLimiter, memberId = current.memberId)
        val id = spaceId.toSpaceUuid()
        return transaction {
            val status = requireConferenceEligibleMembership(memberId = current.memberId)
            val row = loadVisibleSpace(spaceId = id, current = current, status = status)
            val recordingAllowed = row[EncounterSpaceTable.pulpitRecordingAllowed]
            val mapOn = row[EncounterSpaceTable.mapEnabled]
            val consentText =
                encounterConsentFor(
                    profile = profileOf(row),
                    pulpitRecordingAllowed = recordingAllowed,
                    mapEnabled = mapOn,
                    videoBubblesEnabled = row[EncounterSpaceTable.videoBubblesEnabled],
                )
            val consentRequired =
                status in MemberStatusSets.CONSENT_REQUIRED && !hasCurrentConsent(memberId = current.memberId, text = consentText)
            EncounterEntryInfoDto(
                space =
                    EncounterSpaceViews
                        .toDtos(
                            rows = listOf(row),
                            current = current,
                            config = config,
                            proximityOffered = proximityConfig.enabled,
                            videoBubblesOffered = videoConfig.enabled,
                        ).single(),
                consentRequired = consentRequired,
                disclaimer = if (consentRequired) disclaimerDto(consentText) else null,
                consentChanged = consentRequired && hasOlderConsentOfSameKind(memberId = current.memberId, profile = profileOf(row)),
                // V1.9.143: everybody who enters (members too) is told when the pulpit of this room may be recorded.
                pulpitRecordingRoomNotice =
                    if (recordingAllowed) {
                        // V1.9.196: shown as plain text; a MARKDOWN text has its (block-markup-free) Markdown characters removed.
                        AgreementTextResolver.current(kind = AgreementTextKind.REC_ROOM, profile = profileOf(row)).let {
                            if (it.format == AgreementTextFormat.MARKDOWN) AgreementMarkdown.toPlainText(it.body) else it.body
                        }
                    } else {
                        null
                    },
                // V1.9.166: ... and when the room has a map (members read it, they acknowledge nothing: they have no proof row).
                mapRoomNotice = if (mapOn) EncounterConsentLayout.mapParagraph(EncounterConsentLabels.kindOf(profileOf(row))) else null,
            )
        }
    }

    override suspend fun listSpaceRoles(spaceId: String): List<EncounterSpaceRoleDto> {
        val current = resolveCurrentMember(call)
        requireWithinRate(limiter = configRateLimiter, memberId = current.memberId)
        val id = spaceId.toSpaceUuid()
        return transaction {
            requireConfigAuthority(current)
            loadSpace(spaceId = id)
            (EncounterSpaceRoleTable innerJoin MemberTable)
                .selectAll()
                .where { EncounterSpaceRoleTable.spaceId eq id }
                .map {
                    EncounterSpaceRoleDto(
                        memberId = it[EncounterSpaceRoleTable.memberId].toString(),
                        displayName = it[MemberTable.displayName],
                        role = EncounterSpaceRole.valueOf(it[EncounterSpaceRoleTable.role]),
                    )
                }.sortedWith(compareBy({ it.role }, { it.displayName }))
        }
    }

    // ── Configuration (BOARD/ADMIN) ───────────────────────────────────────

    override suspend fun createSpace(input: EncounterSpaceInput): EncounterSpaceDto {
        val current = resolveCurrentMember(call)
        requireWithinRate(limiter = configRateLimiter, memberId = current.memberId)
        val valid = validateInput(input)
        val now = nowLocalDateTime()
        return transaction {
            requireConfigAuthority(current)
            val newId = Uuid.random()
            val newProfile = valid.profile ?: EncounterProfile.CHURCH_SERVICE
            val newReactions = valid.reactions ?: EncounterReactionOption.defaultsFor(newProfile)
            val newTables = valid.tables ?: EncounterTablesConfig()
            requireTablesFitProfile(tables = newTables, profile = newProfile)
            val newRoomLayout = valid.roomLayout ?: defaultRoomLayout(newProfile)
            requireLayoutFitsProfile(layout = newRoomLayout, profile = newProfile)
            val newRecordingAllowed = input.pulpitRecordingAllowed == true
            if (newRecordingAllowed && !PulpitRecordingSettingsStore.load().enabled) {
                throw ConflictException("The pulpit recording is not enabled for this instance")
            }
            val newMapEnabled = input.mapEnabled == true
            requireMapFitsProfile(mapEnabled = newMapEnabled, profile = newProfile)
            val newProximity = input.proximityAudioEnabled == true
            requireProximityFits(enabled = newProximity, mapEnabled = newMapEnabled, profile = newProfile)
            val newKnocking = input.knockingEnabled == true
            requireKnockingFits(enabled = newKnocking, profile = newProfile, tablesEnabled = newTables.enabled)
            val newVideo = input.videoBubblesEnabled == true
            requireVideoBubblesFit(
                enabled = newVideo,
                profile = newProfile,
                tablesEnabled = newTables.enabled,
                maxParticipants = input.maxParticipants,
                checkInstance = true,
            )
            EncounterSpaceTable.insert {
                it[EncounterSpaceTable.id] = newId
                it[EncounterSpaceTable.title] = valid.title
                it[EncounterSpaceTable.description] = input.description
                // theme_key stays frozen at CHURCH (V1.9.67): old cached clients still decode EncounterTheme; the profile is the truth.
                it[EncounterSpaceTable.themeKey] = EncounterTheme.CHURCH.name
                it[EncounterSpaceTable.profile] = newProfile.name
                it[EncounterSpaceTable.roomLayout] = newRoomLayout.name
                it[EncounterSpaceTable.reactionSet] = reactionSetCsv(newReactions)
                it[EncounterSpaceTable.notifyMode] = (valid.notifyMode ?: EncounterNotifyMode.NONE).name
                it[EncounterSpaceTable.tablesEnabled] = newTables.enabled
                it[EncounterSpaceTable.tableCount] = newTables.count.toShort()
                it[EncounterSpaceTable.tableSeats] = newTables.seats.toShort()
                it[EncounterSpaceTable.mode] = EncounterSpaceMode.SERVICE.name
                it[EncounterSpaceTable.guestPolicy] = input.guestPolicy.name
                it[EncounterSpaceTable.pulpitRecordingAllowed] = newRecordingAllowed
                it[EncounterSpaceTable.mapEnabled] = newMapEnabled
                it[EncounterSpaceTable.proximityAudioEnabled] = newProximity
                it[EncounterSpaceTable.videoBubblesEnabled] = newVideo
                it[EncounterSpaceTable.knockingEnabled] = newKnocking
                it[EncounterSpaceTable.maxParticipants] = input.maxParticipants
                it[EncounterSpaceTable.closedNotice] = valid.closedNotice
                it[EncounterSpaceTable.createdAt] = now
                it[EncounterSpaceTable.createdByMemberId] = current.memberId
                it[EncounterSpaceTable.updatedAt] = null
                it[EncounterSpaceTable.archivedAt] = null
            }
            val row = loadSpace(spaceId = newId)
            AuditLogRecorder.record(
                actorMemberId = current.memberId,
                actorRole = current.role,
                entityType = AuditEntityType.ENCOUNTER_SPACE,
                entityId = newId,
                action = AuditAction.CREATE,
                after = EncounterSpaceViews.configSnapshot(row),
            )
            EncounterSpaceViews
                .toDtos(
                    rows = listOf(row),
                    current = current,
                    config = config,
                    proximityOffered = proximityConfig.enabled,
                    videoBubblesOffered = videoConfig.enabled,
                ).single()
        }
    }

    override suspend fun updateSpace(
        spaceId: String,
        input: EncounterSpaceInput,
    ): EncounterSpaceDto {
        val current = resolveCurrentMember(call)
        requireWithinRate(limiter = configRateLimiter, memberId = current.memberId)
        val id = spaceId.toSpaceUuid()
        val valid = validateInput(input)
        val now = nowLocalDateTime()
        var notifyModeChanged = false
        var recordingSwitchedOff = false
        var mapSwitchedOffRoomId: Uuid? = null
        var proximitySwitchedOffRoomId: Uuid? = null
        var videoSwitchedOffRoomId: Uuid? = null
        var knockSwitchedOffRoomId: Uuid? = null
        val updated =
            transaction {
                requireConfigAuthority(current)
                val before = lockSpace(spaceId = id)
                if (before[EncounterSpaceTable.archivedAt] != null) throw ConflictException("An archived encounter space cannot be changed")
                if (input.guestPolicy.name != before[EncounterSpaceTable.guestPolicy] &&
                    EncounterSessions.openSession(spaceId = id) != null
                ) {
                    // Already-present non-members would otherwise stay inside a room that no longer admits them.
                    throw ConflictException("The guest policy can only be changed while the encounter space is closed")
                }
                val newProfile = valid.profile ?: profileOf(before)
                val newReactions = valid.reactions ?: parseReactionSet(before[EncounterSpaceTable.reactionSet])
                val oldTables = storedTablesOf(before)
                val newTables = valid.tables ?: oldTables
                requireTablesFitProfile(tables = newTables, profile = newProfile)
                val oldRoomLayout = roomLayoutOf(before)
                // Effective template = the one sent, else the stored one. A template that was SENT must fit the (possibly new) profile like the
                // tables do (BadRequest). A stored one that no longer fits (an old cached admin client switches the profile and sends no template)
                // is reset to the default of the new profile instead of making that client's profile switch impossible.
                val newRoomLayout =
                    valid.roomLayout ?: oldRoomLayout.takeIf { it.allowedFor(newProfile) } ?: defaultRoomLayout(newProfile)
                requireLayoutFitsProfile(layout = newRoomLayout, profile = newProfile)
                val changesProfile =
                    newProfile != profileOf(before) ||
                        reactionSetCsv(newReactions) != reactionSetCsv(parseReactionSet(before[EncounterSpaceTable.reactionSet]))
                if (changesProfile && EncounterSessions.openSession(spaceId = id) != null) {
                    // The vocabulary and the reaction set cannot change under people who are present (same pattern as the guest policy).
                    throw ConflictException("The profile and the reactions can only be changed while the encounter space is closed")
                }
                if (newTables != oldTables && EncounterSessions.openSession(spaceId = id) != null) {
                    // People may already sit at tables: the table layout cannot change under them (same pattern as the profile).
                    throw ConflictException("The tables can only be changed while the encounter space is closed")
                }
                if (newRoomLayout != oldRoomLayout && EncounterSessions.openSession(spaceId = id) != null) {
                    // The room must not be rebuilt around people who are present (same pattern as the profile); the same value is accepted.
                    throw ConflictException("The room template can only be changed while the encounter space is closed")
                }
                // V1.9.143: the option decides which consent text the non-members agreed to, so it can only be switched ON while the room is closed
                // (same pattern as the guest policy). Switching it OFF is always allowed (it is the safer direction) and stops a running recording.
                val oldRecordingAllowed = before[EncounterSpaceTable.pulpitRecordingAllowed]
                val newRecordingAllowed = input.pulpitRecordingAllowed ?: oldRecordingAllowed
                if (newRecordingAllowed && !oldRecordingAllowed) {
                    if (!PulpitRecordingSettingsStore.load().enabled) {
                        throw ConflictException("The pulpit recording is not enabled for this instance")
                    }
                    if (EncounterSessions.openSession(spaceId = id) != null) {
                        throw ConflictException("The recording option can only be switched on while the encounter space is closed")
                    }
                }
                recordingSwitchedOff = oldRecordingAllowed && !newRecordingAllowed
                // V1.9.166: the map option, same pattern. ON only while the room is closed (it changes the entry notice people acknowledged); OFF is always
                // allowed. A stored ON that no longer fits a new profile (an old cached admin client switches the profile and sends no flag) is reset,
                // a flag that was SENT for a profile without a map is a BadRequest -- like the room template.
                val oldMapEnabled = before[EncounterSpaceTable.mapEnabled]
                var newMapEnabled = input.mapEnabled ?: oldMapEnabled
                if (newMapEnabled && newProfile != EncounterProfile.ASSEMBLY) {
                    requireMapFitsProfile(mapEnabled = input.mapEnabled == true, profile = newProfile)
                    newMapEnabled = false
                }
                if (newMapEnabled && !oldMapEnabled && EncounterSessions.openSession(spaceId = id) != null) {
                    throw ConflictException("The map option can only be switched on while the encounter space is closed")
                }
                if (oldMapEnabled && !newMapEnabled) {
                    mapSwitchedOffRoomId = EncounterSessions.openSession(spaceId = id)?.get(ConferenceRoomTable.id)
                }
                // V1.9.362: proximity audio, same pattern: ON only while the room is closed and the instance switch is on; OFF is always allowed (and
                // automatic when the map goes away or the profile leaves ASSEMBLY, otherwise the CHECK would fail). A flag that was SENT as ON for a
                // room that cannot have it is a BadRequest.
                val oldProximity = before[EncounterSpaceTable.proximityAudioEnabled]
                var newProximity = input.proximityAudioEnabled ?: oldProximity
                if (newProximity && (!newMapEnabled || newProfile != EncounterProfile.ASSEMBLY)) {
                    requireProximityFits(enabled = input.proximityAudioEnabled == true, mapEnabled = newMapEnabled, profile = newProfile)
                    newProximity = false
                }
                if (newProximity && !oldProximity) {
                    requireProximityFits(enabled = true, mapEnabled = newMapEnabled, profile = newProfile)
                    if (EncounterSessions.openSession(spaceId = id) != null) {
                        throw ConflictException("The proximity audio option can only be switched on while the encounter space is closed")
                    }
                }
                if (oldProximity && !newProximity) {
                    proximitySwitchedOffRoomId = EncounterSessions.openSession(spaceId = id)?.get(ConferenceRoomTable.id)
                }
                // V1.9.365: video bubbles at tables, same pattern: ON only while the room is closed, with the instance switch, the assembly profile,
                // tables and an explicit participant limit of at most 25; OFF is always allowed. A stored ON that no longer fits because the profile or
                // the tables changed is reset (unless ON was SENT: BadRequest); raising the limit above 25 while ON is a BadRequest (never silent).
                val oldVideo = before[EncounterSpaceTable.videoBubblesEnabled]
                var newVideo = input.videoBubblesEnabled ?: oldVideo
                if (newVideo && (newProfile != EncounterProfile.ASSEMBLY || !newTables.enabled)) {
                    requireVideoBubblesFit(
                        enabled = input.videoBubblesEnabled == true,
                        profile = newProfile,
                        tablesEnabled = newTables.enabled,
                        maxParticipants = input.maxParticipants,
                        checkInstance = true,
                    )
                    newVideo = false
                }
                if (newVideo) {
                    requireVideoBubblesFit(
                        enabled = true,
                        profile = newProfile,
                        tablesEnabled = newTables.enabled,
                        maxParticipants = input.maxParticipants,
                        checkInstance = !oldVideo,
                    )
                    if (!oldVideo && EncounterSessions.openSession(spaceId = id) != null) {
                        throw ConflictException("The video bubble option can only be switched on while the encounter space is closed")
                    }
                }
                if (oldVideo && !newVideo) {
                    videoSwitchedOffRoomId = EncounterSessions.openSession(spaceId = id)?.get(ConferenceRoomTable.id)
                }
                // V1.9.366: knocking at occupied tables. Unlike the options above it may be switched in BOTH directions while the room is open
                // (it changes who may sit down, never what anybody agreed to). A stored ON that no longer fits is reset (unless ON was SENT:
                // BadRequest). Switching OFF drops every request and grant after the commit; switching ON leaves everybody seated.
                val oldKnocking = before[EncounterSpaceTable.knockingEnabled]
                var newKnocking = input.knockingEnabled ?: oldKnocking
                if (newKnocking && (newProfile != EncounterProfile.ASSEMBLY || !newTables.enabled)) {
                    requireKnockingFits(enabled = input.knockingEnabled == true, profile = newProfile, tablesEnabled = newTables.enabled)
                    newKnocking = false
                }
                if (oldKnocking && !newKnocking) {
                    knockSwitchedOffRoomId = EncounterSessions.openSession(spaceId = id)?.get(ConferenceRoomTable.id)
                }
                // The notify mode may change while the room is open (it only affects who is told about FUTURE entries).
                val oldNotifyMode = notifyModeOf(before)
                val newNotifyMode = valid.notifyMode ?: oldNotifyMode
                notifyModeChanged = newNotifyMode != oldNotifyMode
                EncounterSpaceTable.update({ EncounterSpaceTable.id eq id }) {
                    it[EncounterSpaceTable.title] = valid.title
                    it[EncounterSpaceTable.description] = input.description
                    it[EncounterSpaceTable.profile] = newProfile.name
                    it[EncounterSpaceTable.roomLayout] = newRoomLayout.name
                    it[EncounterSpaceTable.reactionSet] = reactionSetCsv(newReactions)
                    it[EncounterSpaceTable.notifyMode] = newNotifyMode.name
                    it[EncounterSpaceTable.tablesEnabled] = newTables.enabled
                    it[EncounterSpaceTable.tableCount] = newTables.count.toShort()
                    it[EncounterSpaceTable.tableSeats] = newTables.seats.toShort()
                    it[EncounterSpaceTable.guestPolicy] = input.guestPolicy.name
                    it[EncounterSpaceTable.pulpitRecordingAllowed] = newRecordingAllowed
                    it[EncounterSpaceTable.mapEnabled] = newMapEnabled
                    it[EncounterSpaceTable.proximityAudioEnabled] = newProximity
                    it[EncounterSpaceTable.videoBubblesEnabled] = newVideo
                    it[EncounterSpaceTable.knockingEnabled] = newKnocking
                    it[EncounterSpaceTable.maxParticipants] = input.maxParticipants
                    it[EncounterSpaceTable.closedNotice] = valid.closedNotice
                    it[EncounterSpaceTable.updatedAt] = now
                }
                val after = loadSpace(spaceId = id)
                AuditLogRecorder.record(
                    actorMemberId = current.memberId,
                    actorRole = current.role,
                    entityType = AuditEntityType.ENCOUNTER_SPACE,
                    entityId = id,
                    action = AuditAction.UPDATE,
                    before = EncounterSpaceViews.configSnapshot(before),
                    after = EncounterSpaceViews.configSnapshot(after),
                )
                EncounterSpaceViews
                    .toDtos(
                        rows = listOf(after),
                        current = current,
                        config = config,
                        proximityOffered = proximityConfig.enabled,
                        videoBubblesOffered = videoConfig.enabled,
                    ).single()
            }
        // After the commit: on a rolled-back update the notice state stays untouched.
        if (notifyModeChanged) entryNotifier.clearSpace(id)
        // V1.9.143: switching the option off ends a recording that runs right now (after the commit, LiveKit is called outside a transaction).
        if (recordingSwitchedOff) pulpitRecording.stopSpace(spaceId = id, reason = PulpitStopReason.ROOM_OPTION_OFF)
        // V1.9.166: switching the map off drops every position at once (after the commit; the viewers get a reset from the broadcaster).
        mapSwitchedOffRoomId?.let { mapState.clear(it) }
        // V1.9.362: ... and the proximity room goes with the map or with the option (the map going off also ends proximity audio).
        (proximitySwitchedOffRoomId ?: mapSwitchedOffRoomId)?.let { proximityCoordinator.deactivateAndDelete(sessionRoomId = it) }
        // V1.9.365: ... and every camera ends with the option (only the tables that hold a camera grant are rotated; LiveKit is called outside the transaction).
        videoSwitchedOffRoomId?.let { EncounterTableRooms.apply(liveKit = liveKitAdminClient, rotations = tableState.revokeCameras(it)) }
        // V1.9.366: ... and every knock request and grant ends with the option (memory only).
        knockSwitchedOffRoomId?.let { knockState.clear(it) }
        return updated
    }

    override suspend fun archiveSpace(spaceId: String): EncounterSpaceDto {
        val current = resolveCurrentMember(call)
        requireWithinRate(limiter = configRateLimiter, memberId = current.memberId)
        val id = spaceId.toSpaceUuid()
        val now = nowLocalDateTime()
        return transaction {
            requireConfigAuthority(current)
            val before = lockSpace(spaceId = id)
            if (before[EncounterSpaceTable.archivedAt] == null) {
                if (EncounterSessions.openSession(spaceId = id) != null) {
                    throw ConflictException("An open encounter space cannot be archived -- close it first")
                }
                EncounterSpaceTable.update({ EncounterSpaceTable.id eq id }) {
                    it[EncounterSpaceTable.archivedAt] = now
                    it[EncounterSpaceTable.updatedAt] = now
                }
                AuditLogRecorder.record(
                    actorMemberId = current.memberId,
                    actorRole = current.role,
                    entityType = AuditEntityType.ENCOUNTER_SPACE,
                    entityId = id,
                    action = AuditAction.UPDATE,
                    before = EncounterSpaceViews.configSnapshot(before),
                    after = EncounterSpaceViews.configSnapshot(loadSpace(spaceId = id)),
                )
            }
            EncounterSpaceViews
                .toDtos(
                    rows = listOf(loadSpace(spaceId = id)),
                    current = current,
                    config = config,
                    proximityOffered = proximityConfig.enabled,
                    videoBubblesOffered = videoConfig.enabled,
                ).single()
        }
    }

    override suspend fun setSpaceRoles(
        spaceId: String,
        assignments: List<EncounterSpaceRoleAssignmentInput>,
    ): List<EncounterSpaceRoleDto> {
        val current = resolveCurrentMember(call)
        requireWithinRate(limiter = configRateLimiter, memberId = current.memberId)
        val id = spaceId.toSpaceUuid()
        if (assignments.size > MAX_ROLE_ASSIGNMENTS) throw BadRequestException("at most $MAX_ROLE_ASSIGNMENTS role assignments are allowed")
        val parsed = assignments.map { it.memberId.toBodyUuid() to it.role }
        if (parsed.map { it.first }.distinct().size != parsed.size) throw BadRequestException("a member may hold only one role per space")
        val now = nowLocalDateTime()
        // Filled inside the transaction: who lost an office while a session is running (disconnected AFTER the commit, outside any transaction).
        var withdrawn: List<Uuid> = emptyList()
        var openRoomName: String? = null
        var openRoomId: Uuid? = null
        val result =
            transaction {
                requireConfigAuthority(current)
                val space = lockSpace(spaceId = id)
                if (space[EncounterSpaceTable.archivedAt] != null) throw ConflictException("An archived encounter space cannot be changed")
                val statuses =
                    if (parsed.isEmpty()) {
                        emptyMap()
                    } else {
                        MemberTable
                            .selectAll()
                            .where { MemberTable.id inList parsed.map { it.first } }
                            .associate { it[MemberTable.id] to it[MemberTable.status] }
                    }
                parsed.forEach { (memberId, _) ->
                    if (statuses[memberId] !=
                        MemberStatus.ACTIVE
                    ) {
                        throw ConflictException("An office can only be given to an active member")
                    }
                }
                val beforeRoles = currentRoleRows(spaceId = id)
                withdrawn = beforeRoles.map { it.first }.filter { old -> parsed.none { it.first == old } }
                val openSession = EncounterSessions.openSession(spaceId = id)
                openRoomName = openSession?.get(ConferenceRoomTable.livekitRoomName)
                openRoomId = openSession?.get(ConferenceRoomTable.id)
                EncounterSpaceRoleTable.deleteWhere { EncounterSpaceRoleTable.spaceId eq id }
                parsed.forEach { (memberId, role) ->
                    EncounterSpaceRoleTable.insert {
                        it[EncounterSpaceRoleTable.spaceId] = id
                        it[EncounterSpaceRoleTable.memberId] = memberId
                        it[EncounterSpaceRoleTable.role] = role.name
                    }
                }
                EncounterSpaceTable.update({ EncounterSpaceTable.id eq id }) { it[EncounterSpaceTable.updatedAt] = now }
                AuditLogRecorder.record(
                    actorMemberId = current.memberId,
                    actorRole = current.role,
                    entityType = AuditEntityType.ENCOUNTER_SPACE,
                    entityId = id,
                    action = AuditAction.UPDATE,
                    before = EncounterSpaceViews.rolesSnapshot(beforeRoles),
                    after = EncounterSpaceViews.rolesSnapshot(parsed.map { it.first to it.second.name }),
                )
                (EncounterSpaceRoleTable innerJoin MemberTable)
                    .selectAll()
                    .where { EncounterSpaceRoleTable.spaceId eq id }
                    .map {
                        EncounterSpaceRoleDto(
                            memberId = it[EncounterSpaceRoleTable.memberId].toString(),
                            displayName = it[MemberTable.displayName],
                            role = EncounterSpaceRole.valueOf(it[EncounterSpaceRoleTable.role]),
                        )
                    }.sortedWith(compareBy({ it.role }, { it.displayName }))
            }
        // V1.9.143: a recording whose source lost the PULPIT office stops BEFORE the person is disconnected.
        pulpitRecording.reconcileSpace(spaceId = id)
        disconnectWithdrawnOfficeHolders(roomName = openRoomName, memberIds = withdrawn)
        // V1.9.80: an office holder never listens in at a table -- whoever was just given an office leaves theirs (the table rotates).
        openRoomId?.let { roomId -> applyRotations(tableState.leaveAll(sessionRoomId = roomId, memberIds = parsed.map { it.first })) }
        // V1.9.366: ... and has no knock request or grant any more (an office holder cannot sit at a table at all).
        openRoomId?.let { roomId ->
            parsed.forEach { (memberId, _) -> knockState.forgetMember(sessionRoomId = roomId, memberId = memberId) }
        }
        // V1.9.166: ... and does not walk on the map of the congregation either (an office holder keeps watching it).
        openRoomId?.let { roomId -> mapState.leaveAll(sessionRoomId = roomId, memberIds = parsed.map { it.first }) }
        // V1.9.138: ... and an office holder does not hold the temporary floor of the congregation either.
        openRoomId?.let { roomId ->
            parsed.forEach { (memberId, _) ->
                floorEnforcer.endForMember(roomId = roomId, memberId = memberId, reason = RevokeReason.MODERATED)
            }
        }
        return result
    }

    /**
     * An office holder keeps a token with `canPublish = true` until it expires; so whoever just lost the office is disconnected from the
     * running session (best effort, outside any transaction -- the roles are already committed). A re-entry gets a listen-only token.
     */
    private suspend fun disconnectWithdrawnOfficeHolders(
        roomName: String?,
        memberIds: List<Uuid>,
    ) {
        if (roomName == null || memberIds.isEmpty()) return
        try {
            val live = liveKitAdminClient.listParticipants(roomName).map { it.identity }.toSet()
            memberIds.filter { it.toString() in live }.forEach {
                liveKitAdminClient.removeParticipant(
                    room = roomName,
                    identity = it.toString(),
                )
            }
        } catch (e: LiveKitAdminException) {
            logger.warn { "could not disconnect a withdrawn office holder -- the token expires by itself" }
        }
    }

    // ── Session lifecycle (office holders) ────────────────────────────────

    override suspend fun openSpace(spaceId: String): EncounterSpaceDto {
        val current = resolveCurrentMember(call)
        requireConferenceEnabled()
        requireWithinRate(limiter = openCloseRateLimiter, memberId = current.memberId)
        val id = spaceId.toSpaceUuid()

        // Tx1: authorize; an already open session is returned unchanged (idempotent).
        val alreadyOpen =
            transaction {
                requireConferenceEligibleMembership(memberId = current.memberId)
                val space = lockSpace(spaceId = id)
                requireSpaceModerator(spaceId = id, current = current)
                if (space[EncounterSpaceTable.archivedAt] != null) throw ConflictException("An archived encounter space cannot be opened")
                if (EncounterSessions.openSession(spaceId = id) != null) {
                    EncounterSpaceViews
                        .toDtos(
                            rows = listOf(space),
                            current = current,
                            config = config,
                            proximityOffered = proximityConfig.enabled,
                            videoBubblesOffered = videoConfig.enabled,
                        ).single()
                } else {
                    null
                }
            }
        if (alreadyOpen != null) return alreadyOpen

        // Outside any transaction: the LiveKit room. Named "newRoomName" (see ConferenceService.createRoom for the shadowing footgun).
        val newRoomName = "lc-${Uuid.random()}"
        val maxForSession = transaction { effectiveMaxParticipants(spaceRow = loadSpace(spaceId = id), config = config) }
        liveKitCall {
            liveKitAdminClient.createRoom(
                name = newRoomName,
                maxParticipants = maxForSession,
                emptyTimeoutSeconds = ENCOUNTER_EMPTY_TIMEOUT_SECONDS,
                departureTimeoutSeconds = ENCOUNTER_DEPARTURE_TIMEOUT_SECONDS,
            )
        }
        val now = nowLocalDateTime()
        val outcome =
            try {
                transaction {
                    // Re-verify under the locks: the space may have been archived, the office withdrawn or a concurrent open may have won.
                    requireConferenceEligibleMembership(memberId = current.memberId)
                    val space = lockSpace(spaceId = id)
                    requireSpaceModerator(spaceId = id, current = current)
                    if (space[EncounterSpaceTable.archivedAt] !=
                        null
                    ) {
                        throw ConflictException("An archived encounter space cannot be opened")
                    }
                    if (EncounterSessions.openSession(spaceId = id, forUpdate = true) != null) {
                        OpenOutcome(dto = null, lostRace = true)
                    } else {
                        ConferenceRoomTable.insert {
                            it[ConferenceRoomTable.id] = Uuid.random()
                            it[ConferenceRoomTable.title] = space[EncounterSpaceTable.title]
                            it[ConferenceRoomTable.description] = space[EncounterSpaceTable.description]
                            it[ConferenceRoomTable.livekitRoomName] = newRoomName
                            it[ConferenceRoomTable.createdByMemberId] = current.memberId
                            it[ConferenceRoomTable.createdAt] = now
                            it[ConferenceRoomTable.endedAt] = null
                            // V1.9.262: no broadcast-view default -- encounter rooms are never recorded/streamed through this column
                            // (pulpit recording has its own path); the column default RASTER stays.
                            it[ConferenceRoomTable.maxParticipants] = maxForSession
                            it[ConferenceRoomTable.allowFederationGuests] =
                                space[EncounterSpaceTable.guestPolicy] == EncounterGuestPolicy.MEMBERS_AND_GUESTS.name
                            it[ConferenceRoomTable.encounterSpaceId] = id
                        }
                        AuditLogRecorder.record(
                            actorMemberId = current.memberId,
                            actorRole = current.role,
                            entityType = AuditEntityType.ENCOUNTER_SPACE,
                            entityId = id,
                            action = AuditAction.UPDATE,
                            after = STATE_OPEN_SNAPSHOT,
                        )
                        OpenOutcome(
                            dto =
                                EncounterSpaceViews
                                    .toDtos(
                                        rows = listOf(space),
                                        current = current,
                                        config = config,
                                        proximityOffered = proximityConfig.enabled,
                                        videoBubblesOffered = videoConfig.enabled,
                                    ).single(),
                            lostRace = false,
                        )
                    }
                }
            } catch (e: Throwable) {
                deleteRoomBestEffort(newRoomName)
                throw e
            }
        if (outcome.lostRace) {
            deleteRoomBestEffort(newRoomName)
            return getSpace(spaceId)
        }
        return outcome.dto!!
    }

    override suspend fun closeSpace(spaceId: String): EncounterSpaceDto {
        val current = resolveCurrentMember(call)
        requireConferenceEnabled()
        requireWithinRate(limiter = openCloseRateLimiter, memberId = current.memberId)
        val id = spaceId.toSpaceUuid()
        val now = nowLocalDateTime()

        val session =
            transaction {
                requireConferenceEligibleMembership(memberId = current.memberId)
                lockSpace(spaceId = id)
                requireSpaceModerator(spaceId = id, current = current)
                EncounterSessions.openSession(spaceId = id)
            }
        if (session != null) {
            val roomId = session[ConferenceRoomTable.id]
            // V1.9.143: stop a pulpit recording first, so its file is closed properly before the room disappears.
            pulpitRecording.stopSession(sessionRoomId = roomId, reason = PulpitStopReason.SESSION_CLOSED)
            // Data protection beats LiveKit availability: a failed deleteRoom is only logged; the database is cleaned up regardless and
            // the poller retries the LiveKit deletion (see EncounterSpacePoller).
            try {
                liveKitAdminClient.deleteRoom(session[ConferenceRoomTable.livekitRoomName])
            } catch (e: LiveKitAdminException) {
                logger.warn { "closing an encounter session: the LiveKit room could not be deleted -- the poller retries" }
            }
            transaction {
                lockSpace(spaceId = id)
                val room =
                    ConferenceRoomTable
                        .selectAll()
                        .where { ConferenceRoomTable.id eq roomId }
                        .forUpdate()
                        .singleOrNull()
                if (room != null && room[ConferenceRoomTable.endedAt] == null) {
                    EncounterSessionTeardown.endSessionInTx(roomId = roomId, now = now)
                    AuditLogRecorder.record(
                        actorMemberId = current.memberId,
                        actorRole = current.role,
                        entityType = AuditEntityType.ENCOUNTER_SPACE,
                        entityId = id,
                        action = AuditAction.UPDATE,
                        after = STATE_CLOSED_MANUAL_SNAPSHOT,
                    )
                }
            }
            moderationState.clear(roomId)
            blessingState.clear(roomId)
            bellState.clear(roomId)
            seatState.clear(roomId)
            mapState.clear(roomId)
            knockState.clear(roomId)
            proximityCoordinator.deactivateAndDelete(sessionRoomId = roomId)
            floorState.clear(roomId)
            EncounterTableRooms.deleteAll(liveKit = liveKitAdminClient, rooms = tableState.clear(roomId))
            entryNotifier.clearSession(roomId)
        }
        return transaction { dtoOf(spaceId = id, current = current) }
    }

    // ── Blessing (V1.9.95) ────────────────────────────────────────────────

    override suspend fun blessSpace(spaceId: String) {
        val current = resolveCurrentMember(call)
        requireConferenceEnabled()
        requireWithinRate(limiter = moderationRateLimiter, memberId = current.memberId)
        val id = spaceId.toSpaceUuid()
        val target =
            transaction {
                val status = requireConferenceEligibleMembership(memberId = current.memberId)
                val space = loadVisibleSpace(spaceId = id, current = current, status = status)
                liturgyTargetInTx(space = space, spaceId = id, memberId = current.memberId)
            }
        if (!blessingState.tryAcquire(target.roomId)) return
        // Outside the transaction: an external call must never run inside transaction {}.
        try {
            liveKitAdminClient.sendData(
                room = target.livekitRoomName,
                topic = ENCOUNTER_BLESSING_TOPIC,
                payload = ENCOUNTER_BLESSING_PAYLOAD.encodeToByteArray(),
            )
        } catch (e: LiveKitAdminException) {
            logger.debug { "blessing send failed" }
        }
    }

    // ── Bell (V1.9.96) ────────────────────────────────────────────────────

    override suspend fun ringBell(spaceId: String) {
        val current = resolveCurrentMember(call)
        requireConferenceEnabled()
        requireWithinRate(limiter = moderationRateLimiter, memberId = current.memberId)
        val id = spaceId.toSpaceUuid()
        val target =
            transaction {
                val status = requireConferenceEligibleMembership(memberId = current.memberId)
                val space = loadVisibleSpace(spaceId = id, current = current, status = status)
                liturgyTargetInTx(space = space, spaceId = id, memberId = current.memberId)
            }
        if (!bellState.tryAcquire(target.roomId)) return
        // Outside the transaction: an external call must never run inside transaction {}.
        try {
            liveKitAdminClient.sendData(
                room = target.livekitRoomName,
                topic = ENCOUNTER_BELL_TOPIC,
                payload = ENCOUNTER_BELL_PAYLOAD.encodeToByteArray(),
            )
        } catch (e: LiveKitAdminException) {
            logger.debug { "bell send failed" }
        }
    }

    /** Shared by the blessing and the bell (one place for the rights). Every refusal is the SAME bare ForbiddenException(): wrong profile, no PULPIT office, office not ACTIVE, not present, closed. */
    private fun liturgyTargetInTx(
        space: ResultRow,
        spaceId: Uuid,
        memberId: Uuid,
    ): LiturgyTarget {
        if (profileOf(space) != EncounterProfile.CHURCH_SERVICE) throw ForbiddenException()
        if (EncounterRoles.roleOf(spaceId = spaceId, memberId = memberId) != EncounterSpaceRole.PULPIT) throw ForbiddenException()
        val session = EncounterSessions.openSession(spaceId = spaceId) ?: throw ForbiddenException()
        val roomId = session[ConferenceRoomTable.id]
        val present =
            ConferenceParticipationTable
                .selectAll()
                .where { (ConferenceParticipationTable.roomId eq roomId) and (ConferenceParticipationTable.memberId eq memberId) }
                .limit(1)
                .any()
        if (!present) throw ForbiddenException()
        return LiturgyTarget(roomId = roomId, livekitRoomName = session[ConferenceRoomTable.livekitRoomName])
    }

    private data class LiturgyTarget(
        val roomId: Uuid,
        val livekitRoomName: String,
    )

    // ── Presence (everybody) ──────────────────────────────────────────────

    override suspend fun enterSpace(
        spaceId: String,
        consent: EncounterConsentInput?,
    ): EncounterEntryDto {
        val current = resolveCurrentMember(call)
        requireConferenceEnabled()
        requireWithinRate(limiter = enterRateLimiter, memberId = current.memberId)
        val id = spaceId.toSpaceUuid()

        // Tx1 (no lock): authorize and gather what the token needs.
        val prep = transaction { prepareEntry(spaceId = id, current = current, consent = consent) }

        // Outside any transaction: sign the token and mint the TURN credential.
        val effectiveTtl = if (prep.isNonMember) config.guestTokenTtlMinutes else config.tokenTtlMinutes
        val minted =
            LiveKitAccessToken.mintParticipantToken(
                apiKey = config.apiKey,
                apiSecret = config.apiSecret,
                roomName = prep.livekitRoomName,
                identity = current.memberId.toString(),
                displayName = prep.displayName,
                ttl = effectiveTtl.minutes,
                canPublish = prep.canPublish,
                canPublishData = prep.canPublishData,
                // V1.9.108: encounter sessions are out of scope of the moderator mute / room lock (own audio model).
                microphoneAllowed = true,
                sourcePolicy = LiveKitAccessToken.ParticipantSourcePolicy.MEMBER,
            )
        val turnServers = mintTurnServers(memberId = current.memberId, ttlMinutes = effectiveTtl)
        val now = nowLocalDateTime()

        // Tx2: lock, re-verify everything, enforce the ceilings, write the (transient) presence row.
        val (admittedNew, notifyMode) =
            transaction {
                val spaceRow = lockSpace(spaceId = id)
                val room =
                    ConferenceRoomTable
                        .selectAll()
                        .where { ConferenceRoomTable.id eq prep.roomId }
                        .forUpdate()
                        .singleOrNull()
                if (room == null || room[ConferenceRoomTable.endedAt] != null) throw ConflictException(SPACE_CLOSED_MESSAGE)
                val fresh = prepareEntry(spaceId = id, current = current, consent = consent)
                if (fresh.roomId != prep.roomId || fresh.canPublish != prep.canPublish || fresh.canPublishData != prep.canPublishData) {
                    // The session, the office or the silence changed while the token was being minted: the token must not be returned.
                    throw ConflictException("The access rights changed -- please try again")
                }
                admitInTx(prep = fresh, current = current, consent = consent, now = now) to notifyModeOf(spaceRow)
            }
        // V1.9.79: every entry starts without a seat (a reload / re-entry must not resurrect a seat of an earlier connection).
        seatState.release(sessionRoomId = prep.roomId, memberId = current.memberId)
        // V1.9.166: ... and without a position on the map.
        mapState.leave(sessionRoomId = prep.roomId, memberId = current.memberId, dropViewer = true)
        applyRotations(listOfNotNull(tableState.leave(sessionRoomId = prep.roomId, memberId = current.memberId)))
        knockState.forgetMember(sessionRoomId = prep.roomId, memberId = current.memberId)
        // After the commit (Exposed may re-run the block on an SQLException, so the hook must not sit inside it). Only a NEW presence row
        // of a person without an office counts: a reconnect reuses its row, BOARD/ADMIN without an office are not "guests".
        if (admittedNew && prep.presenceRole == EncounterPresenceRole.CONGREGATION && !current.isPrivileged) {
            try {
                entryNotifier.onGuestEntered(spaceId = id, sessionRoomId = prep.roomId, mode = notifyMode)
            } catch (e: Exception) {
                logger.warn { "encounter entry notice failed (${e::class.simpleName})" }
            }
        }
        return EncounterEntryDto(
            join =
                ConferenceJoinTokenDto(
                    roomId = prep.roomId.toString(),
                    livekitRoomName = prep.livekitRoomName,
                    serverUrl = config.livekitUrl,
                    token = minted.jwt,
                    identity = current.memberId.toString(),
                    displayName = prep.displayName,
                    role = if (prep.canModerate) ConferenceRole.MODERATOR else ConferenceRole.PARTICIPANT,
                    expiresAt = minted.expiresAt.toLocalDateTime(ServerClock.zone),
                    turnServers = turnServers,
                ),
            presenceRole = prep.presenceRole,
            canPublish = prep.canPublish,
            canPublishData = prep.canPublishData,
            // Read after the entry committed: a person who walks into a room that is being recorded sees the banner from the first moment.
            pulpitRecordingActive = pulpitRecording.isRecordingActive(prep.roomId),
        )
    }

    override suspend fun leaveSpace(spaceId: String) {
        val current = resolveCurrentMember(call)
        requireWithinRate(limiter = leaveRateLimiter, memberId = current.memberId)
        val id = spaceId.toSpaceUuid()
        val sessionRooms =
            transaction {
                // Deletes the caller's presence rows of EVERY session of this space (idempotent, also clears an orphan of an ended
                // session) -- never an UPDATE of left_at, which would keep a trace.
                val rooms =
                    ConferenceRoomTable
                        .selectAll()
                        .where { ConferenceRoomTable.encounterSpaceId eq id }
                        .map { it[ConferenceRoomTable.id] }
                if (rooms.isNotEmpty()) {
                    ConferenceParticipationTable.deleteWhere {
                        (ConferenceParticipationTable.roomId inList rooms) and
                            (ConferenceParticipationTable.memberId eq current.memberId)
                    }
                }
                rooms
            }
        // V1.9.79: the seat goes with the person (in memory only, after the commit).
        sessionRooms.forEach { seatState.release(sessionRoomId = it, memberId = current.memberId) }
        // V1.9.366: ... and so do the knock requests and grants of the person (memory only).
        sessionRooms.forEach { knockState.forgetMember(sessionRoomId = it, memberId = current.memberId) }
        // V1.9.166: the position goes with the person as well (in memory only), and so does the registration for the map packets.
        sessionRooms.forEach { mapState.leave(sessionRoomId = it, memberId = current.memberId, dropViewer = true) }
        // V1.9.80: so does the table seat (the table rotates, nobody keeps listening with an old token).
        applyRotations(sessionRooms.mapNotNull { tableState.leave(sessionRoomId = it, memberId = current.memberId) })
        // V1.9.138: a person who leaves does not keep the floor (the grant is in memory, the revoke is a LiveKit call outside any transaction).
        sessionRooms.forEach { floorEnforcer.endForMember(roomId = it, memberId = current.memberId, reason = RevokeReason.LEFT) }
    }

    override suspend fun listPresent(spaceId: String): List<EncounterPresentDto> {
        val current = resolveCurrentMember(call)
        requireWithinRate(limiter = listRateLimiter, memberId = current.memberId)
        val id = spaceId.toSpaceUuid()
        val result =
            transaction {
                val status = requireConferenceEligibleMembership(memberId = current.memberId)
                loadVisibleSpace(spaceId = id, current = current, status = status)
                val session = EncounterSessions.openSession(spaceId = id) ?: throw ForbiddenException()
                val roomId = session[ConferenceRoomTable.id]
                val view = presentViewInTx(roomId = roomId, spaceId = id, currentId = current.memberId)
                presentDtos(roomId = roomId, view = view)
            }
        applyRotations(result.rotations)
        return result.dtos
    }

    override suspend fun selectSeat(
        spaceId: String,
        seat: Int?,
    ): List<EncounterPresentDto> {
        val current = resolveCurrentMember(call)
        // Throttle FIRST and with its own exception type: Kilua transmits only the type, and "seat taken" (ConflictException) must stay
        // distinguishable from "slow down" and "seat table full" (both ServiceBusyException).
        requireSeatRate(limiter = seatRateLimiter, memberId = current.memberId)
        if (seat != null && seat !in 0 until ENCOUNTER_SEAT_MAX) throw BadRequestException("Seat out of range")
        val id = spaceId.toSpaceUuid()
        val result =
            transaction {
                val status = requireConferenceEligibleMembership(memberId = current.memberId)
                loadVisibleSpace(spaceId = id, current = current, status = status)
                val session = EncounterSessions.openSession(spaceId = id) ?: throw ForbiddenException()
                val roomId = session[ConferenceRoomTable.id]
                val view = presentViewInTx(roomId = roomId, spaceId = id, currentId = current.memberId)
                if (view.roleOf(current.memberId) != EncounterPresenceRole.CONGREGATION) throw ForbiddenException()
                if (seat != null && seat >= encounterSeatCapacity(view.congregation().size)) throw BadRequestException("Seat out of range")
                when (
                    seatState.select(
                        sessionRoomId = roomId,
                        memberId = current.memberId,
                        seat = seat,
                        present = view.congregation(),
                    )
                ) {
                    EncounterSeatState.Outcome.Ok -> Unit
                    EncounterSeatState.Outcome.Taken -> throw ConflictException("Seat taken")
                    EncounterSeatState.Outcome.Full -> throw ServiceBusyException("Seat table full")
                }
                // V1.9.166: one place per person -- sitting down takes the person off the map (the state is "seated", "on the map" or neither).
                if (seat != null) mapState.leave(sessionRoomId = roomId, memberId = current.memberId)
                // V1.9.80: one place per person -- a bench seat frees a table seat.
                val leftTable = if (seat != null) tableState.leave(sessionRoomId = roomId, memberId = current.memberId) else null
                if (seat != null) knockState.forgetMember(sessionRoomId = roomId, memberId = current.memberId)
                presentDtos(roomId = roomId, view = view, extraRotations = listOfNotNull(leftTable))
            }
        applyRotations(result.rotations)
        return result.dtos
    }

    /** The presence rows of one open session plus the office roles of its space, read in the caller's transaction. */
    private inner class PresentView(
        val participants: List<ResultRow>,
        val roles: Map<Uuid, EncounterSpaceRole>,
    ) {
        fun roleOf(memberId: Uuid): EncounterPresenceRole = roles[memberId].toPresenceRole()

        fun displayNameOf(memberId: Uuid): String =
            participants.first { it[ConferenceParticipationTable.memberId] == memberId }[MemberTable.displayName]

        /** Members present who hold no office (the only ones that can sit). */
        fun congregation(): Set<Uuid> =
            participants
                .map { it[ConferenceParticipationTable.memberId] }
                .filter { roles[it] == null }
                .toSet()
    }

    /** Shared by [listPresent] and [selectSeat]: loads the presence rows and roles; [ForbiddenException] unless [currentId] is present. */
    private fun presentViewInTx(
        roomId: Uuid,
        spaceId: Uuid,
        currentId: Uuid,
    ): PresentView {
        val participants =
            (ConferenceParticipationTable innerJoin MemberTable)
                .selectAll()
                .where { ConferenceParticipationTable.roomId eq roomId }
                .toList()
        // Only somebody who is present themselves may see who is present -- BOARD/ADMIN who are not in the room see nothing.
        if (participants.none { it[ConferenceParticipationTable.memberId] == currentId }) throw ForbiddenException()
        val roles =
            (EncounterSpaceRoleTable innerJoin MemberTable)
                .selectAll()
                .where { (EncounterSpaceRoleTable.spaceId eq spaceId) and (MemberTable.status eq MemberStatus.ACTIVE) }
                .associate { it[EncounterSpaceRoleTable.memberId] to EncounterSpaceRole.valueOf(it[EncounterSpaceRoleTable.role]) }
        return PresentView(participants = participants, roles = roles)
    }

    /** The presence list plus the table rotations the caller has to carry out at LiveKit AFTER its transaction. */
    private class PresentResult(
        val dtos: List<EncounterPresentDto>,
        val rotations: List<EncounterTableState.Rotation>,
    )

    private fun presentDtos(
        roomId: Uuid,
        view: PresentView,
        extraRotations: List<EncounterTableState.Rotation> = emptyList(),
    ): PresentResult {
        // snapshot() also prunes seats of people who are gone or hold an office by now.
        val seats = seatState.snapshot(sessionRoomId = roomId, present = view.congregation())
        val tables = tableState.snapshot(sessionRoomId = roomId, present = view.congregation(), now = Clock.System.now())
        val dtos =
            view.participants
                .map { row ->
                    val memberId = row[ConferenceParticipationTable.memberId]
                    EncounterPresentDto(
                        memberId = memberId.toString(),
                        displayName = row[MemberTable.displayName],
                        role = view.roleOf(memberId),
                        isGuest = row[MemberTable.status] in MemberStatusSets.CONFERENCE_GUEST,
                        seat = seats[memberId],
                        table = tables.positions[memberId]?.first,
                        tableSeat = tables.positions[memberId]?.second,
                    )
                    // Sorted by name: the order must not reveal who arrived when.
                }.sortedBy { it.displayName }
        return PresentResult(dtos = dtos, rotations = extraRotations + tables.rotations)
    }

    // ── Moderation (office holders, BOARD/ADMIN) ──────────────────────────

    override suspend fun removeFromSpace(
        spaceId: String,
        memberId: String,
    ) {
        moderate(spaceId = spaceId, memberId = memberId, silenceOnly = false)
    }

    override suspend fun silenceInSpace(
        spaceId: String,
        memberId: String,
    ) {
        moderate(spaceId = spaceId, memberId = memberId, silenceOnly = true)
    }

    // ── Temporary floor (V1.9.138) ─────────────────────────────────────────

    override suspend fun grantFloor(
        spaceId: String,
        memberId: String,
    ): EncounterFloorDto {
        val current = resolveCurrentMember(call)
        requireConferenceEnabled()
        requireFloorRate(memberId = current.memberId)
        val id = spaceId.toSpaceUuid()
        val targetId = memberId.toBodyUuid()
        val prepared =
            transaction {
                requireConferenceEligibleMembership(memberId = current.memberId)
                val space = loadSpace(spaceId = id)
                val authority = floorAuthorityInTx(space = space, spaceId = id, memberId = current.memberId)
                floorTargetInTx(authority = authority, spaceId = id, callerId = current.memberId, targetId = targetId)
            }
        // Outside the transaction: the target must really be connected and must not publish anything yet. Somebody who sends WITHOUT a
        // right is a case for the poller, not for a grant.
        val live =
            liveKitCall { liveKitAdminClient.listParticipants(prepared.livekitRoomName) }.firstOrNull {
                it.identity ==
                    targetId.toString()
            }
        if (live == null) throw ConflictException("The person is not connected")
        if (live.tracks.isNotEmpty()) throw ConflictException("The person already publishes")
        val grant =
            floorState.withSessionLock(roomId = prepared.roomId) {
                // Re-derived right before the grant (the checks above ran in an earlier transaction): the caller may have lost the office,
                // the target may have been silenced or sat down at a table meanwhile.
                transaction {
                    requireConferenceEligibleMembership(memberId = current.memberId)
                    val authority =
                        floorAuthorityInTx(space = loadSpace(spaceId = id), spaceId = id, memberId = current.memberId)
                    floorTargetInTx(authority = authority, spaceId = id, callerId = current.memberId, targetId = targetId)
                }
                // The state is set BEFORE the permission is raised: the poller must never see a raised permission without a grant.
                when (
                    val result =
                        floorState.tryGrant(
                            roomId = prepared.roomId,
                            livekitRoomName = prepared.livekitRoomName,
                            memberId = targetId,
                            displayName = prepared.displayName,
                        )
                ) {
                    EncounterFloorState.GrantResult.Busy -> throw ConflictException("Someone has the floor")
                    EncounterFloorState.GrantResult.Full -> throw ServiceBusyException("Floor state full")
                    is EncounterFloorState.GrantResult.Granted -> {
                        // V1.9.143: a person of the congregation is about to speak into the room; the pulpit's loudspeaker would carry that voice into
                        // the recording, so a running pulpit recording ends BEFORE the right is raised (the state is set, the poller sees the grant).
                        pulpitRecording.stopSession(sessionRoomId = prepared.roomId, reason = PulpitStopReason.FLOOR_GRANTED)
                        try {
                            floorEnforcer.applyGrant(livekitRoomName = prepared.livekitRoomName, memberId = targetId)
                        } catch (e: LiveKitAdminException) {
                            floorState.remove(roomId = prepared.roomId, serial = result.grant.serial)
                            takeFloorBack(livekitRoomName = prepared.livekitRoomName, memberId = targetId)
                            throw ConflictException("The floor could not be given")
                        }
                        result.grant
                    }
                }
            }
        floorEnforcer.broadcast(livekitRoomName = prepared.livekitRoomName, grant = grant)
        return floorDto(grant = grant, callerId = current.memberId, isOffice = true)
    }

    override suspend fun extendFloor(
        spaceId: String,
        seconds: Int,
    ): EncounterFloorDto {
        val current = resolveCurrentMember(call)
        requireConferenceEnabled()
        requireFloorRate(memberId = current.memberId)
        val id = spaceId.toSpaceUuid()
        if (seconds !in ENCOUNTER_FLOOR_EXTEND_STEPS) throw BadRequestException("Invalid extension")
        val target =
            transaction {
                requireConferenceEligibleMembership(memberId = current.memberId)
                floorAuthorityInTx(space = loadSpace(spaceId = id), spaceId = id, memberId = current.memberId)
            }
        val grant =
            floorState.withSessionLock(roomId = target.roomId) {
                when (val result = floorState.extend(roomId = target.roomId, seconds = seconds)) {
                    EncounterFloorState.ExtendResult.NoGrant -> throw ConflictException("Nobody has the floor")
                    EncounterFloorState.ExtendResult.LimitReached -> throw BadRequestException("The maximum duration is reached")
                    is EncounterFloorState.ExtendResult.Extended -> result.grant
                }
            }
        floorEnforcer.broadcast(livekitRoomName = target.livekitRoomName, grant = grant)
        return floorDto(grant = grant, callerId = current.memberId, isOffice = true)
    }

    override suspend fun endFloor(spaceId: String) {
        val current = resolveCurrentMember(call)
        requireConferenceEnabled()
        requireFloorRate(memberId = current.memberId)
        val id = spaceId.toSpaceUuid()
        val ended =
            transaction {
                requireConferenceEligibleMembership(memberId = current.memberId)
                val space = loadSpace(spaceId = id)
                val session = EncounterSessions.openSession(spaceId = id) ?: throw ForbiddenException()
                val sessionRoomId = session[ConferenceRoomTable.id]
                val holder = floorState.current(sessionRoomId)?.memberId == current.memberId
                // The person who has the floor may hand it back; everybody else needs the office (and to be present).
                if (!holder) floorAuthorityInTx(space = space, spaceId = id, memberId = current.memberId)
                EndFloorTarget(roomId = sessionRoomId, holder = holder)
            }
        if (ended.holder) {
            // The holder may only end THEIR OWN floor: revoke() checks the member under the lock, so a floor that expired and went to
            // somebody else in the meantime stays untouched.
            floorEnforcer.revoke(roomId = ended.roomId, memberId = current.memberId, reason = RevokeReason.ENDED)
        } else {
            val grant = floorState.current(ended.roomId) ?: return
            floorEnforcer.revoke(roomId = ended.roomId, memberId = grant.memberId, reason = RevokeReason.ENDED)
        }
    }

    override suspend fun floorState(spaceId: String): EncounterFloorDto {
        val current = resolveCurrentMember(call)
        requireConferenceEnabled()
        requireWithinRate(limiter = floorStateRateLimiter, memberId = current.memberId)
        val id = spaceId.toSpaceUuid()
        val view =
            transaction {
                val status = requireConferenceEligibleMembership(memberId = current.memberId)
                loadVisibleSpace(spaceId = id, current = current, status = status)
                val session = EncounterSessions.openSession(spaceId = id) ?: throw ForbiddenException()
                val roomId = session[ConferenceRoomTable.id]
                if (!isPresentInTx(roomId = roomId, memberId = current.memberId)) throw ForbiddenException()
                FloorView(roomId = roomId, isOffice = EncounterRoles.roleOf(spaceId = id, memberId = current.memberId) != null)
            }
        return floorDto(grant = floorState.current(view.roomId), callerId = current.memberId, isOffice = view.isOffice)
    }

    private class EndFloorTarget(
        val roomId: Uuid,
        val holder: Boolean,
    )

    private class FloorView(
        val roomId: Uuid,
        val isOffice: Boolean,
    )

    private class FloorTarget(
        val roomId: Uuid,
        val livekitRoomName: String,
        val displayName: String = "",
    )

    /**
     * Inside a transaction: the caller is an ACTIVE PULPIT/STEWARD of THIS space, the space is not archived, a session is open and the
     * caller is present in it. BOARD/ADMIN without an office are no grantors. Every refusal is the same bare [ForbiddenException].
     */
    private fun floorAuthorityInTx(
        space: ResultRow,
        spaceId: Uuid,
        memberId: Uuid,
    ): FloorTarget {
        if (space[EncounterSpaceTable.archivedAt] != null) throw ForbiddenException()
        if (EncounterRoles.roleOf(spaceId = spaceId, memberId = memberId) == null) throw ForbiddenException()
        val session = EncounterSessions.openSession(spaceId = spaceId) ?: throw ForbiddenException()
        val roomId = session[ConferenceRoomTable.id]
        if (!isPresentInTx(roomId = roomId, memberId = memberId)) throw ForbiddenException()
        return FloorTarget(roomId = roomId, livekitRoomName = session[ConferenceRoomTable.livekitRoomName])
    }

    /** Inside a transaction: whether [targetId] may receive the floor now; a conflict otherwise. Returns the target with the display name. */
    private fun floorTargetInTx(
        authority: FloorTarget,
        spaceId: Uuid,
        callerId: Uuid,
        targetId: Uuid,
    ): FloorTarget {
        if (targetId == callerId) throw ConflictException("You cannot give yourself the floor")
        if (!isPresentInTx(roomId = authority.roomId, memberId = targetId)) throw ConflictException("The person is not present")
        if (EncounterRoles.hasAnyRoleRow(spaceId = spaceId, memberId = targetId)) throw ConflictException("An office holder needs no floor")
        if (moderationState.isSilenced(
                sessionRoomId = authority.roomId,
                memberId = targetId,
            )
        ) {
            throw ConflictException("The person is silenced")
        }
        if (tableState.assignmentOf(sessionRoomId = authority.roomId, memberId = targetId, now = Clock.System.now()) != null) {
            throw ConflictException("The person sits at a table")
        }
        val name =
            MemberTable
                .selectAll()
                .where { MemberTable.id eq targetId }
                .singleOrNull()
                ?.get(MemberTable.displayName) ?: throw ConflictException("The person is not present")
        return FloorTarget(roomId = authority.roomId, livekitRoomName = authority.livekitRoomName, displayName = name)
    }

    private fun isPresentInTx(
        roomId: Uuid,
        memberId: Uuid,
    ): Boolean =
        ConferenceParticipationTable
            .selectAll()
            .where { (ConferenceParticipationTable.roomId eq roomId) and (ConferenceParticipationTable.memberId eq memberId) }
            .limit(1)
            .any()

    /** The floor as [callerId] may see it (see [EncounterFloorDto]): holder and totals only for the office and the holder themselves. */
    private fun floorDto(
        grant: EncounterFloorState.Grant?,
        callerId: Uuid,
        isOffice: Boolean,
    ): EncounterFloorDto {
        val remaining = grant?.let { floorState.remainingSeconds(it) } ?: 0
        if (grant == null || grant.revoking || remaining <= 0) return EncounterFloorDto(active = false, remainingSeconds = 0)
        val self = grant.memberId == callerId
        val detailed = isOffice || self
        return EncounterFloorDto(
            active = true,
            remainingSeconds = remaining,
            totalSeconds = if (detailed) grant.totalSeconds else 0,
            maxReached = isOffice && grant.totalSeconds >= ENCOUNTER_FLOOR_MAX_TOTAL_SECONDS,
            holderMemberId = if (detailed) grant.memberId.toString() else null,
            holderDisplayName = if (detailed) grant.displayName else null,
            self = self,
        )
    }

    /** Best effort after a failed grant call: LiveKit may have applied the permission although the call reported a failure. */
    private suspend fun takeFloorBack(
        livekitRoomName: String,
        memberId: Uuid,
    ) {
        try {
            liveKitAdminClient.updateParticipantPermission(
                room = livekitRoomName,
                identity = memberId.toString(),
                permission = encounterFloorPermission(granted = false, canPublishData = true),
            )
        } catch (e: LiveKitAdminException) {
            logger.debug { "floor take-back failed" }
        }
    }

    /** Own helper: the burst limiter (1 per second) AND the budget (30 per minute) must both allow the call. */
    private fun requireFloorRate(memberId: Uuid) {
        val key = "member:$memberId"
        if (!floorBurstRateLimiter.checkAndRecord(key) || !floorRateLimiter.checkAndRecord(key)) {
            throw ConflictException("Too many requests -- try again later")
        }
    }

    // ── Tables (V1.9.80) ──────────────────────────────────────────────────

    override suspend fun joinTable(
        spaceId: String,
        table: Int,
        seat: Int,
    ): EncounterTableTokenDto {
        val current = resolveCurrentMember(call)
        requireConferenceEnabled()
        // Throttle FIRST, own exception type (see selectSeat): "seat taken" (ConflictException) must stay distinguishable from "slow down".
        requireSeatRate(limiter = tableRateLimiter, memberId = current.memberId)
        val id = spaceId.toSpaceUuid()
        val joined =
            transaction {
                val status = requireConferenceEligibleMembership(memberId = current.memberId)
                val space = loadVisibleSpace(spaceId = id, current = current, status = status)
                val tables = tablesOf(space)
                if (!tables.enabled) throw ForbiddenException()
                if (table !in 0 until tables.count || seat !in 0 until tables.seats) throw BadRequestException("Table or seat out of range")
                // V1.9.366: read inside the transaction before the join. Racy against a switch by design: switched ON just now, somebody may still
                // sit down freely once; switched OFF just now, one join gets "Knock required" and the client reloads. Never claimed as instant.
                val knocking = space[EncounterSpaceTable.knockingEnabled]
                val session = EncounterSessions.openSession(spaceId = id) ?: throw ForbiddenException()
                val roomId = session[ConferenceRoomTable.id]
                val view = presentViewInTx(roomId = roomId, spaceId = id, currentId = current.memberId)
                if (view.roleOf(current.memberId) != EncounterPresenceRole.CONGREGATION) throw ForbiddenException()
                if (moderationState.isBlocked(sessionRoomId = roomId, memberId = current.memberId)) throw ForbiddenException()
                // A silenced person must not get a live audio channel to others, and one sent back to the plenum stays away for a while.
                if (!mayUseTables(roomId = roomId, memberId = current.memberId, now = Clock.System.now())) throw ForbiddenException()
                val outcome =
                    tableState.join(
                        sessionRoomId = roomId,
                        memberId = current.memberId,
                        table = table,
                        seat = seat,
                        present = view.congregation(),
                        seatsPerTable = tables.seats,
                        now = Clock.System.now(),
                        // The ONLY seat path: a table token exists only for an assignment, and an assignment only comes out of this join.
                        admit = knockAdmit(enabled = knocking, sessionRoomId = roomId, memberId = current.memberId),
                    )
                when (outcome) {
                    EncounterTableState.JoinOutcome.KnockRequired -> throw KnockRequiredException()
                    EncounterTableState.JoinOutcome.Taken -> throw ConflictException("Seat taken")
                    EncounterTableState.JoinOutcome.Full -> throw ServiceBusyException("Table state full")
                    EncounterTableState.JoinOutcome.TooFast -> throw ServiceBusyException("Too many table changes -- please wait a moment")
                    is EncounterTableState.JoinOutcome.Ok -> {
                        // One place per person: a table seat frees the bench seat.
                        seatState.release(sessionRoomId = roomId, memberId = current.memberId)
                        mapState.leave(sessionRoomId = roomId, memberId = current.memberId)
                        // V1.9.366: a seat ends every own request and grant (also those for other tables).
                        knockState.forgetMember(sessionRoomId = roomId, memberId = current.memberId)
                        // V1.9.365: the epoch FIRST, the room option afterwards (a fresh read), so that a lock cannot be overtaken.
                        val epoch = tableState.cameraEpoch(roomId)
                        TableJoin(
                            roomId = roomId,
                            status = status,
                            displayName = view.displayNameOf(current.memberId),
                            assignment = outcome.assignment,
                            rotations = outcome.rotations,
                            cameraEpoch = epoch,
                            videoBubblesRoomOption = readVideoBubblesOption(spaceId = id),
                        )
                    }
                }
            }
        // V1.9.138: whoever has the floor of the plenum leaves it once the table seat is really assigned (one place per person). The empty
        // lock section is a barrier: a grant that passed its table check before the assignment finishes first and is then visible below;
        // a grant that starts later sees the assignment and is refused.
        floorState.withSessionLock(roomId = joined.roomId) {}
        floorEnforcer.endForMember(roomId = joined.roomId, memberId = current.memberId, reason = RevokeReason.MODERATED)
        applyRotations(joined.rotations)
        return mintTableToken(
            sessionRoomId = joined.roomId,
            memberId = current.memberId,
            status = joined.status,
            displayName = joined.displayName,
            assignment = joined.assignment,
            cameraEpoch = joined.cameraEpoch,
            videoBubblesRoomOption = joined.videoBubblesRoomOption,
        )
    }

    override suspend fun leaveTable(spaceId: String) {
        val current = resolveCurrentMember(call)
        requireSeatRate(limiter = tableRateLimiter, memberId = current.memberId)
        val id = spaceId.toSpaceUuid()
        val rooms =
            transaction {
                ConferenceRoomTable
                    .selectAll()
                    .where { ConferenceRoomTable.encounterSpaceId eq id }
                    .map { it[ConferenceRoomTable.id] }
            }
        val now = Clock.System.now()
        val leaves = rooms.map { tableState.leaveSelf(sessionRoomId = it, memberId = current.memberId, now = now) }
        // Nothing is changed for a throttled departure (it would rotate a shared table again and again).
        if (leaves.any { it.throttled }) throw ServiceBusyException("Too many table changes -- please wait a moment")
        applyRotations(leaves.mapNotNull { it.rotation })
    }

    override suspend fun tableToken(spaceId: String): EncounterTableTokenAnswer {
        val current = resolveCurrentMember(call)
        requireConferenceEnabled()
        requireSeatRate(limiter = tableTokenRateLimiter, memberId = current.memberId)
        val id = spaceId.toSpaceUuid()
        val found =
            transaction {
                val status = requireConferenceEligibleMembership(memberId = current.memberId)
                val space = loadVisibleSpace(spaceId = id, current = current, status = status)
                val session = EncounterSessions.openSession(spaceId = id) ?: return@transaction null
                val roomId = session[ConferenceRoomTable.id]
                val view =
                    try {
                        presentViewInTx(roomId = roomId, spaceId = id, currentId = current.memberId)
                    } catch (e: ForbiddenException) {
                        null // not present (any more)
                    }
                val allowed =
                    view != null &&
                        tablesOf(space).enabled &&
                        view.roleOf(current.memberId) == EncounterPresenceRole.CONGREGATION &&
                        !moderationState.isBlocked(sessionRoomId = roomId, memberId = current.memberId) &&
                        mayUseTables(roomId = roomId, memberId = current.memberId, now = Clock.System.now())
                // Not (or no longer) allowed to sit: drop the seat so the table rotates and no stale token keeps listening.
                val dropped = if (allowed) null else tableState.leave(sessionRoomId = roomId, memberId = current.memberId)
                val assignment =
                    if (allowed) {
                        tableState.assignmentOf(
                            sessionRoomId = roomId,
                            memberId = current.memberId,
                            now = Clock.System.now(),
                        )
                    } else {
                        null
                    }
                val epoch = tableState.cameraEpoch(roomId)
                TableLookup(
                    roomId = roomId,
                    status = status,
                    displayName = view?.displayNameOf(current.memberId),
                    assignment = assignment,
                    rotations = listOfNotNull(dropped),
                    cameraEpoch = epoch,
                    videoBubblesRoomOption = readVideoBubblesOption(spaceId = id),
                )
            } ?: return EncounterTableTokenAnswer()
        applyRotations(found.rotations)
        val assignment = found.assignment ?: return EncounterTableTokenAnswer()
        return EncounterTableTokenAnswer(
            token =
                mintTableToken(
                    sessionRoomId = found.roomId,
                    memberId = current.memberId,
                    status = found.status,
                    displayName = found.displayName ?: return EncounterTableTokenAnswer(),
                    assignment = assignment,
                    cameraEpoch = found.cameraEpoch,
                    videoBubblesRoomOption = found.videoBubblesRoomOption,
                ),
        )
    }

    override suspend fun listTables(spaceId: String): List<EncounterTableDto> {
        val current = resolveCurrentMember(call)
        requireWithinRate(limiter = listRateLimiter, memberId = current.memberId)
        val id = spaceId.toSpaceUuid()
        val listed =
            transaction {
                val status = requireConferenceEligibleMembership(memberId = current.memberId)
                val space = loadVisibleSpace(spaceId = id, current = current, status = status)
                val tables = tablesOf(space)
                val session = EncounterSessions.openSession(spaceId = id) ?: throw ForbiddenException()
                val roomId = session[ConferenceRoomTable.id]
                val view = presentViewInTx(roomId = roomId, spaceId = id, currentId = current.memberId)
                if (!tables.enabled) return@transaction TableListing(tables = emptyList(), rotations = emptyList())
                val snapshot = tableState.snapshot(sessionRoomId = roomId, present = view.congregation(), now = Clock.System.now())
                val knocking = space[EncounterSpaceTable.knockingEnabled]
                val myTable = snapshot.positions[current.memberId]?.first
                TableListing(
                    tables =
                        (0 until tables.count).map { index ->
                            EncounterTableDto(
                                table = index,
                                seats = tables.seats,
                                occupiedSeats = snapshot.occupied[index].orEmpty().sorted(),
                                quieted = index in snapshot.quieted,
                                knockRequired = knocking && myTable != index && snapshot.occupied[index].orEmpty().isNotEmpty(),
                            )
                        },
                    rotations = snapshot.rotations,
                )
            }
        applyRotations(listed.rotations)
        return listed.tables
    }

    override suspend fun quietTable(
        spaceId: String,
        table: Int,
        quiet: Boolean,
    ) {
        val current = resolveCurrentMember(call)
        requireConferenceEnabled()
        requireWithinRate(limiter = moderationRateLimiter, memberId = current.memberId)
        val id = spaceId.toSpaceUuid()
        val roomId =
            transaction {
                requireConferenceEligibleMembership(memberId = current.memberId)
                val space = loadSpace(spaceId = id)
                requireSpaceModerator(spaceId = id, current = current)
                val tables = tablesOf(space)
                if (!tables.enabled) throw ForbiddenException()
                if (table !in 0 until tables.count) throw BadRequestException("Table out of range")
                val open = EncounterSessions.openSession(spaceId = id) ?: throw ConflictException(SPACE_CLOSED_MESSAGE)
                open[ConferenceRoomTable.id]
            }
        val now = Clock.System.now()
        val until = if (quiet) now + ENCOUNTER_TABLE_QUIET_MINUTES.minutes else null
        applyRotations(listOfNotNull(tableState.quiet(sessionRoomId = roomId, table = table, until = until, now = now)))
    }

    override suspend fun sendToPlenum(
        spaceId: String,
        memberId: String,
    ) {
        val current = resolveCurrentMember(call)
        requireConferenceEnabled()
        requireWithinRate(limiter = moderationRateLimiter, memberId = current.memberId)
        val id = spaceId.toSpaceUuid()
        val targetId = memberId.toBodyUuid()
        if (targetId == current.memberId) throw ConflictException("You cannot moderate yourself")
        val session =
            transaction {
                requireConferenceEligibleMembership(memberId = current.memberId)
                moderationSessionInTx(spaceId = id, targetId = targetId, current = current)
            }
        val roomId = session[ConferenceRoomTable.id]
        // Recorded BEFORE the table is left, like a block: otherwise the person could sit down again right away (and each return rotates
        // a table). A full list still sends the person back, but the caller is told that the ban is missing.
        val now = Clock.System.now()
        val recorded =
            moderationState.banFromTables(
                sessionRoomId = roomId,
                memberId = targetId,
                until = now + ENCOUNTER_TABLE_PLENUM_BAN_SECONDS.seconds,
                now = now,
                privileged = current.isPrivileged,
            )
        applyRotations(listOfNotNull(tableState.leave(sessionRoomId = roomId, memberId = targetId)))
        knockState.forgetMember(sessionRoomId = roomId, memberId = targetId)
        if (!recorded) throw ConflictException("The moderation list of this session is full")
    }

    // ── Knocking at occupied tables (V1.9.366) ────────────────────────────
    //
    // Everything below is memory only: no logger call, no audit entry, no transaction side effect (see EncounterKnockState). Person and table
    // come from the session or are checked on the server; an id from the client is never trusted. `joinTable` is the ONLY path to a seat (and a
    // table token only exists for an existing assignment), so without a grant there is neither a seat nor a token at an occupied table.
    // Office holders (PULPIT/STEWARD/...) are no congregation and cannot sit at a table, hence cannot knock or answer; moderation has no bypass.

    /** The admit gate for [EncounterTableState.join]: `null` when knocking is off (nothing changes for such a room). */
    private fun knockAdmit(
        enabled: Boolean,
        sessionRoomId: Uuid,
        memberId: Uuid,
    ): ((Int) -> Boolean)? =
        if (enabled) {
            fun(table: Int): Boolean = knockState.consumeGrant(sessionRoomId = sessionRoomId, requesterId = memberId, table = table)
        } else {
            null
        }

    private fun requireKnockRate(
        limiter: FederationInboxRateLimiter,
        memberId: Uuid,
    ) {
        if (!limiter.checkAndRecord("member:$memberId")) {
            knockStats.knockRateLimited()
            throw ServiceBusyException("Too many requests")
        }
    }

    /** The shared gate of every knock call (same order as [joinTable]): present congregation, not blocked, may use tables. */
    private fun knockGateInTx(
        id: Uuid,
        current: CurrentMember,
        requireSeatedAtTable: Boolean,
    ): KnockGate {
        val status = requireConferenceEligibleMembership(memberId = current.memberId)
        val space = loadVisibleSpace(spaceId = id, current = current, status = status)
        val tables = tablesOf(space)
        if (!tables.enabled || !space[EncounterSpaceTable.knockingEnabled]) throw ForbiddenException()
        val session = EncounterSessions.openSession(spaceId = id) ?: throw ForbiddenException()
        val roomId = session[ConferenceRoomTable.id]
        val view = presentViewInTx(roomId = roomId, spaceId = id, currentId = current.memberId)
        if (view.roleOf(current.memberId) != EncounterPresenceRole.CONGREGATION) throw ForbiddenException()
        val now = Clock.System.now()
        if (moderationState.isBlocked(sessionRoomId = roomId, memberId = current.memberId)) throw ForbiddenException()
        if (!mayUseTables(roomId = roomId, memberId = current.memberId, now = now)) throw ForbiddenException()
        val mine = tableState.assignmentOf(sessionRoomId = roomId, memberId = current.memberId, now = now)
        if (requireSeatedAtTable && mine == null) throw ForbiddenException()
        return KnockGate(roomId = roomId, tables = tables, view = view, myTable = mine?.table)
    }

    private class KnockGate(
        val roomId: Uuid,
        val tables: EncounterTablesConfig,
        val view: PresentView,
        val myTable: Int?,
    )

    private fun knockSeconds(left: kotlin.time.Duration): Int = ((left.inWholeMilliseconds + 999) / 1000).toInt().coerceAtLeast(0)

    override suspend fun knock(
        spaceId: String,
        table: Int,
    ): EncounterKnockAnswerDto {
        val current = resolveCurrentMember(call)
        requireConferenceEnabled()
        // Throttle FIRST, own exception type (see selectSeat).
        requireKnockRate(limiter = knockRateLimiter, memberId = current.memberId)
        val id = spaceId.toSpaceUuid()
        return transaction {
            val gate = knockGateInTx(id = id, current = current, requireSeatedAtTable = false)
            if (table !in 0 until gate.tables.count) throw BadRequestException("Table out of range")
            if (gate.myTable == table) return@transaction EncounterKnockAnswerDto(outcome = EncounterKnockOutcome.NOT_NEEDED)
            val others =
                tableState.othersPresentAt(
                    sessionRoomId = gate.roomId,
                    table = table,
                    memberId = current.memberId,
                    present = gate.view.congregation(),
                )
            if (others == 0) return@transaction EncounterKnockAnswerDto(outcome = EncounterKnockOutcome.NOT_NEEDED)
            if (others >= gate.tables.seats) return@transaction EncounterKnockAnswerDto(outcome = EncounterKnockOutcome.TABLE_BUSY)
            when (val outcome = knockState.knock(sessionRoomId = gate.roomId, requesterId = current.memberId, table = table)) {
                is EncounterKnockState.KnockOutcome.Pending -> {
                    knockStats.knockRequested()
                    EncounterKnockAnswerDto(outcome = EncounterKnockOutcome.PENDING)
                }
                is EncounterKnockState.KnockOutcome.Cooldown ->
                    EncounterKnockAnswerDto(outcome = EncounterKnockOutcome.COOLDOWN, retryAfterSeconds = knockSeconds(outcome.retryAfter))
                EncounterKnockState.KnockOutcome.Busy -> EncounterKnockAnswerDto(outcome = EncounterKnockOutcome.BUSY)
                EncounterKnockState.KnockOutcome.TableBusy -> EncounterKnockAnswerDto(outcome = EncounterKnockOutcome.TABLE_BUSY)
                EncounterKnockState.KnockOutcome.Full -> throw ServiceBusyException("Knocking is busy")
            }
        }
    }

    override suspend fun answerKnock(
        spaceId: String,
        requestId: String,
        accept: Boolean,
    ): EncounterKnockReply {
        val current = resolveCurrentMember(call)
        requireConferenceEnabled()
        requireKnockRate(limiter = knockRateLimiter, memberId = current.memberId)
        val id = spaceId.toSpaceUuid()
        // An id that does not parse is answered exactly like an unknown one (GONE) -- never a BadRequest, never an oracle.
        val request = runCatching { Uuid.parse(requestId) }.getOrNull()
        return transaction {
            val gate = knockGateInTx(id = id, current = current, requireSeatedAtTable = true)
            val myTable = gate.myTable ?: throw ForbiddenException()
            if (request == null) return@transaction EncounterKnockReply.GONE
            val congregation = gate.view.congregation()
            val open = knockState.incoming(sessionRoomId = gate.roomId, table = myTable).firstOrNull { it.requestId == request }
            if (open != null && open.requesterId !in congregation) {
                knockState.forgetMember(sessionRoomId = gate.roomId, memberId = open.requesterId)
                return@transaction EncounterKnockReply.GONE
            }
            var accepting = accept
            var full = false
            if (open != null && accepting) {
                val seated =
                    tableState.othersPresentAt(
                        sessionRoomId = gate.roomId,
                        table = myTable,
                        memberId = open.requesterId,
                        present = congregation,
                    )
                if (seated >= gate.tables.seats) {
                    // The table filled up meanwhile: the request closes (the requester sees it as closed + full), nobody is let in.
                    accepting = false
                    full = true
                }
            }
            when (knockState.answer(sessionRoomId = gate.roomId, requestId = request, responderTable = myTable, accept = accepting)) {
                EncounterKnockState.AnswerOutcome.Granted -> {
                    knockStats.knockGranted()
                    EncounterKnockReply.ACCEPTED
                }
                EncounterKnockState.AnswerOutcome.Declined -> {
                    knockStats.knockClosed()
                    if (full) EncounterKnockReply.TABLE_FULL else EncounterKnockReply.DECLINED
                }
                EncounterKnockState.AnswerOutcome.AlreadyAnswered -> EncounterKnockReply.ALREADY_ANSWERED
                EncounterKnockState.AnswerOutcome.Gone -> EncounterKnockReply.GONE
            }
        }
    }

    override suspend fun withdrawKnock(spaceId: String) {
        val current = resolveCurrentMember(call)
        requireConferenceEnabled()
        requireKnockRate(limiter = knockRateLimiter, memberId = current.memberId)
        val id = spaceId.toSpaceUuid()
        // Only the caller's OWN request and grant are touched, so no further authorization is needed; idempotent, no existence oracle.
        val roomId =
            transaction {
                requireConferenceEligibleMembership(memberId = current.memberId)
                EncounterSessions.openSession(spaceId = id)?.get(ConferenceRoomTable.id)
            } ?: return
        knockState.withdraw(sessionRoomId = roomId, requesterId = current.memberId)
    }

    override suspend fun knockState(spaceId: String): EncounterKnockStateDto {
        val current = resolveCurrentMember(call)
        requireConferenceEnabled()
        requireKnockRate(limiter = knockStateRateLimiter, memberId = current.memberId)
        val id = spaceId.toSpaceUuid()
        return transaction {
            val status = requireConferenceEligibleMembership(memberId = current.memberId)
            val space = loadVisibleSpace(spaceId = id, current = current, status = status)
            val tables = tablesOf(space)
            if (!tables.enabled || !space[EncounterSpaceTable.knockingEnabled]) return@transaction EncounterKnockStateDto()
            val session = EncounterSessions.openSession(spaceId = id) ?: return@transaction EncounterKnockStateDto()
            val roomId = session[ConferenceRoomTable.id]
            val view = presentViewInTx(roomId = roomId, spaceId = id, currentId = current.memberId)
            if (view.roleOf(current.memberId) != EncounterPresenceRole.CONGREGATION) {
                knockState.forgetMember(sessionRoomId = roomId, memberId = current.memberId)
                return@transaction EncounterKnockStateDto(enabled = true)
            }
            val congregation = view.congregation()
            val mine = tableState.assignmentOf(sessionRoomId = roomId, memberId = current.memberId, now = Clock.System.now())
            // Lazy validation: the target table emptied (close it), or the person sits at the target table by now (nothing left to ask).
            var own = knockState.own(sessionRoomId = roomId, requesterId = current.memberId)
            val target = own.table
            if (target != null && (own.status == EncounterKnockStatus.PENDING || own.status == EncounterKnockStatus.GRANTED)) {
                val others =
                    tableState.othersPresentAt(
                        sessionRoomId = roomId,
                        table = target,
                        memberId = current.memberId,
                        present = congregation,
                    )
                if (others == 0) {
                    knockState.closeTable(sessionRoomId = roomId, table = target)
                } else if (mine?.table == target) {
                    knockState.forgetMember(sessionRoomId = roomId, memberId = current.memberId)
                }
                own = knockState.own(sessionRoomId = roomId, requesterId = current.memberId)
            }
            val ownTable = own.table
            val tableFull =
                ownTable != null &&
                    (own.status == EncounterKnockStatus.GRANTED || own.status == EncounterKnockStatus.CLOSED) &&
                    tableState.othersPresentAt(
                        sessionRoomId = roomId,
                        table = ownTable,
                        memberId = current.memberId,
                        present = congregation,
                    ) >=
                    tables.seats
            val incoming =
                if (mine == null) {
                    emptyList()
                } else {
                    knockState
                        .incoming(sessionRoomId = roomId, table = mine.table)
                        .filter { it.requesterId in congregation }
                        .map {
                            EncounterKnockIncomingDto(
                                requestId = it.requestId.toString(),
                                initials = encounterMapWireInitials(view.displayNameOf(it.requesterId)),
                                secondsLeft = knockSeconds(it.left),
                            )
                        }
                }
            EncounterKnockStateDto(
                enabled = true,
                own =
                    EncounterKnockOwnDto(
                        status = own.status,
                        table = own.table,
                        secondsLeft = knockSeconds(own.left),
                        retryAfterSeconds = knockSeconds(own.retryAfter),
                        tableFull = tableFull,
                    ),
                incoming = incoming,
            )
        }
    }

    /** Silenced people and people recently sent back to the plenum may not sit at a table (a table room is a live audio channel). */
    private fun mayUseTables(
        roomId: Uuid,
        memberId: Uuid,
        now: kotlin.time.Instant,
    ): Boolean =
        !moderationState.isSilenced(sessionRoomId = roomId, memberId = memberId) &&
            !moderationState.isTableBanned(sessionRoomId = roomId, memberId = memberId, now = now)

    private class TableJoin(
        val roomId: Uuid,
        val status: MemberStatus,
        val displayName: String,
        val assignment: EncounterTableState.Assignment,
        val rotations: List<EncounterTableState.Rotation>,
        /** V1.9.365: the camera epoch read BEFORE [videoBubblesRoomOption] was read (see [mintTableToken]). */
        val cameraEpoch: Long,
        val videoBubblesRoomOption: Boolean,
    )

    private class TableLookup(
        val roomId: Uuid,
        val status: MemberStatus,
        val displayName: String?,
        val assignment: EncounterTableState.Assignment?,
        val rotations: List<EncounterTableState.Rotation>,
        val cameraEpoch: Long,
        val videoBubblesRoomOption: Boolean,
    )

    private class TableListing(
        val tables: List<EncounterTableDto>,
        val rotations: List<EncounterTableState.Rotation>,
    )

    /**
     * Mints the token of the caller's table room (30 s, microphone only, no data channel; `canPublish` off while the table is quieted) plus
     * TURN credentials with the PLENUM lifetime (coturn re-checks the credential on every allocation refresh -- a 30 s credential would cut the audio of
     * everybody behind a relay). The name is the INITIALS only. Afterwards the assignment is re-read: if the table rotated meanwhile
     * the token points at a deleted room and is not returned -- a new one is minted for the current assignment (bounded); a conflict
     * only remains if the person does not sit at a table any more.
     */
    private fun mintTableToken(
        sessionRoomId: Uuid,
        memberId: Uuid,
        status: MemberStatus,
        displayName: String,
        assignment: EncounterTableState.Assignment,
        cameraEpoch: Long,
        videoBubblesRoomOption: Boolean,
    ): EncounterTableTokenDto {
        var current = assignment
        // The caller already sits at the table (joinTable) -- a rotation in between (another person left, a quiet) must not turn into an
        // error that leaves a seat without a client: mint again for the current assignment. Bounded; "not seated any more" is a real conflict.
        repeat(TABLE_TOKEN_MINT_ATTEMPTS) {
            // V1.9.365: the camera is wanted only with the instance switch, the room option, an ACTIVE member, no quiet, no silence and no bar.
            val cameraWanted =
                videoConfig.enabled &&
                    videoBubblesRoomOption &&
                    status in MemberStatusSets.ENCOUNTER_TABLE_CAMERA_PUBLISHER &&
                    !current.quieted &&
                    !moderationState.isSilenced(sessionRoomId = sessionRoomId, memberId = memberId) &&
                    !tableState.isCameraBarred(sessionRoomId = sessionRoomId, memberId = memberId)
            var minted =
                mintTableTokenFor(
                    memberId = memberId,
                    status = status,
                    displayName = displayName,
                    assignment = current,
                    cameraAllowed = cameraWanted,
                )
            val still = tableState.assignmentOf(sessionRoomId = sessionRoomId, memberId = memberId, now = Clock.System.now())
            if (still == null) throw ConflictException("The table changed -- please try again")
            if (still.room == current.room && still.generation == current.generation) {
                // The grant is recorded atomically against room, generation and epoch; if that fails the token (with camera) is discarded.
                val granted =
                    cameraWanted &&
                        tableState.commitCameraGrant(
                            sessionRoomId = sessionRoomId,
                            memberId = memberId,
                            room = current.room,
                            generation = current.generation,
                            epoch = cameraEpoch,
                        )
                if (cameraWanted && !granted) {
                    minted =
                        mintTableTokenFor(
                            memberId = memberId,
                            status = status,
                            displayName = displayName,
                            assignment = current,
                            cameraAllowed = false,
                        )
                }
                return tableTokenDto(
                    sessionRoomId = sessionRoomId,
                    memberId = memberId,
                    displayName = displayName,
                    minted = minted,
                    assignment = current,
                    canPublishCamera = granted,
                )
            }
            current = still
        }
        throw ConflictException("The table changed -- please try again")
    }

    private class MintedTableToken(
        val jwt: String,
        val expiresAt: kotlin.time.Instant,
        val turnServers: List<ConferenceTurnServer>,
    )

    private fun mintTableTokenFor(
        memberId: Uuid,
        status: MemberStatus,
        displayName: String,
        assignment: EncounterTableState.Assignment,
        cameraAllowed: Boolean,
    ): MintedTableToken {
        val canPublish = !assignment.quieted
        val minted =
            LiveKitAccessToken.mintTableParticipantToken(
                apiKey = config.apiKey,
                apiSecret = config.apiSecret,
                roomName = assignment.room,
                identity = memberId.toString(),
                displayName = encounterMapInitials(displayName),
                ttl = TABLE_TOKEN_TTL_SECONDS.seconds,
                canPublish = canPublish,
                cameraAllowed = cameraAllowed,
            )
        val plenumTtl = if (status in MemberStatusSets.CONFERENCE_GUEST) config.guestTokenTtlMinutes else config.tokenTtlMinutes
        return MintedTableToken(
            jwt = minted.jwt,
            expiresAt = minted.expiresAt,
            turnServers = mintTurnServers(memberId = memberId, ttlMinutes = plenumTtl),
        )
    }

    private fun tableTokenDto(
        sessionRoomId: Uuid,
        memberId: Uuid,
        displayName: String,
        minted: MintedTableToken,
        assignment: EncounterTableState.Assignment,
        canPublishCamera: Boolean,
    ): EncounterTableTokenDto =
        EncounterTableTokenDto(
            join =
                ConferenceJoinTokenDto(
                    roomId = sessionRoomId.toString(),
                    livekitRoomName = assignment.room,
                    serverUrl = config.livekitUrl,
                    token = minted.jwt,
                    identity = memberId.toString(),
                    displayName = encounterMapInitials(displayName),
                    role = ConferenceRole.PARTICIPANT,
                    expiresAt = minted.expiresAt.toLocalDateTime(ServerClock.zone),
                    turnServers = minted.turnServers,
                ),
            canPublish = !assignment.quieted,
            table = assignment.table,
            tableSeat = assignment.seat,
            canPublishCamera = canPublishCamera,
        )

    /** V1.9.365: a FRESH read of the room option (called right after the camera epoch was read). Never cached. */
    private fun readVideoBubblesOption(spaceId: Uuid): Boolean =
        EncounterSpaceTable
            .select(EncounterSpaceTable.videoBubblesEnabled)
            .where { EncounterSpaceTable.id eq spaceId }
            .singleOrNull()
            ?.get(EncounterSpaceTable.videoBubblesEnabled) ?: false

    /** Carries out the LiveKit side of table rotations. Never inside a transaction. */
    private suspend fun applyRotations(rotations: Collection<EncounterTableState.Rotation>) {
        if (rotations.isNotEmpty()) EncounterTableRooms.apply(liveKit = liveKitAdminClient, rotations = rotations)
    }

    private fun requireTablesFitProfile(
        tables: EncounterTablesConfig,
        profile: EncounterProfile,
    ) {
        if (tables.enabled && profile != EncounterProfile.ASSEMBLY) {
            throw BadRequestException("Tables are only available in the assembly profile")
        }
    }

    private fun requireLayoutFitsProfile(
        layout: EncounterRoomLayout,
        profile: EncounterProfile,
    ) {
        if (!layout.allowedFor(profile)) {
            throw BadRequestException("The room template $layout does not fit the profile $profile")
        }
    }

    private fun requireMapFitsProfile(
        mapEnabled: Boolean,
        profile: EncounterProfile,
    ) {
        if (mapEnabled && profile != EncounterProfile.ASSEMBLY) {
            throw BadRequestException("The map is only available in the assembly profile")
        }
    }

    private fun requireProximityFits(
        enabled: Boolean,
        mapEnabled: Boolean,
        profile: EncounterProfile,
    ) {
        if (!enabled) return
        if (!proximityConfig.enabled) throw BadRequestException("Proximity audio is not available on this instance")
        if (!mapEnabled || profile != EncounterProfile.ASSEMBLY) {
            throw BadRequestException("Proximity audio needs the map in the assembly profile")
        }
    }

    /**
     * V1.9.365: the structural fit of the video bubble option (BadRequest). [checkInstance] = the instance switch must be on (only when the
     * option is newly switched on -- a stored ON never blocks editing the room). The participant limit must be explicit and at most
     * [ENCOUNTER_VIDEO_BUBBLE_ROOM_MAX_PARTICIPANTS] (also the CHECK constraint of V186; `null` would clamp to the conference default).
     */
    private fun requireVideoBubblesFit(
        enabled: Boolean,
        profile: EncounterProfile,
        tablesEnabled: Boolean,
        maxParticipants: Int?,
        checkInstance: Boolean,
    ) {
        if (!enabled) return
        if (checkInstance && !videoConfig.enabled) throw BadRequestException("Video bubbles are not available on this instance")
        if (profile != EncounterProfile.ASSEMBLY ||
            !tablesEnabled
        ) {
            throw BadRequestException("Video bubbles need tables in the assembly profile")
        }
        if (maxParticipants == null || maxParticipants > ENCOUNTER_VIDEO_BUBBLE_ROOM_MAX_PARTICIPANTS) {
            throw BadRequestException("Video bubbles need a participant limit of at most $ENCOUNTER_VIDEO_BUBBLE_ROOM_MAX_PARTICIPANTS")
        }
    }

    /** V1.9.366: knocking needs the assembly profile and tables (the CHECK of V187). A flag that was SENT as ON for a room without them is a BadRequest. */
    private fun requireKnockingFits(
        enabled: Boolean,
        profile: EncounterProfile,
        tablesEnabled: Boolean,
    ) {
        if (!enabled) return
        if (profile != EncounterProfile.ASSEMBLY ||
            !tablesEnabled
        ) {
            throw BadRequestException("Knocking needs tables in the assembly profile")
        }
    }

    // ── Grid map (V1.9.166) ───────────────────────────────────────────────

    override suspend fun mapEnter(spaceId: String): EncounterMapSelfDto {
        val current = resolveCurrentMember(call)
        requireConferenceEnabled()
        // Throttle FIRST, own exception type (see selectSeat).
        requireSeatRate(limiter = mapEnterRateLimiter, memberId = current.memberId)
        val id = spaceId.toSpaceUuid()
        val gate = transaction { mapGateInTx(spaceId = id, current = current, walking = true) }
        val outcome =
            mapState.enter(
                spaceId = id,
                sessionRoomId = gate.roomId,
                livekitRoom = gate.livekitRoomName,
                layout = gate.layout,
                tablesEnabled = gate.tablesEnabled,
                memberId = current.memberId,
                initials = encounterMapWireInitials(gate.displayName),
            )
        val entered = (outcome as? EncounterMapState.EnterOutcome.Ok) ?: throw ServiceBusyException("Map full")
        // One place per person: a bench seat and a table seat make way. A throttled departure from a shared table changes NOTHING (the map entry
        // is taken back), exactly like leaveTable.
        val left = tableState.leaveSelf(sessionRoomId = gate.roomId, memberId = current.memberId, now = Clock.System.now())
        if (left.throttled) {
            mapState.leave(sessionRoomId = gate.roomId, memberId = current.memberId)
            throw ServiceBusyException("Too many table changes -- please wait a moment")
        }
        seatState.release(sessionRoomId = gate.roomId, memberId = current.memberId)
        applyRotations(listOfNotNull(left.rotation))
        return entered.self
    }

    override suspend fun mapStep(
        spaceId: String,
        direction: EncounterMapFacing,
    ): EncounterMapSelfDto {
        val current = resolveCurrentMember(call)
        requireSeatRate(limiter = mapMoveRateLimiter, memberId = current.memberId)
        val id = spaceId.toSpaceUuid()
        // Memory only, deliberately no database access per step (25 people x 8 steps a second would be a DoS surface). The authority is the entry
        // that mapEnter created after the full database check; it is removed by the hooks at once and re-checked by the reconciler.
        return when (val moved = mapState.step(spaceId = id, memberId = current.memberId, dir = direction)) {
            is EncounterMapState.MoveOutcome.Done -> moved.self
            EncounterMapState.MoveOutcome.NotOnMap -> throw ForbiddenException()
        }
    }

    override suspend fun mapTeleport(
        spaceId: String,
        anchor: EncounterMapAnchor,
    ): EncounterMapSelfDto {
        val current = resolveCurrentMember(call)
        requireSeatRate(limiter = mapMoveRateLimiter, memberId = current.memberId)
        val id = spaceId.toSpaceUuid()
        return when (val moved = mapState.teleport(spaceId = id, memberId = current.memberId, anchor = anchor)) {
            is EncounterMapState.MoveOutcome.Done -> moved.self
            EncounterMapState.MoveOutcome.NotOnMap -> throw ForbiddenException()
        }
    }

    override suspend fun mapTeleportToTable(
        spaceId: String,
        table: Int,
    ): EncounterMapSelfDto {
        val current = resolveCurrentMember(call)
        // Throttle FIRST, the same limiter as step and teleport. Memory only, no database access per jump.
        requireSeatRate(limiter = mapMoveRateLimiter, memberId = current.memberId)
        val id = spaceId.toSpaceUuid()
        return when (val jumped = mapState.teleportToSpot(spaceId = id, memberId = current.memberId, spot = table)) {
            is EncounterMapState.SpotJumpOutcome.Done -> jumped.self
            // Guest, map off, church profile, foreign space: all end here, nobody learns anything about the template.
            EncounterMapState.SpotJumpOutcome.NotOnMap -> throw ForbiddenException()
            // A fixed message: no index is ever echoed.
            EncounterMapState.SpotJumpOutcome.NoSuchSpot -> throw BadRequestException("Invalid table")
        }
    }

    override suspend fun mapLeave(spaceId: String) {
        val current = resolveCurrentMember(call)
        requireSeatRate(limiter = leaveRateLimiter, memberId = current.memberId)
        val id = spaceId.toSpaceUuid()
        val rooms =
            transaction {
                if (mapMemberStatus(current) != MemberStatus.ACTIVE) throw ForbiddenException()
                ConferenceRoomTable
                    .selectAll()
                    .where { ConferenceRoomTable.encounterSpaceId eq id }
                    .map { it[ConferenceRoomTable.id] }
            }
        rooms.forEach { mapState.leave(sessionRoomId = it, memberId = current.memberId) }
    }

    override suspend fun mapSnapshot(spaceId: String): EncounterMapSnapshotDto {
        val current = resolveCurrentMember(call)
        requireSeatRate(limiter = mapSnapshotRateLimiter, memberId = current.memberId)
        val id = spaceId.toSpaceUuid()
        // Office holders may look (read only); they never walk.
        val gate = transaction { mapGateInTx(spaceId = id, current = current, walking = false) }
        val registered =
            mapState.addViewer(
                spaceId = id,
                sessionRoomId = gate.roomId,
                livekitRoom = gate.livekitRoomName,
                layout = gate.layout,
                tablesEnabled = gate.tablesEnabled,
                memberId = current.memberId,
            )
        if (!registered) throw ServiceBusyException("Map viewers full")
        return mapState.snapshot(sessionRoomId = gate.roomId, memberId = current.memberId)
    }

    /** What [mapGateInTx] derives: the open session the caller is present in. */
    private class MapGate(
        val roomId: Uuid,
        val livekitRoomName: String,
        val layout: EncounterRoomLayout,
        val tablesEnabled: Boolean,
        val displayName: String,
        val proximityAudioEnabled: Boolean = false,
    )

    /** The status of an ACTIVE-or-not caller; EVERY refusal (also an unverified friend) is the same bare [ForbiddenException]. */
    private fun mapMemberStatus(current: CurrentMember): MemberStatus =
        try {
            requireConferenceEligibleMembership(memberId = current.memberId)
        } catch (e: ForbiddenException) {
            throw ForbiddenException()
        }

    override suspend fun lockVideoBubbles(spaceId: String): EncounterSpaceDto {
        val current = resolveCurrentMember(call)
        requireConferenceEnabled()
        requireWithinRate(limiter = moderationRateLimiter, memberId = current.memberId)
        val id = spaceId.toSpaceUuid()
        val now = nowLocalDateTime()
        var openRoomId: Uuid? = null
        val dto =
            transaction {
                // A guest or a friend is refused BEFORE the space is looked up (no existence oracle), like the map.
                if (mapMemberStatus(current) != MemberStatus.ACTIVE) throw ForbiddenException()
                try {
                    lockSpace(spaceId = id)
                } catch (e: NotFoundException) {
                    throw ForbiddenException()
                }
                requireSpaceModerator(spaceId = id, current = current)
                val before = loadSpace(spaceId = id)
                openRoomId = EncounterSessions.openSession(spaceId = id)?.get(ConferenceRoomTable.id)
                if (before[EncounterSpaceTable.videoBubblesEnabled]) {
                    EncounterSpaceTable.update({ EncounterSpaceTable.id eq id }) {
                        it[EncounterSpaceTable.videoBubblesEnabled] = false
                        it[EncounterSpaceTable.updatedAt] = now
                    }
                    // Only the room configuration is audited -- never a person, a camera state or a grant.
                    AuditLogRecorder.record(
                        actorMemberId = current.memberId,
                        actorRole = current.role,
                        entityType = AuditEntityType.ENCOUNTER_SPACE,
                        entityId = id,
                        action = AuditAction.UPDATE,
                        before = EncounterSpaceViews.configSnapshot(before),
                        after = EncounterSpaceViews.configSnapshot(loadSpace(spaceId = id)),
                    )
                }
                EncounterSpaceViews
                    .toDtos(
                        rows = listOf(loadSpace(spaceId = id)),
                        current = current,
                        config = config,
                        proximityOffered = proximityConfig.enabled,
                        videoBubblesOffered = videoConfig.enabled,
                    ).single()
            }
        // After the commit, outside any transaction. Also when the option was already off (fail closed): every camera of the session ends.
        openRoomId?.let { applyRotations(tableState.revokeCameras(it)) }
        return dto
    }

    /**
     * The gate of the map RPCs that need the database ([mapEnter], [mapSnapshot]). **Every** refusal is the same bare [ForbiddenException]; the
     * order is deliberate: (1) the caller's status -- a guest or friend is refused BEFORE the space is even looked up, so there is no
     * existence oracle for them; (2) the space is visible; (3) assembly profile with the map on; (4) the session is open; (5) the caller is
     * present; (6) for [walking]: no office; (7) for [walking]: not removed or silenced.
     */
    private fun mapGateInTx(
        spaceId: Uuid,
        current: CurrentMember,
        walking: Boolean,
    ): MapGate {
        val status = mapMemberStatus(current)
        if (status != MemberStatus.ACTIVE) throw ForbiddenException()
        val space =
            try {
                loadVisibleSpace(spaceId = spaceId, current = current, status = status)
            } catch (e: NotFoundException) {
                throw ForbiddenException()
            }
        if (profileOf(space) != EncounterProfile.ASSEMBLY || !space[EncounterSpaceTable.mapEnabled]) throw ForbiddenException()
        val session = EncounterSessions.openSession(spaceId = spaceId) ?: throw ForbiddenException()
        val roomId = session[ConferenceRoomTable.id]
        val view = presentViewInTx(roomId = roomId, spaceId = spaceId, currentId = current.memberId)
        if (walking) {
            if (view.roleOf(current.memberId) != EncounterPresenceRole.CONGREGATION) throw ForbiddenException()
            if (moderationState.isBlocked(sessionRoomId = roomId, memberId = current.memberId) ||
                moderationState.isSilenced(sessionRoomId = roomId, memberId = current.memberId)
            ) {
                throw ForbiddenException()
            }
        }
        return MapGate(
            roomId = roomId,
            livekitRoomName = session[ConferenceRoomTable.livekitRoomName],
            layout = roomLayoutOf(space),
            tablesEnabled = storedTablesOf(space).enabled,
            displayName = view.displayNameOf(current.memberId),
            proximityAudioEnabled = space[EncounterSpaceTable.proximityAudioEnabled],
        )
    }

    // ── Proximity audio (V1.9.362) ────────────────────────────────────────

    override suspend fun setProximityAudio(
        spaceId: String,
        active: Boolean,
    ): EncounterProximityStateDto {
        val current = resolveCurrentMember(call)
        requireConferenceEnabled()
        // The instance switch is off: one bare answer, nothing about the room is revealed.
        if (!proximityConfig.enabled) throw ForbiddenException()
        requireWithinRate(limiter = moderationRateLimiter, memberId = current.memberId)
        val id = spaceId.toSpaceUuid()
        val target =
            transaction {
                // A guest or a friend is refused BEFORE the space is looked up (no existence oracle), like the map.
                if (mapMemberStatus(current) != MemberStatus.ACTIVE) throw ForbiddenException()
                val space =
                    try {
                        loadSpace(spaceId = id)
                    } catch (e: NotFoundException) {
                        throw ForbiddenException()
                    }
                requireSpaceModerator(spaceId = id, current = current)
                if (profileOf(space) != EncounterProfile.ASSEMBLY ||
                    !space[EncounterSpaceTable.mapEnabled] ||
                    !space[EncounterSpaceTable.proximityAudioEnabled]
                ) {
                    throw ForbiddenException()
                }
                val open = EncounterSessions.openSession(spaceId = id) ?: throw ConflictException(SPACE_CLOSED_MESSAGE)
                open[ConferenceRoomTable.id] to open[ConferenceRoomTable.livekitRoomName]
            }
        val (roomId, mainRoom) = target
        // No audit entry on purpose (like the floor and the timer): only the ROOM switch is audited, never the live state.
        val result =
            if (active) {
                val previousEpoch = proximityRuntime.activeOf(roomId)?.epoch ?: NO_EPOCH
                try {
                    liveKitCall { proximityCoordinator.activate(sessionRoomId = roomId, mainRoom = mainRoom) }
                        ?: throw ServiceBusyException("Proximity audio is busy")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // A failed activation leaves the session off (the coordinator deleted the old room): tell the clients now, otherwise they keep
                    // the old epoch, reconnect against a dead room and show "reconnecting" until they give up.
                    announceProximity(
                        sessionRoomId = roomId,
                        mainRoom = mainRoom,
                        state =
                            EncounterProximityStateDto(
                                active = false,
                                epoch = previousEpoch,
                                generation = proximityRuntime.generationNow(),
                            ),
                    )
                    throw e
                }
            } else {
                val epoch = proximityRuntime.activeOf(roomId)?.epoch ?: NO_EPOCH
                // V1.9.363: the server state is cleared FIRST (a failing announcement can never leave the function on), then the clients are told
                // so that they fade the sound out softly; the room goes after a short grace (and takes every subscription with it). The
                // microphone of a client is closed at once on its side.
                val generation =
                    proximityCoordinator.deactivateAndDelete(
                        sessionRoomId = roomId,
                        fadeGraceMs = ENCOUNTER_PROXIMITY_FADE_GRACE_MS,
                        announce = { gen ->
                            announceProximity(
                                sessionRoomId = roomId,
                                mainRoom = mainRoom,
                                state = EncounterProximityStateDto(active = false, epoch = epoch, generation = gen),
                            )
                        },
                    )
                return EncounterProximityStateDto(active = false, epoch = epoch, generation = generation)
            }
        announceProximity(sessionRoomId = roomId, mainRoom = mainRoom, state = result)
        return result
    }

    override suspend fun proximityToken(spaceId: String): EncounterProximityTokenDto {
        val current = resolveCurrentMember(call)
        requireConferenceEnabled()
        if (!proximityConfig.enabled) throw ForbiddenException()
        requireSeatRate(limiter = proximityTokenRateLimiter, memberId = current.memberId)
        val id = spaceId.toSpaceUuid()
        // The walker gate: ACTIVE member (a guest or friend is refused first), present, CONGREGATION, neither removed nor silenced.
        val gate = transaction { mapGateInTx(spaceId = id, current = current, walking = true) }
        if (!gate.proximityAudioEnabled) throw ForbiddenException()
        val active = proximityRuntime.activeOf(gate.roomId) ?: throw ForbiddenException()
        // Only somebody who stands on the map and does not sit at a table (the two exclude each other, checked again here on purpose).
        if (!mapState.snapshot(sessionRoomId = gate.roomId, memberId = current.memberId).self.onMap) throw ForbiddenException()
        if (tableState.assignmentOf(sessionRoomId = gate.roomId, memberId = current.memberId, now = Clock.System.now()) != null) {
            throw ForbiddenException()
        }
        val minted =
            LiveKitAccessToken.mintProximityParticipantToken(
                apiKey = config.apiKey,
                apiSecret = config.apiSecret,
                roomName = active.livekitRoom,
                identity = current.memberId.toString(),
                displayName = encounterMapInitials(gate.displayName),
            )
        return EncounterProximityTokenDto(
            url = config.livekitUrl,
            token = minted.jwt,
            expiresAt = minted.expiresAt.toLocalDateTime(ServerClock.zone),
        )
    }

    override suspend fun proximityState(spaceId: String): EncounterProximityStateDto {
        val current = resolveCurrentMember(call)
        requireConferenceEnabled()
        if (!proximityConfig.enabled) throw ForbiddenException()
        requireSeatRate(limiter = mapSnapshotRateLimiter, memberId = current.memberId)
        val id = spaceId.toSpaceUuid()
        val gate = transaction { mapGateInTx(spaceId = id, current = current, walking = false) }
        if (!gate.proximityAudioEnabled) throw ForbiddenException()
        // Active state and generation read in ONE step: an "on" is never paired with the generation of an older "off".
        val (active, generation) = proximityRuntime.stateOf(gate.roomId)
        return EncounterProximityStateDto(active = active != null, epoch = active?.epoch ?: NO_EPOCH, generation = generation)
    }

    private val proximityAnnouncer by lazy { EncounterProximityAnnouncer(liveKit = liveKitAdminClient, mapState = mapState) }

    /** Tells the registered members of the session (never a guest) whether the function is on. Best effort, outside every transaction. */
    private suspend fun announceProximity(
        sessionRoomId: Uuid,
        mainRoom: String,
        state: EncounterProximityStateDto,
    ) = proximityAnnouncer.announce(sessionRoomId = sessionRoomId, mainRoom = mainRoom, state = state)

    // ── Internals ─────────────────────────────────────────────────────────

    private data class ValidInput(
        val title: String,
        val closedNotice: String?,
        val profile: EncounterProfile?,
        val reactions: List<EncounterReactionOption>?,
        val notifyMode: EncounterNotifyMode?,
        val tables: EncounterTablesConfig?,
        val roomLayout: EncounterRoomLayout?,
    )

    private data class OpenOutcome(
        val dto: EncounterSpaceDto?,
        val lostRace: Boolean,
    )

    /** What [prepareEntry] derives for one entry attempt. [roomId]/[livekitRoomName] identify the session the token is minted for. */
    private data class EntryPrep(
        val roomId: Uuid,
        val livekitRoomName: String,
        val displayName: String,
        val status: MemberStatus,
        val presenceRole: EncounterPresenceRole,
        val canPublish: Boolean,
        val canPublishData: Boolean,
        val canModerate: Boolean,
        val effectiveMax: Int,
        val needsConsentRow: Boolean,
        val consentText: EncounterConsentText,
    ) {
        val isNonMember: Boolean get() = status in MemberStatusSets.CONFERENCE_GUEST
    }

    private fun validateInput(input: EncounterSpaceInput): ValidInput {
        val title = input.title.trim()
        if (title.isBlank()) throw BadRequestException("title must not be blank")
        if (title.length > MAX_TITLE_LENGTH) throw BadRequestException("title must be at most $MAX_TITLE_LENGTH characters")
        if (input.description.length > MAX_DESCRIPTION_LENGTH) {
            throw BadRequestException("description must be at most $MAX_DESCRIPTION_LENGTH characters")
        }
        val notice = input.closedNotice?.trim()?.takeIf { it.isNotEmpty() }
        if (notice != null && notice.length > MAX_NOTICE_LENGTH) {
            throw BadRequestException("closedNotice must be at most $MAX_NOTICE_LENGTH characters")
        }
        val max = input.maxParticipants
        if (max != null &&
            max < MIN_SPACE_PARTICIPANTS
        ) {
            throw BadRequestException("maxParticipants must be at least $MIN_SPACE_PARTICIPANTS")
        }
        val reactions = input.reactions
        if (reactions != null && reactions.size > MAX_REACTION_OPTIONS) {
            throw BadRequestException("at most $MAX_REACTION_OPTIONS reactions are allowed")
        }
        val tables = input.tables
        if (tables != null &&
            (
                tables.count !in 1..ENCOUNTER_TABLE_MAX_COUNT ||
                    tables.seats !in ENCOUNTER_TABLE_MIN_SEATS..ENCOUNTER_TABLE_MAX_SEATS
            )
        ) {
            throw BadRequestException(
                "tables: count must be 1..$ENCOUNTER_TABLE_MAX_COUNT and seats $ENCOUNTER_TABLE_MIN_SEATS..$ENCOUNTER_TABLE_MAX_SEATS",
            )
        }
        return ValidInput(
            title = title,
            closedNotice = notice,
            profile = input.profile,
            reactions = reactions?.let { EncounterReactionOption.normalize(it) },
            notifyMode = input.notifyMode,
            tables = tables,
            roomLayout = input.roomLayout,
        )
    }

    /** Everything an entry needs, derived from the database NOW. Throws on any denial. Runs inside a transaction (no lock itself). */
    private fun prepareEntry(
        spaceId: Uuid,
        current: CurrentMember,
        consent: EncounterConsentInput?,
    ): EntryPrep {
        val status = requireConferenceEligibleMembership(memberId = current.memberId)
        val space = loadVisibleSpace(spaceId = spaceId, current = current, status = status)
        if (space[EncounterSpaceTable.archivedAt] != null) throw ConflictException(SPACE_CLOSED_MESSAGE)
        val session = EncounterSessions.openSession(spaceId = spaceId) ?: throw ConflictException(SPACE_CLOSED_MESSAGE)
        val roomId = session[ConferenceRoomTable.id]
        if (moderationState.isBlocked(sessionRoomId = roomId, memberId = current.memberId)) {
            throw ForbiddenException("You were removed from this session")
        }
        val role = EncounterRoles.roleOf(spaceId = spaceId, memberId = current.memberId)
        // A non-member needs the current Art. 9 consent: either already on file, or submitted now (verbatim, never altered).
        var needsConsentRow = false
        val consentText =
            encounterConsentFor(
                profile = profileOf(space),
                pulpitRecordingAllowed = space[EncounterSpaceTable.pulpitRecordingAllowed],
                mapEnabled = space[EncounterSpaceTable.mapEnabled],
                videoBubblesEnabled = space[EncounterSpaceTable.videoBubblesEnabled],
            )
        if (status in MemberStatusSets.CONSENT_REQUIRED && !hasCurrentConsent(memberId = current.memberId, text = consentText)) {
            val submitted =
                consent
                    ?: throw ConflictException(
                        "A non-member must acknowledge the current consent text before entering -- call getEntryInfo and submit it unmodified",
                    )
            if (!consentText.matches(version = submitted.consentVersion, sha256 = submitted.consentSha256)) {
                throw ConflictException("consentVersion/consentSha256 do not match the current consent text -- call getEntryInfo again")
            }
            needsConsentRow = true
        }
        return EntryPrep(
            roomId = roomId,
            livekitRoomName = session[ConferenceRoomTable.livekitRoomName],
            displayName = MemberTable.selectAll().where { MemberTable.id eq current.memberId }.single()[MemberTable.displayName],
            status = status,
            presenceRole = role.toPresenceRole(),
            // ONLY an ACTIVE office holder may publish. BOARD/ADMIN without an office listen only (F2).
            canPublish = role != null,
            canPublishData = !moderationState.isSilenced(sessionRoomId = roomId, memberId = current.memberId),
            canModerate = role != null || current.isPrivileged, // PULPIT and STEWARD, consistent with requireSpaceModerator
            effectiveMax = effectiveMaxParticipants(spaceRow = space, config = config),
            needsConsentRow = needsConsentRow,
            consentText = consentText,
        )
    }

    /**
     * The final, locked part of [enterSpace]: ceilings, the presence row, the consent proof. The space and room rows are already locked.
     * Returns `true` iff a NEW presence row was inserted (a reconnect reuses its row and returns `false`).
     */
    private fun admitInTx(
        prep: EntryPrep,
        current: CurrentMember,
        consent: EncounterConsentInput?,
        now: LocalDateTime,
    ): Boolean {
        val isOfficer = prep.presenceRole != EncounterPresenceRole.CONGREGATION
        val others =
            ConferenceParticipationTable
                .selectAll()
                .where {
                    (ConferenceParticipationTable.roomId eq prep.roomId) and
                        (ConferenceParticipationTable.memberId neq current.memberId)
                }
        val othersCount = others.count().toInt()
        if (othersCount >= prep.effectiveMax) throw ConflictException("This encounter space is full")
        if (!isOfficer && !current.isPrivileged) {
            val congregationCeiling = maxOf(prep.effectiveMax - ENCOUNTER_OFFICER_RESERVED_SLOTS, 1)
            if (othersCount >= congregationCeiling) throw ConflictException("This encounter space is full")
        }
        if (prep.isNonMember) {
            val nonMembers =
                (ConferenceParticipationTable innerJoin MemberTable)
                    .selectAll()
                    .where {
                        (ConferenceParticipationTable.roomId eq prep.roomId) and
                            (ConferenceParticipationTable.memberId neq current.memberId) and
                            (MemberTable.status inList MemberStatusSets.CONFERENCE_GUEST)
                    }.count()
            if (nonMembers >= config.maxNonMemberParticipants) throw ConflictException("This encounter space has reached its guest limit")
        }
        // At most ONE row per (session, person): a reconnect reuses it.
        val existing =
            ConferenceParticipationTable
                .selectAll()
                .where {
                    (ConferenceParticipationTable.roomId eq prep.roomId) and
                        (ConferenceParticipationTable.memberId eq current.memberId)
                }.limit(1)
                .any()
        if (!existing) {
            ConferenceParticipationTable.insert {
                it[ConferenceParticipationTable.id] = Uuid.random()
                it[ConferenceParticipationTable.roomId] = prep.roomId
                it[ConferenceParticipationTable.memberId] = current.memberId
                it[ConferenceParticipationTable.role] = if (prep.canModerate) ConferenceRole.MODERATOR else ConferenceRole.PARTICIPANT
                it[ConferenceParticipationTable.joinedAt] = now
                it[ConferenceParticipationTable.leftAt] = null
            }
        }
        if (prep.needsConsentRow) recordConsent(memberId = current.memberId, consent = consent!!, text = prep.consentText)
        return !existing
    }

    /**
     * Stores the proof of the explicit consent. Only a unique violation (SQLSTATE 23505) means "already on file" -- inside a savepoint,
     * because on PostgreSQL a failed statement would otherwise poison the whole transaction. Never a room/space reference, never a time.
     */
    private fun recordConsent(
        memberId: Uuid,
        consent: EncounterConsentInput,
        text: EncounterConsentText,
    ) {
        try {
            withSavepoint(name = "encounter_consent") {
                EncounterConsentAcknowledgmentTable.insert {
                    it[EncounterConsentAcknowledgmentTable.memberId] = memberId
                    it[EncounterConsentAcknowledgmentTable.consentVersion] = text.version
                    // Canonical lowercase hash: matches() is case-insensitive, hasCurrentConsent() compares exactly; the value equals the submitted one.
                    it[EncounterConsentAcknowledgmentTable.consentSha256] = text.sha256
                    it[EncounterConsentAcknowledgmentTable.acknowledgedOn] = OrganizationTimeZone.today()
                }
            }
        } catch (e: Exception) {
            if (!e.isUniqueViolation()) throw e
            // V1.9.148: "already on file" is only true if the stored proof is for THIS very text. The table has no kind column, so a label that
            // collides with a different text (same label, other hash) must not pass silently as a valid proof.
            val onFile =
                EncounterConsentAcknowledgmentTable
                    .selectAll()
                    .where {
                        (EncounterConsentAcknowledgmentTable.memberId eq memberId) and
                            (EncounterConsentAcknowledgmentTable.consentVersion eq text.version)
                    }.singleOrNull()
            if (onFile == null || onFile[EncounterConsentAcknowledgmentTable.consentSha256] != text.sha256) {
                logger.warn { "encounter consent label collision (kind=${(text as? ResolvedEncounterConsent)?.kind?.name})" }
                throw ServiceBusyException()
            }
        }
    }

    private suspend fun moderate(
        spaceId: String,
        memberId: String,
        silenceOnly: Boolean,
    ) {
        val current = resolveCurrentMember(call)
        requireConferenceEnabled()
        requireWithinRate(limiter = moderationRateLimiter, memberId = current.memberId)
        val id = spaceId.toSpaceUuid()
        val targetId = memberId.toBodyUuid()
        if (targetId == current.memberId) throw ConflictException("You cannot moderate yourself")

        val session =
            transaction {
                requireConferenceEligibleMembership(memberId = current.memberId)
                moderationSessionInTx(spaceId = id, targetId = targetId, current = current)
            }
        val roomId = session[ConferenceRoomTable.id]
        // The block/silence is recorded BEFORE the disconnect, so a failing LiveKit call can never leave the person free to re-enter.
        // Under the session lock of the floor: a grant that already passed its silence check finishes (and is then visible to
        // endForMember below) before this is recorded; a grant that starts later sees the record. The lock is released before
        // endForMember, which takes it itself (not reentrant).
        val recorded =
            floorState.withSessionLock(roomId = roomId) {
                if (silenceOnly) {
                    moderationState.silence(sessionRoomId = roomId, memberId = targetId, privileged = current.isPrivileged)
                } else {
                    moderationState.block(sessionRoomId = roomId, memberId = targetId, privileged = current.isPrivileged)
                }
            }
        if (!recorded) throw ConflictException("The moderation list of this session is full")
        // V1.9.79: a removed person loses the seat (a silenced one keeps it and re-enters without a data channel).
        if (!silenceOnly) {
            seatState.release(sessionRoomId = roomId, memberId = targetId)
        }
        // V1.9.166: both a removed and a silenced person leave the map; the removed one also stops receiving the map packets.
        mapState.leave(sessionRoomId = roomId, memberId = targetId, dropViewer = !silenceOnly)
        // V1.9.80: the table seat goes in BOTH cases: a table is a live microphone channel, which silencing must close. The table
        // rotates so the person cannot keep talking/listening with a refreshed token.
        applyRotations(listOfNotNull(tableState.leave(sessionRoomId = roomId, memberId = targetId)))
        knockState.forgetMember(sessionRoomId = roomId, memberId = targetId)
        // V1.9.138: the floor of a moderated person ends BEFORE the disconnect (so a failing disconnect never leaves them a microphone).
        floorEnforcer.endForMember(roomId = roomId, memberId = targetId, reason = RevokeReason.MODERATED)

        val roomName = session[ConferenceRoomTable.livekitRoomName]
        val live = liveKitCall { liveKitAdminClient.listParticipants(roomName) }.any { it.identity == targetId.toString() }
        if (live) liveKitCall { liveKitAdminClient.removeParticipant(room = roomName, identity = targetId.toString()) }
        transaction {
            // Same locks as an entry (space, then room): an entry that checked the block BEFORE it was recorded holds the room lock until it
            // commits, so this delete runs after it and removes the row it wrote -- otherwise a removed person could end up present.
            lockSpace(spaceId = id)
            ConferenceRoomTable
                .selectAll()
                .where { ConferenceRoomTable.id eq roomId }
                .forUpdate()
                .singleOrNull()
            ConferenceParticipationTable.deleteWhere {
                (ConferenceParticipationTable.roomId eq roomId) and (ConferenceParticipationTable.memberId eq targetId)
            }
        }
    }

    /**
     * Shared by [moderate] and [sendToPlenum]; runs inside the caller's transaction. Returns the open session of the space after checking
     * that the caller may moderate it, that the target is a real member and (for a non-privileged caller) is not protected: an office
     * holder may act against the congregation only, never against another office holder or BOARD/ADMIN.
     */
    private fun moderationSessionInTx(
        spaceId: Uuid,
        targetId: Uuid,
        current: CurrentMember,
    ): ResultRow {
        loadSpace(spaceId = spaceId)
        requireSpaceModerator(spaceId = spaceId, current = current)
        val open = EncounterSessions.openSession(spaceId = spaceId) ?: throw ConflictException(SPACE_CLOSED_MESSAGE)
        // Only a real member can be moderated: an office holder must not be able to fill the bounded moderation list with random UUIDs.
        if (MemberTable
                .selectAll()
                .where { MemberTable.id eq targetId }
                .limit(1)
                .none()
        ) {
            throw NotFoundException("Member not found")
        }
        if (!current.isPrivileged) {
            val targetIsProtected =
                EncounterRoles.hasAnyRoleRow(spaceId = spaceId, memberId = targetId) ||
                    AccountTable
                        .selectAll()
                        .where { (AccountTable.memberId eq targetId) and (AccountRights.effectiveRoleIn(PRIVILEGED_ACCOUNT_ROLES)) }
                        .limit(1)
                        .any()
            if (targetIsProtected) throw ForbiddenException()
        }
        return open
    }

    private fun mintTurnServers(
        memberId: Uuid,
        ttlMinutes: Long,
    ): List<ConferenceTurnServer> {
        if (!config.turnEnabled) return emptyList()
        val credential =
            TurnCredentialMinter.mint(
                sharedSecret = config.turnSharedSecret,
                urls = config.allTurnUrls,
                label = memberId.toString(),
                ttl = ttlMinutes.minutes,
            )
        return listOf(ConferenceTurnServer(urls = credential.urls, username = credential.username, credential = credential.credential))
    }

    private fun isListable(
        row: ResultRow,
        current: CurrentMember,
        status: MemberStatus,
    ): Boolean {
        if (row[EncounterSpaceTable.archivedAt] != null && !current.isPrivileged) return false
        return status !in MemberStatusSets.CONFERENCE_GUEST ||
            row[EncounterSpaceTable.guestPolicy] == EncounterGuestPolicy.MEMBERS_AND_GUESTS.name
    }

    /** The space, visible to the caller: an archived space is a [NotFoundException] for everybody but BOARD/ADMIN, a guest policy miss a [ForbiddenException]. */
    private fun loadVisibleSpace(
        spaceId: Uuid,
        current: CurrentMember,
        status: MemberStatus,
    ): ResultRow {
        val row = loadSpace(spaceId = spaceId)
        if (row[EncounterSpaceTable.archivedAt] != null &&
            !current.isPrivileged
        ) {
            throw NotFoundException("Encounter space $spaceId not found")
        }
        if (status in MemberStatusSets.CONFERENCE_GUEST &&
            row[EncounterSpaceTable.guestPolicy] != EncounterGuestPolicy.MEMBERS_AND_GUESTS.name
        ) {
            throw ForbiddenException("This encounter space does not admit non-members")
        }
        return row
    }

    private fun loadSpace(spaceId: Uuid): ResultRow =
        EncounterSpaceTable.selectAll().where { EncounterSpaceTable.id eq spaceId }.singleOrNull()
            ?: throw NotFoundException("Encounter space $spaceId not found")

    /** Lock order step 1: the space row `FOR UPDATE`. */
    private fun lockSpace(spaceId: Uuid): ResultRow =
        EncounterSpaceTable
            .selectAll()
            .where { EncounterSpaceTable.id eq spaceId }
            .forUpdate()
            .singleOrNull()
            ?: throw NotFoundException("Encounter space $spaceId not found")

    private fun dtoOf(
        spaceId: Uuid,
        current: CurrentMember,
    ): EncounterSpaceDto =
        EncounterSpaceViews
            .toDtos(
                rows = listOf(loadSpace(spaceId = spaceId)),
                current = current,
                config = config,
                proximityOffered = proximityConfig.enabled,
                videoBubblesOffered = videoConfig.enabled,
            ).single()

    private fun currentRoleRows(spaceId: Uuid): List<Pair<Uuid, String>> =
        EncounterSpaceRoleTable
            .selectAll()
            .where { EncounterSpaceRoleTable.spaceId eq spaceId }
            .map { it[EncounterSpaceRoleTable.memberId] to it[EncounterSpaceRoleTable.role] }

    private fun hasCurrentConsent(
        memberId: Uuid,
        text: EncounterConsentText,
    ): Boolean =
        EncounterConsentAcknowledgmentTable
            .selectAll()
            .where {
                (EncounterConsentAcknowledgmentTable.memberId eq memberId) and
                    (EncounterConsentAcknowledgmentTable.consentVersion eq text.version) and
                    (EncounterConsentAcknowledgmentTable.consentSha256 eq text.sha256)
            }.limit(1)
            .any()

    /**
     * V1.9.148: `true` iff [memberId] holds an acknowledgment of an OLDER version of this profile's entry notice: a label of the profile's own line
     * (the earlier code objects, the built-in placeholder, any published version, each with or without the recording suffix). An acknowledgment of
     * the other profile's notice is another purpose and does not count. Reads only this member's own rows.
     */
    private fun hasOlderConsentOfSameKind(
        memberId: Uuid,
        profile: EncounterProfile,
    ): Boolean {
        val mine =
            EncounterConsentAcknowledgmentTable
                .select(EncounterConsentAcknowledgmentTable.consentVersion)
                .where { EncounterConsentAcknowledgmentTable.memberId eq memberId }
                .map { it[EncounterConsentAcknowledgmentTable.consentVersion] }
        if (mine.isEmpty()) return false
        val line = EncounterConsentLabels.linesOf(EncounterConsentLabels.kindOf(profile))
        return mine.any { it in line }
    }

    private fun disclaimerDto(text: EncounterConsentText) =
        EncounterConsentDisclaimerDto(
            version = text.version,
            headline = text.headline,
            keyPoints = text.keyPoints,
            text = text.text,
            sha256 = text.sha256,
            format = text.format,
            renderedHtml = text.renderedHtml,
        )

    /** Configuration is BOARD/ADMIN only (and an ACTIVE member). */
    private fun requireConfigAuthority(current: CurrentMember) {
        requireActiveMembership(memberId = current.memberId)
        if (!current.isPrivileged) throw ForbiddenException()
    }

    /** Opening, closing and moderating: an ACTIVE office holder of THIS space, or BOARD/ADMIN -- re-derived from the database. */
    private fun requireSpaceModerator(
        spaceId: Uuid,
        current: CurrentMember,
    ) {
        if (!current.isPrivileged && !EncounterRoles.isOfficer(spaceId = spaceId, memberId = current.memberId)) throw ForbiddenException()
    }

    private fun requireConferenceEnabled() {
        if (!config.enabled) {
            throw ConflictException(
                "Videokonferenzen is not configured on this server (LAPIS_LIVEKIT_URL/_API_KEY/_API_SECRET unset) -- see ConferenceConfig KDoc",
            )
        }
    }

    private fun requireWithinRate(
        limiter: FederationInboxRateLimiter,
        memberId: Uuid,
    ) {
        if (!limiter.checkAndRecord("member:$memberId")) throw ConflictException("Too many requests -- try again later")
    }

    /** Own helper, NOT [requireWithinRate]: that one throws [ConflictException], which here means "seat taken". */
    private fun requireSeatRate(
        limiter: FederationInboxRateLimiter,
        memberId: Uuid,
    ) {
        if (!limiter.checkAndRecord("member:$memberId")) throw ServiceBusyException("Too many requests")
    }

    private suspend fun <T> liveKitCall(action: suspend () -> T): T =
        try {
            action()
        } catch (e: LiveKitAdminException) {
            throw ConflictException("LiveKit request failed: ${e.message}")
        }

    private suspend fun deleteRoomBestEffort(livekitRoomName: String) {
        try {
            liveKitAdminClient.deleteRoom(livekitRoomName)
        } catch (e: LiveKitAdminException) {
            logger.warn { "could not delete an unused encounter LiveKit room -- it ends by LiveKit's own empty timeout" }
        }
    }

    private fun nowLocalDateTime(): LocalDateTime = DbClock.nowLocalDateTime()

    private fun String.toSpaceUuid(): Uuid = runCatching { Uuid.parse(this) }.getOrElse { throw NotFoundException("Invalid id") }

    private fun String.toBodyUuid(): Uuid = runCatching { Uuid.parse(this) }.getOrElse { throw BadRequestException("Invalid member id") }

    private fun EncounterSpaceRole?.toPresenceRole(): EncounterPresenceRole =
        when (this) {
            EncounterSpaceRole.PULPIT -> EncounterPresenceRole.PULPIT
            EncounterSpaceRole.STEWARD -> EncounterPresenceRole.STEWARD
            null -> EncounterPresenceRole.CONGREGATION
        }

    private companion object {
        const val STATE_OPEN_SNAPSHOT = """{"state":"OPEN"}"""
        const val STATE_CLOSED_MANUAL_SNAPSHOT = """{"state":"CLOSED","reason":"MANUAL"}"""
    }
}
