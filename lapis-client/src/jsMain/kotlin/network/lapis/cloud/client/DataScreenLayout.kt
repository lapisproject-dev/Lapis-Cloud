package network.lapis.cloud.client

import io.kvision.core.Container
import io.kvision.core.Widget
import io.kvision.core.onEvent
import io.kvision.html.Button
import io.kvision.html.ButtonStyle
import io.kvision.html.Div
import io.kvision.html.Span
import io.kvision.html.TAG
import io.kvision.html.Tag
import io.kvision.html.button
import io.kvision.html.div
import io.kvision.html.span
import io.kvision.html.tag
import io.kvision.i18n.I18n
import io.kvision.i18n.gettext
import io.kvision.panel.HPanel
import io.kvision.panel.VPanel
import io.kvision.panel.hPanel
import io.kvision.panel.vPanel
import io.kvision.table.Cell
import io.kvision.table.HeaderCell
import io.kvision.table.ResponsiveType
import io.kvision.table.Row
import io.kvision.table.Scope
import io.kvision.table.Table
import io.kvision.table.TableType
import io.kvision.table.cell
import io.kvision.table.row
import io.kvision.table.table
import kotlinx.browser.window
import org.w3c.dom.HTMLElement

/**
 * Gemeinsames Layout-Vokabular fuer **alle Seiten**: die eine Seitenhuelle ([pageShell]) mit zwei Massen
 * (V1.9.189, Design-Team-Entscheidung 2026-10-22).
 *
 * ## Vorgeschichte
 *
 * Bis V1.9.188 hatte jeder Screen seine eigene, hart kodierte Breite auf dem Root-`vPanel`
 * (`maxWidth = 560..900.px` + `mx-auto w-100 px-3`); nur die Tabellen-Screens ([dataScreenRoot], 1440 px) waren breit.
 * Die Folge: Gremien, Sitzungen, Antraege, Events, Beitraege und Dokumente standen als schmale Spalte in einem breiten
 * Fenster, waehrend der Kontenplan den Platz nutzte -- die linke Kante und die Breite wechselten von Seite zu Seite.
 *
 * ## Die Entscheidung
 *
 * Die fruehere Fassung dieses Kommentars hielt die Governance-Screens bewusst schmal. **Diese Entscheidung ist mit V1.9.189
 * umgekehrt:** Es gibt EINE Huelle, zwei Varianten, beide ueber CSS (`theme.css`, `.lapis-page`), nicht ueber Inline-Stile:
 *
 * - [PageWidth.WIDE]: Tabellen-, Karten- und Uebersichtsseiten, bis 100rem (1600 px); darueber zentriert.
 * - [PageWidth.FORM]: reine Formularseiten, 60rem (960 px) Zeilenlaenge, links buendig in demselben 100rem-Rahmen -- die linke
 *   Kante ist auf jeder Seite gleich. Ein Formular auf einer breiten Seite sitzt in [formSection].
 *
 * Rand und Abstand (16/24/32 px je nach Viewport, 24 px oben) stehen im CSS. Ein Inline-`maxWidth` auf dem Root wuerde die
 * Regeln stillschweigend ueberstimmen; der Tripwire `PageShellSourceScanTest` lehnt ihn deshalb ab.
 *
 * ## Gegenstueck auf der Tabelle selbst: `ResponsiveType.RESPONSIVE`
 *
 * Eine breite Tabelle gehoert in Bootstraps horizontal scrollbaren Rahmen: gescrollt wird die Tabelle, nicht die Seite.
 */
enum class PageWidth { WIDE, FORM }

/** Documentation constant of the wide frame; the value lives in `theme.css` (`.lapis-page--wide`). */
internal const val PAGE_MAX_WIDTH_REM = 100

/** Documentation constant of the form measure; the value lives in `theme.css` (`.lapis-page--form`). */
internal const val FORM_MEASURE_REM = 60

/** CSS classes of the page shell (`theme.css`). */
internal const val PAGE_SHELL_CLASS = "lapis-page"
internal const val PAGE_SHELL_WIDE_CLASS = "lapis-page--wide"
internal const val PAGE_SHELL_FORM_CLASS = "lapis-page--form"
internal const val PAGE_SECTION_FORM_CLASS = "lapis-page-section--form"

/**
 * Only for the allow-listed pre-login/deep-link screens (own card width, see `PageShellSourceScanTest`):
 * single-purpose forms (login, password reset) are not part of the page shell.
 */
internal const val NARROW_FORM_MAX_WIDTH_PX = 480

/** The card width of the pre-login screens (login, password reset): narrower than [NARROW_FORM_MAX_WIDTH_PX] (V1.4.28 audit: a named constant instead of a literal in two screens). */
internal const val AUTH_CARD_MAX_WIDTH_PX = 380

