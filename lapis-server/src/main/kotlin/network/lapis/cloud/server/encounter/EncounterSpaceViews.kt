package network.lapis.cloud.server.encounter

import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import network.lapis.cloud.server.conference.ConferenceConfig
import network.lapis.cloud.server.conference.ConferenceRecordingConfig
import network.lapis.cloud.server.db.generated.ConferenceParticipationTable
import network.lapis.cloud.server.db.generated.ConferenceRoomTable
import network.lapis.cloud.server.db.generated.EncounterSpaceRoleTable
import network.lapis.cloud.server.db.generated.EncounterSpaceTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.rpc.PulpitRecordingSettingsStore
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.security.isPrivileged
import network.lapis.cloud.shared.domain.EncounterGuestPolicy
import network.lapis.cloud.shared.domain.EncounterNotifyMode
import network.lapis.cloud.shared.domain.EncounterProfile
import network.lapis.cloud.shared.domain.EncounterReactionOption
import network.lapis.cloud.shared.domain.EncounterRoomLayout
import network.lapis.cloud.shared.domain.EncounterSpaceDto
import network.lapis.cloud.shared.domain.EncounterSpaceMode
import network.lapis.cloud.shared.domain.EncounterSpaceRole
import network.lapis.cloud.shared.domain.EncounterTablesConfig
import network.lapis.cloud.shared.domain.EncounterTheme
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.defaultRoomLayout
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import kotlin.uuid.Uuid

/** The canonical CSV stored in `encounter_space.reaction_set` (HAND first, canonical order, deduplicated). */
internal fun reactionSetCsv(options: Collection<EncounterReactionOption>): String =
    EncounterReactionOption.normalize(options).joinToString(",") { it.name }

/**
 * Parses `encounter_space.reaction_set`. Robust against a value a future version no longer knows: unknown tokens are dropped and HAND is
 * forced, so a stored value can never make a room unreadable.
 */
internal fun parseReactionSet(csv: String): List<EncounterReactionOption> =
    EncounterReactionOption.normalize(
        csv.split(',').mapNotNull { token ->
            EncounterReactionOption.entries.firstOrNull {
                it.name ==
                    token.trim()
            }
        },
    )

/** The profile of a space row; an unknown stored value (impossible under the CHECK constraint) falls back to the church profile. */
internal fun profileOf(row: ResultRow): EncounterProfile =
    EncounterProfile.entries.firstOrNull { it.name == row[EncounterSpaceTable.profile] } ?: EncounterProfile.CHURCH_SERVICE

/** The room template of a space row; an unknown stored value (impossible under the CHECK constraint) falls back to the default of the profile. */
internal fun roomLayoutOf(row: ResultRow): EncounterRoomLayout =
    EncounterRoomLayout.entries.firstOrNull { it.name == row[EncounterSpaceTable.roomLayout] } ?: defaultRoomLayout(profileOf(row))

/** The notify mode of a space row; an unknown stored value (impossible under the CHECK constraint) falls back to NONE (no mail). */
internal fun notifyModeOf(row: ResultRow): EncounterNotifyMode =
    EncounterNotifyMode.entries.firstOrNull { it.name == row[EncounterSpaceTable.notifyMode] } ?: EncounterNotifyMode.NONE

/** The stored table configuration of a space row (no profile filtering). */
internal fun storedTablesOf(row: ResultRow): EncounterTablesConfig =
    EncounterTablesConfig(
        enabled = row[EncounterSpaceTable.tablesEnabled],
        count = row[EncounterSpaceTable.tableCount].toInt(),
        seats = row[EncounterSpaceTable.tableSeats].toInt(),
    )

/** The EFFECTIVE table configuration: tables exist only in the assembly profile (the V79 CHECK guarantees it, this is the belt to its braces). */
internal fun tablesOf(row: ResultRow): EncounterTablesConfig =
    storedTablesOf(row).let { it.copy(enabled = it.enabled && profileOf(row) == EncounterProfile.ASSEMBLY) }

