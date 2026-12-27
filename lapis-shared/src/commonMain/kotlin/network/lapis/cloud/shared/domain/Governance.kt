package network.lapis.cloud.shared.domain

import dev.kilua.rpc.types.Decimal
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.Serializable

/**
 * [GENERAL_ASSEMBLY] added in V0.2.2 (Motionsverwaltung) to model the general assembly as a
 * singleton [CommitteeDto] rather than inventing a second, parallel "target kind" axis alongside
 * Committee -- see [MotionDto] KDoc and `GovernanceService.computeQuorum`'s branch on this type.
 */
@Serializable
enum class CommitteeType { EXECUTIVE_BOARD, WORKING_GROUP, COMMISSION, OTHER, GENERAL_ASSEMBLY }

/**
 * Role *within* a [CommitteeDto] — distinct from [AccountRole], the system-wide login role. A
 * person can be [AccountRole.MEMBER] system-wide but [CHAIR] of the Working Group IT.
 *
 * [GENERAL_SECRETARY]/[MANAGING_DIRECTOR]/[PRESS_SPOKESPERSON] added in the "committee-role-titles"
 * wave to cover further Vorstand titles common in German parties/Vereine, beyond the original three
 * leadership seats (CHAIR/DEPUTY_CHAIR/SECRETARY). See [rank]/[COMMITTEE_LEADERSHIP_ROLES]/
 * [COMMITTEE_RECORDING_ROLES]/[SINGLE_HOLDER_COMMITTEE_ROLES] below for how each new role slots into
 * the two existing authorization predicates (`canManageCommittee`/`canRecordForMeeting`) and the
 * single-holder-seat rule -- no new authorization semantics were introduced, only new placements
 * within the two that already existed. This remains a fixed Kotlin enum, not a runtime-editable
 * catalog -- a new role still requires a code change + release (see project decision, "committee-
 * role-titles" wave KDoc/plan).
 *
 * [TREASURER] (German label "Finanzvorstand") added in the "board-position-treasurer" wave. It is a
 * pure seat/title: it grants NO access right and is in neither [COMMITTEE_LEADERSHIP_ROLES] nor
 * [COMMITTEE_RECORDING_ROLES]. It has nothing to do with [AccountRole.TREASURER], the system-wide
 * login role -- always qualify the enum when both are in scope.
 */
@Serializable
enum class CommitteeRole {
    CHAIR,
    DEPUTY_CHAIR,
    SECRETARY,
    MEMBER,
    ASSESSOR,
    GENERAL_SECRETARY,
    PRESS_SPOKESPERSON,
    MANAGING_DIRECTOR,
    TREASURER,
}

/**
 * Display/dropdown sort order for [CommitteeRole] -- lower ranks first. Deliberately NOT the enum's
 * own [CommitteeRole.ordinal]/declaration order: new roles are always appended at the end of the
 * enum (persistence is by name via `enumerationByName`, never by ordinal, so appending is safe), but
 * their natural DISPLAY position is interleaved with the pre-existing roles (e.g.
 * [CommitteeRole.GENERAL_SECRETARY] ranks right after [CommitteeRole.DEPUTY_CHAIR], not at the very
 * end). [network.lapis.cloud.server.routes.PublicTransparencyReader]'s public board ordering uses
 * this single source instead of its own now-removed `boardRolePriority` map.
 */
val CommitteeRole.rank: Int
    get() =
        when (this) {
            CommitteeRole.CHAIR -> 0
            CommitteeRole.DEPUTY_CHAIR -> 1
            CommitteeRole.GENERAL_SECRETARY -> 2
            CommitteeRole.MANAGING_DIRECTOR -> 3
            CommitteeRole.TREASURER -> 4
            CommitteeRole.SECRETARY -> 5
            CommitteeRole.PRESS_SPOKESPERSON -> 6
            CommitteeRole.ASSESSOR -> 7
            CommitteeRole.MEMBER -> 8
        }

/**
 * Mirrors `GovernanceAuthorization.canManageCommittee`'s role set -- CHAIR/DEPUTY_CHAIR-equivalent
 * leadership. [CommitteeRole.GENERAL_SECRETARY] joins this tier (operative leadership alongside the
 * chair, CDU/FDP/SPD-style Generalsekretär precedent) -- [CommitteeRole.MANAGING_DIRECTOR] does
 * NOT (operative §26 BGB representation power, but not sitting-leadership/Beschlussfeststellung
 * authority).
 */
val COMMITTEE_LEADERSHIP_ROLES: Set<CommitteeRole> =
    setOf(CommitteeRole.CHAIR, CommitteeRole.DEPUTY_CHAIR, CommitteeRole.GENERAL_SECRETARY)

/**
 * Mirrors `GovernanceAuthorization.canRecordForMeeting`'s role set -- [COMMITTEE_LEADERSHIP_ROLES]
 * plus [CommitteeRole.SECRETARY] and, new in this wave, [CommitteeRole.MANAGING_DIRECTOR] (Schrift-
 * führer-equivalent recording/attendance authority, not full sitting-leadership).
 */
val COMMITTEE_RECORDING_ROLES: Set<CommitteeRole> =
    COMMITTEE_LEADERSHIP_ROLES + setOf(CommitteeRole.SECRETARY, CommitteeRole.MANAGING_DIRECTOR)

/**
 * [CommitteeRole]s that can only be held by one member at a time -- named seats, as opposed to
 * MEMBER/ASSESSOR which are ordinary board seats several people hold concurrently. All the later
 * roles (incl. [CommitteeRole.TREASURER]) are single-holder seats too, including [CommitteeRole.PRESS_SPOKESPERSON]
 * (unprivileged, but still an individual office -- no Verein/Partei seats two Pressesprecher at
 * once). Single source for the server-side `BoardMembershipEvents` displaced-incumbent check and its
 * client-side, purely-informational mirror in `BoardMembershipScreen`.
 */
