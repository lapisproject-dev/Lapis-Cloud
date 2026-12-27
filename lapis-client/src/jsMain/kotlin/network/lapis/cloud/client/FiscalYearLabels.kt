package network.lapis.cloud.client

import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.FiscalYearCloseEvent
import network.lapis.cloud.shared.domain.FiscalYearState

internal fun fiscalYearStateText(state: FiscalYearState): String =
    when (state) {
        FiscalYearState.OPEN -> tr("Offen")
        FiscalYearState.CLOSE_REQUESTED -> tr("Abschluss beantragt")
        FiscalYearState.CLOSED -> tr("Abgeschlossen")
        FiscalYearState.REOPENED -> tr("Wiedereröffnet")
    }

internal fun fiscalYearStateColor(state: FiscalYearState): String =
    when (state) {
        FiscalYearState.OPEN -> "secondary"
        FiscalYearState.CLOSE_REQUESTED -> "warning"
        FiscalYearState.CLOSED -> "success"
        FiscalYearState.REOPENED -> "info"
    }

internal fun fiscalYearEventText(event: FiscalYearCloseEvent): String =
    when (event) {
        FiscalYearCloseEvent.REQUESTED -> tr("Abschluss beantragt")
        FiscalYearCloseEvent.WITHDRAWN -> tr("Antrag zurückgezogen")
        FiscalYearCloseEvent.REJECTED -> tr("Antrag abgelehnt")
        FiscalYearCloseEvent.CONFIRMED -> tr("Abschluss bestätigt")
        FiscalYearCloseEvent.REOPENED -> tr("Wiedereröffnet")
    }

internal fun fiscalYearRoleText(role: AccountRole): String =
    when (role) {
        AccountRole.MEMBER -> gettext("Mitglied")
        AccountRole.BOARD -> gettext("Vorstand")
        AccountRole.TREASURER -> gettext("Schatzmeister")
        AccountRole.ADMIN -> gettext("Administrator")
    }

/** V1.9.404: the reason codes of `FiscalYearNotClosableException`. */
internal fun fiscalYearNotClosableText(reason: String): String =
    when (reason) {
        "NOT_OLDEST_OPEN" -> tr("Geschäftsjahre werden der Reihe nach abgeschlossen. Ein früheres Jahr ist noch offen.")
        "YEAR_NOT_ENDED" -> tr("Ein Geschäftsjahr kann erst nach seinem Ende abgeschlossen werden.")
        "NOTHING_TO_CLOSE" -> tr("Es gibt noch keine Buchungen. Es ist nichts abzuschließen.")
        "NOT_LATEST_CLOSED" -> tr("Nur das zuletzt abgeschlossene Geschäftsjahr kann wiedereröffnet werden.")
        else -> tr("Dieses Geschäftsjahr kann gerade nicht geändert werden.")
    }
