package network.lapis.cloud.server.accounting.audit

private val h2 = AuditPrivateH2()

internal class CashAuditH2Test : CashAuditScenarios(database = h2::activate, closeDatabase = h2::deactivate)
