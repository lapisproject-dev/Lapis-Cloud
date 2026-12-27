package network.lapis.cloud.server.governance.proxy

import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.containsLikePattern
import network.lapis.cloud.server.db.forNonKeyUpdate
import network.lapis.cloud.server.db.generated.AttendanceTable
import network.lapis.cloud.server.db.generated.CommitteeTable
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.ResolutionTable
import network.lapis.cloud.server.db.generated.VotingProxyTable
import network.lapis.cloud.server.db.isUniqueViolation
import network.lapis.cloud.server.db.withSavepoint
import network.lapis.cloud.server.governance.session.MeetingSessionAccess
import network.lapis.cloud.server.member.VotingRightPolicy
import network.lapis.cloud.server.memberfinder.MemberFinderBlockStore
import network.lapis.cloud.server.messaging.DirectMessageBlockStore
import network.lapis.cloud.server.rpc.electorateMemberIds
import network.lapis.cloud.server.rpc.isCommitteeVoter
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.shared.domain.AttendanceStatus
import network.lapis.cloud.shared.domain.DirectMessageRules
import network.lapis.cloud.shared.domain.MeetingSessionRole
import network.lapis.cloud.shared.domain.MeetingStatus
import network.lapis.cloud.shared.domain.MemberPickDto
import network.lapis.cloud.shared.domain.MemberPickPageDto
import network.lapis.cloud.shared.domain.MemberStatusSets
import network.lapis.cloud.shared.domain.PaperProxyInput
import network.lapis.cloud.shared.domain.ProxyAdmissionDecision
import network.lapis.cloud.shared.domain.ProxyAdmissionDto
import network.lapis.cloud.shared.domain.ProxyAdmissionInput
import network.lapis.cloud.shared.domain.ProxyAdmissionMode
import network.lapis.cloud.shared.domain.ProxyCandidateRole
import network.lapis.cloud.shared.domain.ProxyResolutionRefDto
import network.lapis.cloud.shared.domain.ResolutionMode
import network.lapis.cloud.shared.domain.ResolutionStatus
import network.lapis.cloud.shared.domain.VotingProxyChannel
import network.lapis.cloud.shared.domain.VotingProxyDto
import network.lapis.cloud.shared.domain.VotingProxyOverviewDto
import network.lapis.cloud.shared.domain.VotingProxyStatus
import network.lapis.cloud.shared.domain.VotingProxyStatusReason
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.ForbiddenException
import network.lapis.cloud.shared.rpc.NotFoundException
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.like
import org.jetbrains.exposed.v1.core.lowerCase
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.uuid.Uuid

private const val NAME_CHUNK = 500

/**
 * V1.9.402 -- the voting-proxy operations of a meeting. Lock order: meeting row, then voting_proxy rows; never an election. Every write
 * audits as the last operation of its transaction.
 */
