package network.lapis.cloud.client

import io.kvision.i18n.gettext
import network.lapis.cloud.shared.domain.WrittenResolutionMajority
import network.lapis.cloud.shared.domain.WrittenResolutionNotReachedReason
import network.lapis.cloud.shared.domain.WrittenResolutionRule
import network.lapis.cloud.shared.domain.WrittenResolutionStatus

internal fun writtenRuleLabel(rule: WrittenResolutionRule): String =
    when (rule) {
        WrittenResolutionRule.UNANIMOUS_CONSENT -> gettext("Zustimmung aller")
        WrittenResolutionRule.ALL_VOTE_MAJORITY -> gettext("Alle stimmen ab, dann Mehrheit")
    }

internal fun writtenMajorityLabel(majority: WrittenResolutionMajority): String =
    when (majority) {
        WrittenResolutionMajority.SIMPLE -> gettext("Einfache Mehrheit")
        WrittenResolutionMajority.TWO_THIRDS -> gettext("Zweidrittelmehrheit")
        WrittenResolutionMajority.THREE_QUARTERS -> gettext("Dreiviertelmehrheit")
    }

internal fun writtenStatusLabel(status: WrittenResolutionStatus): String =
    when (status) {
        WrittenResolutionStatus.OPEN -> gettext("Offen")
        WrittenResolutionStatus.ADOPTED -> gettext("Angenommen")
        WrittenResolutionStatus.REJECTED -> gettext("Abgelehnt")
        WrittenResolutionStatus.NOT_REACHED -> gettext("Nicht zustande gekommen")
    }

/** Green only for "adopted". */
internal fun writtenStatusColor(status: WrittenResolutionStatus): String =
    when (status) {
        WrittenResolutionStatus.OPEN -> "primary"
        WrittenResolutionStatus.ADOPTED -> "success"
        WrittenResolutionStatus.REJECTED, WrittenResolutionStatus.NOT_REACHED -> "secondary"
    }

internal fun writtenNotReachedLabel(reason: WrittenResolutionNotReachedReason): String =
    when (reason) {
        WrittenResolutionNotReachedReason.REFUSED ->
            gettext("Es gab ein Nein oder eine Enthaltung, obwohl die Zustimmung aller nötig ist.")
        WrittenResolutionNotReachedReason.DEADLINE_MISSING_VOTES -> gettext("Bei Ablauf der Frist fehlten Stimmen.")
        WrittenResolutionNotReachedReason.ELECTORATE_CHANGED -> gettext("Der festgeschriebene Kreis hat sich geändert.")
    }
