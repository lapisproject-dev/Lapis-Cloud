package network.lapis.cloud.server.geo

import network.lapis.cloud.server.routes.FLAG_ICONS_ASSET_DIR
import network.lapis.cloud.shared.domain.CountryCodes

/** V1.9.357 -- the same-origin path of the flag of [code], built ONLY from a validated code; `null` for everything else (no path from input). */
internal fun flagAssetPath(code: String?): String? =
    CountryCodes.strictCodeOrNull(code)?.let { "/assets/$FLAG_ICONS_ASSET_DIR/4x3/${it.lowercase(java.util.Locale.ROOT)}.svg" }