/**
 * V1.9.134: the wide registration forms (member and FRIEND registration) -- a two-column field grid plus the agreement reading frame. NOT a
 * data-table width and not a replacement of [NARROW_FORM_MAX_WIDTH_PX] (login, password reset stay narrow) or [AUTH_CARD_MAX_WIDTH_PX].
 * Pre-login screens, allow-listed.
 */
internal const val WIDE_FORM_MAX_WIDTH_PX = 960

/** Below this viewport width a [dataTable] renders as a card list (`theme.css` and [CARD_LIST_MEDIA_QUERY] use the matching `767.98px`). */
internal const val CARD_LIST_BREAKPOINT_PX = 768

/** Default vertical rhythm between the blocks of a data screen (UI/UX guideline: 16 px, was 14). */
internal const val DATA_SCREEN_SPACING_PX = 16

/**
 * The root panel of every page: the one page shell. [width] picks the measure, margins/padding come from CSS
 * (`.lapis-page`). Never set `maxWidth`/`width`/`marginTop` inline on it -- inline styles beat the stylesheet.
 */
fun Container.pageShell(
    width: PageWidth,
    spacing: Int = DATA_SCREEN_SPACING_PX,
    init: VPanel.() -> Unit = {},
): VPanel =
    vPanel(spacing = spacing) {
        addCssClasses(
            "$PAGE_SHELL_CLASS " + if (width == PageWidth.WIDE) PAGE_SHELL_WIDE_CLASS else PAGE_SHELL_FORM_CLASS,
        )
        init()
    }

/** A form block inside a [PageWidth.WIDE] page: limited to the form measure, left-aligned. */
fun Container.formSection(init: VPanel.() -> Unit = {}): VPanel =
    vPanel(spacing = DATA_SCREEN_SPACING_PX) {
        addCssClass(PAGE_SECTION_FORM_CLASS)
        init()
    }

/** Root panel of a data-dense table screen: the wide page shell. */
fun Container.dataScreenRoot(
    spacing: Int = DATA_SCREEN_SPACING_PX,
    init: VPanel.() -> Unit = {},
): VPanel = pageShell(PageWidth.WIDE, spacing, init)

/**
 * A row of buttons/chips that wraps instead of scrolling sideways (`theme.css` `.lapis-button-row`).
 * A plain `div`, not an `hPanel`: KVision's own gap classes would fight the CSS gap.
 */
fun Container.buttonRow(): Div = div(className = "lapis-button-row")

/**
 * A row of labelled filter fields (labels above the fields), aligned at the bottom (`.lapis-filter-row`, which is also a `.lapis-toolbar`:
 * the field wrappers lose their bottom margin, so a button shares the bottom edge of the controls).
 *
 * V1.9.200: [hint] (for example `tr("Alle Filter sind optional.")`) stands ONCE, muted, above the row, so the labels carry no "(optional)"
 * suffix. A second row of the same filter block passes `null`. The default is no hint: the unchanged call `filterRow()` renders as before.
 */
fun Container.filterRow(hint: String? = null): Div {
    if (hint != null) div(hint) { addCssClasses("text-muted small mb-1") }
    return div(className = "lapis-filter-row lapis-toolbar")
}

/** Marks a label-less control (a switch) in a [filterRow] so it lines up with the labelled fields. */
fun Widget.asFilterToggle() {
    addCssClass("lapis-filter-toggle")
}

/**
 * Icon-Knopf fuer die Aktionsspalte einer Datentabelle.
 *
 * ## Warum Icon statt Text
 *
 * Mehrere Volltext-Knoepfe pro Zeile ("Details anzeigen", "Deaktivieren") stapeln sich in einer
 * schmalen Zelle untereinander und blaehen jede Zeile auf ~60 px auf. Bei 40 Konten ist das eine
 * halbe Bildschirmhoehe reiner Knopfrand. Nebeneinanderliegende Icon-Knoepfe halten die Zeile bei
 * einer Zeilenhoehe.
 *
 * ## Warum trotzdem nicht "Icon pur"
 *
 * Don Normans Einwand in der Sitzung -- Zielgruppe ist teils der Schatzmeister, der sich einmal im
 * Monat einloggt -- ist der Grund, warum [tooltip] **Pflichtparameter** ist und sowohl als
 * `title` (Hover-Tooltip) als auch als `aria-label` (Screenreader; ein Knopf ohne Textinhalt hat
 * sonst keinen zugaenglichen Namen) gesetzt wird. Ein Icon ohne jeden Kontext waere die
 * Verdichtung, die die Erkennbarkeit kaputt macht.
 *
 * `title` wird ueber KVisions eigene `Widget.title`-Property gesetzt, nicht per rohem
 * DOM-Schreibzugriff -- siehe die KDoc-Warnung in `MemberAdministrationScreen.kt` zum
 * `###KvI18nS###`-Marker-Leak, wenn uebersetzte Strings am KVision-Rendering vorbei gesetzt werden.
 *
 * `btn-sm` per [addCssClass] statt ueber ein KVision-`size`-Enum: eine einzelne, garantiert
 * vorhandene Bootstrap-Utility-Klasse (siehe `CssClasses.kt` zum Unterschied Einzelklasse vs.
 * Mehrfachklassen-String).
 */
