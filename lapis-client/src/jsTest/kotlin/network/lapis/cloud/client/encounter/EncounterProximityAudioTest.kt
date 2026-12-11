package network.lapis.cloud.client.encounter

import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * V1.9.363 -- a fake Web Audio world: counts what is created and what is disconnected, records gain targets and lets a test fire `statechange`.
 * The audio graph is exercised without a speaker: the leak counters are the proof that nothing stays behind.
 */
internal class FakeAudioWorld {
    var contexts = 0
    var resumeCalls = 0
    var closed = false
    var nodesCreated = 0
    var disconnects = 0
    var elementsCreated = 0
    val elements = mutableListOf<dynamic>()
    val gains = mutableListOf<dynamic>()
    var ctx: dynamic = null

    private fun node(): dynamic {
        val n: dynamic = js("({})")
        n.connect = { _: dynamic -> }
        n.disconnect = { disconnects++ }
        nodesCreated++
        return n
    }

    val factory =
        EncounterAudioContextFactory {
            contexts++
            val c: dynamic = js("({})")
            c.state = "suspended"
            c.currentTime = 1.0
            c.destination = js("({})")
            c.resume = {
                resumeCalls++
                c.state = "running"
                Promise.resolve(Unit)
            }
            c.close = { closed = true }
            c.createMediaStreamSource = { _: dynamic -> node() }
            c.createGain = {
                val g = node()
                val param: dynamic = js("({ value: 1 })")
                param.setTargetAtTime = { v: Double, _: Double, _: Double -> param.target = v }
                g.gain = param
                gains.add(g)
                g
            }
            c.createPanner = {
                val p = node()
                p.setPosition = { _: Double, _: Double, _: Double -> }
                p
            }
            ctx = c
            c
        }

    fun makeElement(): dynamic {
        val e: dynamic = js("({})")
        e.pauses = 0
        e.play = { }
        e.pause = { e.pauses = (e.pauses as Int) + 1 }
        elementsCreated++
        elements.add(e)
        return e
    }

    val scheduled = mutableListOf<ScheduledAction>()

    class ScheduledAction(
        val delayMs: Long,
        val action: () -> Unit,
    ) {
        var cancelled = false
    }

    fun audio(onStateChange: () -> Unit = {}) =
        EncounterProximityAudio(
            factory = factory,
            schedule = { delayMs, action ->
                val s = ScheduledAction(delayMs, action)
                scheduled += s
                ({ s.cancelled = true })
            },
            makeStream = { _ -> js("({})") },
            makeElement = { makeElement() },
            onStateChange = onStateChange,
        )

    fun runScheduled() {
        scheduled.filter { !it.cancelled }.forEach { it.action() }
        scheduled.clear()
    }
}

class EncounterProximityAudioTest {
    private fun track(): dynamic = js("({})")

    @Test
    fun beforeAGesture_noContextIsCreated_andTheTrackIsOnlyRemembered_untilThePrime() {
        val w = FakeAudioWorld()
        val audio = w.audio()
        audio.attach("a", track())
        assertEquals(0, w.contexts, "no user gesture yet: no AudioContext")
        assertEquals(1, audio.pendingCount, "pending before")
        assertEquals(0, audio.sourceCount, "sources before")
        audio.primeFromGesture()
        assertEquals(1, w.contexts, "contexts after")
        assertEquals(1, audio.sourceCount, "sources after")
        assertEquals(0, audio.pendingCount, "pending after")
        assertEquals(1, w.resumeCalls, "a suspended context is resumed by the prime")
    }

    @Test
    fun aDetachBeforeThePrime_dropsTheRememberedTrack() {
        val w = FakeAudioWorld()
        val audio = w.audio()
        audio.attach("a", track())
        audio.detach("a")
        assertEquals(0, audio.pendingCount)
        audio.primeFromGesture()
        assertEquals(0, audio.sourceCount)
    }

