package network.lapis.cloud.server.backup

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import network.lapis.cloud.server.auction.federation.AuctionFederationStore
import network.lapis.cloud.server.auction.federation.AuctionWithdrawalTarget
import network.lapis.cloud.server.backup.OrganizationSchemaCatalog.TableMetadata
import network.lapis.cloud.server.carpool.CarpoolFederationStore
import network.lapis.cloud.server.carpool.CarpoolTeaserTombstonePolicy
import network.lapis.cloud.server.carpool.CarpoolWithdrawalTarget
import network.lapis.cloud.server.crypto.SecretBox
import network.lapis.cloud.server.crypto.SecretBoxException
import network.lapis.cloud.server.economy.oracle.NO_LEGACY_CUTOFF
import network.lapis.cloud.server.economy.oracle.RawValuesCutoff
import network.lapis.cloud.server.economy.oracle.RawValuesCutoffHolder
import network.lapis.cloud.server.mail.MembershipDecisionTexts
import network.lapis.cloud.server.ops.MaintenanceGate
import network.lapis.cloud.server.ops.RestoreBusyException
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.shared.domain.AuctionCurrencies
import network.lapis.cloud.shared.domain.BackupOperationStatus
import network.lapis.cloud.shared.domain.BackupOperationType
import network.lapis.cloud.shared.domain.CountryCodes
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.io.File
import java.security.MessageDigest
import java.sql.Connection
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger {}

/** Thrown when a restore bundle's `formatVersion`/`schemaChecksum` does not match this server's live schema, or its structure is otherwise unreadable/incomplete. */
class IncompatibleBundleException(
    message: String,
) : RuntimeException(message)

/** V1.9.388: the bundle holds no private texts (OMITTED) and the caller did not acknowledge that. Mapped to HTTP 409. */
class OmittedContentNotAcknowledgedException :
    RuntimeException("The bundle does not contain the private texts (direct messages, group chats, preparation notes, attachments)")

/** Thrown when a restore into a non-fresh target is attempted without explicitly opting in via `allowNonEmptyTarget`. */
class NonEmptyTargetException(
    message: String,
) : RuntimeException(message)

/** Thrown when a bundle's content checksum does not match what was actually restored -- see class KDoc "partial-write tradeoff". */
class RestoreIncompleteException(
    message: String,
) : RuntimeException(message)

/**
 * V1.9.332 -- the `mail_language` value of a restored `organization_settings` row. A bundle written before the column existed has no value:
 * the column default `de` applies (an absent key would otherwise be bound as NULL against a NOT NULL column). A value outside the supported
 * codes is refused with a message naming the column.
 */
internal fun withValidMailLanguage(row: JsonObject): JsonObject {
    val value = row["mail_language"]
    if (value == null || value == JsonNull) {
        return JsonObject(row + ("mail_language" to JsonPrimitive(MembershipDecisionTexts.DEFAULT_LANGUAGE)))
    }
    val code = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
    if (code == null || code !in MembershipDecisionTexts.SUPPORTED) {
        throw RestoreIncompleteException(
            "Column 'mail_language' of table 'organization_settings' holds an unsupported language code -- the bundle is invalid " +
                "or comes from an incompatible version. The target instance now holds a partial restore and should be discarded.",
        )
    }
    return row
}

/**
 * V1.9.357 -- the `country_code` of a restored `organization_settings` row: absent or `null` stays `null` (older bundle), a value that is not
 * exactly a selectable code is refused (same rule as [withValidMailLanguage]).
 */
internal fun withValidOrganizationCountryCode(row: JsonObject): JsonObject {
    val value = row["country_code"]
    if (value == null || value == JsonNull) return JsonObject(row + ("country_code" to JsonNull))
    val code = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
    if (CountryCodes.strictCodeOrNull(code) == null) {
        throw RestoreIncompleteException(
            "Column 'country_code' of table 'organization_settings' holds an unsupported country code -- the bundle is invalid " +
                "or comes from an incompatible version. The target instance now holds a partial restore and should be discarded.",
        )
    }
    return row
}

/** V1.9.357 -- `partner_server.remote_country_code` is a cache of foreign data: an invalid value becomes `null`, never an abort. */
internal fun withValidRemoteCountryCode(row: JsonObject): JsonObject {
    val value = row["remote_country_code"]
    val code = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
    return if (CountryCodes.strictCodeOrNull(code) != null) row else JsonObject(row + ("remote_country_code" to JsonNull))
}

/**
 * V1.9.342 -- the `content_language` value of a restored `organization_settings` row (source language of the public content). Same rule as
 * [withValidMailLanguage]: an absent value takes the column default `de`, a value outside the supported codes is refused.
 */
internal fun withValidContentLanguage(row: JsonObject): JsonObject {
    val value = row["content_language"]
    if (value == null || value == JsonNull) {
        return JsonObject(row + ("content_language" to JsonPrimitive(MembershipDecisionTexts.DEFAULT_LANGUAGE)))
    }
    val code = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
    if (code == null || code !in MembershipDecisionTexts.SUPPORTED) {
        throw RestoreIncompleteException(
            "Column 'content_language' of table 'organization_settings' holds an unsupported language code -- the bundle is invalid " +
                "or comes from an incompatible version. The target instance now holds a partial restore and should be discarded.",
        )
    }
    return row
}

/**
 * V1.9.344 -- the `translation_enabled` instance switch of a restored `organization_settings` row is ALWAYS written off: a restore must never
 * switch a text outflow to the operator's translation provider on (the admin decides again on the target instance). An absent value takes the
 * default `false`; a value that is not a JSON boolean is refused.
 */
internal fun withTranslationSwitchOff(row: JsonObject): JsonObject {
    val value = row["translation_enabled"]
    if (value == null || value == JsonNull) {
        return JsonObject(row + ("translation_enabled" to JsonPrimitive(false)))
    }
    val text = (value as? JsonPrimitive)?.takeIf { !it.isString }?.content
    if (text != "true" && text != "false") {
        throw RestoreIncompleteException(
            "Column 'translation_enabled' of table 'organization_settings' does not hold a boolean -- the bundle is invalid " +
                "or comes from an incompatible version. The target instance now holds a partial restore and should be discarded.",
        )
    }
    return JsonObject(row + ("translation_enabled" to JsonPrimitive(false)))
}

/**
 * V1.9.346 (T5) -- the `auction_translation_enabled` instance switch of a restored `organization_settings` row is ALWAYS written off, exactly
 * like [withTranslationSwitchOff]: a restore must never switch a text outflow to the translation provider on. An absent value takes the
 * default `false`; a value that is not a JSON boolean is refused.
 */
internal fun withAuctionTranslationSwitchOff(row: JsonObject): JsonObject {
    val value = row["auction_translation_enabled"]
    if (value != null && value != JsonNull) {
        val text = (value as? JsonPrimitive)?.takeIf { !it.isString }?.content
        if (text != "true" && text != "false") {
            throw RestoreIncompleteException(
                "Column 'auction_translation_enabled' of table 'organization_settings' does not hold a boolean -- the bundle is invalid " +
                    "or comes from an incompatible version. The target instance now holds a partial restore and should be discarded.",
            )
        }
    }
    return JsonObject(row + ("auction_translation_enabled" to JsonPrimitive(false)))
}

/**
 * V1.9.347 (T6) -- the `carpool_translation_enabled` instance switch of a restored `organization_settings` row is ALWAYS written off, exactly like
 * [withTranslationSwitchOff]: a restore must never switch a text outflow to the translation provider on. An absent value takes the default
 * `false`; a value that is not a JSON boolean is refused.
 */
internal fun withCarpoolTranslationSwitchOff(row: JsonObject): JsonObject {
    val value = row["carpool_translation_enabled"]
    if (value != null && value != JsonNull) {
        val text = (value as? JsonPrimitive)?.takeIf { !it.isString }?.content
        if (text != "true" && text != "false") {
            throw RestoreIncompleteException(
                "Column 'carpool_translation_enabled' of table 'organization_settings' does not hold a boolean -- the bundle is invalid " +
                    "or comes from an incompatible version. The target instance now holds a partial restore and should be discarded.",
            )
        }
    }
    return JsonObject(row + ("carpool_translation_enabled" to JsonPrimitive(false)))
}

