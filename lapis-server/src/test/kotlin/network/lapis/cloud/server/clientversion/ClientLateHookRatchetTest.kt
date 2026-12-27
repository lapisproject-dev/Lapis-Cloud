package network.lapis.cloud.server.clientversion

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import java.io.File

/**
 * A RATCHET (not a proof) for the KVision "late hook" trap, found in V1.4.25 on `dataTable` and audited across
 * the whole client afterwards.
 *
 * `Widget.addAfterInsertHook`/`addAfterDestroyHook` give the widget a distinct snabbdom key on the FIRST hook.
 * Registered after the widget was rendered into a mounted tree, the key changes between two renders: the next
 * patch replaces the element, runs the destroy hook on a widget that is still alive, and fires the insert hook
 * only for the replacement -- or never, if nothing patches again. The safe shapes are: hooks registered before
 * the widget is added (`addWithLifecycle`, `network.lapis.cloud.client.KvisionLifecycle`), before its first
 * render (`getElement() ?: addAfterInsertHook { }`), or on a widget that has no element yet (built in a
 * hidden or detached tree).
 *
 * A static scan cannot tell which of these a call site is in. What it CAN do is make every new direct hook
 * call a conscious decision: the table below lists how many direct calls each client file has and WHY they
 * are fine, and a new one breaks this test until someone has looked at it (and, ideally, used
 * `addWithLifecycle` instead, which needs no entry). The behavioural evidence lives in the Karma tests of
 * `lapis-client` (`KvisionHookOrderDomTest`, `LateHookAuditDomTest`, `ConferenceScreenRootLifecycleDomTest`,
 * `PriceOracleChartLifecycleDomTest`, `ConferenceNotesFocusDomTest`, `ConferenceBackgroundSectionDomTest`, `DataTableModeSwitchDomTest`).
 *
 * If you REMOVE a direct call, lower the count. Gradle runs server tests with `lapis-server` as the working
 * directory.
 */
private val CLIENT_SOURCES =
    File("../lapis-client/src/jsMain/kotlin")
        .let { if (it.exists()) it else File("lapis-client/src/jsMain/kotlin") }

/** A direct hook call: not a `return@addAfterInsertHook` label, followed by `(` or a trailing lambda. */
private val DIRECT_HOOK_CALL = Regex("""(?<![@\w])addAfter(?:Insert|Destroy)Hook\b\s*[({]""")

private fun isCommentLine(line: String): Boolean = line.trimStart().let { it.startsWith("//") || it.startsWith("*") || it.startsWith("/*") }

