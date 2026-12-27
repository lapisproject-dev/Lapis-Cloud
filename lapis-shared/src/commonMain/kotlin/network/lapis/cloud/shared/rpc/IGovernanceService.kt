package network.lapis.cloud.shared.rpc

import dev.kilua.rpc.annotations.RpcService
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.AgendaItemDto
import network.lapis.cloud.shared.domain.AgendaItemInput
import network.lapis.cloud.shared.domain.AttendanceDto
import network.lapis.cloud.shared.domain.AttendanceInput
import network.lapis.cloud.shared.domain.CommitteeAutoEndNoticeDto
import network.lapis.cloud.shared.domain.CommitteeDecisionSettingsInput
import network.lapis.cloud.shared.domain.CommitteeDto
import network.lapis.cloud.shared.domain.CommitteeInput
import network.lapis.cloud.shared.domain.CommitteeMembershipDto
import network.lapis.cloud.shared.domain.CommitteeMembershipInput
import network.lapis.cloud.shared.domain.CommitteeMembershipMode
import network.lapis.cloud.shared.domain.CommitteeModeChangeImpactDto
import network.lapis.cloud.shared.domain.CommitteeRulePreviewDto
import network.lapis.cloud.shared.domain.ConferenceMeetingStateAnswer
import network.lapis.cloud.shared.domain.ConferenceMeetingStateDto
import network.lapis.cloud.shared.domain.LinkedEventRef
import network.lapis.cloud.shared.domain.MeetingDetailDto
import network.lapis.cloud.shared.domain.MeetingDto
import network.lapis.cloud.shared.domain.MeetingInput
import network.lapis.cloud.shared.domain.MeetingLinkDto
import network.lapis.cloud.shared.domain.MeetingRsvpAnswer
import network.lapis.cloud.shared.domain.MeetingRsvpDto
import network.lapis.cloud.shared.domain.MeetingStatus
import network.lapis.cloud.shared.domain.MemberPickPageDto
import network.lapis.cloud.shared.domain.MotionDto
import network.lapis.cloud.shared.domain.MotionInput
import network.lapis.cloud.shared.domain.MotionResolutionInput
import network.lapis.cloud.shared.domain.MotionReviewDecision
import network.lapis.cloud.shared.domain.MotionStatus
import network.lapis.cloud.shared.domain.OpeningNoticeStatusDto
import network.lapis.cloud.shared.domain.ProtocolDraftDto
import network.lapis.cloud.shared.domain.QuorumResultDto
import network.lapis.cloud.shared.domain.ResolutionDto
import network.lapis.cloud.shared.domain.ResolutionInput
import network.lapis.cloud.shared.domain.SessionAttendanceInput
import network.lapis.cloud.shared.domain.VoteBallotDto
import network.lapis.cloud.shared.domain.VoteBallotInput
import network.lapis.cloud.shared.domain.VoteDto
import network.lapis.cloud.shared.domain.VoteOpenInput
import network.lapis.cloud.shared.domain.VoteStatus