/**
 * V1.9.372 -- the `meeting_series_enabled` instance switch of a restored `organization_settings` row is ALWAYS written off: a restore must never
 * start a planner that creates Sitzungen on its own. An absent value takes the default `false`; a value that is not a JSON boolean is refused.
 */
internal fun withMeetingSeriesSwitchOff(row: JsonObject): JsonObject {
    val value = row["meeting_series_enabled"]
    if (value != null && value != JsonNull) {
        val text = (value as? JsonPrimitive)?.takeIf { !it.isString }?.content
        if (text != "true" && text != "false") {
            throw RestoreIncompleteException(
                "Column 'meeting_series_enabled' of table 'organization_settings' does not hold a boolean -- the bundle is invalid " +
                    "or comes from an incompatible version. The target instance now holds a partial restore and should be discarded.",
            )
        }
    }
    return JsonObject(row + ("meeting_series_enabled" to JsonPrimitive(false)))
}

/**
 * V1.9.379 -- the `push_enabled` instance switch of a restored `organization_settings` row is ALWAYS written off (the devices are not part of a
 * backup, and a restore must never start sending on its own). An absent value takes the default `false`; a non-boolean value is refused.
 */
internal fun withPushSwitchOff(row: JsonObject): JsonObject {
    val value = row["push_enabled"]
    if (value != null && value != JsonNull) {
        val text = (value as? JsonPrimitive)?.takeIf { !it.isString }?.content
        if (text != "true" && text != "false") {
            throw RestoreIncompleteException(
                "Column 'push_enabled' of table 'organization_settings' does not hold a boolean -- the bundle is invalid " +
                    "or comes from an incompatible version. The target instance now holds a partial restore and should be discarded.",
            )
        }
    }
    return JsonObject(row + ("push_enabled" to JsonPrimitive(false)))
}

/**
 * V1.9.380 -- the `group_chat_enabled` instance switch of a restored `organization_settings` row is ALWAYS written off (a restore must never start
 * the group chats on its own). An absent value (a backup from before V196) takes the default `false`; a non-boolean value is refused.
 */
internal fun withGroupChatSwitchOff(row: JsonObject): JsonObject {
    val value = row["group_chat_enabled"]
    if (value != null && value != JsonNull) {
        val text = (value as? JsonPrimitive)?.takeIf { !it.isString }?.content
        if (text != "true" && text != "false") {
            throw RestoreIncompleteException(
                "Column 'group_chat_enabled' of table 'organization_settings' does not hold a boolean -- the bundle is invalid " +
                    "or comes from an incompatible version. The target instance now holds a partial restore and should be discarded.",
            )
        }
    }
    return JsonObject(row + ("group_chat_enabled" to JsonPrimitive(false)))
}

/**
 * V1.9.374 / V1.9.378 -- the invitation switches of a restored `organization_settings` row are ALWAYS written fail-closed: mail off (a restore
 * must never start mailing invitations on its own), consent required, online consents not accepted. A backup without one of the columns gets the
 * same values. The statute acknowledgement columns are kept as they are (the CHECK only demands one when the switch is on).
 */
internal fun withMeetingInvitationSwitchesFailClosed(row: JsonObject): JsonObject {
    val forced =
        mapOf(
            "meeting_invitation_mail_enabled" to false,
            "meeting_invitation_consent_required" to true,
            "meeting_invitation_consent_online_accepted" to false,
        )
    for (column in forced.keys) {
        val value = row[column]
        if (value != null && value != JsonNull) {
            val text = (value as? JsonPrimitive)?.takeIf { !it.isString }?.content
            if (text != "true" && text != "false") {
                throw RestoreIncompleteException(
                    "Column '$column' of table 'organization_settings' does not hold a boolean -- the bundle is invalid " +
                        "or comes from an incompatible version. The target instance now holds a partial restore and should be discarded.",
                )
            }
        }
    }
    return JsonObject(row + forced.mapValues { JsonPrimitive(it.value) })
}

/**
 * V1.9.347 (T6) -- the `translation_consent` value of a restored `carpool_posting` row, like [withDefaultAuctionTranslationConsent]: absent or NULL
 * means "no consent" (decider and time are then absent as well, which the CHECK allows), a non-boolean is refused, a given boolean is kept (the
 * author's documented decision; the outflow additionally depends on the two switches, which are forced off, and the stored translations are not backed up).
 */
internal fun withDefaultCarpoolTranslationConsent(row: JsonObject): JsonObject {
    val value = row["translation_consent"]
    if (value == null || value == JsonNull) {
        return JsonObject(
            row +
                mapOf(
                    "translation_consent" to JsonPrimitive(false),
                    "translation_consent_by" to JsonNull,
                    "translation_consent_at" to JsonNull,
                ),
        )
    }
    val text = (value as? JsonPrimitive)?.takeIf { !it.isString }?.content
    if (text != "true" && text != "false") {
        throw RestoreIncompleteException(
            "Column 'translation_consent' of table 'carpool_posting' does not hold a boolean -- the bundle is invalid " +
                "or comes from an incompatible version. The target instance now holds a partial restore and should be discarded.",
        )
    }
    return row
}

/**
 * V1.9.346 (T5) -- the `translation_consent` value of a restored `auction` row, like [withDefaultTranslationConsent]: absent or NULL means "no
 * consent", a non-boolean is refused, a given boolean is kept.
 */
internal fun withDefaultAuctionTranslationConsent(row: JsonObject): JsonObject {
    val value = row["translation_consent"]
    if (value == null || value == JsonNull) {
        return JsonObject(row + ("translation_consent" to JsonPrimitive(false)))
    }
    val text = (value as? JsonPrimitive)?.takeIf { !it.isString }?.content
    if (text != "true" && text != "false") {
        throw RestoreIncompleteException(
            "Column 'translation_consent' of table 'auction' does not hold a boolean -- the bundle is invalid " +
                "or comes from an incompatible version. The target instance now holds a partial restore and should be discarded.",
        )
    }
    return row
}

/**
 * V1.9.351 (T5c) -- the `translation_consent_text_version` of a restored `auction` row (call AFTER [withDefaultAuctionTranslationConsent]).
 * Absent or NULL (a bundle from before V182) means 1, a value that is not a whole number of at least 1 is refused, and a row without a consent
 * is forced to 1: a restore never leaves a row that would announce partner translation without the seller's consent.
 */
internal fun withAuctionTranslationConsentTextVersion(row: JsonObject): JsonObject {
    val key = "translation_consent_text_version"
    val value = row[key]
    val version =
        if (value == null || value == JsonNull) {
            1
        } else {
            (value as? JsonPrimitive)
                ?.takeIf { !it.isString }
                ?.content
                ?.toShortOrNull()
                ?.toInt()
                ?.takeIf { it >= 1 }
                ?: throw RestoreIncompleteException(
                    "Column '$key' of table 'auction' does not hold a whole number of at least 1 -- the bundle is invalid " +
                        "or comes from an incompatible version. The target instance now holds a partial restore and should be discarded.",
                )
        }
    val consented = (row["translation_consent"] as? JsonPrimitive)?.content == "true"
    return JsonObject(row + (key to JsonPrimitive(if (consented) version else 1)))
}

/**
 * V1.9.342 -- the `translation_consent` value of a restored `event` row. An absent value (a bundle from before the column existed) means "no
 * consent" (an absent key would otherwise be bound as NULL against a NOT NULL column); a value that is not a JSON boolean is refused. The
 * consent is KEPT otherwise (the author's documented decision; the outflow additionally depends on the operator switch, which is not in the
 * backup, and the cached translations are not backed up).
 */
internal fun withDefaultTranslationConsent(row: JsonObject): JsonObject {
    val value = row["translation_consent"]
    if (value == null || value == JsonNull) {
        return JsonObject(row + ("translation_consent" to JsonPrimitive(false)))
    }
    val text = (value as? JsonPrimitive)?.takeIf { !it.isString }?.content
    if (text != "true" && text != "false") {
        throw RestoreIncompleteException(
            "Column 'translation_consent' of table 'event' does not hold a boolean -- the bundle is invalid " +
                "or comes from an incompatible version. The target instance now holds a partial restore and should be discarded.",
        )
    }
    return row
}