internal class VotingProxyOperations(
    private val policy: VotingRightPolicy,
) {
    private class Ctx(
        val meeting: ResultRow,
        val committee: ResultRow,
    ) {
        val meetingId: Uuid = meeting[MeetingTable.id]
        val date = meeting[MeetingTable.scheduledAt].date
        val enabled = committee[CommitteeTable.proxyEnabled]
        val finished = meeting[MeetingTable.status] != MeetingStatus.PLANNED
    }

    fun overview(
        current: CurrentMember,
        meetingId: Uuid,
    ): VotingProxyOverviewDto = transaction { buildOverview(current = current, ctx = load(meetingId = meetingId, lock = false)) }

    /**
     * The person search of the two proxy forms. There is deliberately no way to list the electorate (in a General Assembly it is the whole
     * membership): a term of at least [DirectMessageRules.RECIPIENT_QUERY_MIN] characters, at most
     * [DirectMessageRules.MAX_RECIPIENT_SEARCH_RESULTS] hits, no paging; the caller is rate limited by the RPC service.
     *
     * A member who is not chair or minute taker gets holders only, under the rules of the message search (`dm_discoverable` and blocks),
     * and NOT filtered by who has transferred a vote or is full -- the hits must not tell that; [declare] refuses those. The chair and the
     * minute taker record written proxies of any voting member, so their search ignores the opt-out and leaves out unusable persons.
     */
    fun searchCandidates(
        current: CurrentMember,
        meetingId: Uuid,
        role: ProxyCandidateRole,
        rawQuery: String,
    ): MemberPickPageDto =
        transaction {
            val ctx = load(meetingId = meetingId, lock = false)
            requireEnabled(ctx)
            val electorate = electorateMemberIds(committeeRow = ctx.committee, scheduledDate = ctx.date, policy = policy).toSet()
            val officer = isOfficer(current = current, ctx = ctx)
            if (!officer && current.memberId !in electorate) throw NotFoundException(notFound(meetingId))
            if (!officer && role == ProxyCandidateRole.GRANTOR) throw ForbiddenException()
            val term = rawQuery.trim()
            val none = MemberPickPageDto(items = emptyList(), hasMore = false)
            if (term.length < DirectMessageRules.RECIPIENT_QUERY_MIN || term.length > DirectMessageRules.RECIPIENT_QUERY_MAX) {
                return@transaction none
            }
            val eligible = if (officer) usableByOfficer(ctx = ctx, electorate = electorate, role = role) else electorate
            val excluded =
                if (officer) {
                    emptySet()
                } else {
                    DirectMessageBlockStore.blockedEitherWay(current.memberId) +
                        MemberFinderBlockStore.blockedEitherWay(current.memberId) +
                        current.memberId
                }
            // the pattern's escaping is dialect-aware, so it is built inside the transaction; the term is never logged
            val pattern = containsLikePattern(term.lowercase())
            val hits =
                MemberTable
                    .select(MemberTable.id, MemberTable.displayName)
                    .where {
                        val match =
                            (MemberTable.displayName.lowerCase() like pattern) and
                                (MemberTable.status inList MemberStatusSets.ORGANIZATION_MEMBER) and
                                MemberTable.anonymizedAt.isNull()
                        if (officer) match else match and (MemberTable.dmDiscoverable eq true)
                    }.orderBy(MemberTable.displayName to SortOrder.ASC, MemberTable.id to SortOrder.ASC)
                    .toList()
                    .asSequence()
                    .filter { it[MemberTable.id] in eligible && it[MemberTable.id] !in excluded }
                    .take(DirectMessageRules.MAX_RECIPIENT_SEARCH_RESULTS)
                    .map { MemberPickDto(id = it[MemberTable.id].toString(), displayName = it[MemberTable.displayName]) }
                    .toList()
            MemberPickPageDto(items = hits, hasMore = false)
        }

    /** A holder must not have granted their own vote (no chains) and needs room; a grantor must neither have granted nor hold one. */
    private fun usableByOfficer(
        ctx: Ctx,
        electorate: Set<Uuid>,
        role: ProxyCandidateRole,
    ): Set<Uuid> {
        val open = VotingProxyStore.ofMeeting(ctx.meetingId).filter { it[VotingProxyTable.status] in VotingProxyStore.OPEN_STATUSES }
        val grantors = open.map { it[VotingProxyTable.grantorMemberId] }.toSet()
        val heldCounts = open.groupingBy { it[VotingProxyTable.holderMemberId] }.eachCount()
        val max = effectiveMax(ctx)
        return electorate
            .filter { id ->
                id !in grantors &&
                    when (role) {
                        ProxyCandidateRole.HOLDER -> (heldCounts[id] ?: 0) < max
                        ProxyCandidateRole.GRANTOR -> id !in heldCounts.keys
                    }
            }.toSet()
    }

    fun declare(
        current: CurrentMember,
        meetingId: Uuid,
        holderId: Uuid,
    ): VotingProxyOverviewDto =
        transaction {
            val ctx = load(meetingId = meetingId, lock = true)
            requireEnabled(ctx)
            if (ctx.meeting[MeetingTable.openedAt] != null) {
                throw ConflictException("Die Sitzung ist schon eröffnet; eine Stimme kann nicht mehr übertragen werden.")
            }
            val audits = create(ctx = ctx, grantorId = current.memberId, holderId = holderId, paper = null, recordedBy = null)
            audits.record(current)
            buildOverview(current = current, ctx = ctx)
        }

    fun recordPaper(
        current: CurrentMember,
        meetingId: Uuid,
        input: PaperProxyInput,
    ): VotingProxyOverviewDto =
        transaction {
            val ctx = load(meetingId = meetingId, lock = true)
            if (!isOfficer(current = current, ctx = ctx)) throw ForbiddenException()
            requireEnabled(ctx)
            val presented = input.presentedAt
            val limit = ctx.meeting[MeetingTable.openedAt] ?: DbClock.nowLocalDateTime()
            // `opened_at` is database time, the entered value is wall-clock time of the organization; compare on the wall-clock side.
            val limitWall = OrganizationTimeZone.wallNowOf(limit)
            if (presented > limitWall) {
                throw ConflictException("Die schriftliche Übertragung muss vor Eröffnung der Sitzung vorgelegt worden sein.")
            }
            val audits =
                create(
                    ctx = ctx,
                    grantorId = parse(input.grantorMemberId),
                    holderId = parse(input.holderMemberId),
                    paper = presented,
                    recordedBy = current.memberId,
                )
            audits.record(current)
            buildOverview(current = current, ctx = ctx)
        }

    fun revoke(
        current: CurrentMember,
        proxyId: Uuid,
    ): VotingProxyOverviewDto =
        transaction {
            // meeting_id never changes, so it is read without a lock; then meeting before proxy.
            val meetingId = VotingProxyStore.byId(id = proxyId)?.get(VotingProxyTable.meetingId) ?: throw NotFoundException(PROXY_NOT_FOUND)
            val ctx = load(meetingId = meetingId, lock = true)
            val row = VotingProxyStore.byId(id = proxyId, lock = true) ?: throw NotFoundException(PROXY_NOT_FOUND)
            val own = row[VotingProxyTable.grantorMemberId] == current.memberId
            if (!own && !isOfficer(current = current, ctx = ctx)) throw NotFoundException(PROXY_NOT_FOUND)
            if (row[VotingProxyTable.status] !in VotingProxyStore.OPEN_STATUSES) {
                throw ConflictException("Diese Übertragung ist schon beendet.")
            }
            val audit =
                VotingProxyLifecycle.change(
                    row = row,
                    status = VotingProxyStatus.REVOKED,
                    reason = if (own) VotingProxyStatusReason.REVOKED_BY_GRANTOR else VotingProxyStatusReason.REVOKED_BY_RECORDER,
                    by = current.memberId,
                    kind = VotingProxyAuditKind.REVOKE,
                    now = DbClock.nowLocalDateTime(),
                )
            listOf(audit).record(current)
            buildOverview(current = current, ctx = ctx)
        }

    fun decideAdmission(
        current: CurrentMember,
        meetingId: Uuid,
        input: ProxyAdmissionInput,
    ): VotingProxyOverviewDto =
        transaction {
            val ctx = load(meetingId = meetingId, lock = true)
            if (!isOfficer(current = current, ctx = ctx)) throw ForbiddenException()
            requireEnabled(ctx)
            if (ctx.finished) throw ConflictException("Die Sitzung ist beendet.")
            if (ctx.committee[CommitteeTable.proxyAdmission] == ProxyAdmissionMode.ALL_MEETINGS) {
                throw ConflictException("Die Übertragung ist für alle Sitzungen zugelassen; je Sitzung wird nicht darüber entschieden.")
            }
            if (ctx.meeting[MeetingTable.proxyAdmissionDecision] != null) {
                throw ConflictException("Über die Zulassung ist für diese Sitzung schon entschieden.")
            }
            if (VotingProxyLifecycle.hasOpenedBallot(ctx.meetingId)) {
                throw ConflictException("Nach der ersten geöffneten Abstimmung kann über die Zulassung nicht mehr entschieden werden.")
            }
            val resolutionId = input.resolutionId?.let(::parse)
            val resolution =
                resolutionId?.let { id ->
                    ResolutionTable
                        .selectAll()
                        .where { (ResolutionTable.id eq id) and (ResolutionTable.meetingId eq ctx.meetingId) }
                        .singleOrNull()
                        ?: throw ConflictException("Der Beschluss gehört nicht zu dieser Sitzung.")
                }
            val committeeMax = ctx.committee[CommitteeTable.proxyMaxPerHolder]
            val max: Int? =
                when (input.decision) {
                    ProxyAdmissionDecision.ADMITTED -> {
                        if (resolution == null ||
                            resolution[ResolutionTable.status] != ResolutionStatus.ADOPTED ||
                            resolution[ResolutionTable.resolutionMode] != ResolutionMode.COMMITTEE_QUORUM
                        ) {
                            throw ConflictException("Die Zulassung braucht einen angenommenen Beschluss dieser Sitzung.")
                        }
                        val wanted = input.max ?: committeeMax
                        if (wanted !in 1..committeeMax) throw ConflictException("Die Höchstzahl muss zwischen 1 und $committeeMax liegen.")
                        wanted
                    }
                    ProxyAdmissionDecision.NOT_ADMITTED -> {
                        if ((resolution == null) != input.withoutResolution) {
                            throw ConflictException("Bitte genau eines wählen: einen Beschluss oder die Angabe ohne eigenen Beschluss.")
                        }
                        null
                    }
                }
            MeetingTable.update({ MeetingTable.id eq ctx.meetingId }) {
                it[proxyAdmissionDecision] = input.decision
                it[proxyAdmissionMax] = max
                it[proxyAdmissionResolutionId] = resolutionId
                it[proxyAdmissionWithoutResolution] = input.decision == ProxyAdmissionDecision.NOT_ADMITTED && resolution == null
                it[proxyAdmissionDecidedAt] = DbClock.nowLocalDateTime()
                it[proxyAdmissionDecidedBy] = current.memberId
            }
            val audits =
                if (max != null) {
                    VotingProxyLifecycle.applyAdmission(meetingId = ctx.meetingId, max = max, actorId = current.memberId)
                } else {
                    val now = DbClock.nowLocalDateTime()
                    VotingProxyStore.openOfMeetingForUpdate(ctx.meetingId).map {
                        VotingProxyLifecycle.change(
                            row = it,
                            status = VotingProxyStatus.NOT_ADMITTED,
                            reason = VotingProxyStatusReason.NOT_ADMITTED_BY_BODY,
                            by = current.memberId,
                            kind = VotingProxyAuditKind.NOT_ADMIT,
                            now = now,
                        )
                    }
                }
            audits.record(current)
            recordProxyAdmissionAudit(
                actor = current,
                meetingId = ctx.meetingId,
                snapshot =
                    ProxyAdmissionAuditSnapshot(
                        kind = "PROXY_ADMISSION",
                        decision = input.decision.name,
                        max = max,
                        resolutionId = resolutionId?.toString(),
                        withoutResolution = input.decision == ProxyAdmissionDecision.NOT_ADMITTED && resolution == null,
                    ),
            )
            buildOverview(current = current, ctx = load(meetingId = meetingId, lock = false))
        }

    /** The shared creation of a declaration (portal or paper). The caller holds the meeting lock. */
    private fun create(
        ctx: Ctx,
        grantorId: Uuid,
        holderId: Uuid,
        paper: kotlinx.datetime.LocalDateTime?,
        recordedBy: Uuid?,
    ): List<PendingProxyAudit> {
        if (ctx.finished) throw ConflictException("Die Sitzung ist beendet.")
        if (VotingProxyLifecycle.hasOpenedBallot(ctx.meetingId)) {
            throw ConflictException("In dieser Sitzung wurde schon abgestimmt; eine neue Übertragung ist nicht mehr möglich.")
        }
        val decision = ctx.meeting[MeetingTable.proxyAdmissionDecision]
        if (decision == ProxyAdmissionDecision.NOT_ADMITTED) {
            throw ConflictException("In dieser Sitzung sind Stimmrechtsübertragungen nicht zugelassen.")
        }
        if (grantorId == holderId) throw ConflictException("Eine Stimme kann nicht an die eigene Person übertragen werden.")
        if (!isVoter(ctx = ctx, memberId = grantorId) || !isVoter(ctx = ctx, memberId = holderId)) {
            throw ConflictException("Beide Personen müssen in diesem Gremium stimmberechtigt sein.")
        }
        val open = VotingProxyStore.openOfMeetingForUpdate(ctx.meetingId)
        if (open.any { it[VotingProxyTable.grantorMemberId] == grantorId }) {
            throw ConflictException("Für diese Sitzung besteht schon eine Übertragung dieser Stimme.")
        }
        if (open.any { it[VotingProxyTable.grantorMemberId] == holderId }) {
            throw ConflictException("Diese Person hat ihre eigene Stimme übertragen und kann keine weitere annehmen.")
        }
        if (open.any { it[VotingProxyTable.holderMemberId] == grantorId }) {
            throw ConflictException("Wer eine übertragene Stimme führt, kann die eigene Stimme nicht übertragen.")
        }
        if (open.count { it[VotingProxyTable.holderMemberId] == holderId } >= effectiveMax(ctx)) {
            throw ConflictException("Diese Person führt schon die höchste Zahl übertragener Stimmen.")
        }
        val represented =
            AttendanceTable
                .selectAll()
                .where {
                    (AttendanceTable.meetingId eq ctx.meetingId) and
                        (AttendanceTable.memberId eq grantorId) and
                        (AttendanceTable.status eq AttendanceStatus.REPRESENTED)
                }.count() > 0
        if (represented) throw ConflictException("Diese Person ist in der Anwesenheit schon als vertreten eingetragen.")
        // Admitted for all meetings: a paper proxy recorded after the opening applies at once, the opening has passed.
        val admitted =
            decision == ProxyAdmissionDecision.ADMITTED ||
                (
                    ctx.committee[CommitteeTable.proxyAdmission] == ProxyAdmissionMode.ALL_MEETINGS &&
                        ctx.meeting[MeetingTable.openedAt] != null
                )
        val status = if (admitted) VotingProxyStatus.ACTIVE else VotingProxyStatus.WAITING
        val channel = if (paper == null) VotingProxyChannel.PORTAL else VotingProxyChannel.PAPER
        val id =
            try {
                withSavepoint(name = "voting_proxy_insert") {
                    VotingProxyStore.insert(
                        meetingId = ctx.meetingId,
                        grantorId = grantorId,
                        holderId = holderId,
                        status = status,
                        channel = channel,
                        paperPresentedAt = paper,
                        recordedBy = recordedBy,
                        now = DbClock.nowLocalDateTime(),
                    )
                }
            } catch (e: Exception) {
                if (e.isUniqueViolation()) throw ConflictException("Für diese Sitzung besteht schon eine Übertragung dieser Stimme.")
                throw e
            }
        return listOf(
            PendingProxyAudit(
                proxyId = id,
                create = true,
                snapshot =
                    VotingProxyAuditSnapshot(
                        kind = (if (paper == null) VotingProxyAuditKind.DECLARE else VotingProxyAuditKind.PAPER_RECORD).name,
                        meetingId = ctx.meetingId.toString(),
                        grantorMemberId = grantorId.toString(),
                        holderMemberId = holderId.toString(),
                        status = status.name,
                    ),
            ),
        )
    }

    private fun buildOverview(
        current: CurrentMember,
        ctx: Ctx,
    ): VotingProxyOverviewDto {
        val officer = isOfficer(current = current, ctx = ctx)
        val seesAll = MeetingSessionAccess.rolesOf(current = current, meeting = ctx.meeting).isNotEmpty()
        val all = VotingProxyStore.ofMeeting(ctx.meetingId)
        val visible =
            all.filter {
                seesAll ||
                    it[VotingProxyTable.grantorMemberId] == current.memberId ||
                    it[VotingProxyTable.holderMemberId] == current.memberId
            }
        val voter = isVoter(ctx = ctx, memberId = current.memberId)
        if (!seesAll && !voter && visible.isEmpty()) throw NotFoundException(notFound(ctx.meetingId))
        val names =
            displayNames(
                visible.flatMap { listOf(it[VotingProxyTable.grantorMemberId], it[VotingProxyTable.holderMemberId]) }.toSet(),
            )
        val open = all.filter { it[VotingProxyTable.status] in VotingProxyStore.OPEN_STATUSES }
        val decision = ctx.meeting[MeetingTable.proxyAdmissionDecision]
        val balloted = VotingProxyLifecycle.hasOpenedBallot(ctx.meetingId)
        val resolutionId = ctx.meeting[MeetingTable.proxyAdmissionResolutionId]
        val meetingResolutions =
            ResolutionTable
                .selectAll()
                .where { ResolutionTable.meetingId eq ctx.meetingId }
                .orderBy(ResolutionTable.number)
                .toList()
        val perMeeting = ctx.committee[CommitteeTable.proxyAdmission] == ProxyAdmissionMode.PER_MEETING
        val canDecide = officer && ctx.enabled && perMeeting && !ctx.finished && decision == null && !balloted
        return VotingProxyOverviewDto(
            meetingId = ctx.meetingId.toString(),
            enabled = ctx.enabled,
            maxPerHolder = effectiveMax(ctx),
            admissionMode = ctx.committee[CommitteeTable.proxyAdmission],
            admission =
                ProxyAdmissionDto(
                    decision = decision,
                    max = ctx.meeting[MeetingTable.proxyAdmissionMax],
                    resolutionId = resolutionId?.toString(),
                    resolutionNumber =
                        meetingResolutions.firstOrNull { it[ResolutionTable.id] == resolutionId }?.get(
                            ResolutionTable.number,
                        ),
                    withoutResolution = ctx.meeting[MeetingTable.proxyAdmissionWithoutResolution],
                    decidedAt = ctx.meeting[MeetingTable.proxyAdmissionDecidedAt],
                ),
            meetingOpened = ctx.meeting[MeetingTable.openedAt] != null,
            meetingFinished = ctx.finished,
            proxies =
                visible.map { row ->
                    val grantor = row[VotingProxyTable.grantorMemberId]
                    val holder = row[VotingProxyTable.holderMemberId]
                    VotingProxyDto(
                        id = row[VotingProxyTable.id].toString(),
                        meetingId = ctx.meetingId.toString(),
                        grantorMemberId = grantor.toString(),
                        grantorDisplayName = names[grantor].orEmpty(),
                        holderMemberId = holder.toString(),
                        holderDisplayName = names[holder].orEmpty(),
                        status = row[VotingProxyTable.status],
                        statusReason = row[VotingProxyTable.statusReason],
                        channel = row[VotingProxyTable.channel],
                        declaredAt = row[VotingProxyTable.declaredAt],
                        paperPresentedAt = row[VotingProxyTable.paperPresentedAt],
                        canRevoke =
                            row[VotingProxyTable.status] in VotingProxyStore.OPEN_STATUSES && (officer || grantor == current.memberId),
                    )
                },
            canDeclare =
                ctx.enabled &&
                    !ctx.finished &&
                    !balloted &&
                    voter &&
                    ctx.meeting[MeetingTable.openedAt] == null &&
                    decision != ProxyAdmissionDecision.NOT_ADMITTED &&
                    open.none {
                        it[VotingProxyTable.grantorMemberId] == current.memberId || it[VotingProxyTable.holderMemberId] == current.memberId
                    },
            canRecordPaper =
                officer && ctx.enabled && !ctx.finished && !balloted && decision != ProxyAdmissionDecision.NOT_ADMITTED,
            canDecideAdmission = canDecide,
            ownHeldCount = open.count { it[VotingProxyTable.holderMemberId] == current.memberId },
            resolutions =
                if (!canDecide) {
                    emptyList()
                } else {
                    meetingResolutions.map {
                        ProxyResolutionRefDto(
                            id = it[ResolutionTable.id].toString(),
                            number = it[ResolutionTable.number],
                            title = it[ResolutionTable.title],
                            adopted = it[ResolutionTable.status] == ResolutionStatus.ADOPTED,
                            quorumResolution = it[ResolutionTable.resolutionMode] == ResolutionMode.COMMITTEE_QUORUM,
                        )
                    }
                },
        )
    }

    private fun load(
        meetingId: Uuid,
        lock: Boolean,
    ): Ctx {
        val query = MeetingTable.selectAll().where { MeetingTable.id eq meetingId }
        val meeting = (if (lock) query.forNonKeyUpdate() else query).singleOrNull() ?: throw NotFoundException(notFound(meetingId))
        val committee = CommitteeTable.selectAll().where { CommitteeTable.id eq meeting[MeetingTable.committeeId] }.single()
        return Ctx(meeting = meeting, committee = committee)
    }

    private fun requireEnabled(ctx: Ctx) {
        if (!ctx.enabled) throw ForbiddenException("Die Stimmrechtsübertragung ist für dieses Gremium nicht eingeschaltet.")
    }

    /** Chair, minute taker, or an office of the committee that records its meetings (BOARD/ADMIN included). */
    private fun isOfficer(
        current: CurrentMember,
        ctx: Ctx,
    ): Boolean =
        MeetingSessionAccess
            .rolesOf(current = current, meeting = ctx.meeting)
            .any { it == MeetingSessionRole.LEAD || it == MeetingSessionRole.MINUTES }

    private fun isVoter(
        ctx: Ctx,
        memberId: Uuid,
    ): Boolean =
        isCommitteeVoter(committeeRow = ctx.committee, scheduledDate = ctx.date, memberId = memberId, policy = policy) &&
            MemberTable
                .selectAll()
                .where { MemberTable.id eq memberId }
                .singleOrNull()
                ?.get(MemberTable.status) in
            MemberStatusSets.ORGANIZATION_MEMBER

    private fun effectiveMax(ctx: Ctx): Int =
        VotingProxyRules.admissionEffectiveMax(
            committeeMax = ctx.committee[CommitteeTable.proxyMaxPerHolder],
            meetingMax = ctx.meeting[MeetingTable.proxyAdmissionMax],
        )

    private fun displayNames(ids: Set<Uuid>): Map<Uuid, String> =
        ids
            .chunked(NAME_CHUNK)
            .flatMap { chunk -> MemberTable.selectAll().where { MemberTable.id inList chunk }.toList() }
            .associate { it[MemberTable.id] to it[MemberTable.displayName] }

    private fun parse(raw: String): Uuid = runCatching { Uuid.parse(raw) }.getOrElse { throw NotFoundException(PROXY_NOT_FOUND) }

    private fun notFound(meetingId: Uuid) = "Meeting $meetingId not found"

    private companion object {
        const val PROXY_NOT_FOUND = "Voting proxy not found"
    }
}
