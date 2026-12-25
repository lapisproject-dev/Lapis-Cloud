package network.lapis.cloud.server.lists

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.DevSeedData
import network.lapis.cloud.server.db.generated.AuctionBidTable
import network.lapis.cloud.server.db.generated.AuctionTable
import network.lapis.cloud.server.db.generated.CommitteeTable
import network.lapis.cloud.server.db.generated.ContributionTable
import network.lapis.cloud.server.db.generated.DocumentFolderTable
import network.lapis.cloud.server.db.generated.DocumentTable
import network.lapis.cloud.server.db.generated.DsgvoAuditLogTable
import network.lapis.cloud.server.db.generated.JournalEntryTable
import network.lapis.cloud.server.db.generated.MailingListSubscriptionTable
import network.lapis.cloud.server.db.generated.MailingListTable
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.db.generated.MembershipTierTable
import network.lapis.cloud.server.db.generated.MotionTable
import network.lapis.cloud.server.db.generated.OrganizationSettingsTable
import network.lapis.cloud.server.db.generated.PostalDeliveryLogTable
import network.lapis.cloud.server.db.generated.PostingTable
import network.lapis.cloud.server.db.generated.VoteTable
import network.lapis.cloud.server.mail.MailBranding
import network.lapis.cloud.server.mail.NoOpMailTransport
import network.lapis.cloud.server.mail.newsletter.MailingDeliveryWorker
import network.lapis.cloud.server.mail.newsletter.TEST_TRACKING_BASE_URL
import network.lapis.cloud.server.mail.newsletter.testTrackingToken
import network.lapis.cloud.server.partg.PartgApp
import network.lapis.cloud.server.partg.PartgFixtures
import network.lapis.cloud.server.partg.partgTestApplication
import network.lapis.cloud.server.postal.PostalDispatchOutcome
import network.lapis.cloud.server.postal.PostalMailProvider
import network.lapis.cloud.server.rpc.AccountingService
import network.lapis.cloud.server.rpc.AuctionService
import network.lapis.cloud.server.rpc.ContributionService
import network.lapis.cloud.server.rpc.DocumentService
import network.lapis.cloud.server.rpc.DsgvoService
import network.lapis.cloud.server.rpc.GovernanceService
import network.lapis.cloud.server.rpc.MailingService
import network.lapis.cloud.server.rpc.MemberReads
import network.lapis.cloud.server.rpc.ORGANIZATION_SETTINGS_ID
import network.lapis.cloud.server.rpc.PostalMailService
import network.lapis.cloud.server.testdb.TestDatabase
import network.lapis.cloud.server.testdb.installLaneGuards
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.AuctionStatus
import network.lapis.cloud.shared.domain.CommitteeMembershipMode
import network.lapis.cloud.shared.domain.CommitteeType
import network.lapis.cloud.shared.domain.ContributionPaymentMethod
import network.lapis.cloud.shared.domain.ContributionStatus
import network.lapis.cloud.shared.domain.DocumentAccessLevel
import network.lapis.cloud.shared.domain.DsgvoAuditAction
import network.lapis.cloud.shared.domain.DsgvoSubjectKind
import network.lapis.cloud.shared.domain.GemeinnuetzigkeitSphere
import network.lapis.cloud.shared.domain.JournalEntryDto
import network.lapis.cloud.shared.domain.JournalEntryStatus
import network.lapis.cloud.shared.domain.JournalPageQuery
import network.lapis.cloud.shared.domain.LedgerAccountType
import network.lapis.cloud.shared.domain.MailingDeliveryMode
import network.lapis.cloud.shared.domain.MailingListKind
import network.lapis.cloud.shared.domain.MeetingFormat
import network.lapis.cloud.shared.domain.MeetingStatus
import network.lapis.cloud.shared.domain.MotionStatus
import network.lapis.cloud.shared.domain.PostalDeliveryStatus
import network.lapis.cloud.shared.domain.PostingSide
import network.lapis.cloud.shared.domain.VoteStatus
import network.lapis.cloud.shared.rpc.BadRequestException
import network.lapis.cloud.shared.rpc.ForbiddenException
import network.lapis.cloud.shared.rpc.NotFoundException
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.SqlLogger
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.statements.StatementContext
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.io.File
import java.math.BigDecimal
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.Uuid

/** Counts every SQL statement issued inside the transaction it is registered on. */
private class Statements : SqlLogger {
    var count: Int = 0
        private set

    override fun log(
        context: StatementContext,
        transaction: Transaction,
    ) {
        count++
    }
}

private object UnusedPostalProvider : PostalMailProvider {
    override suspend fun dispatchLetter(
        pdfBytes: ByteArray,
        recipientName: String,
        recipientStreet: String,
        recipientPostalCode: String,
        recipientCity: String,
        recipientCountry: String,
    ): PostalDispatchOutcome = PostalDispatchOutcome.Failed("not used")
}