/**
 * Committee and meeting management (V0.2.1): Committees/working groups, memberships within them,
 * meetings with agenda/attendance/quorum, and a resolution book. Reads
 * (listCommittees/listMeetings/listResolutions/etc.) are open to any authenticated member —
 * V1.9.241: EXCEPT the attendance, the quorum and the Protokoll draft of a Sitzung (getAttendance, checkQuorum,
 * generateProtocolDraft and those parts of getMeetingDetail): they need a role in that Sitzung (chair/recording office/BOARD/ADMIN,
 * minute taker, committee seat; for the general assembly every active member). Everyone else gets the same not-found as for an
 * unknown id (getMeetingDetail: empty attendance, null quorum, attendanceVisible = false). Otherwise a deliberate simplification versus [network.lapis.cloud.shared.domain.DocumentAccessLevel]'s
 * three-tier model, to keep this wave's scope bounded; worth revisiting if some Committees need
 * confidentiality. Write operations that manage a specific Committee's meetings/agenda/attendance/
 * resolutions require that Committee's leadership role (CHAIR/DEPUTY_CHAIR/SECRETARY) or
 * global BOARD/ADMIN — see `network.lapis.cloud.server.security.GovernanceAuthorization`.
 *
 * Motion management (V0.2.2) extends this same interface rather than fragmenting into a parallel
 * `IMotionService` — an Motion's lifecycle is tightly coupled to Meeting/AgendaItem/
 * Resolution, which this interface already spans. See [MotionDto] KDoc for the full lifecycle and
 * `GovernanceAuthorization.canSubmitMotion` for submission rules (broad participation right for
 * the General Assembly, any-role Committee membership for a specific Committee).
 *
 * Meritokratische Voteen (V0.2.3) extends this same interface once more: an eBay/Vickrey
 * basket auction opened on a [MotionStatus.SCHEDULED] Motion (`openVote`), per-member LTR
 * staking into one of the auction's baskets (`castVoteBallot`), and a settlement close
 * (`closeVote`) that runs the Vickrey settlement and writes into the *same* resolution book as
 * [recordResolution]/[resolveMotion] via [network.lapis.cloud.shared.domain.ResolutionMode
 * .MERITOCRATIC] — see [network.lapis.cloud.shared.domain.VoteDto] KDoc for the full
 * lifecycle and `network.lapis.cloud.server.rpc.VoteSettlement` for the settlement algorithm
 * itself. This is a parallel *resolution* path for an already-[MotionStatus.SCHEDULED] Motion,
 * not a parallel submission/review/scheduling pipeline — those steps are unchanged.
 *
 * Änderungsantrag / amendment support (V0.2.6) extends [submitMotion]/[scheduleMotion]/
 * [resolveMotion] once more: a Motion may itself target another Motion for amendment
 * ([network.lapis.cloud.shared.domain.MotionDto.amendsMotionId]) -- see that DTO's KDoc for the
 * full mechanic and its deliberate scope simplifications (full-text replacement, no ranked
 * competing-amendment engine).
 *
 * The [recordResolution]/[resolveMotion] Committee-Quorum path remains a straightforward decision
 * log with a Ja/Nein/Enthaltung tally for every Motion that does not go through a meritocratic
 * Vote, Election, or SystemicConsensus.
 */
@RpcService
interface IGovernanceService {
    suspend fun listCommittees(activeOnly: Boolean = true): List<CommitteeDto>

    /** Role: BOARD/ADMIN — committee structure itself is an org-wide governance decision. */
    suspend fun createCommittee(input: CommitteeInput): CommitteeDto

    /** Role: BOARD/ADMIN. */
    suspend fun updateCommittee(
        id: String,
        input: CommitteeInput,
    ): CommitteeDto

    suspend fun listCommitteeMembers(
        committeeId: String,
        activeOnly: Boolean = true,
    ): List<CommitteeMembershipDto>

    /**
     * Role: BOARD/ADMIN. V0.5.2: when `committeeId` names a `CommitteeType.EXECUTIVE_BOARD`
     * Committee, this is a real Vorstandsaenderung (a co-option outside an election) and also
     * hooks into `network.lapis.cloud.server.rpc.BoardMembershipEvents.recordBoardJoin` --
     * see that object's KDoc, and `network.lapis.cloud.shared.domain.BoardChangeType` for the full
     * §20 GwG Transparenzregister reminder rationale.
     */
    suspend fun addCommitteeMember(
        committeeId: String,
        input: CommitteeMembershipInput,
    ): CommitteeMembershipDto

    /**
     * Role: BOARD/ADMIN. V0.5.2: mirror image of [addCommitteeMember] -- ending a membership in an
     * `EXECUTIVE_BOARD` Committee also hooks into
     * `network.lapis.cloud.server.rpc.BoardMembershipEvents.recordBoardLeave` when a corresponding
     * open board membership exists.
     */
    suspend fun endCommitteeMembership(
        membershipId: String,
        until: LocalDate,
    ): CommitteeMembershipDto

