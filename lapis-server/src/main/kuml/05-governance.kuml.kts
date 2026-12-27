// Governance domain — committee/committee_membership/meeting/agendaItem/attendance/
// resolution/motion (V6__governance.sql + V7__motionsverwaltung.sql; the resolution.resolution_mode/
// vote_id/election_id columns added by V8__meritokratische_voteen.sql /
// V9__demokratische_electionen.sql are also modelled here since they live on this domain's own
// `resolution` table — see the resolution entity's own comments below for why vote_id/
// election_id are plain columns, not associations).
//
// vote/vote_option/vote_ballot (V8) and election/* (V9) are OUT of scope for this
// file — they are later waves (06-vote.kuml.kts / 07-election.kuml.kts per the retrofit plan's
// per-domain file layout) even though they happen to live in the same hand-written
// GovernanceTables.kt file today (option B means the hand-written .kt file's own internal
// organisation is decoupled from this retrofit's per-domain .kuml.kts split).
//
// This is the versioned source-of-truth *model* for the schema shape (ADR-0016), verified
// against both the real Flyway-migrated H2 schema and the hand-written Exposed Table objects
// (network.lapis.cloud.server.db.tables.GovernanceTables.kt) by GovernanceSchemaDriftTest. Per
// ADR-0016's designModelStrategy option B, this is a verification-only artifact for now: the
// hand-written Table objects remain the actually-compiled/actually-imported-by-N-files source.
// See docs/architecture/domain-model.adoc and CLAUDE.md's kUML-Repo-Konventionen (vault) for the
// full rationale (enum-to-VARCHAR type-fidelity gap, Kotlin-object-naming-override gap).
//
// Cross-domain stubs: minimal id-only Member (Foundation-owned) and Document (Document-domain-
// owned) stubs, same pattern as prior domains' Member stubs — purely so UmlToErmTransformer can
// resolve this domain's real FK columns within this single-file evaluation. protocol_document_id
// (name mismatch vs. the association-derived default) is pinned via «Column».fkEntity against
// this Document stub rather than a UML association — see meeting's own comment below.
//
// N-way multi-role-FK-collision finding (this is the domain the retrofit plan's risk note was
// written for): meeting has FOUR independent FKs to member (called_by/chair_member_id/
// minute_taker_member_id/presenter_member_id — the last one is actually on agendaItem,
// not meeting, but is the same collision family). Empirically verified with a standalone
// reproduction script (four associations from one class to Member, each with a distinct role)
// against this exact kUML version before writing this file: UmlToErmTransformer's collision
// mechanism (`fkEntity.hasAttributeNamed(defaultBaseName)` in addForeignKey) does scale past
// N=2 — the 2nd/3rd/4th associations processed DO correctly disambiguate via their own role names
// once the plain "member_id" default already exists as an attribute. BUT the FIRST association
// processed for a given (fkClass, refClass) pair never collides (nothing named "member_id" exists
// yet at that point) and therefore always claims the bare "member_id" default regardless of its
// own role — confirmed empirically: with roles calledBy/chairMember/minuteTakerMember/
// presenterMember declared in that order, the resulting FK columns were
// ["member_id", "chair_member_id", "minute_taker_member_id", "presenter_member_id"], not
// ["called_by_id", ...]. Since none of the four real column names in this domain happen to equal
// the bare "member_id" default, every single one of them (not just 3 of 4) is modelled as a plain
// «Column» UUID attribute rather than a UML association, per the retrofit plan's own risk-note
// fallback strategy. Their real FK existence/target/nullability is still independently pinned via
// GovernanceSchemaDriftTest's information_schema introspection against the real migrated schema.
//
// Several further FK columns across this domain also fail to match the association-derived
// default name (same naming-gap class already discovered in document/communication/dsgvo) and are
// likewise modelled as plain «Column» UUID attributes: attendance.represented_by_member_id,
// resolution.recorded_by, motion.target_committee_id (default would be "committee_id", not
// "target_committee_id"), motion.submitter_member_id, motion.reviewed_by.
//
// motion.amends_motion_id (V0.2.6 Änderungsantrag support) is this domain's own genuinely
// self-referential FK -- the second case of this pattern in the codebase after
// document_folder.parent_folder_id (02-document.kuml.kts). Same treatment: plain nullable UUID
// «Column» attribute, no «Column».fkEntity tag (fkEntity only resolves references to a DIFFERENT
// already-declared entity, not a self-reference), no real FK constraint at either the Exposed or
// the generated-SQL layer -- see motion's own attribute comment below.
//
// FKs that DO match the association-derived default and are modelled as real UML associations:
// committee_membership.committee_id/member_id, meeting.committee_id, agendaItem.meeting_id,
// attendance.meeting_id/member_id (the first-declared member_id association — see attendance's
// own comment for why this one is safe despite the multi-FK-to-member pattern), resolution.
// meeting_id, motion.meeting_id/agenda_item_id/resolution_id.
//
// resolution.vote_id / resolution.election_id / resolution.systemic_consensus_id (added by V8/V9/V0.2.5
// respectively): modelled as plain nullable UUID «Column» attributes, NOT UML associations,
// because Vote/Election/SystemicConsensus entities don't exist in this domain's own script —
// exactly the same forward-reference-breaks-the-cycle workaround already used for
// document.current_version_id in the document wave. The vote/election/systemic_consensus domains'
// OWN scripts (06-vote.kuml.kts / 07-election.kuml.kts / 09-systemic-consensus.kuml.kts, later
// waves) declare the real «FK» association from their side instead (Vote.resolutionId ->
// Resolution, Election.resolutionId -> Resolution, SystemicConsensus.resolutionId -> Resolution), which is a
// clean forward reference with no cycle problem in that direction since Resolution already exists
// (as a stub) by then. Left as plain columns rather than pinned via «Column».fkEntity for the
// same reason as document.current_version_id: the real risk is genuine bidirectional Kotlin
// `object`-initializer circularity at the Exposed layer (resolution <-> vote, resolution <->
// election and resolution <-> systemic_consensus are all truly bidirectional), which «Column».fkEntity's
// later-pass resolution sidesteps at the script-evaluation level but not at the generated-Kotlin
// level. Consequence: the generated SQL/Flyway baseline also lacks these three FK constraints
// (present in the pre-swap hand-written V6/V8/V9 migrations, for the first two) — a deliberate,
// pre-existing trade-off, not a new regression.
//
// Eight enum columns in this domain, all modelled with only an «Column».enumType tag and no
// «Column».sqlType override (post-87563ff convention — see 06-vote.kuml.kts/
// 07-election.kuml.kts's own current attribute shape): committee.type, committee_membership.role,
// meeting.format, meeting.status, attendance.status, resolution.status, resolution.resolution_mode
// (V0.2.5 adds the ResolutionMode.SYSTEMIC_CONSENSUS literal, widening the generated VARCHAR
// column to fit its 20 characters — the widening is automatic, derived from the longest literal,
// no manual override needed), motion.status.
import dev.kuml.profile.erm.ermMappingProfile
import dev.kuml.uml.Multiplicity
import dev.kuml.uml.dsl.applyProfile
import dev.kuml.uml.dsl.stereotype

