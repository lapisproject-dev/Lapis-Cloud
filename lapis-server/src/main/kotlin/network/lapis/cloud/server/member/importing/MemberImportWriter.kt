package network.lapis.cloud.server.member.importing

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.toLocalDateTime
import network.lapis.cloud.server.bootstrap.PreparedMember
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.member.LegacyCountryDictionary
import network.lapis.cloud.server.member.MemberCountryStore
import network.lapis.cloud.server.member.MemberStatusHistory
import network.lapis.cloud.server.member.MemberStatusHistorySource
import network.lapis.cloud.shared.domain.MemberStatus
import org.jetbrains.exposed.v1.jdbc.insert
import kotlin.uuid.Uuid

/**
 * The one insert block of a member import, shared by the PdV CLI and the web importer. Call it inside an open transaction.
 *
 * It writes the member row, the nationalities and the IMPORT status history. It never touches accounts, passwords, mail, push, webhooks or
 * member numbers: an imported person has no account and therefore no role.
 */
internal fun insertImportedMember(
    prepared: PreparedMember,
    chapterId: Uuid?,
    importZone: TimeZone,
    now: LocalDateTime,
): Uuid {
    val importedMemberId = Uuid.random()
    // Welle V1.9.121: an unambiguous country / nationality text becomes a code (row) and the text is not stored;
    // anything doubtful stays as the legacy text for a human (or the board's reconciliation) to settle.
    val countryResolution = LegacyCountryDictionary.resolveCountry(prepared.country)
    val countryCodeValue = (countryResolution as? LegacyCountryDictionary.Resolution.Recognised)?.codes?.single()
    val nationalityResolution = LegacyCountryDictionary.resolveNationality(prepared.nationality)
    val nationalityCodeValues = (nationalityResolution as? LegacyCountryDictionary.Resolution.Recognised)?.codes.orEmpty()
    MemberTable.insert {
        it[id] = importedMemberId
        it[displayName] = prepared.displayName
        it[title] = prepared.title
        it[email] = prepared.email
        it[status] = prepared.status
        it[joinedAt] = prepared.joinedAt
        it[membershipTierId] = null
        it[street] = prepared.street
        it[postalCode] = prepared.postalCode
        it[city] = prepared.city
        it[country] = if (countryCodeValue == null) prepared.country else null
        it[countryCode] = countryCodeValue
        it[dateOfBirth] = prepared.dateOfBirth
        it[nationality] = if (nationalityCodeValues.isEmpty()) prepared.nationality else null
        it[externalReference] = prepared.externalReference
        it[regionalChapterId] = chapterId
        // A friend record carries the date it became one, like the other writers of FRIEND.
        if (prepared.status == MemberStatus.FRIEND) it[friendSince] = prepared.joinedAt
    }
    if (nationalityCodeValues.isNotEmpty()) {
        MemberCountryStore.replaceNationalities(memberId = importedMemberId, codes = nationalityCodeValues)
    }
    // Welle V1.9.59 -- the status history starts with the member row: IMPORT, effective from the start of the join day in
    // the organization zone (capped at now), so the member counts from the day they joined.
    MemberStatusHistory.recordLocked(
        memberId = importedMemberId,
        newStatus = prepared.status,
        now = now,
        source = MemberStatusHistorySource.IMPORT,
        effectiveFrom = prepared.joinedAt.atStartOfDayIn(importZone).toLocalDateTime(TimeZone.UTC),
    )
    return importedMemberId
}
