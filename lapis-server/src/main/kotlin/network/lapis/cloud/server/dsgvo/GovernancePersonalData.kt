package network.lapis.cloud.server.dsgvo

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import network.lapis.cloud.server.db.generated.AgendaItemTable
import network.lapis.cloud.server.db.generated.AttendanceTable
import network.lapis.cloud.server.db.generated.CommitteeMembershipTable
import network.lapis.cloud.server.db.generated.CommitteeTable
import network.lapis.cloud.server.db.generated.MeetingSeriesTable
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.db.generated.MemberInvitationMailConsentTable
import network.lapis.cloud.server.db.generated.MotionTable
import network.lapis.cloud.server.db.generated.ProtocolDraftTaskTable
import network.lapis.cloud.server.db.generated.ProtocolTaskStatusTable
import network.lapis.cloud.server.db.generated.ProtocolVersionConfirmationTable
import network.lapis.cloud.server.db.generated.ProtocolVersionTable
import network.lapis.cloud.server.db.generated.ProtocolVersionTaskTable
import network.lapis.cloud.server.db.generated.ResolutionTable
import network.lapis.cloud.server.db.generated.VoteBallotTable
import network.lapis.cloud.server.db.generated.VoteEligibleVoterTable
import network.lapis.cloud.server.db.generated.VoteTable
import network.lapis.cloud.server.governance.invitation.MeetingInvitationDeliveryTable
import network.lapis.cloud.server.governance.invitation.MeetingInvitationDispatchTable
import network.lapis.cloud.shared.domain.ErasureMode
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.uuid.Uuid

/**
 * Owns [CommitteeMembershipTable]/[MeetingTable]/[AgendaItemTable]/[AttendanceTable]/
 * [ResolutionTable] — the five member-FK-bearing tables of the committee/meeting management wave
 * (V0.2.1) — plus [MotionTable] (motion management, V0.2.2) and [VoteTable]/
 * [VoteBallotTable] (meritocratic voting, V0.2.3), the same domain area.
 * [CommitteeTable] itself has no member FK and is instead listed in
 * [PersonalDataRegistry.noPersonalDataAllowlist]; so does `vote_option` (no member FK at
 * all -- only the ballots staked into an option carry personal data, not the basket itself).
 * [MotionTable.targetCommitteeId] references `committee`, not `member`, so only
 * `submitter_member_id`/`reviewed_by` are subject to `PersonalDataCoverageTest`'s
 * `information_schema` FK walk — both covered simply by adding [MotionTable] here. Likewise
 * [VoteTable.motionId]/`.meetingId`/`.resolutionId` reference `motion`/`meeting`/`resolution`,
 * not `member` -- only `opened_by` is a member FK.
 *
 * Retain-with-reason across the board, consistent with [ContributionPersonalData]/
 * [DocumentPersonalData] precedent — governance records (who chaired a meeting, attendance
 * history behind a quorum determination, the resolution text itself, a Motion's motion text and
 * review rationale, a Vickrey ballot's staked/settled LTR amounts) are
 * organizational/legal-defensibility records (and, for ballots, also the member's property
 * record), not purely personal data, and all FK pointers resolve to the now-anonymized
 * [network.lapis.cloud.server.db.generated.MemberTable] row post-erasure (see
 * [FoundationPersonalData]).
 */
object GovernancePersonalData : MemberPersonalDataContributor {
    override val sectionKey = "governance"
    override val displayName = "Committees and Meetings"
    override val coveredTables =
        setOf(
            CommitteeMembershipTable,
            MeetingTable,
            // V1.9.372 -- meeting series: default chair / minute taker, creator; a Sitzung's invitation record (meeting.invitation_confirmed_by).
            MeetingSeriesTable,
            // V1.9.374 -- invitation mail: one delivery row per recipient (status only, no address), the dispatches a member started.
            MeetingInvitationDispatchTable,
            MeetingInvitationDeliveryTable,
            // V1.9.378 -- consent in e-mail invitations (member, address) and who recorded / revoked it.
            MemberInvitationMailConsentTable,
            AgendaItemTable,
            AttendanceTable,
            ResolutionTable,
            MotionTable,
            VoteTable,
            VoteBallotTable,
            VoteEligibleVoterTable,
            // V1.9.239 -- tasks noted in the Protokoll draft of a Sitzung (assignee_member_id).
            ProtocolDraftTaskTable,
            // V1.9.240 -- the finalised Protokoll: who finalised / confirmed a version, the tasks of a version, the done-state of a task.
            ProtocolVersionTable,
            ProtocolVersionConfirmationTable,
            ProtocolVersionTaskTable,
            ProtocolTaskStatusTable,
        )

