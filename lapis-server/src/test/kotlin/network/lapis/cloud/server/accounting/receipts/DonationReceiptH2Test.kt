package network.lapis.cloud.server.accounting.receipts

import network.lapis.cloud.server.accounting.audit.AuditPrivateH2

/** V1.9.400 -- H2 cannot show the race on two receipts, so that test runs on PostgreSQL only. */
internal class DonationReceiptH2Test : DonationReceiptScenarios(database = AuditPrivateH2(), concurrency = false)