/** file name -> (allowed number of direct hook calls, why each is fine). */
private val AUDITED_DIRECT_HOOK_CALLS: Map<String, Pair<Int, String>> =
    mapOf(
        "KvisionLifecycle.kt" to (2 to "the helper itself: registers, then adds"),
        "FormGrammar.kt" to
            (
                1 to
                    "LapisField.focusWhenInserted (V1.9.231): registers the focus hook on the field's input BEFORE the form is " +
                    "rendered; the conversation reply form is rebuilt by every reload and must hand the focus to its new, empty field " +
                    "(DirectMessagePartnerListDomTest pins the reply flow)"
            ),
        "MasterDetail.kt" to
            (
                3 to
                    "recordLink registers the focus hand-back hook on the link BEFORE it is added to its cell (V1.9.192, " +
                    "MasterDetailDomTest pins it): the list gives the focus back to the record that was opened; masterTable " +
                    "(V1.9.211) registers its label-observer insert/destroy hooks on the still detached table before the caller " +
                    "adds rows (MasterTableCardsDomTest pins the labels, the re-render and the stop)"
            ),
        "PartyReportReviewerAccess.kt" to
            (
                1 to
                    "the invitation dialog (V1.9.310): the hook is registered on the still detached Modal before show(); it only adds a " +
                    "hidden.bs.modal listener so that closing by X or Escape also removes the link from the page " +
                    "(PartyReportReviewerDomTest pins the close by button)"
            ),
        "ActionButton.kt" to
            (
                1 to
                    "newActionButton returns a DETACHED button: the hook is registered before any add(); it only marks the " +
                    "decorative icon aria-hidden (ActionButtonDomTest pins it, also across a later patch of the root)"
            ),
        "DataTable.kt" to
            (
                3 to
                    "host hooks registered before add(host); the sort button's hook runs inside singleRender, " +
                    "the button has no element yet"
            ),
        "PriceOracleScreen.kt" to
            (
                2 to
                    "screen-root destroy hook and canvas host insert hook are registered late, but load() patches synchronously " +
                    "right after, before any chart exists (PriceOracleChartLifecycleDomTest)"
            ),
        "ConferenceBackgroundSection.kt" to
            (
                3 to
                    "RawAttributes hook, the nine built-in tiles' keyboard hook (group hidden while built, no element yet), " +
                    "and (V1.9.4) the same keyboard hook for an own uploaded tile in buildCustomTile -- safe under the " +
                    "established/documented call order (setCustomImages BEFORE the group's first open(), see " +
                    "ConferenceScreen.kt's own call site right after the controller is built); calling it while the " +
                    "group is ALREADY visible (upload/delete always happen with the panel open) renders the new tile " +
                    "immediately too, verified by a DOM probe (ConferenceBackgroundSectionDomTest) -- no gap"
            ),
        "ConferenceTimerDialog.kt" to
            (
                1 to
                    "(V1.9.133) registered on a Modal created in the same call, before show() gives it an element; it only reports " +
                    "the close (hidden.bs.modal) and hands the focus back to the control that opened the dialog " +
                    "(ConferenceTimerDialogDomTest: Escape returns the focus)"
            ),
        "ConferenceRecordingsPanel.kt" to
            (1 to "raw <video> in a late insert hook; more widgets follow in the same card, exactly one video results"),
        "ConferenceWhiteboardController.kt" to
            (5 to "built in the hidden whiteboard panel: no element exists when the hooks are registered"),
        "ReasonFormDialog.kt" to
            (
                1 to
                    "(V1.9.404) initial focus: registered on a Modal created in the same call, before it has an element; " +
                    "it only focuses a field or the cancel button (no key, no re-render involved)"
            ),
        "ConfirmDialog.kt" to
            (
                1 to
                    "(V1.9.26) `focusCancel`: registered on a Modal created in the same call, before it has an element; " +
                    "it only focuses the cancel button (no key, no re-render involved)"
            ),
        "ConferenceScreen.kt" to
            (
                9 to
                    "V1.9.274: startStreamDialog -- an addAfterDestroyHook on a Modal created in the same call, " +
                    "registered before it has an element; it only empties the typed stream-key fields (no render, no key, " +
                    "no re-render involved); covered by StreamBroadcastKeyDomTest. Older entries: " +
                    "role=alert banners (hidden first; the live call path cannot be mounted in a test, so they were not converted), " +
                    "roster/chat badges (raw child, next add patches), the tile-area containers " +
                    "(V1.9.115: the separate stage hook is gone, " +
                    "first fire is the replacement, before any tile exists), setStaticA11yLabel/" +
                    "setDynamicA11yTitle (getElement() ?: hook idiom); V1.9.66: the chatRow Enter hook is gone (shared chat composer " +
                    "wires KVision events); V1.9.72: endRoomConfirmDialog -- registered on a Modal created in the same call, before it " +
                    "has an element, it only focuses 'Abbrechen' and reports the close (hidden.bs.modal); covered by EndRoomConfirmDialogDomTest"
            ),
        "MemberMapScreen.kt" to
            (
                3 to
                    "root's own destroy hook is registered as the very FIRST statement after `dataScreenRoot()`, before any " +
                    "child is added -- no element/key exists on root yet; the PLZ button's focus-restore hook and the map " +
                    "canvas host's insert hook are both registered on a widget that was JUST created (`tag(TAG.BUTTON, ...)` / " +
                    "`div(className = ...)`), before that widget has any element of its own, exactly the `canvasHost` shape " +
                    "already audited for PriceOracleScreen.kt"
            ),
        "PulpitRecordingSettings.kt" to
            (
                1 to
                    "V1.9.143: the operator-notice dialog; the hook only moves the focus to \"Abbrechen\" once Bootstrap has shown the " +
                    "modal (the same two-moment idiom as confirmDialog); no attribute is written"
            ),
        "EventCaptureSettings.kt" to
            (
                1 to
                    "V1.9.156: the operator-notice dialog of the recording in event rooms; the hook only moves the focus to " +
                    "\"Abbrechen\" once Bootstrap has shown the modal (the same two-moment idiom as confirmDialog and the " +
                    "pulpit recording); no attribute is written"
            ),
        "MemberFinderSettings.kt" to
            (
                1 to
                    "V1.9.145: the operator-notice dialog of the member finder; the hook only moves the focus to \"Abbrechen\" once " +
                    "Bootstrap has shown the modal (the same two-moment idiom as confirmDialog and the pulpit recording); no attribute is written"
            ),
        "MemberFinderScreen.kt" to
            (
                1 to
                    "V1.9.145: the message dialog of a connection; registered on a Modal created in the same call, before it has an " +
                    "element, " +
                    "it only moves the focus into the text field once Bootstrap has shown the modal; no attribute is written"
            ),
        "EncounterPulpitRecordingConsentDialog.kt" to
            (
                1 to
                    "V1.9.143: the pulpit's consent dialog; the hook moves the focus to \"Nicht aufzeichnen\" and listens for " +
                    "hidden.bs.modal, so every other way to close the dialog (Escape, close button) counts as a \"no\"; no attribute is written"
            ),
    )

