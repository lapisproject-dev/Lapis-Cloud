package network.lapis.cloud.shared.domain

import kotlinx.serialization.Serializable

/*
 * Welle V1.9.366 (encounter room stage 3, wave 7) -- optional knocking at occupied tables. Requests, answers and grants live in server
 * memory only (never stored, never logged, never audited). Nothing here is addressed by name: the knocking person is shown to the table by
 * initials only.
 */

/** Result of a knock. */
@Serializable
enum class EncounterKnockOutcome { PENDING, NOT_NEEDED, COOLDOWN, BUSY, TABLE_BUSY }

@Serializable
data class EncounterKnockAnswerDto(
    val outcome: EncounterKnockOutcome,
    val retryAfterSeconds: Int = 0,
)

/** Own status. A refusal and a timeout look identical to the requester ([CLOSED]). */
@Serializable
enum class EncounterKnockStatus { NONE, PENDING, GRANTED, CLOSED }

@Serializable
data class EncounterKnockOwnDto(
    val status: EncounterKnockStatus = EncounterKnockStatus.NONE,
    /** Only the caller's OWN request. */
    val table: Int? = null,
    /** PENDING: up to 60, GRANTED: up to 30. */
    val secondsLeft: Int = 0,
    /** CLOSED: cooldown left. */
    val retryAfterSeconds: Int = 0,
    /** GRANTED/CLOSED: the table has no free seat right now (occupancy is public via the table list anyway). */
    val tableFull: Boolean = false,
)

@Serializable
data class EncounterKnockIncomingDto(
    val requestId: String,
    val initials: String,
    val secondsLeft: Int,
)

@Serializable
data class EncounterKnockStateDto(
    val enabled: Boolean = false,
    val own: EncounterKnockOwnDto = EncounterKnockOwnDto(),
    /** Only for the table the caller sits at, at most 3. */
    val incoming: List<EncounterKnockIncomingDto> = emptyList(),
)

/** Reply to [network.lapis.cloud.shared.rpc.IEncounterSpaceService.answerKnock]. GONE = expired, foreign or unknown (identical: no oracle). */
@Serializable
enum class EncounterKnockReply { ACCEPTED, DECLINED, ALREADY_ANSWERED, TABLE_FULL, GONE }
