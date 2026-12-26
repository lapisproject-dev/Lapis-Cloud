package network.lapis.cloud.server.backup

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import network.lapis.cloud.server.accounting.export.AccountingExportStore
import network.lapis.cloud.server.db.generated.AccountingExportItemTable
import network.lapis.cloud.server.db.generated.AccountingExportRunTable
import network.lapis.cloud.server.db.generated.ApiKeyTable
import network.lapis.cloud.server.db.generated.JournalEntryTable
import network.lapis.cloud.server.db.generated.MailingDeliveryLogTable
import network.lapis.cloud.server.db.generated.MailingListTable
import network.lapis.cloud.server.db.generated.MailingMessageTable
import network.lapis.cloud.server.db.generated.OrganizationSettingsTable
import network.lapis.cloud.server.db.generated.WebhookDeliveryTable
import network.lapis.cloud.server.db.generated.WebhookEndpointTable
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.webhook.WebhookDeliveryQueue
import network.lapis.cloud.shared.domain.AccountingExportDirection
import network.lapis.cloud.shared.domain.AccountingExportItemStatus
import network.lapis.cloud.shared.domain.AccountingExportProvider
import network.lapis.cloud.shared.domain.AccountingExportRunStatus
import network.lapis.cloud.shared.domain.DeliveryStatus
import network.lapis.cloud.shared.domain.JournalEntryStatus
import network.lapis.cloud.shared.domain.MailingListKind
import network.lapis.cloud.shared.domain.MailingMessageStatus
import network.lapis.cloud.shared.domain.WebhookDeliveryStatus
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.math.BigDecimal
import kotlin.uuid.Uuid

private val AT = LocalDateTime(2027, 1, 5, 12, 0)

private class Seeded(
    val webhooks: Map<WebhookDeliveryStatus, Uuid>,
    val deliveries: Map<DeliveryStatus, Uuid>,
    val queuedMessage: Uuid,
    val sentMessage: Uuid,
    val run: Uuid,
    val items: Map<AccountingExportItemStatus, Uuid>,
)

