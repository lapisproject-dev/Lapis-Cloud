package network.lapis.cloud.server.governance.series

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.datetime.LocalDate
import network.lapis.cloud.server.db.generated.AccountTable
import network.lapis.cloud.server.db.generated.CommitteeMembershipTable
import network.lapis.cloud.server.db.generated.CommitteeTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.security.AccountRights
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.COMMITTEE_LEADERSHIP_ROLES
import network.lapis.cloud.shared.domain.CommitteeMembershipMode
import network.lapis.cloud.shared.domain.CommitteeType
import network.lapis.cloud.shared.domain.MemberStatus
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger {}

/**
 * V1.9.372 -- who gets the "invitation is due" reminder. Cascade: (1) the leadership of the Sitzung when ACTIVE and with an address; (2) else the
 * active leadership seats of the committee today; (3) else -- and always for a rule-based committee and the general assembly, which have no
 * offices -- the accounts with the effective role BOARD (falling back to ADMIN, logged, when there is none). Addresses are deduplicated and capped.
 * Deliberately NOT `eligibleMemberIds` (that is the electorate, not the people who may act). Runs inside the caller's transaction.
 */
internal object MeetingInvitationReminderRecipients {
    const val MAX_RECIPIENTS = 50

    fun resolve(
        committeeId: Uuid,
        chairMemberId: Uuid?,
        today: LocalDate,
    ): List<String> {
        val committee = CommitteeTable.selectAll().where { CommitteeTable.id eq committeeId }.singleOrNull() ?: return emptyList()
        val hasOffices =
            committee[CommitteeTable.membershipMode] == CommitteeMembershipMode.MANUAL &&
                committee[CommitteeTable.type] != CommitteeType.GENERAL_ASSEMBLY
        var emails: List<String> = emptyList()
        if (hasOffices) {
            if (chairMemberId != null) emails = activeEmails { MemberTable.id eq chairMemberId }
            if (emails.isEmpty()) {
                val seated =
                    CommitteeMembershipTable
                        .select(CommitteeMembershipTable.memberId)
                        .where {
                            (CommitteeMembershipTable.committeeId eq committeeId) and
                                (CommitteeMembershipTable.role inList COMMITTEE_LEADERSHIP_ROLES.toList()) and
                                (CommitteeMembershipTable.since lessEq today) and
                                (CommitteeMembershipTable.until.isNull() or (CommitteeMembershipTable.until greaterEq today))
                        }.map { it[CommitteeMembershipTable.memberId] }
                if (seated.isNotEmpty()) emails = activeEmails { MemberTable.id inList seated }
            }
        }
        if (emails.isEmpty()) emails = accountEmails(setOf(AccountRole.BOARD))
        if (emails.isEmpty()) {
            logger.info { "meeting invitation reminder: no BOARD account, falling back to ADMIN (committee $committeeId)" }
            emails = accountEmails(setOf(AccountRole.ADMIN))
        }
        return emails.distinctBy { it.lowercase() }.take(MAX_RECIPIENTS)
    }

    private fun activeEmails(where: () -> Op<Boolean>): List<String> =
        MemberTable
            .select(MemberTable.id, MemberTable.email)
            .where { where() and (MemberTable.status eq MemberStatus.ACTIVE) }
            .sortedBy { it[MemberTable.id] }
            .map { it[MemberTable.email].trim() }
            .filter { it.isNotEmpty() && '@' in it }

    private fun accountEmails(roles: Set<AccountRole>): List<String> =
        (AccountTable innerJoin MemberTable)
            .select(MemberTable.id, MemberTable.email)
            .where { AccountRights.effectiveRoleIn(roles) and (MemberTable.status eq MemberStatus.ACTIVE) }
            .sortedBy { it[MemberTable.id] }
            .map { it[MemberTable.email].trim() }
            .filter { it.isNotEmpty() && '@' in it }
}