val SINGLE_HOLDER_COMMITTEE_ROLES: Set<CommitteeRole> =
    setOf(
        CommitteeRole.CHAIR,
        CommitteeRole.DEPUTY_CHAIR,
        CommitteeRole.SECRETARY,
        CommitteeRole.GENERAL_SECRETARY,
        CommitteeRole.PRESS_SPOKESPERSON,
        CommitteeRole.MANAGING_DIRECTOR,
        CommitteeRole.TREASURER,
    )

@Serializable
enum class MeetingFormat { IN_PERSON, ONLINE, HYBRID }

@Serializable
enum class MeetingStatus { PLANNED, HELD, CANCELLED }

/** V1.9.372 -- kind of a meeting series. Only the ordinary Sitzung exists for now. */
@Serializable
enum class MeetingSeriesKind { ORDINARY, }

/** V1.9.372 -- ACTIVE plans new Sitzungen, PAUSED does not, ENDED is final. */
@Serializable
enum class MeetingSeriesStatus { ACTIVE, PAUSED, ENDED }

/** V1.9.372 -- how a Sitzung came into being: by hand or by the series planner. */
@Serializable
enum class MeetingCreationTrigger {
    MANUAL,
    TURNUS,
    NEXT_MEETING_DECISION,
    POSTPONEMENT,
    QUORUM_FAILED,
    REPLACEMENT,
    MINORITY_REQUEST,
}

/** V1.9.375 -- kind of an agenda item: a normal one, the "next meeting" decision, or the system-created term election preparation. */
@Serializable
enum class AgendaItemKind {
    REGULAR,
    NEXT_MEETING,
    ELECTION_PREP,

    /** V1.9.386 -- the "Sonstiges (ohne Beschlüsse)" item: always the LAST item of a Sitzung, no motions and no resolutions. */
    OTHER_BUSINESS,
}

/** V1.9.375 -- what an adopted NEXT_MEETING decision did. */
@Serializable
enum class NextMeetingOutcome { CREATED, MOVED, SKIPPED_INVITED }

/** V1.9.375 -- why a Sitzung is replaced by a new one (maps onto the creation trigger of the new Sitzung). */
@Serializable
enum class MeetingReplacementReason { REPLACEMENT, POSTPONEMENT, QUORUM_FAILED }

/** V1.9.375 -- lifecycle of a minority request to convene a Sitzung. */
@Serializable
enum class MinorityRequestStatus { OPEN, REACHED, FULFILLED, EXPIRED, WITHDRAWN }

/** V1.9.372 -- how the invitation of a Sitzung was sent (recorded by hand). */
@Serializable
enum class MeetingInvitationChannel { PDF, POST, EMAIL, OTHER }

@Serializable
enum class AttendanceStatus {
    PRESENT,
    EXCUSED,
    UNEXCUSED,
    REPRESENTED,

    /** V1.9.236 -- a person outside the electorate who sits in on the Sitzung. Never counted by the quorum. Appended LAST. */
    GUEST,
}

@Serializable
enum class ResolutionStatus { ADOPTED, REJECTED, POSTPONED }

/**
 * Meritokratische Voteen (V0.2.3): distinguishes the pre-existing Committee-Quorum
 * resolution book (V0.2.1/V0.2.2, headcount-driven Ja/Nein/Enthaltung tally) from the new
 * Vickrey-basket-auction path (LTR-weighted, see [VoteDto]). [COMMITTEE_QUORUM] stays the DB
 * default so every pre-existing [ResolutionDto] row and `recordResolution`/`resolveMotion` call site
 * is unaffected by this wave.
 *
 * Demokratische Electionen (V0.2.4) add [DEMOCRATIC]: a one-person-one-vote Election
 * ([network.lapis.cloud.shared.domain.ElectionDto]) resolved by `ElectionService.tally`, tagged
 * alongside [MERITOCRATIC] as a third resolution path into the same resolution book.
 *
 * Systemic Consensus (V0.2.5) adds [SYSTEMIC_CONSENSUS]: a lowest-cumulative-resistance
 * SystemicConsensus ([network.lapis.cloud.shared.domain.SystemicConsensusDto]) resolved by
 * `SystemicConsensusService.evaluate`, written only when
 * [network.lapis.cloud.shared.domain.SystemicConsensusBindingness.BINDING] — a
 * [network.lapis.cloud.shared.domain.SystemicConsensusBindingness.ADVISORY] SystemicConsensus never writes a
 * Resolution at all (purely advisory).
 */
@Serializable
enum class ResolutionMode { COMMITTEE_QUORUM, MERITOCRATIC, DEMOCRATIC, SYSTEMIC_CONSENSUS, WRITTEN_RESOLUTION }

/**
 * Welle V1.9.112 -- how the members of a committee are determined. [MANUAL]: explicit seat rows (the behaviour up to V1.9.111).
 * [RULE]: derived from a [network.lapis.cloud.shared.domain.rules.MemberRule] at the moment it is asked for; such a committee never has
 * seat rows. Not available for the General Assembly and the executive board.
 */
@Serializable
enum class CommitteeMembershipMode { MANUAL, RULE }

/** Welle V1.9.112 -- why the mode of a committee cannot be changed right now (see [CommitteeModeChangeImpactDto]). */
@Serializable
enum class CommitteeModeChangeBlock { MEETING_IN_PROGRESS, OPEN_DECISION, ELECTION_TARGETS_COMMITTEE, REFERENCED_BY_RULE, TYPE_NOT_ALLOWED }

/** Welle V1.9.112 -- what switching a committee to [targetMode] would do: the open seats that would end, and why it is blocked (if so). */
@Serializable
data class CommitteeModeChangeImpactDto(
    val openSeats: Int,
    val blocked: CommitteeModeChangeBlock? = null,
)

/** Welle V1.9.112 -- the live preview of a committee rule: a number, never a name. */
@Serializable
data class CommitteeRulePreviewDto(
    val eligible: Int,
)

/**
 * Welle V1.9.112 -- why a committee seat ended automatically. The first four names are identical to the member statuses that end a seat
 * (`MemberStatusSets.COMMITTEE_SEAT_ENDING`), so stored values and JSON of existing data stay unchanged; [RULE_MODE] marks a seat that
 * ended because the board switched the committee to rule-based membership.
 */
