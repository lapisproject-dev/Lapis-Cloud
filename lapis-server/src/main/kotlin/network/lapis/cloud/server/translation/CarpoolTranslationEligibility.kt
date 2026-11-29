package network.lapis.cloud.server.translation

import kotlinx.datetime.LocalDate
import network.lapis.cloud.server.db.generated.CarpoolPostingTable
import org.jetbrains.exposed.v1.core.ResultRow

/**
 * V1.9.347 (T6) -- the ONE predicate for "the notes of this trip may leave the server for a translation": the trip is not past. The feed shows a
 * trip until the day of departure (inclusive), exactly like `CarpoolService.listPostings` (`departure_date >= today`, organization time zone).
 */
internal object CarpoolTranslationEligibility {
    fun isOpen(
        departureDate: LocalDate,
        today: LocalDate,
    ): Boolean = departureDate >= today

    fun isOpen(
        row: ResultRow,
        today: LocalDate,
    ): Boolean = isOpen(departureDate = row[CarpoolPostingTable.departureDate], today = today)
}