    override fun exportMember(memberId: Uuid) =
        buildJsonObject {
            // V1.9.240 -- ids, roles, numbers and the person's OWN task texts; never another person's data.
            putJsonArray("protocolConfirmations") {
                (ProtocolVersionConfirmationTable innerJoin ProtocolVersionTable)
                    .selectAll()
                    .where { ProtocolVersionConfirmationTable.memberId eq memberId }
                    .forEach { row ->
                        add(
                            buildJsonObject {
                                put("versionId", row[ProtocolVersionTable.id].toString())
                                put("meetingId", row[ProtocolVersionTable.meetingId].toString())
                                put("versionNo", row[ProtocolVersionTable.versionNo])
                                put("role", row[ProtocolVersionConfirmationTable.role].name)
                                put("confirmedAt", row[ProtocolVersionConfirmationTable.confirmedAt].toString())
                            },
                        )
                    }
            }
            putJsonArray("protocolsFinalised") {
                ProtocolVersionTable
                    .selectAll()
                    .where { ProtocolVersionTable.finalisedBy eq memberId }
                    .forEach { row ->
                        add(
                            buildJsonObject {
                                put("versionId", row[ProtocolVersionTable.id].toString())
                                put("meetingId", row[ProtocolVersionTable.meetingId].toString())
                                put("versionNo", row[ProtocolVersionTable.versionNo])
                            },
                        )
                    }
            }
            putJsonArray("protocolVersionTasks") {
                (ProtocolVersionTaskTable innerJoin ProtocolVersionTable)
                    .selectAll()
                    .where { ProtocolVersionTaskTable.assigneeMemberId eq memberId }
                    .forEach { row ->
                        add(
                            buildJsonObject {
                                put("taskKey", row[ProtocolVersionTaskTable.taskKey].toString())
                                put("meetingId", row[ProtocolVersionTable.meetingId].toString())
                                put("versionNo", row[ProtocolVersionTable.versionNo])
                                put("description", row[ProtocolVersionTaskTable.description])
                                put("dueDate", row[ProtocolVersionTaskTable.dueDate]?.toString())
                            },
                        )
                    }
            }
            putJsonArray("protocolTaskStatus") {
                ProtocolTaskStatusTable
                    .selectAll()
                    .where { ProtocolTaskStatusTable.assigneeMemberId eq memberId }
                    .forEach { row ->
                        add(
                            buildJsonObject {
                                put("taskKey", row[ProtocolTaskStatusTable.taskKey].toString())
                                put("done", row[ProtocolTaskStatusTable.doneAt] != null)
                                put("doneAt", row[ProtocolTaskStatusTable.doneAt]?.toString())
                            },
                        )
                    }
            }
            putJsonArray("committeeMemberships") {
                (CommitteeMembershipTable innerJoin CommitteeTable)
                    .selectAll()
                    .where { CommitteeMembershipTable.memberId eq memberId }
                    .forEach { row ->
                        add(
                            buildJsonObject {
                                put("id", row[CommitteeMembershipTable.id].toString())
                                put("committeeName", row[CommitteeTable.name])
                                put("role", row[CommitteeMembershipTable.role].name)
                                put("since", row[CommitteeMembershipTable.since].toString())
                                put("until", row[CommitteeMembershipTable.until]?.toString())
                                // V1.9.102 -- the member status whose change ended the seat automatically (null: never ended automatically).
                                put("autoEndReason", row[CommitteeMembershipTable.autoEndReason]?.name)
                                put("startedByElectionId", row[CommitteeMembershipTable.startedByElectionId]?.toString())
                                put("endedByElectionId", row[CommitteeMembershipTable.endedByElectionId]?.toString())
                            },
                        )
                    }
            }
            putJsonArray("meetingsCalled") {
                MeetingTable
                    .selectAll()
                    .where { MeetingTable.calledBy eq memberId }
                    .forEach { row -> add(meetingSummaryJson(row)) }
            }
            putJsonArray("meetingsChaired") {
                MeetingTable
                    .selectAll()
                    .where { MeetingTable.chairMemberId eq memberId }
                    .forEach { row -> add(meetingSummaryJson(row)) }
            }
            putJsonArray("meetingsAsMinuteTaker") {
                MeetingTable
                    .selectAll()
                    .where { MeetingTable.minuteTakerMemberId eq memberId }
                    .forEach { row -> add(meetingSummaryJson(row)) }
            }
            // V1.9.372 -- ids and status only (no title, no rule text).
            putJsonArray("meetingSeriesInvolved") {
                MeetingSeriesTable
                    .selectAll()
                    .where {
                        (MeetingSeriesTable.defaultChairMemberId eq memberId) or
                            (MeetingSeriesTable.defaultMinuteTakerMemberId eq memberId) or
                            (MeetingSeriesTable.createdBy eq memberId)
                    }.forEach { row ->
                        add(
                            buildJsonObject {
                                put("id", row[MeetingSeriesTable.id].toString())
                                put("committeeId", row[MeetingSeriesTable.committeeId].toString())
                                put("status", row[MeetingSeriesTable.status].name)
                            },
                        )
                    }
            }
            putJsonArray("meetingInvitationsRecorded") {
                MeetingTable
                    .selectAll()
                    .where { MeetingTable.invitationConfirmedBy eq memberId }
                    .forEach { row -> add(meetingSummaryJson(row)) }
            }
            // V1.9.405 -- the person's own admission decision about voting proxies (V1.9.402).
            putJsonArray("meetingProxyAdmissionsDecided") {
                MeetingTable
                    .selectAll()
                    .where { MeetingTable.proxyAdmissionDecidedBy eq memberId }
                    .forEach { row ->
                        add(
                            JsonObject(
                                meetingSummaryJson(row) +
                                    mapOf(
                                        "proxyAdmissionDecision" to JsonPrimitive(row[MeetingTable.proxyAdmissionDecision]?.name),
                                        "proxyAdmissionDecidedAt" to JsonPrimitive(row[MeetingTable.proxyAdmissionDecidedAt]?.toString()),
                                    ),
                            ),
                        )
                    }
            }
            // V1.9.374 -- ids and states only: no subject, no address.
            putJsonArray("meetingInvitationMailsReceived") {
                MeetingInvitationDeliveryTable
                    .selectAll()
                    .where { MeetingInvitationDeliveryTable.memberId eq memberId }
                    .forEach { row ->
                        add(
                            buildJsonObject {
                                put("dispatchId", row[MeetingInvitationDeliveryTable.dispatchId].toString())
                                put("status", row[MeetingInvitationDeliveryTable.status].name)
                            },
                        )
                    }
            }
            // V1.9.378 -- the member's own consent history, with the address it was given for.
            putJsonArray("invitationMailConsents") {
                MemberInvitationMailConsentTable
                    .selectAll()
                    .where { MemberInvitationMailConsentTable.memberId eq memberId }
                    .forEach { row ->
                        add(
                            buildJsonObject {
                                put("id", row[MemberInvitationMailConsentTable.id].toString())
                                put("address", row[MemberInvitationMailConsentTable.address])
                                put("evidence", row[MemberInvitationMailConsentTable.evidence].name)
                                put("grantedOn", row[MemberInvitationMailConsentTable.grantedOn].toString())
                                put("reference", row[MemberInvitationMailConsentTable.reference])
                                put("recordedAt", row[MemberInvitationMailConsentTable.recordedAt].toString())
                                put("revokedAt", row[MemberInvitationMailConsentTable.revokedAt]?.toString())
                                put("revocationEvidence", row[MemberInvitationMailConsentTable.revocationEvidence]?.name)
                            },
                        )
                    }
            }
            // Consents of OTHERS the person recorded or revoked as an officer: a count only, never another person's address.
            put("invitationMailConsentsRecordedForOthers", consentsRecordedForOthers(memberId))
            putJsonArray("meetingInvitationMailsDispatched") {
                MeetingInvitationDispatchTable
                    .selectAll()
                    .where { MeetingInvitationDispatchTable.createdBy eq memberId }
                    .forEach { row ->
                        add(
                            buildJsonObject {
                                put("id", row[MeetingInvitationDispatchTable.id].toString())
                                put("meetingId", row[MeetingInvitationDispatchTable.meetingId].toString())
                                put("kind", row[MeetingInvitationDispatchTable.kind].name)
                                put("status", row[MeetingInvitationDispatchTable.status].name)
                            },
                        )
                    }
            }
            putJsonArray("agendaItemsPresented") {
                AgendaItemTable
                    .selectAll()
                    .where { AgendaItemTable.presenterMemberId eq memberId }
                    .forEach { row ->
                        add(
                            buildJsonObject {
                                put("id", row[AgendaItemTable.id].toString())
                                put("meetingId", row[AgendaItemTable.meetingId].toString())
                                put("title", row[AgendaItemTable.title])
                            },
                        )
                    }
            }
            putJsonArray("attendances") {
                AttendanceTable
                    .selectAll()
                    .where { AttendanceTable.memberId eq memberId }
                    .forEach { row -> add(attendanceJson(row)) }
            }
            putJsonArray("attendedAsProxyFor") {
                AttendanceTable
                    .selectAll()
                    .where { AttendanceTable.representedByMemberId eq memberId }
                    .forEach { row -> add(attendanceJson(row)) }
            }
            putJsonArray("resolutionsRecorded") {
                ResolutionTable
                    .selectAll()
                    .where { ResolutionTable.recordedBy eq memberId }
                    .forEach { row ->
                        add(
                            buildJsonObject {
                                put("id", row[ResolutionTable.id].toString())
                                put("meetingId", row[ResolutionTable.meetingId]?.toString())
                                put("number", row[ResolutionTable.number])
                                put("title", row[ResolutionTable.title])
                                put("status", row[ResolutionTable.status].name)
                            },
                        )
                    }
            }
            putJsonArray("motionsSubmitted") {
                MotionTable
                    .selectAll()
                    .where { MotionTable.submitterMemberId eq memberId }
                    .forEach { row -> add(motionSummaryJson(row)) }
            }
            putJsonArray("motionsReviewed") {
                MotionTable
                    .selectAll()
                    .where { MotionTable.reviewedBy eq memberId }
                    .forEach { row -> add(motionSummaryJson(row)) }
            }
            putJsonArray("votesOpened") {
                VoteTable
                    .selectAll()
                    .where { VoteTable.openedBy eq memberId }
                    .forEach { row ->
                        add(
                            buildJsonObject {
                                put("id", row[VoteTable.id].toString())
                                put("motionId", row[VoteTable.motionId].toString())
                                put("title", row[VoteTable.title])
                                put("status", row[VoteTable.status].name)
                            },
                        )
                    }
            }
            putJsonArray("ballotsCast") {
                VoteBallotTable
                    .selectAll()
                    .where { VoteBallotTable.memberId eq memberId }
                    .forEach { row ->
                        add(
                            buildJsonObject {
                                put("id", row[VoteBallotTable.id].toString())
                                put("voteId", row[VoteBallotTable.voteId].toString())
                                put("optionId", row[VoteBallotTable.optionId].toString())
                                put("stakeLtr", row[VoteBallotTable.stakeLtr].toPlainString())
                                put("settledLtr", row[VoteBallotTable.settledLtr]?.toPlainString())
                                put("castAt", row[VoteBallotTable.castAt].toString())
                            },
                        )
                    }
            }
            // V1.9.112 -- the votes whose frozen electorate (the circle of members who may vote) contains this member. Ids only.
            putJsonArray("voteEligibilities") {
                VoteEligibleVoterTable
                    .selectAll()
                    .where { VoteEligibleVoterTable.memberId eq memberId }
                    .forEach { row ->
                        add(
                            buildJsonObject {
                                put("id", row[VoteEligibleVoterTable.id].toString())
                                put("voteId", row[VoteEligibleVoterTable.voteId].toString())
                            },
                        )
                    }
            }
            // V1.9.239 -- tasks that were given to this member in the Protokoll draft of a Sitzung (the free texts of the draft are not
            // attributed to a person and are therefore not part of the export).
            putJsonArray("protocolTasksAssigned") {
                (ProtocolDraftTaskTable innerJoin AgendaItemTable)
                    .selectAll()
                    .where { ProtocolDraftTaskTable.assigneeMemberId eq memberId }
                    .forEach { row ->
                        add(
                            buildJsonObject {
                                put("id", row[ProtocolDraftTaskTable.id].toString())
                                put("meetingId", row[AgendaItemTable.meetingId].toString())
                                put("agendaItemTitle", row[AgendaItemTable.title])
                                put("description", row[ProtocolDraftTaskTable.description])
                                put("dueDate", row[ProtocolDraftTaskTable.dueDate]?.toString())
                            },
                        )
                    }
            }
        }