@Serializable
enum class CommitteeSeatAutoEndReason { WITHDRAWN, REJECTED, DECEASED, DONOR, RULE_MODE }

@Serializable
data class CommitteeDto(
    val id: String,
    val name: String,
    val type: CommitteeType,
    val description: String,
    val active: Boolean,
    val quorumPercent: Int,
    val createdAt: LocalDateTime,
    /** Welle V1.9.112 -- [CommitteeMembershipMode.MANUAL] for every committee that existed before. */
    val membershipMode: CommitteeMembershipMode = CommitteeMembershipMode.MANUAL,
    /** Welle V1.9.112 -- the canonical rule of a [CommitteeMembershipMode.RULE] committee; only ever filled for BOARD/ADMIN callers. */
    val ruleJson: String? = null,
    /** V1.9.386 -- whether new Sitzungen of this committee get the "Sonstiges" item by default. */
    val otherBusinessDefault: Boolean = true,
    /** V1.9.402 -- decision-path settings, see [CommitteeDecisionSettingsInput]. */
    val proxyEnabled: Boolean = false,
    val proxyMaxPerHolder: Int = 1,
    val proxyAdmission: ProxyAdmissionMode = ProxyAdmissionMode.PER_MEETING,
    val writtenResolutionEnabled: Boolean = false,
    val writtenResolutionDefaultRule: WrittenResolutionRule = WrittenResolutionRule.UNANIMOUS_CONSENT,
    val writtenResolutionDefaultMajority: WrittenResolutionMajority? = null,
)

@Serializable
data class CommitteeInput(
    val name: String,
    val type: CommitteeType,
    val description: String,
    val quorumPercent: Int = 50,
    val active: Boolean = true,
    /** Welle V1.9.112 -- evaluated by `createCommittee` ONLY; `updateCommittee` ignores it (the mode changes via `setCommitteeMembershipRule`). */
    val membershipMode: CommitteeMembershipMode = CommitteeMembershipMode.MANUAL,
    /** Welle V1.9.112 -- the rule of a [CommitteeMembershipMode.RULE] committee at creation (ignored by `updateCommittee`). */
    val ruleJson: String? = null,
    /** V1.9.386 -- `createCommittee`: null means true; `updateCommittee`: null means "unchanged". */
    val otherBusinessDefault: Boolean? = null,
)

@Serializable
data class CommitteeMembershipDto(
    val id: String,
    val committeeId: String,
    val memberId: String,
    val memberDisplayName: String,
    val role: CommitteeRole,
    val since: LocalDate,
    val until: LocalDate?,
    /**
     * Welle V1.9.102 -- the member status whose change ended this seat AUTOMATICALLY, or null (never ended automatically, or ended/re-ended
     * by hand). Only ever filled for BOARD/ADMIN callers; for everybody else the server sends null (DECEASED/DONOR are personal data).
     */
    val autoEndReason: CommitteeSeatAutoEndReason? = null,
)

/** Welle V1.9.102 -- one committee seat ended automatically by a member status change (see [CommitteeAutoEndNoticeDto]). */
@Serializable
data class CommitteeAutoEndEntryDto(
    val committeeId: String,
    val committeeName: String,
    val membershipId: String,
    val memberId: String,
    val memberDisplayName: String,
    val role: CommitteeRole,
    val since: LocalDate,
    val until: LocalDate,
    val reason: CommitteeSeatAutoEndReason,
)

/** Welle V1.9.102 -- an active executive board without any currently eligible CHAIR. Computed on every call, never stored. */
@Serializable
data class VacantMandatoryRoleDto(
    val committeeId: String,
    val committeeName: String,
    val role: CommitteeRole,
)

/**
 * Welle V1.9.102 -- a still-open committee seat of a person whose CURRENT member status is one of
 * `MemberStatusSets.COMMITTEE_SEAT_ENDING` (legacy data from before the automatic end existed). Read-only: the board cleans these up by hand.
 */
@Serializable
data class CommitteeOpenSeatDto(
    val committeeId: String,
    val committeeName: String,
    val membershipId: String,
    val memberId: String,
    val memberDisplayName: String,
    val role: CommitteeRole,
    val since: LocalDate,
    val until: LocalDate?,
    val memberStatus: MemberStatus,
)

/** Welle V1.9.102 -- the board notice of [network.lapis.cloud.shared.rpc.IGovernanceService.getCommitteeAutoEndNotice]. */
@Serializable
data class CommitteeAutoEndNoticeDto(
    val recentAutoEnds: List<CommitteeAutoEndEntryDto>,
    val vacantMandatoryRoles: List<VacantMandatoryRoleDto>,
    val openSeatsWithoutMembership: List<CommitteeOpenSeatDto>,
    /** V1.9.103: seats an election started or ended (see [CommitteeSeatChangeKind]); the status-change ends stay in [recentAutoEnds]. */
    val electionSeatChanges: List<CommitteeElectionSeatChangeDto> = emptyList(),
)

/** Welle V1.9.103 -- what changed a seat. [STATUS_CHANGE] is listed for completeness; those entries live in `recentAutoEnds`. */
@Serializable
enum class CommitteeSeatChangeKind { STATUS_CHANGE, ELECTION_SEATED, ELECTION_ENDED }

/** Welle V1.9.103 -- one seat started or ended by an election tally, for the board notice. [kind] is ELECTION_SEATED or ELECTION_ENDED. */
@Serializable
data class CommitteeElectionSeatChangeDto(
    val kind: CommitteeSeatChangeKind,
    val electionId: String,
    val committeeId: String,
    val committeeName: String,
    val membershipId: String,
    val memberId: String,
    val memberDisplayName: String,
    val role: CommitteeRole,
    val effectiveOn: LocalDate,
)

@Serializable
data class CommitteeMembershipInput(
    val memberId: String,
    val role: CommitteeRole,
    val since: LocalDate,
)

