package network.lapis.cloud.server.routes

import io.ktor.http.ContentDisposition
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.PartData
import io.ktor.http.content.forEachPart
import io.ktor.http.withCharset
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.request.receiveMultipart
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.number
import kotlinx.serialization.json.Json
import network.lapis.cloud.server.accounting.journal.JournalEntryOriginResolver
import network.lapis.cloud.server.accounting.journal.JournalOrigin
import network.lapis.cloud.server.accounting.journal.ReversedPairs
import network.lapis.cloud.server.accounting.receipts.DonationAmount
import network.lapis.cloud.server.accounting.receipts.DonationReceiptRegister
import network.lapis.cloud.server.accounting.receipts.SingleRegistration
import network.lapis.cloud.server.audit.AuditLogRecorder
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.forNonKeyUpdate
import network.lapis.cloud.server.db.generated.AccountTable
import network.lapis.cloud.server.db.generated.CommitteeTable
import network.lapis.cloud.server.db.generated.ContributionTable
import network.lapis.cloud.server.db.generated.EventRegistrationTable
import network.lapis.cloud.server.db.generated.EventTable
import network.lapis.cloud.server.db.generated.JournalEntryTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.MembershipTierTable
import network.lapis.cloud.server.db.generated.OpenItemTable
import network.lapis.cloud.server.db.generated.OrganizationSettingsTable
import network.lapis.cloud.server.events.EventStore
import network.lapis.cloud.server.member.MemberCountryStore
import network.lapis.cloud.server.payment.bankstatement.PaymentReferenceAllocator
import network.lapis.cloud.server.pdf.BeitragsrechnungPdfGenerator
import network.lapis.cloud.server.pdf.EinladungPdfGenerator
import network.lapis.cloud.server.pdf.EventInvoicePdfGenerator
import network.lapis.cloud.server.pdf.SpendenbescheinigungPdfGenerator
import network.lapis.cloud.server.rpc.ORGANIZATION_SETTINGS_ID
import network.lapis.cloud.server.rpc.eligibleMemberIds
import network.lapis.cloud.server.rpc.generalAssemblyCondition
import network.lapis.cloud.server.rpc.isRuleCommittee
import network.lapis.cloud.server.rpc.toOrganizationSettingsDto
import network.lapis.cloud.server.security.AccountRights
import network.lapis.cloud.server.security.requireRole
import network.lapis.cloud.server.security.resolveCurrentMember
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.CommitteeType
import network.lapis.cloud.shared.domain.ContributionDto
import network.lapis.cloud.shared.domain.DocumentAccessLevel
import network.lapis.cloud.shared.domain.DonationReceiptAuditSnapshot
import network.lapis.cloud.shared.domain.DonationReceiptKind
import network.lapis.cloud.shared.domain.InvitationAudience
import network.lapis.cloud.shared.domain.JournalEntryDto
import network.lapis.cloud.shared.domain.JournalEntryStatus
import network.lapis.cloud.shared.domain.MemberDto
import network.lapis.cloud.shared.domain.OrganizationSettingsDto
import network.lapis.cloud.shared.rpc.BadRequestException
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.DonationAlreadyCollectivelyCertifiedException
import network.lapis.cloud.shared.rpc.NotFoundException
import network.lapis.cloud.shared.rpc.ReversedDonationReceiptException
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.io.File
import java.math.BigDecimal
import kotlin.uuid.Uuid

private val FINANCIAL_DOC_ROLES = arrayOf(AccountRole.TREASURER, AccountRole.BOARD, AccountRole.ADMIN)
private val GOVERNANCE_DOC_ROLES = arrayOf(AccountRole.BOARD, AccountRole.ADMIN)

/**
 * Hard cap on `recipientMemberId` parts accepted by `/api/mailmerge/invitations` -- DoS guard.
 * Each recipient triggers a synchronous DB lookup inside a blocking `transaction {}` plus at
 * least one full PDF page held in memory by [network.lapis.cloud.server.pdf.LetterPdfBuilder]
 * until `toByteArray()`; without a cap, a BOARD/ADMIN caller could submit an unbounded number of
 * parts and exhaust memory or stall a JDBC thread for a long time. Mirrors [DocumentRoutes]'
 * `MAX_UPLOAD_BYTES` DoS-guard idiom, sized for the realistic case (a general-assembly invite to
 * an entire membership base), not for hypothetical bulk/batch mail-merge (out of scope this wave).
 */
private const val MAX_INVITATION_RECIPIENTS = 1_000 // kept in sync with the shared MAX_INVITATION_PDF_PART_SIZE

/** Hard cap on `bodyText` length -- generous for a real letter body, well below what would let a single request pin a JDBC/render thread pathologically long via [network.lapis.cloud.server.pdf.LetterPdfBuilder]'s hand-rolled word-wrap. */
private const val MAX_BODY_TEXT_LENGTH = 20_000

