package network.lapis.cloud.server.backup

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import network.lapis.cloud.server.agreementtexts.AgreementTextHash
import network.lapis.cloud.server.agreementtexts.AgreementTextStore
import network.lapis.cloud.server.audit.AuditLogRecorder
import network.lapis.cloud.server.db.generated.AccountTable
import network.lapis.cloud.server.db.generated.AgreementTextDraftTable
import network.lapis.cloud.server.db.generated.AgreementTextVersionTable
import network.lapis.cloud.server.db.generated.BackupOperationLogTable
import network.lapis.cloud.server.db.generated.CostCenterTable
import network.lapis.cloud.server.db.generated.DocumentFolderTable
import network.lapis.cloud.server.db.generated.DocumentTable
import network.lapis.cloud.server.db.generated.DocumentVersionTable
import network.lapis.cloud.server.db.generated.DonationTable
import network.lapis.cloud.server.db.generated.EncounterSpaceTable
import network.lapis.cloud.server.db.generated.EventCaptureAcknowledgmentTable
import network.lapis.cloud.server.db.generated.EventTable
import network.lapis.cloud.server.db.generated.JournalEntryTable
import network.lapis.cloud.server.db.generated.LedgerAccountTable
import network.lapis.cloud.server.db.generated.LtrLedgerEntryTable
import network.lapis.cloud.server.db.generated.MemberNationalityTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.MembershipTierTable
import network.lapis.cloud.server.db.generated.OrganizationSettingsTable
import network.lapis.cloud.server.db.generated.PaymentTransactionTable
import network.lapis.cloud.server.db.generated.PostingTable
import network.lapis.cloud.server.db.generated.PriceOracleConfigTable
import network.lapis.cloud.server.db.generated.PriceOracleConversionTable
import network.lapis.cloud.server.db.generated.PriceOracleReferenceRateTable
import network.lapis.cloud.server.db.generated.PriceOracleSnapshotSourceTable
import network.lapis.cloud.server.db.generated.PriceOracleSnapshotTable
import network.lapis.cloud.server.db.generated.PulpitRecordingDocumentTable
import network.lapis.cloud.server.rpc.ORGANIZATION_SETTINGS_ID
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.testdb.legacyAccountRole
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.AgreementTextKind
import network.lapis.cloud.shared.domain.AgreementTextRules
import network.lapis.cloud.shared.domain.AnchorAsset
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.BackupOperationStatus
import network.lapis.cloud.shared.domain.BackupOperationType
import network.lapis.cloud.shared.domain.BillingInterval
import network.lapis.cloud.shared.domain.ConferenceBroadcastView
import network.lapis.cloud.shared.domain.ConversionRateBasis
import network.lapis.cloud.shared.domain.DocumentAccessLevel
import network.lapis.cloud.shared.domain.EventOnlineKind
import network.lapis.cloud.shared.domain.EventStatus
import network.lapis.cloud.shared.domain.EventVisibility
import network.lapis.cloud.shared.domain.GemeinnuetzigkeitSphere
import network.lapis.cloud.shared.domain.JournalEntryStatus
import network.lapis.cloud.shared.domain.LedgerAccountType
import network.lapis.cloud.shared.domain.LtrLedgerEntryType
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.PaymentIntent
import network.lapis.cloud.shared.domain.PaymentProvider
import network.lapis.cloud.shared.domain.PaymentTransactionStatus
import network.lapis.cloud.shared.domain.PostingSide
import network.lapis.cloud.shared.domain.PriceStatus
import network.lapis.cloud.shared.domain.ReferenceDateFallback
import network.lapis.cloud.shared.domain.ReferenceDateSource
import network.lapis.cloud.shared.domain.ReferenceRateBasis
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.io.File
import java.math.BigDecimal
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.uuid.Uuid

/**
 * The core round-trip proof: export a representative, multi-domain, multi-column-type dataset from
 * a freshly migrated "source" instance, restore it into a second, independently fresh "target"
 * instance, and assert every table's rows -- not just the ones this test happens to seed -- are
 * identical between source and target. Also proves the two documented escape hatches:
 * [organization_settings]/[audit_log_chain_state]'s Flyway-seeded singleton rows are correctly
 * upserted (overwritten, not duplicated), and re-running the identical restore a second time with
 * `allowNonEmptyTarget = true` is idempotent.
 */
