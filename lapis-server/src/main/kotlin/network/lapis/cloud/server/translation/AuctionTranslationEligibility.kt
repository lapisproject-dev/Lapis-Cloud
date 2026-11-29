package network.lapis.cloud.server.translation

import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.generated.AuctionTable
import network.lapis.cloud.shared.domain.AuctionStatus
import org.jetbrains.exposed.v1.core.ResultRow

/**
 * V1.9.346 (T5) -- the ONE predicate for "this auction text may leave the server for a translation": the auction is effectively open.
 * `auction.status` stays `OPEN` in the database after `endsAt` until a mutation runs the lazy close, so the status alone is never enough:
 * `status == OPEN && now < endsAt`.
 */
internal object AuctionTranslationEligibility {
    fun isTranslatable(
        row: ResultRow,
        now: LocalDateTime,
    ): Boolean = isTranslatable(status = row[AuctionTable.status], endsAt = row[AuctionTable.endsAt], now = now)

    fun isTranslatable(
        status: AuctionStatus,
        endsAt: LocalDateTime,
        now: LocalDateTime,
    ): Boolean = status == AuctionStatus.OPEN && now < endsAt
}