/**
 * V0.4.1 Serienbrief/PDF-Engine: PDF bytes travel over these plain Ktor HTTP routes, not Kilua
 * RPC -- exactly mirroring [registerDocumentRoutes]' own idiom for binary payloads.
 *
 * Access tiers: Beitragsrechnung/Spendenbescheinigung ([FINANCIAL_DOC_ROLES] --
 * TREASURER/BOARD/ADMIN) match [network.lapis.cloud.server.rpc.AccountingService]'s own read
 * tier -- deliberately more conservative than [network.lapis.cloud.server.rpc.ContributionService]'s
 * "member can see their own data" carve-out; a member cannot self-serve their own invoice/receipt
 * this wave. Einladung ([GOVERNANCE_DOC_ROLES] -- BOARD/ADMIN) matches
 * [network.lapis.cloud.server.rpc.DocumentService]'s folder/document-creation precedent
 * (governance correspondence).
 *
 * **Completeness guards** (own judgement call, not explicitly mandated by the plan -- comment
 * here so a future maintainer knows these can be relaxed without it reading as an accidental
 * regression): generating a Beitragsrechnung/Spendenbescheinigung for a member with no complete
 * postal address on file, or a Spendenbescheinigung while
 * [OrganizationSettingsDto.taxExemptionAuthority]/[OrganizationSettingsDto.taxExemptionDate] are
 * unset, is rejected with [ConflictException] (409) rather than silently emitting an undeliverable
 * or legally-deficient document. Einladung recipients missing an address are NOT hard-failed --
 * see [EinladungPdfGenerator] KDoc.
 *
 * **Archiving**: Beitragsrechnung/Spendenbescheinigung PDFs are archived into the existing
 * Document/DocumentVersion store via [archiveGeneratedPdf] right after generation (retention/
 * audit argument -- see that function's KDoc); Einladung is not (ephemeral governance
 * correspondence). Archived copies use [DocumentAccessLevel.ADMIN_ONLY] -- deliberately more
 * restrictive than `BOARD_ONLY`, staying ADMIN_ONLY even now that the pre-existing gap this
 * comment used to flag (`canAccessDocumentAtLevel(BOARD_ONLY)` delegating to `isPrivileged`,
 * which a TREASURER never satisfied) is fixed -- see
 * [network.lapis.cloud.server.security.canAccessDocumentAtLevel] KDoc ("Welle Treasurer Document
 * Upload"). No reason to loosen these particular archived copies just because the general
 * Document browser now lets a TREASURER read BOARD_ONLY content too.
 *
 * **V0.4.2 (Letterxpress postal-mail dispatch)** reuses [generateBeitragsrechnung]/
 * [generateSpendenbescheinigung]/[loadMailmergeMember]/[loadOrganizationSettingsDto]/
 * [requireCompleteAddress] (all `internal`, not `private`, for exactly this reason) from
 * [network.lapis.cloud.server.rpc.PostalMailService] rather than duplicating PDF generation --
 * see that class's KDoc. Einladung postal dispatch does NOT reuse [generateEinladung] (which
 * renders one combined multi-page PDF for all recipients at once); it calls
 * [network.lapis.cloud.server.pdf.EinladungPdfGenerator.generate] directly, once per recipient.
 *
 * **Out of scope this wave**: no bulk/batch mail-merge UI, no KVision client screens.
 */
