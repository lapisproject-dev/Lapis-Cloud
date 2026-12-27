package network.lapis.cloud.client

import io.kvision.i18n.gettext
import network.lapis.cloud.shared.domain.CashAuditGrantStatus
import network.lapis.cloud.shared.domain.CashAuditVerdict

// V1.9.400 -- the words of the cash audit screens. The status words of one file must differ in every language.

internal fun cashAuditStatusLabel(status: CashAuditGrantStatus): String =
    when (status) {
        CashAuditGrantStatus.ACTIVE -> gettext("Wirksam")
        CashAuditGrantStatus.NOT_YET_VALID -> gettext("Noch nicht wirksam")
        CashAuditGrantStatus.EXPIRED -> gettext("Abgelaufen")
        CashAuditGrantStatus.REVOKED -> gettext("Widerrufen")
    }

internal fun cashAuditStatusColor(status: CashAuditGrantStatus): String =
    when (status) {
        CashAuditGrantStatus.ACTIVE -> "success"
        CashAuditGrantStatus.NOT_YET_VALID -> "info"
        CashAuditGrantStatus.EXPIRED -> "secondary"
        CashAuditGrantStatus.REVOKED -> "danger"
    }

internal fun cashAuditVerdictLabel(verdict: CashAuditVerdict): String =
    when (verdict) {
        CashAuditVerdict.NO_OBJECTION -> gettext("Keine Einwände")
        CashAuditVerdict.OBJECTIONS -> gettext("Mit Einwänden")
    }
