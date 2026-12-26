package network.lapis.cloud.client

import kotlinx.browser.window
import kotlin.js.Date
import kotlin.uuid.Uuid

/*
 * V1.9.397 -- the page a person wanted before the app sent them to the login. Kept for one login only, in `sessionStorage` (same tab), as
 * `kind|uuid|memberId|millis`. Only a fixed set of routes can be remembered: the target is rebuilt from the [Routes] constants and a
 * validated UUID, never from the stored string, and it is only followed by the account it was remembered for (or, when nobody was signed in,
 * by whoever signs in). See docs/architecture/pending-route.adoc.
 */
internal object PendingRoute {
    enum class Kind { MEETING, MOTION, TENDER, EVENT, ENCOUNTER, MEETINGS, MOTIONS, TENDERS }

    class Target(
        val kind: Kind,
        val route: String,
    )

    internal const val KEY = "lapis.pendingRoute"
    internal const val MAX_AGE_MS = 30.0 * 60.0 * 1000.0

    private val pattern = Regex("""^#?/(meetings|motions|tenders|events|begegnung)(?:/([0-9a-fA-F-]{36}))?$""")

    /** The kind and id of [hash] when it is one of the allowed pages; a query, a fragment, another host or any other shape is `null`. */
    fun parse(hash: String): Pair<Kind, String>? {
        val match = pattern.matchEntire(hash) ?: return null
        val section = match.groupValues[1]
        val rawId = match.groupValues[2]
        if (rawId.isEmpty()) {
            val kind =
                when (section) {
                    "meetings" -> Kind.MEETINGS
                    "motions" -> Kind.MOTIONS
                    "tenders" -> Kind.TENDERS
                    else -> return null
                }
            return kind to ""
        }
        val id = canonicalUuid(rawId) ?: return null
        val kind =
            when (section) {
                "meetings" -> Kind.MEETING
                "motions" -> Kind.MOTION
                "tenders" -> Kind.TENDER
                "events" -> Kind.EVENT
                "begegnung" -> Kind.ENCOUNTER
                else -> return null
            }
        return kind to id
    }

    private fun canonicalUuid(raw: String): String? = runCatching { Uuid.parse(raw.lowercase()).toString() }.getOrNull()

    fun routeOf(
        kind: Kind,
        id: String,
    ): String =
        when (kind) {
            Kind.MEETINGS -> Routes.MEETINGS
            Kind.MOTIONS -> Routes.MOTIONS
            Kind.TENDERS -> Routes.TENDERS
            Kind.MEETING -> detailRoute(Routes.MEETINGS, id)
            Kind.MOTION -> detailRoute(Routes.MOTIONS, id)
            Kind.TENDER -> detailRoute(Routes.TENDERS, id)
            Kind.EVENT -> detailRoute(Routes.EVENT_MANAGEMENT, id)
            Kind.ENCOUNTER -> Routes.ENCOUNTER_SPACE.replace(":spaceId", id)
        }

    fun remember(
        kind: Kind,
        id: String,
        memberId: String? = null,
    ) {
        runCatching { window.sessionStorage.setItem(KEY, "${kind.name}|$id|${memberId.orEmpty()}|${Date.now()}") }
    }

    /**
     * Remembers the current page when it is one of the allowed ones; any other page leaves the stored target alone. Without a [memberId]
     * the owner of a still valid stored entry is inherited: after a session expired, the redirect of the next protected page must not turn
     * the target of account A into one that anybody may follow.
     */
    fun rememberCurrentRoute(memberId: String? = null) {
        val (kind, id) = parse(window.location.hash) ?: return
        remember(kind, id, memberId ?: validOwner())
    }