fun Route.registerMailmergeRoutes(storageRoot: File) {
    get("/api/mailmerge/contributions/{contributionId}/invoice.pdf") {
        val contributionId = call.parameters["contributionId"]?.let { runCatching { Uuid.parse(it) }.getOrNull() }
        if (contributionId == null) {
            call.respond(HttpStatusCode.BadRequest, "Invalid contributionId")
            return@get
        }
        val current = resolveCurrentMember(call)
        current.requireRole(*FINANCIAL_DOC_ROLES)
        try {
            val doc = generateBeitragsrechnung(contributionId = contributionId, storageRoot = storageRoot, uploadedBy = current.memberId)
            call.respondPdf(bytes = doc.bytes, fileName = doc.fileName)
        } catch (e: NotFoundException) {
            call.respond(HttpStatusCode.NotFound, e.message)
        } catch (e: ConflictException) {
            call.respond(HttpStatusCode.Conflict, e.message)
        }
    }

    get("/api/mailmerge/donations/{journalEntryId}/receipt.pdf") {
        val journalEntryId = call.parameters["journalEntryId"]?.let { runCatching { Uuid.parse(it) }.getOrNull() }
        if (journalEntryId == null) {
            call.respond(HttpStatusCode.BadRequest, "Invalid journalEntryId")
            return@get
        }
        val current = resolveCurrentMember(call)
        current.requireRole(*FINANCIAL_DOC_ROLES)
        try {
            val doc =
                generateSpendenbescheinigung(journalEntryId = journalEntryId, storageRoot = storageRoot, uploadedBy = current.memberId)
            call.respondPdf(bytes = doc.bytes, fileName = doc.fileName)
        } catch (e: DonationAlreadyCollectivelyCertifiedException) {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respondText(
                text = alreadyCollectivelyCertifiedHtml(),
                contentType = ContentType.Text.Html.withCharset(Charsets.UTF_8),
                status = HttpStatusCode.Conflict,
            )
        } catch (e: ReversedDonationReceiptException) {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respondText(
                text = reversedDonationReceiptHtml(),
                contentType = ContentType.Text.Html.withCharset(Charsets.UTF_8),
                status = HttpStatusCode.Conflict,
            )
        } catch (e: NotFoundException) {
            call.respond(HttpStatusCode.NotFound, e.message)
        } catch (e: ConflictException) {
            call.respond(HttpStatusCode.Conflict, e.message)
        }
    }

    // Welle V1.4.3.6 "Externe Rechnungsstellung" -- same authenticated-Ktor-route idiom (NOT Kilua
    // RPC) every other binary PDF payload in this file already uses; see class KDoc "PDF bytes
    // travel over these plain Ktor HTTP routes". FINANCIAL_DOC_ROLES (TREASURER/BOARD/ADMIN), same
    // read tier as the Beitragsrechnung/Spendenbescheinigung downloads above -- deliberately more
    // permissive than `EventService.issueEventInvoice` itself (TREASURER/ADMIN only, see that
    // method's KDoc): downloading an already-issued invoice is a read, not the write that creates
    // the underlying open item.
    get("/api/mailmerge/events/registrations/{registrationId}/invoice.pdf") {
        val registrationId = call.parameters["registrationId"]?.let { runCatching { Uuid.parse(it) }.getOrNull() }
        if (registrationId == null) {
            call.respond(HttpStatusCode.BadRequest, "Invalid registrationId")
            return@get
        }
        val current = resolveCurrentMember(call)
        current.requireRole(*FINANCIAL_DOC_ROLES)
        try {
            val bytes = generateEventInvoice(registrationId)
            call.respondPdf(bytes = bytes, fileName = "Rechnung-Veranstaltung-$registrationId.pdf")
        } catch (e: NotFoundException) {
            call.respond(HttpStatusCode.NotFound, e.message)
        } catch (e: ConflictException) {
            call.respond(HttpStatusCode.Conflict, e.message)
        }
    }

    post("/api/mailmerge/invitations") {
        val current = resolveCurrentMember(call)
        current.requireRole(*GOVERNANCE_DOC_ROLES)

        var title: String? = null
        var eventDateTimeRaw: String? = null
        var location: String? = null
        var bodyText: String? = null
        val recipientMemberIdRaw = mutableListOf<String>()
        var recipientCapExceeded = false
        // V1.9.101 -- "invite all active members": audience/committeeId/part (absent = the unchanged explicit-selection route).
        var audienceRaw: String? = null
        var committeeIdRaw: String? = null
        var partRaw: String? = null

        call.receiveMultipart().forEachPart { part ->
            if (part is PartData.FormItem) {
                when (part.name) {
                    "title" -> title = part.value
                    "eventDateTime" -> eventDateTimeRaw = part.value
                    "location" -> location = part.value
                    "bodyText" -> bodyText = part.value
                    "audience" -> audienceRaw = part.value
                    "committeeId" -> committeeIdRaw = part.value
                    "part" -> partRaw = part.value
                    "recipientMemberId" ->
                        if (recipientMemberIdRaw.size < MAX_INVITATION_RECIPIENTS) {
                            recipientMemberIdRaw += part.value
                        } else {
                            // Stop growing the list once the cap is hit, but keep draining the
                            // multipart stream (forEachPart continues) -- consistent with
                            // DocumentRoutes' MAX_UPLOAD_BYTES guard, which also keeps consuming
                            // the stream past its cap rather than abandoning the request mid-read.
                            recipientCapExceeded = true
                        }
                }
            }
            part.release()
        }

        val audience =
            when (audienceRaw) {
                null, InvitationAudience.SELECTED.name -> InvitationAudience.SELECTED
                InvitationAudience.ALL_ACTIVE.name -> InvitationAudience.ALL_ACTIVE
                else -> {
                    call.respond(HttpStatusCode.BadRequest, "Unknown audience")
                    return@post
                }
            }
        if (audience == InvitationAudience.SELECTED && (committeeIdRaw != null || partRaw != null)) {
            call.respond(HttpStatusCode.BadRequest, "committeeId and part are only allowed with audience=ALL_ACTIVE")
            return@post
        }
        if (audience == InvitationAudience.ALL_ACTIVE && (recipientMemberIdRaw.isNotEmpty() || recipientCapExceeded)) {
            call.respond(HttpStatusCode.BadRequest, "audience=ALL_ACTIVE and recipientMemberId are mutually exclusive")
            return@post
        }
        if (recipientCapExceeded) {
            call.respond(
                HttpStatusCode.PayloadTooLarge,
                "At most $MAX_INVITATION_RECIPIENTS recipientMemberId parts are allowed per request",
            )
            return@post
        }
        if ((bodyText?.length ?: 0) > MAX_BODY_TEXT_LENGTH) {
            call.respond(HttpStatusCode.BadRequest, "bodyText exceeds max length of $MAX_BODY_TEXT_LENGTH characters")
            return@post
        }

        val missing =
            listOfNotNull(
                "title".takeIf { title.isNullOrBlank() },
                "eventDateTime".takeIf { eventDateTimeRaw.isNullOrBlank() },
                "location".takeIf { location.isNullOrBlank() },
                "bodyText".takeIf { bodyText.isNullOrBlank() },
            )
        if (missing.isNotEmpty()) {
            call.respond(HttpStatusCode.BadRequest, "Missing required field(s): ${missing.joinToString(", ")}")
            return@post
        }
        if (audience == InvitationAudience.SELECTED && recipientMemberIdRaw.isEmpty()) {
            call.respond(HttpStatusCode.BadRequest, "At least one recipientMemberId is required")
            return@post
        }
        val allActiveCommitteeId: Uuid?
        val allActivePart: Int?
        if (audience == InvitationAudience.ALL_ACTIVE) {
            allActiveCommitteeId = committeeIdRaw?.let { raw -> runCatching { Uuid.parse(raw) }.getOrNull() }
            allActivePart = partRaw?.toIntOrNull()?.takeIf { it >= 0 }
            if (allActiveCommitteeId == null || allActivePart == null) {
                call.respond(HttpStatusCode.BadRequest, "audience=ALL_ACTIVE requires a valid committeeId and a part >= 0")
                return@post
            }
        } else {
            allActiveCommitteeId = null
            allActivePart = null
        }
        val eventDateTime =
            runCatching { LocalDateTime.parse(eventDateTimeRaw!!) }.getOrElse {
                call.respond(HttpStatusCode.BadRequest, "Invalid eventDateTime (expected ISO-8601 local date-time)")
                return@post
            }

        try {
            if (allActiveCommitteeId != null && allActivePart != null) {
                val invitationPart = resolveAllActiveInvitationPart(committeeId = allActiveCommitteeId, part = allActivePart)
                val bytes =
                    transaction {
                        EinladungPdfGenerator.generate(
                            title = title!!,
                            eventDateTime = eventDateTime,
                            location = location!!,
                            bodyText = bodyText!!,
                            recipients = invitationPart.recipients,
                            organization = loadOrganizationSettingsDto(),
                            partNote = invitationPart.partNote(),
                        )
                    }
                call.respondPdf(
                    bytes = bytes,
                    fileName = "Einladung-Teil-${invitationPart.partIndex + 1}-von-${invitationPart.partCount}.pdf",
                )
            } else {
                val bytes =
                    generateEinladung(
                        title = title!!,
                        eventDateTime = eventDateTime,
                        location = location!!,
                        bodyText = bodyText!!,
                        recipientMemberIdRaw = recipientMemberIdRaw,
                    )
                call.respondPdf(bytes = bytes, fileName = "Einladung.pdf")
            }
        } catch (e: NotFoundException) {
            call.respond(HttpStatusCode.NotFound, e.message)
        } catch (e: BadRequestException) {
            call.respond(HttpStatusCode.BadRequest, e.message)
        } catch (e: ConflictException) {
            call.respond(HttpStatusCode.Conflict, e.message)
        }
    }
}