fun Container.tableActionButton(
    icon: String,
    tooltip: String,
    style: ButtonStyle = ButtonStyle.OUTLINESECONDARY,
): Button {
    val actionButton = button("", icon = icon, style = style)
    actionButton.addCssClass("btn-sm")
    actionButton.tableActionTooltip(tooltip)
    return actionButton
}

/**
 * Setzt Tooltip **und** zugaenglichen Namen eines Icon-Knopfes in einem Schritt.
 *
 * Eigene Funktion (statt nur `title = ...`), weil mehrere Aufrufstellen den Tooltip nachtraeglich
 * ueberschreiben, sobald der Knopf deaktiviert wird ("DSGVO-geloescht", "Peer-Schutz ..."): dabei
 * muss `aria-label` zwingend mitwandern, sonst liest ein Screenreader weiter den alten Grund vor.
 */
fun Button.tableActionTooltip(tooltip: String) {
    title = tooltip
    // Welle V1.4.21: `aria-label` geht per `setAttribute` am KVision-Patch-Zyklus vorbei -- ein `tr(...)`-
    // Ergebnis trüge dort den `###KvI18nS###`-Marker in den DOM (Screenreader: "###KvI18nS###Details
    // anzeigen"). `title` oben ist eine KVision-Property und wird korrekt aufgelöst. Marker und
    // Übersetzung werden in `resolvedAttributeText` aufgelöst -- für bereits aufgelöste Strings
    // (`gettext`) ein No-op, gilt also unbedingt --
    // Aufrufstellen dürfen weiter `tr(...)` übergeben. Der Tripwire `ClientTrAttributeLeakTest` sieht
    // diesen indirekten Fluss (Aufrufstelle -> Helfer -> setAttribute) nicht.
    setAttribute("aria-label", resolvedAttributeText(tooltip))
}

/** Marker, den KVisions `tr()` um jeden Text legt; nur der eigene Patch-Zyklus löst ihn auf. */
internal const val KV_I18N_MARKER = "###KvI18nS###"

/**
 * Der Plural-Gegenstueck-Marker zu [KV_I18N_MARKER]: KVisions eigenes, DEFERRED `I18nManager.ntr(singularKey,
 * pluralKey, value)` kodiert alle drei Teile mit diesem Trenner (`"###KvI18nP###" + singularKey +
 * "###KvI18nP###" + pluralKey + "###KvI18nP###" + value`, siehe `io.kvision.i18n.Widget.trans`/`I18nManager.ntr`
 * im kompilierten Bundle) -- kein Platz fuer weitere Substitutionsargumente ausser dem Zaehler selbst. Diese
 * Codebase benutzt DIESES KVision-eigene `ntr()` selbst nirgends (siehe [I18nCatalogManager]-KDoc); seit
 * i18n-Restschuld Runde 5 gibt es aber drei echte Aufrufstellen (`SepaBatchesScreen.kt`) des app-eigenen,
 * SOFORT aufloesenden `ngettext(...)`-Top-Level-Wrappers in `I18nCatalogManager.kt` -- der erzeugt NIEMALS
 * diesen Marker, sondern liefert direkt aufgeloesten Text zurueck. KVisions eigener `Widget.trans`-Render-Pfad
 * loest den Marker trotzdem bedingungslos auf jedem Widget-Content auf, unabhaengig davon, ob diese App ihn je
 * selbst erzeugt -- ein Angreifer kann ihn als reinen ASCII-Text in ein beliebiges DTO-Feld tippen.
 * [sanitizeUntrustedI18nText] muss ihn deshalb genauso entfernen wie [KV_I18N_MARKER] (Security-Audit W6b,
 * Runde 7).
 */
internal const val KV_I18N_MARKER_PLURAL = "###KvI18nP###"

/**
 * Für jeden Text, der per rohem `setAttribute(...)` in den DOM geht: löst den `tr()`-Marker UND die
 * Übersetzung auf (`I18n.trans`). Nur den Marker zu entfernen (`removePrefix`) hinterließ den
 * UNübersetzten deutschen Schlüssel -- der sichtbare Spaltenkopf war übersetzt, Tooltip/`aria-label`
 * des Sortierknopfs und der Icon-Knöpfe blieben deutsch (Audit V1.4.25 M2). Für bereits aufgelöste
 * Strings (`gettext`) ist das ein No-op. Gleiche Idee wie `ConferenceScreen.resolvedA11yText`, aber
 * mit Übersetzung.
 */
internal fun resolvedAttributeText(text: String): String = I18n.trans(text).removePrefix(KV_I18N_MARKER)

