package network.lapis.cloud.server.carpool

import network.lapis.cloud.server.translation.TranslationService

/**
 * V1.9.125 -- the long-lived collaborators of the carpool service, created ONCE in `Application.kt` (a request-scoped service instance must not
 * own state that has to outlive the request: the rate-limit windows and the invitee tokens). Tests inject their own (clock, no-op mailer).
 */
internal class CarpoolDeps(
    val rateLimiter: CarpoolRateLimiter = CarpoolRateLimiter(),
    val refStore: CarpoolInviteeRefStore = CarpoolInviteeRefStore(),
    val notifier: CarpoolNotifier = CarpoolNotifier(NoOpCarpoolNoticeMailer),
    /** V1.9.347 (T6): the translation service of the members' carpool list; `null` (tests, or none built) means "never translated". */
    val translation: TranslationService? = null,
) {
    /** The same long-lived collaborators plus the translation service (`Application.kt` builds the service after the deps). */
    fun withTranslation(service: TranslationService): CarpoolDeps =
        CarpoolDeps(rateLimiter = rateLimiter, refStore = refStore, notifier = notifier, translation = service)
}
