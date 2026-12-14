package network.lapis.cloud.server.governance.series

import network.lapis.cloud.server.config.SecretEnv

/**
 * V1.9.372 -- configuration of the meeting-series poller. Pure string parsing, **deliberately no fail-fast** (same posture as `DunningConfig`): the
 * feature is gated by the DB switch `organization_settings.meeting_series_enabled`, so [load] cannot know at startup whether series are used.
 */
class MeetingSeriesConfig private constructor(
    /** `LAPIS_MEETING_SERIES_POLLER_ENABLED`, default `false`. Enable on exactly ONE instance of a deployment. */
    val pollerEnabled: Boolean,
    /** `LAPIS_MEETING_SERIES_POLL_INTERVAL_SECONDS`, default 3600, at least 60. */
    val pollIntervalSeconds: Long,
    /** `LAPIS_MEETING_SERIES_MAX_PER_TICK`, default 200, `coerceIn(1, 5000)`: cap of series planned and reminders sent per pass. */
    val maxPerTick: Int,
) {
    companion object {
        private const val DEFAULT_POLL_INTERVAL_SECONDS = 3600L
        private const val MIN_POLL_INTERVAL_SECONDS = 60L
        private const val DEFAULT_MAX_PER_TICK = 200

        fun load(env: (String) -> String? = SecretEnv::get): MeetingSeriesConfig =
            MeetingSeriesConfig(
                pollerEnabled = env("LAPIS_MEETING_SERIES_POLLER_ENABLED")?.trim().equals("true", ignoreCase = true),
                pollIntervalSeconds =
                    (env("LAPIS_MEETING_SERIES_POLL_INTERVAL_SECONDS")?.trim()?.toLongOrNull() ?: DEFAULT_POLL_INTERVAL_SECONDS)
                        .coerceAtLeast(MIN_POLL_INTERVAL_SECONDS),
                maxPerTick =
                    (env("LAPIS_MEETING_SERIES_MAX_PER_TICK")?.trim()?.toIntOrNull() ?: DEFAULT_MAX_PER_TICK).coerceIn(1, 5000),
            )
    }
}
