package network.lapis.cloud.server.encounter

import network.lapis.cloud.server.config.SecretEnv

/**
 * V1.9.362 -- the instance switch of "Hoeren in der Naehe" (proximity audio). Environment variable `LAPIS_ENCOUNTER_PROXIMITY_AUDIO_ENABLED`;
 * ONLY the exact value `true` (case-insensitive) switches it on, everything else (unset, empty, `1`, `yes`) is off. Not a secret.
 * Off by default: the function stays off until the open gates (device test, tone gap, relay, server-side subscription control against a real
 * LiveKit) are confirmed, see CHANGELOG.
 */
data class EncounterProximityConfig(
    val enabled: Boolean,
) {
    companion object {
        const val ENV_NAME = "LAPIS_ENCOUNTER_PROXIMITY_AUDIO_ENABLED"

        fun load(env: (String) -> String? = SecretEnv::get): EncounterProximityConfig =
            EncounterProximityConfig(enabled = env(ENV_NAME)?.trim()?.equals("true", ignoreCase = true) == true)
    }
}
