package network.lapis.cloud.client.encounter

import kotlinx.browser.document
import network.lapis.cloud.client.awaitUntil
import network.lapis.cloud.client.formTest
import network.lapis.cloud.shared.domain.EncounterMapTemplates
import network.lapis.cloud.shared.domain.EncounterRoomLayout
import org.w3c.dom.events.Event
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Installs spies on everything the canvas path must never touch: browser storage (local, session, indexedDB), cookies, the console, `fetch`,
 * XHR and `sendBeacon`. Returns the function that removes them. [log] gets one line per call.
 */
internal fun installEncounterPrivacySpies(log: MutableList<String>): () -> Unit {
    val jsLog: dynamic = log.asDynamic()
    val restore: dynamic =
        js(
            """(function (log) {
  var restores = [];
  function wrap(obj, name, label) {
    var orig = obj[name];
    if (typeof orig !== 'function') return;
    obj[name] = function () { log.push(label + '.' + name); return orig.apply(this, arguments); };
    restores.push(function () { obj[name] = orig; });
  }
  ['setItem', 'getItem', 'removeItem', 'clear', 'key'].forEach(function (n) { wrap(Storage.prototype, n, 'Storage'); });
  wrap(IDBFactory.prototype, 'open', 'indexedDB');
  ['log', 'info', 'warn', 'error', 'debug', 'trace'].forEach(function (n) { wrap(console, n, 'console'); });
  var desc = Object.getOwnPropertyDescriptor(Document.prototype, 'cookie');
  if (desc) {
    Object.defineProperty(Document.prototype, 'cookie', {
      configurable: true,
      get: function () { log.push('cookie.get'); return desc.get.call(this); },
      set: function (v) { log.push('cookie.set'); desc.set.call(this, v); }
    });
    restores.push(function () { Object.defineProperty(Document.prototype, 'cookie', desc); });
  }
  wrap(window, 'fetch', 'fetch');
  wrap(XMLHttpRequest.prototype, 'open', 'xhr');
  wrap(navigator, 'sendBeacon', 'beacon');
  return function () { restores.forEach(function (r) { r(); }); };
})""",
        )
    val undo: dynamic = restore(jsLog)
    return { undo() }
}

/** V1.9.360 -- at run time, the canvas path touches no storage, no cookie, no console and no network, in every outcome (success and each failure). */
class EncounterCanvasPrivacyTest {
    private val hall = EncounterMapTemplates.of(EncounterRoomLayout.HALL, false)!!

    private suspend fun scenario(
        loader: FakePixiLoader,
        timeoutMs: Int = 8_000,
        run: suspend (EncounterCanvasRenderer, ManualPlatform, FakePixiLoader) -> Unit,
    ) {
        val board = mountedBoard()
        val clock = ManualPlatform()
        val calls = mutableListOf<String>()
        val renderer =
            EncounterCanvasRenderer(
                host = board,
                template = hall,
                loader = loader,
                platform = clock.platform,
                onReady = {},
                onFailed = {},
                loadTimeoutMs = timeoutMs,
            )
        val undo = installEncounterPrivacySpies(calls)
        try {
            run(renderer, clock, loader)
        } finally {
            undo()
            renderer.dispose()
            unmount(board)
        }
        assertEquals(emptyList(), calls, "the canvas path must touch no storage, cookie, console or network")
    }

    @Test
    fun aSuccessfulRun_withMovesAndDispose_touchesNothing(): Promise<Unit> =
        formTest {
            scenario(FakePixiLoader()) { renderer, clock, _ ->
                renderer.render(canvasModel(hall, canvasPerson("me", 3, 3), canvasPerson("c2", 5, 5, initials = "CD")))
                renderer.start()
                awaitUntil("ready") { renderer.isReadyForTest }
                clock.runUntilIdle()
                renderer.render(canvasModel(hall, canvasPerson("me", 4, 3), canvasPerson("c2", 9, 1, initials = "CD")))
                clock.runUntilIdle()
                document.dispatchEvent(Event("visibilitychange"))
                clock.runUntilIdle()
                renderer.dispose()
            }
        }

    @Test
    fun aRejectedLoad_touchesNothing(): Promise<Unit> =
        formTest {
            scenario(FakePixiLoader(FakeLoad.REJECT)) { renderer, _, _ ->
                renderer.start()
                awaitUntil("failed") { renderer.isFailedForTest }
            }
        }

    @Test
    fun aTimeout_touchesNothing(): Promise<Unit> =
        formTest {
            scenario(FakePixiLoader(FakeLoad.NEVER)) { renderer, clock, _ ->
                renderer.start()
                clock.advance(8_000.0)
                awaitUntil("failed") { renderer.isFailedForTest }
            }
        }

    @Test
    fun aLostContext_touchesNothing(): Promise<Unit> =
        formTest {
            scenario(FakePixiLoader()) { renderer, clock, loader ->
                renderer.render(canvasModel(hall, canvasPerson("me", 3, 3)))
                renderer.start()
                awaitUntil("ready") { renderer.isReadyForTest }
                clock.runUntilIdle()
                loader.scene.canvas.dispatchEvent(Event("webglcontextlost"))
                awaitUntil("failed") { renderer.isFailedForTest }
            }
        }

    @Test
    fun aDrawingException_touchesNothing(): Promise<Unit> =
        formTest {
            scenario(FakePixiLoader()) { renderer, clock, loader ->
                renderer.render(canvasModel(hall, canvasPerson("me", 3, 3)))
                renderer.start()
                awaitUntil("ready") { renderer.isReadyForTest }
                clock.runUntilIdle()
                loader.scene.throwWhileDrawing = true
                renderer.render(canvasModel(hall, canvasPerson("me", 4, 3)))
                clock.runUntilIdle()
                awaitUntil("failed") { renderer.isFailedForTest }
            }
        }
}
