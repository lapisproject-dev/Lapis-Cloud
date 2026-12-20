// Invitation consent domain -- member_invitation_mail_consent (V194__member_invitation_mail_consent.sql).
//
// Welle V1.9.378 "Einwilligung in E-Mail-Einladungen". Append-only ledger: a consent row is never deleted by the application (only by the DSGVO
// erasure of its subject), a revocation fills revoked_at / revoked_by / revocation_evidence and releases the slot.
//
// DECISIONS THAT SHAPE THE TABLE -- do not "repair" any of them:
//   * active_member_id is a nullable UNIQUE column (slot pattern of V190): at most one active consent per member.
//   * Written only by InvitationConsentStore (a tripwire test pins it).
//   * SQL only, V194 (not expressible in the ERM profile): the CHECKs chk_mimc_evidence, chk_mimc_revocation_evidence,
//     chk_mimc_revoked_all_or_none, chk_mimc_active_slot, chk_mimc_reference and chk_mimc_self_online.
//
// The two settings columns live in 11-organization-settings.kuml.kts; the delivery columns (consent_gap, consent_required) belong to the
// hand-written invitation tables, which are not modelled.
//
// DSGVO -- member_id, recorded_by, revoked_by and address are personal data; network.lapis.cloud.server.dsgvo.GovernancePersonalData covers them.
import dev.kuml.profile.erm.ermMappingProfile
import dev.kuml.uml.Multiplicity
import dev.kuml.uml.dsl.applyProfile
import dev.kuml.uml.dsl.stereotype

classDiagram(name = "InvitationConsent") {
    applyProfile(ermMappingProfile)

    val member =
        classOf(name = "Member") {
            stereotype("Entity") { "tableName" to "member"; "kotlinObjectName" to "MemberTable" }
            attribute(name = "id", type = "UUID") {
                stereotype("Id")
                stereotype("Column") { "columnName" to "id" }
            }
        }

    // Literal order is load-bearing (= network.lapis.cloud.shared.domain.InvitationConsentEvidence).
    val evidence =
        enumOf(name = "InvitationConsentEvidence") {
            literal(name = "SELF_ONLINE")
            literal(name = "WRITTEN_ON_FILE")
        }

    val consent =
        classOf(name = "MemberInvitationMailConsent") {
            stereotype("Entity") { "tableName" to "member_invitation_mail_consent"; "kotlinObjectName" to "MemberInvitationMailConsentTable" }
            stereotype("Index") { "columns" to listOf("active_member_id"); "unique" to true; "name" to "uq_mimc_active_member" }
            stereotype("Index") { "columns" to listOf("member_id"); "name" to "idx_mimc_member" }
            stereotype("Index") { "columns" to listOf("recorded_by"); "name" to "idx_mimc_recorded_by" }
            stereotype("Index") { "columns" to listOf("revoked_by"); "name" to "idx_mimc_revoked_by" }

            attribute(name = "id", type = "UUID") {
                stereotype("Id")
                stereotype("Column") { "columnName" to "id" }
            }
            attribute(name = "memberId", type = "UUID") {
                stereotype("Column") { "columnName" to "member_id"; "fkEntity" to "Member" }
            }
            attribute(name = "address", type = "String") {
                stereotype("Column") { "columnName" to "address"; "sqlType" to "VARCHAR(254)" }
            }
            attribute(name = "evidence", type = "String") {
                stereotype("Column") { "columnName" to "evidence"; "sqlType" to "VARCHAR(16)"; "enumType" to "network.lapis.cloud.shared.domain.InvitationConsentEvidence" }
            }
            attribute(name = "grantedOn", type = "LocalDate") {
                stereotype("Column") { "columnName" to "granted_on" }
            }
            attribute(name = "reference", type = "String") {
                multiplicity = Multiplicity(0, 1)
                stereotype("Column") { "columnName" to "reference"; "sqlType" to "VARCHAR(80)" }
            }
            attribute(name = "recordedAt", type = "LocalDateTime") {
                stereotype("Column") { "columnName" to "recorded_at" }
            }
            attribute(name = "recordedBy", type = "UUID") {
                stereotype("Column") { "columnName" to "recorded_by"; "fkEntity" to "Member" }
            }
            attribute(name = "revokedAt", type = "LocalDateTime") {
                multiplicity = Multiplicity(0, 1)
                stereotype("Column") { "columnName" to "revoked_at" }
            }
            attribute(name = "revokedBy", type = "UUID") {
                multiplicity = Multiplicity(0, 1)
                stereotype("Column") { "columnName" to "revoked_by"; "fkEntity" to "Member" }
            }
            attribute(name = "revocationEvidence", type = "String") {
                multiplicity = Multiplicity(0, 1)
                stereotype("Column") { "columnName" to "revocation_evidence"; "sqlType" to "VARCHAR(16)"; "enumType" to "network.lapis.cloud.shared.domain.InvitationConsentEvidence" }
            }
            attribute(name = "activeMemberId", type = "UUID") {
                multiplicity = Multiplicity(0, 1)
                stereotype("Column") { "columnName" to "active_member_id" }
            }
        }
}
