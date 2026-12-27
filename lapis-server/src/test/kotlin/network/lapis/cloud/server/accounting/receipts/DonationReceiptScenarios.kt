package network.lapis.cloud.server.accounting.receipts

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.accounting.audit.AuditScenarioDb
import network.lapis.cloud.server.accounting.audit.FinanceAuditFixture
import network.lapis.cloud.server.accounting.journal.JournalEntryReversalTable
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.AuditLogEntryTable
import network.lapis.cloud.server.db.generated.DocumentTable
import network.lapis.cloud.server.db.generated.OrganizationSettingsTable
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.mail.CollectiveReceiptMailer
import network.lapis.cloud.server.postal.PostalDispatchOutcome
import network.lapis.cloud.server.postal.PostalMailProvider
import network.lapis.cloud.server.routes.generateSpendenbescheinigung
import network.lapis.cloud.server.routes.registerDonationReceiptRoutes
import network.lapis.cloud.server.routes.registerMailmergeRoutes
import network.lapis.cloud.server.rpc.DonationReceiptService
import network.lapis.cloud.server.rpc.ORGANIZATION_SETTINGS_ID
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.CollectiveReceiptDecisionInput
import network.lapis.cloud.shared.domain.CollectiveReceiptExclusionReason
import network.lapis.cloud.shared.domain.CollectiveReceiptLegacyDecision
import network.lapis.cloud.shared.domain.CollectiveReceiptPageQuery
import network.lapis.cloud.shared.domain.CollectiveReceiptPreviewDto
import network.lapis.cloud.shared.domain.CollectiveReceiptPreviewQuery
import network.lapis.cloud.shared.domain.CollectiveReceiptRunInput
import network.lapis.cloud.shared.domain.CollectiveReceiptRunState
import network.lapis.cloud.shared.domain.CollectiveReceiptSelection
import network.lapis.cloud.shared.domain.CollectiveReceiptSkipReason
import network.lapis.cloud.shared.domain.CollectiveReceiptState
import network.lapis.cloud.shared.domain.JournalEntryReversalInput
import network.lapis.cloud.shared.domain.PostalDeliveryStatus
import network.lapis.cloud.shared.rpc.CertifiedDonationReversalException
import network.lapis.cloud.shared.rpc.CollectiveReceiptPreviewStaleException
import network.lapis.cloud.shared.rpc.CollectiveReceiptRunActiveException
import network.lapis.cloud.shared.rpc.CollectiveReceiptYearNotEndedException
import network.lapis.cloud.shared.rpc.CollectiveReceiptsDisabledException
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.DonationAlreadyCollectivelyCertifiedException
import network.lapis.cloud.shared.rpc.ForbiddenException
import network.lapis.cloud.shared.rpc.FormRefusalException
import network.lapis.cloud.shared.rpc.ReversedDonationReceiptException
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

private class RecordingCollectiveMailer : CollectiveReceiptMailer {
    val sent = CopyOnWriteArrayList<Pair<String, Int>>()
    private val configured = AtomicBoolean(true)

    override var isConfigured: Boolean
        get() = configured.get()
        set(value) = configured.set(value)

    override fun enqueue(
        toEmail: String,
        receiptId: Uuid,
        calendarYear: Int,
    ) {
        sent += toEmail to calendarYear
    }
}

private class RecordingPostalProvider : PostalMailProvider {
    val letters = CopyOnWriteArrayList<ByteArray>()
    val fail = AtomicBoolean(false)

    /** Runs while the letter is "with the provider", before the outcome is known. */
    @Volatile
    var onDispatch: (suspend () -> Unit)? = null

    override suspend fun dispatchLetter(
        pdfBytes: ByteArray,
        recipientName: String,
        recipientStreet: String,
        recipientPostalCode: String,
        recipientCity: String,
        recipientCountry: String,
    ): PostalDispatchOutcome {
        letters += pdfBytes
        onDispatch?.invoke()
        return if (fail.get()) PostalDispatchOutcome.Failed("boom") else PostalDispatchOutcome.Dispatched("ref-${letters.size}")
    }
}