/**
 * V1.9.345 -- the `translation_allowed` value of a restored `partner_server` row (the operator's per-partner translation switch). A bundle from
 * before V179 has no such column: an absent value restores as `false` (fail closed -- the operator decides again; the live default of a NEW partner
 * is `true`, a restore must not widen it). A value that is not a JSON boolean is refused; a present boolean is KEPT.
 */
internal fun withPartnerTranslationAllowedRestored(row: JsonObject): JsonObject {
    val value = row["translation_allowed"]
    if (value == null || value == JsonNull) {
        return JsonObject(row + ("translation_allowed" to JsonPrimitive(false)))
    }
    val text = (value as? JsonPrimitive)?.takeIf { !it.isString }?.content
    if (text != "true" && text != "false") {
        throw RestoreIncompleteException(
            "Column 'translation_allowed' of table 'partner_server' does not hold a boolean -- the bundle is invalid " +
                "or comes from an incompatible version. The target instance now holds a partial restore and should be discarded.",
        )
    }
    return row
}

/** One row's worth of PK/value bookkeeping the generic upsert needs -- see [OrganizationRestoreService.upsertRow]. */
private const val RESTORE_BATCH_SIZE = 200

/** Fixed sentinel id of the single `organization_settings` row Flyway seeds -- see `V1__baseline.sql`. */
private val ORGANIZATION_SETTINGS_SEED_ID = "00000000-0000-0000-0000-0000000000f2"

/** Fixed sentinel id of the single `audit_log_chain_state` row Flyway seeds -- see `V1__baseline.sql`/`AuditLogRecorder`. */
private val AUDIT_LOG_CHAIN_STATE_SEED_ID = "00000000-0000-0000-0000-0000000000f3"

/** Fixed sentinel id of the single `crowdfunding_submission_gate` row Flyway seeds -- see `V1__baseline.sql`/`CrowdfundingService`. */
private val CROWDFUNDING_SUBMISSION_GATE_SEED_ID = "00000000-0000-0000-0000-0000000000f4"

/** Fixed sentinel id of the single `price_oracle_config` row Flyway seeds -- see `V1__baseline.sql`/`PriceOracleService`. */
private val PRICE_ORACLE_CONFIG_SEED_ID = "00000000-0000-0000-0000-0000000000f5"

/**
 * Fixed sentinel id of the single `federation_actor_key` row -- UNLIKE every other id in this map,
 * NOT Flyway-seeded (see `24-federation.kuml.kts` file header): `FederationActorKeyProvisioner`
 * inserts it idempotently on first `Application.module()` boot instead, because `actor_uri`
 * depends on `LAPIS_PUBLIC_BASE_URL`, unknown at migration-authoring time. Registered here anyway
 * for the exact same reason every other singleton row is -- otherwise this row would always be
 * non-empty by the time any restore could run (provisioning happens unconditionally at boot,
 * before a restore call could ever execute), permanently blocking restore on every server without
 * `allowNonEmptyTarget=true`.
 */
private val FEDERATION_ACTOR_KEY_SEED_ID = "00000000-0000-0000-0000-0000000000f6"

/**
 * Fixed sentinel id of the single `oidc_signing_key` row -- UNLIKE most other ids in this map (but
 * LIKE `federation_actor_key` above), NOT Flyway-seeded (see `25-oidc-guest-federation.kuml.kts`
 * file header / `OidcSigningKeyProvisioner`): the keypair is generated at first
 * `Application.module()` boot instead. Registered here for the exact same reason
 * `federation_actor_key` is -- otherwise this row would always be non-empty by the time any
 * restore could run, permanently blocking restore on every server without
 * `allowNonEmptyTarget=true`.
 */
private val OIDC_SIGNING_KEY_SEED_ID = "00000000-0000-0000-0000-0000000000f7"

/**
 * Fixed sentinel id of the FIRST `trust_anchor_signing_key` row -- UNLIKE every other id in this
 * map (including `federation_actor_key`/`oidc_signing_key`), this table is rotation-capable, so
 * more rows can legitimately accumulate over a server's lifetime (see
 * `26-trust-anchor.kuml.kts` file header / `TrustAnchorSigningKeyProvisioner`). Registered here for
 * the exact same "fresh restore target" reasoning `federation_actor_key`/`oidc_signing_key` are --
 * a server that has since rotated will correctly show up as non-empty on this table by
 * [findNonSeedRows], which is the correct/desired behavior, not a false positive.
 */
private val TRUST_ANCHOR_SIGNING_KEY_SEED_ID = "00000000-0000-0000-0000-0000000000f8"

/** Fixed sentinel id of the single `meeting_reward_policy` row Flyway seeds (V164) -- see `MeetingRewardStore`. */
private val MEETING_REWARD_POLICY_SEED_ID = "00000000-0000-0000-0000-0000000000f9"

/**
 * V1.9.225: tables Flyway seeds with a FIXED SET of rows (not one singleton). Such a table counts as "not fresh" only when a row deviates from the
 * seed; the value is the SQL predicate that selects those deviating rows. `partg_report_position` holds the 42 legally fixed positions (fixed
 * ids, so the restore's UPDATE-by-primary-key upsert simply overwrites them); only an organisation hint (`org_hint`) is data of the target.
 */
private val SEEDED_ROW_SETS_NON_SEED_PREDICATE: Map<String, String> =
    mapOf("partg_report_position" to "\"org_hint\" IS NOT NULL")

/** Tables that Flyway itself seeds exactly one singleton row into (or, for `federation_actor_key`/`oidc_signing_key`/`trust_anchor_signing_key`, a row provisioned at first boot instead -- see those entries' own comments) -- see [OrganizationRestoreService.findNonSeedRows]. */
private val SEEDED_SINGLETON_ROWS: Map<String, Pair<String, String>> =
    mapOf(
        "organization_settings" to ("id" to ORGANIZATION_SETTINGS_SEED_ID),
        "audit_log_chain_state" to ("id" to AUDIT_LOG_CHAIN_STATE_SEED_ID),
        "crowdfunding_submission_gate" to ("id" to CROWDFUNDING_SUBMISSION_GATE_SEED_ID),
        "price_oracle_config" to ("id" to PRICE_ORACLE_CONFIG_SEED_ID),
        "federation_actor_key" to ("id" to FEDERATION_ACTOR_KEY_SEED_ID),
        "oidc_signing_key" to ("id" to OIDC_SIGNING_KEY_SEED_ID),
        "trust_anchor_signing_key" to ("id" to TRUST_ANCHOR_SIGNING_KEY_SEED_ID),
        "meeting_reward_policy" to ("id" to MEETING_REWARD_POLICY_SEED_ID),
    )

/** Result of a successful [OrganizationRestoreService.restore] call -- a failed restore throws instead of returning, see that method's KDoc. */
data class OrganizationRestoreResult(
    val tablesRestored: List<TableManifestEntry>,
    val blobsRestored: Int,
    val warnings: List<String>,
    /** Public-asset files (crests, event and article covers) written from `assets/` entries -- bundle format 2. */
    val assetsRestored: Int = 0,
)

