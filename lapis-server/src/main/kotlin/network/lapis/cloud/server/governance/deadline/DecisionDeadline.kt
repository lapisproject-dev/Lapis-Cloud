package network.lapis.cloud.server.governance.deadline

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.toJavaLocalDateTime
import kotlinx.datetime.toKotlinLocalDateTime
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.DecisionDeadlinePassedException
import java.time.temporal.ChronoUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.toJavaDuration

internal enum class DecisionKind { VOTE, ELECTION, CONSENSUS }

internal fun LocalDateTime.plusWall(duration: Duration): LocalDateTime =
    toJavaLocalDateTime().plus(duration.toJavaDuration()).truncatedTo(ChronoUnit.MICROS).toKotlinLocalDateTime()

/**
 * V1.9.396 -- the ONLY place that validates a voting deadline. All values are wall-clock time in the organization zone (class B);
 * `wallNow` is `OrganizationTimeZone.wallNow()`. A deadline has passed AT the instant itself (`wallNow >= closesAt`).
 */
internal object DecisionDeadline {
    val MIN_AFTER_OPEN: Duration = 1.hours
    val MAX_AFTER_OPEN: Duration = 90.days

    /** `null` = no deadline; otherwise the deadline lies in `[wallNow + 1h, wallNow + 90d]`. */
    fun requireValidAtOpening(
        closesAt: LocalDateTime?,
        wallNow: LocalDateTime,
    ) {
        if (closesAt == null) return
        if (closesAt < wallNow.plusWall(MIN_AFTER_OPEN)) throw ConflictException("The deadline must be at least one hour ahead")
        if (closesAt > wallNow.plusWall(MAX_AFTER_OPEN)) throw ConflictException("The deadline may be at most 90 days ahead")
    }

    val MIN_WRITTEN_RESOLUTION: Duration = 24.hours

    /** V1.9.402 -- a written resolution always has a deadline in `[wallNow + 24h, wallNow + 90d]`. */
    fun requireValidForWrittenResolution(
        closesAt: LocalDateTime,
        wallNow: LocalDateTime,
    ) {
        if (closesAt < wallNow.plusWall(MIN_WRITTEN_RESOLUTION)) throw ConflictException("The deadline must be at least 24 hours ahead")
        if (closesAt > wallNow.plusWall(MAX_AFTER_OPEN)) throw ConflictException("The deadline may be at most 90 days ahead")
    }

    /** A running decision is only ever PROLONGED. A deadline that has already passed cannot be revived. */
    fun requireValidExtension(
        old: LocalDateTime,
        new: LocalDateTime,
        openedWall: LocalDateTime,
        wallNow: LocalDateTime,
    ) {
        requireBeforeDeadline(closesAt = old, wallNow = wallNow)
        if (new <= old) throw ConflictException("The new deadline must be later than the current one")
        if (new > openedWall.plusWall(MAX_AFTER_OPEN)) throw ConflictException("The deadline may be at most 90 days after the opening")
        if (new < wallNow.plusWall(MIN_AFTER_OPEN)) throw ConflictException("The deadline must be at least one hour ahead")
    }

    fun requireBeforeDeadline(
        closesAt: LocalDateTime?,
        wallNow: LocalDateTime,
    ) {
        if (isPastDeadline(closesAt = closesAt, wallNow = wallNow)) throw DecisionDeadlinePassedException("The deadline has passed")
    }

    fun isPastDeadline(
        closesAt: LocalDateTime?,
        wallNow: LocalDateTime,
    ): Boolean = closesAt != null && wallNow >= closesAt
}
