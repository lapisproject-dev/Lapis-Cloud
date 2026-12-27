package network.lapis.cloud.server.rpc

import network.lapis.cloud.server.db.containsLikePattern
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.security.AccountRights
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.security.MemberVisibility
import network.lapis.cloud.server.security.isPrivileged
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.CountryCodes
import network.lapis.cloud.shared.domain.MemberAdminQuery
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.rpc.BadRequestException
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.like
import org.jetbrains.exposed.v1.core.lowerCase
import org.jetbrains.exposed.v1.core.or
import kotlin.uuid.Uuid

/** The syntax-checked filter part of a [MemberAdminQuery], before the caller's visibility is known. */
internal class ParsedMemberAdminQuery(
    val searchTerm: String?,
    val statuses: Set<MemberStatus>,
    val chapterId: Uuid?,
    val unassignedOnly: Boolean,
    val country: String?,
    val memberId: Uuid?,
    val foundingOnly: Boolean,
)

/**
 * The one filter of the member administration list AND of its CSV export (V1.9.401): the export can never show a row the list would not.
 */
internal class MemberAdminFilter(
    private val query: ParsedMemberAdminQuery,
    /** Non-null for a regional chapter officer: hard-fixed to that chapter's ACTIVE, non-anonymized members. */
    val chapterScopeId: Uuid?,
) {
    fun predicate(
        current: CurrentMember,
        includeStatusFilter: Boolean,
    ): Op<Boolean> {
        val searchTerm = query.searchTerm
        if (chapterScopeId != null) {
            // Chapter-scoped officer: hard-fixed to their own chapter's ACTIVE,
            // non-anonymized members. regionalChapterId/unassignedOnly are ignored (see
            // interface KDoc), statuses is intersected with {ACTIVE} (an empty intersection
            // yields Op.FALSE, i.e. a correctly-empty page with correct zero counters,
            // rather than silently falling back to "no status filter at all").
            var predicate: Op<Boolean> =
                (MemberTable.regionalChapterId eq chapterScopeId) and
                    (MemberTable.status eq MemberStatus.ACTIVE) and
                    (MemberTable.anonymizedAt.isNull())
            if (searchTerm != null) {
                // Deliberately NOT externalReference here -- see
                // `RegionalChapterVisibility` KDoc / Befund 7 (a match/no-match on that
                // field would leak which PdV-CSV-Import person-number belongs to whom).
                val pattern = containsLikePattern(searchTerm)
                predicate =
                    predicate and
                    ((MemberTable.displayName.lowerCase() like pattern) or (MemberTable.email.lowerCase() like pattern))
            }
            if (includeStatusFilter && query.statuses.isNotEmpty() && MemberStatus.ACTIVE !in query.statuses) {
                predicate = Op.FALSE
            }
            if (query.memberId != null) predicate = predicate and (MemberTable.id eq query.memberId)
            if (query.foundingOnly) predicate = predicate and (MemberTable.foundingMember eq true)
            return predicate
        }

        var predicate: Op<Boolean> = Op.TRUE
        if (searchTerm != null) {
            val pattern = containsLikePattern(searchTerm)
            predicate =
                predicate and
                (
                    (MemberTable.displayName.lowerCase() like pattern) or
                        (MemberTable.email.lowerCase() like pattern) or
                        (MemberTable.externalReference.lowerCase() like pattern)
                )
        }
        if (includeStatusFilter && query.statuses.isNotEmpty()) {
            predicate = predicate and (MemberTable.status inList query.statuses)
        }
        if (query.chapterId != null) predicate = predicate and (MemberTable.regionalChapterId eq query.chapterId)
        if (query.unassignedOnly) predicate = predicate and (MemberTable.regionalChapterId.isNull())
        if (query.country != null) {
            predicate = predicate and (MemberTable.countryCode eq query.country)
            // A BOARD caller must not find an ADMIN account by its country (the column is masked for it, so a hit would
            // be a value oracle): ADMIN accounts are excluded from the match whenever the filter is active. The same
            // predicate feeds the status chips, so the chip numbers stay consistent with the list.
            if (current.role != AccountRole.ADMIN) {
                predicate = predicate and AccountRights.notAdminOrNoAccountPredicate()
            }
        }
        if (query.memberId != null) predicate = predicate and (MemberTable.id eq query.memberId)
        if (query.foundingOnly) predicate = predicate and (MemberTable.foundingMember eq true)
        return predicate
    }
}

/** Syntax checks only, value-free errors, no database access. */
internal fun parseMemberAdminQuery(query: MemberAdminQuery): ParsedMemberAdminQuery {
    val searchTerm =
        query.search
            ?.take(MemberAdminQuery.MAX_SEARCH_LENGTH)
            ?.trim()
            ?.lowercase()
            ?.takeIf { it.isNotBlank() }

    // Both chapter filters only make sense for `All` visibility, but are validated regardless of the caller's eventual visibility, so a
    // chapter-scoped officer who passes both gets the SAME BadRequestException a BOARD caller would.
    if (query.regionalChapterId != null && query.unassignedOnly) {
        throw BadRequestException("regionalChapterId and unassignedOnly are mutually exclusive")
    }
    val chapterId =
        query.regionalChapterId?.let {
            runCatching { Uuid.parse(it) }.getOrElse { throw BadRequestException("regionalChapterId is not a valid id") }
        }

    // The `?member=` deep link (e.g. from the LupaBB comparison): one member, same visibility and peer projection as the list.
    val memberId =
        query.memberId?.let {
            runCatching { Uuid.parse(it) }.getOrElse { throw BadRequestException("memberId is not a valid id") }
        }

    // V1.9.141 -- the country filter: syntax check here; BOARD/ADMIN only, checked in [toFilter] after the visibility gate.
    val country =
        query.countryCode?.let {
            val code = CountryCodes.normalizeCode(it)
            if (code == null || CountryCodes.validateCountry(code) != null) throw BadRequestException("invalid country selection")
            code
        }

    return ParsedMemberAdminQuery(
        searchTerm = searchTerm,
        statuses = query.statuses,
        chapterId = chapterId,
        unassignedOnly = query.unassignedOnly,
        country = country,
        memberId = memberId,
        foundingOnly = query.foundingMemberOnly,
    )
}

/**
 * Applies the visibility. [visibility] must not be `None` (the caller refuses that first). The country filter is BOARD/ADMIN only: anyone
 * else with roster access gets a BadRequestException -- no silent ignoring, that would be an existence/value oracle.
 */
internal fun ParsedMemberAdminQuery.toFilter(
    current: CurrentMember,
    visibility: MemberVisibility,
): MemberAdminFilter {
    check(visibility !is MemberVisibility.None) { "no filter without roster visibility" }
    if (country != null && !current.isPrivileged) throw BadRequestException("country filter is not available")
    return MemberAdminFilter(query = this, chapterScopeId = (visibility as? MemberVisibility.Chapter)?.chapterId)
}
