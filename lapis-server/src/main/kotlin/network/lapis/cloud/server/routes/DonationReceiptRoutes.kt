package network.lapis.cloud.server.routes

import io.ktor.http.ContentDisposition
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import network.lapis.cloud.server.accounting.audit.CashAuditQueries
import network.lapis.cloud.server.accounting.audit.requireActiveCashAuditGrant
import network.lapis.cloud.server.accounting.receipts.CollectiveReceiptDocuments
import network.lapis.cloud.server.accounting.receipts.CollectiveReceiptTable
import network.lapis.cloud.server.csv.SpreadsheetCsv
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.security.resolveCurrentMember
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.CashAuditJournalEntryDto
import network.lapis.cloud.shared.domain.CollectiveReceiptState
import network.lapis.cloud.shared.rpc.CashAuditGrantUnavailableException
import network.lapis.cloud.shared.rpc.NotFoundException
import network.lapis.cloud.shared.rpc.UnauthenticatedException
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.io.File
import kotlin.uuid.Uuid

private val RECEIPT_READ_ROLES = setOf(AccountRole.TREASURER, AccountRole.BOARD, AccountRole.ADMIN)

/** V1.9.400 -- the archived collective receipt PDF and the journal CSV of the cash audit. Both are read-only GETs with a session cookie. */
fun Route.registerDonationReceiptRoutes(
    storageRoot: File,
    exportRateLimiter: FederationInboxRateLimiter,
) {
    get("/api/donation-receipts/collective/{id}.pdf") {
        val receiptId = call.parameters["id"]?.let { runCatching { Uuid.parse(it) }.getOrNull() }
        val current =
            try {
                resolveCurrentMember(call)
            } catch (_: UnauthenticatedException) {
                call.respond(HttpStatusCode.Unauthorized)
                return@get
            }
        // Unknown, unissued and foreign ids answer alike.
        val found =
            receiptId?.let { id ->
                transaction {
                    val row = CollectiveReceiptTable.selectAll().where { CollectiveReceiptTable.id eq id }.singleOrNull()
                    if (row == null || row[CollectiveReceiptTable.state] != CollectiveReceiptState.ISSUED.name) {
                        null
                    } else if (row[CollectiveReceiptTable.donorMemberId] != current.memberId && current.role !in RECEIPT_READ_ROLES) {
                        null
                    } else {
                        CollectiveReceiptDocuments.readPdf(storageRoot = storageRoot, row = row)?.let {
                            row[CollectiveReceiptTable.calendarYear] to it
                        }
                    }
                }
            }
        if (found == null) {
            call.respond(HttpStatusCode.NotFound)
            return@get
        }
        val (year, bytes) = found
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.response.header(
            HttpHeaders.ContentDisposition,
            ContentDisposition.Attachment
                .withParameter(ContentDisposition.Parameters.FileName, "Sammelbestaetigung-$year.pdf")
                .toString(),
        )
        call.respondBytes(bytes, contentType = ContentType.Application.Pdf)
    }

    get("/api/cash-audit/{grantId}/journal.csv") {
        val grantId = call.parameters["grantId"]?.let { runCatching { Uuid.parse(it) }.getOrNull() }
        if (grantId == null) {
            call.respond(HttpStatusCode.NotFound)
            return@get
        }
        val export =
            try {
                val current = resolveCurrentMember(call)
                // The export loads a whole fiscal year into memory, so it is throttled before the transaction.
                if (!exportRateLimiter.checkAndRecord("member:${current.memberId}")) {
                    call.respond(HttpStatusCode.TooManyRequests, "Zu viele Anfragen -- bitte spaeter erneut versuchen.")
                    return@get
                }
                transaction {
                    val scope = current.requireActiveCashAuditGrant(grantId)
                    scope.fiscalYear to CashAuditQueries.allEntries(scope)
                }
            } catch (_: UnauthenticatedException) {
                call.respond(HttpStatusCode.Unauthorized)
                return@get
            } catch (_: NotFoundException) {
                call.respond(HttpStatusCode.NotFound)
                return@get
            } catch (_: CashAuditGrantUnavailableException) {
                call.respond(HttpStatusCode.Forbidden)
                return@get
            }
        val (year, entries) = export
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.response.header(
            HttpHeaders.ContentDisposition,
            ContentDisposition.Attachment
                .withParameter(ContentDisposition.Parameters.FileName, "Journal-$year.csv")
                .toString(),
        )
        call.respondBytes(
            SpreadsheetCsv.UTF8_BOM + cashAuditCsv(entries).toByteArray(Charsets.UTF_8),
            contentType = ContentType.Text.CSV.withCharset(Charsets.UTF_8),
        )
    }
}

private fun cashAuditCsv(entries: List<CashAuditJournalEntryDto>): String =
    buildString {
        appendCsvLine(listOf("Datum", "Beleg", "Buchungstext", "Konto", "Kontoname", "Soll", "Haben", "Sphaere", "Kostenstelle", "Storno"))
        entries.forEach { entry ->
            entry.postings.forEach { posting ->
                appendCsvLine(
                    listOf(
                        entry.entryDate.toString(),
                        entry.voucherReference.orEmpty(),
                        entry.description,
                        posting.accountNumber,
                        posting.accountName,
                        if (posting.side.name == "DEBIT") posting.amount.toPlainString() else "",
                        if (posting.side.name == "CREDIT") posting.amount.toPlainString() else "",
                        posting.sphere?.name.orEmpty(),
                        posting.costCenterName.orEmpty(),
                        when {
                            entry.reversedByEntryId != null -> "storniert"
                            entry.reversalOfEntryId != null -> "Storno"
                            else -> ""
                        },
                    ),
                )
            }
        }
    }

private fun StringBuilder.appendCsvLine(values: List<String>) {
    append(values.joinToString(";") { SpreadsheetCsv.field(value = it) })
    append("\r\n")
}