    @Test
    fun hundredAttachDetachCycles_leaveNothingBehind() {
        val w = FakeAudioWorld()
        val audio = w.audio()
        audio.primeFromGesture()
        repeat(100) {
            audio.attach("k", track())
            audio.detach("k")
        }
        assertEquals(0, audio.sourceCount)
        assertEquals(100, w.elementsCreated)
        assertTrue(w.elements.all { it.pauses == 1 && it.srcObject == null }, "every element paused and released")
        // source, gain and panner are disconnected: three per cycle
        assertEquals(300, w.disconnects)
    }

    @Test
    fun fadeOutAll_fadesToSilence_thenReleasesAfterTheScheduledDelay_andCallsDone() {
        val w = FakeAudioWorld()
        val audio = w.audio()
        audio.primeFromGesture()
        audio.attach("a", track())
        audio.attach("b", track())
        var done = 0
        audio.fadeOutAll { done++ }
        assertTrue(w.gains.all { it.gain.target == 0.0 }, "every gain moves towards 0")
        assertEquals(2, audio.sourceCount, "not released before the delay")
        assertEquals(FADE_RELEASE_MS, w.scheduled.single().delayMs)
        w.runScheduled()
        assertEquals(0, audio.sourceCount)
        assertEquals(1, done)
    }

    @Test
    fun disposeDuringAFade_releasesAtOnce_andTheFadeNeverFires() {
        val w = FakeAudioWorld()
        val audio = w.audio()
        audio.primeFromGesture()
        audio.attach("a", track())
        var done = 0
        audio.fadeOutAll { done++ }
        audio.dispose()
        assertEquals(0, audio.sourceCount)
        assertTrue(w.closed)
        w.runScheduled()
        assertEquals(0, done)
    }

    @Test
    fun aFadeOfTheOldConnection_doesNotTouchASourceThatAConnectionStartedMeanwhile() {
        val w = FakeAudioWorld()
        val audio = w.audio()
        audio.primeFromGesture()
        audio.attach("old", track())
        audio.fadeOutAll()
        audio.attach("new", track())
        w.runScheduled()
        assertEquals(setOf("new"), audio.keys())
    }

    @Test
    fun aSecondFadeOutAll_isIdempotent() {
        val w = FakeAudioWorld()
        val audio = w.audio()
        audio.primeFromGesture()
        audio.attach("a", track())
        var done = 0
        audio.fadeOutAll { done++ }
        audio.fadeOutAll { done++ }
        w.runScheduled()
        assertEquals(0, audio.sourceCount)
        assertEquals(2, done, "the first schedule was replaced; both callbacks still run, once, at the end of the last fade")
    }

    @Test
    fun anUpdateDuringAFade_doesNotLiftTheGainAgain() {
        val w = FakeAudioWorld()
        val audio = w.audio()
        audio.primeFromGesture()
        audio.attach("a", track())
        audio.update("a", EncounterProximitySetting(gain = 0.8, balance = 0.0))
        audio.fadeOutAll()
        audio.update("a", EncounterProximitySetting(gain = 0.8, balance = 0.0))
        assertEquals(0.0, w.gains[0].gain.target, "the fade is not undone by a late position")
    }

    @Test
    fun interruptedCountsAsBlocked_andStatechangeIsReported() {
        val w = FakeAudioWorld()
        var changes = 0
        val audio = w.audio { changes++ }
        audio.primeFromGesture()
        assertFalse(audio.suspended)
        w.ctx.state = "interrupted"
        assertTrue(audio.suspended)
        w.ctx.onstatechange(null)
        assertEquals(1, changes)
    }

    @Test
    fun resumeIfPossible_neverCreatesAContext_butResumesAnExistingOne() {
        val w = FakeAudioWorld()
        val audio = w.audio()
        audio.resumeIfPossible()
        assertEquals(0, w.contexts)
        audio.primeFromGesture()
        w.ctx.state = "suspended"
        audio.resumeIfPossible()
        assertEquals(2, w.resumeCalls)
    }
}