    override fun eraseMember(
        memberId: Uuid,
        mode: ErasureMode,
    ): List<TableErasureOutcome> {
        val membershipCount =
            CommitteeMembershipTable.selectAll().where { CommitteeMembershipTable.memberId eq memberId }.count()

        val meetingCount =
            MeetingTable
                .selectAll()
                .where {
                    (MeetingTable.calledBy eq memberId) or
                        (MeetingTable.chairMemberId eq memberId) or
                        (MeetingTable.minuteTakerMemberId eq memberId) or
                        (MeetingTable.invitationConfirmedBy eq memberId) or
                        (MeetingTable.proxyAdmissionDecidedBy eq memberId)
                }.count()

        // V1.9.372 -- the series defaults name a person as the future chair / minute taker: that is a forward-looking default, not a record, so it is
        // cleared. `created_by`, `meeting.invitation_confirmed_by` and
        // `meeting.proxy_admission_decided_by` stay as part of the committee's records (counted like `called_by`).
        val seriesDefaultCondition =
            (MeetingSeriesTable.defaultChairMemberId eq memberId) or (MeetingSeriesTable.defaultMinuteTakerMemberId eq memberId)
        val seriesDefaultCount = MeetingSeriesTable.selectAll().where { seriesDefaultCondition }.count()
        MeetingSeriesTable.update({ MeetingSeriesTable.defaultChairMemberId eq memberId }) { it[defaultChairMemberId] = null }
        MeetingSeriesTable.update({ MeetingSeriesTable.defaultMinuteTakerMemberId eq memberId }) { it[defaultMinuteTakerMemberId] = null }
        val seriesCreatedCount = MeetingSeriesTable.selectAll().where { MeetingSeriesTable.createdBy eq memberId }.count()
        val invitationRecordCount = MeetingTable.selectAll().where { MeetingTable.invitationConfirmedBy eq memberId }.count()

        val invitationDeliveryCount =
            MeetingInvitationDeliveryTable.selectAll().where { MeetingInvitationDeliveryTable.memberId eq memberId }.count()
        val invitationDispatchCount =
            MeetingInvitationDispatchTable.selectAll().where { MeetingInvitationDispatchTable.createdBy eq memberId }.count()

        val agendaItemCount =
            AgendaItemTable.selectAll().where { AgendaItemTable.presenterMemberId eq memberId }.count()

        val attendanceCondition =
            (AttendanceTable.memberId eq memberId) or (AttendanceTable.representedByMemberId eq memberId)
        val attendanceCount = AttendanceTable.selectAll().where { attendanceCondition }.count()
        AttendanceTable.update({ attendanceCondition }) {
            it[note] = null
        }

        val resolutionCount = ResolutionTable.selectAll().where { ResolutionTable.recordedBy eq memberId }.count()

        val motionCondition = (MotionTable.submitterMemberId eq memberId) or (MotionTable.reviewedBy eq memberId)
        val motionCount = MotionTable.selectAll().where { motionCondition }.count()

        val voteCount = VoteTable.selectAll().where { VoteTable.openedBy eq memberId }.count()

        val ballotCount = VoteBallotTable.selectAll().where { VoteBallotTable.memberId eq memberId }.count()

        val voteEligibleVoterCount = VoteEligibleVoterTable.selectAll().where { VoteEligibleVoterTable.memberId eq memberId }.count()

        val protocolTaskCount = ProtocolDraftTaskTable.selectAll().where { ProtocolDraftTaskTable.assigneeMemberId eq memberId }.count()

        // V1.9.240: the done-state of a person's tasks is deleted for real; the finalised versions, confirmations and version tasks are the
        // committee's immutable record and stay (the member row they point to is anonymised).
        val taskStatusCount = ProtocolTaskStatusTable.selectAll().where { ProtocolTaskStatusTable.assigneeMemberId eq memberId }.count()
        ProtocolTaskStatusTable.deleteWhere { ProtocolTaskStatusTable.assigneeMemberId eq memberId }
        val finalisedCount = ProtocolVersionTable.selectAll().where { ProtocolVersionTable.finalisedBy eq memberId }.count()
        val confirmationCount =
            ProtocolVersionConfirmationTable.selectAll().where { ProtocolVersionConfirmationTable.memberId eq memberId }.count()
        val versionTaskCount = ProtocolVersionTaskTable.selectAll().where { ProtocolVersionTaskTable.assigneeMemberId eq memberId }.count()
        val retentionReason =
            "Part of the immutable Protokoll of a committee, retained like documents (Art. 17(3) GDPR); the member row it points to is " +
                "anonymised. The names inside the stored snapshot and the PDF are text and are NOT anonymised."

        // V1.9.378: the person's own consent rows are deleted for real; rows where they only acted as officer stay as part of the other
        // member's record.
        val consentActedCount = consentsRecordedForOthers(memberId)
        val consentDeletedCount =
            MemberInvitationMailConsentTable.deleteWhere { MemberInvitationMailConsentTable.memberId eq memberId }

        return listOf(
            TableErasureOutcome(
                table = "member_invitation_mail_consent",
                rowsDeleted = consentDeletedCount,
                rowsRetained = consentActedCount.toInt(),
                retentionReason =
                    "Retained rows are consents of OTHER members which this person recorded or revoked as an officer: they are the proof " +
                        "for those members' consent; the member row they point to is anonymised.",
            ),
            TableErasureOutcome(
                table = "meeting_invitation_delivery",
                rowsRetained = invitationDeliveryCount.toInt(),
                retentionReason =
                    "The delivery row holds a member id, a state and (if held back) the kind of the missing consent only (no address, no " +
                        "text). It stays as the proof of whom the " +
                        "committee invited; the member row it points to is anonymised.",
            ),
            TableErasureOutcome(
                table = "meeting_invitation_dispatch",
                rowsRetained = invitationDispatchCount.toInt(),
                retentionReason =
                    "The dispatch stays as part of the committee's records (like called_by); the member row it points to is anonymised.",
            ),
            TableErasureOutcome(
                table = "protocol_version",
                rowsRetained = finalisedCount.toInt(),
                retentionReason = retentionReason,
            ),
            TableErasureOutcome(
                table = "protocol_version_confirmation",
                rowsRetained = confirmationCount.toInt(),
                retentionReason = retentionReason,
            ),
            TableErasureOutcome(
                table = "protocol_version_task",
                rowsRetained = versionTaskCount.toInt(),
                retentionReason = retentionReason,
            ),
            TableErasureOutcome(
                table = "protocol_task_status",
                rowsDeleted = taskStatusCount.toInt(),
            ),
            TableErasureOutcome(
                table = "committee_membership",
                rowsRetained = membershipCount.toInt(),
                retentionReason = "Accountability record of who held which office on which Committee, and when.",
            ),
            TableErasureOutcome(
                table = "meeting",
                rowsRetained = meetingCount.toInt(),
                retentionReason = "Meeting metadata is an organizational record, not purely personal data.",
            ),
            TableErasureOutcome(
                table = "meeting_series",
                rowsAnonymized = seriesDefaultCount.toInt(),
                rowsRetained = seriesCreatedCount.toInt(),
                retentionReason =
                    "The default chair / minute taker is cleared; the creator of a series stays as part of the committee's records " +
                        "(like called_by); the member row it points to is anonymised. $invitationRecordCount invitation record(s) on Sitzungen stay.",
            ),
            TableErasureOutcome(
                table = "agenda_item",
                rowsRetained = agendaItemCount.toInt(),
                retentionReason = "Agenda content is an organizational record, not purely personal data.",
            ),
            TableErasureOutcome(
                table = "attendance",
                rowsRetained = attendanceCount.toInt(),
                retentionReason =
                    "Needed as evidence of historical quorum; only the free-text note was " +
                        "erased.",
            ),
            TableErasureOutcome(
                table = "resolution",
                rowsRetained = resolutionCount.toInt(),
                retentionReason =
                    "The resolution text itself is the material legal record (an association " +
                        "must be able to prove what was resolved) -- unlike ContributionTable's " +
                        "incidental note, erasing this would itself be a compliance problem.",
            ),
            TableErasureOutcome(
                table = "motion",
                rowsRetained = motionCount.toInt(),
                retentionReason =
                    "The motion text and review rationale are accountability-relevant " +
                        "administrative records (who moved what, who reviewed it and how) -- " +
                        "same precedent as resolution, so review_note is also kept in full, no " +
                        "field is erased.",
            ),
            TableErasureOutcome(
                table = "vote",
                rowsRetained = voteCount.toInt(),
                retentionReason =
                    "Who opened a Vote is part of the accountable resolution process -- same " +
                        "precedent as resolution.",
            ),
            TableErasureOutcome(
                table = "vote_ballot",
                rowsRetained = ballotCount.toInt(),
                retentionReason =
                    "The staked and settled LTR amount is both the member's own property record " +
                        "and part of other members' Vickrey settlement -- erasing it would damage " +
                        "both. No field is erased.",
            ),
            TableErasureOutcome(
                table = "vote_eligible_voter",
                rowsRetained = voteEligibleVoterCount.toInt(),
                retentionReason = "Frozen electorate of a Vote (quorum denominator), like election_eligible_voter.",
            ),
            TableErasureOutcome(
                table = "protocol_draft_task",
                rowsRetained = protocolTaskCount.toInt(),
                retentionReason =
                    "A task noted in the Protokoll draft of a Sitzung is part of the committee's records (who was to do what), " +
                        "retained like the other committee records; the member row it points to is anonymised. The rows stay.",
            ),
        )
    }
}

