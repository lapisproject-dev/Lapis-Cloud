package network.lapis.cloud.client

import io.kvision.core.Container
import io.kvision.core.onClick
import io.kvision.html.TAG
import io.kvision.html.div
import io.kvision.html.span
import io.kvision.html.tag
import io.kvision.i18n.gettext
import io.kvision.panel.SimplePanel
import io.kvision.table.HeaderCell
import io.kvision.table.Scope
import io.kvision.table.cell
import io.kvision.table.row
import kotlinx.browser.window
import org.w3c.dom.events.Event

/**
 * Sort behaviour of a [dataTable]: whether a third click switches sorting off ([allowUnsorted]) and which
 * direction a column starts with ([firstDirection], e.g. newest-first for a date column).
 */
class SortOptions(
    val allowUnsorted: Boolean = false,
    val firstDirection: (String) -> SortDirection = { SortDirection.ASC },
)

/**
 * "Is the viewport narrow enough for the card list?" as an injectable source, so the mode switch is
 * testable without resizing a real browser (see `DataTableWidgetTest`).
 */
internal interface NarrowViewportSource {
    val matches: Boolean

    /** Registers [listener] for changes; returns the function that unregisters it again. */
    fun subscribe(listener: (Boolean) -> Unit): () -> Unit
}

/** The real thing: `window.matchMedia(cardListMediaQuery())`. */
internal object BrowserNarrowViewport : NarrowViewportSource {
    override val matches: Boolean
        get() = window.matchMedia(cardListMediaQuery()).matches

    override fun subscribe(listener: (Boolean) -> Unit): () -> Unit {
        val mediaQuery = window.matchMedia(cardListMediaQuery())
        val handler: (Event) -> Unit = { listener(mediaQuery.matches) }
        mediaQuery.addEventListener("change", handler)
        return { mediaQuery.removeEventListener("change", handler) }
    }
}

/**
 * The data table of the UI/UX guideline (Welle V1.4.25): a `standardTable` on wide viewports, a card list
 * (`.lapis-card-list`, one `.lapis-data-card` per row) below [CARD_LIST_BREAKPOINT_PX].
 *
 * **Stateless on purpose** (Atkinson): rows and the current sort come from the caller, the renderer owns
 * no filter, offset or cursor. To sort, the caller reacts to [onSort] (usually: store the state, reload,
 * call [dataTable] again with `focusSortKey` set). The only state kept here is the current mode.
 *
 * - **Table mode**: sortable columns (those with a [DataColumn.sortKey], when [onSort] is given) get a
 *   native `button` inside the `th` -- Enter/Space work without a key handler -- plus `aria-sort` on the
 *   `th` (exactly one column is not `none`). `title` is the action, `aria-label` the state once sorted.
 *   Numeric columns carry `.lapis-num` on `td` and `th`; the actions column has an empty visible header.
 * - **Card mode**: the primary column is the card title without a label, every other column a `dt`/`dd`
 *   pair (empty pairs are dropped), [actions] go into a labelled `role="group"` (dropped when empty).
 *   There are no sort buttons here -- the sort order chosen on a wide screen simply stays.
 * - **Mode switch**: decided synchronously at construction (no flicker) and re-decided on every media
 *   query change, but re-rendered only when the mode really flips (rotating a device must not lose
 *   anything). The listener is released when the widget is destroyed (and picked up again if the same
 *   widget is re-inserted), and lazily when it fires for a widget that is no longer in the document.
 *
 * ## Why the insert/destroy hooks are registered BEFORE the panel is added
 *
 * `Widget.addAfterInsertHook`/`addAfterDestroyHook` do more than store a lambda: on the FIRST hook of a
 * widget they call `useSnabbdomDistinctKey()`, which gives the widget a `vnkey` that every later
 * `getSnOpt()` writes into the vnode as snabbdom's `key`. Registering a hook on a widget that is already
 * rendered therefore changes its key from `undefined` to `kv_widget_N` between two renders -- and the
 * next patch of the enclosing root no longer recognises the old vnode (`sameVnode` compares the key),
 * throws the DOM element away, builds a fresh one and runs the **destroy hook on a widget that is still
 * alive**. That is exactly what broke the narrow-viewport switch on a real page (V1.4.25): the destroy
 * hook released the media query listener behind the widget's back, after which no resize reached it any
 * more -- reproducibly on the member roster, where a second `dataSection` finishing its load patches the
 * root right after this one was built. So: hooks first, `add` second, and the key is stable from the very
 * first vnode on. `DataTableModeSwitchDomTest` guards this in a real, mounted `Root` -- a widget tree
 * that never reaches a `Root` cannot see any of it, because `refresh()` is a no-op there and no hook
 * ever runs.
 *
 * **Security**: cell content goes in as widget content only -- never `rich = true`, never `innerHTML`, no
 * data in `cssText`. Row values (member names, e-mail addresses) are foreign data.
 *
 * The cell lambdas run again on every re-render (sort, mode switch): keep no state in them that has to
 * survive a re-render.
 */
