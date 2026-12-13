package network.lapis.cloud.client

import io.kvision.panel.Root
import kotlinx.browser.document
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.promise
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import org.w3c.dom.EventInit
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLInputElement
import org.w3c.dom.HTMLSelectElement
import org.w3c.dom.HTMLTextAreaElement
import org.w3c.dom.events.Event
import org.w3c.dom.events.KeyboardEvent
import org.w3c.dom.events.KeyboardEventInit
import kotlin.js.Promise
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/*
 * Shared helpers of the form-grammar DOM tests (V1.4.29 audit): drive a REAL mounted form the way a person does (type, blur, choose,
 * click) with a stubbed `window.fetch`, and read what went over the wire. Text is typed padded with spaces on purpose: the client
 * trims text, and a value that arrives untrimmed (or, for an empty optional field, as "" instead of null) is a defect.
 */

/**
 * A test body run in a coroutine with modal transitions off and every modal closed before and after.
 *
 * The body has its own deadline, [FORM_TEST_DEADLINE_MS], below Mocha's per-test timeout (`karma.config.d/mocha-timeout.js`). When
 * Mocha's timeout fires first, the test is reported as "Error: Timeout of N ms exceeded" without saying where it stood, and Mocha only
 * stops WAITING: the body's coroutine keeps running into the next test, its fetch stub still installed (CI 2026-10-03:
 * `CommunityCollapsibleFormsRegionalChaptersDomTest.atTheLimit...` ran into the Mocha timeout). The deadline cancels the body instead,
 * so every `finally` (fetch stub, mounted root, modals) runs, and the failure names the [awaitUntil] the test was in.
 */
internal fun formTest(block: suspend () -> Unit): Promise<Unit> =
    CoroutineScope(SupervisorJob()).promise {
        disableModalTransitions()
        // Leftovers of other test classes (a hidden modal, a live focus trap) must not be found as 'the last modal'.
        closeOpenModals(timeoutMs = 300)
        // Nor may a coroutine another test left running in AppScope ask THIS test's stub (see [settleAppScope]).
        cancelAppScopeWork()
        currentAwait = null
        try {
            try {
                withTimeout(FORM_TEST_DEADLINE_MS.toLong()) { block() }
            } catch (e: TimeoutCancellationException) {
                val where = currentAwait?.let { " while waiting for: $it" } ?: " (outside any awaitUntil)"
                val text = "formTest deadline of $FORM_TEST_DEADLINE_MS ms exceeded$where"
                console.error(text)
                fail(text)
            }
        } finally {
            forceTextTemporalInputsForTest = false
            currentAwait = null
            closeOpenModals(timeoutMs = 400)
            AppState.setSession(null)
        }
    }

/**
 * V1.9.173: the native date/time pickers are the default, a `type=date` input silently ignores a locale text ("05.03.2026" becomes ""). A test
 * of the text FALLBACK (or one that still types the locale text) calls this first; [formTest] and [withMountedRoot] switch it off again when they
 * end, so it never reaches the next test.
 */
internal fun useTextTemporalInputs() {
    forceTextTemporalInputsForTest = true
}

/** Runs [block] with the text fallback of the date/time fields, restoring the previous setting. */
internal inline fun <T> withTextTemporalInputs(block: () -> T): T {
    val before = forceTextTemporalInputsForTest
    forceTextTemporalInputsForTest = true
    try {
        return block()
    } finally {
        forceTextTemporalInputsForTest = before
    }
}

/** Picks [date] in a native `type=date` input the way a person does: sets the ISO value, fires `input` and `change`. */
internal fun fillDate(
    input: HTMLInputElement,
    date: kotlinx.datetime.LocalDate,
) {
    assertEquals("date", input.type, "fillDate needs a native date input")
    input.value = date.toString()
    input.dispatchEvent(Event("input", EventInit(bubbles = true)))
    input.dispatchEvent(Event("change", EventInit(bubbles = true)))
    input.dispatchEvent(Event("blur"))
}