/** The effective participant ceiling of a space: its own limit, clamped to the instance maximum. */
internal fun effectiveMaxParticipants(
    spaceRow: ResultRow,
    config: ConferenceConfig,
): Int = minOf(spaceRow[EncounterSpaceTable.maxParticipants] ?: config.maxParticipants, config.maxParticipants)

/**
 * Welle V1.9.61 -- builds [EncounterSpaceDto]s (batched: a fixed number of queries independent of the number of spaces) and the audit
 * snapshots. Must run INSIDE the caller's open `transaction {}`.
 *
 * Privacy: [toDtos] exposes the NUMBER of people present and the names of the PULPIT office holders -- never the names of the
 * congregation, and no timestamps other than the session's opening time.
 */
internal object EncounterSpaceViews {
    /** Whether this server has a recording service (`LAPIS_RECORDING_ENABLED`), read once from the environment like the other configuration. */
    private val RECORDING_INFRASTRUCTURE_AVAILABLE: Boolean by lazy { ConferenceRecordingConfig.load().enabled }

    fun toDtos(
        rows: List<ResultRow>,
        current: CurrentMember,
        config: ConferenceConfig,
        recordingInfrastructureAvailable: Boolean = RECORDING_INFRASTRUCTURE_AVAILABLE,
        /** V1.9.362: the instance switch of proximity audio ("Hoeren in der Naehe"); the caller passes its own configuration. */
        proximityOffered: Boolean = false,
        /** V1.9.365: the instance switch of the video bubble at tables. */
        videoBubblesOffered: Boolean = false,
    ): List<EncounterSpaceDto> {
        if (rows.isEmpty()) return emptyList()
        val ids = rows.map { it[EncounterSpaceTable.id] }
        val sessions: Map<Uuid, ResultRow> =
            ConferenceRoomTable
                .selectAll()
                .where { (ConferenceRoomTable.encounterSpaceId inList ids) and ConferenceRoomTable.endedAt.isNull() }
                .associateBy { it[ConferenceRoomTable.encounterSpaceId]!! }
        val countColumn = ConferenceParticipationTable.roomId.count()
        val presentByRoom: Map<Uuid, Int> =
            if (sessions.isEmpty()) {
                emptyMap()
            } else {
                ConferenceParticipationTable
                    .select(ConferenceParticipationTable.roomId, countColumn)
                    .where { ConferenceParticipationTable.roomId inList sessions.values.map { it[ConferenceRoomTable.id] } }
                    .groupBy(ConferenceParticipationTable.roomId)
                    .associate { it[ConferenceParticipationTable.roomId] to it[countColumn].toInt() }
            }
        val officers =
            (EncounterSpaceRoleTable innerJoin MemberTable)
                .selectAll()
                .where { (EncounterSpaceRoleTable.spaceId inList ids) and (MemberTable.status eq MemberStatus.ACTIVE) }
                .toList()
        // V1.9.143: read once per call. A recording may be started here iff the instance switch is on with the CURRENT notice, the server has a
        // recording service and the room allows it -- and it is shown to office holders only (nobody else can start anything).
        val recordingStartAllowed = PulpitRecordingSettingsStore.load().startAllowed() && recordingInfrastructureAvailable
        return rows.map { row ->
            val spaceId = row[EncounterSpaceTable.id]
            val session = sessions[spaceId]
            val spaceOfficers = officers.filter { it[EncounterSpaceRoleTable.spaceId] == spaceId }
            val myRole =
                spaceOfficers
                    .firstOrNull { it[EncounterSpaceRoleTable.memberId] == current.memberId }
                    ?.let { EncounterSpaceRole.valueOf(it[EncounterSpaceRoleTable.role]) }
            EncounterSpaceDto(
                id = spaceId.toString(),
                title = row[EncounterSpaceTable.title],
                description = row[EncounterSpaceTable.description],
                theme = EncounterTheme.valueOf(row[EncounterSpaceTable.themeKey]),
                mode = EncounterSpaceMode.valueOf(row[EncounterSpaceTable.mode]),
                guestPolicy = EncounterGuestPolicy.valueOf(row[EncounterSpaceTable.guestPolicy]),
                closedNotice = row[EncounterSpaceTable.closedNotice],
                open = session != null,
                openedAt = session?.get(ConferenceRoomTable.createdAt),
                presentCount = session?.let { presentByRoom[it[ConferenceRoomTable.id]] } ?: 0,
                maxParticipants = effectiveMaxParticipants(spaceRow = row, config = config),
                pulpitDisplayNames =
                    spaceOfficers
                        .filter { it[EncounterSpaceRoleTable.role] == EncounterSpaceRole.PULPIT.name }
                        .map { it[MemberTable.displayName] }
                        .sorted(),
                myRole = myRole,
                canModerate = current.isPrivileged || myRole != null,
                archived = row[EncounterSpaceTable.archivedAt] != null,
                profile = profileOf(row),
                reactions = parseReactionSet(row[EncounterSpaceTable.reactionSet]),
                notifyMode = notifyModeOf(row),
                tables = tablesOf(row),
                pulpitRecordingAllowed = row[EncounterSpaceTable.pulpitRecordingAllowed],
                pulpitRecordingStartable =
                    myRole != null && recordingStartAllowed && row[EncounterSpaceTable.pulpitRecordingAllowed],
                roomLayout = roomLayoutOf(row),
                mapEnabled = row[EncounterSpaceTable.mapEnabled],
                proximityAudioEnabled = row[EncounterSpaceTable.proximityAudioEnabled],
                proximityAudioOffered = proximityOffered,
                videoBubblesEnabled = row[EncounterSpaceTable.videoBubblesEnabled],
                videoBubblesOffered = videoBubblesOffered,
                knockingEnabled = row[EncounterSpaceTable.knockingEnabled],
            )
        }
    }