@Serializable
data class MeetingDto(
    val id: String,
    val committeeId: String,
    val committeeName: String,
    val title: String,
    val scheduledAt: LocalDateTime,
    val location: String?,
    val format: MeetingFormat,
    val status: MeetingStatus,
    val calledById: String?,
    val calledByDisplayName: String?,
    val calledAt: LocalDateTime?,
    val chairMemberId: String?,
    val chairDisplayName: String?,
    val minuteTakerMemberId: String?,
    val minuteTakerDisplayName: String?,
    val protocolDocumentId: String?,
    val createdAt: LocalDateTime,
    /** V1.9.227 -- the Veranstaltung announcing this Sitzung (1:1, optional). Filled only by the authenticated governance RPC, never by the public API. */
    val linkedEvent: LinkedEventRef? = null,
    /** V1.9.372 -- the meeting series this Sitzung belongs to (null for a manual single Sitzung) and its slot (wall clock of the instance zone). */
    val seriesId: String? = null,
    val seriesSlot: LocalDateTime? = null,
    val creationTrigger: MeetingCreationTrigger? = null,
    val previousMeetingId: String? = null,
    /** V1.9.372 -- last day on which the invitation has to be sent (series Sitzungen with a notice period). */
    val noticeDeadline: LocalDate? = null,
    val invitationReminderSentAt: LocalDateTime? = null,
    val invitationConfirmedAt: LocalDateTime? = null,
    val invitationConfirmedById: String? = null,
    val invitationChannel: MeetingInvitationChannel? = null,
    val invitationSentOn: LocalDate? = null,
    /** V1.9.375 -- the Sitzung this one replaces (postponement, failed quorum, replacement); `null` otherwise. */
    val replacesMeetingId: String? = null,
    /** V1.9.375 -- a repeat Sitzung after a failed quorum with the statute's lowered quorum; the notice must be confirmed before it is invited. */
    val quorumRelief: Boolean = false,
    val quorumReliefNoticeConfirmedAt: LocalDateTime? = null,
    /** V1.9.376 -- last day (inclusive) on which a main motion may be scheduled for this Sitzung; frozen when it was created. `null` = no motion deadline. */
    val motionDeadline: LocalDate? = null,
    /** V1.9.376 -- [motionDeadline] has passed today (instance zone); computed by the server so the client needs no zone logic. */
    val motionDeadlinePassed: Boolean = false,
)

/**
 * V1.9.227 -- the Veranstaltung announcing a Sitzung. For a caller who may not open it (a DRAFT, non-manager) [title] is the neutral
 * placeholder and [canOpen] is `false`. [difference] is server-computed.
 */
@Serializable
data class LinkedEventRef(
    val eventId: String,
    val title: String,
    val status: EventStatus,
    val startsAt: LocalDateTime,
    val endsAt: LocalDateTime,
    val locationText: String?,
    val onlineKind: EventOnlineKind,
    val canOpen: Boolean,
    val difference: MeetingEventDifference? = null,
    /** V1.9.229 -- the caller may publish this DRAFT (MEMBERS_ONLY) event: BOARD/ADMIN, or an officer of this Sitzung's committee. */
    val canPublish: Boolean = false,
)

/** V1.9.227 -- where a Sitzung and its Veranstaltung disagree; [alignable] iff the event may be set to the Sitzung's date and place AND the caller may do it (BOARD/ADMIN, or -- for a not yet public event -- an officer of the Sitzung's committee). */
@Serializable
data class MeetingEventDifference(
    val startsAtDiffers: Boolean,
    val locationDiffers: Boolean,
    val onlineDiffers: Boolean,
    val alignable: Boolean,
)

@Serializable
data class MeetingInput(
    val committeeId: String,
    val title: String,
    val scheduledAt: LocalDateTime,
    val location: String?,
    val format: MeetingFormat,
    val chairMemberId: String? = null,
    val minuteTakerMemberId: String? = null,
    /** V1.9.386 -- the earlier, not cancelled Sitzung of the same committee this one follows; `null` = none. */
    val previousMeetingId: String? = null,
    /** V1.9.386 -- adds the "Sonstiges" item. The wire default is false (existing callers keep their agenda); the UI sends its checkbox explicitly. */
    val addOtherBusinessItem: Boolean = false,
    /** V1.9.386 -- when set, the new Sitzung gets a "next meeting" item with this proposed date. */
    val nextMeetingProposedAt: LocalDateTime? = null,
)

/** V1.9.386 -- a link to another Sitzung of the chain (previous / next). */
@Serializable
data class MeetingLinkDto(
    val id: String,
    val title: String,
    val scheduledAt: LocalDateTime,
)

@Serializable
data class AgendaItemDto(
    val id: String,
    val meetingId: String,
    val position: Int,
    val title: String,
    val description: String?,
    val presenterMemberId: String?,
    val presenterDisplayName: String?,
    /** V1.9.240 -- set only on the "approve the Protokoll of the last Sitzung" item; `null` on every other item. */
    val protocolApproval: ProtocolApprovalDto? = null,
    /**
     * V1.9.377 -- the files attached to this item. Filled ONLY by `getMeetingDetail` and only for active organization members; empty
     * everywhere else (Protokoll draft, `addAgendaItem`, guests): the Protokoll snapshot and its hash never carry attachments.
     */
    val attachments: List<AgendaItemAttachmentDto> = emptyList(),
    /** V1.9.386 */
    val kind: AgendaItemKind = AgendaItemKind.REGULAR,
    val nextMeetingAt: LocalDateTime? = null,
    val nextMeetingOutcome: NextMeetingOutcome? = null,
    val nextMeetingResultId: String? = null,
)

@Serializable
data class AgendaItemInput(
    val position: Int,
    val title: String,
    val description: String? = null,
    val presenterMemberId: String? = null,
)

@Serializable
data class AttendanceDto(
    val id: String,
    val meetingId: String,
    val memberId: String,
    val memberDisplayName: String,
    val status: AttendanceStatus,
    val representedByMemberId: String?,
    val representedByDisplayName: String?,
    val note: String?,
    val recordedAt: LocalDateTime,
)