private fun seedQueues(
    database: Database,
    admin: CurrentMember,
): Seeded =
    transaction(database) {
        val apiKey = Uuid.random()
        ApiKeyTable.insert {
            it[id] = apiKey
            it[label] = "k"
            it[tokenHash] = Uuid.random().toString()
            it[keyPrefix] = "lk_"
            it[createdAt] = AT
            it[createdByMemberId] = admin.memberId
        }
        val endpoint = Uuid.random()
        WebhookEndpointTable.insert {
            it[id] = endpoint
            it[apiKeyId] = apiKey
            it[url] = "https://example.org/hook"
            it[secretSealed] = "x"
            it[secretPrefix] = "p"
            it[active] = true
            it[createdAt] = AT
            it[createdByMemberId] = admin.memberId
        }
        val webhookStates = listOf(WebhookDeliveryStatus.PENDING, WebhookDeliveryStatus.DELIVERING, WebhookDeliveryStatus.DELIVERED)
        val webhooks =
            webhookStates.associateWith { state ->
                val rowId = Uuid.random()
                WebhookDeliveryTable.insert {
                    it[id] = rowId
                    it[endpointId] = endpoint
                    it[eventId] = Uuid.random()
                    it[eventType] = "member.created"
                    it[entityId] = Uuid.random()
                    it[occurredAt] = AT
                    it[payload] = "{}"
                    it[status] = state.name
                    it[attemptCount] = 0
                    it[nextAttemptAt] = AT
                    it[createdAt] = AT
                }
                rowId
            }
        val list = Uuid.random()
        MailingListTable.insert {
            it[id] = list
            it[name] = "Liste"
            it[createdBy] = admin.memberId
            it[kind] = MailingListKind.MANUAL
            it[mandatory] = false
        }

        fun message(state: MailingMessageStatus): Uuid {
            val rowId = Uuid.random()
            MailingMessageTable.insert {
                it[id] = rowId
                it[subject] = "s"
                it[bodyText] = "b"
                it[sentBy] = admin.memberId
                it[status] = state
                it[queuedAt] = AT
                it[mailingListId] = list
            }
            return rowId
        }
        val queued = message(MailingMessageStatus.QUEUED)
        val sent = message(MailingMessageStatus.SENT)
        val deliveries =
            listOf(DeliveryStatus.PENDING, DeliveryStatus.SENT).associateWith { state ->
                val rowId = Uuid.random()
                MailingDeliveryLogTable.insert {
                    it[id] = rowId
                    it[mailingMessageId] = queued
                    it[memberId] = admin.memberId
                    it[deliveredAt] = AT
                    it[deliveryStatus] = state
                }
                rowId
            }
        val run = Uuid.random()
        AccountingExportRunTable.insert {
            it[id] = run
            it[provider] = AccountingExportProvider.LEXOFFICE
            it[periodFrom] = LocalDate(2027, 1, 1)
            it[periodTo] = LocalDate(2027, 1, 31)
            it[status] = AccountingExportRunStatus.RUNNING
            it[activeKey] = "LEXOFFICE"
            it[startedBy] = admin.memberId
            it[startedAt] = AT
            it[totalCount] = 2
            it[succeededCount] = 0
            it[failedCount] = 0
            it[skippedCount] = 0
            it[unknownCount] = 0
        }
        val entry = Uuid.random()
        JournalEntryTable.insert {
            it[id] = entry
            it[entryDate] = LocalDate(2027, 1, 2)
            it[description] = "d"
            it[createdBy] = admin.memberId
            it[status] = JournalEntryStatus.POSTED
            it[postedAt] = AT
            it[createdAt] = AT
        }
        val items =
            listOf(AccountingExportItemStatus.PENDING, AccountingExportItemStatus.SENDING).associateWith { state ->
                val rowId = Uuid.random()
                AccountingExportItemTable.insert {
                    it[id] = rowId
                    it[runId] = run
                    it[provider] = AccountingExportProvider.LEXOFFICE
                    it[journalEntryId] = entry
                    it[entryDate] = LocalDate(2027, 1, 2)
                    it[externalCategoryId] = "c"
                    it[voucherNumber] = rowId.toString().take(32)
                    it[direction] = AccountingExportDirection.INCOME
                    it[grossAmount] = BigDecimal("1.00")
                    it[status] = state
                    it[attempts] = 0
                    it[claimGeneration] = 0
                    it[reconcileChecks] = 0
                }
                rowId
            }
        OrganizationSettingsTable.update {
            it[dunningEnabled] = true
            it[receivableDunningEnabled] = true
        }
        Seeded(webhooks = webhooks, deliveries = deliveries, queuedMessage = queued, sentMessage = sent, run = run, items = items)
    }

