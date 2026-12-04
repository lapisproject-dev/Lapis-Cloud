package network.lapis.cloud.client

import io.kvision.core.Container
import io.kvision.html.Button
import io.kvision.html.ButtonStyle
import io.kvision.html.Div
import io.kvision.html.Link
import io.kvision.html.div
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import io.kvision.panel.vPanel
import io.kvision.table.Row
import io.kvision.table.Table
import kotlinx.browser.window
import network.lapis.cloud.shared.rpc.NotFoundException
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLTableElement
import org.w3c.dom.events.Event

/**
 * V1.9.192 -- the one master-detail pattern (Gremien, Sitzungen; Umfragen and Konsensieren reuse the back button).
 *
 * A list is a real table whose name column is a real link (`<a href="#/committees/<id>">`, so Ctrl-click and middle-click work
 * natively); the row itself has no click handler. The detail page is its own route (deep link), has a deterministic "Zur Übersicht"
 * button ABOVE the h1 (never `history.back()`), and the list gives the focus back to the link that was opened.
 *
 * All text that comes from the server is sanitized here ([sanitizeUntrustedI18nText]); ids in routes are URL-encoded.
 */

private external fun encodeURIComponent(value: String): String

/** CSS class of a data row of a [masterTable] (hover tint, see `theme.css`). */
internal const val MASTER_ROW_CLASS = "lapis-master-row"

/** CSS class of the "Zur Übersicht" button (natural width, left aligned, see `theme.css`). */
internal const val BACK_BUTTON_CLASS = "lapis-back-button"

/** Attribute that carries the record id on the name link (target of the focus restore). */
internal const val RECORD_ID_ATTRIBUTE = "data-record-id"

/** V1.9.355: how many "Mehr laden" pages a return to a list restores at most (DoS cap of the restore loop). */
internal const val MASTER_DETAIL_MAX_RESTORE_PAGES = 5

/** V1.9.355: static marker (no transition) on the row / card of the record that was opened last. */
internal const val ROW_MARKER_CLASS = "table-active"

/** `"$base/<id>"` with the id URL-encoded, so an id can never inject anything into an `href` or a route. */
internal fun detailRoute(
    base: String,
    id: String,
): String = "$base/${encodeURIComponent(id)}"

/**
 * The table of a master list: [standardTable] (R14/R15, `scope="col"` headers) plus a visually hidden `<caption>` as its accessible
 * name. [caption] must be a static `tr()` text.
 */
internal fun Container.masterTable(
    caption: String,
    headers: List<TableHeader>,
    mobileLayout: TableMobileLayout = TableMobileLayout.CARDS,
): Table {
    requireValidMobileHidden(headers)
    val table = standardTable(headers, stickyFirstColumn = mobileLayout == TableMobileLayout.SCROLL)
    table.caption = caption
    table.addCssClass(REPORT_CAPTION_HIDDEN_CLASS)
    if (mobileLayout == TableMobileLayout.CARDS) table.addCssClass(TABLE_CARDS_CLASS)
    val hidden = headers.indices.filter { headers[it].mobileHidden }.toSet()
    var observer: TableLabelObserver? = null
    table.addAfterInsertHook { vnode ->
        val element = vnode.elm as? HTMLTableElement ?: return@addAfterInsertHook
        observer?.stop()
        observer = TableLabelObserver(element, hidden).also { it.start() }
    }
    table.addAfterDestroyHook {
        observer?.stop()
        observer = null
    }
    return table
}

/** How a [masterTable] behaves below 768 px: a card list (default) or a sideways scrolling table with a sticky first column. */
internal enum class TableMobileLayout { CARDS, SCROLL }

/** Marks a data row of a [masterTable]. */
internal fun Row.masterRow() {
    addCssClass(MASTER_ROW_CLASS)
}

/**
 * The name link of a master row: a real anchor to the detail route. [text] is untrusted and sanitized. A click remembers the id
 * ([MasterDetailFocus]) so the list can give the focus back; the navigation itself is the browser's own (hash link). [depth] (V1.9.355)
 * reports how many pages the list had loaded at the moment of the click, so the return can load them again.
 *
 * On the return the link takes the focus and its row (or card) gets [ROW_MARKER_CLASS]. Both happen once, at the first build: a re-render of
 * the table (sort, mode switch) drops the marker, on purpose. The insert hook is registered BEFORE the widget is added.
 */
internal fun Container.recordLink(
    text: String,
    base: String,
    id: String,
    depth: (() -> Int)? = null,
): Link {
    val link = Link(label = sanitizeUntrustedI18nText(text), url = "#${detailRoute(base, id)}")
    link.setAttribute(RECORD_ID_ATTRIBUTE, id)
    link.onClick {
        MasterDetailFocus.remember(base, id)
        depth?.let { MasterDetailFocus.rememberDepth(base, it()) }
    }
    if (MasterDetailFocus.consumeIfRemembered(base, id)) {
        link.addAfterInsertHook { vnode ->
            val element = vnode.elm as? HTMLElement ?: return@addAfterInsertHook
            element.focus()
            element.closest("tr, .lapis-data-card")?.classList?.add(ROW_MARKER_CLASS)
        }
    }
    add(link)
    return link
}