@Serializable
data class AttendanceInput(
    val memberId: String,
    val status: AttendanceStatus,
    val representedByMemberId: String? = null,
    val note: String? = null,
)

@Serializable
data class QuorumResultDto(
    val meetingId: String,
    val eligibleMemberCount: Int,
    val presentCount: Int,
    val requiredCount: Int,
    val quorumPercent: Int,
    val met: Boolean,
    /** Welle V1.9.112 -- true when [eligibleMemberCount] comes from the electorate frozen at the start of the first vote of the meeting. */
    val frozen: Boolean = false,
    /** V1.9.402 -- applying voting proxies counted into [presentCount] (0 for a committee without the function). */
    val proxyCount: Int = 0,
    /** V1.9.402 -- [presentCount] without the proxies. */
    val personsPresent: Int = presentCount,
    /** V1.9.402 -- true when entries "represented" were left out because the committee counts voting proxies instead. */
    val representedExcluded: Boolean = false,
)

@Serializable
data class ResolutionDto(
    val id: String,
    /** `null` exactly for a written resolution ([writtenResolutionId] is set then). */
    val meetingId: String?,
    val agendaItemId: String?,
    val number: String,
    val title: String,
    val text: String,
    val votesYes: Int,
    val votesNo: Int,
    val votesAbstain: Int,
    val quorumMet: Boolean,
    val status: ResolutionStatus,
    val decidedAt: LocalDateTime,
    val recordedById: String,
    val recordedByDisplayName: String,
    // Meritokratische Voteen (V0.2.3). Defaults keep every existing call site (that builds
    // a ResolutionDto without naming these two params) source-compatible.
    val resolutionMode: ResolutionMode = ResolutionMode.COMMITTEE_QUORUM,
    val voteId: String? = null,
    // Demokratische Electionen (V0.2.4). Same source-compatible default as voteId above.
    val electionId: String? = null,
    // Systemic Consensus (V0.2.5). Same source-compatible default as voteId/electionId
    // above. Always null for a SystemicConsensusBindingness.ADVISORY SystemicConsensus -- see [ResolutionMode
    // .SYSTEMIC_CONSENSUS] KDoc.
    val systemicConsensusId: String? = null,
    /**
     * V1.9.53: `true` iff this resolution stems from a secret election with fewer than
     * [DisclosureRules.MIN_ANONYMOUS_RESPONSES] ballots. [votesYes]/[votesNo]/[votesAbstain] are then `0` and mean
     * "not disclosed" -- never evaluate them without this flag.
     */
    val figuresWithheld: Boolean = false,
    /** V1.9.402 -- set exactly when [resolutionMode] is [ResolutionMode.WRITTEN_RESOLUTION]. */
    val writtenResolutionId: String? = null,
    /** V1.9.402 -- how many of the votes were carried by proxy; `null` when the committee has no voting proxy. */
    val proxyVoteCount: Int? = null,
)

@Serializable
data class ResolutionInput(
    val agendaItemId: String? = null,
    val title: String,
    val text: String,
    val votesYes: Int,
    val votesNo: Int,
    val votesAbstain: Int,
    val status: ResolutionStatus,
)

@Serializable
data class MeetingDetailDto(
    val meeting: MeetingDto,
    val agenda: List<AgendaItemDto>,
    val attendance: List<AttendanceDto>,
    val resolutions: List<ResolutionDto>,
    /** V1.9.241 -- `null` exactly when [attendanceVisible] is false (the caller has no role in the Sitzung). */
    val quorum: QuorumResultDto?,
    /** V1.9.241 -- false: attendance and quorum are withheld (empty / null); only people with a role in the Sitzung see them. */
    val attendanceVisible: Boolean = true,
    /**
     * V1.9.377 -- true when the Sitzung is held or its Protokoll is established: agenda attachments can no longer be added or removed.
     * A display hint only; the server decides on every upload and delete.
     */
    val attachmentsLocked: Boolean = false,
    /** V1.9.386 -- the chain links (same committee only); `null` when none or not visible. */
    val previousMeeting: MeetingLinkDto? = null,
    val nextMeeting: MeetingLinkDto? = null,
    /** V1.9.386 -- display hints only; the server decides on every call. */
    val canAddNextMeetingItem: Boolean = false,
    val canAppendOtherBusiness: Boolean = false,
    /**
     * V1.9.387 -- true exactly when the caller is the chair or the minute taker of this Sitzung (the only people who may use preparation notes).
     * A display hint only; says nothing about whether a note exists. The server decides on every call.
     */
    val canUsePreparationNotes: Boolean = false,
)

/**
 * Structured template a client (or a later PDF/Serienbrief engine, see roadmap) renders — no
 * markdown/PDF generation happens in this wave, avoiding duplicate work with the planned
 * Serienbrief-/PDF-Engine (V0.4).
 */
@Serializable
data class ProtocolDraftDto(
    val meeting: MeetingDto,
    val attendance: List<AttendanceDto>,
    val agenda: List<AgendaItemDto>,
    val resolutions: List<ResolutionDto>,
    val quorum: QuorumResultDto,
    val generatedAt: LocalDateTime,
    /** V1.9.402 -- voting proxies declared for the meeting. */
    val proxies: List<ProtocolProxyDto> = emptyList(),
)

/**
 * Motionsverwaltung (V0.2.2): pre-meeting motion submission targeting either a specific
 * [CommitteeDto] or the [CommitteeType.GENERAL_ASSEMBLY] singleton Committee. Lifecycle:
 * [MotionStatus.SUBMITTED] -> [MotionStatus.REVIEWED] | [MotionStatus.REJECTED_PRELIMINARY]
 * (`reviewMotion`) -> [MotionStatus.SCHEDULED] (`scheduleMotion`, also reachable again from
 * [MotionStatus.POSTPONED] to support rescheduling) -> [MotionStatus.RESOLVED] |
 * [MotionStatus.REJECTED] | [MotionStatus.POSTPONED] (`resolveMotion`, mapped 1:1 from the
 * resulting [ResolutionStatus]) | [MotionStatus.WITHDRAWN] (`withdrawMotion`, only while
 * [MotionStatus.SUBMITTED] unless performed by Committee leadership/BOARD/ADMIN).
 */