/**
 * One PDF produced by [generateBeitragsrechnung]/[generateSpendenbescheinigung], plus the
 * already-resolved recipient [MemberDto] -- V0.4.2's [network.lapis.cloud.server.rpc.PostalMailService]
 * reuses these two generators for postal dispatch and needs the recipient's address without a
 * duplicate DB lookup.
 */
internal data class GeneratedMailmergeDocument(
    val bytes: ByteArray,
    val fileName: String,
    val recipient: MemberDto,
)

internal fun generateBeitragsrechnung(
    contributionId: Uuid,
    storageRoot: File,
    uploadedBy: Uuid,
): GeneratedMailmergeDocument =
    transaction {
        val row =
            ContributionTable
                .innerJoin(MemberTable)
                .join(MembershipTierTable, JoinType.INNER, ContributionTable.membershipTierId, MembershipTierTable.id)
                .selectAll()
                .where { ContributionTable.id eq contributionId }
                .singleOrNull() ?: throw NotFoundException("Contribution $contributionId not found")

        // Welle V1.4.5.1 "Kontoauszugs-Import" -- lazily allocated on first invoice render (Plan
        // OF-5: no retroactive backfill, see V20__bank_statement_import.sql's own comment). Idempotent:
        // a re-rendered invoice for the same contribution always shows the SAME reference.
        val paymentReference = PaymentReferenceAllocator.ensureReference(contributionId)

        val contribution =
            ContributionDto(
                id = row[ContributionTable.id].toString(),
                memberId = row[ContributionTable.memberId].toString(),
                memberDisplayName = row[MemberTable.displayName],
                membershipTierId = row[ContributionTable.membershipTierId].toString(),
                membershipTierName = row[MembershipTierTable.name],
                periodStart = row[ContributionTable.periodStart],
                periodEnd = row[ContributionTable.periodEnd],
                amountDue = row[ContributionTable.amountDue],
                status = row[ContributionTable.status],
                paidAt = row[ContributionTable.paidAt],
                paidAmount = row[ContributionTable.paidAmount],
                note = row[ContributionTable.note],
                createdAt = row[ContributionTable.createdAt],
                dueDate = row[ContributionTable.dueDate],
                paymentMethod = row[ContributionTable.paymentMethod],
                paymentReference = paymentReference,
            )
        val member =
            loadMailmergeMember(row[ContributionTable.memberId])
                ?: throw NotFoundException("Member ${contribution.memberId} not found")
        requireCompleteAddress(member)
        val organization = loadOrganizationSettingsDto()

        val bytes = BeitragsrechnungPdfGenerator.generate(contribution = contribution, member = member, organization = organization)
        val fileName = "Beitragsrechnung-${contribution.periodStart}-${contribution.periodEnd}.pdf"
        archiveGeneratedPdf(
            storageRoot = storageRoot,
            folderName = "Beitragsrechnungen",
            fileName = fileName,
            title = "Beitragsrechnung ${member.displayName} ${contribution.periodStart} - ${contribution.periodEnd}",
            bytes = bytes,
            uploadedBy = uploadedBy,
            accessLevel = DocumentAccessLevel.ADMIN_ONLY,
        )
        GeneratedMailmergeDocument(bytes = bytes, fileName = fileName, recipient = member)
    }