/**
 * "Zur Übersicht" above the page header of a detail page. Always navigates to [listRoute] (never `history.back()`, which would leave
 * the app after a deep link). Natural width, not full width (`lapis-back-button`). V1.9.194: [label] names the goal where "Übersicht" is
 * not it ("Zur Liste"); the rule is arrow plus text that says WHERE it goes, never a bare "Zurück".
 */
internal fun Container.overviewBackButton(
    listRoute: String,
    label: String = tr("Zur Übersicht"),
    isDirty: () -> Boolean = { false },
    navigate: (String) -> Unit = ::navigateTo,
): Button = backButton(label) { if (isDirty()) confirmDiscardInputs { navigate(listRoute) } else navigate(listRoute) }

/** V1.9.355: the one sentence next to the back button of a detail page (unknown id, or not visible to the caller). */
internal fun Container.detailNotFound(text: String = tr("Eintrag nicht gefunden.")): Div = div(text) { addCssClasses("text-muted") }

/**
 * V1.9.355: the browser's own question when the tab is closed or reloaded while [isDirty]. The listener goes away with the page.
 * No route guard: sidebar and browser back stay as before (a router guard would be a wave of its own).
 */
internal fun Container.leaveGuard(isDirty: () -> Boolean) {
    val beforeUnload: (Event) -> Unit = { event ->
        if (isDirty()) {
            event.preventDefault()
            event.asDynamic().returnValue = ""
        }
    }
    window.addEventListener("beforeunload", beforeUnload)
    addWithLifecycle(Div(), onDestroy = { window.removeEventListener("beforeunload", beforeUnload) })
}

/**
 * V1.9.355: brings a "Mehr laden" list back to the depth it had when the record was opened. The first page is already on screen; further pages
 * are loaded one after the other until the depth is reached, the remembered link was built, or [loadNextPage] reports that there is no more
 * (`false`). Capped by [MASTER_DETAIL_MAX_RESTORE_PAGES] and [screenCap]. A record that is not found hands the focus to [fallback].
 */
internal suspend fun restoreListDepth(
    base: String,
    screenCap: Int,
    loadNextPage: suspend () -> Boolean,
    fallback: () -> HTMLElement?,
) {
    val depth = MasterDetailFocus.takeRestoreDepth(base, screenCap)
    var pages = 1
    while (pages < depth && MasterDetailFocus.isPending(base)) {
        if (!loadNextPage()) break
        pages++
    }
    MasterDetailFocus.finishRestore(base, fallback)
}

/**
 * V1.9.194: THE back button of the app -- arrow icon plus a visible text that names the goal, outline secondary, natural width (never
 * `w-100`/`d-grid`). Used wherever a screen is left towards another one without a route change of its own (voting booths, conference
 * dock, editors, notices). A caller that needs the button before its handler exists leaves [onBack] empty and adds `onClick` later. [overviewBackButton] is the same component for a plain route.
 */
internal fun Container.backButton(
    label: String,
    onBack: () -> Unit = {},
): Button {
    val button = newActionButton(ActionIcon.BACK, label, ButtonStyle.OUTLINESECONDARY)
    button.addCssClass(BACK_BUTTON_CLASS)
    button.onClick { onBack() }
    add(button)
    return button
}

/**
 * V1.9.355: the one scaffold of a detail page: wide data shell, "Zur Übersicht" above the content, then the record loaded by [load]. A record
 * the server does not know (`NotFoundException`) or a `null` answer is the one sentence [notFoundText] next to the back button; any other
 * failure is the error state with "Erneut versuchen". [render] builds the page header (record name) and the content; the returned
 * [DataSection] reloads the page after a write.
 */
internal fun <T : Any> Container.detailPage(
    listRoute: String,
    load: suspend () -> T?,
    notFoundText: String = tr("Eintrag nicht gefunden."),
    backLabel: String = tr("Zur Übersicht"),
    isDirty: () -> Boolean = { false },
    backRoute: (() -> String)? = null,
    render: (SimplePanel, T) -> Unit,
): DataSection {
    val root = dataScreenRoot()
    // [backRoute] is read at click time, for a list query that is only known once the record has loaded.
    root.overviewBackButton(MasterDetailFocus.listRoute(listRoute), backLabel, isDirty) { fixed ->
        navigateTo(backRoute?.invoke() ?: fixed)
    }
    val section =
        root.dataSection<DetailLoad<T>>(
            isEmpty = { false },
            load = {
                guarded {
                    DetailLoad(
                        try {
                            load()
                        } catch (e: NotFoundException) {
                            null
                        },
                    )
                }
            },
            render = { body, result ->
                val value = result.value
                if (value == null) body.detailNotFound(notFoundText) else render(body.vPanel(spacing = 10), value)
            },
        )
    section.reload()
    return section
}

