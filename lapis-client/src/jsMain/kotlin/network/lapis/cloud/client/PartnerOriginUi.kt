package network.lapis.cloud.client

import io.kvision.core.Container
import io.kvision.html.span
import io.kvision.i18n.I18n
import io.kvision.i18n.gettext
import network.lapis.cloud.shared.domain.CountryCodes
import network.lapis.cloud.shared.domain.PartnerOriginInfoDto
import network.lapis.cloud.shared.domain.PartnerServerKind

/*
 * V1.9.357 -- how the origin of a foreign content is named: "Partnerserver: host" or "Fremdserver: host", plus the country the origin declares
 * about itself (decorative flag and name; nothing without a valid code). Only composed msgids: the catalogue has no msgctxt and the plain word
 * "Partnerserver" is already a plural heading.
 */

internal fun partnerOriginLabel(
    kind: PartnerServerKind,
    host: String,
): String =
    when (kind) {
        PartnerServerKind.PARTNER -> gettext("Partnerserver: %1", sanitizeUntrustedI18nText(host))
        PartnerServerKind.FOREIGN -> gettext("Fremdserver: %1", sanitizeUntrustedI18nText(host))
    }

/** The info of [host]; an unknown host counts as foreign, without a country. */
internal fun originInfoFor(
    host: String,
    origins: Map<String, PartnerOriginInfoDto>,
): PartnerOriginInfoDto = origins[host] ?: PartnerOriginInfoDto(host = host, kind = PartnerServerKind.FOREIGN)

/** " · [flag] name"; adds nothing for a missing or invalid code. */
internal fun Container.countrySegment(code: String?) {
    val valid = CountryCodes.strictCodeOrNull(code) ?: return
    span(" · ")
    countryFlag(valid)
    span(countryDisplayName(valid, I18n.language))
}