/**
 * Segmented Control (Bootstrap `btn-group btn-group-sm`, `role="group"`, je Knopf `aria-pressed`) für
 * eine kleine, gegenseitig ausschließende Auswahl -- Welle V1.4.21 (Offene Posten: Alle / Kreditoren /
 * Debitoren). [options] trägt bereits übersetzte Labels (sichtbarer Knopftext ist zugleich der
 * zugängliche Name); [ariaLabel] benennt die Gruppe und läuft über [resolvedAttributeText], darf
 * also `tr(...)` oder `gettext(...)` sein.
 */
fun <T> Container.segmentedControl(
    options: List<Pair<T, String>>,
    selected: T,
    ariaLabel: String,
    onSelect: (T) -> Unit,
): HPanel {
    val group =
        hPanel(spacing = 0) {
            addCssClasses("btn-group btn-group-sm")
            setAttribute("role", "group")
            setAttribute("aria-label", resolvedAttributeText(ariaLabel))
        }
    var current = selected
    val buttons = mutableListOf<Pair<T, Button>>()

    fun paint() {
        buttons.forEach { (value, segmentButton) ->
            val active = value == current
            segmentButton.style = if (active) ButtonStyle.PRIMARY else ButtonStyle.OUTLINEPRIMARY
            segmentButton.setAttribute("aria-pressed", active.toString())
        }
    }
    options.forEach { (value, label) ->
        val segmentButton = group.button(label, style = ButtonStyle.OUTLINEPRIMARY)
        buttons.add(value to segmentButton)
        segmentButton.onClick {
            if (value != current) {
                current = value
                paint()
                onSelect(value)
            }
        }
    }
    paint()
    return group
}

/** One segment of a [segmentedRadioGroup]; [label] and [disabledHint] are already translated (`tr(...)`/`gettext(...)`, never server data). */
data class SegmentOption<T>(
    val value: T,
    val label: String,
    val enabled: Boolean = true,
    val disabledHint: String? = null,
)

/**
 * Segmented radio group (V1.9.191): the single choice of a form that SWITCHES the fields below it (cost kind of an expense line).
 * Counterpart of [segmentedControl], which is a toggle for filters (`aria-pressed`); this one follows the WAI-ARIA radio pattern:
 *
 * - `role="radiogroup"` on the group, `role="radio"` + `aria-checked` on each segment, roving tabindex (only the chosen one is in the tab order).
 * - Arrow keys move to the next/previous ENABLED segment (with wrap), Home/End to the first/last; the choice follows the focus. Space and
 *   Enter use the native `click` of the `<button>`, so a choice is never reported twice.
 * - A disabled segment keeps `aria-disabled` instead of the native `disabled` (it must keep its hint tooltip), is skipped by the keyboard
 *   and ignores clicks.
 * - [onSelect] is called only when the choice really changes. [ariaLabel] runs through [resolvedAttributeText] (marker never in the DOM).
 */
fun <T> Container.segmentedRadioGroup(
    options: List<SegmentOption<T>>,
    selected: T,
    ariaLabel: String,
    onSelect: (T) -> Unit,
): HPanel {
    val group =
        hPanel(spacing = 0) {
            addCssClasses("btn-group btn-group-sm")
            setAttribute("role", "radiogroup")
            setAttribute("aria-label", resolvedAttributeText(ariaLabel))
        }
    var current = selected
    val segments = mutableListOf<Pair<SegmentOption<T>, Button>>()

    fun paint() {
        // V1.9.400: with nothing chosen yet (no preselection) the first enabled option stays reachable by Tab (WAI-ARIA radio group).
        val entry = segments.firstOrNull { it.first.value == current } ?: segments.firstOrNull { it.first.enabled }
        segments.forEach { (option, segmentButton) ->
            val active = option.value == current
            segmentButton.style = if (active) ButtonStyle.PRIMARY else ButtonStyle.OUTLINEPRIMARY
            segmentButton.setAttribute("aria-checked", active.toString())
            segmentButton.setAttribute("tabindex", if (option === entry?.first) "0" else "-1")
        }
    }

    fun choose(option: SegmentOption<T>) {
        if (!option.enabled || option.value == current) return
        current = option.value
        paint()
        onSelect(option.value)
    }

    fun moveFocus(
        from: Int,
        step: Int,
    ) {
        val enabledIndexes = segments.indices.filter { segments[it].first.enabled }
        if (enabledIndexes.isEmpty()) return
        val target =
            when (step) {
                Int.MIN_VALUE -> enabledIndexes.first()
                Int.MAX_VALUE -> enabledIndexes.last()
                else -> {
                    var index = from
                    do {
                        index = (index + step + segments.size) % segments.size
                    } while (!segments[index].first.enabled)
                    index
                }
            }
        val (option, segmentButton) = segments[target]
        choose(option)
        segmentButton.focus()
    }
    options.forEachIndexed { index, option ->
        val segmentButton = group.button(option.label, style = ButtonStyle.OUTLINEPRIMARY)
        segmentButton.setAttribute("type", "button")
        segmentButton.setAttribute("role", "radio")
        if (!option.enabled) {
            segmentButton.setAttribute("aria-disabled", "true")
            segmentButton.addCssClass("disabled")
            option.disabledHint?.let { hint ->
                segmentButton.title = hint
                segmentButton.setAttribute("aria-label", "${resolvedAttributeText(option.label)}: ${resolvedAttributeText(hint)}")
            }
        }
        segments.add(option to segmentButton)
        segmentButton.onClick { choose(option) }
        segmentButton.onEvent {
            keydown = { event ->
                val step =
                    when (event.key) {
                        "ArrowRight", "ArrowDown" -> 1
                        "ArrowLeft", "ArrowUp" -> -1
                        "Home" -> Int.MIN_VALUE
                        "End" -> Int.MAX_VALUE
                        else -> 0
                    }
                if (step != 0) {
                    event.preventDefault()
                    moveFocus(index, step)
                }
            }
        }
    }
    paint()
    return group
}