/** V1.9.378 -- consent rows of other members the person recorded or revoked. */
private fun consentsRecordedForOthers(memberId: Uuid): Long =
    MemberInvitationMailConsentTable
        .selectAll()
        .where {
            (MemberInvitationMailConsentTable.memberId neq memberId) and
                (
                    (MemberInvitationMailConsentTable.recordedBy eq memberId) or
                        (MemberInvitationMailConsentTable.revokedBy eq memberId)
                )
        }.count()

private fun meetingSummaryJson(row: ResultRow) =
    buildJsonObject {
        put("id", row[MeetingTable.id].toString())
        put("title", row[MeetingTable.title])
        put("scheduledAt", row[MeetingTable.scheduledAt].toString())
        put("status", row[MeetingTable.status].name)
    }

private fun attendanceJson(row: ResultRow) =
    buildJsonObject {
        put("id", row[AttendanceTable.id].toString())
        put("meetingId", row[AttendanceTable.meetingId].toString())
        put("status", row[AttendanceTable.status].name)
        put("recordedAt", row[AttendanceTable.recordedAt].toString())
    }

private fun motionSummaryJson(row: ResultRow) =
    buildJsonObject {
        put("id", row[MotionTable.id].toString())
        put("targetCommitteeId", row[MotionTable.targetCommitteeId].toString())
        put("title", row[MotionTable.title])
        put("status", row[MotionTable.status].name)
        put("submittedAt", row[MotionTable.submittedAt].toString())
    }
