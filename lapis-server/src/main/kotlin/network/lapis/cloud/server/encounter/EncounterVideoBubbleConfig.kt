package network.lapis.cloud.server.encounter

import network.lapis.cloud.server.config.SecretEnv

/**
 * V1.9.365 -- the instance switch of the voluntary video bubble at an encounter table. Environment variable
 * `LAPIS_ENCOUNTER_VIDEO_BUBBLES_ENABLED`; ONLY the exact value `true` (case-insensitive) switches it on, everything else (unset, empty, `1`,
 * `yes`) is off. Not a secret. Off by default: the function stays off until the open gates (device test, relay with real browsers, load run,
 * legal review of the entry notice) are confirmed, see CHANGELOG.
 */
data class EncounterVideoBubbleConfig(
    val enabled: Boolean,
) {
    companion object {
        const val ENV_NAME = "LAPIS_ENCOUNTER_VIDEO_BUBBLES_ENABLED"

        fun load(env: (String) -> String? = SecretEnv::get): EncounterVideoBubbleConfig =
            EncounterVideoBubbleConfig(enabled = env(ENV_NAME)?.trim()?.equals("true", ignoreCase = true) == true)
    }
}
