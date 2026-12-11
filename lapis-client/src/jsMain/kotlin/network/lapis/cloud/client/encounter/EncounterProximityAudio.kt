package network.lapis.cloud.client.encounter

import kotlinx.browser.document
import kotlinx.browser.window

/**
 * V1.9.362 -- the Web Audio graph of "Hoeren in der Naehe": per remote source `MediaStreamAudioSourceNode -> GainNode -> PannerNode -> output`.
 * The panner is an equal-power panner with `rolloffFactor = 0` and a linear model: only the stereo balance is spatial (a narrow image of -0.5..0.5), the
 * loudness is the gain curve of the shared module. The gain moves with a time constant ([timeConstantS]) so that nothing clicks; the server
 * unsubscribes only after the gain has been 0 for a while.
 *
 * Browser seams: the audio context comes from [factory] (a test hands in a fake); Chrome only feeds Web Audio from a remote WebRTC track when the
 * track is ALSO attached to a muted `<audio>` element -- done here for every source. Safari starts the context `suspended` (iOS may also move it to
 * `interrupted`): the context is created ONLY inside a user gesture ([primeFromGesture] / [resume]); a track that arrives earlier is merely
 * remembered and attached by the next prime (so there is never an autoplay violation). Nothing is stored; [dispose] closes the context and
 * releases every node and element.
 *
 * V1.9.363: [fadeOutAll] lets the sound die softly (then releases exactly the nodes that existed when it started, never a newer connection's);
 * [onStateChange] reports `statechange` of the context (blocked / interrupted / running).
 */