internal fun generateSpendenbescheinigung(
    journalEntryId: Uuid,
    storageRoot: File,
    uploadedBy: Uuid,
): GeneratedMailmergeDocument =
    transaction {
        val entryRow =
            JournalEntryTable
                .selectAll()
                .where { JournalEntryTable.id eq journalEntryId }
                // V1.9.400: serialises with a reversal (which locks the same row) and with a parallel receipt of this entry.
                .forNonKeyUpdate()
                .singleOrNull() ?: throw NotFoundException("JournalEntry $journalEntryId not found")
        if (entryRow[JournalEntryTable.status] != JournalEntryStatus.POSTED) {
            throw ConflictException("JournalEntry $journalEntryId is not POSTED")
        }
        // V1.9.404: neither half of a reversal pair is a donation any more. AFTER the row lock above: a reversal locks the same row, so it
        // cannot slip in between this check and the registration below.
        if (ReversedPairs.excludedEntryIds(listOf(journalEntryId)).isNotEmpty()) throw ReversedDonationReceiptException()
        // V1.9.399: a reversal carries the donor of the original but is no donation (kept for entries without a link row).
        if (JournalEntryOriginResolver.resolve(journalEntryId) == JournalOrigin.REVERSAL) {
            throw ConflictException("JournalEntry $journalEntryId is a reversal")
        }
        val donorMemberId =
            entryRow[JournalEntryTable.donorMemberId]
                ?: throw ConflictException("JournalEntry $journalEntryId has no donor attribution (donorMemberId)")

        val donor = loadMailmergeMember(donorMemberId) ?: throw NotFoundException("Member $donorMemberId not found")
        requireCompleteAddress(donor)

        val organization = loadOrganizationSettingsDto()
        if (organization.taxExemptionAuthority == null || organization.taxExemptionDate == null) {
            throw ConflictException("OrganizationSettings tax-exemption fields (taxExemptionAuthority/taxExemptionDate) are not configured")
        }

        // Net by side, not a raw sum -- see DonationAmount (shared with the collective receipt).
        val donationAmount = DonationAmount.netIncome(journalEntryId)
        if (donationAmount <= BigDecimal.ZERO) {
            throw ConflictException("JournalEntry $journalEntryId has no posting against an INCOME LedgerAccount")
        }

        val journalEntry =
            JournalEntryDto(
                id = entryRow[JournalEntryTable.id].toString(),
                entryDate = entryRow[JournalEntryTable.entryDate],
                description = entryRow[JournalEntryTable.description],
                voucherReference = entryRow[JournalEntryTable.voucherReference],
                createdBy = entryRow[JournalEntryTable.createdBy].toString(),
                createdByDisplayName = memberDisplayNameOrEmpty(entryRow[JournalEntryTable.createdBy]),
                status = entryRow[JournalEntryTable.status],
                postedAt = entryRow[JournalEntryTable.postedAt],
                createdAt = entryRow[JournalEntryTable.createdAt],
                postings = emptyList(),
                donorMemberId = donorMemberId.toString(),
                donorMemberDisplayName = donor.displayName,
            )

        val bytes =
            SpendenbescheinigungPdfGenerator.generate(
                journalEntry = journalEntry,
                donationAmount = donationAmount,
                donor = donor,
                organization = organization,
            )
        val fileName = "Spendenbescheinigung-${sanitizeForFileName(donor.displayName)}-${entryRow[JournalEntryTable.entryDate]}.pdf"
        // V1.9.400: registered BEFORE archiving -- a donation that is part of a collective receipt is refused here and nothing is written.
        val registration =
            DonationReceiptRegister.registerSingleLocked(
                entryId = journalEntryId,
                issuedBy = uploadedBy,
                now = DbClock.nowLocalDateTime(),
            )
        archiveGeneratedPdf(
            storageRoot = storageRoot,
            folderName = "Spendenbescheinigungen",
            fileName = fileName,
            title = "Spendenbescheinigung ${donor.displayName} ${entryRow[JournalEntryTable.entryDate]}",
            bytes = bytes,
            uploadedBy = uploadedBy,
            accessLevel = DocumentAccessLevel.ADMIN_ONLY,
        )
        // The audit entry takes the chain lock and therefore comes last.
        if (registration == SingleRegistration.NEW) recordSingleReceiptAudit(journalEntryId = journalEntryId, actorMemberId = uploadedBy)
        GeneratedMailmergeDocument(bytes = bytes, fileName = fileName, recipient = donor)
    }