fun <R> Container.dataTable(
    columns: List<DataColumn<R>>,
    rows: List<R>,
    sort: SortState? = null,
    onSort: ((SortState?) -> Unit)? = null,
    sortOptions: SortOptions = SortOptions(),
    actions: ((Container, R) -> Unit)? = null,
    focusSortKey: String? = null,
    /** V1.9.355: accessible name of the table / card list, a resolved `gettext(...)` text. */
    label: String? = null,
): SimplePanel =
    dataTableWith(
        columns = columns,
        rows = rows,
        sort = sort,
        onSort = onSort,
        sortOptions = sortOptions,
        actions = actions,
        focusSortKey = focusSortKey,
        viewport = BrowserNarrowViewport,
        label = label,
    )

/**
 * [dataTable] for a plain read-only table (no sort, no actions) with an injectable [viewport]: the seam the screen-level table tests
 * use to render the table AND the card list without resizing the browser (`PseudoTableGoldenDomTest`).
 */
internal fun <R> Container.plainDataTable(
    columns: List<DataColumn<R>>,
    rows: List<R>,
    viewport: NarrowViewportSource = BrowserNarrowViewport,
    label: String? = null,
): SimplePanel =
    dataTableWith(
        columns = columns,
        rows = rows,
        sort = null,
        onSort = null,
        sortOptions = SortOptions(),
        actions = null,
        focusSortKey = null,
        viewport = viewport,
        label = label,
    )

/** [dataTable] with an injectable [viewport] -- the seam the widget tests use. */
internal fun <R> Container.dataTableWith(
    columns: List<DataColumn<R>>,
    rows: List<R>,
    sort: SortState?,
    onSort: ((SortState?) -> Unit)?,
    sortOptions: SortOptions,
    actions: ((Container, R) -> Unit)?,
    focusSortKey: String?,
    viewport: NarrowViewportSource,
    label: String? = null,
): SimplePanel {
    require(columns.isNotEmpty()) { "a data table needs at least one column" }
    // Validates the primary flags eagerly, in both modes (a second primary is a programming error).
    val layout = cardLayout(columnCount = columns.size, primaryFlags = columns.map { it.primary })
    val host = DataTablePanel()
    var cardMode = viewport.matches
    var pendingFocus = focusSortKey

    fun render() {
        // One patch for the whole switch (`singleRender`), not one per added widget: the table is never
        // half torn down on screen, and the listener below cannot observe a transient empty host.
        host.singleRender {
            host.removeAll()
            host.renderCount++
            host.headerCells = emptyList()
            host.cardMode = cardMode
            if (cardMode) {
                host.renderCardList(columns, rows, layout, actions, label)
            } else {
                host.renderTableMode(
                    columns = columns,
                    rows = rows,
                    sort = sort,
                    onSort = onSort,
                    sortOptions = sortOptions,
                    actions = actions,
                    focus = FocusRequest(key = { pendingFocus }, consumed = { pendingFocus = null }),
                    label = label,
                )
            }
        }
    }

    var unsubscribe: (() -> Unit)? = null

    fun release() {
        unsubscribe?.invoke()
        unsubscribe = null
    }

    /** Subscribes once; a second call while subscribed does nothing (see the insert hook below). */
    fun listen() {
        if (unsubscribe != null) return
        unsubscribe =
            viewport.subscribe { narrow ->
                val element = host.getElement()
                if (host.mounted && element != null && !element.isConnected) {
                    // Fired for a widget that has left the document without a destroy hook: stop listening.
                    release()
                    return@subscribe
                }
                if (narrow != cardMode) {
                    cardMode = narrow
                    render()
                }
            }
    }

    // ── The hooks BEFORE `add(host)` -- load-bearing, see this function's KDoc ──
    host.addAfterInsertHook {
        host.mounted = true
        // Re-attached after a detach that ran the destroy hook (`I18n.language` does exactly that via
        // `Root.restart()`, keeping the widget objects): pick the listener back up. No render here -- we
        // are inside a running snabbdom patch, and a re-render from within it would patch a stale root
        // vnode. A detach/re-attach is synchronous, so the mode cannot have gone stale in between.
        listen()
    }
    host.addAfterDestroyHook {
        host.mounted = false
        release()
    }
    render()
    add(host)
    // Only reached as a real subscription when the container is not (yet) mounted -- in a mounted tree the
    // insert hook above has already subscribed during `add`.
    listen()
    return host
}

/**
 * The panel [dataTable] returns. Plain [SimplePanel] for callers; the extra state exists for the widget
 * tests (KVision keeps a table's header row internal): the current mode, how often it was rendered and
 * the header cells of the last table render.
 *
 * [mounted] is not test-only: the mode-switch listener needs it to tell "never inserted" from "inserted
 * and since then torn out of the document without a destroy hook".
 */
internal class DataTablePanel : SimplePanel() {
    var cardMode: Boolean = false
    var renderCount: Int = 0
    var headerCells: List<HeaderCell> = emptyList()
    var mounted: Boolean = false
}