/**
 * Full-organization restore -- the counterpart to [OrganizationExportService], and the mechanism
 * that makes the Sezessionsrecht data-portability guarantee actually actionable (a bundle is only
 * as good as a server's ability to load it back in). See class-level scope notes below for exactly
 * what is (and is not) supported.
 *
 * **Primary supported path, tested end to end**: restoring a bundle produced by
 * [OrganizationExportService] into a freshly Flyway-migrated (i.e. empty beyond the two seeded
 * singleton rows, see [SEEDED_SINGLETON_ROWS]) target instance -- the real secession scenario ("a
 * new operator stands up a fresh server, loads the exported bundle"). Every table and every
 * document blob round-trips.
 *
 * **Also supported**: re-running the *same* restore a second time against a target that already
 * holds the result of the first run, via `allowNonEmptyTarget = true` -- upsert semantics
 * (UPDATE-by-primary-key, INSERT only if that matched zero rows) make this idempotent.
 *
 * **Deliberately NOT attempted in this wave** (stated honestly rather than silently assumed to
 * work):
 * - Restoring into a target that already holds *different* live organizational data (a genuine
 *   cross-org merge) -- the [SEEDED_SINGLETON_ROWS]-aware pre-flight emptiness check exists
 *   precisely to catch and reject this, not to silently corrupt/merge two organizations' data.
 * - Restoring a bundle produced by a different schema/format version -- detected via
 *   [BackupManifest.formatVersion] and [BackupManifest.schemaChecksum] and rejected with
 *   [IncompatibleBundleException] before a single row is touched, never silently/partially applied.
 * - A live two-database migration mode (streaming directly between two servers without an
 *   intermediate bundle file) -- [database] is an explicit constructor parameter (not the ambient
 *   default) specifically so this remains architecturally possible in a later wave, but this wave
 *   only wires the file-mediated HTTP export/import workflow (see `registerBackupRoutes`).
 *
 * **V1.9.395 -- restore gate, audit chain, queues**: after all read-only checks (including [BundleAuditChainPreflight]) the write phase
 * runs inside [MaintenanceGate.runExclusive]: background writers pause and audited writes of other threads are refused. The audit chain
 * state is reconciled ([AuditChainReconciler]) before anything is appended, queued outbound work of the bundle is stopped
 * ([neutralizeQueueRow]). [restore] must stay non-suspending: the gate's owner is the calling thread.
 *
 * **Restore's accepted partial-write tradeoff**: if a table's bundle content is corrupted/truncated
 * in transit, the mismatch is only detectable *after* that table's rows have already been written
 * (recomputing a streaming digest while restoring, mirroring the export side) -- [restore] then
 * throws [RestoreIncompleteException] rather than returning a success result, but the rows already
 * written for that table (and any earlier tables) remain in the target. This is safe under the
 * primary supported path above (a fresh target is cheap to discard/recreate on retry); it is NOT
 * safe to assume for a second, `allowNonEmptyTarget = true` restore of genuinely new data into an
 * already-populated target -- that asymmetry is deliberate, not an oversight.
 */