@Serializable
enum class MotionStatus {
    SUBMITTED,
    REVIEWED,
    REJECTED_PRELIMINARY,
    SCHEDULED,
    RESOLVED,
    REJECTED,
    POSTPONED,
    WITHDRAWN,
}

@Serializable
enum class MotionReviewDecision { ACCEPT, REJECT }

/**
 * `text` is the motion text as originally submitted and is NEVER mutated after submission -- the
 * historical/audit record of what was proposed. [effectiveText] (`currentText ?: text`) is what
 * actually becomes [ResolutionDto.text] verbatim when this Motion is itself resolved
 * (`GovernanceService.resolveMotion`/`closeVote`, and -- V0.2.6 soundness extension, see below --
 * `ElectionService.tally`/`SystemicConsensusService.evaluate` too).
 *
 * Änderungsantrag / amendment support (V0.2.6, closing a gap explicitly named in this project's
 * original requirements but left unbuilt through V0.2.2-V0.2.5): [amendsMotionId] null means an
 * ordinary main motion; non-null means this row IS an amendment targeting that main Motion.
 * Amendments reuse the exact same [MotionStatus] lifecycle as an ordinary motion (submit/review/
 * schedule/resolve/withdraw) -- no separate lighter-weight state machine -- because the same
 * committee-leadership due diligence applies to an amendment as to any other motion, and reuse
 * keeps this Standard-CRUD-artig rather than a Robert's-Rules-of-Order engine.
 *
 * Deliberate simplifications (explicitly scoped down, not silently under-built -- mirrors how
 * V0.8.3's Trust-Anchor wave explicitly scoped a complex real-world spec to a single-level
 * subset):
 * - **Full-text replacement, not diff/patch.** An amendment proposes its own complete replacement
 *   [text] for the main motion -- no partial/line-level edit mechanic.
 * - **An amendment must be scheduled onto the EXACT SAME Meeting AND AgendaItem as its target
 *   main motion** (`GovernanceService.scheduleMotion`, enforced server-side, reuses the target's
 *   own AgendaItem row rather than creating a second one).
 * - **Ordering: amendments must resolve before their target main motion.** `resolveMotion`/
 *   `closeVote` (and, for full soundness across every path that can finalize a scheduled Motion,
 *   `ElectionService.tally`/`SystemicConsensusService.evaluate` too) reject with
 *   `ConflictException` while any amendment targeting that main motion is still
 *   SUBMITTED/REVIEWED/SCHEDULED/POSTPONED.
 * - **Adoption**: an amendment resolved [ResolutionStatus.ADOPTED] copies its own [text] into its
 *   target main motion's [currentText]. The main motion's own later resolution uses
 *   [effectiveText], not [text].
 * - **Multiple competing amendments are NOT ranked** ("weitestgehender Antrag zuerst" and similar
 *   real Geschäftsordnung precedence rules are deliberately unimplemented). Each ADOPTED
 *   amendment sequentially overwrites [currentText] -- "last-adopted-wins".
 * - **No amendments-of-amendments** -- `submitMotion` rejects an [amendsMotionId] that itself
 *   already has a non-null `amendsMotionId` (flat, one-level structure only).
 * - **A withdrawn/preliminarily-rejected main motion moots its own pending amendments** --
 *   `withdrawMotion`/`reviewMotion(REJECT)` auto-transition any still-non-terminal amendment to
 *   [MotionStatus.WITHDRAWN]. [MotionStatus.POSTPONED] does NOT cascade -- the main motion is
 *   still alive and will be rescheduled, so its amendments correctly stay pending too.
 */
@Serializable
data class MotionDto(
    val id: String,
    val targetCommitteeId: String,
    val targetCommitteeName: String,
    val targetCommitteeType: CommitteeType,
    val title: String,
    val rationale: String,
    val text: String,
    val submitterMemberId: String,
    val submitterDisplayName: String,
    val status: MotionStatus,
    val submittedAt: LocalDateTime,
    val reviewedById: String?,
    val reviewedByDisplayName: String?,
    val reviewedAt: LocalDateTime?,
    val reviewNote: String?,
    val meetingId: String?,
    val agendaItemId: String?,
    val resolutionId: String?,
    // Änderungsantrag (V0.2.6). Null = ordinary main motion; non-null = this row IS an amendment
    // targeting that main Motion's id. See KDoc above for the full mechanic.
    val amendsMotionId: String? = null,
    // Current, possibly-amended working text -- null while unamended. Prefer [effectiveText].
    val currentText: String? = null,
    // Convenience: currentText ?: text -- what resolveMotion/closeVote/ElectionService.tally/
    // SystemicConsensusService.evaluate actually copy into the resulting Resolution. Always populated.
    val effectiveText: String = text,
    // V1.9.369 -- files attached when the motion was submitted, upload order; empty for every motion without. Always the LAST field.
    val attachments: List<MotionAttachmentDto> = emptyList(),
    /** V1.9.376 -- the reason this motion was scheduled as an urgent motion after the motion deadline; `null` for a regular scheduling. A procedural note, never rendered as HTML. */
    val scheduledUrgentReason: String? = null,
)

/** V1.9.369 -- one file attached to a motion. Download via `GET /api/motions/attachments/{id}/download` (only the id travels). */
@Serializable
data class MotionAttachmentDto(
    override val id: String,
    override val fileName: String,
    override val mimeType: String,
    override val sizeBytes: Long,
) : AttachmentFileView

/** V1.9.377 -- one file attached to an agenda item. Download via `GET /api/meetings/agenda-attachments/{id}/download` (only the id travels). */
@Serializable
data class AgendaItemAttachmentDto(
    override val id: String,
    override val fileName: String,
    override val mimeType: String,
    override val sizeBytes: Long,
) : AttachmentFileView

@Serializable
data class MotionInput(
    val targetCommitteeId: String,
    val title: String,
    val rationale: String,
    val text: String,
    // Änderungsantrag (V0.2.6): non-null submits this Motion as an amendment targeting the named
    // main Motion instead of an ordinary motion. See MotionDto KDoc.
    val amendsMotionId: String? = null,
)