/**
 * V1.9.393 "Bounded lists" on H2 AND PostgreSQL: the paged methods (union of the pages = the full list, stable order, clamping, keyset rules,
 * roles), the old methods stay complete, the number of statements does not grow with the number of rows, and `getDocument`.
 */
abstract class BoundedListsScenarios(
    private val db: TestDatabase,
) : FunSpec({
        val fx = PartgFixtures()
        val folderIds = mutableListOf<Uuid>()
        val tierIds = mutableListOf<Uuid>()
        val listIds = mutableListOf<Uuid>()
        val auctionIds = mutableListOf<Uuid>()
        val committeeIds = mutableListOf<Uuid>()

        beforeSpec {
            db.activate()
            if (!db.isPostgres) DevSeedData.seedIfEmpty(force = true)
        }
        installLaneGuards(db = db, checkDeadlocks = false)

        afterEach {
            transaction {
                VoteTable.deleteWhere { VoteTable.meetingId inList meetingIdsOf(committeeIds) }
                MotionTable.deleteWhere { MotionTable.targetCommitteeId inList committeeIds }
                MeetingTable.deleteWhere { MeetingTable.committeeId inList committeeIds }
                CommitteeTable.deleteWhere { CommitteeTable.id inList committeeIds }
                AuctionBidTable.deleteWhere { AuctionBidTable.auctionId inList auctionIds }
                AuctionTable.deleteWhere { AuctionTable.id inList auctionIds }
                MailingListSubscriptionTable.deleteWhere { MailingListSubscriptionTable.mailingListId inList listIds }
                MailingListTable.deleteWhere { MailingListTable.id inList listIds }
                DocumentTable.deleteWhere { DocumentTable.folderId inList folderIds }
                DocumentFolderTable.deleteWhere { DocumentFolderTable.id inList folderIds }
                ContributionTable.deleteWhere { ContributionTable.membershipTierId inList tierIds }
                MembershipTierTable.deleteWhere { MembershipTierTable.id inList tierIds }
                PostalDeliveryLogTable.deleteWhere { PostalDeliveryLogTable.recipientMemberId inList fx.memberIds }
                DsgvoAuditLogTable.deleteWhere { DsgvoAuditLogTable.actorMemberId inList fx.memberIds }
                OrganizationSettingsTable.update({ OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }) {
                    it[auctionEnabled] = false
                }
            }
            listOf(committeeIds, auctionIds, listIds, folderIds, tierIds).forEach { it.clear() }
            fx.cleanUp()
            fx.memberIds.clear()
            fx.chapterIds.clear()
            fx.accountIds.clear()
        }
        afterSpec { db.deactivate() }

        fun app(block: suspend PartgApp.() -> Unit) = partgTestApplication(fixtures = fx, block = block)

        suspend fun <T> PartgApp.statements(
            member: Uuid,
            op: suspend (ApplicationCall) -> T,
        ): Pair<Int, T> =
            call(member = member) { call ->
                val counter = Statements()
                transaction {
                    addLogger(counter)
                    val result = runBlocking { op(call) }
                    counter.count to result
                }
            }

        /** [count] POSTED entries of [chapter]; several share a date and a creation time, so only the id decides between them. */
        fun seedJournal(
            count: Int,
            creator: Uuid,
            chapter: Uuid,
            donor: Uuid? = null,
        ): List<Uuid> {
            val bank = fx.ledgerAccount(type = LedgerAccountType.ASSET, name = "Bank")
            val income = fx.ledgerAccount(type = LedgerAccountType.INCOME, name = "Beiträge")
            val extra = fx.ledgerAccount(type = LedgerAccountType.INCOME, name = "Sonstiges")
            return transaction {
                (0 until count).map { index ->
                    val entryId = Uuid.random()
                    val day = LocalDate(2025, 1, 1 + index / 20)
                    JournalEntryTable.insert {
                        it[id] = entryId
                        it[entryDate] = day
                        it[description] = "Listen-Buchung $index"
                        it[voucherReference] = null
                        it[createdBy] = creator
                        it[status] = JournalEntryStatus.POSTED
                        it[postedAt] = LocalDateTime(2025, 2, 1, 9, 0)
                        it[createdAt] = LocalDateTime(2025, 2, 1, 8, index % 2, 0, 123_456_000)
                        it[regionalChapterId] = chapter
                        it[donorMemberId] = donor
                    }
                    listOf(
                        Triple(bank, PostingSide.DEBIT, "10.00"),
                        Triple(income, PostingSide.CREDIT, "7.00"),
                        Triple(extra, PostingSide.CREDIT, "3.00"),
                    ).forEach { (account, postingSide, value) ->
                        PostingTable.insert {
                            it[id] = Uuid.random()
                            it[journalEntryId] = entryId
                            it[ledgerAccountId] = account
                            it[side] = postingSide
                            it[amount] = BigDecimal(value)
                            it[sphere] = GemeinnuetzigkeitSphere.IDEELLER_BEREICH
                            it[costCenterId] = null
                        }
                    }
                    entryId
                }
            }
        }

        fun JournalEntryDto.withSortedPostings() = copy(postings = postings.sortedBy { it.id })

        test("journal pages: the union is the whole list, DESC or ASC, the old list stays complete and the limits are clamped") {
            val admin = fx.member(label = "admin", role = AccountRole.ADMIN)
            val donor = fx.member(label = "donor", role = AccountRole.MEMBER)
            val chapter = fx.chapter()
            seedJournal(count = 260, creator = admin, chapter = chapter, donor = donor)
            app {
                val unit = chapter.toString()

                suspend fun page(
                    limit: Int,
                    offset: Int,
                    oldestFirst: Boolean = false,
                ) = call(member = admin) {
                    AccountingService(it).listJournalPage(
                        JournalPageQuery(unitFilter = unit, limit = limit, offset = offset, oldestFirst = oldestFirst),
                    )
                }
                val full = call(member = admin) { AccountingService(it).listJournal(unitFilter = unit) }
                full.size shouldBe 260
                full.map { it.entryDate.toString() } shouldContainExactly full.map { it.entryDate.toString() }.sorted()

                suspend fun allPages(oldestFirst: Boolean): List<JournalEntryDto> =
                    (0 until 260 step 100).flatMap { page(limit = 100, offset = it, oldestFirst = oldestFirst).entries }
                allPages(oldestFirst = true).map { it.id } shouldContainExactly full.map { it.id }
                allPages(oldestFirst = false).map { it.id } shouldContainExactly full.map { it.id }.reversed()
                allPages(oldestFirst = false).map { it.id } shouldContainExactly allPages(oldestFirst = false).map { it.id }
                // small pages, ties on date and creation time included
                (0 until 45 step 3).flatMap { page(limit = 3, offset = it).entries.map { entry -> entry.id } } shouldContainExactly
                    full.map { it.id }.reversed().take(45)

                page(limit = 3, offset = 0).totalCount shouldBe 260L
                page(limit = 0, offset = 0).entries.size shouldBe 1
                page(limit = -5, offset = 0).entries.size shouldBe 1
                page(limit = 500, offset = 0).entries.size shouldBe 200
                page(limit = 100, offset = 1000).entries shouldBe emptyList()
                page(limit = 3, offset = -7).entries.map { it.id } shouldContainExactly page(limit = 3, offset = 0).entries.map { it.id }

                // the same entry is the same DTO through all three methods (postings as a set)
                val fromPage = page(limit = 1, offset = 0).entries.single()
                val fromList = full.last()
                val fromGet = call(member = admin) { AccountingService(it).getJournalEntry(fromPage.id) }
                fromPage.withSortedPostings() shouldBe fromList.withSortedPostings()
                fromPage.withSortedPostings() shouldBe fromGet.withSortedPostings()
                fromPage.donorMemberDisplayName shouldBe "Partg-Test donor"
                fromPage.postings.size shouldBe 3
            }
        }

        test("journal pages: a chapter treasurer reads only their chapter and never the donor filter; a plain member nothing") {
            val admin = fx.member(label = "admin", role = AccountRole.ADMIN)
            val treasurer = fx.member(label = "kw", role = AccountRole.MEMBER)
            val plain = fx.member(label = "plain", role = AccountRole.MEMBER)
            val own = fx.chapter()
            val other = fx.chapter()
            fx.setParty(true)
            fx.grantTreasurer(member = treasurer, chapter = own)
            val ownIds = seedJournal(count = 4, creator = admin, chapter = own)
            seedJournal(count = 5, creator = admin, chapter = other)
            app {
                val page = call(member = treasurer) { AccountingService(it).listJournalPage(JournalPageQuery()) }
                page.totalCount shouldBe 4L
                page.entries.map { it.id }.toSet() shouldBe ownIds.map { it.toString() }.toSet()
                attempt(member = treasurer) {
                    AccountingService(it).listJournalPage(JournalPageQuery(donorMemberId = plain.toString()))
                }.exceptionOrNull().shouldBeInstanceOf<ForbiddenException>()
                attempt(member = plain) { AccountingService(it).listJournalPage(JournalPageQuery()) }
                    .exceptionOrNull()
                    .shouldBeInstanceOf<ForbiddenException>()
            }
        }

        test("journal: the number of statements does not grow with the number of entries") {
            val admin = fx.member(label = "admin", role = AccountRole.ADMIN)
            val donor = fx.member(label = "donor", role = AccountRole.MEMBER)
            val few = fx.chapter()
            val many = fx.chapter()
            seedJournal(count = 5, creator = admin, chapter = few, donor = donor)
            seedJournal(count = 50, creator = admin, chapter = many, donor = donor)
            app {
                val listFew = statements(admin) { AccountingService(it).listJournal(unitFilter = few.toString()) }
                val listMany = statements(admin) { AccountingService(it).listJournal(unitFilter = many.toString()) }
                listFew.second.size shouldBe 5
                listMany.second.size shouldBe 50
                listMany.first shouldBe listFew.first
                val pageFew = statements(admin) { AccountingService(it).listJournalPage(JournalPageQuery(unitFilter = few.toString())) }
                val pageMany = statements(admin) { AccountingService(it).listJournalPage(JournalPageQuery(unitFilter = many.toString())) }
                pageMany.first shouldBe pageFew.first
            }
        }

        test("contribution pages: union equals the full list, clamped, and a member reads only their own rows") {
            val admin = fx.member(label = "admin", role = AccountRole.ADMIN)
            val members = (1..10).map { fx.member(label = "c$it", role = AccountRole.MEMBER) }
            val tier = Uuid.random()
            transaction {
                MembershipTierTable.insert {
                    it[id] = tier
                    it[name] = "Listen-Tarif $tier"
                    it[description] = "x"
                    it[contributionAmount] = BigDecimal("10.00")
                    it[billingInterval] =
                        network.lapis.cloud.shared.domain.BillingInterval.entries
                            .first()
                    it[active] = true
                    it[paymentTermDays] = 14
                    it[nameKey] = "listen-tarif-$tier"
                }
                members.forEach { member ->
                    (0 until 26).forEach { index ->
                        ContributionTable.insert {
                            it[id] = Uuid.random()
                            it[periodStart] = LocalDate(2000 + index, 1, 1)
                            it[periodEnd] = LocalDate(2000 + index, 12, 31)
                            it[amountDue] = BigDecimal("10.00")
                            it[status] = ContributionStatus.OPEN
                            it[createdAt] = LocalDateTime(2026, 1, 1, 0, 0)
                            it[memberId] = member
                            it[membershipTierId] = tier
                            it[dueDate] = LocalDate(2000 + index, 2, 1)
                            it[paymentMethod] = ContributionPaymentMethod.MANUAL
                        }
                    }
                }
            }
            tierIds += tier
            app {
                suspend fun page(
                    member: Uuid,
                    of: Uuid?,
                    limit: Int,
                    offset: Int,
                ) = call(member = member) {
                    ContributionService(it).listContributionsPage(memberId = of?.toString(), limit = limit, offset = offset)
                }
                val first = members.first()
                val full = call(member = admin) { ContributionService(it).listContributions(memberId = first.toString()) }
                full.size shouldBe 26
                (0 until 26 step 3).flatMap { page(admin, first, 3, it).items.map { row -> row.id } } shouldContainExactly
                    full.map { it.id }
                page(admin, first, 3, 0).totalCount shouldBe 26L
                page(admin, first, 0, 0).items.size shouldBe 1
                page(admin, first, -1, -1).items.map { it.id } shouldContainExactly full.take(1).map { it.id }
                page(admin, first, 3, 500).items shouldBe emptyList()
                // the whole list (all members of the database): complete, clamped to 200
                val everything = call(member = admin) { ContributionService(it).listContributions() }
                (everything.size >= 260) shouldBe true
                page(admin, null, 500, 0).items.size shouldBe 200
                page(admin, null, 500, 0).totalCount shouldBe everything.size.toLong()
                everything.map { it.periodStart.toString() } shouldContainExactly everything.map { it.periodStart.toString() }.sorted()
                // a member asking for someone else gets their own rows
                val own = page(members[1], first, 200, 0)
                own.totalCount shouldBe 26L
                own.items.map { it.memberId }.toSet() shouldBe setOf(members[1].toString())
            }
        }

        test("DSGVO log: keyset pages cover the list exactly, ties included; cursor rules and ADMIN only") {
            val admin = fx.member(label = "admin", role = AccountRole.ADMIN)
            val board = fx.member(label = "board", role = AccountRole.BOARD)
            val subject = Uuid.random()
            val bigSubject = Uuid.random()
            transaction {
                listOf(subject to 8, bigSubject to 260).forEach { (who, count) ->
                    (0 until count).forEach { index ->
                        DsgvoAuditLogTable.insert {
                            it[id] = Uuid.random()
                            it[occurredAt] = LocalDateTime(2026, 1, 1, 10, 0, index / 3 % 60, 987_654_000)
                            it[actorMemberId] = admin
                            it[actorRole] = AccountRole.ADMIN
                            it[action] = DsgvoAuditAction.EXPORT
                            it[subjectMemberId] = who
                            it[requestId] = null
                            it[outcomeSummary] = null
                            it[legalBasis] = null
                            it[subjectKind] = DsgvoSubjectKind.MEMBER
                        }
                    }
                }
            }
            app {
                suspend fun walk(
                    of: Uuid,
                    limit: Int,
                ): List<String> {
                    val seen = mutableListOf<String>()
                    var cursor: network.lapis.cloud.shared.domain.DsgvoAuditLogEntryDto? = null
                    do {
                        val last = cursor
                        val rows =
                            call(member = admin) {
                                DsgvoService(call = it).listAuditLogPage(
                                    subjectMemberId = of.toString(),
                                    beforeOccurredAt = last?.occurredAt,
                                    beforeId = last?.id,
                                    limit = limit,
                                )
                            }
                        seen += rows.map { it.id }
                        cursor = rows.lastOrNull()
                    } while (rows.size == limit.coerceIn(1, 200))
                    return seen
                }
                val full = call(member = admin) { DsgvoService(call = it).listAuditLog(subjectMemberId = subject.toString()) }
                full.size shouldBe 8
                walk(subject, 3) shouldContainExactly full.map { it.id }
                walk(subject, 3) shouldContainExactly walk(subject, 3)
                val big = call(member = admin) { DsgvoService(call = it).listAuditLog(subjectMemberId = bigSubject.toString()) }
                big.size shouldBe 260
                walk(bigSubject, 500) shouldContainExactly big.map { it.id }

                suspend fun size(limit: Int) =
                    call(member = admin) {
                        DsgvoService(call = it).listAuditLogPage(subjectMemberId = bigSubject.toString(), limit = limit).size
                    }
                size(0) shouldBe 1
                size(-5) shouldBe 1
                size(500) shouldBe 200
                attempt(member = admin) { DsgvoService(call = it).listAuditLogPage(beforeId = Uuid.random().toString()) }
                    .exceptionOrNull()
                    .shouldBeInstanceOf<BadRequestException>()
                attempt(member = admin) { DsgvoService(call = it).listAuditLogPage(beforeOccurredAt = LocalDateTime(2026, 1, 1, 0, 0)) }
                    .exceptionOrNull()
                    .shouldBeInstanceOf<BadRequestException>()
                attempt(member = admin) {
                    DsgvoService(call = it).listAuditLogPage(beforeOccurredAt = LocalDateTime(2026, 1, 1, 0, 0), beforeId = "nope")
                }.exceptionOrNull().shouldBeInstanceOf<NotFoundException>()
                attempt(member = board) { DsgvoService(call = it).listAuditLogPage() }
                    .exceptionOrNull()
                    .shouldBeInstanceOf<ForbiddenException>()
            }
        }

        test("postal log: keyset pages cover the whole list, the list stays complete, financial roles only") {
            val treasurer = fx.member(label = "treasurer", role = AccountRole.TREASURER)
            val plain = fx.member(label = "plain", role = AccountRole.MEMBER)
            transaction {
                (0 until 260).forEach { index ->
                    PostalDeliveryLogTable.insert {
                        it[id] = Uuid.random()
                        it[documentReference] = "Dokument $index"
                        it[dispatchedAt] = LocalDateTime(2026, 2, 1, 10, index / 4 % 60, 0, 555_000)
                        it[status] = PostalDeliveryStatus.SENT
                        it[providerReference] = null
                        it[errorMessage] = null
                        it[recipientMemberId] = plain
                    }
                }
            }
            app {
                fun service(call: ApplicationCall) =
                    PostalMailService(call = call, storageRoot = File("build/bounded-lists"), postalMailProvider = UnusedPostalProvider)
                val full = call(member = treasurer) { service(it).listPostalDeliveryLog() }
                (full.size >= 260) shouldBe true
                val seen = mutableListOf<String>()
                var cursor: network.lapis.cloud.shared.domain.PostalDeliveryLogDto? = null
                do {
                    val last = cursor
                    val rows =
                        call(member = treasurer) {
                            service(it).listPostalDeliveryLogPage(beforeDispatchedAt = last?.dispatchedAt, beforeId = last?.id, limit = 7)
                        }
                    seen += rows.map { it.id }
                    cursor = rows.lastOrNull()
                } while (rows.size == 7)
                seen shouldContainExactly full.map { it.id }
                call(member = treasurer) { service(it).listPostalDeliveryLogPage(limit = 0) }.size shouldBe 1
                call(member = treasurer) { service(it).listPostalDeliveryLogPage(limit = 999) }.size shouldBe 200
                attempt(member = treasurer) { service(it).listPostalDeliveryLogPage(beforeId = Uuid.random().toString()) }
                    .exceptionOrNull()
                    .shouldBeInstanceOf<BadRequestException>()
                attempt(member = plain) { service(it).listPostalDeliveryLogPage() }
                    .exceptionOrNull()
                    .shouldBeInstanceOf<ForbiddenException>()
            }
        }

        test("documents: the folder list stays complete and newest first; getDocument sees exactly what listDocuments(null) shows") {
            val creator = fx.member(label = "creator", role = AccountRole.ADMIN)
            val folder = Uuid.random()
            val levels = DocumentAccessLevel.entries
            val documents = mutableListOf<Uuid>()
            val deleted = Uuid.random()
            transaction {
                DocumentFolderTable.insert {
                    it[id] = folder
                    it[name] = "Listen-Ordner"
                    it[parentFolderId] = null
                    it[accessLevel] = DocumentAccessLevel.PUBLIC_MEMBERS
                }

                fun add(
                    documentId: Uuid,
                    level: DocumentAccessLevel,
                    removed: Boolean,
                    index: Int,
                ) {
                    DocumentTable.insert {
                        it[id] = documentId
                        it[folderId] = folder
                        it[title] = "Dokument $index"
                        it[currentVersionId] = null
                        it[createdBy] = creator
                        it[createdAt] = LocalDateTime(2026, 1, 1, 10, index / 5 % 60)
                        it[accessLevel] = level
                        it[isDeleted] = removed
                    }
                }
                (0 until 260).forEach { index ->
                    val documentId = Uuid.random()
                    documents += documentId
                    add(documentId, levels[index % levels.size], removed = false, index = index)
                }
                add(deleted, DocumentAccessLevel.PUBLIC_MEMBERS, removed = true, index = 261)
            }
            folderIds += folder
            app {
                val adminList = call(member = creator) { DocumentService(call = it).listDocuments(folder.toString()) }
                adminList.size shouldBe 260
                val order =
                    transaction {
                        DocumentTable
                            .selectAll()
                            .where { DocumentTable.id inList documents }
                            .orderBy(DocumentTable.createdAt to SortOrder.DESC, DocumentTable.id to SortOrder.DESC)
                            .map { it[DocumentTable.id].toString() }
                    }
                adminList.map { it.id } shouldContainExactly order

                listOf(AccountRole.MEMBER, AccountRole.BOARD, AccountRole.TREASURER, AccountRole.ADMIN).forEach { role ->
                    val reader = fx.member(label = "reader-$role", role = role)
                    val visible = call(member = reader) { DocumentService(call = it).listDocuments(null) }.associateBy { it.id }
                    (documents.take(levels.size) + deleted).forEach { documentId ->
                        val result = attempt(member = reader) { DocumentService(call = it).getDocument(documentId.toString()) }
                        val listed = visible[documentId.toString()]
                        if (listed != null) {
                            result.getOrThrow() shouldBe listed
                        } else {
                            result.exceptionOrNull().shouldBeInstanceOf<NotFoundException>()
                        }
                    }
                }
                val board = fx.member(label = "board", role = AccountRole.BOARD)
                val adminOnly = documents[levels.indexOf(DocumentAccessLevel.ADMIN_ONLY)]
                listOf(adminOnly.toString(), deleted.toString(), Uuid.random().toString(), "abc").forEach { id ->
                    attempt(member = board) { DocumentService(call = it).getDocument(id) }
                        .exceptionOrNull()
                        .shouldBeInstanceOf<NotFoundException>()
                }
            }
        }

        test("votes come ordered by openedAt then id, filtered or not") {
            val admin = fx.member(label = "admin", role = AccountRole.ADMIN)
            val committee = Uuid.random()
            val meeting = Uuid.random()
            val motion = Uuid.random()
            transaction {
                CommitteeTable.insert {
                    it[id] = committee
                    it[name] = "Listen-Gremium"
                    it[type] = CommitteeType.WORKING_GROUP
                    it[description] = "x"
                    it[active] = true
                    it[quorumPercent] = 50
                    it[createdAt] = LocalDateTime(2026, 1, 1, 0, 0)
                    it[membershipMode] = CommitteeMembershipMode.entries.first()
                }
                MeetingTable.insert {
                    it[id] = meeting
                    it[committeeId] = committee
                    it[title] = "Listen-Sitzung"
                    it[scheduledAt] = LocalDateTime(2026, 3, 1, 18, 0)
                    it[format] = MeetingFormat.ONLINE
                    it[status] = MeetingStatus.PLANNED
                    it[createdAt] = LocalDateTime(2026, 1, 1, 0, 0)
                }
                MotionTable.insert {
                    it[id] = motion
                    it[targetCommitteeId] = committee
                    it[title] = "Antrag"
                    it[rationale] = "x"
                    it[text] = "x"
                    it[submitterMemberId] = admin
                    it[status] = MotionStatus.entries.first()
                    it[submittedAt] = LocalDateTime(2026, 1, 1, 0, 0)
                }
                (0 until 9).forEach { index ->
                    VoteTable.insert {
                        it[id] = Uuid.random()
                        it[title] = "Abstimmung $index"
                        it[status] = VoteStatus.CLOSED
                        it[openedBy] = admin
                        it[openedAt] = LocalDateTime(2026, 3, 1, 18, (8 - index) / 3)
                        it[motionId] = motion
                        it[meetingId] = meeting
                    }
                }
            }
            committeeIds += committee
            app {
                val expected =
                    transaction {
                        VoteTable
                            .selectAll()
                            .where { VoteTable.motionId eq motion }
                            .orderBy(VoteTable.openedAt to SortOrder.ASC, VoteTable.id to SortOrder.ASC)
                            .map { it[VoteTable.id].toString() }
                    }
                val filtered = call(member = admin) { GovernanceService(call = it).listVotes(motionId = motion.toString(), status = null) }
                filtered.map { it.id } shouldContainExactly expected
                val unfiltered = call(member = admin) { GovernanceService(call = it).listVotes(motionId = null, status = null) }
                unfiltered.map { it.id }.filter { it in expected } shouldContainExactly expected
            }
        }

        test("mailing lists: the number of statements does not grow with the number of static lists, counts are right") {
            val board = fx.member(label = "board", role = AccountRole.BOARD)
            val member = fx.member(label = "member", role = AccountRole.MEMBER)

            fun addList(index: Int): Uuid {
                val id = Uuid.random()
                transaction {
                    MailingListTable.insert {
                        it[MailingListTable.id] = id
                        it[name] = "Liste $index $id"
                        it[description] = null
                        it[createdBy] = board
                        it[kind] = MailingListKind.MANUAL
                        it[ruleJson] = null
                        it[mandatory] = false
                    }
                    listOfNotNull(board, member.takeIf { index % 2 == 0 }).forEach { who ->
                        MailingListSubscriptionTable.insert {
                            it[MailingListSubscriptionTable.id] = Uuid.random()
                            it[subscribedAt] = LocalDateTime(2026, 1, 1, 0, 0)
                            it[unsubscribedAt] = null
                            it[mailingListId] = id
                            it[memberId] = who
                        }
                    }
                }
                listIds += id
                return id
            }

            fun service(call: ApplicationCall) =
                MailingService(
                    call = call,
                    deliveryWorker =
                        MailingDeliveryWorker(
                            transport = NoOpMailTransport(),
                            branding = MailBranding.notConfigured(),
                            mode = MailingDeliveryMode.LOG,
                            trackingToken = testTrackingToken(),
                            baseUrl = TEST_TRACKING_BASE_URL,
                            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
                            sendDelay = 0.milliseconds,
                        ),
                    deliveryMode = MailingDeliveryMode.LOG,
                    branding = MailBranding.notConfigured(),
                    attachmentStorageRoot = File("build/bounded-lists"),
                )
            val first = addList(0)
            app {
                statements(member) { service(it).listMailingLists() } // warm-up: one-time reads must not count
                val one = statements(member) { service(it).listMailingLists() }
                (1..10).forEach { addList(it) }
                val eleven = statements(member) { service(it).listMailingLists() }
                eleven.first shouldBe one.first
                val byId = eleven.second.associateBy { it.id }
                byId.getValue(first.toString()).subscriberCount shouldBe 2
                byId.getValue(first.toString()).isSubscribedByCurrentMember shouldBe true
                byId.getValue(listIds[1].toString()).subscriberCount shouldBe 1
                byId.getValue(listIds[1].toString()).isSubscribedByCurrentMember shouldBe false
            }
        }

        test("my bids: a fixed number of statements for 1 or 20 auctions (LTR and euro), with the outcome of each auction") {
            val seller = fx.member(label = "seller", role = AccountRole.MEMBER)
            val bidder = fx.member(label = "bidder", role = AccountRole.MEMBER)
            val rival = fx.member(label = "rival", role = AccountRole.MEMBER)
            transaction {
                OrganizationSettingsTable.update({ OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }) { it[auctionEnabled] = true }
            }

            /** Odd index: euro auction; every third one is led by the rival. */
            fun addAuction(index: Int): Uuid {
                val id = Uuid.random()
                val fiat = index % 2 == 1
                transaction {
                    AuctionTable.insert {
                        it[AuctionTable.id] = id
                        it[title] = "Auktion $index"
                        it[description] = "x"
                        it[startingBidLtr] = if (fiat) null else BigDecimal("1.00")
                        it[buyNowPriceLtr] = null
                        it[status] = AuctionStatus.OPEN
                        it[sellerMemberId] = seller
                        it[winnerMemberId] = null
                        it[finalPriceLtr] = null
                        it[listingFeeLtr] = BigDecimal("0.00")
                        it[createdAt] = LocalDateTime(2026, 1, 1, 0, 0)
                        it[endsAt] = LocalDateTime(2099, 1, 1, 0, 0)
                        it[settledAt] = null
                        it[currency] = if (fiat) "EUR" else "LTR"
                        it[startingPriceMinor] = if (fiat) 100L else null
                        it[sellerDisclaimerVersion] = if (fiat) "test" else null
                    }
                    val rivalMax = if (index % 3 == 0) 900 else 300
                    listOf(bidder to 500, rival to rivalMax).forEach { (who, max) ->
                        AuctionBidTable.insert {
                            it[AuctionBidTable.id] = Uuid.random()
                            it[auctionId] = id
                            it[bidderMemberId] = who
                            it[maxBidLtr] = if (fiat) null else BigDecimal(max).movePointLeft(2)
                            it[maxBidMinor] = if (fiat) max.toLong() else null
                            it[createdAt] = LocalDateTime(2026, 1, 2, 0, index)
                        }
                    }
                }
                auctionIds += id
                return id
            }
            addAuction(0)
            app {
                statements(bidder) { AuctionService(call = it).listMyBids() } // warm-up: one-time reads must not count
                val one = statements(bidder) { AuctionService(call = it).listMyBids() }
                (1..19).forEach { addAuction(it) }
                val twenty = statements(bidder) { AuctionService(call = it).listMyBids() }
                twenty.first shouldBe one.first
                twenty.second.size shouldBe 20
                twenty.second.forEach { bid ->
                    val index = bid.auctionTitle.removePrefix("Auktion ").toInt()
                    bid.isCurrentLeader shouldBe (index % 3 != 0)
                    bid.currency shouldBe if (index % 2 == 1) "EUR" else "LTR"
                    bid.maxBidMinor shouldBe if (index % 2 == 1) 500L else null
                    bid.maxBidLtr?.compareTo(BigDecimal("5.00")) shouldBe if (index % 2 == 1) null else 0
                    bid.auctionStatus shouldBe AuctionStatus.OPEN
                }
                // newest bid first
                twenty.second.map { it.createdAt.toString() } shouldContainExactly
                    twenty.second.map { it.createdAt.toString() }.sortedDescending()
            }
        }

        test("the member list pages by name then id: complete, without duplicates, the same twice") {
            val prefix = "Zz Liste "
            val ids =
                listOf("Berta", "Anton", "Anton", "Caesar", "Dora").map { name ->
                    val id = fx.member(label = name, role = AccountRole.MEMBER)
                    transaction {
                        network.lapis.cloud.server.db.generated.MemberTable.update({
                            network.lapis.cloud.server.db.generated.MemberTable.id eq id
                        }) { it[displayName] = prefix + name }
                    }
                    id
                }

            fun walk(): List<String> =
                transaction {
                    val total = MemberReads.countActiveMembers().toInt()
                    (0 until total step 2).flatMap { MemberReads.listActiveMembers(limit = 2, offset = it) }.map { it.id }
                }
            val all = transaction { MemberReads.listActiveMembers() }
            walk() shouldContainExactly all.map { it.id }
            walk() shouldContainExactly walk()
            walk().toSet().size shouldBe walk().size
            all.filter { it.displayName.startsWith(prefix) }.map { it.displayName } shouldContainExactly
                listOf("Anton", "Anton", "Berta", "Caesar", "Dora").map { prefix + it }
            all.map { it.id }.containsAll(ids.map { it.toString() }) shouldBe true
        }

        test("V199 created its six indexes") {
            val names =
                transaction {
                    val sql =
                        if (db.isPostgres) {
                            "SELECT lower(indexname) FROM pg_indexes WHERE schemaname = CURRENT_SCHEMA"
                        } else {
                            "SELECT lower(index_name) FROM information_schema.indexes"
                        }
                    val result = mutableSetOf<String>()
                    exec(sql) { rs -> while (rs.next()) result += rs.getString(1) }
                    result
                }
            listOf(
                "idx_vote_meeting_status",
                "idx_motion_agenda_item",
                "idx_resolution_agenda_item",
                "idx_journal_entry_donor",
                "idx_dsgvo_audit_log_occurred",
                "idx_postal_delivery_log_dispatched",
            ).filter { it !in names } shouldBe emptyList()
        }
    })

private fun meetingIdsOf(committeeIds: List<Uuid>): List<Uuid> =
    MeetingTable.selectAll().where { MeetingTable.committeeId inList committeeIds }.map { it[MeetingTable.id] }