class OrganizationRestoreService(
    private val database: Database,
    private val documentStorageRoot: File,
    private val assetRoots: BackupAssetRoots = BackupAssetRoots.under(documentStorageRoot),
    /** V1.9.388: the keys that open a bundle's sealed private texts. */
    private val contentKeys: BackupContentKeys? = null,
    private val gate: MaintenanceGate = MaintenanceGate.shared,
    /** Test hook, called inside the exclusive phase after each table. */
    internal val afterTableRestored: (tableName: String) -> Unit = {},
) {
    /**
     * Restores [bundleFile] (a complete ZIP bundle already on disk -- callers, e.g.
     * `registerBackupRoutes`, are responsible for bounding/streaming the upload into such a file
     * before calling this; this method itself performs no additional network I/O) into [database].
     *
     * Returns a successful [OrganizationRestoreResult], or throws [IncompatibleBundleException] /
     * [NonEmptyTargetException] / [RestoreIncompleteException] -- there is no "successful-but-
     * failed" return value, matching this codebase's existing throw-on-failure house style
     * (`NotFoundException`/`ForbiddenException`/`ConflictException` etc.). Exactly one
     * `BackupOperationLogTable` row (SUCCEEDED/FAILED) is written in its own short transaction
     * regardless of outcome.
     */
    fun restore(
        actor: CurrentMember,
        bundleFile: File,
        allowNonEmptyTarget: Boolean = false,
        acknowledgeOmitted: Boolean = false,
    ): OrganizationRestoreResult {
        val startedAt = nowLocalDateTime()
        var status = BackupOperationStatus.FAILED
        var errorMessage: String? = null
        var tablesRestored = emptyList<TableManifestEntry>()
        // F4 (carpool federation): set before the FIRST table is written -- from then on a failure must not leave the exchange switched on.
        var tableWritten = false
        val carpoolNeutralized =
            java.util.concurrent.atomic
                .AtomicLong()
        val auctionNeutralized =
            java.util.concurrent.atomic
                .AtomicLong()
        // V1.9.322 c4: the still-open auctions that were shared in the backup (partners must be told at the end of the restore).
        val restoredConsents = RestoredAuctionConsents(restoreNow = nowLocalDateTime())
        // The open, shared carpool offers of the backup (partners must be told as well).
        val restoredCarpoolConsents = RestoredCarpoolConsents(restoreNow = nowLocalDateTime())
        var blobsRestored = 0
        var blobBytesRestored = 0L
        var assetsRestored = 0
        var assetBytesRestored = 0L
        var totalRowCount = 0L
        val warnings = mutableListOf<String>()
        try {
            if (gate.isClosed) throw RestoreBusyException("organization-restore: another restore is already running")
            ZipFile(bundleFile).use { zip ->
                val manifest = readManifest(zip)
                if (manifest.formatVersion !in OrganizationExportService.SUPPORTED_FORMAT_VERSIONS) {
                    throw IncompatibleBundleException(
                        "Bundle formatVersion ${manifest.formatVersion} is incompatible with this server's " +
                            "supported formatVersions ${OrganizationExportService.SUPPORTED_FORMAT_VERSIONS.sorted()}",
                    )
                }

                val contentBox = checkPrivateContentDeclaration(manifest = manifest, acknowledgeOmitted = acknowledgeOmitted)
                val liveTables = transaction(database) { OrganizationSchemaCatalog.exportableTables(this) }
                val liveChecksum = OrganizationSchemaCatalog.schemaChecksum(liveTables)
                if (manifest.schemaChecksum != liveChecksum) {
                    throw IncompatibleBundleException(
                        "Bundle schemaChecksum ${manifest.schemaChecksum} does not match this server's live " +
                            "schema checksum $liveChecksum -- the bundle was produced by a different schema " +
                            "version and cannot be safely restored",
                    )
                }

                if (!allowNonEmptyTarget) {
                    val nonSeedRows = transaction(database) { findNonSeedRows(tx = this, tables = liveTables) }
                    if (nonSeedRows.isNotEmpty()) {
                        throw NonEmptyTargetException(
                            "Target database already holds data beyond the Flyway-seeded singleton rows " +
                                "(${nonSeedRows.joinToString(", ")}) -- pass allowNonEmptyTarget=true to " +
                                "restore into a non-fresh instance anyway (e.g. to idempotently re-run a " +
                                "previous restore)",
                        )
                    }
                }

                val liveByName = liveTables.associateBy { it.tableName }
                // V1.9.388: every sealed value and sealed blob is opened BEFORE the first row is written -- a wrong key or a manipulated bundle
                // is refused with the target untouched.
                verifyPrivateContent(zip = zip, manifest = manifest, liveByName = liveByName, box = contentBox)
                val manifestByName = manifest.tables.associateBy { it.tableName }
                val unknownTables = manifestByName.keys - liveByName.keys
                if (unknownTables.isNotEmpty()) {
                    warnings += "Bundle contains tables not present in this server's live schema (ignored): ${unknownTables.sorted()}"
                }
                // V1.9.395: a broken audit chain is refused here, with the target untouched.
                BundleAuditChainPreflight.check(zip = zip, manifest = manifest)
                val orderedTables = OrganizationSchemaCatalog.restoreOrder(manifest.tables.mapNotNull { liveByName[it.tableName] })

                // Everything above only reads. From here on the database is rewritten: background writers pause.
                gate.runExclusive(name = "organization-restore") {
                    try {
                        val restored = mutableListOf<TableManifestEntry>()
                        // Ids referenced by the restored rows -- an assets/ entry is only ever written for an id in here.
                        val referencedAssetIds = BACKUP_ASSET_KINDS.associateWith { mutableSetOf<String>() }
                        for (tableMeta in orderedTables) {
                            val manifestEntry = manifestByName.getValue(tableMeta.tableName)
                            if (manifestEntry.columns.toSet() != tableMeta.columns.map { it.name }.toSet()) {
                                throw IncompatibleBundleException(
                                    "Bundle's column set for table '${tableMeta.tableName}' (${manifestEntry.columns}) " +
                                        "does not match this server's live schema (${tableMeta.columns.map { it.name }})",
                                )
                            }
                            val zipEntry =
                                zip.getEntry(DATA_ENTRY_PREFIX + tableMeta.tableName + ".jsonl")
                                    ?: throw IncompatibleBundleException("Bundle is missing data file for table '${tableMeta.tableName}'")
                            tableWritten = true
                            val rowCount =
                                restoreTable(
                                    zip = zip,
                                    entry = zipEntry,
                                    table = tableMeta,
                                    manifestEntry = manifestEntry,
                                    referencedAssetIds = referencedAssetIds,
                                    carpoolNeutralized = carpoolNeutralized,
                                    auctionNeutralized = auctionNeutralized,
                                    restoredConsents = restoredConsents,
                                    restoredCarpoolConsents = restoredCarpoolConsents,
                                    privateContentBox = contentBox,
                                    formatVersion = manifest.formatVersion,
                                )
                            totalRowCount += rowCount
                            restored += manifestEntry.copy(rowCount = rowCount)
                            afterTableRestored(tableMeta.tableName)
                        }
                        tablesRestored = restored

                        zip
                            .entries()
                            .asSequence()
                            .filter { it.name.startsWith(BLOB_ENTRY_PREFIX) }
                            .forEach { blobEntry ->
                                val relativeKey = blobEntry.name.removePrefix(BLOB_ENTRY_PREFIX)
                                val targetFile = resolveSafeBlobPath(relativeKey)
                                if (targetFile == null) {
                                    warnings += "Skipped blob entry with unsafe path: ${blobEntry.name}"
                                } else {
                                    targetFile.parentFile.mkdirs()
                                    zip.getInputStream(blobEntry).use { input ->
                                        targetFile.outputStream().use { output -> input.copyTo(output) }
                                    }
                                    blobsRestored++
                                    blobBytesRestored += targetFile.length()
                                }
                            }
                        zip
                            .entries()
                            .asSequence()
                            .filter { it.name.startsWith(SEALED_BLOB_ENTRY_PREFIX) && !it.isDirectory }
                            .forEach { sealedEntry ->
                                val relativeKey = sealedEntry.name.removePrefix(SEALED_BLOB_ENTRY_PREFIX)
                                val targetFile = resolveSafeBlobPath(relativeKey)
                                if (targetFile == null || contentBox == null) {
                                    warnings += "Skipped sealed blob entry with unsafe path"
                                } else {
                                    val plain =
                                        contentBox.openBytes(
                                            sealed = readSealedBlob(zip = zip, entry = sealedEntry),
                                            aad = BackupPrivateContent.blobAad(relativeKey),
                                        )
                                    targetFile.parentFile.mkdirs()
                                    targetFile.writeBytes(plain)
                                    blobsRestored++
                                    blobBytesRestored += plain.size
                                }
                            }
                        if (blobsRestored < manifest.blobCount + manifest.sealedBlobCount) {
                            warnings +=
                                "Manifest declared ${manifest.blobCount + manifest.sealedBlobCount} blob(s) but only $blobsRestored were present/restorable"
                        }

                        zip
                            .entries()
                            .asSequence()
                            .filter { it.name.startsWith(ASSET_ENTRY_PREFIX) && !it.isDirectory }
                            .forEach { assetEntry ->
                                val written =
                                    restoreAsset(
                                        zip = zip,
                                        entry = assetEntry,
                                        referencedAssetIds = referencedAssetIds,
                                        warnings = warnings,
                                    )
                                if (written > 0) {
                                    assetsRestored++
                                    assetBytesRestored += written
                                }
                            }
                        if (assetsRestored < manifest.assetCount) {
                            warnings += "Manifest declared ${manifest.assetCount} asset file(s) but only $assetsRestored were restorable"
                        }
                        // V1.9.319 (carpool federation wave 7): consents withdrawn after the backup came back with it, their tombstones did not -- reset them.
                        // The rows are already written switched off / without consent (see `neutralizeFederationRow`); this is the safety net for what a
                        // non-empty target held beyond the bundle, and it keeps the audit entry when the neutralization left nothing to reset.
                        // V1.9.395: BEFORE the first audit write after the restore -- a lagging chain state would make it collide.
                        when (val outcome = AuditChainReconciler.afterRestore(database)) {
                            ReconcileOutcome.Consistent -> Unit
                            is ReconcileOutcome.Advanced -> {
                                logger.info { "restore: audit chain state advanced from ${outcome.from} to ${outcome.to}" }
                                warnings +=
                                    "audit chain state advanced from ${outcome.from} to ${outcome.to} " +
                                    "(the log holds newer entries than the restored chain state, e.g. a bundle exported under load before V1.9.395)"
                            }
                            is ReconcileOutcome.Broken ->
                                throw RestoreIncompleteException(
                                    "The audit chain is inconsistent after the restore: ${outcome.reason}. " +
                                        "The chain state was not changed; the target instance should be discarded.",
                                )
                        }
                        val resetNow = nowLocalDateTime()
                        val didReset = transaction(database) { CarpoolFederationStore.resetAfterRestore(resetNow) }
                        if (!didReset && carpoolNeutralized.get() > 0) {
                            transaction(
                                database,
                            ) { CarpoolFederationStore.auditResetByRestore(consents = carpoolNeutralized.get(), now = resetNow) }
                        }
                        // The auction hint exchange gets the same safety net: switched off, every consent cleared, one audit entry without an actor.
                        val didResetAuction = transaction(database) { AuctionFederationStore.resetAfterRestore(resetNow) }
                        if (!didResetAuction && auctionNeutralized.get() > 0) {
                            transaction(
                                database,
                            ) { AuctionFederationStore.auditResetByRestore(consents = auctionNeutralized.get(), now = resetNow) }
                        }
                        // V1.9.322 c4: partners still hold the hints of the old state -- one global tombstone per shared, still open auction.
                        tellPartnersAboutRestoredAuctions(consents = restoredConsents, now = resetNow)
                        tellPartnersAboutRestoredCarpool(consents = restoredCarpoolConsents, now = resetNow)
                        status = BackupOperationStatus.SUCCEEDED
                    } finally {
                        if (status != BackupOperationStatus.SUCCEEDED) {
                            cleanUpAfterFailedRestore(
                                tableWritten = tableWritten,
                                consents = restoredConsents,
                                carpoolConsents = restoredCarpoolConsents,
                            )
                        }
                        if (tableWritten) refreshRawValuesCutoff()
                    }
                }
            }
        } catch (e: RestoreBusyException) {
            // Nothing was written; passed through unchanged (never a RestoreIncompleteException).
            errorMessage = e.message
            throw e
        } catch (e: IncompatibleBundleException) {
            errorMessage = e.message
            throw e
        } catch (e: OmittedContentNotAcknowledgedException) {
            errorMessage = e.message
            throw e
        } catch (e: NonEmptyTargetException) {
            errorMessage = e.message
            throw e
        } catch (e: RestoreIncompleteException) {
            errorMessage = e.message
            throw e
        } catch (e: Exception) {
            errorMessage = e.message ?: e::class.simpleName
            throw RestoreIncompleteException("Restore failed: $errorMessage").also { it.initCause(e) }
        } finally {
            try {
                recordBackupOperation(
                    database = database,
                    type = BackupOperationType.RESTORE,
                    status = status,
                    actor = actor,
                    startedAt = startedAt,
                    finishedAt = nowLocalDateTime(),
                    bundleFormatVersion = OrganizationExportService.FORMAT_VERSION,
                    tableCount = tablesRestored.size,
                    totalRowCount = totalRowCount,
                    blobCount = blobsRestored + assetsRestored,
                    blobBytesTotal = blobBytesRestored + assetBytesRestored,
                    bundleSizeBytes = bundleFile.length(),
                    errorMessage = errorMessage,
                )
            } catch (bookkeepingFailure: Exception) {
                // A pathological bundle can fail so early/badly that the actor's own `member` row
                // itself never made it into the target (e.g. the `member` table's restore was the
                // one that failed its content-checksum check) -- this bookkeeping INSERT then hits
                // its own `fk_backup_operation_log_actor_member_id` FK violation. Never let that
                // secondary failure mask/replace a primary error already propagating (errorMessage
                // != null): the operation simply goes unrecorded in backup_operation_log rather than
                // surfacing a confusing FK-violation stack trace instead of the real cause. If there
                // was NO primary error (a genuinely successful restore whose bookkeeping write then
                // somehow still failed), surface this failure -- silently claiming success while
                // failing to log it would be worse.
                if (errorMessage == null) throw bookkeepingFailure
            }
        }
        return OrganizationRestoreResult(
            tablesRestored = tablesRestored,
            blobsRestored = blobsRestored,
            warnings = warnings,
            assetsRestored = assetsRestored,
        )
    }

    /**
     * Runs inside the exclusive phase when the restore failed after at least one table was written: the tables stay in the target
     * (documented partial-write tradeoff), so the federation exchange must never be left on there. Never throws.
     */
    private fun cleanUpAfterFailedRestore(
        tableWritten: Boolean,
        consents: RestoredAuctionConsents,
        carpoolConsents: RestoredCarpoolConsents,
    ) {
        if (!tableWritten) return
        // Best effort first: the resets below append audit entries, which collide on a lagging chain state.
        runCatching { AuditChainReconciler.afterRestore(database) }
        try {
            transaction(database) { CarpoolFederationStore.resetAfterRestore(nowLocalDateTime()) }
            transaction(database) { AuctionFederationStore.resetAfterRestore(nowLocalDateTime()) }
            // Better too many withdrawals than too few.
            tellPartnersAboutRestoredAuctions(consents = consents, now = nowLocalDateTime())
            tellPartnersAboutRestoredCarpool(consents = carpoolConsents, now = nowLocalDateTime())
        } catch (resetFailure: Exception) {
            logger.warn { "restore: resetting the federation exchange after a failed restore failed (${resetFailure::class.simpleName})" }
        }
    }

    /** The restored snapshots decide where "a snapshot from before V171" ends: re-read the raw-values cutoff now, not at the next restart. */
    private fun refreshRawValuesCutoff() {
        try {
            RawValuesCutoffHolder.refresh()
        } catch (refreshFailure: Exception) {
            RawValuesCutoffHolder.current = RawValuesCutoff { NO_LEGACY_CUTOFF }
        }
    }

    /**
     * V1.9.388: format 3 must declare ENCRYPTED or OMITTED consistently. Returns the box that opens the sealed values (`null` for OMITTED and for
     * formats 1/2, whose private texts are plain). Throws [OmittedContentNotAcknowledgedException] for an OMITTED bundle that was not acknowledged.
     */
    private fun checkPrivateContentDeclaration(
        manifest: BackupManifest,
        acknowledgeOmitted: Boolean,
    ): SecretBox? {
        if (manifest.formatVersion < 3) {
            if (manifest.privateContent != null || manifest.sealedColumns.isNotEmpty() || manifest.sealedBlobCount != 0) {
                throw IncompatibleBundleException("A bundle of format ${manifest.formatVersion} must not declare private content")
            }
            return null
        }
        return when (manifest.privateContent) {
            PrivateContentMode.OMITTED.name -> {
                if (manifest.sealedColumns.isNotEmpty() || manifest.sealedBlobCount != 0 || manifest.contentKeyId != null) {
                    throw IncompatibleBundleException("Bundle declares OMITTED private content but also sealed values")
                }
                if (!acknowledgeOmitted) throw OmittedContentNotAcknowledgedException()
                null
            }
            PrivateContentMode.ENCRYPTED.name -> {
                if (manifest.sealedColumns != BackupPrivateContent.SEALED_COLUMNS) {
                    throw IncompatibleBundleException("Bundle's list of sealed columns does not match this server's")
                }
                contentKeys?.boxFor(manifest.contentKeyId)
                    ?: throw IncompatibleBundleException(
                        "The bundle is sealed with a content key this server does not hold (configure LAPIS_BACKUP_CONTENT_KEY, " +
                            "or LAPIS_BACKUP_CONTENT_KEY_PREVIOUS after a rotation)",
                    )
            }
            else -> throw IncompatibleBundleException(
                "Bundle of format ${manifest.formatVersion} does not declare how its private content is carried",
            )
        }
    }

    /** Opens every sealed column value and every sealed blob once, writing nothing. */
    private fun verifyPrivateContent(
        zip: ZipFile,
        manifest: BackupManifest,
        liveByName: Map<String, TableMetadata>,
        box: SecretBox?,
    ) {
        try {
            if (manifest.formatVersion < 3 || box == null) {
                if (manifest.formatVersion >= 3 && zip.entries().asSequence().any { it.name.startsWith(SEALED_BLOB_ENTRY_PREFIX) }) {
                    throw IncompatibleBundleException("Bundle holds sealed blobs but declares no sealed content")
                }
                return
            }
            for (tableName in BackupPrivateContent.SEALED_COLUMNS.keys) {
                val meta = liveByName[tableName] ?: continue
                val entry = zip.getEntry(DATA_ENTRY_PREFIX + tableName + ".jsonl") ?: continue
                zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).useLines { lines ->
                    lines.forEach { line ->
                        BackupPrivateContent.open(
                            table = tableName,
                            primaryKeyColumns = meta.primaryKeyColumns,
                            row = Json.parseToJsonElement(line).jsonObject,
                            box = box,
                        )
                    }
                }
            }
            var sealedBlobs = 0
            zip.entries().asSequence().filter { it.name.startsWith(SEALED_BLOB_ENTRY_PREFIX) && !it.isDirectory }.forEach { blob ->
                box.openBytes(
                    sealed = readSealedBlob(zip = zip, entry = blob),
                    aad = BackupPrivateContent.blobAad(blob.name.removePrefix(SEALED_BLOB_ENTRY_PREFIX)),
                )
                sealedBlobs++
            }
            if (sealedBlobs !=
                manifest.sealedBlobCount
            ) {
                throw IncompatibleBundleException("Bundle declares ${manifest.sealedBlobCount} sealed blob(s) but holds $sealedBlobs")
            }
        } catch (e: PrivateContentException) {
            throw IncompatibleBundleException(e.message ?: "Sealed content could not be verified")
        } catch (e: SecretBoxException) {
            throw IncompatibleBundleException("A sealed attachment could not be opened (wrong key or manipulated bundle)")
        }
    }

    /**
     * Reads one `sealed-blobs/` entry into memory, bounded by [MAX_SEALED_BLOB_BYTES]. The declared ZIP size is not trusted, so at most
     * cap+1 bytes are read; anything over the cap is refused before AES-GCM authentication ever sees it.
     */
    private fun readSealedBlob(
        zip: ZipFile,
        entry: java.util.zip.ZipEntry,
    ): ByteArray {
        if (entry.size > MAX_SEALED_BLOB_BYTES) {
            throw IncompatibleBundleException("Sealed blob entry exceeds the permitted size")
        }
        val bytes = zip.getInputStream(entry).use { it.readNBytes((MAX_SEALED_BLOB_BYTES + 1).toInt()) }
        if (bytes.size > MAX_SEALED_BLOB_BYTES) {
            throw IncompatibleBundleException("Sealed blob entry exceeds the permitted size")
        }
        return bytes
    }

    private fun readManifest(zip: ZipFile): BackupManifest {
        val entry = zip.getEntry(MANIFEST_ENTRY_NAME) ?: throw IncompatibleBundleException("Bundle is missing $MANIFEST_ENTRY_NAME")
        val text = zip.getInputStream(entry).use { it.readBytes().toString(Charsets.UTF_8) }
        return try {
            Json.decodeFromString(BackupManifest.serializer(), text)
        } catch (e: Exception) {
            throw IncompatibleBundleException("Bundle's $MANIFEST_ENTRY_NAME is not valid JSON: ${e.message}")
        }
    }

    /**
     * Streams [entry]'s JSONL lines in batches of [RESTORE_BATCH_SIZE], each batch upserted inside
     * its own short `transaction(database) {}` (never one transaction for the whole table, let
     * alone the whole restore -- bounded transaction length even for a very large table). Recomputes
     * a running SHA-256 over the exact bytes read and compares it against [manifestEntry]'s
     * `contentSha256` once the entry is exhausted -- see class KDoc "accepted partial-write
     * tradeoff" for what a mismatch means.
     */
    private fun restoreTable(
        zip: ZipFile,
        entry: ZipEntry,
        table: TableMetadata,
        manifestEntry: TableManifestEntry,
        referencedAssetIds: Map<BackupAssetKind, MutableSet<String>>,
        carpoolNeutralized: java.util.concurrent.atomic.AtomicLong,
        auctionNeutralized: java.util.concurrent.atomic.AtomicLong,
        restoredConsents: RestoredAuctionConsents,
        restoredCarpoolConsents: RestoredCarpoolConsents,
        privateContentBox: SecretBox?,
        formatVersion: Int,
    ): Long {
        val assetKinds = BACKUP_ASSET_KINDS.filter { it.tableName == table.tableName }
        val digest = MessageDigest.getInstance("SHA-256")
        var rowCount = 0L
        val queueStopTime = nowLocalDateTime()
        zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).useLines { lines ->
            lines.chunked(RESTORE_BATCH_SIZE).forEach { batch ->
                transaction(database) {
                    val connection = rawConnection()
                    batch.forEach { line ->
                        digest.update(line.toByteArray(Charsets.UTF_8))
                        digest.update(NEWLINE_BYTE)
                        val parsed = Json.parseToJsonElement(line).jsonObject
                        val opened =
                            if (formatVersion >= 3 && privateContentBox != null) {
                                BackupPrivateContent.open(
                                    table = table.tableName,
                                    primaryKeyColumns = table.primaryKeyColumns,
                                    row = parsed,
                                    box = privateContentBox,
                                )
                            } else {
                                // A format 1/2 bundle is plain by definition; a seal-shaped text in it (a chat line reading "v1:a:b") is ordinary data.
                                // A per-row downgrade check here would fail mid-write, after earlier tables are already committed.
                                parsed
                            }
                        val row =
                            neutralizeFederationRow(
                                table = table,
                                row = opened,
                                counter = carpoolNeutralized,
                                auctionCounter = auctionNeutralized,
                                restoredConsents = restoredConsents,
                                restoredCarpoolConsents = restoredCarpoolConsents,
                            ).let { neutralizeQueueRow(table = table.tableName, row = it, now = queueStopTime) }
                        upsertRow(connection = connection, table = table, row = row)
                        for (kind in assetKinds) {
                            (row[kind.idColumn] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.let {
                                referencedAssetIds.getValue(kind) +=
                                    it
                            }
                        }
                        rowCount++
                    }
                }
            }
        }
        val actualDigest = digest.digest().toHexLower()
        if (actualDigest != manifestEntry.contentSha256) {
            throw RestoreIncompleteException(
                "Content checksum mismatch for table '${table.tableName}' after restoring $rowCount row(s) -- " +
                    "the bundle's data for this table was corrupted or truncated in transit. The target " +
                    "instance now holds a partial restore of this table and should be discarded/recreated " +
                    "rather than trusted (see OrganizationRestoreService KDoc's documented partial-write " +
                    "tradeoff) -- expected $actualDigest, manifest declared ${manifestEntry.contentSha256}",
            )
        }
        return rowCount
    }

    /**
     * F4: the exchange switch and the consents are written already neutral (in the SAME transaction as the row), so no partner pull can ever see the
     * restored consents -- not between two tables, not after a later table or blob failed. The content checksum is computed over the original line.
     */
    private fun neutralizeFederationRow(
        table: TableMetadata,
        row: JsonObject,
        counter: java.util.concurrent.atomic.AtomicLong,
        auctionCounter: java.util.concurrent.atomic.AtomicLong,
        restoredConsents: RestoredAuctionConsents,
        restoredCarpoolConsents: RestoredCarpoolConsents,
    ): JsonObject =
        when (table.tableName) {
            "organization_settings" -> {
                var result = row
                result = withValidMailLanguage(result)
                result = withValidContentLanguage(result)
                result = withValidOrganizationCountryCode(result)
                result = withTranslationSwitchOff(result)
                result = withAuctionTranslationSwitchOff(result)
                result = withCarpoolTranslationSwitchOff(result)
                result = withMeetingSeriesSwitchOff(result)
                result = withMeetingInvitationSwitchesFailClosed(result)
                result = withPushSwitchOff(result)
                result = withGroupChatSwitchOff(result)
                result = withDunningSwitchesOff(result)
                if ((result["carpool_federation_enabled"] as? JsonPrimitive)?.contentOrNull == "true") {
                    counter.incrementAndGet()
                    result = JsonObject(result + ("carpool_federation_enabled" to JsonPrimitive(false)))
                }
                // The auction exchange switch is written already off as well (same transaction as the row).
                if ((result["auction_federation_enabled"] as? JsonPrimitive)?.contentOrNull == "true") {
                    result = JsonObject(result + ("auction_federation_enabled" to JsonPrimitive(false)))
                }
                result
            }
            "event" -> withDefaultTranslationConsent(row)
            "partner_server" -> withValidRemoteCountryCode(withPartnerTranslationAllowedRestored(row))
            "auction" -> {
                val row = withAuctionTranslationConsentTextVersion(withDefaultAuctionTranslationConsent(row))
                val consented = (row["federation_opt_in"] as? JsonPrimitive)?.contentOrNull == "true"
                if (consented) {
                    auctionCounter.incrementAndGet()
                    restoredConsents.note(row)
                }
                if (consented || (row["federation_opt_in_at"] != null && row["federation_opt_in_at"] != JsonNull)) {
                    JsonObject(row + mapOf("federation_opt_in" to JsonPrimitive(false), "federation_opt_in_at" to JsonNull))
                } else {
                    row
                }
            }
            "carpool_posting" -> {
                val row = withDefaultCarpoolTranslationConsent(row)
                val consented = (row["federation_opt_in"] as? JsonPrimitive)?.contentOrNull == "true"
                if (consented) {
                    counter.incrementAndGet()
                    restoredCarpoolConsents.note(row)
                }
                if (consented || (row["federation_opt_in_at"] != null && row["federation_opt_in_at"] != JsonNull)) {
                    JsonObject(row + mapOf("federation_opt_in" to JsonPrimitive(false), "federation_opt_in_at" to JsonNull))
                } else {
                    row
                }
            }
            else -> row
        }

    /** Writes the global tombstones for [consents] in their own transaction. Never throws (the restore result must not depend on it); logs a number only. */
    private fun tellPartnersAboutRestoredAuctions(
        consents: RestoredAuctionConsents,
        now: LocalDateTime,
    ) {
        val targets = consents.targets()
        if (targets.isEmpty()) return
        try {
            val written = transaction(database) { AuctionFederationStore.withdrawAfterRestore(targets = targets, now = now) }
            logger.info { "restore: $written auction hint withdrawal(s) written${if (consents.truncated) " (list truncated)" else ""}" }
        } catch (e: Exception) {
            logger.warn { "restore: writing auction hint withdrawals failed (${e::class.simpleName})" }
        }
    }

    /**
     * Writes the global carpool tombstones for [consents] in their own transaction. Never throws (the restore result must not depend on it); logs
     * numbers only, never an id, a place or a date. The two tell-partner steps are independent: one failing never skips the other.
     */
    private fun tellPartnersAboutRestoredCarpool(
        consents: RestoredCarpoolConsents,
        now: LocalDateTime,
    ) {
        val targets = consents.targets()
        if (targets.isEmpty()) return
        try {
            val written = transaction(database) { CarpoolFederationStore.withdrawAfterRestore(targets = targets, now = now) }
            logger.info { "restore: $written carpool hint withdrawal(s) written${if (consents.truncated) " (list truncated)" else ""}" }
        } catch (e: Exception) {
            logger.warn { "restore: writing carpool hint withdrawals failed (${e::class.simpleName})" }
        }
    }

    /** UPDATE-by-primary-key first, INSERT only if that matched zero rows -- a portable upsert with no `ON CONFLICT` dialect dependency, working identically on H2 and Postgres. */
    private fun upsertRow(
        connection: Connection,
        table: TableMetadata,
        row: JsonObject,
    ) {
        val pkColumns = table.columns.filter { it.name in table.primaryKeyColumns }
        val nonPkColumns = table.columns.filter { it.name !in table.primaryKeyColumns }

        if (nonPkColumns.isNotEmpty()) {
            val setClause = nonPkColumns.joinToString(", ") { "\"${it.name}\" = ?" }
            val whereClause = table.primaryKeyColumns.joinToString(" AND ") { "\"$it\" = ?" }
            val updated =
                connection.prepareStatement("UPDATE \"${table.tableName}\" SET $setClause WHERE $whereClause").use { ps ->
                    JdbcRowCodec.bindRow(statement = ps, row = row, columns = nonPkColumns, startIndex = 1)
                    JdbcRowCodec.bindRow(statement = ps, row = row, columns = pkColumns, startIndex = nonPkColumns.size + 1)
                    ps.executeUpdate()
                }
            if (updated > 0) return
        }

        val columnList = table.columns.joinToString(", ") { "\"${it.name}\"" }
        val placeholders = table.columns.joinToString(", ") { "?" }
        connection.prepareStatement("INSERT INTO \"${table.tableName}\" ($columnList) VALUES ($placeholders)").use { ps ->
            JdbcRowCodec.bindRow(statement = ps, row = row, columns = table.columns, startIndex = 1)
            try {
                ps.executeUpdate()
            } catch (e: java.sql.SQLException) {
                // Only reachable for an all-primary-key table (no nonPkColumns branch to UPDATE
                // into first) whose row is already present -- treat as an idempotent no-op, same
                // spirit as the UPDATE-then-INSERT-if-absent path above. No table in the current
                // schema is all-primary-key (see V0.5.4 implementation notes), but this keeps the
                // upsert generic rather than silently wrong if a future domain ever adds one.
                if (nonPkColumns.isNotEmpty()) throw e
            }
        }
    }

    /**
     * Every live table's row count, excluding the exact Flyway-seeded singleton row where
     * [SEEDED_SINGLETON_ROWS] documents one exists for that table -- the pre-flight "is this
     * target actually fresh" check `restore` runs unless `allowNonEmptyTarget` is passed.
     */
    private fun findNonSeedRows(
        tx: JdbcTransaction,
        tables: List<TableMetadata>,
    ): List<String> {
        val findings = mutableListOf<String>()
        val connection = tx.rawConnection()
        for (table in tables) {
            val seed = SEEDED_SINGLETON_ROWS[table.tableName]
            val seededSetPredicate = SEEDED_ROW_SETS_NON_SEED_PREDICATE[table.tableName]
            val sql =
                if (seededSetPredicate != null) {
                    "SELECT COUNT(*) FROM \"${table.tableName}\" WHERE $seededSetPredicate"
                } else if (seed != null) {
                    "SELECT COUNT(*) FROM \"${table.tableName}\" WHERE \"${seed.first}\" <> ?"
                } else {
                    "SELECT COUNT(*) FROM \"${table.tableName}\""
                }
            val count =
                connection.prepareStatement(sql).use { ps ->
                    if (seed != null) ps.setObject(1, UUID.fromString(seed.second))
                    ps.executeQuery().use { rs ->
                        rs.next()
                        rs.getLong(1)
                    }
                }
            if (count > 0) findings += "${table.tableName} ($count row(s))"
        }
        return findings
    }

    /**
     * Writes one `assets/<folder>/<uuid>.<ext>` entry, or skips it with a warning. Strict name grammar (no sub-path, no traversal), only
     * an id that a restored row references, size cap, and the upload hardening again on the content ([BackupAssetRules.acceptableBytes]:
     * SVG through the crest sanitizer, raster by signature). Returns the number of bytes written, 0 if skipped.
     */
    private fun restoreAsset(
        zip: ZipFile,
        entry: ZipEntry,
        referencedAssetIds: Map<BackupAssetKind, Set<String>>,
        warnings: MutableList<String>,
    ): Long {
        val parsed =
            BackupAssetRules.parse(entry.name) ?: run {
                warnings += "Skipped asset entry with unsafe or unknown name: ${entry.name.take(ASSET_WARNING_NAME_LIMIT)}"
                return 0
            }
        if (parsed.id !in referencedAssetIds.getValue(parsed.kind)) {
            warnings += "Skipped asset entry not referenced by any restored row: ${entry.name}"
            return 0
        }
        if (entry.size > MAX_RESTORED_ASSET_BYTES) {
            warnings += "Skipped oversized asset entry: ${entry.name}"
            return 0
        }
        // Read at most cap+1 bytes: the declared size of a ZIP entry is not trusted.
        val bytes =
            zip.getInputStream(entry).use { input ->
                input.readNBytes((MAX_RESTORED_ASSET_BYTES + 1).toInt())
            }
        val accepted =
            BackupAssetRules.acceptableBytes(extension = parsed.extension, bytes = bytes) ?: run {
                warnings += "Skipped asset entry whose content failed validation: ${entry.name}"
                return 0
            }
        val root = assetRoots.rootFor(parsed.kind).apply { mkdirs() }.canonicalFile
        val target = File(root, "${parsed.id}.${parsed.extension}").canonicalFile
        if (target.parentFile != root) {
            warnings += "Skipped asset entry with unsafe path: ${entry.name}"
            return 0
        }
        val tmp = File(root, "${target.name}.tmp")
        tmp.writeBytes(accepted)
        java.nio.file.Files.move(
            tmp.toPath(),
            target.toPath(),
            java.nio.file.StandardCopyOption.ATOMIC_MOVE,
            java.nio.file.StandardCopyOption.REPLACE_EXISTING,
        )
        return accepted.size.toLong()
    }

    private fun resolveSafeBlobPath(relativeKey: String): File? {
        if (relativeKey.isBlank() || File(relativeKey).isAbsolute) return null
        val candidate = documentStorageRoot.resolve(relativeKey).canonicalFile
        val root = documentStorageRoot.canonicalFile
        return if (candidate == root || candidate.path.startsWith(root.path + File.separatorChar)) candidate else null
    }
}