@Serializable
data class MotionResolutionInput(
    val votesYes: Int,
    val votesNo: Int,
    val votesAbstain: Int,
    val status: ResolutionStatus,
)

/**
 * Meritokratische Voteen (V0.2.3): lifecycle of an eBay/Vickrey basket auction opened on a
 * [MotionStatus.SCHEDULED] Motion. [OPEN] -> [CLOSED] (`GovernanceService.closeVote`,
 * runs the Vickrey settlement and creates a [ResolutionDto] with
 * [ResolutionMode.MERITOCRATIC]) | [ABORTED] (`abortVote`, no settlement, no
 * Resolution). Exactly one non-[ABORTED] Vote may exist per Motion at a time — see
 * `GovernanceService.openVote`.
 */
@Serializable
enum class VoteStatus { OPEN, CLOSED, ABORTED }

/**
 * A basket (`vote_option`). [basketTotalLtr] is computed server-side from this option's
 * ballots (never stored, never trusted from a client), see
 * `network.lapis.cloud.server.rpc.GovernanceService`.
 */
@Serializable
data class VoteOptionDto(
    val id: String,
    val voteId: String,
    val label: String,
    val position: Int,
    val basketTotalLtr: Decimal,
)

/**
 * The vote itself. `winnerOptionId`/`secondPriceLtr` are null while [status] is [VoteStatus
 * .OPEN], and both stay null even after close if the top two baskets tied (see
 * `network.lapis.cloud.server.rpc.VoteSettlement` KDoc for the tie rule) — a tied vote
 * produces no winner, no charges, and resolves its Motion to [MotionStatus.POSTPONED].
 */
@Serializable
data class VoteDto(
    val id: String,
    val motionId: String,
    val meetingId: String,
    val title: String,
    val status: VoteStatus,
    val options: List<VoteOptionDto>,
    val winnerOptionId: String?,
    val secondPriceLtr: Decimal?,
    val openedById: String,
    val openedByDisplayName: String,
    val openedAt: LocalDateTime,
    val closedAt: LocalDateTime?,
    val resolutionId: String?,
    /** V1.9.396 -- voting deadline, wall-clock time in the organization zone (class B); `null` = no deadline. */
    val closesAt: LocalDateTime? = null,
)

/**
 * The per-member ballot (`vote_ballot`). [settledLtr] is null while the Vote is
 * [VoteStatus.OPEN] and computed once at close — 0 for a losing ballot, never null once
 * settled.
 */
@Serializable
data class VoteBallotDto(
    val id: String,
    val voteId: String,
    val optionId: String,
    val memberId: String,
    val memberDisplayName: String,
    val stakeLtr: Decimal,
    val settledLtr: Decimal?,
    val castAt: LocalDateTime,
)

/** Two options ("YES"/"NO") by default; ordering follows list order, `position` 0-based. */
@Serializable
data class VoteOpenInput(
    val motionId: String,
    val optionLabels: List<String> = listOf("YES", "NO"),
    /** V1.9.396 -- voting deadline, wall-clock time in the organization zone (class B); `null` = no deadline. */
    val closesAt: LocalDateTime? = null,
)

@Serializable
data class VoteBallotInput(
    val voteId: String,
    val optionId: String,
    val stakeLtr: Decimal,
    /**
     * V1.9.27: when `true` and the caller already holds a ballot on this vote, the server throws
     * `ConflictException` instead of treating the call as a recast (option + stake replaced). The
     * conference room sets it so a stale card can never silently overwrite an existing bid.
     */
    val createOnly: Boolean = false,
)

/**
 * V1.9.101 -- minimal person pick for the remote member search: id and display name ONLY, so the
 * search cannot be used to harvest contact data.
 */
@Serializable
data class MemberPickDto(
    val id: String,
    val displayName: String,
)

/** One page of [MemberPickDto]; deliberately carries no total count, only [hasMore]. */
@Serializable
data class MemberPickPageDto(
    val items: List<MemberPickDto>,
    val hasMore: Boolean,
)

/** V1.9.101 -- bounds of `IGovernanceService.searchCommitteeCandidates` (server is authoritative). */
object CommitteeCandidateSearch {
    const val MIN_QUERY_LENGTH = 2
    const val MAX_QUERY_LENGTH = 64
    const val PAGE_SIZE = 20

    /** Pages 0..9 => at most 200 hits per query. */
    const val MAX_PAGE = 9
}

/** Mirror of `MailmergeRoutes.MAX_INVITATION_RECIPIENTS` (client convenience; the server stays authoritative). */
const val MAX_INVITATION_PDF_PART_SIZE = 1_000

/** Mirror of the postal-dispatch cap in `PostalMailService` (the server stays authoritative). */
const val MAX_POSTAL_INVITATION_RECIPIENTS = 50

/** V1.9.101 -- who an invitation goes to: an explicit selection, or all active members resolved server-side. */
@Serializable
enum class InvitationAudience { SELECTED, ALL_ACTIVE }

/** V1.9.372 -- one agenda item every Sitzung generated from a series starts with. */
@Serializable
data class MeetingSeriesTemplateItemDto(
    val position: Int,
    val title: String,
    val description: String? = null,
    /** V1.9.386 */
    val kind: AgendaItemKind = AgendaItemKind.REGULAR,
)

@Serializable
data class MeetingSeriesTemplateItemInput(
    val title: String,
    val description: String? = null,
    /** V1.9.386 -- REGULAR or OTHER_BUSINESS (at most one, kept last). */
    val kind: AgendaItemKind = AgendaItemKind.REGULAR,
)