class OrganizationBackupRoundTripTest :
    FunSpec({
        test("export from a seeded source instance and restore into a fresh target instance round-trips every table") {
            val sourceDb = TestDatabaseFactory.freshMigratedH2Database("backup-roundtrip-source-${Uuid.random()}")
            val targetDb = TestDatabaseFactory.freshMigratedH2Database("backup-roundtrip-target-${Uuid.random()}")
            val sourceStorageRoot = Files.createTempDirectory("roundtrip-source-storage").toFile()
            val targetStorageRoot = Files.createTempDirectory("roundtrip-target-storage").toFile()

            val adminId = Uuid.random()
            val oraclePaymentId = Uuid.random()
            val oracleDonationId = Uuid.random()
            val oracleDonation2Id = Uuid.random()
            val anonymousDonationId = Uuid.random()
            val applicantId = Uuid.random()
            val memberTierId = Uuid.random()
            val documentId = Uuid.random()
            val versionId = Uuid.random()
            val captureEventId = Uuid.random()
            val blobBytes = "hello secession, this is a document blob".toByteArray(Charsets.UTF_8)
            val storageKey = "$documentId/$versionId.bin"
            val agreementVersionId = Uuid.random()
            val pulpitSpaceId = Uuid.random()
            val agreementLabel = "2027-01-01.v1"
            val agreementBody =
                ("Vertragstext mit Umlauten: \u00e4\u00f6\u00fc\u00df \u20ac. ")
                    .repeat(
                        2_000,
                    ).take(AgreementTextRules.MAX_CHARS)

            transaction(sourceDb) {
                MembershipTierTable.insert {
                    it[id] = memberTierId
                    it[nameKey] = memberTierId.toString()
                    it[name] = "Roundtrip-Testbeitrag"
                    it[description] = "Nur fuer OrganizationBackupRoundTripTest."
                    it[contributionAmount] = BigDecimal("12.34")
                    it[billingInterval] = BillingInterval.MONTHLY
                    it[active] = true
                }
                MemberTable.insert {
                    it[id] = adminId
                    it[displayName] = "Roundtrip Admin"
                    it[email] = "roundtrip-admin@example.org"
                    it[status] = MemberStatus.ACTIVE
                    it[joinedAt] = LocalDate(2027, 1, 1)
                    it[membershipTierId] = memberTierId
                }
                AccountTable.insert {
                    it[id] = Uuid.random()
                    it[memberId] = adminId
                    it[passwordHash] = "a-fake-bcrypt-hash-for-round-trip-verification-only"
                    it.legacyAccountRole(role = AccountRole.ADMIN)
                }
                // V1.9.141: an applicant (status APPLICATION) with the optional country and two nationalities from the
                // registration form -- the generic comparison below covers member.country_code and member_nationality.
                MemberTable.insert {
                    it[id] = applicantId
                    it[displayName] = "Roundtrip Applicant"
                    it[email] = "roundtrip-applicant@example.org"
                    it[status] = MemberStatus.APPLICATION
                    it[joinedAt] = LocalDate(2027, 1, 2)
                    it[countryCode] = "PL"
                }
                listOf("DE", "PL").forEach { code ->
                    MemberNationalityTable.insert {
                        it[memberId] = applicantId
                        it[countryCode] = code
                    }
                }

                val folderId = Uuid.random()
                DocumentFolderTable.insert {
                    it[id] = folderId
                    it[name] = "Roundtrip-Ordner"
                    it[parentFolderId] = null
                }
                DocumentTable.insert {
                    it[id] = documentId
                    it[DocumentTable.folderId] = folderId
                    it[title] = "Roundtrip-Dokument"
                    it[currentVersionId] = null
                    it[createdBy] = adminId
                    it[createdAt] = LocalDateTime(2027, 1, 2, 9, 0)
                    it[accessLevel] = DocumentAccessLevel.ADMIN_ONLY
                    it[isDeleted] = false
                }
                val targetFile = sourceStorageRoot.resolve(storageKey)
                targetFile.parentFile.mkdirs()
                targetFile.writeBytes(blobBytes)
                DocumentVersionTable.insert {
                    it[id] = versionId
                    it[DocumentVersionTable.documentId] = documentId
                    it[versionNumber] = 1
                    it[fileName] = "roundtrip.txt"
                    it[mimeType] = "text/plain"
                    it[fileSizeBytes] = blobBytes.size.toLong()
                    it[DocumentVersionTable.storageKey] = storageKey
                    it[checksumSha256] = MessageDigest.getInstance("SHA-256").digest(blobBytes).toHexLower()
                    it[uploadedBy] = adminId
                    it[uploadedAt] = LocalDateTime(2027, 1, 2, 9, 5)
                    it[changeNote] = "Erste Version"
                }
                DocumentTable.update({ DocumentTable.id eq documentId }) { it[currentVersionId] = versionId }

                val ledgerAccountId = Uuid.random()
                LedgerAccountTable.insert {
                    it[id] = ledgerAccountId
                    it[accountNumber] = "40999"
                    it[name] = "Roundtrip-Konto"
                    it[accountClass] = 4
                    it[type] = LedgerAccountType.INCOME
                    it[active] = true
                    it[reserveType] = null
                    it[isCashRegister] = false
                }
                val costCenterId = Uuid.random()
                CostCenterTable.insert {
                    it[id] = costCenterId
                    it[code] = "RT-1"
                    it[name] = "Roundtrip-Kostenstelle"
                    it[description] = null
                    it[active] = true
                }
                val journalEntryId = Uuid.random()
                JournalEntryTable.insert {
                    it[id] = journalEntryId
                    it[entryDate] = LocalDate(2027, 1, 3)
                    it[description] = "Roundtrip-Buchung"
                    it[voucherReference] = "RT-BELEG-1"
                    it[createdBy] = adminId
                    it[status] = JournalEntryStatus.POSTED
                    it[postedAt] = LocalDateTime(2027, 1, 3, 10, 0)
                    it[createdAt] = LocalDateTime(2027, 1, 3, 10, 0)
                    it[donorMemberId] = null
                    it[donorCategory] = null
                    it[externalDonorId] = null
                }
                PostingTable.insert {
                    it[id] = Uuid.random()
                    it[side] = PostingSide.CREDIT
                    it[amount] = BigDecimal("99.99")
                    it[sphere] = GemeinnuetzigkeitSphere.IDEELLER_BEREICH
                    it[PostingTable.journalEntryId] = journalEntryId
                    it[PostingTable.ledgerAccountId] = ledgerAccountId
                    it[PostingTable.costCenterId] = costCenterId
                }

                LtrLedgerEntryTable.insert {
                    it[id] = Uuid.random()
                    it[LtrLedgerEntryTable.memberId] = adminId
                    it[entryType] = LtrLedgerEntryType.MINT
                    it[amountLtr] = BigDecimal("1000.50")
                    it[referenceType] = null
                    it[referenceId] = null
                    it[note] = "Roundtrip-Testdaten"
                    it[createdBy] = null
                    it[createdAt] = LocalDateTime(2027, 1, 4, 8, 0)
                }

                // Mutates the Flyway-seeded organization_settings singleton row away from its
                // default -- proves restore's upsert path overwrites the seed row rather than
                // either duplicating it or leaving the target's default in place.
                OrganizationSettingsTable.update({ OrganizationSettingsTable.id eq Uuid.parse("00000000-0000-0000-0000-0000000000f2") }) {
                    it[name] = "Roundtrip-Verein e.V."
                    it[city] = "Braunschweig"
                    it[isPoliticalParty] = true
                }

                // V1.9.134 "Vertragstexte": one published version with umlauts at the maximum length and one draft of the other kind --
                // both tables are exported automatically (they are not in EXCLUDED_TABLES) and must come back bit-identical.
                AgreementTextVersionTable.insert {
                    it[id] = agreementVersionId
                    it[kind] = AgreementTextKind.MEMBERSHIP.name
                    it[sequenceNo] = 1
                    it[versionLabel] = agreementLabel
                    it[validFrom] = LocalDate(2027, 1, 1)
                    it[body] = agreementBody
                    it[sha256] = AgreementTextHash.of(versionLabel = agreementLabel, body = agreementBody)
                    it[charCount] = agreementBody.length
                    it[authorMemberId] = adminId
                    it[publishedAt] = LocalDateTime(2027, 1, 1, 12, 0)
                }
                AgreementTextDraftTable.insert {
                    it[kind] = AgreementTextKind.FRIEND.name
                    it[id] = Uuid.random()
                    it[versionLabel] = "friend-entwurf.v1"
                    it[validFrom] = LocalDate(2027, 1, 2)
                    it[body] = "Entwurf der Freund-Bedingungen \u00e4\u00f6\u00fc\u00df"
                    it[sha256] = "d".repeat(64)
                    it[charCount] = 40
                    it[updatedBy] = adminId
                    it[updatedAt] = LocalDateTime(2027, 1, 2, 12, 0)
                }

                // V1.9.143 "Kanzel-Aufzeichnung": a room and the marker row of a stored pulpit recording (the document above stands in for the recording).
                // The marker table is exported automatically and must come back bit-identical -- with no column that names a person.
                EncounterSpaceTable.insert {
                    it[id] = pulpitSpaceId
                    it[title] = "Roundtrip-Gottesdienst"
                    it[description] = ""
                    it[themeKey] = "CHURCH"
                    it[mode] = "SERVICE"
                    // V1.9.152: a NON-default template (FOYER with the assembly profile), so a restore that dropped the column would show.
                    it[profile] = "ASSEMBLY"
                    it[roomLayout] = "FOYER"
                    it[guestPolicy] = "MEMBERS_ONLY"
                    it[pulpitRecordingAllowed] = true
                    // V1.9.166: the map switch (assembly profile) must survive a restore as well.
                    it[mapEnabled] = true
                    it[createdAt] = LocalDateTime(2027, 1, 3, 8, 0)
                    it[createdByMemberId] = adminId
                }
                PulpitRecordingDocumentTable.insert {
                    it[PulpitRecordingDocumentTable.documentId] = documentId
                    it[PulpitRecordingDocumentTable.spaceId] = pulpitSpaceId
                    it[recordedAt] = LocalDateTime(2027, 1, 3, 10, 30)
                }

                // V1.9.156 "Aufzeichnung in Veranstaltungsraeumen": an event released for recording, the instance switch ON, and the two nameless proofs
                // (a member and a person without an account). The tables are exported automatically and must come back bit-identical.
                EventTable.insert {
                    it[id] = captureEventId
                    it[slug] = "roundtrip-capture"
                    it[title] = "Roundtrip-Veranstaltung"
                    it[description] = "x"
                    it[locationText] = "Saal"
                    it[onlineKind] = EventOnlineKind.LAPIS_CONFERENCE
                    it[startsAt] = LocalDateTime(2027, 2, 1, 18, 0)
                    it[endsAt] = LocalDateTime(2027, 2, 1, 20, 0)
                    it[feeAmount] = BigDecimal.ZERO
                    it[feeCurrency] = "EUR"
                    it[status] = EventStatus.PUBLISHED
                    it[visibility] = EventVisibility.PUBLIC
                    it[createdAt] = LocalDateTime(2027, 1, 3, 9, 0)
                    it[createdBy] = adminId
                    it[captureAllowed] = true
                }
                OrganizationSettingsTable.update({ OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }) {
                    it[eventCaptureEnabled] = true
                    it[eventCaptureNoticeVersion] = "1"
                    it[conferenceBroadcastViewDefault] = ConferenceBroadcastView.SPEAKER // V1.9.262
                }
                EventCaptureAcknowledgmentTable.insert {
                    it[id] = Uuid.random()
                    it[eventId] = captureEventId
                    it[memberId] = applicantId
                    it[guestKey] = null
                    it[consentVersion] = "2027-01-03.rec.v1"
                    it[consentSha256] = "e".repeat(64)
                    it[acknowledgedOn] = LocalDate(2027, 2, 1)
                }
                EventCaptureAcknowledgmentTable.insert {
                    it[id] = Uuid.random()
                    it[eventId] = captureEventId
                    it[memberId] = null
                    it[guestKey] = "9".repeat(64)
                    it[consentVersion] = "2027-01-03.rec.v1"
                    it[consentSha256] = "e".repeat(64)
                    it[acknowledgedOn] = LocalDate(2027, 2, 1)
                }

                // V1.9.324 "Goldpreis zum Stichtag": the switch on the config row, a snapshot with raw source values, a manual reference rate and
                // one conversion of each basis. All four tables are exported automatically (the schema is read from information_schema) and must come
                // back bit-identical, foreign keys (source -> snapshot, conversion -> snapshot / rate, rate -> member) restored in dependency order.
                val oracleSnapshotId = Uuid.random()
                val oracleRateId = Uuid.random()
                PriceOracleConfigTable.update({ PriceOracleConfigTable.id eq Uuid.parse("00000000-0000-0000-0000-0000000000f5") }) {
                    it[conversionRateBasis] = ConversionRateBasis.REFERENCE_DATE
                }
                PriceOracleSnapshotTable.insert {
                    it[id] = oracleSnapshotId
                    it[anchorAsset] = AnchorAsset.GOLD_XAU
                    it[donationCurrency] = "EUR"
                    it[medianPrice] = BigDecimal("2012.345678901234567891")
                    it[priceStatus] = PriceStatus.LIVE
                    it[sourceCount] = 2
                    it[sourcesUsed] = "goldapi,metalpriceapi"
                    it[priceTimestamp] = LocalDateTime(2027, 1, 4, 15, 0)
                    it[capturedAt] = LocalDateTime(2027, 1, 4, 15, 0)
                }
                listOf("goldapi" to true, "metalpriceapi" to true, "alphavantage" to false).forEachIndexed { i, (source, included) ->
                    PriceOracleSnapshotSourceTable.insert {
                        it[id] = Uuid.random()
                        it[snapshotId] = oracleSnapshotId
                        it[sourceId] = source
                        it[rawPrice] = BigDecimal("2012.345678").add(BigDecimal(i))
                        it[observedAt] = LocalDateTime(2027, 1, 4, 14, 59, 30)
                        it[PriceOracleSnapshotSourceTable.included] = included
                    }
                }
                PriceOracleReferenceRateTable.insert {
                    it[id] = oracleRateId
                    it[anchorAsset] = AnchorAsset.GOLD_XAU
                    it[donationCurrency] = "EUR"
                    it[effectiveDate] = LocalDate(2027, 1, 5)
                    it[price] = BigDecimal("2020.5")
                    it[evidenceText] = "Roundtrip: Kurs laut Bankbeleg vom 5. Januar"
                    it[confirmedBy] = adminId
                    it[confirmedAt] = LocalDateTime(2027, 1, 6, 9, 0)
                    it[referenceSnapshotMedian] = BigDecimal("2012.345678901234567891")
                    it[deviationAcknowledged] = true
                }
                PaymentTransactionTable.insert {
                    it[id] = oraclePaymentId
                    it[provider] = PaymentProvider.MANUAL
                    it[providerEventId] = "evt-$oraclePaymentId"
                    it[providerPaymentId] = "pay-$oraclePaymentId"
                    it[status] = PaymentTransactionStatus.CAPTURED
                    it[amount] = BigDecimal("10.00")
                    it[currency] = "EUR"
                    it[feeAmount] = null
                    it[intent] = PaymentIntent.DONATION
                    it[contributionId] = null
                    it[PaymentTransactionTable.memberId] = adminId
                    it[payerReference] = null
                    it[receivedAt] = LocalDateTime(2027, 1, 4, 0, 0)
                    it[rawPayloadDigest] = "0".repeat(64)
                }
                // V1.9.328: the donation entity -- one donation for the bank-booked conversion, one for a conversion with a manual date and its reason.
                val oraclePayment2Id = Uuid.random()
                PaymentTransactionTable.insert {
                    it[id] = oraclePayment2Id
                    it[provider] = PaymentProvider.MANUAL
                    it[providerEventId] = "evt-$oraclePayment2Id"
                    it[providerPaymentId] = "pay-$oraclePayment2Id"
                    it[status] = PaymentTransactionStatus.CAPTURED
                    it[amount] = BigDecimal("10.00")
                    it[currency] = "EUR"
                    it[feeAmount] = null
                    it[intent] = PaymentIntent.DONATION
                    it[contributionId] = null
                    it[PaymentTransactionTable.memberId] = adminId
                    it[payerReference] = null
                    it[receivedAt] = LocalDateTime(2027, 1, 4, 0, 0)
                    it[rawPayloadDigest] = "0".repeat(64)
                }
                listOf(oracleDonationId to oraclePaymentId, oracleDonation2Id to oraclePayment2Id).forEach { (donation, payment) ->
                    DonationTable.insert {
                        it[id] = donation
                        it[paymentTransactionId] = payment
                        it[DonationTable.memberId] = adminId
                        it[amount] = BigDecimal("10.00")
                        it[currency] = "EUR"
                        it[bookingDate] = LocalDate(2027, 1, 4)
                        it[createdAt] = LocalDateTime(2027, 1, 6, 9, 0)
                        it[createdBy] = adminId
                    }
                }
                // V1.9.329: an anonymous PayPal donation without a member and without a booking day (NULL columns survive a backup + restore).
                val anonymousPaymentId = Uuid.random()
                PaymentTransactionTable.insert {
                    it[id] = anonymousPaymentId
                    it[provider] = PaymentProvider.PAYPAL
                    it[providerEventId] = "evt-$anonymousPaymentId"
                    it[providerPaymentId] = "pay-$anonymousPaymentId"
                    it[status] = PaymentTransactionStatus.CAPTURED
                    it[amount] = BigDecimal("7.00")
                    it[currency] = "EUR"
                    it[feeAmount] = null
                    it[intent] = PaymentIntent.DONATION
                    it[contributionId] = null
                    it[PaymentTransactionTable.memberId] = null
                    it[payerReference] = null
                    it[receivedAt] = LocalDateTime(2027, 1, 5, 0, 0)
                    it[rawPayloadDigest] = "0".repeat(64)
                }
                DonationTable.insert {
                    it[id] = anonymousDonationId
                    it[paymentTransactionId] = anonymousPaymentId
                    it[DonationTable.memberId] = null
                    it[amount] = BigDecimal("7.00")
                    it[currency] = "EUR"
                    it[bookingDate] = null
                    it[createdAt] = LocalDateTime(2027, 1, 6, 9, 0)
                    it[createdBy] = null
                }
                // basis, donation (null = legacy row without one), reason
                listOf(
                    Triple(ReferenceRateBasis.SNAPSHOT, oracleDonationId, null as String?),
                    Triple(ReferenceRateBasis.MANUAL, null as Uuid?, null as String?),
                    Triple(ReferenceRateBasis.SNAPSHOT, oracleDonation2Id, "Roundtrip: Spende am Vortag zugesagt" as String?),
                ).forEach { (basis, donation, reason) ->
                    PriceOracleConversionTable.insert {
                        it[id] = Uuid.random()
                        it[memberId] = adminId
                        it[donationAmount] = BigDecimal("10.00")
                        it[donationCurrency] = "EUR"
                        it[anchorAsset] = AnchorAsset.GOLD_XAU
                        it[anchorPrice] = BigDecimal("2012.345678")
                        it[anchorUnitsPerLtr] = BigDecimal("0.0001")
                        it[ltrMinted] = BigDecimal("49.69")
                        it[priceStatus] = if (basis == ReferenceRateBasis.SNAPSHOT) PriceStatus.LIVE else PriceStatus.DEFERRED
                        it[sourceCount] = if (basis == ReferenceRateBasis.SNAPSHOT) 2 else 0
                        it[sourcesUsed] = if (basis == ReferenceRateBasis.SNAPSHOT) "goldapi,metalpriceapi" else "manual"
                        it[priceTimestamp] = LocalDateTime(2027, 1, 4, 15, 0)
                        it[ltrLedgerEntryId] = Uuid.random()
                        it[createdById] = adminId
                        it[createdAt] = LocalDateTime(2027, 1, 6, 9, 30)
                        it[rateBasis] = basis
                        it[referenceDate] = LocalDate(2027, 1, 4)
                        it[effectiveDate] = LocalDate(2027, 1, 4)
                        it[fallbackReason] = ReferenceDateFallback.NONE
                        it[snapshotId] = if (basis == ReferenceRateBasis.SNAPSHOT) oracleSnapshotId else null
                        it[referenceRateId] = if (basis == ReferenceRateBasis.MANUAL) oracleRateId else null
                        it[quorumRequired] = 2
                        // V173: the SNAPSHOT conversion is tied to a bank payment (the restore must load payment_transaction first), the other is manual.
                        it[paymentTransactionId] =
                            when (donation) {
                                oracleDonationId -> oraclePaymentId
                                oracleDonation2Id -> oraclePayment2Id
                                else -> null
                            }
                        it[PriceOracleConversionTable.donationId] = donation
                        it[referenceDateOverrideReason] = reason
                        it[referenceDateSource] =
                            if (donation == oracleDonationId) ReferenceDateSource.BANK_BOOKING else ReferenceDateSource.MANUAL
                    }
                }

                AuditLogRecorder.record(
                    actorMemberId = adminId,
                    actorRole = AccountRole.ADMIN,
                    entityType = AuditEntityType.JOURNAL_ENTRY,
                    entityId = journalEntryId,
                    action = AuditAction.POST,
                    before = null,
                    after = """{"roundtrip":true}""",
                    occurredAt = LocalDateTime(2027, 1, 3, 10, 0),
                )
            }

            val bundleFile = File.createTempFile("roundtrip-bundle-", ".zip")
            try {
                bundleFile.outputStream().use { out ->
                    OrganizationExportService(
                        contentKeys = network.lapis.cloud.server.backup.TestBackupKeys.keys,
                        database = sourceDb,
                        documentStorageRoot = sourceStorageRoot,
                    ).streamExport(
                        actor = CurrentMember(memberId = adminId, role = AccountRole.ADMIN, status = MemberStatus.ACTIVE),
                        sink = out,
                    )
                }

                val restoreResult =
                    OrganizationRestoreService(
                        contentKeys = network.lapis.cloud.server.backup.TestBackupKeys.keys,
                        database = targetDb,
                        documentStorageRoot = targetStorageRoot,
                    ).restore(
                        actor = CurrentMember(memberId = adminId, role = AccountRole.ADMIN, status = MemberStatus.ACTIVE),
                        bundleFile = bundleFile,
                        allowNonEmptyTarget = false,
                    )

                val liveTables = transaction(sourceDb) { OrganizationSchemaCatalog.exportableTables(this) }
                restoreResult.tablesRestored.map { it.tableName }.toSet() shouldBe liveTables.map { it.tableName }.toSet()
                restoreResult.warnings shouldBe emptyList()

                // Every table's row multiset matches exactly, table by table, including tables
                // this test never explicitly seeded (must be empty on both sides).
                // backup_operation_log is deliberately excluded from this generic comparison: it is
                // the one table that legitimately diverges between source and target by design (the
                // target additionally holds a fresh RESTORE row this very operation just wrote) --
                // checked with its own precise assertions below instead.
                liveTables.filter { it.tableName != "backup_operation_log" }.forEach { table ->
                    val sourceRows = dumpTableAsJsonLines(database = sourceDb, table = table)
                    val targetRows = dumpTableAsJsonLines(database = targetDb, table = table)
                    withClueLocal(clue = table.tableName) {
                        targetRows shouldBe sourceRows
                    }
                }

                // V1.9.134: the published agreement text came back with its exact text, and the stored hash still proves it.
                // V1.9.141: the applicant's country and nationalities survived export and import, explicitly (not only via the generic comparison).
                transaction(targetDb) {
                    MemberTable.selectAll().where { MemberTable.id eq applicantId }.single()[MemberTable.countryCode] shouldBe "PL"
                    MemberNationalityTable
                        .selectAll()
                        .where { MemberNationalityTable.memberId eq applicantId }
                        .map { it[MemberNationalityTable.countryCode] }
                        .sorted() shouldBe listOf("DE", "PL")
                }
                val restoredAgreement = transaction(targetDb) { AgreementTextStore.currentVersion(AgreementTextKind.MEMBERSHIP) }
                restoredAgreement?.body shouldBe agreementBody
                restoredAgreement?.versionLabel shouldBe agreementLabel
                restoredAgreement?.sha256 shouldBe AgreementTextHash.of(versionLabel = agreementLabel, body = agreementBody)
                transaction(targetDb) { AgreementTextStore.findDraft(AgreementTextKind.FRIEND) }?.versionLabel shouldBe "friend-entwurf.v1"

                // V1.9.143: the marker of the pulpit recording and the room option came back.
                transaction(targetDb) {
                    PulpitRecordingDocumentTable.selectAll().single().let {
                        it[PulpitRecordingDocumentTable.spaceId] shouldBe pulpitSpaceId
                        it[PulpitRecordingDocumentTable.recordedAt] shouldBe LocalDateTime(2027, 1, 3, 10, 30)
                    }
                    val restoredSpace =
                        EncounterSpaceTable
                            .selectAll()
                            .where {
                                EncounterSpaceTable.id eq pulpitSpaceId
                            }.single()
                    restoredSpace[EncounterSpaceTable.pulpitRecordingAllowed] shouldBe true
                    // V1.9.152: the room template came back (not silently reset to the default).
                    restoredSpace[EncounterSpaceTable.roomLayout] shouldBe "FOYER"
                    restoredSpace[EncounterSpaceTable.mapEnabled] shouldBe true
                    restoredSpace[EncounterSpaceTable.profile] shouldBe "ASSEMBLY"
                }

                // V1.9.156: the release, the switch and both proofs came back (the generic comparison above covers the bytes; this names the meaning).
                transaction(targetDb) {
                    EventTable.selectAll().where { EventTable.id eq captureEventId }.single()[EventTable.captureAllowed] shouldBe true
                    OrganizationSettingsTable.selectAll().single().let {
                        it[OrganizationSettingsTable.eventCaptureEnabled] shouldBe true
                        it[OrganizationSettingsTable.eventCaptureNoticeVersion] shouldBe "1"
                        it[OrganizationSettingsTable.conferenceBroadcastViewDefault] shouldBe ConferenceBroadcastView.SPEAKER
                    }
                    val proofs = EventCaptureAcknowledgmentTable.selectAll().toList()
                    proofs.size shouldBe 2
                    proofs.count { it[EventCaptureAcknowledgmentTable.memberId] == applicantId } shouldBe 1
                    proofs.count { it[EventCaptureAcknowledgmentTable.guestKey] == "9".repeat(64) } shouldBe 1
                    proofs.all { it[EventCaptureAcknowledgmentTable.acknowledgedOn] == LocalDate(2027, 2, 1) } shouldBe true
                }

                // V1.9.328: the donation rows came back (the generic comparison covers the bytes), they load before the conversions that refer to them, the
                // reason survived, and the once-only locks work after the restore: a second conversion of an already used donation is refused by the database.
                val restoreOrder = OrganizationSchemaCatalog.restoreOrder(liveTables).map { it.tableName }
                (restoreOrder.indexOf("donation") < restoreOrder.indexOf("price_oracle_conversion")) shouldBe true
                (restoreOrder.indexOf("payment_transaction") < restoreOrder.indexOf("donation")) shouldBe true
                transaction(targetDb) {
                    DonationTable.selectAll().count() shouldBe 3L
                    val anonymousRow = DonationTable.selectAll().where { DonationTable.id eq anonymousDonationId }.single()
                    anonymousRow[DonationTable.memberId] shouldBe null
                    anonymousRow[DonationTable.bookingDate] shouldBe null
                    PriceOracleConversionTable
                        .selectAll()
                        .where { PriceOracleConversionTable.donationId eq oracleDonation2Id }
                        .single()[PriceOracleConversionTable.referenceDateOverrideReason] shouldBe "Roundtrip: Spende am Vortag zugesagt"
                }
                val reuse =
                    runCatching {
                        transaction(targetDb) {
                            PriceOracleConversionTable.update({ PriceOracleConversionTable.donationId eq oracleDonation2Id }) {
                                it[PriceOracleConversionTable.donationId] = oracleDonationId
                                it[paymentTransactionId] = oraclePaymentId
                            }
                        }
                    }
                (reuse.isFailure) shouldBe true

                // The blob file itself round-tripped byte-for-byte.
                val restoredBlob = targetStorageRoot.resolve(storageKey)
                (restoredBlob.exists()) shouldBe true
                restoredBlob.readBytes() shouldBe blobBytes

                // Exactly one SUCCEEDED EXPORT row in source. It was written AFTER the table-by-
                // table streaming already read backup_operation_log (see OrganizationExportService
                // KDoc's manifest-ordering note) -- by construction, an export's own logging row
                // can never appear inside its own bundle. So the bundle's backup_operation_log data
                // is empty, and the target -- fresh before this restore -- ends up with exactly one
                // row: this restore's own freshly written SUCCEEDED RESTORE row.
                val sourceOps = transaction(sourceDb) { BackupOperationLogTable.selectAll().toList() }
                sourceOps.size shouldBe 1
                sourceOps.single()[BackupOperationLogTable.operationType] shouldBe BackupOperationType.EXPORT
                sourceOps.single()[BackupOperationLogTable.status] shouldBe BackupOperationStatus.SUCCEEDED

                val targetOps = transaction(targetDb) { BackupOperationLogTable.selectAll().toList() }
                targetOps.size shouldBe 1
                val targetRestoreRows = targetOps.filter { it[BackupOperationLogTable.operationType] == BackupOperationType.RESTORE }
                targetRestoreRows.size shouldBe 1
                targetRestoreRows.single()[BackupOperationLogTable.status] shouldBe BackupOperationStatus.SUCCEEDED
                targetRestoreRows.single()[BackupOperationLogTable.tableCount] shouldBe liveTables.size
                targetRestoreRows.single()[BackupOperationLogTable.blobCount] shouldBe 1

                // Idempotency: re-running the identical restore against the now-populated target
                // requires allowNonEmptyTarget=true, succeeds, and does not duplicate rows.
                val secondRestore =
                    OrganizationRestoreService(
                        contentKeys = network.lapis.cloud.server.backup.TestBackupKeys.keys,
                        database = targetDb,
                        documentStorageRoot = targetStorageRoot,
                    ).restore(
                        actor = CurrentMember(memberId = adminId, role = AccountRole.ADMIN, status = MemberStatus.ACTIVE),
                        bundleFile = bundleFile,
                        allowNonEmptyTarget = true,
                    )
                secondRestore.tablesRestored.map { it.tableName }.toSet() shouldBe liveTables.map { it.tableName }.toSet()

                liveTables.forEach { table ->
                    if (table.tableName != "backup_operation_log") {
                        val sourceRows = dumpTableAsJsonLines(database = sourceDb, table = table)
                        val targetRows = dumpTableAsJsonLines(database = targetDb, table = table)
                        withClueLocal(clue = "second restore, ${table.tableName}") {
                            targetRows shouldBe sourceRows
                        }
                    }
                }
                // backup_operation_log itself is the one table that legitimately keeps growing: the
                // static bundleFile's backup_operation_log data is still empty (captured once, at
                // the original export time), so re-restoring it is a no-op for that table's data --
                // only this second run's own freshly appended RESTORE row adds a row, taking the
                // total from 1 (first restore's own row) to 2, never duplicated beyond that.
                val targetOpsAfterSecond = transaction(targetDb) { BackupOperationLogTable.selectAll().count() }
                targetOpsAfterSecond shouldBe 2L
            } finally {
                bundleFile.delete()
            }
        }

        test(
            "restoring without allowNonEmptyTarget into a target that already holds the source's EXACT data fails without allowNonEmptyTarget=true",
        ) {
            // Regression guard for the NonEmptyTargetException pre-flight check itself -- see
            // OrganizationBackupNonEmptyTargetGuardTest for the full dedicated coverage.
            val sourceDb = TestDatabaseFactory.freshMigratedH2Database("backup-roundtrip-guard-source-${Uuid.random()}")
            val storageRoot = Files.createTempDirectory("roundtrip-guard-storage").toFile()
            val adminId = Uuid.random()
            transaction(sourceDb) {
                MemberTable.insert {
                    it[id] = adminId
                    it[displayName] = "Guard Admin"
                    it[email] = "guard-admin@example.org"
                    it[status] = MemberStatus.ACTIVE
                    it[joinedAt] = LocalDate(2027, 1, 1)
                    it[membershipTierId] = null
                }
                AccountTable.insert {
                    it[id] = Uuid.random()
                    it[memberId] = adminId
                    it.legacyAccountRole(role = AccountRole.ADMIN)
                }
            }
            val bundleFile = File.createTempFile("roundtrip-guard-bundle-", ".zip")
            try {
                bundleFile.outputStream().use { out ->
                    OrganizationExportService(
                        contentKeys = network.lapis.cloud.server.backup.TestBackupKeys.keys,
                        database = sourceDb,
                        documentStorageRoot = storageRoot,
                    ).streamExport(
                        actor = CurrentMember(memberId = adminId, role = AccountRole.ADMIN, status = MemberStatus.ACTIVE),
                        sink = out,
                    )
                }
                // Restoring the bundle into the SAME source database it came from is, by definition,
                // a non-empty target -- must be rejected without allowNonEmptyTarget=true.
                try {
                    OrganizationRestoreService(
                        contentKeys = network.lapis.cloud.server.backup.TestBackupKeys.keys,
                        database = sourceDb,
                        documentStorageRoot = storageRoot,
                    ).restore(
                        actor = CurrentMember(memberId = adminId, role = AccountRole.ADMIN, status = MemberStatus.ACTIVE),
                        bundleFile = bundleFile,
                    )
                    throw AssertionError("Expected NonEmptyTargetException")
                } catch (e: NonEmptyTargetException) {
                    (e.message?.contains("member") == true) shouldBe true
                }
            } finally {
                bundleFile.delete()
            }
        }
    })

/** Dumps every row of [table] from [database] as a sorted list of stable JSON strings -- order-independent, value-exact row comparison. */
private fun dumpTableAsJsonLines(
    database: Database,
    table: OrganizationSchemaCatalog.TableMetadata,
): List<String> =
    transaction(database) {
        val connection = rawConnection()
        val columns = table.columns.joinToString(", ") { "\"${it.name}\"" }
        val orderBy = table.primaryKeyColumns.joinToString(", ") { "\"$it\"" }
        val rows = mutableListOf<String>()
        connection.prepareStatement("SELECT $columns FROM \"${table.tableName}\" ORDER BY $orderBy").use { ps ->
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    val json = JdbcRowCodec.rowToJson(rs = rs, columns = table.columns)
                    rows += Json.encodeToString(JsonObject.serializer(), json)
                }
            }
        }
        rows
    }

/** Small local stand-in for Kotest's `withClue`, mirrors `PostalMailSchemaDriftTest`'s own. */
private inline fun <T> withClueLocal(
    clue: String,
    block: () -> T,
): T =
    try {
        block()
    } catch (e: AssertionError) {
        throw AssertionError("$clue: ${e.message}", e)
    }