    /** The owner of the stored entry when that entry is well formed, known, not expired and has an owner; else `null`. */
    private fun validOwner(): String? {
        val parts = runCatching { window.sessionStorage.getItem(KEY) }.getOrNull()?.split("|") ?: return null
        if (parts.size != 4 || Kind.entries.none { it.name == parts[0] }) return null
        val storedAt = parts[3].toDoubleOrNull() ?: return null
        val age = Date.now() - storedAt
        if (age < 0 || age > MAX_AGE_MS) return null
        return parts[2].takeIf { it.isNotEmpty() }
    }

    /** The stored target for [currentMemberId], read once: whatever is stored is removed, valid or not. */
    fun take(currentMemberId: String?): Target? {
        val raw = runCatching { window.sessionStorage.getItem(KEY) }.getOrNull()
        clear()
        val parts = raw?.split("|") ?: return null
        if (parts.size != 4) return null
        val kind = Kind.entries.firstOrNull { it.name == parts[0] } ?: return null
        val storedAt = parts[3].toDoubleOrNull() ?: return null
        val age = Date.now() - storedAt
        if (age < 0 || age > MAX_AGE_MS) return null
        val owner = parts[2]
        if (owner.isNotEmpty() && owner != currentMemberId) return null
        val needsId = kind !in setOf(Kind.MEETINGS, Kind.MOTIONS, Kind.TENDERS)
        val id = if (needsId) canonicalUuid(parts[1]) ?: return null else ""
        return Target(kind, routeOf(kind, id))
    }

    /** The kind of the stored target (for the hint on the login screen); does not consume it. */
    fun peekKind(): Kind? {
        val parts = runCatching { window.sessionStorage.getItem(KEY) }.getOrNull()?.split("|") ?: return null
        if (parts.size != 4) return null
        val storedAt = parts[3].toDoubleOrNull() ?: return null
        if (Date.now() - storedAt > MAX_AGE_MS) return null
        return Kind.entries.firstOrNull { it.name == parts[0] }
    }

    fun clear() {
        runCatching { window.sessionStorage.removeItem(KEY) }
    }
}

/** The line on the login screen that says where the login leads on to. */
internal fun pendingRouteHint(kind: PendingRoute.Kind): String =
    when (kind) {
        PendingRoute.Kind.MEETING -> io.kvision.i18n.gettext("Nach der Anmeldung geht es zur Sitzung.")
        PendingRoute.Kind.MOTION -> io.kvision.i18n.gettext("Nach der Anmeldung geht es zum Antrag.")
        PendingRoute.Kind.TENDER -> io.kvision.i18n.gettext("Nach der Anmeldung geht es zur Ausschreibung.")
        PendingRoute.Kind.EVENT -> io.kvision.i18n.gettext("Nach der Anmeldung geht es zur Veranstaltung.")
        PendingRoute.Kind.ENCOUNTER -> io.kvision.i18n.gettext("Nach der Anmeldung geht es zur Begegnung.")
        PendingRoute.Kind.MEETINGS -> io.kvision.i18n.gettext("Nach der Anmeldung geht es zu den Sitzungen.")
        PendingRoute.Kind.MOTIONS -> io.kvision.i18n.gettext("Nach der Anmeldung geht es zu den Anträgen.")
        PendingRoute.Kind.TENDERS -> io.kvision.i18n.gettext("Nach der Anmeldung geht es zu den Ausschreibungen.")
    }

/**
 * Where a signed-in caller goes after the login, in this order: the OAuth `returnTo` of the hash, a remembered room poll, a remembered
 * auction hint, the [PendingRoute], else [dashboard]. `true` = the page is being left by a full-page navigation.
 */
internal fun continueAfterLogin(
    currentMemberId: String?,
    dashboard: () -> Unit,
    navigate: (String) -> Unit = ::navigateTo,
): Boolean {
    if (continueToReturnTo()) {
        PendingRoute.clear()
        return true
    }
    if (continueToRoomPollViewer() || continueToAuctionHint()) {
        PendingRoute.clear()
        return false
    }
    val target = PendingRoute.take(currentMemberId)
    if (target != null) navigate(target.route) else dashboard()
    return false
}