    /** Audit snapshot of a space's configuration (no member data). */
    fun configSnapshot(row: ResultRow): String =
        buildJsonObject {
            put("title", row[EncounterSpaceTable.title])
            put("theme", row[EncounterSpaceTable.themeKey])
            put("mode", row[EncounterSpaceTable.mode])
            put("profile", row[EncounterSpaceTable.profile])
            put("reactions", row[EncounterSpaceTable.reactionSet])
            put("notifyMode", row[EncounterSpaceTable.notifyMode])
            put("roomLayout", row[EncounterSpaceTable.roomLayout])
            put("tablesEnabled", row[EncounterSpaceTable.tablesEnabled])
            put("tableCount", row[EncounterSpaceTable.tableCount].toInt())
            put("tableSeats", row[EncounterSpaceTable.tableSeats].toInt())
            put("guestPolicy", row[EncounterSpaceTable.guestPolicy])
            put("pulpitRecordingAllowed", row[EncounterSpaceTable.pulpitRecordingAllowed])
            // V1.9.166: only the room switch -- never a position (positions exist in memory only).
            put("mapEnabled", row[EncounterSpaceTable.mapEnabled])
            // V1.9.362: only the room switch -- never a subscription or a proximity relation (those exist in memory only).
            put("proximityAudioEnabled", row[EncounterSpaceTable.proximityAudioEnabled])
            // V1.9.365: only the room switch -- never a camera state or a grant (those exist in memory only).
            put("videoBubblesEnabled", row[EncounterSpaceTable.videoBubblesEnabled])
            put("knockingEnabled", row[EncounterSpaceTable.knockingEnabled])
            put("maxParticipants", row[EncounterSpaceTable.maxParticipants])
            put("closedNotice", row[EncounterSpaceTable.closedNotice])
            put("archived", row[EncounterSpaceTable.archivedAt] != null)
        }.toString()

    /** Audit snapshot of the office assignment of a space (the office holders -- never the congregation). */
    fun rolesSnapshot(roles: List<Pair<Uuid, String>>): String =
        buildJsonObject {
            put(
                "roles",
                buildJsonArray {
                    roles.sortedBy { it.first.toString() }.forEach { (memberId, role) ->
                        add(
                            buildJsonObject {
                                put("memberId", memberId.toString())
                                put("role", role)
                            },
                        )
                    }
                },
            )
        }.toString()
}