/**
 * A raw DOM `setAttribute` goes around KVision's patch cycle: the attribute is lost when the root is rebuilt (language switch) and,
 * for text, carries the `###KvI18nS###` marker. KVision's `Widget.setAttribute(name, value)` (survives a re-render) or a property is
 * the way.
 *
 * Two detectors (audit V1.4.31 -- the first alone only saw ONE spelling of the trap and the "hard zero" claim was wrong):
 *  1. [RAW_SET_ATTRIBUTE], the direct chain `getElement()?.setAttribute(`: a hard zero, nothing is audited.
 *  2. The WINDOWED scan: a `setAttribute(` within [RAW_DOM_WINDOW] lines after a raw element source (`getElement()` or `vnode.elm`) --
 *     the spellings `?.let { el -> el.setAttribute }`, `?.apply { setAttribute }`, `vnode.elm ... setAttribute`, `!!.`, a stored
 *     element variable. It cannot tell a raw DOM element from a `Widget` (both call `setAttribute`), so what it finds is a LEDGER
 *     ([AUDITED_RAW_DOM_SET_ATTRIBUTE], file -> number of matches + why each is fine); a new one breaks the test until someone has
 *     looked at it. A recall limit is stated, not hidden: an element kept in a field and written to further than the window away is
 *     not seen. Counted per MATCH, not per line (two writes on one line are two findings).
 */
private val RAW_SET_ATTRIBUTE = Regex("""getElement\(\)\??\.setAttribute\(""")
private val RAW_DOM_SOURCE = Regex("""getElement\(\)|\.elm\b""")
private val ANY_SET_ATTRIBUTE = Regex("""\bsetAttribute\(""")
private const val RAW_DOM_WINDOW = 5
private const val RAW_SETATTRIBUTE_MAX = 0

/** file -> (matches, why each is fine). The FinTS PIN fields were moved to `Widget.setAttribute` (tested); the conference banners were not (no test path). */
private val AUDITED_RAW_DOM_SET_ATTRIBUTE: Map<String, Pair<Int, String>> =
    mapOf(
        "ActionButton.kt" to
            (
                1 to
                    "the icon `<i>` that KVision's Button(icon = ...) renders cannot be reached as a widget; the insert hook sets " +
                    "aria-hidden=true (a constant, never data) on it, re-applied on every (re-)insert"
            ),
        "MailingHtmlEditor.kt" to
            (
                1 to
                    "false positive: every setAttribute here is KVision's Widget.setAttribute (toolbar/textbox ARIA, tabindex, " +
                    "aria-pressed); the raw element is only used for addEventListener wiring and focus() inside addWithLifecycle hooks"
            ),
        "ConferenceBackgroundSection.kt" to
            (2 to "RawAttributes: the tile attributes are re-applied by an insert hook on every (re-)insert; the group is built hidden"),
        "ConferenceScreen.kt" to
            (
                8 to
                    "the two `role=\"alert\"` banner hooks (the live call path is not testable in Karma, so not converted to " +
                    "Widget.setAttribute) and setStaticA11yLabel / setDynamicA11yTitle: `getElement() ?: hook` idiom, written again on " +
                    "every call -- the label changes with the connection state, a Widget attribute would re-render the control bar"
            ),
    )

/** The 1-based-free indexes of the lines that hold a `setAttribute(` within the window after a raw element source, per file. */
private fun rawDomWriteMatches(lines: List<String>): Int {
    val hits = mutableSetOf<Int>()
    lines.forEachIndexed { index, line ->
        if (isCommentLine(line) || !RAW_DOM_SOURCE.containsMatchIn(line)) return@forEachIndexed
        for (offset in 0..RAW_DOM_WINDOW) {
            val at = index + offset
            if (at < lines.size && !isCommentLine(lines[at]) && ANY_SET_ATTRIBUTE.containsMatchIn(lines[at])) hits += at
        }
    }
    return hits.sumOf { ANY_SET_ATTRIBUTE.findAll(lines[it]).count() }
}