/** Picks [time] in a native `type=time` input; see [fillDate]. */
internal fun fillTime(
    input: HTMLInputElement,
    time: kotlinx.datetime.LocalTime,
) {
    assertEquals("time", input.type, "fillTime needs a native time input")
    input.value = "${time.hour.toString().padStart(2, '0')}:${time.minute.toString().padStart(2, '0')}"
    input.dispatchEvent(Event("input", EventInit(bubbles = true)))
    input.dispatchEvent(Event("change", EventInit(bubbles = true)))
    input.dispatchEvent(Event("blur"))
}

/** See [formTest]; must stay below the Mocha timeout in `karma.config.d/mocha-timeout.js`. */
internal const val FORM_TEST_DEADLINE_MS = 100_000

/**
 * [withMountedRoot] that lets the screen's background work finish against the test's own stub ([settleAppScope]) and then closes
 * every open modal BEFORE the root is disposed: disposing the root tears the modal out of the document while Bootstrap still holds
 * its focus trap, which pulls `document.activeElement` onto a modal button in whichever test runs next (see [closeOpenModals]).
 */
internal suspend inline fun <T> mountedForm(
    id: String,
    block: (Root, () -> HTMLElement) -> T,
): T =
    withMountedRoot(id) { root, element ->
        try {
            block(root, element)
        } finally {
            settleAppScope()
            closeOpenModals(timeoutMs = 1000)
        }
    }

/** The coroutines currently running in the production [AppScope] (every screen load, every guarded action, every reload). */
private fun activeAppScopeWork(): List<Job> {
    val scopeJob = AppScope.coroutineContext[Job] ?: return emptyList()
    return scopeJob.children.filter { it.isActive }.toList()
}

/**
 * Cancels every coroutine still running in [AppScope] -- a best-effort net, not a guarantee: a Kilua RPC call that is already
 * waiting for its answer is NOT interrupted by this (observed: the cancelled reopen of the revote test still returned its result
 * and reloaded the screen), so the code after it carries on. What really keeps a test's work out of the next test is that it
 * finishes in time ([settleAppScope]) and that a stub answers nothing once its test is over ([withFetchStub]).
 */
internal fun cancelAppScopeWork() {
    activeAppScopeWork().forEach { it.cancel() }
}

/**
 * Lets the background work a test has started finish BEFORE its fetch stub goes away: waits up to [graceMs] until no [AppScope]
 * coroutine is running any more (a write's follow-up keeps the count above zero throughout, because each step launches the next
 * before it ends), then cancels whatever is still running (a screen that polls forever never settles).
 *
 * Why (found 2026-10-02 while chasing the flaky `ConsensusDetailDomTest.anOpenConsensus_listsTheNamedRatings_onlyThere`, whose
 * own cause was a wait for the wrong text): a test that clicks a write waits only until the write REQUEST is recorded and then
 * ends, while the write's answer and the reload of the whole screen that follows it can still be running in [AppScope] -- seen
 * under CPU load at the end of the revote, evaluate, freeze-conflict and close-rating phases. The test's stub is removed, the next
 * test installs its own, and the leftover reload is answered by the NEXT test's world (in a detached panel): every load request
 * then appears a second time in that test's call log, and a leftover request inside a [routeOf] window hands back a foreign
 * route (observed: the evaluate reload of one test inside the routes lookup of the next). Holding back the revote's reopen answer
 * until the next test had installed its stub made that next test fail deterministically; with this settle and the closed-stub
 * rule of [withFetchStub] it passes.
 */
internal suspend fun settleAppScope(graceMs: Int = 1500) {
    var waited = 0
    while (activeAppScopeWork().isNotEmpty() && waited < graceMs) {
        delay(10)
        waited += 10
    }
    cancelAppScopeWork()
}