/** Wraps the answer of a detail load, so "not found" (`null`) stays apart from "failed" (no wrapper at all). */
private class DetailLoad<T>(
    val value: T?,
)

/**
 * V1.9.355: an old query deep link (`?item=<id>`, `?import=<id>`) -> the route of the record page, or `null` when [hash] carries no
 * UUID-shaped value for [param] (then the list is shown as it is). The target is fixed; only an id of UUID shape gets into it.
 */
internal fun legacyRecordRedirect(
    hash: String,
    param: String,
    base: String,
): String? = parseHashQueryParam(hash, param)?.takeIf { looksLikeUuid(it) }?.let { detailRoute(base, it) }

/**
 * V1.9.355: writes the structural filters of a list (tab, status, enum, date, UUID, page size -- never free text) into the hash query of the
 * current history entry (`replaceState`, no new entry) and remembers it for the back button of the detail page. `null` / blank values are
 * left out.
 */
internal fun replaceListQuery(
    base: String,
    params: List<Pair<String, String?>>,
) {
    val query =
        params
            .filter { !it.second.isNullOrBlank() }
            .joinToString("&") { (name, value) -> name + "=" + encodeURIComponent(value.orEmpty()) }
    MasterDetailFocus.rememberQuery(base, query)
    val route = if (query.isEmpty()) "#$base" else "#$base?$query"
    runCatching { window.history.replaceState(null, "", route) }
}

/**
 * Remembers, per list route, which record was opened last, so that "Zur Übersicht" (or the browser's back button) lands on the very
 * link again. Module-wide, no `localStorage`. The entry is consumed by the first restore and dropped by [clearAll] whenever the
 * person goes to a route outside the two master-detail families (see `show` in `Routing.kt`), so a fresh visit never restores.
 */
internal object MasterDetailFocus {
    private val last = mutableMapOf<String, String>()
    private val depths = mutableMapOf<String, Int>()
    private val texts = mutableMapOf<String, String>()
    private val queries = mutableMapOf<String, String>()

    /** V1.9.355: the structural filter query of a list (what the back button restores). */
    fun rememberQuery(
        base: String,
        query: String,
    ) {
        queries[base] = query
    }

    /** [base] with the remembered filter query, a route for [navigateTo]. */
    fun listRoute(base: String): String = queries[base]?.takeIf { it.isNotEmpty() }?.let { "$base?$it" } ?: base

    /** V1.9.355: pages loaded when the record was opened. */
    fun rememberDepth(
        base: String,
        pages: Int,
    ) {
        depths[base] = pages
    }

    /** V1.9.355: the page depth to restore (1..min of [MASTER_DETAIL_MAX_RESTORE_PAGES] and [screenCap]); consumes the entry. */
    fun takeRestoreDepth(
        base: String,
        screenCap: Int = MASTER_DETAIL_MAX_RESTORE_PAGES,
    ): Int = (depths.remove(base) ?: 1).coerceAtMost(minOf(MASTER_DETAIL_MAX_RESTORE_PAGES, screenCap)).coerceAtLeast(1)

    /** True while a record is remembered and its link has not been built yet. */
    fun isPending(base: String): Boolean = base in last

    /** The record was not found after the last page: forget it and put the focus on [fallback] (no live region). */
    fun finishRestore(
        base: String,
        fallback: () -> HTMLElement?,
    ) {
        if (last.remove(base) == null) return
        val element = fallback() ?: return
        element.setAttribute("tabindex", "-1")
        element.focus()
    }

    /**
     * V1.9.355: a free-text search (a person's or account name) is kept here and never in the URL, so no name ends up in the browser history.
     * Dropped by [clearAll] like the focus data.
     */
    fun rememberText(
        base: String,
        text: String,
    ) {
        texts[base] = text
    }

    fun textOf(base: String): String = texts[base].orEmpty()

    fun remember(
        base: String,
        id: String,
    ) {
        last[base] = id
    }

    /** The remembered id of [base] without consuming it (tests). */
    fun peek(base: String): String? = last[base]

    fun clearAll() {
        last.clear()
        depths.clear()
        texts.clear()
        queries.clear()
    }

    /**
     * True (once) when [id] is the remembered record of [base]; the name link then takes the focus as soon as it is in the DOM. Called by
     * [recordLink] while it builds the link, so the insert hook is registered before the widget is added.
     */
    fun consumeIfRemembered(
        base: String,
        id: String,
    ): Boolean {
        if (last[base] != id) return false
        last.remove(base)
        return true
    }
}