/** V1.9.372 -- a series of ordinary Sitzungen of one committee. [rule] is the rule body (never a COUNT/UNTIL; the end is [endsOn]). */
@Serializable
data class MeetingSeriesDto(
    val id: String,
    val committeeId: String,
    val kind: MeetingSeriesKind,
    val titleTemplate: String,
    val rule: RecurrenceRuleInput,
    val dtstart: LocalDateTime,
    val endsOn: LocalDate? = null,
    val leadDays: Int,
    val noticeDays: Int? = null,
    val reminderDays: Int,
    val defaultLocation: String? = null,
    val defaultFormat: MeetingFormat,
    val defaultChairMemberId: String? = null,
    val defaultMinuteTakerMemberId: String? = null,
    val status: MeetingSeriesStatus,
    val templateItems: List<MeetingSeriesTemplateItemDto> = emptyList(),
    /** The next slot the planner will turn into a Sitzung (computed; null when the series has no further slot). */
    val nextSlot: LocalDateTime? = null,
    val createdAt: LocalDateTime,
    val updatedAt: LocalDateTime,
    /** V1.9.373 -- the German rhythm sentence incl. the time of day ("Monatlich am ersten Dienstag, 19:00 Uhr"), built by the server; `""` from an older server. */
    val ruleSentence: String = "",
    /** V1.9.375 -- minority request: share of the electorate (1..100) and days within which the Sitzung must be held; both `null` = feature off. */
    val minorityQuorumPercent: Int? = null,
    val minorityDeadlineDays: Int? = null,
    /** V1.9.375 -- days before a seat term ends on which the election preparation item is put on the agenda; `null` = off. */
    val termElectionLeadDays: Int? = null,
    /** V1.9.375 -- the statute allows a lowered quorum for the repeat Sitzung after a failed quorum. */
    val quorumReliefOnRepeat: Boolean = false,
    /** V1.9.376 -- days before the Sitzung until which a main motion may be scheduled; `null` = no motion deadline. */
    val motionDeadlineDays: Int? = null,
    /** V1.9.376 -- the series poller dispatches the invitation by e-mail on its own, [autoInvitationBufferDays] before the notice deadline. */
    val autoInvitationEnabled: Boolean = false,
    val autoInvitationBufferDays: Int = 2,
)

@Serializable
data class MeetingSeriesInput(
    val committeeId: String,
    val titleTemplate: String,
    val rule: RecurrenceRuleInput,
    val dtstart: LocalDateTime,
    val endsOn: LocalDate? = null,
    val leadDays: Int,
    val noticeDays: Int? = null,
    val reminderDays: Int = 3,
    val defaultLocation: String? = null,
    val defaultFormat: MeetingFormat = MeetingFormat.IN_PERSON,
    val defaultChairMemberId: String? = null,
    val defaultMinuteTakerMemberId: String? = null,
    val minorityQuorumPercent: Int? = null,
    val minorityDeadlineDays: Int? = null,
    val termElectionLeadDays: Int? = null,
    val quorumReliefOnRepeat: Boolean = false,
    val motionDeadlineDays: Int? = null,
    val autoInvitationEnabled: Boolean = false,
    val autoInvitationBufferDays: Int = 2,
)

/** V1.9.372 -- change of the basic data of a PLANNED Sitzung that has not been opened (title, date, place, format). */
@Serializable
data class MeetingUpdateInput(
    val title: String,
    val scheduledAt: LocalDateTime,
    val location: String? = null,
    val format: MeetingFormat,
)

/** [linkedEventDiffers]: the Veranstaltung announcing this Sitzung no longer matches it (the alignment stays with the existing function). */
@Serializable
data class MeetingUpdateResultDto(
    val meeting: MeetingDto,
    val linkedEventDiffers: Boolean = false,
)

/** V1.9.372 -- the record that the invitation of a Sitzung was sent (by whom and when is taken from the caller and the clock). */
@Serializable
data class MeetingInvitationRecordInput(
    val channel: MeetingInvitationChannel,
    val sentOn: LocalDate,
)

/** V1.9.375 -- replace a PLANNED Sitzung (or, for [MeetingReplacementReason.QUORUM_FAILED], a PLANNED/HELD one) by a new Sitzung at [scheduledAt]. */
@Serializable
data class MeetingReplacementInput(
    val reason: MeetingReplacementReason,
    val scheduledAt: LocalDateTime,
    val title: String? = null,
    val location: String? = null,
    val format: MeetingFormat? = null,
)

/** V1.9.375 -- the "next meeting" agenda item of a Sitzung: the date proposed to the body. */
@Serializable
data class NextMeetingItemInput(
    val nextSittingAt: LocalDateTime,
)

/** V1.9.375 -- the effect of an applied "next meeting" decision. [meetingId] = the created or moved Sitzung; `null` for [NextMeetingOutcome.SKIPPED_INVITED]. */
@Serializable
data class NextMeetingDecisionResultDto(
    val agendaItemId: String,
    val outcome: NextMeetingOutcome,
    val meetingId: String? = null,
)

/** V1.9.375 -- a member's request to convene a Sitzung of a committee. */
@Serializable
data class MinorityRequestInput(
    val committeeId: String,
    val title: String,
    val reason: String? = null,
)

/** V1.9.375 -- the date the leadership sets for the Sitzung a reached minority request demands. */
@Serializable
data class MinorityConveneInput(
    val scheduledAt: LocalDateTime,
    val location: String? = null,
    val format: MeetingFormat? = null,
)

@Serializable
data class MinorityRequestDto(
    val id: String,
    val committeeId: String,
    val seriesId: String,
    val title: String,
    /** Only the creator and the committee's recorders see the reason; `null` for everybody else. */
    val reason: String? = null,
    val status: MinorityRequestStatus,
    val requiredCount: Int,
    val electorateCount: Int,
    val supportCount: Int,
    val createdByMe: Boolean,
    val supportedByMe: Boolean,
    val createdAt: LocalDateTime,
    val expiresOn: LocalDate,
    val reachedAt: LocalDateTime? = null,
    /** Last day on which the demanded Sitzung may take place (set when the quorum is reached). */
    val conveneDeadline: LocalDate? = null,
    val fulfilledMeetingId: String? = null,
)

/** V1.9.397 -- see `openingNoticeStatus`. */
@Serializable
data class OpeningNoticeStatusDto(
    val suppressedRecipients: Int,
)