/**
 * Waits until no [AppScope] coroutine is running any more: every load the screen has started so far has sent its request, got its
 * answer and rendered. Read a BASE count of calls (to compare against after a write's reload) only after this, never after a wait for
 * just one of the loads. A [DataLoadController] coroutine is active from `reload()` until its result is rendered, so idle means the
 * request was recorded too (the stub records it before it answers). Not for screens that poll forever.
 *
 * Why (CI 2026-10-03, `CarpoolCollapsibleFormDomTest.savingANewEntry...`, reproduced locally with a 0-60 ms jitter on the stub's
 * request recording): the test read the base count of the feed list once the OWN-postings list had been requested, while the feed's
 * initial load (the screen requests it twice: from the type filter's `subscribe`, which calls back at once, and from `refreshAll()`)
 * was not recorded yet. That late initial request was then counted as part of the reload, and "reloaded exactly once" never held.
 */
internal suspend fun awaitAppScopeIdle(message: String) {
    awaitUntil(message, detail = { "still running: ${activeAppScopeWork().size} AppScope coroutine(s)" }) {
        activeAppScopeWork().isEmpty()
    }
}

internal fun HTMLElement.allOf(selector: String): List<HTMLElement> =
    (0 until querySelectorAll(selector).length).map { querySelectorAll(selector).item(it) as HTMLElement }

internal fun HTMLElement.buttonNamed(text: String): HTMLElement =
    assertNotNull(allOf("button").firstOrNull { it.textContent?.trim() == text }, "no button '$text'")

/** An icon-only button (R58): it has no text, its accessible name is the `aria-label`. */
internal fun HTMLElement.iconButtonNamed(name: String): HTMLElement =
    assertNotNull(allOf("button").firstOrNull { it.getAttribute("aria-label") == name }, "no icon button '$name'")

internal fun lastOpenModal(): HTMLElement {
    val modals = document.querySelectorAll(".modal")
    return assertNotNull(modals.item(modals.length - 1) as? HTMLElement, "no modal")
}

/**
 * Waits until a dialog is open AND fully shown: the class `show` appears at the start of the fade-in, but Bootstrap ignores `hide()`
 * (and so Escape) while the dialog is still transitioning. Focus inside the dialog is set only when the transition is over, so it marks
 * the real "shown" state; a test that presses Escape right after `.modal.show` alone is flaky on a slow runner.
 */
internal suspend fun awaitModalShown(message: String = "the dialog") {
    awaitUntil(message) {
        val open = document.querySelector(".modal.show") as? HTMLElement
        open != null && open.contains(document.activeElement)
    }
}

/** The control of the field whose label starts with [label] (`for`-linked, the star suffix ignored); [nth] picks among equal labels. */
internal fun HTMLElement.controlOf(
    label: String,
    nth: Int = 0,
): HTMLElement {
    val labels =
        allOf("label").filter {
            it.textContent
                .orEmpty()
                .trim()
                .removeSuffix("*")
                .trim()
                .startsWith(label)
        }
    val target = assertNotNull(labels.getOrNull(nth), "no label '$label' #$nth")
    return assertNotNull(document.getElementById(target.getAttribute("for").orEmpty()) as? HTMLElement, "no control for '$label'")
}

/** V1.9.137: a point in time is a date field and a time field ("Beginn, Datum", "Beginn, Uhrzeit"); [iso] is `2099-11-01T18:00`. */
internal fun HTMLElement.typeDateTimeInto(
    label: String,
    iso: String,
) {
    typeInto("$label, Datum", iso.substringBefore('T'))
    typeInto("$label, Uhrzeit", iso.substringAfter('T'))
}