private fun recordSingleReceiptAudit(
    journalEntryId: Uuid,
    actorMemberId: Uuid,
) {
    AuditLogRecorder.record(
        actorMemberId = actorMemberId,
        actorRole = null,
        entityType = AuditEntityType.DONATION_RECEIPT,
        entityId = journalEntryId,
        action = AuditAction.CREATE,
        before = null,
        after =
            Json.encodeToString(
                DonationReceiptAuditSnapshot.serializer(),
                DonationReceiptAuditSnapshot(journalEntryId = journalEntryId.toString(), kind = DonationReceiptKind.SINGLE.name),
            ),
    )
}

/**
 * V1.9.101 -- one slice of the "invite all active members" PDF. [partCount] is derived from the SAME N the
 * client shows ([generalAssemblyCondition]); [totalRecipients] is the number of letters actually produced
 * (anonymized records are excluded from letters but still count toward N, see the V1.9.101 documentation).
 */
internal data class InvitationPart(
    val recipients: List<MemberDto>,
    val partIndex: Int,
    val partCount: Int,
    val totalRecipients: Int,
    val asOf: LocalDateTime,
) {
    /** German cover-sheet text (server PDFs are fixed German, like "Termin:" and "Der Vorstand"). */
    fun partNote(): String =
        "Teil ${partIndex + 1} von $partCount \u00b7 Stand " +
            "%04d-%02d-%02d %02d:%02d".format(asOf.year, asOf.month.number, asOf.day, asOf.hour, asOf.minute) +
            " \u00b7 insgesamt $totalRecipients Empf\u00e4nger"
}

/**
 * Throws [NotFoundException] for an unknown committee, [BadRequestException] unless its audience is DERIVED: the General Assembly or (V1.9.112)
 * a rule-based committee -- both have no seat rows, so "all members of the committee" is a computed set. Returns the committee row.
 */
internal fun requireDerivedAudienceCommittee(committeeId: Uuid): ResultRow {
    val row =
        CommitteeTable
            .selectAll()
            .where { CommitteeTable.id eq committeeId }
            .singleOrNull()
            ?: throw NotFoundException("Committee $committeeId not found")
    if (row[CommitteeTable.type] != CommitteeType.GENERAL_ASSEMBLY && !isRuleCommittee(row)) {
        throw BadRequestException("Committee $committeeId has no derived membership")
    }
    return row
}

/** Letters are never produced for anonymized records; N itself stays [generalAssemblyCondition] only. */
private fun invitationRecipientCondition() = generalAssemblyCondition() and MemberTable.anonymizedAt.isNull()

/**
 * V1.9.112 -- the audience of a rule-based committee, sorted by id string (stable slices). It is the very set [eligibleMemberIds] yields, so
 * it already excludes anonymised and deceased members; the General Assembly keeps its own SQL path.
 */
private fun ruleAudienceIds(committeeRow: ResultRow): List<Uuid> =
    eligibleMemberIds(committeeRow = committeeRow, scheduledDate = OrganizationTimeZone.today()).sortedBy { it.toString() }

/**
 * V1.9.101 -- resolves part [part] (0-based) of the "all active members" invitation, in ONE transaction and with
 * ONE query for the recipients (no N+1 over [loadMailmergeMember]). Sorted by id so the slices are stable.
 * [BadRequestException] when [part] is beyond the part count; [ConflictException] when the slice has no recipients.
 * V1.9.112: also serves a rule-based committee (its rule is evaluated once, the slice is cut in Kotlin and loaded with ONE `inList` query
 * of at most [MAX_INVITATION_RECIPIENTS] ids); the General Assembly path is unchanged.
 */
internal fun resolveAllActiveInvitationPart(
    committeeId: Uuid,
    part: Int,
): InvitationPart =
    transaction {
        val committeeRow = requireDerivedAudienceCommittee(committeeId)
        val ruleIds = if (isRuleCommittee(committeeRow)) ruleAudienceIds(committeeRow) else null
        val total = ruleIds?.size?.toLong() ?: MemberTable.selectAll().where { generalAssemblyCondition() }.count()
        val partCount = maxOf(1L, (total + MAX_INVITATION_RECIPIENTS - 1) / MAX_INVITATION_RECIPIENTS).toInt()
        if (part < 0 || part >= partCount) {
            throw BadRequestException("part must be between 0 and ${partCount - 1}")
        }
        val recipients =
            if (ruleIds != null) {
                val slice = ruleIds.drop(part * MAX_INVITATION_RECIPIENTS).take(MAX_INVITATION_RECIPIENTS)
                if (slice.isEmpty()) {
                    emptyList()
                } else {
                    (MemberTable leftJoin AccountTable)
                        .selectAll()
                        .where { MemberTable.id inList slice }
                        .map { it.toMailmergeMemberDto() }
                        .sortedBy { it.id }
                }
            } else {
                (MemberTable leftJoin AccountTable)
                    .selectAll()
                    .where { invitationRecipientCondition() }
                    .orderBy(MemberTable.id to SortOrder.ASC)
                    .limit(MAX_INVITATION_RECIPIENTS)
                    .offset(part.toLong() * MAX_INVITATION_RECIPIENTS)
                    .map { it.toMailmergeMemberDto() }
            }
        if (recipients.isEmpty()) {
            throw ConflictException("No invitation recipients in part ${part + 1}")
        }
        val totalRecipients =
            ruleIds?.size
                ?: MemberTable
                    .selectAll()
                    .where { invitationRecipientCondition() }
                    .count()
                    .toInt()
        InvitationPart(
            recipients = recipients,
            partIndex = part,
            partCount = partCount,
            totalRecipients = totalRecipients,
            asOf = OrganizationTimeZone.wallNow(),
        )
    }