/**
 * Puts the keyboard focus on the chosen segment of a [segmentedRadioGroup] once the group is in the DOM (a short timer: the widget tree
 * renders on the next patch, and no insert hook is registered late -- see `KvisionLifecycle.kt`).
 */
fun HPanel.focusSelectedSegment() {
    window.setTimeout(
        { (getElement()?.querySelector("[role=radio][aria-checked=true]") as? HTMLElement)?.focus() },
        FOCUS_AFTER_PATCH_DELAY_MS,
    )
}

/** Delay of a focus move that has to wait for the next render patch (same order of magnitude as `FOCUS_AFTER_PATCH_MS` elsewhere). */
internal const val FOCUS_AFTER_PATCH_DELAY_MS = 60

/**
 * Container fuer mehrere [tableActionButton]s in derselben Tabellenzelle.
 *
 * `flex-nowrap` ist der eigentliche Punkt: mit dem vorherigen `flex-wrap` sind zwei Knoepfe in
 * einer schmalen Aktionsspalte untereinander gerutscht -- genau der Zeilen-Stapel, den diese Welle
 * beseitigt. Mit Icon-Knoepfen (~34 px) passen auch vier Aktionen nebeneinander.
 */
fun Container.tableActionGroup(): HPanel =
    hPanel(spacing = 4) {
        addCssClasses("flex-nowrap align-items-center $TABLE_ACTIONS_CLASS")
    }

/** CSS classes of the responsive-table rule R62 (`theme.css`, block "R62 / V1.9.211"). */
internal const val TABLE_CARDS_CLASS = "lapis-table-cards"
internal const val STICKY_FIRST_COLUMN_CLASS = "lapis-table-sticky-first"
internal const val TABLE_ACTIONS_CLASS = "lapis-table-actions"

/** V1.9.212 -- the `td` that holds a row's actions: never wraps, shrinks to its content. */
internal const val TABLE_ACTIONS_CELL_CLASS = "lapis-table-actions-cell"

/**
 * One column header of a [standardTable]; [numeric] right-aligns it like its `td`s ([numCell]).
 * [mobileHidden] hides the column in the card layout of a [masterTable] (below 768 px); allowed for at most one
 * column, never the first (name) column, only when the value is on the detail page ([requireValidMobileHidden]).
 */
class TableHeader(
    val title: String,
    val numeric: Boolean = false,
    val mobileHidden: Boolean = false,
)

/** Guards the [TableHeader.mobileHidden] limits of R62: at most one hidden column and never the name column. */
internal fun requireValidMobileHidden(headers: List<TableHeader>) {
    check(headers.count { it.mobileHidden } <= 1) { "At most one column may be mobileHidden (R62)" }
    check(headers.firstOrNull()?.mobileHidden != true) { "The name column must not be mobileHidden (R62)" }
}

/**
 * The one table of the guideline: striped + hover + small rows, wrapped in Bootstrap's horizontally
 * scrolling frame (`ResponsiveType.RESPONSIVE`) so a wide table scrolls itself, never the page. Every
 * `table(...)` call in the client goes through this helper or [dataTable] (the `ClientUiGuidelineTripwireTest`
 * rules R14/R15 enforce it for migrated files).
 *
 * Headers are always built as [HeaderCell] widgets (never `headerNames`): mixing both is unsafe because
 * the `headerNames` setter empties the header row, and [dataTable] needs widget headers for its sort
 * buttons. [headers] may be empty when the caller adds its own header cells.
 */
fun Container.standardTable(
    headers: List<TableHeader>,
    stickyFirstColumn: Boolean = false,
): Table {
    val standard =
        table(
            types = setOf(TableType.STRIPED, TableType.HOVER, TableType.SMALL),
            responsiveType = ResponsiveType.RESPONSIVE,
        )
    if (stickyFirstColumn) standard.addCssClass(STICKY_FIRST_COLUMN_CLASS)
    headers.forEach { header -> standard.addHeaderCell(plainHeaderCell(header)) }
    return standard
}

internal fun plainHeaderCell(header: TableHeader): HeaderCell =
    HeaderCell(content = header.title, scope = Scope.COL) {
        if (header.numeric) addCssClass(NUMERIC_CELL_CLASS)
    }