    /**
     * Welle V1.9.102 -- Role: BOARD/ADMIN. The notice band of the committee screen: seats ended automatically in the last 30 days (at
     * most 50), active executive boards without an eligible CHAIR, and still-open seats of persons whose member status no longer permits
     * a seat (legacy data, read-only).
     */
    suspend fun getCommitteeAutoEndNotice(): CommitteeAutoEndNoticeDto

    /**
     * V1.9.101 -- N for the General Assembly: exactly the predicate `computeQuorum` uses. 400 for a
     * non-General-Assembly committee. Any authenticated member may ask.
     */
    suspend fun countGeneralAssemblyEligible(committeeId: String): Int

    /**
     * Welle V1.9.112 -- Role: BOARD/ADMIN. Switches a committee between [CommitteeMembershipMode.MANUAL] and [CommitteeMembershipMode.RULE]
     * or changes the rule of a rule-based committee ([ruleJson] must be null for MANUAL). Switching to RULE ends every open seat (reason
     * `RULE_MODE`); switching back leaves an empty committee. Refused (409) while a meeting is in progress, a decision is open, an
     * election targets the committee or another rule references it. Writes a COMMITTEE audit entry (counts only, no member data).
     */
    suspend fun setCommitteeMembershipRule(
        committeeId: String,
        mode: CommitteeMembershipMode,
        ruleJson: String?,
    ): CommitteeDto

    /** Welle V1.9.112 -- Role: BOARD/ADMIN. What switching to [targetMode] would do, without writing anything. */
    suspend fun getCommitteeModeChangeImpact(
        committeeId: String,
        targetMode: CommitteeMembershipMode,
    ): CommitteeModeChangeImpactDto

    /**
     * Welle V1.9.112 -- Role: BOARD/ADMIN, rate limited. The number of members a rule would select for [committeeId] (`null` = a committee
     * not created yet). A number only, never a name.
     */
    suspend fun previewCommitteeRule(
        committeeId: String?,
        ruleJson: String,
    ): CommitteeRulePreviewDto

    /**
     * Welle V1.9.112 -- N for a derived committee (the General Assembly or a rule-based one); 400 for a manual committee. Any authenticated
     * member may ask. [countGeneralAssemblyEligible] delegates here.
     */
    suspend fun countCommitteeEligible(committeeId: String): Int

    /**
     * V1.9.101 -- paginated name search (id + name only) for the pickers of meeting chair/minute-taker,
     * agenda presenter, attendance and committee offices. Requires `canRecordForMeeting(committeeId)`,
     * a minimum query length and is rate limited (`SearchRateLimitedException`).
     */
    suspend fun searchCommitteeCandidates(
        committeeId: String,
        query: String,
        page: Int,
    ): MemberPickPageDto

    suspend fun listMeetings(
        committeeId: String? = null,
        status: MeetingStatus? = null,
    ): List<MeetingDto>

    /** V1.9.241: attendance and quorum only for people with a role in the Sitzung (see [MeetingDetailDto.attendanceVisible]). */
    suspend fun getMeetingDetail(meetingId: String): MeetingDetailDto

    /** Role: Committee-Vorsitz/-Stellv./Schriftfuehrung/Board/Admin (see class KDoc). */
    suspend fun createMeeting(input: MeetingInput): MeetingDto

    /** Role: Committee-Vorsitz/-Stellv./Schriftfuehrung/Board/Admin. */
    suspend fun updateMeetingStatus(
        meetingId: String,
        status: MeetingStatus,
    ): MeetingDto

    /** Role: Committee-Vorsitz/-Stellv./Schriftfuehrung/Board/Admin. */
    suspend fun addAgendaItem(
        meetingId: String,
        input: AgendaItemInput,
    ): AgendaItemDto

    /** Role: Committee-Vorsitz/-Stellv./Schriftfuehrung/Board/Admin. */
    suspend fun removeAgendaItem(id: String)