class ClientLateHookRatchetTest :
    FunSpec({
        fun directHookCallsByFile(): Map<String, Int> =
            CLIENT_SOURCES
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .associate { file ->
                    file.name to file.readLines().filterNot { isCommentLine(it) }.sumOf { DIRECT_HOOK_CALL.findAll(it).count() }
                }.filterValues { it > 0 }

        test("the scan sees the client sources (not vacuous)") {
            directHookCallsByFile().values.sum() shouldBeGreaterThan 0
        }

        test("every direct addAfterInsertHook/addAfterDestroyHook call is audited") {
            val actual = directHookCallsByFile()
            val problems =
                (actual.keys + AUDITED_DIRECT_HOOK_CALLS.keys).sorted().mapNotNull { file ->
                    val found = actual[file] ?: 0
                    val allowed = AUDITED_DIRECT_HOOK_CALLS[file]?.first ?: 0
                    if (found != allowed) {
                        "$file: $found direct hook call(s), audited $allowed -- register hooks BEFORE the widget is added " +
                            "(addWithLifecycle), or audit the new call and update the table with the reason"
                    } else {
                        null
                    }
                }
            problems.shouldBeEmpty()
        }

        test("no raw getElement()?.setAttribute chain is left in the client, and the detector sees one") {
            val findings =
                CLIENT_SOURCES
                    .walkTopDown()
                    .filter { it.isFile && it.extension == "kt" }
                    .flatMap { file ->
                        file
                            .readLines()
                            .filter { !isCommentLine(it) && RAW_SET_ATTRIBUTE.containsMatchIn(it) }
                            .map { "${file.name}: ${it.trim()}" }
                    }.toList()
            findings.size shouldBe RAW_SETATTRIBUTE_MAX
            RAW_SET_ATTRIBUTE.containsMatchIn("    rosterToggleButton.getElement()?.setAttribute(\"aria-pressed\", \"true\")") shouldBe true
            RAW_SET_ATTRIBUTE.containsMatchIn("    button.setAttribute(\"aria-pressed\", \"true\")") shouldBe false
        }

        test("every windowed raw-DOM setAttribute (?.let / ?.apply / vnode.elm / stored element) is audited") {
            val actual =
                CLIENT_SOURCES
                    .walkTopDown()
                    .filter { it.isFile && it.extension == "kt" }
                    .associate { it.name to rawDomWriteMatches(it.readLines()) }
                    .filterValues { it > 0 }
            val problems =
                (actual.keys + AUDITED_RAW_DOM_SET_ATTRIBUTE.keys).sorted().mapNotNull { file ->
                    val found = actual[file] ?: 0
                    val allowed = AUDITED_RAW_DOM_SET_ATTRIBUTE[file]?.first ?: 0
                    if (found != allowed) {
                        "$file: $found raw-DOM setAttribute match(es), audited $allowed -- use Widget.setAttribute(name, value), " +
                            "or audit the call and update the table with the reason"
                    } else {
                        null
                    }
                }
            problems.shouldBeEmpty()
            actual.values.sum() shouldBeGreaterThan 0
        }

        test("the windowed detector recognises the spellings the chain regex misses, and ignores comments and far-away writes") {
            rawDomWriteMatches(listOf("  getElement()?.let { el ->", "    el.setAttribute(\"a\", \"b\")", "  }")) shouldBe 1
            rawDomWriteMatches(listOf("  (vnode.elm as? HTMLElement)?.apply {", "    setAttribute(\"a\", \"b\")", "  }")) shouldBe 1
            rawDomWriteMatches(
                listOf("  val el = w.getElement()!!", "  el.setAttribute(\"a\", \"b\"); el.setAttribute(\"c\", \"d\")"),
            ) shouldBe
                2
            rawDomWriteMatches(listOf("  (vnode.elm as? HTMLElement)?.setAttribute(\"role\", \"alert\")")) shouldBe 1
            rawDomWriteMatches(listOf("  // getElement()?.let { el.setAttribute(\"a\", \"b\") }")) shouldBe 0
            rawDomWriteMatches(listOf("  w.setAttribute(\"a\", \"b\")")) shouldBe 0
            rawDomWriteMatches(
                listOf("  val el = w.getElement()") + List(RAW_DOM_WINDOW + 1) { "  x()" } + listOf("  el.setAttribute(\"a\", \"b\")"),
            ) shouldBe
                0
        }

        test("the detector recognises a direct call and ignores labels and comments") {
            DIRECT_HOOK_CALL.containsMatchIn("    row.addAfterInsertHook { vnode ->") shouldBe true
            DIRECT_HOOK_CALL.containsMatchIn("    host.addAfterDestroyHook {") shouldBe true
            DIRECT_HOOK_CALL.containsMatchIn("        val el = x ?: return@addAfterInsertHook") shouldBe false
            isCommentLine("    // row.addAfterInsertHook { }") shouldBe true
            isCommentLine("     * `addAfterInsertHook` fires once") shouldBe true
        }
    })