private fun <R> DataTablePanel.renderTableMode(
    columns: List<DataColumn<R>>,
    rows: List<R>,
    sort: SortState?,
    onSort: ((SortState?) -> Unit)?,
    sortOptions: SortOptions,
    actions: ((Container, R) -> Unit)?,
    focus: FocusRequest,
    label: String?,
) {
    val table = standardTable(headers = emptyList())
    // An accessible name for the table (audit fix): the screen's own heading is not associated with it. `label` is a resolved
    // `gettext(...)` text -- never a `tr(...)` marker string in an attribute.
    if (label != null) table.setAttribute("aria-label", label)
    val created = mutableListOf<HeaderCell>()

    fun addHeader(cell: HeaderCell) {
        created += cell
        table.addHeaderCell(cell)
    }
    columns.forEach { column ->
        val sortKey = column.sortKey
        if (sortKey == null || onSort == null) {
            addHeader(plainHeaderCell(TableHeader(title = column.title, numeric = column.numeric)))
        } else {
            addHeader(
                HeaderCell(scope = Scope.COL) {
                    // addCssClass (not the className argument): only it makes hasCssClass() truthful.
                    addCssClass("lapis-sort-th")
                    if (column.numeric) addCssClass(NUMERIC_CELL_CLASS)
                    setAttribute("aria-sort", ariaSortValue(sort, sortKey))
                    sortButton(column.title, sortKey, sort, onSort, sortOptions, focus)
                },
            )
        }
    }
    if (actions != null) {
        // Empty visible header, but a name for assistive technology.
        addHeader(
            HeaderCell(scope = Scope.COL) {
                setAttribute("aria-label", gettext("Aktionen"))
            },
        )
    }
    headerCells = created
    rows.forEach { data ->
        table.row {
            columns.forEach { column ->
                cell {
                    if (column.numeric) addCssClass(NUMERIC_CELL_CLASS)
                    column.cell(this, data)
                }
            }
            if (actions != null) {
                cell {
                    addCssClass(TABLE_ACTIONS_CELL_CLASS)
                    actions(this, data)
                }
            }
        }
    }
}

private fun Container.sortButton(
    columnTitle: String,
    sortKey: String,
    sort: SortState?,
    onSort: (SortState?) -> Unit,
    sortOptions: SortOptions,
    focus: FocusRequest,
) {
    val firstDirection = sortOptions.firstDirection(sortKey)
    val texts = sortButtonTexts(sort, sortKey, columnTitle, firstDirection, sortOptions.allowUnsorted)
    val button = tag(TAG.BUTTON)
    button.setAttribute("type", "button")
    button.title = texts.tooltip
    button.setAttribute("aria-label", texts.ariaLabel)
    button.span(columnTitle)
    val idle = sort == null || sort.key != sortKey
    button.span(className = if (idle) "fas ${sortIconClass(sort, sortKey)} lapis-sort-idle" else "fas ${sortIconClass(sort, sortKey)}") {
        setAttribute("aria-hidden", "true")
    }
    button.onClick {
        onSort(nextSortState(sort, sortKey, firstDirection, sortOptions.allowUnsorted))
    }
    if (focus.key() == sortKey) {
        // A re-render (sort click) destroys the button the keyboard user just pressed: hand the focus to
        // the new button of the same column once it is in the document -- exactly once.
        button.addAfterInsertHook {
            if (focus.key() == sortKey) {
                focus.consumed()
                button.focus()
            }
        }
    }
}

/** Which column header button should get the keyboard focus after the next render (see `focusSortKey`). */
private class FocusRequest(
    val key: () -> String?,
    val consumed: () -> Unit,
)

private fun <R> SimplePanel.renderCardList(
    columns: List<DataColumn<R>>,
    rows: List<R>,
    layout: CardLayout,
    actions: ((Container, R) -> Unit)?,
    label: String?,
) {
    val list = div { addCssClass("lapis-card-list") }
    list.setAttribute("role", "list")
    if (label != null) list.setAttribute("aria-label", label)
    rows.forEach { data ->
        val card = list.div { addCssClass("lapis-data-card") }
        card.setAttribute("role", "listitem")

        val title = card.div { addCssClass("lapis-data-card-title") }
        columns[layout.primaryIndex].cell(title, data)
        if (title.getChildren().isEmpty()) card.remove(title)

        val details = card.tag(TAG.DL)
        layout.detailIndices.forEach { index ->
            val column = columns[index]
            val term = details.tag(TAG.DT, content = column.title)
            val definition = details.tag(TAG.DD)
            column.cell(definition, data)
            if (definition.getChildren().isEmpty()) {
                details.remove(definition)
                details.remove(term)
            }
        }
        if (details.getChildren().isEmpty()) card.remove(details)

        if (actions != null) {
            val group = card.div { addCssClass("lapis-data-card-actions") }
            group.setAttribute("role", "group")
            group.setAttribute("aria-label", gettext("Aktionen"))
            actions(group, data)
            if (group.getChildren().isEmpty()) card.remove(group)
        }
    }
}
