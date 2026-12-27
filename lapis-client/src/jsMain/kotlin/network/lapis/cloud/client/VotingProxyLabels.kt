package network.lapis.cloud.client

import io.kvision.i18n.gettext
import network.lapis.cloud.shared.domain.ProxyCarryReason
import network.lapis.cloud.shared.domain.VotingProxyChannel
import network.lapis.cloud.shared.domain.VotingProxyStatus
import network.lapis.cloud.shared.domain.VotingProxyStatusReason

/** V1.9.402 -- the words of the voting proxy. No word claims that a proxy is legally good; it "applies" or not. */
internal fun votingProxyStatusLabel(status: VotingProxyStatus): String =
    when (status) {
        VotingProxyStatus.WAITING -> gettext("Wartet auf Zulassung")
        VotingProxyStatus.ACTIVE -> gettext("Gilt in dieser Sitzung")
        VotingProxyStatus.NOT_ADMITTED -> gettext("Nicht zugelassen")
        VotingProxyStatus.REVOKED -> gettext("Widerrufen")
        VotingProxyStatus.ENDED -> gettext("Beendet")
    }

internal fun votingProxyStatusColor(status: VotingProxyStatus): String =
    when (status) {
        VotingProxyStatus.WAITING -> "warning"
        VotingProxyStatus.ACTIVE -> "primary"
        VotingProxyStatus.NOT_ADMITTED, VotingProxyStatus.REVOKED, VotingProxyStatus.ENDED -> "secondary"
    }

internal fun votingProxyReasonLabel(reason: VotingProxyStatusReason): String =
    when (reason) {
        VotingProxyStatusReason.MAX_LOWERED -> gettext("Die Höchstzahl je Person ist erreicht.")
        VotingProxyStatusReason.NOT_ADMITTED_BY_BODY -> gettext("Das Gremium hat Übertragungen nicht zugelassen.")
        VotingProxyStatusReason.NO_DECISION_BEFORE_FIRST_VOTE ->
            gettext("Vor der ersten Abstimmung wurde nicht über die Zulassung entschieden.")
        VotingProxyStatusReason.MEETING_CANCELLED -> gettext("Die Sitzung wurde abgesagt.")
        VotingProxyStatusReason.MEETING_CLOSED -> gettext("Die Sitzung ist beendet.")
        VotingProxyStatusReason.REVOKED_BY_GRANTOR -> gettext("Von der übertragenden Person widerrufen.")
        VotingProxyStatusReason.REVOKED_BY_RECORDER -> gettext("Von der Sitzungsleitung oder Protokollführung widerrufen.")
    }

internal fun votingProxyChannelLabel(channel: VotingProxyChannel): String =
    when (channel) {
        VotingProxyChannel.PORTAL -> gettext("Im Portal")
        VotingProxyChannel.PAPER -> gettext("Schriftlich")
    }

/** Why a carried (or transferred own) vote cannot be cast right now. */
internal fun proxyCarryReasonLabel(reason: ProxyCarryReason): String =
    when (reason) {
        ProxyCarryReason.GRANTOR_PRESENT -> gettext("Die übertragende Person ist anwesend und stimmt selbst ab.")
        ProxyCarryReason.GRANTOR_VOTED -> gettext("Für diese Person wurde schon abgestimmt.")
        ProxyCarryReason.NOT_IN_ELECTORATE -> gettext("Die übertragende Person ist bei dieser Wahl nicht stimmberechtigt.")
        ProxyCarryReason.HOLDER_NOT_PRESENT -> gettext("Sie sind in der Anwesenheit nicht als anwesend eingetragen.")
        ProxyCarryReason.HOLDER_NO_VOTING_RIGHT -> gettext("Sie sind bei dieser Wahl nicht stimmberechtigt.")
        ProxyCarryReason.EXCLUDED_DECISION -> gettext("Bei geheimen Wahlen gibt es keine Stimmrechtsübertragung.")
        ProxyCarryReason.NOT_ACTIVE -> gettext("Die Übertragung gilt nicht.")
        ProxyCarryReason.TRANSFERRED -> gettext("Sie haben Ihre Stimme für diese Sitzung übertragen.")
    }