private val NEWLINE_BYTE = "\n".toByteArray(Charsets.UTF_8)

private const val ASSET_WARNING_NAME_LIMIT = 120

/**
 * V1.9.322 c4: collects (id, end) of the auctions that carried a consent in the restored backup and are still open (status OPEN, Euro, end in the
 * future). Only values of the backup's own rows are kept, so a manipulated backup cannot name foreign ids that are not its own auctions. Capped at
 * [CAP] entries ([truncated] says so). Thread-safe.
 */
internal class RestoredAuctionConsents(
    private val restoreNow: LocalDateTime,
) {
    private val items = java.util.concurrent.ConcurrentLinkedQueue<AuctionWithdrawalTarget>()
    private val count =
        java.util.concurrent.atomic
            .AtomicInteger()

    @Volatile
    var truncated: Boolean = false
        private set

    fun note(row: JsonObject) {
        val status = (row["status"] as? JsonPrimitive)?.contentOrNull
        val currency = (row["currency"] as? JsonPrimitive)?.contentOrNull
        if (status != "OPEN" || currency == AuctionCurrencies.LTR) return
        val id = (row["id"] as? JsonPrimitive)?.contentOrNull?.let { runCatching { Uuid.parse(it) }.getOrNull() } ?: return
        val endsAt =
            (row["ends_at"] as? JsonPrimitive)?.contentOrNull?.let { runCatching { LocalDateTime.parse(it) }.getOrNull() } ?: return
        if (endsAt <= restoreNow) return
        if (count.incrementAndGet() > CAP) {
            truncated = true
            return
        }
        items.add(AuctionWithdrawalTarget(auctionId = id, endsAt = endsAt))
    }

    fun targets(): List<AuctionWithdrawalTarget> = items.toList()

    companion object {
        const val CAP = 10_000
    }
}