/** Types [text] into the text control of [label] the way a person does: value, `input`, then leaving the field (`blur`). */
internal fun HTMLElement.typeInto(
    label: String,
    text: String,
    nth: Int = 0,
) {
    val control = controlOf(label, nth)
    when (control) {
        is HTMLInputElement -> control.value = text
        is HTMLTextAreaElement -> control.value = text
        else -> error("not a text control: $label")
    }
    control.dispatchEvent(Event("input"))
    control.dispatchEvent(Event("blur"))
}

internal fun HTMLElement.chooseIn(
    label: String,
    value: String,
    nth: Int = 0,
) {
    val control = controlOf(label, nth)
    if (control is HTMLInputElement && control.getAttribute("role") == "combobox") {
        chooseInCombobox(control, value)
        return
    }
    val select = control as HTMLSelectElement
    select.value = value
    select.dispatchEvent(Event("change"))
}

/**
 * The ids of the entries a [SearchableSelect] offers right now (the none entry `""` included), read by opening its list and
 * closing it again with Esc. For tests that wait for options that arrive asynchronously.
 */
internal fun HTMLElement.comboOptionIds(
    label: String,
    nth: Int = 0,
): List<String> {
    val input = controlOf(label, nth) as HTMLInputElement
    input.click()
    val ids = (input.closest(".lapis-ssel") as HTMLElement).allOf("[role=option]").map { it.getAttribute("data-value").orEmpty() }
    input.dispatchEvent(KeyboardEvent("keydown", KeyboardEventInit(key = "Escape", bubbles = true, cancelable = true)))
    return ids
}

/**
 * The id a [SearchableSelect] currently holds (`""` when nothing is chosen): the field itself only shows the NAME, so this opens the
 * list, reads the entry marked `aria-selected`, and closes it with Esc again.
 */
internal fun HTMLElement.comboValue(
    label: String,
    nth: Int = 0,
): String {
    val input = controlOf(label, nth) as HTMLInputElement
    input.click()
    val selected =
        (input.closest(".lapis-ssel") as HTMLElement)
            .querySelector("[role=option][aria-selected=true]")
            ?.getAttribute("data-value")
            .orEmpty()
    input.dispatchEvent(KeyboardEvent("keydown", KeyboardEventInit(key = "Escape", bubbles = true, cancelable = true)))
    return selected
}

/**
 * Picks the entry with id [value] from a [SearchableSelect] the way a person does: focus, click (opens the list), click the entry.
 * The entry must be among the rendered ones (at most 50) -- fine for test data; a test with more options types a query first.
 */
internal fun chooseInCombobox(
    input: HTMLInputElement,
    value: String,
) {
    input.focus()
    input.click()
    val wrapper = assertNotNull(input.closest(".lapis-ssel") as? HTMLElement, "combobox without .lapis-ssel wrapper")
    val option = assertNotNull(wrapper.querySelector("[role=option][data-value='$value']") as? HTMLElement, "no option with id '$value'")
    option.click()
}

/**
 * Picks a person from a [RemoteMemberPicker] the way a person does: types [query] (the search is sent after the debounce), waits until
 * the server's answer is listed, clicks the entry with id [id]. The stub must answer `searchCommitteeCandidates` with that entry.
 */
internal suspend fun HTMLElement.chooseRemote(
    label: String,
    query: String,
    id: String,
    nth: Int = 0,
) {
    val input = controlOf(label, nth) as HTMLInputElement
    input.focus()
    input.value = query
    input.dispatchEvent(Event("input"))
    val wrapper = assertNotNull(input.closest(".lapis-ssel") as? HTMLElement, "picker without .lapis-ssel wrapper")
    awaitUntil("the remote option '$id' of '$label'") { wrapper.querySelector("[role=option][data-value='$id']") != null }
    (wrapper.querySelector("[role=option][data-value='$id']") as HTMLElement).click()
}

internal fun HTMLElement.tick(
    label: String,
    nth: Int = 0,
) {
    val box = controlOf(label, nth) as HTMLInputElement
    if (!box.checked) box.click()
}

