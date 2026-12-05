package network.lapis.cloud.client

import io.kvision.core.Container
import io.kvision.html.ButtonStyle
import io.kvision.html.div
import io.kvision.html.span
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.modal.Modal
import network.lapis.cloud.shared.domain.SeriesSkipReason
import network.lapis.cloud.shared.domain.SeriesSkippedOccurrenceDto

/*
 * V1.9.356 -- the words and the symbol for what a series change did not touch, and the mark for the facts that stay per date.
 */

/** Why an occurrence was left alone, in words (never colour or symbol alone). */
internal fun skipReasonText(reason: SeriesSkipReason): String =
    when (reason) {
        SeriesSkipReason.DETACHED -> tr("einzeln geändert")
        SeriesSkipReason.CANCELLED -> tr("abgesagt")
        SeriesSkipReason.PAST -> tr("vergangen")
        SeriesSkipReason.OWN_COVER_IMAGE -> tr("eigenes Titelbild")
        SeriesSkipReason.CAPTURE_RUNNING -> tr("Aufzeichnung läuft gerade")
        SeriesSkipReason.CAPTURE_NOT_APPLICABLE -> tr("Online-Raum ohne Aufzeichnung")
        SeriesSkipReason.FEE_LOCKED -> tr("Gebühr gesperrt, es gibt Anmeldungen")
        SeriesSkipReason.ROOM_CONFLICT -> tr("Raum belegt")
        SeriesSkipReason.ALREADY_EXISTS -> tr("schon vorhanden")
        SeriesSkipReason.DATE_EXCLUDED -> tr("gelöscht")
    }

/** One line per date and reason: the edit, the picture and the release may name the same date for the same reason. */
internal fun distinctSkipped(skipped: List<SeriesSkippedOccurrenceDto>): List<SeriesSkippedOccurrenceDto> =
    skipped.distinctBy { Pair(it.startsAt, it.reason) }.sortedBy { it.startsAt.toString() }

/** The calendar-day mark of a fact that holds for this date only (decorative: the words next to it carry the meaning). */
internal fun Container.calendarDayIcon() {
    span {
        addCssClasses("fas fa-calendar-day me-1")
        setAttribute("aria-hidden", "true")
    }
}

internal fun Container.perDateBadge() {
    div {
        addCssClasses("text-muted small")
        calendarDayIcon()
        span(tr("Gilt nur für diesen Termin"))
    }
}

internal fun showSeriesResult(
    updatedCount: Int,
    skipped: List<SeriesSkippedOccurrenceDto>,
) {
    val rows = distinctSkipped(skipped)
    if (rows.isEmpty()) {
        notifySuccess(gettext("%1 Termin(e) aktualisiert", updatedCount))
        return
    }
    val modal = Modal(caption = gettext("%1 Termin(e) aktualisiert", updatedCount))
    modal.div(tr("Nicht geändert:")) { addCssClasses("fw-bold") }
    rows.forEach { row ->
        modal.div {
            calendarDayIcon()
            span("${formatWeekdayDateTime(row.startsAt)} – ")
            span(skipReasonText(row.reason))
        }
    }
    modal.addButton(newActionButton(ActionIcon.CLOSE, tr("Schließen"), ButtonStyle.SECONDARY).apply { onClick { modal.hide() } })
    modal.show()
}