/** V1.9.395 (REL-03): outbound work queued in the backup is never resumed by a restore. */
class RestoredQueueNeutralizationTest :
    FunSpec({
        test("queued webhooks, newsletters, accounting exports and the dunning switches are stopped; finished rows stay") {
            val source = newWaveDatabase(false)
            val target = newWaveDatabase(false)
            try {
                val admin = seedWaveAdmin(source.database)
                val seeded = seedQueues(database = source.database, admin = admin)
                restoreService(
                    database = target.database,
                ).restore(actor = admin, bundleFile = exportBundle(database = source.database, actor = admin))

                // Characterization: the rows as they were in the backup are due work for the pollers; restored they are not.
                val now = LocalDateTime(2027, 2, 1, 0, 0)

                fun dueWork(database: Database): Pair<Int, Int> {
                    val ambient = TransactionManager.defaultDatabase
                    TransactionManager.defaultDatabase = database
                    try {
                        return WebhookDeliveryQueue.dueForDelivery(now = now, limit = 10).size to
                            AccountingExportStore
                                .duePendingItemIds(
                                    providers = listOf(AccountingExportProvider.LEXOFFICE),
                                    now = now,
                                    limit = 10,
                                ).size
                    } finally {
                        TransactionManager.defaultDatabase = ambient
                    }
                }
                dueWork(source.database) shouldBe (1 to 1)
                dueWork(target.database) shouldBe (0 to 0)

                transaction(target.database) {
                    fun webhook(state: WebhookDeliveryStatus) =
                        WebhookDeliveryTable
                            .selectAll()
                            .where { WebhookDeliveryTable.id eq seeded.webhooks.getValue(state) }
                            .single()
                    for (state in listOf(WebhookDeliveryStatus.PENDING, WebhookDeliveryStatus.DELIVERING)) {
                        webhook(state)[WebhookDeliveryTable.status] shouldBe WebhookDeliveryStatus.ABANDONED.name
                        webhook(state)[WebhookDeliveryTable.lastError] shouldBe RESTORED_FROM_BACKUP_MARKER
                        webhook(state)[WebhookDeliveryTable.nextAttemptAt].shouldBeNull()
                    }
                    webhook(WebhookDeliveryStatus.DELIVERED)[WebhookDeliveryTable.status] shouldBe WebhookDeliveryStatus.DELIVERED.name

                    fun delivery(state: DeliveryStatus) =
                        MailingDeliveryLogTable
                            .selectAll()
                            .where { MailingDeliveryLogTable.id eq seeded.deliveries.getValue(state) }
                            .single()[MailingDeliveryLogTable.deliveryStatus]
                    delivery(DeliveryStatus.PENDING) shouldBe DeliveryStatus.INTERRUPTED
                    delivery(DeliveryStatus.SENT) shouldBe DeliveryStatus.SENT
                    MailingMessageTable
                        .selectAll()
                        .where { MailingMessageTable.status eq MailingMessageStatus.QUEUED }
                        .toList()
                        .shouldBeEmpty()
                    MailingMessageTable
                        .selectAll()
                        .where { MailingMessageTable.id eq seeded.sentMessage }
                        .single()[MailingMessageTable.status] shouldBe MailingMessageStatus.SENT

                    val run = AccountingExportRunTable.selectAll().where { AccountingExportRunTable.id eq seeded.run }.single()
                    run[AccountingExportRunTable.status] shouldBe AccountingExportRunStatus.ABORTED
                    run[AccountingExportRunTable.activeKey].shouldBeNull()

                    fun item(state: AccountingExportItemStatus) =
                        AccountingExportItemTable
                            .selectAll()
                            .where { AccountingExportItemTable.id eq seeded.items.getValue(state) }
                            .single()[AccountingExportItemTable.status]
                    item(AccountingExportItemStatus.PENDING) shouldBe AccountingExportItemStatus.FAILED
                    item(AccountingExportItemStatus.SENDING) shouldBe AccountingExportItemStatus.UNKNOWN

                    val settings = OrganizationSettingsTable.selectAll().single()
                    settings[OrganizationSettingsTable.dunningEnabled] shouldBe false
                    settings[OrganizationSettingsTable.receivableDunningEnabled] shouldBe false
                }
            } finally {
                source.close()
                target.close()
            }
        }

        test("a bundle without the dunning columns gets false, a non-boolean switch is refused") {
            val defaults = withDunningSwitchesOff(JsonObject(emptyMap()))
            defaults["dunning_enabled"] shouldBe JsonPrimitive(false)
            defaults["receivable_dunning_enabled"] shouldBe JsonPrimitive(false)
            withDunningSwitchesOff(JsonObject(mapOf("dunning_enabled" to JsonNull)))["dunning_enabled"] shouldBe JsonPrimitive(false)
            listOf("dunning_enabled", "receivable_dunning_enabled").forEach { column ->
                val failure =
                    runCatching { withDunningSwitchesOff(JsonObject(mapOf(column to JsonPrimitive("yes")))) }.exceptionOrNull()
                (failure is RestoreIncompleteException) shouldBe true
            }
        }
    })