/**
 * V1.9.101 -- recipient ids for the POSTAL invitation to all active members. The cap is checked on a single
 * COUNT, BEFORE any id is loaded, so an oversized assembly costs nothing (no PDF, no provider call, no log).
 * V1.9.112: a rule-based committee evaluates its rule once (a bounded id set) and applies the same cap.
 */
internal fun resolveAllActivePostalRecipientIds(
    committeeId: Uuid,
    maxRecipients: Int,
): List<String> =
    transaction {
        val committeeRow = requireDerivedAudienceCommittee(committeeId)
        val ruleIds = if (isRuleCommittee(committeeRow)) ruleAudienceIds(committeeRow) else null
        val count = ruleIds?.size?.toLong() ?: MemberTable.selectAll().where { invitationRecipientCondition() }.count()
        if (count > maxRecipients) {
            throw BadRequestException(
                "Postal dispatch to all active members is limited to $maxRecipients recipients, the audience " +
                    "currently has $count -- download the PDF instead",
            )
        }
        ruleIds?.map { it.toString() }
            ?: MemberTable
                .select(MemberTable.id)
                .where { invitationRecipientCondition() }
                .orderBy(MemberTable.id to SortOrder.ASC)
                .map { it[MemberTable.id].toString() }
    }

private fun generateEinladung(
    title: String,
    eventDateTime: LocalDateTime,
    location: String,
    bodyText: String,
    recipientMemberIdRaw: List<String>,
): ByteArray =
    transaction {
        val recipients =
            recipientMemberIdRaw.map { raw ->
                val id = runCatching { Uuid.parse(raw) }.getOrElse { throw NotFoundException("Invalid recipientMemberId: $raw") }
                loadMailmergeMember(id) ?: throw NotFoundException("Member $id not found")
            }
        val organization = loadOrganizationSettingsDto()
        EinladungPdfGenerator.generate(
            title = title,
            eventDateTime = eventDateTime,
            location = location,
            bodyText = bodyText,
            recipients = recipients,
            organization = organization,
        )
    }

/**
 * Welle V1.4.3.6 "Externe Rechnungsstellung" -- renders the invoice PDF for an ALREADY-issued
 * event invoice (`EventRegistrationTable.openItemId != null`, set by
 * [network.lapis.cloud.server.rpc.EventService.issueEventInvoice]). This function never creates
 * an open item itself -- it is a pure read/render path, re-callable any number of times (a
 * treasurer re-downloading the same invoice later gets byte-identical content every time, since
 * every field it renders is a frozen snapshot already committed by `issueEventInvoice`).
 */
internal fun generateEventInvoice(registrationId: Uuid): ByteArray =
    transaction {
        val registration =
            EventRegistrationTable
                .selectAll()
                .where { EventRegistrationTable.id eq registrationId }
                .singleOrNull() ?: throw NotFoundException("Event registration $registrationId not found")
        val openItemId =
            registration[EventRegistrationTable.openItemId]
                ?: throw ConflictException("Event registration $registrationId has no invoice/open item yet")
        val openItem =
            OpenItemTable.selectAll().where { OpenItemTable.id eq openItemId }.singleOrNull()
                ?: throw NotFoundException("OpenItem $openItemId not found")
        val event =
            EventTable.selectAll().where { EventTable.id eq registration[EventRegistrationTable.eventId] }.singleOrNull()
                ?: throw NotFoundException("Event ${registration[EventRegistrationTable.eventId]} not found")

        val memberId = registration[EventRegistrationTable.memberId]
        val recipientName =
            (memberId?.let { EventStore.memberDisplayNameOrNull(it) } ?: registration[EventRegistrationTable.guestName])
                ?: "Unbekannt"

        val organization = loadOrganizationSettingsDto()
        EventInvoicePdfGenerator.generate(
            recipientName = recipientName,
            billingStreet = registration[EventRegistrationTable.billingStreet],
            billingPostalCode = registration[EventRegistrationTable.billingPostalCode],
            billingCity = registration[EventRegistrationTable.billingCity],
            billingCountry = registration[EventRegistrationTable.billingCountry],
            eventTitle = event[EventTable.title],
            amount = openItem[OpenItemTable.amount],
            dueDate = openItem[OpenItemTable.dueDate],
            reference = openItem[OpenItemTable.reference] ?: "EVENT-$registrationId",
            organization = organization,
        )
    }