classDiagram(name = "Governance") {
    applyProfile(ermMappingProfile)

    // Foundation-owned stub — id-only, mirrors the cross-domain-stub pattern established by
    // contribution's/document's/communication's own Member stub.
    val member = classOf(name = "Member") {
        stereotype("Entity") { "tableName" to "member"; "kotlinObjectName" to "MemberTable" }
        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
    }

    // Document-domain-owned stub — id-only, mirrors the Member stub above. Only exists here so
    // UmlToErmTransformer can resolve meeting.protocol_document_id's «Column».fkEntity target.
    val document = classOf(name = "Document") {
        stereotype("Entity") { "tableName" to "document"; "kotlinObjectName" to "DocumentTable" }
        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
    }

    // V1.9.240: id-only DocumentVersion stub, only for protocol_version.pdf_document_version_id's «Column».fkEntity target.
    val documentVersion = classOf(name = "DocumentVersion") {
        stereotype("Entity") { "tableName" to "document_version"; "kotlinObjectName" to "DocumentVersionTable" }
        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
    }

    val committeeType = enumOf(name = "CommitteeType") {
        literal(name = "EXECUTIVE_BOARD")
        literal(name = "WORKING_GROUP")
        literal(name = "COMMISSION")
        literal(name = "OTHER")
        literal(name = "GENERAL_ASSEMBLY")
    }

    val committeeRole = enumOf(name = "CommitteeRole") {
        literal(name = "CHAIR")
        literal(name = "DEPUTY_CHAIR")
        literal(name = "SECRETARY")
        literal(name = "MEMBER")
        literal(name = "ASSESSOR")
        literal(name = "GENERAL_SECRETARY")
        literal(name = "PRESS_SPOKESPERSON")
        literal(name = "MANAGING_DIRECTOR")
        literal(name = "TREASURER")
    }

    // Welle V1.9.112 -- why a seat ended automatically: the four MemberStatus literals of V1.9.102 (names unchanged, so stored values stay valid)
    // plus RULE_MODE (the committee was switched to rule-based membership). Replaces the V1.9.102 local MemberStatus mirror.
    val committeeSeatAutoEndReason = enumOf(name = "CommitteeSeatAutoEndReason") {
        literal(name = "WITHDRAWN")
        literal(name = "REJECTED")
        literal(name = "DECEASED")
        literal(name = "DONOR")
        literal(name = "RULE_MODE")
    }

    // Welle V1.9.112 -- how the members of a committee are determined.
    val committeeMembershipMode = enumOf(name = "CommitteeMembershipMode") {
        literal(name = "MANUAL")
        literal(name = "RULE")
    }

    val protocolApprovalResult = enumOf(name = "ProtocolApprovalResult") {
        literal(name = "APPROVED")
        literal(name = "APPROVED_WITH_CORRECTIONS")
        literal(name = "NOT_APPROVED")
    }

    val meetingsFormat = enumOf(name = "MeetingFormat") {
        literal(name = "IN_PERSON")
        literal(name = "ONLINE")
        literal(name = "HYBRID")
    }

    val meetingsStatus = enumOf(name = "MeetingStatus") {
        literal(name = "PLANNED")
        literal(name = "HELD")
        literal(name = "CANCELLED")
    }

    val meetingSeriesKind = enumOf(name = "MeetingSeriesKind") {
        literal(name = "ORDINARY")
    }

    val meetingSeriesStatus = enumOf(name = "MeetingSeriesStatus") {
        literal(name = "ACTIVE")
        literal(name = "PAUSED")
        literal(name = "ENDED")
    }

    val meetingCreationTrigger = enumOf(name = "MeetingCreationTrigger") {
        literal(name = "MANUAL")
        literal(name = "TURNUS")
        literal(name = "NEXT_MEETING_DECISION")
        literal(name = "POSTPONEMENT")
        literal(name = "QUORUM_FAILED")
        literal(name = "REPLACEMENT")
        literal(name = "MINORITY_REQUEST")
    }

    val agendaItemKind = enumOf(name = "AgendaItemKind") {
        literal(name = "REGULAR")
        literal(name = "NEXT_MEETING")
        literal(name = "ELECTION_PREP")
        literal(name = "OTHER_BUSINESS")
    }

    val nextMeetingOutcome = enumOf(name = "NextMeetingOutcome") {
        literal(name = "CREATED")
        literal(name = "MOVED")
        literal(name = "SKIPPED_INVITED")
    }

    val meetingInvitationChannel = enumOf(name = "MeetingInvitationChannel") {
        literal(name = "PDF")
        literal(name = "POST")
        literal(name = "EMAIL")
        literal(name = "OTHER")
    }

    val attendanceStatus = enumOf(name = "AttendanceStatus") {
        literal(name = "PRESENT")
        literal(name = "EXCUSED")
        literal(name = "UNEXCUSED")
        literal(name = "REPRESENTED")
        literal(name = "GUEST") // V1.9.236: a person outside the electorate sitting in; never counted by the quorum
    }

    val resolutionStatus = enumOf(name = "ResolutionStatus") {
        literal(name = "ADOPTED")
        literal(name = "REJECTED")
        literal(name = "POSTPONED")
    }

    val resolutionMode = enumOf(name = "ResolutionMode") {
        literal(name = "COMMITTEE_QUORUM")
        literal(name = "MERITOCRATIC")
        literal(name = "DEMOCRATIC")
        literal(name = "SYSTEMIC_CONSENSUS")
        literal(name = "WRITTEN_RESOLUTION") // V1.9.402 (V208)
    }

    val motionStatus = enumOf(name = "MotionStatus") {
        literal(name = "SUBMITTED")
        literal(name = "REVIEWED")
        literal(name = "REJECTED_PRELIMINARY")
        literal(name = "SCHEDULED")
        literal(name = "RESOLVED")
        literal(name = "REJECTED")
        literal(name = "POSTPONED")
        literal(name = "WITHDRAWN")
    }

    val committee = classOf(name = "Committee") {
        stereotype("Entity") { "tableName" to "committee"; "kotlinObjectName" to "CommitteeTable" }

        // V1.9.402 (V207/V208): decision paths, both off by default.
        attribute(name = "proxyEnabled", type = "Boolean") {
            stereotype("Column") { "columnName" to "proxy_enabled" }
        }
        attribute(name = "proxyMaxPerHolder", type = "Int") {
            stereotype("Column") { "columnName" to "proxy_max_per_holder" }
        }
        attribute(name = "proxyAdmission", type = "String") {
            stereotype("Column") { "columnName" to "proxy_admission"; "sqlType" to "VARCHAR(12)"; "enumType" to "network.lapis.cloud.shared.domain.ProxyAdmissionMode" }
        }
        attribute(name = "writtenResolutionEnabled", type = "Boolean") {
            stereotype("Column") { "columnName" to "written_resolution_enabled" }
        }
        attribute(name = "writtenResolutionDefaultRule", type = "String") {
            stereotype("Column") { "columnName" to "written_resolution_default_rule"; "sqlType" to "VARCHAR(18)"; "enumType" to "network.lapis.cloud.shared.domain.WrittenResolutionRule" }
        }
        attribute(name = "writtenResolutionDefaultMajority", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "written_resolution_default_majority"; "sqlType" to "VARCHAR(14)"; "enumType" to "network.lapis.cloud.shared.domain.WrittenResolutionMajority" }
        }
        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
        attribute(name = "name", type = "String") {
            stereotype("Column") { "columnName" to "name"; "sqlType" to "VARCHAR(200)" }
        }
        attribute(name = "type", type = committeeType) {
            stereotype("Column") { "columnName" to "type"; "enumType" to "network.lapis.cloud.shared.domain.CommitteeType" }
        }
        attribute(name = "description", type = "String") {
            stereotype("Column") { "columnName" to "description"; "sqlType" to "VARCHAR(1000)" }
        }
        attribute(name = "active", type = "Boolean") {
            defaultValue = "TRUE"
            stereotype("Column") { "columnName" to "active" }
        }
        attribute(name = "quorumPercent", type = "Int") {
            defaultValue = "50"
            stereotype("Column") { "columnName" to "quorum_percent" }
        }
        attribute(name = "createdAt", type = "LocalDateTime") {
            stereotype("Column") { "columnName" to "created_at" }
        }
        // Welle V1.9.112 -- MANUAL (seat rows) or RULE (derived from ruleJson). Default MANUAL.
        attribute(name = "membershipMode", type = committeeMembershipMode) {
            defaultValue = "MANUAL"
            stereotype("Column") { "columnName" to "membership_mode"; "enumType" to "network.lapis.cloud.shared.domain.CommitteeMembershipMode"; "sqlType" to "VARCHAR(16)" }
        }
        // Welle V1.9.112 -- canonical MemberRule JSON (NULL for MANUAL); enums and committee/tier ids only, never personal data.
        attribute(name = "ruleJson", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "rule_json"; "sqlType" to "VARCHAR(4096)" }
        }
        // V1.9.386 (V197) -- whether new Sitzungen of the committee get the "Sonstiges (ohne Beschlüsse)" item by default.
        attribute(name = "otherBusinessDefault", type = "Boolean") {
            defaultValue = "TRUE"
            stereotype("Column") { "columnName" to "other_business_default" }
        }
    }

    val committeeMembership = classOf(name = "CommitteeMembership") {
        stereotype("Entity") { "tableName" to "committee_membership"; "kotlinObjectName" to "CommitteeMembershipTable" }
        stereotype("Index") { "columns" to listOf("committee_id"); "name" to "idx_committee_membership_committee" }
        stereotype("Index") { "columns" to listOf("member_id"); "name" to "idx_committee_membership_member" }
        stereotype("Index") { "columns" to listOf("auto_end_reason", "until"); "name" to "idx_committee_membership_auto_end" }
        stereotype("Index") { "columns" to listOf("started_by_election_id", "since"); "name" to "idx_committee_membership_started_by_election" }
        stereotype("Index") { "columns" to listOf("ended_by_election_id", "until"); "name" to "idx_committee_membership_ended_by_election" }

        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
        attribute(name = "role", type = committeeRole) {
            stereotype("Column") { "columnName" to "role"; "enumType" to "network.lapis.cloud.shared.domain.CommitteeRole" }
        }
        attribute(name = "since", type = "LocalDate") {
            stereotype("Column") { "columnName" to "since" }
        }
        attribute(name = "until", type = "LocalDate") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "until" }
        }
        // Welle V1.9.102 -- why this seat ended automatically (the MemberStatus WITHDRAWN/REJECTED/DECEASED/DONOR, since V1.9.112 also
        // RULE_MODE); NULL otherwise.
        attribute(name = "autoEndReason", type = committeeSeatAutoEndReason) {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "auto_end_reason"; "enumType" to "network.lapis.cloud.shared.domain.CommitteeSeatAutoEndReason"; "sqlType" to "VARCHAR(16)" }
        }
        // Welle V1.9.103 -- the election that started / ended this seat (ElectionSeatSuccession); NULL otherwise. Real FKs -> election (id) exist in
        // the database (V84) but are plain columns here, like resolution.election_id: this file has no Election stub (election <-> governance cycle).
        attribute(name = "startedByElectionId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "started_by_election_id" }
        }
        attribute(name = "endedByElectionId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "ended_by_election_id" }
        }
    }

    // committee_membership.committee_id -> committee (id): association-derived default matches.
    association(source = committee, target = committeeMembership, id = "assoc-committee-membership") {
        source { multiplicity("1") }
        target { multiplicity("0..*"); role = "committeeId" }
    }

    // committee_membership.member_id -> member (id): association-derived default matches.
    association(source = member, target = committeeMembership, id = "assoc-member-committee-membership") {
        source { multiplicity("1") }
        target { multiplicity("0..*"); role = "memberId" }
    }

    // V1.9.372 (V189__meeting_series.sql): recurring ordinary Sitzungen of a committee. The rrule is the rule BODY (no COUNT/UNTIL, the end is
    // ends_on). Plain «Column» UUID attributes for the member FKs (same naming gap as meeting's).
    val meetingSeries = classOf(name = "MeetingSeries") {
        stereotype("Entity") { "tableName" to "meeting_series"; "kotlinObjectName" to "MeetingSeriesTable" }
        stereotype("Index") { "columns" to listOf("committee_id"); "name" to "idx_meeting_series_committee" }

        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
        attribute(name = "kind", type = meetingSeriesKind) {
            stereotype("Column") { "columnName" to "kind"; "enumType" to "network.lapis.cloud.shared.domain.MeetingSeriesKind" }
        }
        attribute(name = "titleTemplate", type = "String") {
            stereotype("Column") { "columnName" to "title_template"; "sqlType" to "VARCHAR(280)" }
        }
        attribute(name = "rrule", type = "String") {
            stereotype("Column") { "columnName" to "rrule"; "sqlType" to "VARCHAR(255)" }
        }
        attribute(name = "dtstart", type = "LocalDateTime") {
            stereotype("Column") { "columnName" to "dtstart" }
        }
        attribute(name = "endsOn", type = "LocalDate") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "ends_on" }
        }
        attribute(name = "leadDays", type = "Int") {
            stereotype("Column") { "columnName" to "lead_days" }
        }
        attribute(name = "noticeDays", type = "Int") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "notice_days" }
        }
        attribute(name = "reminderDays", type = "Int") {
            defaultValue = "3"
            stereotype("Column") { "columnName" to "reminder_days" }
        }
        attribute(name = "defaultLocation", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "default_location"; "sqlType" to "VARCHAR(300)" }
        }
        attribute(name = "defaultFormat", type = meetingsFormat) {
            stereotype("Column") { "columnName" to "default_format"; "enumType" to "network.lapis.cloud.shared.domain.MeetingFormat" }
        }
        attribute(name = "defaultChairMemberId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "default_chair_member_id"; "fkEntity" to "Member" }
        }
        attribute(name = "defaultMinuteTakerMemberId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "default_minute_taker_member_id"; "fkEntity" to "Member" }
        }
        attribute(name = "status", type = meetingSeriesStatus) {
            stereotype("Column") { "columnName" to "status"; "enumType" to "network.lapis.cloud.shared.domain.MeetingSeriesStatus" }
        }
        attribute(name = "createdBy", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "created_by"; "fkEntity" to "Member" }
        }
        attribute(name = "createdAt", type = "LocalDateTime") {
            stereotype("Column") { "columnName" to "created_at" }
        }
        attribute(name = "updatedAt", type = "LocalDateTime") {
            stereotype("Column") { "columnName" to "updated_at" }
        }
        attribute(name = "minorityQuorumPercent", type = "Int") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "minority_quorum_percent" }
        }
        attribute(name = "minorityDeadlineDays", type = "Int") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "minority_deadline_days" }
        }
        attribute(name = "termElectionLeadDays", type = "Int") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "term_election_lead_days" }
        }
        attribute(name = "quorumReliefOnRepeat", type = "Boolean") {
            defaultValue = "false"
            stereotype("Column") { "columnName" to "quorum_relief_on_repeat" }
        }
        attribute(name = "motionDeadlineDays", type = "Int") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "motion_deadline_days" }
        }
        attribute(name = "autoInvitationEnabled", type = "Boolean") {
            defaultValue = "false"
            stereotype("Column") { "columnName" to "auto_invitation_enabled" }
        }
        attribute(name = "autoInvitationBufferDays", type = "Int") {
            defaultValue = "2"
            stereotype("Column") { "columnName" to "auto_invitation_buffer_days" }
        }
    }

    // meeting_series.committee_id -> committee (id): association-derived default matches.
    association(source = committee, target = meetingSeries, id = "assoc-committee-meeting-series") {
        source { multiplicity("1") }
        target { multiplicity("0..*"); role = "committeeId" }
    }

    val meetingSeriesTemplateItem = classOf(name = "MeetingSeriesTemplateItem") {
        stereotype("Entity") { "tableName" to "meeting_series_template_item"; "kotlinObjectName" to "MeetingSeriesTemplateItemTable" }
        stereotype("Index") {
            "columns" to listOf("series_id", "position")
            "unique" to true
            "name" to "uq_meeting_series_template_position"
        }

        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
        attribute(name = "position", type = "Int") {
            stereotype("Column") { "columnName" to "position" }
        }
        attribute(name = "title", type = "String") {
            stereotype("Column") { "columnName" to "title"; "sqlType" to "VARCHAR(300)" }
        }
        attribute(name = "description", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "description"; "sqlType" to "VARCHAR(4000)" }
        }
        // Real FK -> meeting_series (id). Plain «Column» attribute: the association-derived default would be "meeting_series_id".
        attribute(name = "seriesId", type = "UUID") {
            stereotype("Column") { "columnName" to "series_id"; "fkEntity" to "MeetingSeries" }
        }
        // V1.9.386 (V197) -- REGULAR or OTHER_BUSINESS (CHECK-pinned).
        attribute(name = "kind", type = agendaItemKind) {
            defaultValue = "REGULAR"
            stereotype("Column") { "columnName" to "kind"; "enumType" to "network.lapis.cloud.shared.domain.AgendaItemKind" }
        }
    }

    val meeting = classOf(name = "Meeting") {
        stereotype("Entity") { "tableName" to "meeting"; "kotlinObjectName" to "MeetingTable" }
        stereotype("Index") { "columns" to listOf("committee_id"); "name" to "idx_meeting_committee" }
        stereotype("Index") { "columns" to listOf("previous_meeting_id"); "name" to "idx_meeting_previous" }

        // V1.9.402 (V207): the admission decision on voting proxies.
        attribute(name = "proxyAdmissionDecision", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "proxy_admission_decision"; "sqlType" to "VARCHAR(12)"; "enumType" to "network.lapis.cloud.shared.domain.ProxyAdmissionDecision" }
        }
        attribute(name = "proxyAdmissionMax", type = "Int") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "proxy_admission_max" }
        }
        attribute(name = "proxyAdmissionResolutionId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "proxy_admission_resolution_id" }
        }
        attribute(name = "proxyAdmissionWithoutResolution", type = "Boolean") {
            stereotype("Column") { "columnName" to "proxy_admission_without_resolution" }
        }
        attribute(name = "proxyAdmissionDecidedAt", type = "LocalDateTime") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "proxy_admission_decided_at" }
        }
        attribute(name = "proxyAdmissionDecidedBy", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "proxy_admission_decided_by" }
        }
        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
        attribute(name = "title", type = "String") {
            stereotype("Column") { "columnName" to "title"; "sqlType" to "VARCHAR(300)" }
        }
        attribute(name = "scheduledAt", type = "LocalDateTime") {
            stereotype("Column") { "columnName" to "scheduled_at" }
        }
        attribute(name = "location", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "location"; "sqlType" to "VARCHAR(300)" }
        }
        attribute(name = "format", type = meetingsFormat) {
            stereotype("Column") { "columnName" to "format"; "enumType" to "network.lapis.cloud.shared.domain.MeetingFormat" }
        }
        attribute(name = "status", type = meetingsStatus) {
            stereotype("Column") { "columnName" to "status"; "enumType" to "network.lapis.cloud.shared.domain.MeetingStatus" }
        }
        // Real FK -> member (id), nullable. Plain «Column» UUID attribute — see the file header
        // comment (N=4 multi-role-FK-collision case; the FIRST association processed for a given
        // (fkClass, refClass) pair always claims the bare "member_id" default regardless of its
        // own role, which does not match the real "called_by" column).
        attribute(name = "calledBy", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "called_by"; "fkEntity" to "Member" }
        }
        attribute(name = "calledAt", type = "LocalDateTime") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "called_at" }
        }
        // Real FK -> member (id), nullable. Plain «Column» UUID attribute — same N=4 collision
        // family as calledBy above.
        attribute(name = "chairMemberId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "chair_member_id"; "fkEntity" to "Member" }
        }
        // Real FK -> member (id), nullable. Plain «Column» UUID attribute — same N=4 collision
        // family as calledBy above.
        attribute(name = "minuteTakerMemberId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "minute_taker_member_id"; "fkEntity" to "Member" }
        }
        // Real FK -> document (id), nullable. Plain «Column» UUID attribute — association-to-FK
        // naming would derive "document_id", not the real schema's "protocol_document_id" (same
        // naming-gap class as document/communication/dsgvo's own mismatched FK columns).
        attribute(name = "protocolDocumentId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "protocol_document_id"; "fkEntity" to "Document" }
        }
        attribute(name = "createdAt", type = "LocalDateTime") {
            stereotype("Column") { "columnName" to "created_at" }
        }
        // ---- V1.9.236 "Sitzungsmodus im Konferenzraum" (V127__meeting_conference_session.sql) -- written ONLY by governance/session ----
        // The moment the lead opened the Sitzung in its conference room (NULL = not opened; the phase is derived from status + this).
        attribute(name = "openedAt", type = "LocalDateTime") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "opened_at" }
        }
        // The quorum as established by the lead: moment + the three numbers of that moment (all NULL or all set, chk_meeting_quorum_counts).
        attribute(name = "quorumEstablishedAt", type = "LocalDateTime") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "quorum_established_at" }
        }
        attribute(name = "quorumPresentCount", type = "Int") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "quorum_present_count" }
        }
        attribute(name = "quorumRequiredCount", type = "Int") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "quorum_required_count" }
        }
        attribute(name = "quorumEligibleCount", type = "Int") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "quorum_eligible_count" }
        }
        // true when the lead established the quorum although the calculation said "not met" (acknowledged).
        attribute(name = "quorumOverridden", type = "Boolean") {
            stereotype("Column") { "columnName" to "quorum_overridden" }
        }
        // The agenda item currently being treated. Deliberately NO foreign key (meeting <-> agenda_item would be a cycle the organization
        // backup cannot restore); integrity is kept in code (see V127__meeting_conference_session.sql).
        attribute(name = "currentAgendaItemId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "current_agenda_item_id" }
        }
        // V1.9.240 (V130): tombstone "the Protokoll of that Sitzung was already put on this Sitzung's agenda" (UNIQUE). Like current_agenda_item_id
        // NO foreign key (meeting -> meeting is a cycle the backup cannot restore).
        attribute(name = "protocolApprovalSourceMeetingId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "protocol_approval_source_meeting_id" }
        }
        // V1.9.372 (V189): series membership (series_id is a real FK, plain «Column» attribute), the slot (wall clock of the instance zone), the
        // predecessor (NO foreign key: meeting -> meeting is a cycle the backup cannot restore, like protocolApprovalSourceMeetingId), the way the
        // Sitzung came into being, the invitation deadline and the invitation record.
        attribute(name = "seriesId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "series_id"; "fkEntity" to "MeetingSeries" }
        }
        attribute(name = "seriesSlot", type = "LocalDateTime") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "series_slot" }
        }
        attribute(name = "previousMeetingId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "previous_meeting_id" }
        }
        attribute(name = "trigger", type = meetingCreationTrigger) {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "trigger"; "enumType" to "network.lapis.cloud.shared.domain.MeetingCreationTrigger" }
        }
        attribute(name = "noticeDeadline", type = "LocalDate") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "notice_deadline" }
        }
        attribute(name = "motionDeadline", type = "LocalDate") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "motion_deadline" }
        }
        attribute(name = "invitationReminderSentAt", type = "LocalDateTime") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "invitation_reminder_sent_at" }
        }
        attribute(name = "invitationConfirmedAt", type = "LocalDateTime") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "invitation_confirmed_at" }
        }
        attribute(name = "invitationConfirmedBy", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "invitation_confirmed_by"; "fkEntity" to "Member" }
        }
        attribute(name = "invitationChannel", type = meetingInvitationChannel) {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") {
                "columnName" to "invitation_channel"
                "enumType" to "network.lapis.cloud.shared.domain.MeetingInvitationChannel"
            }
        }
        attribute(name = "invitationSentOn", type = "LocalDate") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "invitation_sent_on" }
        }
        attribute(name = "replacesMeetingId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "replaces_meeting_id" }
        }
        attribute(name = "triggerSourceId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "trigger_source_id" }
        }
        attribute(name = "quorumRelief", type = "Boolean") {
            defaultValue = "false"
            stereotype("Column") { "columnName" to "quorum_relief" }
        }
        attribute(name = "quorumReliefNoticeConfirmedAt", type = "LocalDateTime") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "quorum_relief_notice_confirmed_at" }
        }
    }

    // meeting.committee_id -> committee (id): association-derived default matches.
    association(source = committee, target = meeting, id = "assoc-committee-meeting") {
        source { multiplicity("1") }
        target { multiplicity("0..*"); role = "committeeId" }
    }

    val agendaItem = classOf(name = "AgendaItem") {
        stereotype("Entity") { "tableName" to "agenda_item"; "kotlinObjectName" to "AgendaItemTable" }
        stereotype("Index") {
            "columns" to listOf("meeting_id", "position")
            "unique" to true
            "name" to "uq_agenda_item_position"
        }
        stereotype("Index") { "columns" to listOf("meeting_id"); "name" to "idx_agenda_item_meeting" }

        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
        attribute(name = "position", type = "Int") {
            stereotype("Column") { "columnName" to "position" }
        }
        attribute(name = "title", type = "String") {
            stereotype("Column") { "columnName" to "title"; "sqlType" to "VARCHAR(300)" }
        }
        // Widened from VARCHAR(1000) to VARCHAR(4000) by V7__motionsverwaltung.sql.
        attribute(name = "description", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "description"; "sqlType" to "VARCHAR(4000)" }
        }
        // Real FK -> member (id), nullable. Plain «Column» UUID attribute — same naming-gap class
        // as meeting's member-referencing columns (default would be "member_id", not
        // "presenter_member_id").
        attribute(name = "presenterMemberId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "presenter_member_id"; "fkEntity" to "Member" }
        }
        // V1.9.240 (V130): the item that approves the Protokoll of the previous Sitzung, and the result recorded for it.
        attribute(name = "protocolApprovalSourceMeetingId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "protocol_approval_source_meeting_id"; "fkEntity" to "Meeting" }
        }
        attribute(name = "protocolApprovalResult", type = protocolApprovalResult) {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") {
                "columnName" to "protocol_approval_result"
                "sqlType" to "VARCHAR(25)"
                "enumType" to "network.lapis.cloud.shared.domain.ProtocolApprovalResult"
            }
        }
        attribute(name = "protocolApprovalVersionNo", type = "Int") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "protocol_approval_version_no" }
        }
        attribute(name = "approvalRecordedBy", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "approval_recorded_by"; "fkEntity" to "Member" }
        }
        attribute(name = "approvalRecordedAt", type = "LocalDateTime") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "approval_recorded_at" }
        }
        attribute(name = "kind", type = agendaItemKind) {
            defaultValue = "REGULAR"
            stereotype("Column") { "columnName" to "kind"; "enumType" to "network.lapis.cloud.shared.domain.AgendaItemKind" }
        }
        attribute(name = "nextMeetingAt", type = "LocalDateTime") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "next_meeting_at" }
        }
        attribute(name = "nextMeetingOutcome", type = nextMeetingOutcome) {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "next_meeting_outcome"; "enumType" to "network.lapis.cloud.shared.domain.NextMeetingOutcome" }
        }
        attribute(name = "nextMeetingResultId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "next_meeting_result_id" }
        }
    }

    // agendaItem.meeting_id -> meeting (id): association-derived default matches.
    association(source = meeting, target = agendaItem, id = "assoc-meeting-agenda_item") {
        source { multiplicity("1") }
        target { multiplicity("0..*"); role = "meetingId" }
    }

    val attendance = classOf(name = "Attendance") {
        stereotype("Entity") { "tableName" to "attendance"; "kotlinObjectName" to "AttendanceTable" }
        stereotype("Index") {
            "columns" to listOf("meeting_id", "member_id")
            "unique" to true
            "name" to "uq_attendance_member"
        }
        stereotype("Index") { "columns" to listOf("meeting_id"); "name" to "idx_attendance_meeting" }

        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
        attribute(name = "status", type = attendanceStatus) {
            stereotype("Column") { "columnName" to "status"; "enumType" to "network.lapis.cloud.shared.domain.AttendanceStatus" }
        }
        // Real FK -> member (id), nullable. Plain «Column» UUID attribute — association-to-FK
        // naming would derive "member_id" (already claimed by the memberId association below),
        // not the real schema's "represented_by_member_id".
        attribute(name = "representedByMemberId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "represented_by_member_id"; "fkEntity" to "Member" }
        }
        attribute(name = "note", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "note"; "sqlType" to "VARCHAR(500)" }
        }
        attribute(name = "recordedAt", type = "LocalDateTime") {
            stereotype("Column") { "columnName" to "recorded_at" }
        }
    }

    // attendance.meeting_id -> meeting (id): association-derived default matches.
    association(source = meeting, target = attendance, id = "assoc-meeting-attendance") {
        source { multiplicity("1") }
        target { multiplicity("0..*"); role = "meetingId" }
    }

    // attendance.member_id -> member (id): association-derived default matches. Safe despite
    // this entity ALSO having represented_by_member_id, because that second FK is modelled as a
    // plain «Column» attribute (see above), never as a competing association — so there is no
    // ordering-dependent collision to worry about here, unlike meeting's four-way case.
    association(source = member, target = attendance, id = "assoc-member-attendance") {
        source { multiplicity("1") }
        target { multiplicity("0..*"); role = "memberId" }
    }

    val resolution = classOf(name = "Resolution") {
        stereotype("Entity") { "tableName" to "resolution"; "kotlinObjectName" to "ResolutionTable" }
        stereotype("Index") { "columns" to listOf("meeting_id"); "name" to "idx_resolution_meeting" }

        // V1.9.402 (V207/V208): meeting_id is nullable; a written resolution points here instead.
        attribute(name = "writtenResolutionId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "written_resolution_id" }
        }
        attribute(name = "proxyVoteCount", type = "Int") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "proxy_vote_count" }
        }
        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
        attribute(name = "number", type = "String") {
            stereotype("Column") { "columnName" to "number"; "sqlType" to "VARCHAR(50)" }
        }
        attribute(name = "title", type = "String") {
            stereotype("Column") { "columnName" to "title"; "sqlType" to "VARCHAR(300)" }
        }
        attribute(name = "text", type = "String") {
            stereotype("Column") { "columnName" to "text"; "sqlType" to "VARCHAR(4000)" }
        }
        attribute(name = "votesYes", type = "Int") {
            stereotype("Column") { "columnName" to "votes_yes" }
        }
        attribute(name = "votesNo", type = "Int") {
            stereotype("Column") { "columnName" to "votes_no" }
        }
        attribute(name = "votesAbstain", type = "Int") {
            stereotype("Column") { "columnName" to "votes_abstain" }
        }
        attribute(name = "quorumMet", type = "Boolean") {
            stereotype("Column") { "columnName" to "quorum_met" }
        }
        attribute(name = "status", type = resolutionStatus) {
            stereotype("Column") { "columnName" to "status"; "enumType" to "network.lapis.cloud.shared.domain.ResolutionStatus" }
        }
        attribute(name = "decidedAt", type = "LocalDateTime") {
            stereotype("Column") { "columnName" to "decided_at" }
        }
        // Real FK -> member (id), NOT NULL. Plain «Column» UUID attribute — association-to-FK
        // naming would derive "member_id", not the real schema's "recorded_by".
        attribute(name = "recordedBy", type = "UUID") {
            stereotype("Column") { "columnName" to "recorded_by"; "fkEntity" to "Member" }
        }
        attribute(name = "resolutionMode", type = resolutionMode) {
            defaultValue = "COMMITTEE_QUORUM"
            stereotype("Column") { "columnName" to "resolution_mode"; "enumType" to "network.lapis.cloud.shared.domain.ResolutionMode" }
        }
        // Forward reference into the (not-yet-modelled-in-this-file) vote domain — plain
        // nullable UUID «Column» attribute, NOT a UML association, exactly like
        // document.current_version_id's circular-reference workaround in the document wave. The
        // vote domain's own script declares the real «FK» association from its side
        // instead (Vote.resolutionId -> Resolution), a clean forward reference since Resolution
        // already exists (as a stub) by then. See the file header comment.
        attribute(name = "voteId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "vote_id" }
        }
        // Same forward-reference workaround as voteId above, but into the election domain.
        attribute(name = "electionId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "election_id" }
        }
        // Same forward-reference workaround as voteId/electionId above, but into the
        // systemic_consensus domain (V0.2.5, 09-systemic-consensus.kuml.kts).
        attribute(name = "systemicConsensusId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "systemic_consensus_id" }
        }
    }

    // resolution.meeting_id -> meeting (id): association-derived default matches.
    // V1.9.402 (V208): nullable -- a written resolution has no meeting.
    association(source = meeting, target = resolution, id = "assoc-meeting-resolution") {
        source { multiplicity("0..1") }
        target { multiplicity("0..*"); role = "meetingId" }
    }

    // resolution.agenda_item_id -> agendaItem (id): association-derived default
    // matches. Nullable on the resolution side (0..1 target multiplicity in
    // UmlToErmTransformer's role-based FK-nullability derivation).
    association(source = agendaItem, target = resolution, id = "assoc-agenda_item-resolution") {
        source { multiplicity("0..1") }
        target { multiplicity("0..*"); role = "agendaItemId" }
    }

    val motion = classOf(name = "Motion") {
        stereotype("Entity") { "tableName" to "motion"; "kotlinObjectName" to "MotionTable" }
        stereotype("Index") { "columns" to listOf("target_committee_id"); "name" to "idx_motion_target_committee" }
        stereotype("Index") { "columns" to listOf("status"); "name" to "idx_motion_status" }
        stereotype("Index") { "columns" to listOf("submitter_member_id"); "name" to "idx_motion_submitter" }
        stereotype("Index") { "columns" to listOf("meeting_id"); "name" to "idx_motion_meeting" }
        // V0.2.6 Änderungsantrag: index on the self-referential FK for efficient
        // "list this main Motion's amendments" lookups (listMotions(amendsMotionId=...)).
        stereotype("Index") { "columns" to listOf("amends_motion_id"); "name" to "idx_motion_amends_motion" }

        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
        // Real FK -> committee (id), NOT NULL. Plain «Column» UUID attribute — association-to-FK
        // naming would derive "committee_id", not the real schema's "target_committee_id".
        attribute(name = "targetCommitteeId", type = "UUID") {
            stereotype("Column") { "columnName" to "target_committee_id"; "fkEntity" to "Committee" }
        }
        attribute(name = "title", type = "String") {
            stereotype("Column") { "columnName" to "title"; "sqlType" to "VARCHAR(300)" }
        }
        attribute(name = "rationale", type = "String") {
            stereotype("Column") { "columnName" to "rationale"; "sqlType" to "VARCHAR(4000)" }
        }
        attribute(name = "text", type = "String") {
            stereotype("Column") { "columnName" to "text"; "sqlType" to "VARCHAR(4000)" }
        }
        // Real FK -> member (id), NOT NULL. Plain «Column» UUID attribute — association-to-FK
        // naming would derive "member_id", not the real schema's "submitter_member_id".
        attribute(name = "submitterMemberId", type = "UUID") {
            stereotype("Column") { "columnName" to "submitter_member_id"; "fkEntity" to "Member" }
        }
        attribute(name = "status", type = motionStatus) {
            stereotype("Column") { "columnName" to "status"; "enumType" to "network.lapis.cloud.shared.domain.MotionStatus" }
        }
        attribute(name = "submittedAt", type = "LocalDateTime") {
            stereotype("Column") { "columnName" to "submitted_at" }
        }
        // Real FK -> member (id), nullable. Plain «Column» UUID attribute — association-to-FK
        // naming would derive "member_id", not the real schema's "reviewed_by".
        attribute(name = "reviewedBy", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "reviewed_by"; "fkEntity" to "Member" }
        }
        attribute(name = "reviewedAt", type = "LocalDateTime") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "reviewed_at" }
        }
        attribute(name = "reviewNote", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "review_note"; "sqlType" to "VARCHAR(1000)" }
        }
        attribute(name = "withdrawnAt", type = "LocalDateTime") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "withdrawn_at" }
        }
        // Real FK -> motion (id) itself, nullable, genuinely SELF-referential (V0.2.6
        // Änderungsantrag support). UmlToErmTransformer skips self-referential UML associations,
        // and there is no «Column».fkEntity workaround for a self-reference either (fkEntity
        // targets a DIFFERENT already-declared entity) -- plain nullable UUID «Column» attribute,
        // no fkEntity tag, exactly matching document_folder.parent_folder_id's established
        // precedent (02-document.kuml.kts file header). The real FK constraint is consequently
        // absent from the generated baseline too, same deliberate trade-off as parent_folder_id --
        // not a new regression class.
        attribute(name = "amendsMotionId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "amends_motion_id" }
        }
        // Current, possibly-amended working text -- null while unamended. See MotionDto KDoc
        // (lapis-shared) for the full amendment mechanic.
        attribute(name = "currentText", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "current_text"; "sqlType" to "VARCHAR(4000)" }
        }
        // V1.9.376: reason of an urgent scheduling after the motion deadline (procedural note, no member reference).
        attribute(name = "scheduledUrgentReason", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "scheduled_urgent_reason"; "sqlType" to "VARCHAR(1000)" }
        }
    }

    // motion.meeting_id -> meeting (id): association-derived default matches. Nullable.
    association(source = meeting, target = motion, id = "assoc-meeting-motion") {
        source { multiplicity("0..1") }
        target { multiplicity("0..*"); role = "meetingId" }
    }

    // motion.agenda_item_id -> agendaItem (id): association-derived default
    // matches. Nullable.
    association(source = agendaItem, target = motion, id = "assoc-agenda_item-motion") {
        source { multiplicity("0..1") }
        target { multiplicity("0..*"); role = "agendaItemId" }
    }

    // motion.resolution_id -> resolution (id): association-derived default matches. Nullable.
    association(source = resolution, target = motion, id = "assoc-resolution-motion") {
        source { multiplicity("0..1") }
        target { multiplicity("0..*"); role = "resolutionId" }
    }

    // ---- V1.9.239 "Protokollentwurf in der Sitzung" (Welle D1), migration V129__meeting_protocol_draft.sql ----
    // protocol_draft (one per Sitzung, created by the first WRITE), protocol_draft_block (the plain text of one agenda item, versioned for
    // optimistic concurrency -- NO updated_by on purpose, the audit log says who wrote) and protocol_draft_task (a task noted in the draft).
    // The foreign keys are pinned with «Column».fkEntity, the same way agenda_item.presenter_member_id is. Plain SQL CHECKs (phase,
    // version >= 0) and the unique constraints are in V129 (not expressible in the ERM profile). No CASCADE anywhere.
    val protocolDraftPhase = enumOf(name = "ProtocolDraftPhase") {
        literal(name = "DRAFT")
        literal(name = "LOCKED") // hook for the finalisation of a later wave; D1 never writes it
    }

    val protocolDraft = classOf(name = "ProtocolDraft") {
        stereotype("Entity") { "tableName" to "protocol_draft"; "kotlinObjectName" to "ProtocolDraftTable" }
        stereotype("Index") { "columns" to listOf("meeting_id"); "unique" to true; "name" to "uq_protocol_draft_meeting" }

        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
        attribute(name = "meetingId", type = "UUID") {
            stereotype("Column") { "columnName" to "meeting_id"; "fkEntity" to "Meeting" }
        }
        attribute(name = "phase", type = protocolDraftPhase) {
            stereotype("Column") {
                "columnName" to "phase"
                "sqlType" to "VARCHAR(6)"
                "enumType" to "network.lapis.cloud.shared.domain.ProtocolDraftPhase"
            }
        }
        attribute(name = "createdAt", type = "LocalDateTime") {
            stereotype("Column") { "columnName" to "created_at" }
        }
        attribute(name = "updatedAt", type = "LocalDateTime") {
            stereotype("Column") { "columnName" to "updated_at" }
        }
        // V1.9.240 (V130): the draft is a correction of that version, with the note that says what is corrected.
        attribute(name = "correctionOfVersionNo", type = "Int") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "correction_of_version_no" }
        }
        attribute(name = "correctionNote", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "correction_note"; "sqlType" to "VARCHAR(4000)" }
        }
    }

    val protocolDraftBlock = classOf(name = "ProtocolDraftBlock") {
        stereotype("Entity") { "tableName" to "protocol_draft_block"; "kotlinObjectName" to "ProtocolDraftBlockTable" }
        stereotype("Index") {
            "columns" to listOf("draft_id", "agenda_item_id")
            "unique" to true
            "name" to "uq_protocol_draft_block_item"
        }

        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
        attribute(name = "draftId", type = "UUID") {
            stereotype("Column") { "columnName" to "draft_id"; "fkEntity" to "ProtocolDraft" }
        }
        attribute(name = "agendaItemId", type = "UUID") {
            stereotype("Column") { "columnName" to "agenda_item_id"; "fkEntity" to "AgendaItem" }
        }
        attribute(name = "body", type = "String") {
            stereotype("Column") { "columnName" to "body"; "sqlType" to "VARCHAR(8000)" }
        }
        attribute(name = "version", type = "Long") {
            stereotype("Column") { "columnName" to "version" }
        }
        attribute(name = "updatedAt", type = "LocalDateTime") {
            stereotype("Column") { "columnName" to "updated_at" }
        }
    }

    val protocolDraftTask = classOf(name = "ProtocolDraftTask") {
        stereotype("Entity") { "tableName" to "protocol_draft_task"; "kotlinObjectName" to "ProtocolDraftTaskTable" }
        stereotype("Index") { "columns" to listOf("draft_id"); "name" to "idx_protocol_draft_task_draft" }
        stereotype("Index") { "columns" to listOf("assignee_member_id"); "name" to "idx_protocol_draft_task_assignee" }

        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
        attribute(name = "draftId", type = "UUID") {
            stereotype("Column") { "columnName" to "draft_id"; "fkEntity" to "ProtocolDraft" }
        }
        attribute(name = "agendaItemId", type = "UUID") {
            stereotype("Column") { "columnName" to "agenda_item_id"; "fkEntity" to "AgendaItem" }
        }
        attribute(name = "assigneeMemberId", type = "UUID") {
            stereotype("Column") { "columnName" to "assignee_member_id"; "fkEntity" to "Member" }
        }
        attribute(name = "description", type = "String") {
            stereotype("Column") { "columnName" to "description"; "sqlType" to "VARCHAR(500)" }
        }
        attribute(name = "dueDate", type = "LocalDate") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "due_date" }
        }
        attribute(name = "createdAt", type = "LocalDateTime") {
            stereotype("Column") { "columnName" to "created_at" }
        }
        // V1.9.240 (V130): the stable key of the task across versions (NULL until the task is first finalised).
        attribute(name = "taskKey", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "task_key" }
        }
    }

    // ---- V1.9.240 "Protokoll fertigstellen" (Welle D2), migration V130__meeting_protocol_versions.sql ----
    // The finalised, immutable versions of the Protokoll of a Sitzung and everything around them. UNIQUE constraints and CHECKs are in V130.
    val protocolVersionStatus = enumOf(name = "ProtocolVersionStatus") {
        literal(name = "AWAITING_CONFIRMATION")
        literal(name = "CONFIRMED")
        literal(name = "SUPERSEDED")
    }

    val protocolConfirmationMode = enumOf(name = "ProtocolConfirmationMode") {
        literal(name = "APP_CONFIRMATION")
        literal(name = "PLATFORM_SEAL")
        literal(name = "QES")
    }

    val protocolConfirmationRole = enumOf(name = "ProtocolConfirmationRole") {
        literal(name = "LEAD")
        literal(name = "MINUTES")
    }

    val protocolVersion = classOf(name = "ProtocolVersion") {
        stereotype("Entity") { "tableName" to "protocol_version"; "kotlinObjectName" to "ProtocolVersionTable" }
        stereotype("Index") { "columns" to listOf("meeting_id", "version_no"); "unique" to true; "name" to "uq_protocol_version_meeting_no" }
        stereotype("Index") { "columns" to listOf("finalised_by"); "name" to "idx_protocol_version_finalised_by" }

        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
        attribute(name = "meetingId", type = "UUID") {
            stereotype("Column") { "columnName" to "meeting_id"; "fkEntity" to "Meeting" }
        }
        attribute(name = "versionNo", type = "Int") {
            stereotype("Column") { "columnName" to "version_no" }
        }
        attribute(name = "contentJson", type = "String") {
            stereotype("Column") { "columnName" to "content_json"; "sqlType" to "TEXT" }
        }
        attribute(name = "contentSha256", type = "String") {
            stereotype("Column") { "columnName" to "content_sha256"; "sqlType" to "VARCHAR(64)" }
        }
        attribute(name = "correctionNote", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "correction_note"; "sqlType" to "VARCHAR(4000)" }
        }
        attribute(name = "finalisedBy", type = "UUID") {
            stereotype("Column") { "columnName" to "finalised_by"; "fkEntity" to "Member" }
        }
        attribute(name = "finalisedAt", type = "LocalDateTime") {
            stereotype("Column") { "columnName" to "finalised_at" }
        }
        attribute(name = "confirmationMode", type = protocolConfirmationMode) {
            stereotype("Column") {
                "columnName" to "confirmation_mode"
                "sqlType" to "VARCHAR(16)"
                "enumType" to "network.lapis.cloud.shared.domain.ProtocolConfirmationMode"
            }
        }
        attribute(name = "minutesRequired", type = "Boolean") {
            stereotype("Column") { "columnName" to "minutes_required" }
        }
        attribute(name = "status", type = protocolVersionStatus) {
            stereotype("Column") {
                "columnName" to "status"
                "sqlType" to "VARCHAR(21)"
                "enumType" to "network.lapis.cloud.shared.domain.ProtocolVersionStatus"
            }
        }
        attribute(name = "pdfDocumentVersionId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "pdf_document_version_id"; "fkEntity" to "DocumentVersion" }
        }
    }

    val protocolVersionConfirmation = classOf(name = "ProtocolVersionConfirmation") {
        stereotype("Entity") {
            "tableName" to "protocol_version_confirmation"
            "kotlinObjectName" to "ProtocolVersionConfirmationTable"
        }
        stereotype("Index") { "columns" to listOf("version_id", "role"); "unique" to true; "name" to "uq_protocol_confirmation_role" }
        stereotype("Index") { "columns" to listOf("member_id"); "name" to "idx_protocol_confirmation_member" }

        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
        attribute(name = "versionId", type = "UUID") {
            stereotype("Column") { "columnName" to "version_id"; "fkEntity" to "ProtocolVersion" }
        }
        attribute(name = "memberId", type = "UUID") {
            stereotype("Column") { "columnName" to "member_id"; "fkEntity" to "Member" }
        }
        attribute(name = "role", type = protocolConfirmationRole) {
            stereotype("Column") {
                "columnName" to "role"
                "sqlType" to "VARCHAR(7)"
                "enumType" to "network.lapis.cloud.shared.domain.ProtocolConfirmationRole"
            }
        }
        attribute(name = "confirmedAt", type = "LocalDateTime") {
            stereotype("Column") { "columnName" to "confirmed_at" }
        }
    }

    val protocolVersionTask = classOf(name = "ProtocolVersionTask") {
        stereotype("Entity") { "tableName" to "protocol_version_task"; "kotlinObjectName" to "ProtocolVersionTaskTable" }
        stereotype("Index") { "columns" to listOf("version_id", "task_key"); "unique" to true; "name" to "uq_protocol_version_task_key" }
        stereotype("Index") { "columns" to listOf("assignee_member_id"); "name" to "idx_protocol_version_task_assignee" }

        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
        attribute(name = "versionId", type = "UUID") {
            stereotype("Column") { "columnName" to "version_id"; "fkEntity" to "ProtocolVersion" }
        }
        attribute(name = "taskKey", type = "UUID") {
            stereotype("Column") { "columnName" to "task_key" }
        }
        attribute(name = "assigneeMemberId", type = "UUID") {
            stereotype("Column") { "columnName" to "assignee_member_id"; "fkEntity" to "Member" }
        }
        attribute(name = "dueDate", type = "LocalDate") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "due_date" }
        }
        attribute(name = "description", type = "String") {
            stereotype("Column") { "columnName" to "description"; "sqlType" to "VARCHAR(500)" }
        }
    }

    val protocolTaskStatus = classOf(name = "ProtocolTaskStatus") {
        stereotype("Entity") { "tableName" to "protocol_task_status"; "kotlinObjectName" to "ProtocolTaskStatusTable" }
        stereotype("Index") { "columns" to listOf("assignee_member_id"); "name" to "idx_protocol_task_status_assignee" }

        attribute(name = "taskKey", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "task_key" }
        }
        attribute(name = "meetingId", type = "UUID") {
            stereotype("Column") { "columnName" to "meeting_id"; "fkEntity" to "Meeting" }
        }
        attribute(name = "assigneeMemberId", type = "UUID") {
            stereotype("Column") { "columnName" to "assignee_member_id"; "fkEntity" to "Member" }
        }
        attribute(name = "doneAt", type = "LocalDateTime") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "done_at" }
        }
        attribute(name = "updatedAt", type = "LocalDateTime") {
            stereotype("Column") { "columnName" to "updated_at" }
        }
    }

    // V1.9.369 -- attachments on motions (V188). motion_id is NULL while the upload is pending (owned by uploader_id); it is assigned when the
    // uploader submits the motion (submitMotionWithAttachments). FKs are plain «Column» attributes with fkEntity. No ON DELETE CASCADE
    // (repo convention): rows and files are deleted in code. storage_key is 'motion/{uploaderId}/{attachmentId}.bin', fixed at upload.
    val motionAttachment = classOf(name = "MotionAttachment") {
        stereotype("Entity") { "tableName" to "motion_attachment"; "kotlinObjectName" to "MotionAttachmentTable" }
        stereotype("Index") { "columns" to listOf("storage_key"); "unique" to true; "name" to "uq_mota_storage_key" }
        stereotype("Index") { "columns" to listOf("motion_id", "created_at", "id"); "name" to "idx_mota_motion" }
        stereotype("Index") { "columns" to listOf("uploader_id", "motion_id"); "name" to "idx_mota_uploader" }
        stereotype("Index") { "columns" to listOf("created_at"); "name" to "idx_mota_created" }

        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
        // NULL == pending upload.
        attribute(name = "motionId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "motion_id"; "fkEntity" to "Motion" }
        }
        attribute(name = "uploaderId", type = "UUID") {
            stereotype("Column") { "columnName" to "uploader_id"; "fkEntity" to "Member" }
        }
        attribute(name = "storageKey", type = "String") {
            stereotype("Column") { "columnName" to "storage_key"; "sqlType" to "VARCHAR(200)" }
        }
        attribute(name = "originalFilename", type = "String") {
            stereotype("Column") { "columnName" to "original_filename"; "sqlType" to "VARCHAR(120)" }
        }
        attribute(name = "nameKey", type = "String") {
            stereotype("Column") { "columnName" to "name_key"; "sqlType" to "VARCHAR(120)" }
        }
        attribute(name = "mimeType", type = "String") {
            stereotype("Column") { "columnName" to "mime_type"; "sqlType" to "VARCHAR(100)" }
        }
        // Only txt/csv: 'UTF-8' | 'windows-1252'.
        attribute(name = "textCharset", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "text_charset"; "sqlType" to "VARCHAR(16)" }
        }
        attribute(name = "sizeBytes", type = "Long") {
            stereotype("Column") { "columnName" to "size_bytes" }
        }
        attribute(name = "sha256", type = "String") {
            stereotype("Column") { "columnName" to "sha256"; "sqlType" to "VARCHAR(64)" }
        }
        // Class A (server clock).
        attribute(name = "createdAt", type = "LocalDateTime") {
            stereotype("Column") { "columnName" to "created_at" }
        }
    }

    // V1.9.377 -- attachments on agenda items (V193). FKs are plain «Column» attributes with fkEntity. No ON DELETE CASCADE (repo
    // convention): rows are deleted in code, files only after the commit. storage_key is 'agenda/{agendaItemId}/{attachmentId}.bin'.
    val agendaItemAttachment = classOf(name = "AgendaItemAttachment") {
        stereotype("Entity") { "tableName" to "agenda_item_attachment"; "kotlinObjectName" to "AgendaItemAttachmentTable" }
        stereotype("Index") { "columns" to listOf("storage_key"); "unique" to true; "name" to "uq_agatt_storage_key" }
        stereotype("Index") { "columns" to listOf("agenda_item_id", "created_at", "id"); "name" to "idx_agatt_item" }
        stereotype("Index") { "columns" to listOf("uploader_id", "created_at"); "name" to "idx_agatt_uploader" }

        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
        attribute(name = "agendaItemId", type = "UUID") {
            stereotype("Column") { "columnName" to "agenda_item_id"; "fkEntity" to "AgendaItem" }
        }
        attribute(name = "uploaderId", type = "UUID") {
            stereotype("Column") { "columnName" to "uploader_id"; "fkEntity" to "Member" }
        }
        attribute(name = "storageKey", type = "String") {
            stereotype("Column") { "columnName" to "storage_key"; "sqlType" to "VARCHAR(200)" }
        }
        attribute(name = "originalFilename", type = "String") {
            stereotype("Column") { "columnName" to "original_filename"; "sqlType" to "VARCHAR(120)" }
        }
        attribute(name = "nameKey", type = "String") {
            stereotype("Column") { "columnName" to "name_key"; "sqlType" to "VARCHAR(120)" }
        }
        attribute(name = "mimeType", type = "String") {
            stereotype("Column") { "columnName" to "mime_type"; "sqlType" to "VARCHAR(100)" }
        }
        // Only txt/csv: 'UTF-8' | 'windows-1252'.
        attribute(name = "textCharset", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "text_charset"; "sqlType" to "VARCHAR(16)" }
        }
        attribute(name = "sizeBytes", type = "Long") {
            stereotype("Column") { "columnName" to "size_bytes" }
        }
        attribute(name = "sha256", type = "String") {
            stereotype("Column") { "columnName" to "sha256"; "sqlType" to "VARCHAR(64)" }
        }
        // Class A (server clock).
        attribute(name = "createdAt", type = "LocalDateTime") {
            stereotype("Column") { "columnName" to "created_at" }
        }
    }

    val votingProxy = classOf(name = "VotingProxy") {
        stereotype("Entity") { "tableName" to "voting_proxy"; "kotlinObjectName" to "VotingProxyTable" }

        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
        attribute(name = "meetingId", type = "UUID") {
            stereotype("Column") { "columnName" to "meeting_id" }
        }
        attribute(name = "grantorMemberId", type = "UUID") {
            stereotype("Column") { "columnName" to "grantor_member_id" }
        }
        attribute(name = "holderMemberId", type = "UUID") {
            stereotype("Column") { "columnName" to "holder_member_id" }
        }
        attribute(name = "status", type = "String") {
            stereotype("Column") { "columnName" to "status" }
        }
        attribute(name = "statusReason", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "status_reason" }
        }
        attribute(name = "channel", type = "String") {
            stereotype("Column") { "columnName" to "channel" }
        }
        attribute(name = "declaredAt", type = "LocalDateTime") {
            stereotype("Column") { "columnName" to "declared_at" }
        }
        attribute(name = "paperPresentedAt", type = "LocalDateTime") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "paper_presented_at" }
        }
        attribute(name = "recordedBy", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "recorded_by" }
        }
        attribute(name = "statusChangedAt", type = "LocalDateTime") {
            stereotype("Column") { "columnName" to "status_changed_at" }
        }
        attribute(name = "statusChangedBy", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "status_changed_by" }
        }
        attribute(name = "openGrantorKey", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "open_grantor_key" }
        }
    }

    val writtenResolution = classOf(name = "WrittenResolution") {
        stereotype("Entity") { "tableName" to "written_resolution"; "kotlinObjectName" to "WrittenResolutionTable" }

        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
        attribute(name = "committeeId", type = "UUID") {
            stereotype("Column") { "columnName" to "committee_id" }
        }
        attribute(name = "title", type = "String") {
            stereotype("Column") { "columnName" to "title" }
        }
        attribute(name = "text", type = "String") {
            stereotype("Column") { "columnName" to "text" }
        }
        attribute(name = "rule", type = "String") {
            stereotype("Column") { "columnName" to "rule" }
        }
        attribute(name = "majority", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "majority" }
        }
        attribute(name = "status", type = "String") {
            stereotype("Column") { "columnName" to "status" }
        }
        attribute(name = "notReachedReason", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "not_reached_reason" }
        }
        attribute(name = "startedBy", type = "UUID") {
            stereotype("Column") { "columnName" to "started_by" }
        }
        attribute(name = "startedAt", type = "LocalDateTime") {
            stereotype("Column") { "columnName" to "started_at" }
        }
        attribute(name = "closesAt", type = "LocalDateTime") {
            stereotype("Column") { "columnName" to "closes_at" }
        }
        attribute(name = "electorateFrozenAt", type = "LocalDateTime") {
            stereotype("Column") { "columnName" to "electorate_frozen_at" }
        }
        attribute(name = "electorateCount", type = "Int") {
            stereotype("Column") { "columnName" to "electorate_count" }
        }
        attribute(name = "decidedAt", type = "LocalDateTime") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "decided_at" }
        }
        attribute(name = "votesYes", type = "Int") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "votes_yes" }
        }
        attribute(name = "votesNo", type = "Int") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "votes_no" }
        }
        attribute(name = "votesAbstain", type = "Int") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "votes_abstain" }
        }
        attribute(name = "votesMissing", type = "Int") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "votes_missing" }
        }
        attribute(name = "resolutionId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "resolution_id" }
        }
    }

    val writtenResolutionEligibleVoter = classOf(name = "WrittenResolutionEligibleVoter") {
        stereotype("Entity") { "tableName" to "written_resolution_eligible_voter"; "kotlinObjectName" to "WrittenResolutionEligibleVoterTable" }

        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
        attribute(name = "writtenResolutionId", type = "UUID") {
            stereotype("Column") { "columnName" to "written_resolution_id" }
        }
        attribute(name = "memberId", type = "UUID") {
            stereotype("Column") { "columnName" to "member_id" }
        }
    }

    val writtenResolutionBallot = classOf(name = "WrittenResolutionBallot") {
        stereotype("Entity") { "tableName" to "written_resolution_ballot"; "kotlinObjectName" to "WrittenResolutionBallotTable" }

        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
        attribute(name = "writtenResolutionId", type = "UUID") {
            stereotype("Column") { "columnName" to "written_resolution_id" }
        }
        attribute(name = "memberId", type = "UUID") {
            stereotype("Column") { "columnName" to "member_id" }
        }
        attribute(name = "answer", type = "String") {
            stereotype("Column") { "columnName" to "answer" }
        }
        attribute(name = "castAt", type = "LocalDateTime") {
            stereotype("Column") { "columnName" to "cast_at" }
        }
    }
}