    /** Role: Committee-Vorsitz/-Stellv./Schriftfuehrung/Board/Admin. */
    suspend fun recordAttendance(
        meetingId: String,
        input: AttendanceInput,
    ): AttendanceDto

    /** V1.9.241: needs a role in the Sitzung; everyone else (and an unknown id) gets the same not-found. */
    suspend fun getAttendance(meetingId: String): List<AttendanceDto>

    /** V1.9.241: needs a role in the Sitzung; everyone else (and an unknown id) gets the same not-found. */
    suspend fun checkQuorum(meetingId: String): QuorumResultDto

    /** Role: Committee-Vorsitz/-Stellv./Schriftfuehrung/Board/Admin. */
    suspend fun recordResolution(
        meetingId: String,
        input: ResolutionInput,
    ): ResolutionDto

    suspend fun listResolutions(
        committeeId: String? = null,
        meetingId: String? = null,
    ): List<ResolutionDto>

    /** V1.9.241: needs a role in the Sitzung; everyone else (and an unknown id) gets the same not-found. */
    suspend fun generateProtocolDraft(meetingId: String): ProtocolDraftDto

    /**
     * Role: any member with [network.lapis.cloud.shared.domain.MemberStatus.ACTIVE] when the
     * target is the General Assembly; any active [CommitteeMembershipDto] (any
     * [network.lapis.cloud.shared.domain.CommitteeRole]) of the target Committee otherwise; or
     * BOARD/ADMIN. See `GovernanceAuthorization.canSubmitMotion`.
     *
     * V0.2.6: when [network.lapis.cloud.shared.domain.MotionInput.amendsMotionId] is set, this
     * submits an Änderungsantrag instead of an ordinary main motion -- the same submission right
     * applies (reusing plain `canSubmitMotion`, not restricted to the target's original
     * submitter), but the target Motion must exist, must not itself already be an amendment, must
     * share this input's `targetCommitteeId`, and must still be in a non-terminal
     * [MotionStatus] (otherwise `NotFoundException`/`ConflictException`).
     */
    suspend fun submitMotion(input: MotionInput): MotionDto

    /** V0.2.6: [amendsMotionId] filters to exactly one main Motion's amendments. */
    suspend fun listMotions(
        targetCommitteeId: String? = null,
        status: MotionStatus? = null,
        amendsMotionId: String? = null,
    ): List<MotionDto>

    suspend fun getMotion(id: String): MotionDto

    /**
     * Role: the submitter themself while [MotionStatus.SUBMITTED], or that Committee's leadership/
     * BOARD/ADMIN at any status.
     */
    suspend fun withdrawMotion(id: String): MotionDto

    /** Role: target Committee leadership (CHAIR/DEPUTY_CHAIR/SECRETARY) or BOARD/ADMIN. */
    suspend fun reviewMotion(
        id: String,
        decision: MotionReviewDecision,
        note: String? = null,
    ): MotionDto

    /**
     * Role: target Committee leadership or BOARD/ADMIN. Requires [MotionStatus.REVIEWED] or
     * [MotionStatus.POSTPONED].
     *
     * V0.2.6: an amendment ([network.lapis.cloud.shared.domain.MotionDto.amendsMotionId] non-null)
     * must land on its target main Motion's EXACT SAME Meeting -- enforced server-side, not just
     * trusted from the caller -- and reuses that target's own AgendaItem rather than creating a
     * second one; `position` is ignored for an amendment. The target main Motion must already be
     * scheduled onto a Meeting itself.
     */
    suspend fun scheduleMotion(
        id: String,
        meetingId: String,
        position: Int,
    ): MotionDto

    /**
     * Role: target Committee leadership or BOARD/ADMIN. Requires [MotionStatus.SCHEDULED].
     *
     * V0.2.6: resolving a main Motion (`amendsMotionId == null`) is rejected with
     * `ConflictException` while it still has any amendment in a non-terminal status. Resolving an
     * amendment [network.lapis.cloud.shared.domain.ResolutionStatus.ADOPTED] copies that
     * amendment's own text into the target main Motion's current working text
     * ([network.lapis.cloud.shared.domain.MotionDto.currentText]); resolving the main Motion
     * itself later uses [network.lapis.cloud.shared.domain.MotionDto.effectiveText].
     */
    suspend fun resolveMotion(
        id: String,
        input: MotionResolutionInput,
    ): MotionDto