/** Left-joins [AccountTable] (a member may have no account row at all) -- `role` defaults to `MEMBER` when absent; irrelevant to PDF content either way. */
internal fun loadMailmergeMember(memberId: Uuid): MemberDto? =
    (MemberTable leftJoin AccountTable)
        .selectAll()
        .where { MemberTable.id eq memberId }
        .singleOrNull()
        ?.toMailmergeMemberDto()

private fun ResultRow.toMailmergeMemberDto(): MemberDto =
    MemberDto(
        id = this[MemberTable.id].toString(),
        displayName = this[MemberTable.displayName],
        title = this[MemberTable.title],
        email = this[MemberTable.email],
        status = this[MemberTable.status],
        joinedAt = this[MemberTable.joinedAt],
        role = AccountRights.effectiveRoleOrNull(this) ?: AccountRole.MEMBER,
        street = this[MemberTable.street],
        postalCode = this[MemberTable.postalCode],
        city = this[MemberTable.city],
        // Welle V1.9.121: the EFFECTIVE country (German name of the chosen code, else the legacy text) -- this is what feeds the letter
        // address block, requireCompleteAddress, the dunning poller and the postal-mail dispatch.
        country = MemberCountryStore.effectiveCountry(code = this[MemberTable.countryCode], legacy = this[MemberTable.country]),
    )

/**
 * Member-controlled data (here: [MemberDto.displayName], which has no length/character-set
 * validation anywhere in the codebase) must never be interpolated verbatim into a generated
 * file name that in turn feeds a `Content-Disposition` header -- Ktor rejects raw CR/LF outright
 * (an uncaught exception -> 500 for that one donor), and other characters (quotes, backslashes,
 * path separators) are not reliably escaped by `ContentDisposition`'s own `quoteIfNeeded` logic,
 * which can produce a malformed/misparsed header. Strips control characters and filename-unsafe
 * characters and caps the length, mirroring how [registerDocumentRoutes] treats client-supplied
 * file names as pure metadata rather than trusting them verbatim.
 */
private fun sanitizeForFileName(raw: String): String {
    val cleaned =
        raw
            .filter { ch -> ch.code >= 0x20 && ch.code != 0x7F && ch !in FILENAME_UNSAFE_CHARS }
            .trim()
            .take(FILENAME_MAX_LENGTH)
    return cleaned.ifBlank { "Empfaenger" }
}

private val FILENAME_UNSAFE_CHARS = charArrayOf('"', '\\', '/', ':', '*', '?', '<', '>', '|')
private const val FILENAME_MAX_LENGTH = 100

/** See [registerMailmergeRoutes] KDoc "Completeness guards". */
internal fun requireCompleteAddress(member: MemberDto) {
    if (member.street == null || member.postalCode == null || member.city == null || member.country == null) {
        throw ConflictException("Member ${member.id} has no complete postal address on file")
    }
}

// Delegates to the single shared mapper (network.lapis.cloud.server.rpc.toOrganizationSettingsDto)
// -- see that function's KDoc for why the field-by-field mapping is not duplicated here anymore.
// internal (not private): network.lapis.cloud.server.rpc.PostalMailService (V0.4.2) reuses this
// too, to avoid a third field-by-field mapping.
internal fun loadOrganizationSettingsDto(): OrganizationSettingsDto =
    OrganizationSettingsTable
        .selectAll()
        .where { OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }
        .singleOrNull()
        ?.toOrganizationSettingsDto()
        ?: throw NotFoundException("OrganizationSettings row not found -- baseline seed missing?")

private fun memberDisplayNameOrEmpty(memberId: Uuid): String =
    MemberTable
        .selectAll()
        .where { MemberTable.id eq memberId }
        .singleOrNull()
        ?.get(MemberTable.displayName)
        .orEmpty()

/** V1.9.400: fixed German like the server PDFs; no value from the request is interpolated. */
private fun alreadyCollectivelyCertifiedHtml(): String =
    "<!doctype html><html lang=\"de\"><head><meta charset=\"utf-8\"><title>Spendenbescheinigung</title></head>" +
        "<body><p>Diese Spende ist bereits in einer Sammelbest\u00e4tigung bescheinigt.</p></body></html>"

/** V1.9.404: fixed German like [alreadyCollectivelyCertifiedHtml]; no value from the request is interpolated. */
private fun reversedDonationReceiptHtml(): String =
    "<!doctype html><html lang=\"de\"><head><meta charset=\"utf-8\"><title>Spendenbescheinigung</title></head>" +
        "<body><p>F\u00fcr eine stornierte Spende wird keine Spendenbescheinigung ausgestellt.</p></body></html>"

private suspend fun ApplicationCall.respondPdf(
    bytes: ByteArray,
    fileName: String,
) {
    response.header(
        HttpHeaders.ContentDisposition,
        ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, fileName).toString(),
    )
    respondBytes(bytes, contentType = ContentType.Application.Pdf)
}