/** The requests that went to the service method [route] (see [routeOf]). */
internal fun List<RecordedRequest>.toRoute(route: String): List<RecordedRequest> = filter { it.isRpc && it.rpcRoute == route }

/** The parameters of the only request to [route]; fails when there was none or more than one. */
internal fun List<RecordedRequest>.singleCall(route: String): RecordedRequest {
    val matching = toRoute(route)
    assertEquals(
        1,
        matching.size,
        "expected exactly one request to $route, got ${matching.size} (all: ${filter { it.isRpc }.map { it.rpcRoute }})",
    )
    return matching.single()
}

/** The number of RPC requests so far, of any route: the NEGATIVE assertion is "no RPC at all", not "no RPC with n parameters". */
internal val List<RecordedRequest>.rpcCount: Int get() = count { it.isRpc }

/** The JSON of [value] as a Kilua RPC result would carry it. */
internal fun <T> jsonOf(
    serializer: KSerializer<T>,
    value: T,
): String = Json.encodeToString(serializer, value)

/** An RPC answer carrying [resultJson] for the request's own JSON-RPC id. */
internal fun RecordedRequest.answerWith(resultJson: String): StubResponse = rpcResult(json.id as Int, resultJson)

/** `true` when [element] is an error slot that is visibly showing an error. */
internal fun HTMLElement.shownErrors(): List<String> = allOf(".lapis-field-error--shown").map { it.textContent.orEmpty().trim() }

internal fun assertNoShownError(root: HTMLElement) =
    assertTrue(root.shownErrors().isEmpty(), "unexpected field errors: ${root.shownErrors()}")

/** The button of a collapsed create form (R36B): the one with `aria-controls` [formId], or the first one with an `aria-controls` at all. */
internal fun createFormButton(
    root: HTMLElement,
    formId: String? = null,
): HTMLElement {
    val selector = if (formId == null) "button[aria-controls]" else "button[aria-controls='$formId']"
    return assertNotNull(root.querySelector(selector) as? HTMLElement, "no create-form button ($selector)")
}

/**
 * Opens a collapsed create form the way a person does (clicks its button in the title row) and waits for THAT form: the element with
 * the id [formId] (the form host, which exists while the form is closed too) holding a built `.lapis-form`. Not a wait for a text that
 * would also be found elsewhere on the page. Returns the host.
 */
internal suspend fun openCreateForm(
    root: HTMLElement,
    formId: String? = null,
): HTMLElement {
    val button = createFormButton(root, formId)
    val id = button.getAttribute("aria-controls").orEmpty()
    button.click()
    awaitUntil("the create form '$id' is built") { root.querySelector("[id='$id'] .lapis-form") != null }
    return assertNotNull(root.querySelector("[id='$id']") as? HTMLElement, "no form host '$id'")
}

/**
 * Like [openCreateForm] for a collapsed create form made of loose widgets (no `LapisForm`, so no `.lapis-form`): opens the form behind the
 * button with `aria-controls` [formId] and waits until its host holds a labelled field. Returns the host.
 */
internal suspend fun openCreateFormHost(
    root: HTMLElement,
    formId: String,
): HTMLElement {
    createFormButton(root, formId).click()
    awaitUntil("the create form '$formId' is built") { root.querySelector("[id='$formId'] label") != null }
    return assertNotNull(root.querySelector("[id='$formId']") as? HTMLElement, "no form host '$formId'")
}

/** V1.9.182: the button named [text] once it is rendered (KVision patches the DOM asynchronously). */
internal suspend fun HTMLElement.awaitButton(text: String): HTMLElement {
    awaitUntil("the button '$text'") { allOf("button").any { it.textContent?.trim() == text } }
    return buttonNamed(text)
}

/** V1.9.182: opens the collapsed invitation ("Einladung versenden") of a meeting page. */
internal suspend fun HTMLElement.openInvitation() {
    awaitButton("Einladung versenden").click()
}