    /**
     * Role: target Committee leadership or BOARD/ADMIN. Requires [MotionStatus.SCHEDULED] and no
     * already-open/-closed Vote for this Motion.
     */
    suspend fun openVote(input: VoteOpenInput): VoteDto

    /**
     * Role: any member eligible for the Vote's underlying Meeting/Committee (same
     * eligibility set `checkQuorum` uses for that Meeting) — see
     * `network.lapis.cloud.server.rpc.GovernanceService.castVoteBallot` KDoc. Requires
     * [network.lapis.cloud.shared.domain.VoteStatus.OPEN]. Upserts one ballot per member;
     * a second call overwrites the member's own prior stake/option, it does not add a second
     * ballot. With `VoteBallotInput.createOnly = true` (V1.9.27, conference room) an existing ballot
     * yields `ConflictException` instead of an overwrite.
     */
    suspend fun castVoteBallot(input: VoteBallotInput): VoteBallotDto

    /**
     * Role: target Committee leadership or BOARD/ADMIN. Requires
     * [network.lapis.cloud.shared.domain.VoteStatus.OPEN]; runs the Vickrey settlement,
     * writes the resulting Resolution, and transitions the underlying Motion.
     */
    suspend fun closeVote(voteId: String): VoteDto

    /**
     * Role: target Committee leadership or BOARD/ADMIN. Requires
     * [network.lapis.cloud.shared.domain.VoteStatus.OPEN]; no settlement runs, no Resolution
     * is created, the underlying Motion stays [MotionStatus.SCHEDULED].
     */
    suspend fun abortVote(voteId: String): VoteDto

    suspend fun getVote(voteId: String): VoteDto

    /**
     * Governance UI wave (V0.9.1 client) addition, not part of the original V0.2.3 Meritokratische-
     * Vote design: every other Vote-scoped method in this interface ([getVote]/[castVoteBallot]/
     * [closeVote]/[abortVote]/[listVoteBallots]) requires the caller to already know a specific
     * Vote's id, which through V0.2.6 only ever reached a client as the return value of the one
     * [openVote] call that created it. A second visitor opening the same Motion later in the same
     * browser session (or the very first visitor after a page reload) had no RPC path back to an
     * already-[VoteStatus.OPEN] Vote's id at all -- a real gap the Motions & Voting UI wave
     * surfaced, not a UI-authoring mistake (see that wave's CHANGELOG entry). [motionId]/[status]
     * mirror [listMotions]'s own optional-filter shape; reads require no role, same posture as
     * every other read in this interface.
     */
    suspend fun listVotes(
        motionId: String? = null,
        status: VoteStatus? = null,
    ): List<VoteDto>

    /**
     * Transparency read of every ballot cast so far, including staked/settled amounts — open to
     * any authenticated member, not just the Vote's own participants. Pseudonymization of
     * ballots is future scope (see the implementation plan's open decision points); `memberId`/
     * `memberDisplayName` are exposed like every other DTO in this interface for now.
     */
    suspend fun listVoteBallots(voteId: String): List<VoteBallotDto>

    // ---- V1.9.227 "Sitzung in der Videokonferenz": Sitzung <-> Veranstaltung, 1:1, optional (appended LAST, registration order unchanged) ----

    /**
     * Announces a PLANNED, not-yet-past Sitzung as a new Veranstaltung and links the two. The event is ALWAYS a DRAFT and MEMBERS_ONLY
     * (this call publishes nothing; since V1.9.229 the officer publishes it afterwards through `EventService.publishEvent`), and its description is a fixed
     * sentence -- never the agenda. Requires `canRecordForMeeting` of the Sitzung's committee.
     */
    suspend fun announceMeetingAsEvent(meetingId: String): LinkedEventRef