internal class EncounterProximityAudio(
    private val factory: EncounterAudioContextFactory = browserAudioContextFactory,
    private val timeConstantS: Double = network.lapis.cloud.shared.domain.ENCOUNTER_PROXIMITY_GAIN_TIME_CONSTANT_S,
    private val schedule: (delayMs: Long, action: () -> Unit) -> () -> Unit = ::browserAudioSchedule,
    private val makeStream: (dynamic) -> dynamic = { track -> js("new MediaStream([track])") },
    private val makeElement: () -> dynamic = { document.createElement("audio").asDynamic() },
    private val onStateChange: () -> Unit = {},
) {
    private class Node(
        val source: dynamic,
        val gain: dynamic,
        val panner: dynamic,
        val element: dynamic,
    )

    private var ctx: dynamic = null
    private var disposed = false
    private val nodes = HashMap<String, Node>()

    // Tracks that arrived before the context existed (no user gesture yet): attached by the next prime, dropped by detach.
    private val pending = HashMap<String, dynamic>()
    private var fadeToken = 0
    private var cancelFade: (() -> Unit)? = null

    // Sources whose fade-out is running: update() leaves them alone, so a late position cannot lift the gain again.
    private val fading = HashSet<String>()
    private val doneCallbacks = mutableListOf<() -> Unit>()

    /** `true` while the browser blocks the context (autoplay policy, or iOS `interrupted`): the controls then offer "Ton aktivieren". */
    val suspended: Boolean get() = ctx != null && (ctx.state == "suspended" || ctx.state == "interrupted")

    val sourceCount: Int get() = nodes.size

    /** Tracks remembered for the next prime (test aid). */
    val pendingCount: Int get() = pending.size

    /** The keys of the attached sources. */
    fun keys(): Set<String> = nodes.keys.toSet()

    /** Creates / resumes the context and attaches what was waiting. MUST be called from a user gesture (a click). Never throws. */
    fun primeFromGesture() {
        if (disposed) return
        try {
            val context = context() ?: return
            if (context.state == "suspended" || context.state == "interrupted") context.resume()
            attachPending()
        } catch (_: Throwable) {
            // no audio is the failure mode: the rest of the room is unaffected
        }
    }

    /** Tries to resume an EXISTING context (no gesture needed to try, none to create); never creates one. */
    fun resumeIfPossible() {
        if (disposed) return
        try {
            val context = ctx ?: return
            if (context.state == "suspended" || context.state == "interrupted") context.resume()
        } catch (_: Throwable) {
            // needs a click: the controls offer "Ton aktivieren"
        }
    }

    /** Same as [primeFromGesture]; kept for the existing call sites. */
    fun resume() = primeFromGesture()

    private fun attachPending() {
        val waiting = pending.keys.toList().map { it to pending.getValue(it) }
        pending.clear()
        for ((key, track) in waiting) attachNow(key, track)
    }

    /** Starts hearing [mediaStreamTrack] as source [key] (idempotent: an existing source is replaced). The gain starts at 0. */
    fun attach(
        key: String,
        mediaStreamTrack: dynamic,
    ) {
        if (disposed) return
        detach(key)
        // No context yet = no user gesture yet: only remember the track, the next prime attaches it.
        if (ctx == null) {
            pending[key] = mediaStreamTrack
            return
        }
        attachNow(key, mediaStreamTrack)
    }

    private fun attachNow(
        key: String,
        mediaStreamTrack: dynamic,
    ) {
        try {
            val context = ctx ?: return
            val stream = makeStream(mediaStreamTrack)
            val element = makeElement()
            element.muted = true
            element.srcObject = stream
            element.play()
            val source = context.createMediaStreamSource(stream)
            val gain = context.createGain()
            gain.gain.value = 0.0
            val panner = context.createPanner()
            panner.panningModel = "equalpower"
            panner.distanceModel = "linear"
            panner.rolloffFactor = 0
            setPan(panner, 0.0)
            source.connect(gain)
            gain.connect(panner)
            panner.connect(context.destination)
            nodes[key] = Node(source = source, gain = gain, panner = panner, element = element)
        } catch (_: Throwable) {
            nodes.remove(key)
        }
    }

    /** Ends source [key] and releases its nodes. */
    fun detach(key: String) {
        pending.remove(key)
        fading.remove(key)
        val node = nodes.remove(key) ?: return
        release(node)
    }

    /** Ends every source at once (the room was left or torn down). */
    fun detachAll() {
        pending.clear()
        nodes.keys.toList().forEach { detach(it) }
    }

    /**
     * Fades every source to silence, then releases exactly the nodes that existed now and calls [onDone]. A second call, or a newer connection's
     * sources attached meanwhile, are not touched. [dispose] during the fade releases everything at once ([onDone] is not called then).
     */
    fun fadeOutAll(onDone: () -> Unit = {}) {
        if (disposed) return
        pending.clear()
        val old = nodes.keys.toList().map { it to nodes.getValue(it) }
        if (old.isEmpty()) {
            // nothing to wait for -- unless an earlier fade is still running: then the callback waits for it
            if (cancelFade == null) {
                onDone()
            } else {
                doneCallbacks += onDone
            }
            return
        }
        doneCallbacks += onDone
        fading += old.map { it.first }
        try {
            val now = ctx.currentTime
            for ((_, node) in old) {
                val param = node.gain.gain
                param.setTargetAtTime(0.0, now, timeConstantS)
            }
        } catch (_: Throwable) {
            // a node that cannot be faded is released at the end all the same
        }
        cancelFade?.invoke()
        val token = ++fadeToken
        cancelFade =
            schedule(FADE_RELEASE_MS) {
                if (token != fadeToken || disposed) return@schedule
                cancelFade = null
                for ((key, node) in old) {
                    if (nodes[key] === node) {
                        nodes.remove(key)
                        fading.remove(key)
                    }
                    release(node)
                }
                val callbacks = doneCallbacks.toList()
                doneCallbacks.clear()
                callbacks.forEach { it() }
            }
    }

    /** Moves the gain of [key] towards [setting] smoothly. */
    fun update(
        key: String,
        setting: EncounterProximitySetting,
    ) {
        if (key in fading) return
        val node = nodes[key] ?: return
        try {
            val now = ctx.currentTime
            node.gain.gain.setTargetAtTime(setting.gain, now, timeConstantS)
            setPan(node.panner, setting.balance)
        } catch (_: Throwable) {
            // a node that cannot be updated stays as it was
        }
    }

    /** Sets every source to silence at once (the person went away from the map). */
    fun silenceAll() {
        nodes.keys.toList().forEach { update(it, EncounterProximitySetting(gain = 0.0, balance = 0.0)) }
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        cancelFade?.invoke()
        cancelFade = null
        fadeToken++
        doneCallbacks.clear()
        fading.clear()
        pending.clear()
        nodes.values.forEach { release(it) }
        nodes.clear()
        try {
            ctx?.close()
        } catch (_: Throwable) {
            // already closed
        }
        ctx = null
    }

    private fun context(): dynamic {
        if (ctx == null) {
            ctx = factory.create()
            try {
                if (ctx != null) ctx.onstatechange = { _: dynamic -> if (!disposed) onStateChange() }
            } catch (_: Throwable) {
                // no statechange events: the controls just read the state when they render
            }
        }
        return ctx
    }

    private fun setPan(
        panner: dynamic,
        balance: Double,
    ) {
        val (x, z) = encounterProximityPannerPosition(balance)
        if (panner.positionX != undefined) {
            panner.positionX.value = x
            panner.positionY.value = 0.0
            panner.positionZ.value = z
        } else {
            panner.setPosition(x, 0.0, z)
        }
    }

    private fun release(node: Node) {
        try {
            node.source.disconnect()
            node.gain.disconnect()
            node.panner.disconnect()
        } catch (_: Throwable) {
            // already disconnected
        }
        try {
            node.element.pause()
            node.element.srcObject = null
        } catch (_: Throwable) {
            // already released
        }
    }
}

/** How long a fade-out runs before the nodes are released (the gain has a time constant of 80 ms, so 400 ms is silence). */
internal const val FADE_RELEASE_MS = 400L

private fun browserAudioSchedule(
    delayMs: Long,
    action: () -> Unit,
): () -> Unit {
    val handle = window.setTimeout({ action() }, delayMs.toInt())
    return { window.clearTimeout(handle) }
}