/** V1.9.400 -- the receipt register and the collective receipts end to end. Tests run in order against one private database. */
internal abstract class DonationReceiptScenarios(
    database: AuditScenarioDb,
    private val concurrency: Boolean,
) : FunSpec({
        val fx = FinanceAuditFixture()
        val storage = File("build/test-document-storage-collective-${Uuid.random()}")
        val mailer = RecordingCollectiveMailer()
        val postal = RecordingPostalProvider()
        val lastYear =
            java.time.LocalDate
                .now()
                .year - 1
        lateinit var treasurer: Uuid
        lateinit var admin: Uuid
        lateinit var donorA: Uuid
        lateinit var donorB: Uuid
        lateinit var stranger: Uuid

        beforeSpec {
            database.activate()
            fx.setUp()
            treasurer = fx.member(role = AccountRole.TREASURER)
            admin = fx.member(role = AccountRole.ADMIN)
            donorA = fx.member(name = "Anna Alt")
            donorB = fx.member(name = "Bernd Neu")
            stranger = fx.member()
        }
        afterSpec {
            database.deactivate()
            storage.deleteRecursively()
        }

        suspend fun <T> ApplicationTestBuilder.receipts(
            who: Uuid,
            block: suspend DonationReceiptService.() -> T,
        ): Result<T> =
            with(fx) {
                attempt(who = who) {
                    DonationReceiptService(
                        call = it,
                        storageRoot = storage,
                        postalMailProvider = postal,
                        mailer = mailer,
                        rateLimiter = FederationInboxRateLimiter(maxRequests = 1_000, window = 1.minutes),
                        worker = null,
                    ).block()
                }
            }

        fun worker() = CollectiveReceiptRunWorker(documentStorageRoot = storage)

        suspend fun ApplicationTestBuilder.donate(
            donor: Uuid,
            amount: String,
            date: LocalDate = LocalDate(lastYear, 5, 1),
        ): String =
            with(fx) {
                accounting(who = treasurer) {
                    postJournalEntry(journalInput(date = date, description = "Spende $amount", amount = amount, donor = donor))
                }.getOrThrow().id
            }

        fun registerKinds(entryId: String) =
            transaction {
                DonationReceiptRegisterTable
                    .selectAll()
                    .where { DonationReceiptRegisterTable.journalEntryId eq Uuid.parse(entryId) }
                    .map { it[DonationReceiptRegisterTable.kind] }
            }

        fun switch(on: Boolean) =
            transaction {
                OrganizationSettingsTable.update({ OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }) {
                    it[collectiveReceiptsEnabled] = on
                    it[postalMailEnabled] = on
                }
            }

        fun runInput(
            preview: CollectiveReceiptPreviewDto,
            decisions: List<CollectiveReceiptDecisionInput> = emptyList(),
            requestId: String = Uuid.random().toString(),
        ) = CollectiveReceiptRunInput(year = preview.year, fingerprint = preview.fingerprint, decisions = decisions, requestId = requestId)

        lateinit var singleEntry: String
        lateinit var a1: String
        lateinit var a2: String
        lateinit var b1: String
        lateinit var runId: String

        test("individual receipt: registered once, repeatable, and it blocks the reversal") {
            fx.app {
                singleEntry = donate(stranger, "11.00")
                val id = Uuid.parse(singleEntry)
                generateSpendenbescheinigung(journalEntryId = id, storageRoot = storage, uploadedBy = treasurer)
                generateSpendenbescheinigung(journalEntryId = id, storageRoot = storage, uploadedBy = treasurer)
                registerKinds(singleEntry) shouldBe listOf("SINGLE")
                transaction {
                    AuditLogEntryTable
                        .selectAll()
                        .where { AuditLogEntryTable.entityType eq AuditEntityType.DONATION_RECEIPT }
                        .count()
                } shouldBe 1L
                with(fx) {
                    accounting(who = treasurer) {
                        reverseJournalEntry(
                            JournalEntryReversalInput(
                                entryId = singleEntry,
                                reversalDate = LocalDate(lastYear, 6, 1),
                                reason = "Falsch gebucht gewesen",
                            ),
                        )
                    }.exceptionOrNull().shouldBeInstanceOf<CertifiedDonationReversalException>()
                }
                transaction {
                    AuditLogEntryTable
                        .selectAll()
                        .where { AuditLogEntryTable.entityType eq AuditEntityType.CERTIFIED_REVERSAL_REJECTION }
                        .count()
                } shouldBe 1L
            }
        }

        test("V1.9.404: a reversed donation gets no single receipt, neither original nor reversal") {
            fx.app {
                val reversed = donate(donorB, "99.00")
                // A receipt from before the register (document archived, no register row), so the donation can still be reversed.
                generateSpendenbescheinigung(journalEntryId = Uuid.parse(reversed), storageRoot = storage, uploadedBy = treasurer)
                transaction {
                    DonationReceiptRegisterTable.deleteWhere { DonationReceiptRegisterTable.journalEntryId eq Uuid.parse(reversed) }
                }
                with(fx) {
                    accounting(who = treasurer) {
                        reverseJournalEntry(
                            JournalEntryReversalInput(
                                entryId = reversed,
                                reversalDate = LocalDate(lastYear, 6, 2),
                                reason = "Falsch gebucht gewesen",
                            ),
                        )
                    }.getOrThrow()
                }
                val reversal =
                    transaction {
                        JournalEntryReversalTable
                            .selectAll()
                            .where { JournalEntryReversalTable.reversedEntryId eq Uuid.parse(reversed) }
                            .single()[JournalEntryReversalTable.reversalEntryId]
                    }
                listOf(Uuid.parse(reversed), reversal).forEach { entry ->
                    runCatching { generateSpendenbescheinigung(journalEntryId = entry, storageRoot = storage, uploadedBy = treasurer) }
                        .exceptionOrNull()
                        .shouldBeInstanceOf<ReversedDonationReceiptException>()
                    registerKinds(entry.toString()) shouldBe emptyList()
                }
            }
        }

        test("preview: reversal pairs, certified, other year and donor-less entries are left out") {
            fx.app {
                a1 = donate(donorA, "100.00")
                a2 = donate(donorA, "20.50")
                b1 = donate(donorB, "30.00")
                donate(donorB, "7.00", LocalDate(lastYear - 1, 5, 1))
                with(fx) {
                    accounting(
                        who = treasurer,
                    ) { postJournalEntry(journalInput(date = LocalDate(lastYear, 5, 2), description = "ohne Spender")) }.getOrThrow()
                }
                val preview = receipts(treasurer) { previewCollectiveReceipts(CollectiveReceiptPreviewQuery(year = lastYear)) }.getOrThrow()
                preview.donorCount shouldBe 2
                preview.entryCount shouldBe 3
                preview.totalAmount.toPlainString() shouldBe "150.50"
                preview.exclusions.associate { it.reason to it.count } shouldBe
                    mapOf(
                        CollectiveReceiptExclusionReason.SINGLE to 1,
                        CollectiveReceiptExclusionReason.REVERSED_PAIR to 2,
                    )
                receipts(stranger) { previewCollectiveReceipts(CollectiveReceiptPreviewQuery(year = lastYear)) }
                    .exceptionOrNull()
                    .shouldBeInstanceOf<ForbiddenException>()
                receipts(treasurer) { previewCollectiveReceipts(CollectiveReceiptPreviewQuery(year = OrganizationTimeZone.today().year)) }
                    .exceptionOrNull()
                    .shouldBeInstanceOf<CollectiveReceiptYearNotEndedException>()
            }
        }

        test("start is refused while off, with a stale preview or without a legacy decision") {
            fx.app {
                switch(false)
                val preview = receipts(treasurer) { previewCollectiveReceipts(CollectiveReceiptPreviewQuery(year = lastYear)) }.getOrThrow()
                receipts(treasurer) { startCollectiveReceiptRun(runInput(preview)) }
                    .exceptionOrNull()
                    .shouldBeInstanceOf<CollectiveReceiptsDisabledException>()
                switch(true)
                receipts(treasurer) { startCollectiveReceiptRun(runInput(preview.copy(fingerprint = "0".repeat(64)))) }
                    .exceptionOrNull()
                    .shouldBeInstanceOf<CollectiveReceiptPreviewStaleException>()
                // An archived individual receipt from before the register: same name and date as a candidate.
                transaction {
                    val old =
                        DocumentTable
                            .selectAll()
                            .where { DocumentTable.title eq "Spendenbescheinigung Bernd Neu ${LocalDate(lastYear, 5, 1)}" }
                            .count()
                    (old > 0) shouldBe true
                }
                val warned = receipts(treasurer) { previewCollectiveReceipts(CollectiveReceiptPreviewQuery(year = lastYear)) }.getOrThrow()
                warned.legacyDonors.map { it.donorMemberId } shouldBe listOf(donorB.toString())
                receipts(treasurer) { startCollectiveReceiptRun(runInput(warned)) }
                    .exceptionOrNull()
                    .shouldBeInstanceOf<FormRefusalException>()
                    .code shouldBe "LEGACY_DECISION_MISSING"
            }
        }

        test("run: issues one receipt per donor, registers every entry and never twice") {
            fx.app {
                val preview = receipts(treasurer) { previewCollectiveReceipts(CollectiveReceiptPreviewQuery(year = lastYear)) }.getOrThrow()
                val decisions =
                    preview.legacyDonors.map {
                        CollectiveReceiptDecisionInput(donorMemberId = it.donorMemberId, decision = CollectiveReceiptLegacyDecision.INCLUDE)
                    }
                val input = runInput(preview, decisions)
                val run = receipts(treasurer) { startCollectiveReceiptRun(input) }.getOrThrow()
                runId = run.id
                run.state shouldBe CollectiveReceiptRunState.RUNNING
                run.plannedCount shouldBe 2
                receipts(treasurer) { startCollectiveReceiptRun(input) }.getOrThrow().id shouldBe runId
                receipts(treasurer) { startCollectiveReceiptRun(runInput(preview, decisions)) }
                    .exceptionOrNull()
                    .shouldBeInstanceOf<CollectiveReceiptRunActiveException>()

                worker().tick()

                val done = receipts(treasurer) { getCollectiveReceiptRun(runId) }.getOrThrow()
                done.state shouldBe CollectiveReceiptRunState.COMPLETED
                done.issuedCount shouldBe 2
                listOf(a1, a2, b1).forEach { registerKinds(it) shouldBe listOf("COLLECTIVE") }
                shouldThrowCertified(storage = storage, uploader = treasurer, entryId = a1)
                worker().tick()
                transaction { CollectiveReceiptTable.selectAll().count() } shouldBe 2L
                receipts(treasurer) { previewCollectiveReceipts(CollectiveReceiptPreviewQuery(year = lastYear)) }
                    .getOrThrow()
                    .donorCount shouldBe 0
            }
        }

        test("the HTTP routes: 409 page for a certified entry, download only for the donor and the finance roles") {
            testApplication {
                application {
                    routing {
                        registerMailmergeRoutes(storage)
                        registerDonationReceiptRoutes(
                            storageRoot = storage,
                            exportRateLimiter = FederationInboxRateLimiter(maxRequests = 100, window = 1.minutes),
                        )
                    }
                }
                val conflict =
                    client.get("/api/mailmerge/donations/$a1/receipt.pdf") { header("X-Member-Id", treasurer.toString()) }
                conflict.status shouldBe HttpStatusCode.Conflict
                conflict.bodyAsText() shouldContain "Sammelbest"
                val receiptId =
                    transaction {
                        CollectiveReceiptTable
                            .selectAll()
                            .where { CollectiveReceiptTable.donorMemberId eq donorA }
                            .single()[CollectiveReceiptTable.id]
                    }
                val path = "/api/donation-receipts/collective/$receiptId.pdf"
                val own = client.get(path) { header("X-Member-Id", donorA.toString()) }
                own.status shouldBe HttpStatusCode.OK
                (own.bodyAsBytes().size > 500) shouldBe true
                client.get(path) { header("X-Member-Id", treasurer.toString()) }.status shouldBe HttpStatusCode.OK
                client.get(path) { header("X-Member-Id", donorB.toString()) }.status shouldBe HttpStatusCode.NotFound
                client
                    .get("/api/donation-receipts/collective/${Uuid.random()}.pdf") { header("X-Member-Id", donorA.toString()) }
                    .status shouldBe HttpStatusCode.NotFound
                client.get(path).status shouldBe HttpStatusCode.Unauthorized
            }
        }

        test("mail goes out once, letters carry the archived bytes and only a failed one is repeated") {
            fx.app {
                val rows =
                    receipts(
                        treasurer,
                    ) { listCollectiveReceipts(runId = runId, query = CollectiveReceiptPageQuery()) }.getOrThrow().rows
                rows.map { it.state }.distinct() shouldBe listOf(CollectiveReceiptState.ISSUED)
                val selection = CollectiveReceiptSelection(runId = runId, receiptIds = rows.map { it.id })
                // Without SMTP nothing is recorded as notified, so the mails can still go out later.
                mailer.isConfigured = false
                receipts(treasurer) { sendCollectiveReceiptMails(selection) }.exceptionOrNull().shouldBeInstanceOf<ConflictException>()
                transaction {
                    CollectiveReceiptTable.selectAll().map { it[CollectiveReceiptTable.mailQueuedAt] }.filterNotNull()
                } shouldBe emptyList()
                mailer.sent.size shouldBe 0
                mailer.isConfigured = true
                receipts(treasurer) { sendCollectiveReceiptMails(selection) }.getOrThrow().queued shouldBe 2
                receipts(treasurer) { sendCollectiveReceiptMails(selection) }.getOrThrow().queued shouldBe 0
                mailer.sent.size shouldBe 2

                postal.fail.set(true)
                receipts(treasurer) { dispatchCollectiveReceiptsByPost(selection) }.getOrThrow().map { it.status }.distinct() shouldBe
                    listOf(PostalDeliveryStatus.FAILED)
                postal.fail.set(false)
                receipts(treasurer) { dispatchCollectiveReceiptsByPost(selection) }.getOrThrow().size shouldBe 2
                receipts(treasurer) { dispatchCollectiveReceiptsByPost(selection) }.getOrThrow().size shouldBe 0
                val archived =
                    storage
                        .walkTopDown()
                        .filter { it.isFile }
                        .map { it.readBytes().toList() }
                        .toSet()
                postal.letters.forEach { (it.toList() in archived) shouldBe true }

                val mine = receipts(donorA) { listMyCollectiveReceipts() }.getOrThrow()
                mine.map { it.totalAmount.toPlainString() } shouldContainExactlyInAnyOrder listOf("120.50")
                receipts(stranger) { listMyCollectiveReceipts() }.getOrThrow() shouldBe emptyList()
            }
        }

        suspend fun ApplicationTestBuilder.postSelection(): CollectiveReceiptSelection {
            val rows =
                receipts(treasurer) { listCollectiveReceipts(runId = runId, query = CollectiveReceiptPageQuery()) }.getOrThrow().rows
            transaction {
                CollectiveReceiptTable.update({ CollectiveReceiptTable.runId eq Uuid.parse(runId) }) {
                    it[postalDeliveryLogId] = null
                    it[postalDispatchStartedAt] = null
                }
            }
            return CollectiveReceiptSelection(runId = runId, receiptIds = rows.map { it.id })
        }

        test("a second dispatch while a letter is with the provider pays no letter twice") {
            fx.app {
                val selection = postSelection()
                val before = postal.letters.size
                var nested = -1
                postal.onDispatch = {
                    postal.onDispatch = null
                    nested = receipts(treasurer) { dispatchCollectiveReceiptsByPost(selection) }.getOrThrow().size
                }
                val outer = receipts(treasurer) { dispatchCollectiveReceiptsByPost(selection) }.getOrThrow().size
                // The nested call sends the one unclaimed letter; the outer call then skips it.
                nested shouldBe 1
                outer shouldBe 1
                postal.letters.size - before shouldBe 2
            }
        }

        test("two parallel dispatches send every letter once").config(enabled = concurrency) {
            fx.app {
                val selection = postSelection()
                val before = postal.letters.size
                postal.onDispatch = { delay(200) }
                val sent =
                    with(fx) {
                        attempt(who = treasurer) { call ->
                            coroutineScope {
                                (1..2)
                                    .map {
                                        async(Dispatchers.IO) {
                                            DonationReceiptService(
                                                call = call,
                                                storageRoot = storage,
                                                postalMailProvider = postal,
                                                mailer = mailer,
                                                rateLimiter = FederationInboxRateLimiter(maxRequests = 1_000, window = 1.minutes),
                                                worker = null,
                                            ).dispatchCollectiveReceiptsByPost(selection)
                                        }
                                    }.awaitAll()
                                    .sumOf { it.size }
                            }
                        }
                    }.getOrThrow()
                postal.onDispatch = null
                sent shouldBe 2
                postal.letters.size - before shouldBe 2
            }
        }

        test("an unfinished claim blocks the letter until it expires") {
            fx.app {
                val selection = postSelection()

                fun claimedAt(at: LocalDateTime) =
                    transaction {
                        CollectiveReceiptTable.update({ CollectiveReceiptTable.runId eq Uuid.parse(runId) }) {
                            it[postalDispatchStartedAt] = at
                        }
                    }
                claimedAt(DbClock.nowLocalDateTime())
                receipts(treasurer) { dispatchCollectiveReceiptsByPost(selection) }.getOrThrow().size shouldBe 0
                claimedAt(LocalDateTime(2000, 1, 1, 0, 0))
                receipts(treasurer) { dispatchCollectiveReceiptsByPost(selection) }.getOrThrow().size shouldBe 2
            }
        }

        test("donors sharing a name and a date are all warned about an old individual receipt") {
            fx.app {
                val date = LocalDate(lastYear - 2, 3, 3)
                val first = fx.member(name = "Erik Doppelt")
                val second = fx.member(name = "Erik Doppelt")
                // The old individual receipt: archived under name and date, but not in the register.
                val old = donate(first, "12.00", date)
                generateSpendenbescheinigung(journalEntryId = Uuid.parse(old), storageRoot = storage, uploadedBy = treasurer)
                transaction {
                    DonationReceiptRegisterTable.deleteWhere { journalEntryId eq Uuid.parse(old) }
                }
                donate(second, "13.00", date)
                val preview =
                    receipts(treasurer) { previewCollectiveReceipts(CollectiveReceiptPreviewQuery(year = lastYear - 2)) }.getOrThrow()
                preview.legacyDonors.map { it.donorMemberId } shouldContainExactlyInAnyOrder listOf(first.toString(), second.toString())
            }
        }

        test("a change between start and issue skips the donor, nothing is certified") {
            fx.app {
                val donor = fx.member(name = "Carla Spaet")
                val other = fx.member(name = "Dora Still")
                val changed = donate(donor, "40.00", LocalDate(lastYear - 1, 2, 1))
                val fine = donate(other, "41.00", LocalDate(lastYear - 1, 2, 2))
                val preview =
                    receipts(admin) { previewCollectiveReceipts(CollectiveReceiptPreviewQuery(year = lastYear - 1)) }.getOrThrow()
                val decisions =
                    preview.legacyDonors.map {
                        CollectiveReceiptDecisionInput(donorMemberId = it.donorMemberId, decision = CollectiveReceiptLegacyDecision.EXCLUDE)
                    }
                val run = receipts(admin) { startCollectiveReceiptRun(runInput(preview, decisions)) }.getOrThrow()
                generateSpendenbescheinigung(journalEntryId = Uuid.parse(changed), storageRoot = storage, uploadedBy = admin)

                worker().tick()

                val rows =
                    receipts(
                        admin,
                    ) { listCollectiveReceipts(runId = run.id, query = CollectiveReceiptPageQuery()) }.getOrThrow().rows
                val skipped = rows.single { it.donorMemberId == donor.toString() }
                skipped.state shouldBe CollectiveReceiptState.SKIPPED
                skipped.skipReason shouldBe CollectiveReceiptSkipReason.CHANGED
                rows.single { it.donorMemberId == other.toString() }.state shouldBe CollectiveReceiptState.ISSUED
                registerKinds(changed) shouldBe listOf("SINGLE")
                registerKinds(fine) shouldBe listOf("COLLECTIVE")
            }
        }

        test("two parallel receipts and a parallel reversal are serialised").config(enabled = concurrency) {
            fx.app {
                repeat(4) { round ->
                    val donor = fx.member()
                    val entry = donate(donor, "5.00", LocalDate(lastYear, 7, 1))
                    val id = Uuid.parse(entry)
                    coroutineScope {
                        (1..2)
                            .map {
                                async(Dispatchers.IO) {
                                    generateSpendenbescheinigung(journalEntryId = id, storageRoot = storage, uploadedBy = treasurer)
                                }
                            }.awaitAll()
                    }
                    registerKinds(entry) shouldBe listOf("SINGLE")

                    val raced = donate(donor, "6.00", LocalDate(lastYear, 7, 2 + round))
                    val receipt =
                        coroutineScope {
                            val certify =
                                async(Dispatchers.IO) {
                                    runCatching {
                                        generateSpendenbescheinigung(
                                            journalEntryId = Uuid.parse(raced),
                                            storageRoot = storage,
                                            uploadedBy = treasurer,
                                        )
                                    }
                                }
                            val reverse =
                                async {
                                    with(fx) {
                                        accounting(who = treasurer) {
                                            reverseJournalEntry(
                                                JournalEntryReversalInput(
                                                    entryId = raced,
                                                    reversalDate = LocalDate(lastYear, 8, 1),
                                                    reason = "Falsch gebucht gewesen",
                                                ),
                                            )
                                        }
                                    }
                                }
                            certify.await() to reverse.await()
                        }
                    // V1.9.404: exactly one of the two wins; the row lock of the journal entry serialises them.
                    if (receipt.first.isSuccess) {
                        registerKinds(raced) shouldBe listOf("SINGLE")
                        receipt.second.exceptionOrNull().shouldBeInstanceOf<CertifiedDonationReversalException>()
                    } else {
                        receipt.first.exceptionOrNull().shouldBeInstanceOf<ReversedDonationReceiptException>()
                        receipt.second.getOrThrow()
                        registerKinds(raced) shouldBe emptyList()
                    }
                }
            }
        }
    })

private fun shouldThrowCertified(
    storage: File,
    uploader: Uuid,
    entryId: String,
) {
    runCatching { generateSpendenbescheinigung(journalEntryId = Uuid.parse(entryId), storageRoot = storage, uploadedBy = uploader) }
        .exceptionOrNull()
        .shouldBeInstanceOf<DonationAlreadyCollectivelyCertifiedException>()
}