/** CSS class of right-aligned tabular-figure cells (`theme.css` `.lapis-num`). */
internal const val NUMERIC_CELL_CLASS = "lapis-num"

/**
 * Resolves the text of a table cell to the string that becomes widget content -- the ONE trust decision of every
 * table cell (V1.9.17). Same contract as [textColumn] and [trFormat] arguments: a plain [String] is ALWAYS
 * foreign data and run through [sanitizeUntrustedI18nText] (never decided by its content), a [TrArg] (the direct
 * result of [trusted] around this app's own `tr(...)`/token helpers) is used as-is, `null` is empty.
 *
 * Why this exists: KVision's `Cell`, `HeaderCell` and `Row` are `Tag`s, and `Tag.render` runs every content string
 * through `Widget.translate` -> `I18n.trans`, which resolves a leading `###KvI18nS###` (gettext) and a
 * `###KvI18nP###a###KvI18nP###b###KvI18nP###n` payload (ngettext) on its own. A raw cell value (a voucher number,
 * a dunning-level name) that starts with such a marker is therefore replaced by an arbitrary catalog text: text
 * spoofing (a forged status or amount), not script execution -- HTML is only interpreted for `rich = true`.
 */
internal fun resolveCellText(raw: Any?): String? =
    when (raw) {
        null -> null
        is TrArg -> raw.raw
        is String -> sanitizeUntrustedI18nText(raw)
        else -> error("a table cell text must be a String or a TrArg (trusted(tr(...))), was $raw")
    }

/**
 * The only allowed way to write text into a table cell (Tripwire T-R1: a `cell(<text>)` outside this file fails
 * the build). [value]: a `String` is sanitized, a [TrArg] is trusted -- see [resolveCellText]. Build richer
 * content in [init] (badges, buttons) with `cell { ... }` or pass a blank value and fill the cell there.
 */
internal fun Row.textCell(
    value: Any?,
    init: (Cell.() -> Unit)? = null,
): Cell =
    cell(content = resolveCellText(value)) {
        init?.invoke(this)
    }

/**
 * A numeric table cell: right-aligned, tabular figures. [value] as plain text (see [textCell] for the trust
 * rule -- a `String` is sanitized, a [TrArg] is trusted), or build the content in [init] (e.g. `moneySpan(amount)`).
 * There is deliberately no `String?`-typed overload any more: the signature changed in V1.9.17 so the compiler
 * finds every caller.
 */
fun Row.numCell(
    value: Any? = null,
    init: (Cell.() -> Unit)? = null,
): Cell =
    cell(content = resolveCellText(value)) {
        addCssClass(NUMERIC_CELL_CLASS)
        init?.invoke(this)
    }

/**
 * The text of a [DataColumn] cell lambda or a card (`cell = { container, row -> container.cellText(row.name) }`):
 * a [Span] whose content is [value] resolved by [resolveCellText]. [cssClasses] (e.g. `text-muted small`) is the
 * de-emphasis of the value. Free `span(x)`/`div(x)` inside a column lambda is rejected by tripwire T-R5.
 */
internal fun Container.cellText(
    value: Any?,
    cssClasses: String? = null,
): Span = span(resolveCellText(value).orEmpty()) { cssClasses?.let { addCssClasses(it) } }

// ============================================================================================
// Report grammar (Welle V1.4.27, W3 "Pseudo-Tabellen ablösen")
// ============================================================================================

/** CSS classes of the report grammar (`theme.css`, "Berichtsgrammatik"). */
internal const val REPORT_TABLE_CLASS = "lapis-report-table"
internal const val SECTION_ROW_CLASS = "lapis-section-row"
internal const val SUBSECTION_ROW_CLASS = "lapis-section-row-sub"
internal const val TOTAL_ROW_CLASS = "lapis-total-row"
internal const val TOTAL_ROW_STRONG_CLASS = "lapis-total-row-strong"
internal const val BALANCE_ROW_CLASS = "lapis-balance-row"
internal const val NOTE_ROW_CLASS = "lapis-note-row"
internal const val REPORT_CAPTION_HIDDEN_CLASS = "lapis-report-caption-hidden"

/**
 * A **document** table -- the second of the guideline's two table grammars (the first is [dataTable]).
 * Criterion: a row is only right in the context of its neighbours (running balance, number sequence, a
 * total underneath). So: a real `<table>` in the responsive frame ([standardTable]) with a visible
 * `<caption>` -- and NEVER sort buttons, NEVER the card list. A card list renders only `rows`, so a total or
 * balance row would silently vanish on a phone; a report scrolls sideways below 768 px instead (deliberate,
 * see `ui-ux-guideline.adoc`).
 *
 * Goes through [standardTable] (no `table(` literal of its own: `ClientUiGuidelineTripwireTest` counts the
 * calls). Bootstrap's reboot sets `caption-side: bottom`; its own utility `caption-top` puts the title where a
 * heading belongs, without new CSS.
 */