    /** Links an existing, readable Veranstaltung to a Sitzung (both must be free). BOARD/ADMIN only since V1.9.229 (linking is a rights key). */
    suspend fun linkMeetingToEvent(
        meetingId: String,
        eventId: String,
    ): LinkedEventRef

    /** Dissolves the link; both ids guard against a stale view. Nothing is deleted. Requires `canRecordForMeeting`. */
    suspend fun unlinkMeetingEvent(
        meetingId: String,
        eventId: String,
    )

    /** Sets the event's start, end and location to the Sitzung's (only while the Sitzung is not in the past). Requires `canRecordForMeeting`. */
    suspend fun alignEventToMeeting(
        meetingId: String,
        eventId: String,
    ): LinkedEventRef

    /** The Sitzungen the caller may link to this (readable) event: not cancelled, not yet linked. BOARD/ADMIN only since V1.9.229. Capped at 200. */
    suspend fun listLinkableMeetings(eventId: String): List<MeetingDto>

    // ---- V1.9.236 "Sitzungsmodus im Konferenzraum" (appended LAST, registration order unchanged) ----

    /**
     * The state of the Sitzung bound to the conference room [roomId], seen by the caller: the lead gets the roster and the live quorum, the
     * minute taker the roster, a participant only the agenda and the established quorum. `null` when the room is unknown, not bound to a
     * Sitzung, or conferencing is switched off (the answer then carries `state = null`) -- and also when the caller has no seat in the Sitzung's committee (the same `null`, so a
     * stranger cannot tell the cases apart). The mutations answer all of those with one and the same not-found.
     */
    suspend fun getConferenceMeetingState(roomId: String): ConferenceMeetingStateAnswer

    /** Opens a `PLANNED`, not yet opened Sitzung (sets the first agenda item as current). LEAD only. */
    suspend fun openConferenceMeeting(
        roomId: String,
        meetingId: String,
    ): ConferenceMeetingStateDto

    /** Sets (or, with `status = null`, clears) one attendance entry according to the committee's rule. LEAD or MINUTES, OPEN phase only. */
    suspend fun setConferenceAttendance(
        roomId: String,
        meetingId: String,
        input: SessionAttendanceInput,
    ): ConferenceMeetingStateDto

    /** Adopts everyone connected to the room who is on the roster and has no entry yet as `PRESENT`; returns how many were added. */
    suspend fun adoptConnectedAttendance(
        roomId: String,
        meetingId: String,
    ): Int

    /** Writes the quorum calculation down. A "not met" result needs [acknowledgeNotMet]. LEAD only, OPEN phase only; repeatable. */
    suspend fun establishConferenceQuorum(
        roomId: String,
        meetingId: String,
        acknowledgeNotMet: Boolean,
    ): ConferenceMeetingStateDto

    /** Moves the current agenda item; [fromAgendaItemId] guards against a stale view. LEAD only, OPEN phase only. */
    suspend fun moveConferenceAgenda(
        roomId: String,
        meetingId: String,
        fromAgendaItemId: String?,
        toAgendaItemId: String,
    ): ConferenceMeetingStateDto

    /**
     * V1.9.238 -- attaches a REVIEWED/POSTPONED main motion of the Sitzung's committee to the CURRENT agenda item. LEAD that may record for the
     * committee, OPEN phase only; [expectedAgendaItemId] guards against a stale view.
     */
    suspend fun attachConferenceMotion(
        roomId: String,
        meetingId: String,
        motionId: String,
        expectedAgendaItemId: String,
    ): ConferenceMeetingStateDto

    /**
     * V1.9.238 -- opens a YES_NO vote on a motion of the current agenda item: election, election board (at least three of the roster) and
     * opening in ONE transaction. Closing, approving and tallying run through [IElectionService]. LEAD that may record for the committee.
     */
    suspend fun openConferenceMotionVote(
        roomId: String,
        meetingId: String,
        motionId: String,
        expectedAgendaItemId: String,
        secret: Boolean,
        electionBoardMemberIds: List<String>,
    ): ConferenceMeetingStateDto

