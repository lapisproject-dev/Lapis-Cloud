// Push notification domain -- push_device and push_outbox (V195__push_core.sql).
//
// Welle V1.9.379 "Push-Kern Web und Server". One push_device row per registered browser (channel WEB) or app (channel FCM); push_outbox
// holds at most one open notification per device.
//
// DECISIONS THAT SHAPE THE TABLES -- do not "repair" any of them:
//   * push_device.session_id has NO foreign key to session: SessionStore.purgeExpired must never be blocked by a device row. The binding
//     is enforced by SessionStore (same transaction) and re-checked before every send.
//   * Both tables are EXCLUDED from the organization backup (OrganizationSchemaCatalog.EXCLUDED_TABLES): sealed device tokens are
//     credentials bound to this instance; after a restore devices register again.
//   * push_outbox rows are DELETED after success or final failure (no terminal status), so a plain UNIQUE(device_id) replaces a partial index.
//   * Written only by PushDeviceStore (a tripwire test pins it).
//   * SQL only, V195 (not expressible in the ERM profile): the CHECKs chk_push_device_* and chk_push_outbox_*.
//
// DSGVO -- member_id is personal data; network.lapis.cloud.server.dsgvo.PushDevicePersonalData covers both tables.
import dev.kuml.profile.erm.ermMappingProfile
import dev.kuml.uml.Multiplicity
import dev.kuml.uml.dsl.applyProfile
import dev.kuml.uml.dsl.stereotype

classDiagram(name = "Push") {
    applyProfile(ermMappingProfile)

    val member =
        classOf(name = "Member") {
            stereotype("Entity") { "tableName" to "member"; "kotlinObjectName" to "MemberTable" }
            attribute(name = "id", type = "UUID") {
                stereotype("Id")
                stereotype("Column") { "columnName" to "id" }
            }
        }

    val device =
        classOf(name = "PushDevice") {
            stereotype("Entity") { "tableName" to "push_device"; "kotlinObjectName" to "PushDeviceTable" }
            stereotype("Index") { "columns" to listOf("token_hash"); "unique" to true; "name" to "uq_push_device_token_hash" }
            stereotype("Index") { "columns" to listOf("member_id"); "name" to "idx_push_device_member" }
            stereotype("Index") { "columns" to listOf("session_id"); "name" to "idx_push_device_session" }

            attribute(name = "id", type = "UUID") {
                stereotype("Id")
                stereotype("Column") { "columnName" to "id" }
            }
            attribute(name = "memberId", type = "UUID") {
                stereotype("Column") { "columnName" to "member_id"; "fkEntity" to "Member" }
            }
            attribute(name = "sessionId", type = "UUID") {
                stereotype("Column") { "columnName" to "session_id" }
            }
            attribute(name = "channel", type = "String") {
                stereotype("Column") { "columnName" to "channel"; "sqlType" to "VARCHAR(8)" }
            }
            attribute(name = "label", type = "String") {
                stereotype("Column") { "columnName" to "label"; "sqlType" to "VARCHAR(10)" }
            }
            attribute(name = "tokenSealed", type = "String") {
                stereotype("Column") { "columnName" to "token_sealed"; "sqlType" to "VARCHAR(4096)" }
            }
            attribute(name = "tokenHash", type = "String") {
                stereotype("Column") { "columnName" to "token_hash"; "sqlType" to "VARCHAR(64)" }
            }
            attribute(name = "createdAt", type = "LocalDateTime") {
                stereotype("Column") { "columnName" to "created_at" }
            }
            attribute(name = "lastNotifiedAt", type = "LocalDateTime") {
                multiplicity = Multiplicity(0, 1)
                stereotype("Column") { "columnName" to "last_notified_at" }
            }
            attribute(name = "lastSuccessAt", type = "LocalDateTime") {
                multiplicity = Multiplicity(0, 1)
                stereotype("Column") { "columnName" to "last_success_at" }
            }
            attribute(name = "failureCount", type = "Int") {
                defaultValue = "0"
                stereotype("Column") { "columnName" to "failure_count" }
            }
            attribute(name = "disabledAt", type = "LocalDateTime") {
                multiplicity = Multiplicity(0, 1)
                stereotype("Column") { "columnName" to "disabled_at" }
            }
        }

    val outbox =
        classOf(name = "PushOutbox") {
            stereotype("Entity") { "tableName" to "push_outbox"; "kotlinObjectName" to "PushOutboxTable" }
            stereotype("Index") { "columns" to listOf("device_id"); "unique" to true; "name" to "uq_push_outbox_device" }
            stereotype("Index") { "columns" to listOf("status", "next_attempt_at"); "name" to "idx_push_outbox_due" }

            attribute(name = "id", type = "UUID") {
                stereotype("Id")
                stereotype("Column") { "columnName" to "id" }
            }
            attribute(name = "deviceId", type = "UUID") {
                stereotype("Column") { "columnName" to "device_id"; "fkEntity" to "PushDevice" }
            }
            attribute(name = "createdAt", type = "LocalDateTime") {
                stereotype("Column") { "columnName" to "created_at" }
            }
            attribute(name = "attempts", type = "Int") {
                defaultValue = "0"
                stereotype("Column") { "columnName" to "attempts" }
            }
            attribute(name = "nextAttemptAt", type = "LocalDateTime") {
                stereotype("Column") { "columnName" to "next_attempt_at" }
            }
            attribute(name = "status", type = "String") {
                stereotype("Column") { "columnName" to "status"; "sqlType" to "VARCHAR(8)" }
            }
            attribute(name = "claimedAt", type = "LocalDateTime") {
                multiplicity = Multiplicity(0, 1)
                stereotype("Column") { "columnName" to "claimed_at" }
            }
            attribute(name = "rearm", type = "Boolean") {
                defaultValue = "FALSE"
                stereotype("Column") { "columnName" to "rearm" }
            }
            attribute(name = "categories", type = "Int") {
                defaultValue = "1"
                stereotype("Column") { "columnName" to "categories"; "sqlType" to "SMALLINT" }
            }
            attribute(name = "deliverUntil", type = "LocalDateTime") {
                multiplicity = Multiplicity(0, 1)
                stereotype("Column") { "columnName" to "deliver_until" }
            }
        }
}