fun Container.reportTable(
    caption: String,
    headers: List<TableHeader>,
    captionVisible: Boolean = true,
    stickyFirstColumn: Boolean = false,
): Table {
    val report = standardTable(headers, stickyFirstColumn)
    report.caption = caption
    report.addCssClasses("$REPORT_TABLE_CLASS caption-top")
    // Audit V1.4.27 (MINOR-2): a caption that only repeats the heading or the header row right above the table is
    // visual noise, but it is still the table's ACCESSIBLE NAME -- so it is hidden visually, not removed
    // (`captionVisible = false`, the `theme.css` rule `.lapis-report-caption-hidden` = Bootstrap's `visually-hidden`
    // recipe for the `<caption>`; KVision's `Table` has no API for classes on the caption itself).
    if (!captionVisible) report.addCssClass(REPORT_CAPTION_HIDDEN_CLASS)
    return report
}

/** Paints [rows] -- the one place where the report grammar turns [ReportRow]s into table rows. */
fun Table.reportRows(
    rows: List<ReportRow>,
    headers: List<TableHeader>,
) {
    rows.forEach { data -> reportRow(data, headers) }
}

/**
 * One [ReportRow]. [extra] runs for figure rows ([ReportRowKind.DATA]/[ReportRowKind.BALANCE]/[ReportRowKind.TOTAL])
 * after the cells and is where a screen adds its own action cell (the detail toggle of a sphere row).
 */
fun Table.reportRow(
    data: ReportRow,
    headers: List<TableHeader>,
    extra: (Row.() -> Unit)? = null,
): Row =
    when (data.kind) {
        ReportRowKind.SECTION -> sectionRow(data.cells.first().text, headers.size)
        ReportRowKind.SUBSECTION -> sectionRow(data.cells.first().text, headers.size, sub = true)
        ReportRowKind.NOTE -> noteRow(data.cells.first().text, headers.size)
        ReportRowKind.DATA, ReportRowKind.BALANCE, ReportRowKind.TOTAL ->
            row(className = reportRowClass(data)) {
                // D4: the label of a sum/balance row is the row HEADER of that row (`<th scope="row">`), so assistive
                // technology can read "Summe Einnahmen, Betrag, 1513 EUR"; the first text cell is the label (the
                // opening/closing balance of a ledger has blank cells in front of it).
                val labelIndex =
                    if (data.kind == ReportRowKind.TOTAL || data.kind == ReportRowKind.BALANCE || data.rowHeader) {
                        data.cells.indexOfFirst { it is ReportCell.Text }
                    } else {
                        -1
                    }
                data.cells.forEachIndexed { index, reportCell ->
                    if (index == labelIndex) {
                        paintRowHeaderCell(reportCell as ReportCell.Text)
                    } else {
                        paintReportCell(
                            reportCell,
                            numericColumn =
                                headers.getOrNull(index)?.numeric == true,
                        )
                    }
                }
                extra?.invoke(this)
            }
    }

private fun reportRowClass(data: ReportRow): String? =
    when (data.kind) {
        ReportRowKind.TOTAL -> if (data.strong) "$TOTAL_ROW_CLASS $TOTAL_ROW_STRONG_CLASS" else TOTAL_ROW_CLASS
        ReportRowKind.BALANCE -> BALANCE_ROW_CLASS
        else -> null
    }

private fun Row.paintRowHeaderCell(label: ReportCell.Text) {
    val header =
        HeaderCell(scope = Scope.ROW) {
            span(label.text) {
                if (label.muted) addCssClass("text-muted")
                if (label.italic) addCssClass("fst-italic")
            }
        }
    add(header)
}

private fun Row.paintReportCell(
    reportCell: ReportCell,
    numericColumn: Boolean,
) {
    val numeric = numericColumn || reportCell is ReportCell.Money || reportCell is ReportCell.Ltr
    cell {
        if (numeric) addCssClass(NUMERIC_CELL_CLASS)
        when (reportCell) {
            ReportCell.Blank -> Unit
            is ReportCell.Text ->
                span(reportCell.text) {
                    if (reportCell.muted) addCssClass("text-muted")
                    if (reportCell.italic) addCssClass("fst-italic")
                }
            is ReportCell.Money -> {
                val amount = moneySpan(reportCell.amount, warnIfNegative = reportCell.warnIfNegative)
                if (reportCell.emphasize) amount.addCssClasses("text-danger fw-bold")
            }
            is ReportCell.Ltr -> ltrSpan(reportCell.amount, warnIfNegative = reportCell.warnIfNegative)
            is ReportCell.Badge -> paintBadge(reportCell)
            is ReportCell.Badges -> {
                val group = tableActionGroup()
                reportCell.items.forEach { badge -> group.paintBadge(badge) }
            }
        }
    }
}

private fun Container.paintBadge(badge: ReportCell.Badge) {
    if (badge.filled) statusBadge(badge.text, badge.color) else typeBadge(badge.text, badge.color)
}