/**
 * Collects (id, departure date) of the carpool OFFERs that carried a consent in the restored backup and whose departure grace period is not over
 * yet (the same rule as the tombstone life: [CarpoolTeaserTombstonePolicy.expiresAt]). Only values of the backup's own rows are kept, so a
 * manipulated backup cannot name ids that are not its own trips. Capped at [CAP] entries ([truncated] says so). Thread-safe.
 */
internal class RestoredCarpoolConsents(
    private val restoreNow: LocalDateTime,
) {
    private val items = java.util.concurrent.ConcurrentLinkedQueue<CarpoolWithdrawalTarget>()
    private val count =
        java.util.concurrent.atomic
            .AtomicInteger()

    @Volatile
    var truncated: Boolean = false
        private set

    fun note(row: JsonObject) {
        if ((row["type"] as? JsonPrimitive)?.contentOrNull != "OFFER") return
        val id = (row["id"] as? JsonPrimitive)?.contentOrNull?.let { runCatching { Uuid.parse(it) }.getOrNull() } ?: return
        val departure =
            (row["departure_date"] as? JsonPrimitive)?.contentOrNull?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: return
        if (CarpoolTeaserTombstonePolicy.expiresAt(createdAt = restoreNow, departure = departure) <= restoreNow) return
        if (count.incrementAndGet() > CAP) {
            truncated = true
            return
        }
        items.add(CarpoolWithdrawalTarget(postingId = id, departureDate = departure))
    }

    fun targets(): List<CarpoolWithdrawalTarget> = items.toList()

    companion object {
        const val CAP = 10_000
    }
}
