package network.lapis.cloud.server.translation

import kotlinx.datetime.LocalDateTime
import kotlin.uuid.Uuid

/**
 * The kinds of public content that can be translated just in time. Literals are only ever appended (the value is persisted as text and guarded
 * by a database CHECK that a later wave extends with a new migration). `PARTNER_EVENT` (V1.9.345, T4) is the cached text of a partner's event; its `content_id` is a [PartnerTranslationKey]. **No `ARTICLE`**: articles are deliberately out of scope
 * (`TranslationStructureTest` pins that).
 */
internal enum class TranslatableContentType {
    EVENT,
    PARTNER_EVENT,

    /** V1.9.346 (T5): title and description of an own auction (members only, only while the auction is effectively open). */
    AUCTION,

    /** V1.9.346 (T5): the TITLE of an auction hint received from a DIRECT partner; its `content_id` is [PartnerTranslationKey.ofAuction]. */
    PARTNER_AUCTION,

    /** V1.9.347 (T6): the `notes` of a carpool trip (members only, only while the trip is not past, never for the author). `content_id` = the trip id. */
    CARPOOL,
}

internal enum class TranslatableField { TITLE, SUMMARY, DESCRIPTION, COVER_IMAGE_ALT, NOTES }

internal enum class TranslationState {
    TRANSLATED,
    SAME_LANGUAGE,
    DISABLED,
    NO_CONSENT,
    NOT_PUBLIC,
    NOT_FOUND,
    PENDING,

    /** V1.9.345 (T4): the operator switched the translation off for this partner (or for a direct partner on the way). */
    PARTNER_NOT_ALLOWED,

    /** V1.9.345 (T4): the origin sent no usable source language. */
    UNKNOWN_LANGUAGE,

    /** V1.9.345 (T4): the stored text failed the hostile-text guard (see [PartnerTranslationGuard]); shown as the original. */
    NOT_TRANSLATABLE,

    /** V1.9.346 (T5): the auction is not effectively open (status not OPEN or `endsAt` passed -- lazy close). Shown as the original. */
    NOT_OPEN,

    /** V1.9.346 (T5): the partner auction hint did not come from a direct partner (hop 1). */
    HOP_NOT_DIRECT,

    /** V1.9.347 (T6): the viewer is the author of the content; the original is shown (nobody translates their own text for themselves). */
    OWN_CONTENT,
}

/**
 * The answer of one translation request. [fields] is always complete for the fields the content has: the translation OR the original, never a
 * mixture (all-or-nothing per content and language pair).
 */
internal data class TranslationOutcome(
    val deliveredLang: String,
    val sourceLang: String,
    val requestedLang: String,
    val state: TranslationState,
    val fields: Map<TranslatableField, String>,
) {
    val translated: Boolean get() = state == TranslationState.TRANSLATED
    val machineTranslated: Boolean get() = translated
    val translationPending: Boolean get() = state == TranslationState.PENDING
}

internal data class ContentTranslationRow(
    val contentType: TranslatableContentType,
    val contentId: Uuid,
    val field: TranslatableField,
    val sourceSha256: String,
    val sourceLang: String,
    val targetLang: String,
    val translatedText: String,
    val modelProfile: String,
    /** Only filled when read back from the store (V1.9.347, data export); a row to insert leaves it `null` (the store stamps it). */
    val createdAt: LocalDateTime? = null,
)