/**
 * A section heading inside the body of a report: `<th colspan="N">` and NO `scope`. A report has ONE `<tbody>`, so a
 * `scope="rowgroup"` would let "Aktiva" claim the "Passiva" rows below it as well (Audit V1.4.27 D3: the scope of a
 * `rowgroup` header reaches to the end of its `<tbody>`); a plain spanning header row names the block visually
 * and asserts nothing it cannot keep. (One `<tbody>` per section would make `rowgroup` right -- KVision's `Table`
 * has no per-section body, so this stays a heading row.) [sub] adds the indent class of a sub-section (both
 * classes: the base styling stays).
 */
fun Table.sectionRow(
    label: String,
    columnCount: Int,
    sub: Boolean = false,
): Row =
    row(className = if (sub) "$SECTION_ROW_CLASS $SUBSECTION_ROW_CLASS" else SECTION_ROW_CLASS) {
        val heading = HeaderCell(content = label)
        heading.setAttribute("colspan", columnCount.toString())
        add(heading)
    }

/** A note between figure rows (a `div` between `tr`s is invalid markup and would be moved out by the browser). */
fun Table.noteRow(
    text: String,
    columnCount: Int,
): Row =
    row(className = NOTE_ROW_CLASS) {
        cell(content = text) { setAttribute("colspan", columnCount.toString()) }
    }

/**
 * An expandable detail row: `<tr id="[rowId]"><td colspan="N">`, initially collapsed. [content] fills the cell
 * (nested tables are fine). [rowId] must be stable and unique on the screen (`lapis-detail-<dtoId>`), otherwise
 * `aria-controls` of the toggle points at a foreign or vanished row. Pair it with [expandToggleButton] and
 * flip it with [setExpanded].
 *
 * Collapsed = Bootstrap's `d-none`, NOT KVision's `hide()`: a hidden KVision widget is removed from the DOM,
 * and `aria-controls` must name an element that exists.
 */
fun Table.detailRow(
    rowId: String,
    columnCount: Int,
    content: (Container) -> Unit,
): Row =
    row {
        id = rowId
        val detailCell = cell { setAttribute("colspan", columnCount.toString()) }
        content(detailCell)
        setExpanded(false)
    }

/** Shows/collapses a [detailRow] (`d-none`, the row stays in the document -- see [detailRow]). */
fun Row.setExpanded(expanded: Boolean) {
    if (expanded) removeCssClass("d-none") else addCssClass("d-none")
}

/**
 * The toggle of a [detailRow]: an icon button whose name says WHICH object it opens (`Details %1 ein-/ausblenden`,
 * [objectLabel] is an already resolved label), `aria-expanded` follows the state, `aria-controls` names the row.
 *
 * **Known limit (Audit V1.4.27 D7, deliberately not fixed):** the `title` and the `aria-label` are resolved ONCE, in
 * the language of the moment the toggle is built. `aria-label` goes through `setAttribute` and so around KVision's
 * patch cycle (see [tableActionTooltip]) -- a language switch re-renders `tr(...)` markers but cannot reach an
 * attribute that was set from an already resolved string; the tooltip and the accessible name of an OPEN report
 * therefore stay in the old language until the report is reloaded (the visible cell texts, captions and headers
 * do follow). The same holds for the `aria-label` of every [tableActionButton] on every screen (its `title` follows
 * only where the caller passed a `tr(...)` string).
 */
fun Container.expandToggleButton(
    objectLabel: String,
    detailRowId: String,
    onToggle: (Boolean) -> Unit,
): Button {
    val toggle = tableActionButton("fas fa-chevron-down", gettext("Details %1 ein-/ausblenden", objectLabel))
    toggle.setAttribute("aria-expanded", "false")
    toggle.setAttribute("aria-controls", detailRowId)
    var expanded = false
    toggle.onClick {
        expanded = !expanded
        toggle.setAttribute("aria-expanded", expanded.toString())
        toggle.icon = if (expanded) "fas fa-chevron-up" else "fas fa-chevron-down"
        onToggle(expanded)
    }
    return toggle
}

/**
 * Wrapper for a [segmentedControl] with more than three options: below 768 px the group scrolls sideways
 * instead of wrapping into a ragged block (`theme.css`).
 */
fun Container.segmentedScroll(init: Div.() -> Unit): Div =
    div(className = "lapis-segmented-scroll") {
        init()
    }

/** Label/value list (`<dl>`, CSS grid) -- replaces `width = 220.px` label cells. Fill it with [detailEntry]. */
fun Container.detailList(): Tag = tag(TAG.DL, className = "lapis-detail-list")

/** One `<dt>`/`<dd>` pair of a [detailList]; [value] builds the content of the `<dd>`. */
fun Tag.detailEntry(
    label: String,
    value: Container.() -> Unit,
) {
    tag(TAG.DT, content = label)
    tag(TAG.DD) { value() }
}