    /**
     * V1.9.369 -- like [submitMotion] (same role rules), plus [attachmentIds]: the caller's own PENDING motion uploads
     * (`POST /api/motions/attachments`), assigned to the new motion atomically. Any deviation (unknown, foreign or already used id,
     * duplicate id, more than five, over the total size, duplicate file name, malformed id) is ONE uniform ConflictException and
     * no motion is created. An empty list behaves exactly like [submitMotion].
     */
    suspend fun submitMotionWithAttachments(
        input: MotionInput,
        attachmentIds: List<String>,
    ): MotionDto

    /**
     * V1.9.376 -- schedules a MAIN motion as an urgent motion after the motion deadline of the Sitzung has passed. Same rights as [scheduleMotion].
     * [reason] (trimmed, 20..1000 characters) is stored as a procedural note and written to the audit log. Refused while the deadline is still
     * open (or absent) and for an amendment (which is exempt from the deadline). A new RPC always stays the LAST method (Kilua indices).
     */
    suspend fun scheduleMotionUrgent(
        id: String,
        meetingId: String,
        position: Int,
        reason: String,
    ): MotionDto

    /**
     * V1.9.386 -- the earlier, not cancelled Sitzungen of [committeeId] that can still become the "previous Sitzung" of a new one at [scheduledAt]
     * (same committee, earlier, not cancelled, no live successor; newest first, at most 20). Same right as [createMeeting].
     */
    suspend fun listPredecessorCandidates(
        committeeId: String,
        scheduledAt: LocalDateTime,
    ): List<MeetingLinkDto>

    /** V1.9.386 -- appends the "Sonstiges" item again (PLANNED, not opened, not invited, none yet). */
    suspend fun appendOtherBusinessItem(meetingId: String): AgendaItemDto

    /**
     * V1.9.396 -- prolongs the deadline of an OPEN vote (same right as [closeVote]). The new instant must be later than the old one, at
     * least one hour ahead and at most 90 days after the opening. A new RPC always stays the LAST method (Kilua indices).
     */
    suspend fun extendVoteDeadline(
        voteId: String,
        closesAt: LocalDateTime,
    ): VoteDto

    /** V1.9.396 -- the caller's own answer to a PLANNED, not yet started meeting of which they are part of the audience; `null` withdraws it. */
    suspend fun setMeetingRsvp(
        meetingId: String,
        answer: MeetingRsvpAnswer?,
    ): MeetingRsvpDto

    /** V1.9.396 -- own answer; the counters only for the meeting leadership. */
    suspend fun getMeetingRsvp(meetingId: String): MeetingRsvpDto

    /**
     * V1.9.397 -- records several attendance rows of one Sitzung in one transaction (all or nothing), at most 200, one per member. Same
     * right as [recordAttendance]. Every member must be eligible for this Sitzung (roster of the committee, active seat or existing row; a
     * guest must be an active member), else BadRequest without an id. Appended (Kilua indices).
     */
    suspend fun recordAttendanceBatch(
        meetingId: String,
        entries: List<AttendanceInput>,
    ): List<AttendanceDto>

    /**
     * V1.9.397 -- how many eligible recipients of this opening were left out by the "decision opened" throttle of the motion (computed,
     * never stored). [subjectKind] must be "VOTE" (BadRequest otherwise). Same right as opening a vote. Appended (Kilua indices).
     */
    suspend fun openingNoticeStatus(
        subjectKind: String,
        subjectId: String,
    ): OpeningNoticeStatusDto

    /** V1.9.402 -- switches voting proxy and written resolution of a committee. Same right as `updateCommittee`. Appended (Kilua indices). */
    suspend fun setCommitteeDecisionSettings(
        committeeId: String,
        input: CommitteeDecisionSettingsInput,
    ): CommitteeDto
}
