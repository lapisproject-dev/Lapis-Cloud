package network.lapis.cloud.client.encounter

import kotlinx.browser.document

/**
 * V1.9.362 -- the Web Audio graph of "Hoeren in der Naehe": per remote source `MediaStreamAudioSourceNode -> GainNode -> PannerNode -> output`.
 * The panner is an equal-power panner with `rolloffFactor = 0` and a linear model: only the stereo balance is spatial (a narrow image of -0.5..0.5), the
 * loudness is the gain curve of the shared module. The gain moves with a time constant ([timeConstantS]) so that nothing clicks; the server
 * unsubscribes only after the gain has been 0 for a while.
 *
 * Browser seams: [AudioContext] comes from [factory] (a test hands in a fake); Chrome only feeds Web Audio from a remote WebRTC track when the
 * track is ALSO attached to a muted `<audio>` element -- done here for every source. Safari starts the context `suspended`: [resume] must run
 * inside a user gesture. Nothing is stored; [dispose] closes the context and releases every node and element.
 */
internal class EncounterProximityAudio(
    private val factory: EncounterAudioContextFactory = browserAudioContextFactory,
    private val timeConstantS: Double = network.lapis.cloud.shared.domain.ENCOUNTER_PROXIMITY_GAIN_TIME_CONSTANT_S,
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

    /** `true` while the browser blocks the context (autoplay policy): the controls then offer "Ton aktivieren". */
    val suspended: Boolean get() = ctx != null && ctx.state == "suspended"

    val sourceCount: Int get() = nodes.size

    /** Resumes the context; call from a click. Creates it on first use. Never throws. */
    fun resume() {
        if (disposed) return
        try {
            val context = context() ?: return
            if (context.state == "suspended") context.resume()
        } catch (_: Throwable) {
            // no audio is the failure mode: the rest of the room is unaffected
        }
    }

    /** Starts hearing [mediaStreamTrack] as source [key] (idempotent: an existing source is replaced). The gain starts at 0. */
    fun attach(
        key: String,
        mediaStreamTrack: dynamic,
    ) {
        if (disposed) return
        detach(key)
        try {
            val context = context() ?: return
            val stream = js("new MediaStream([mediaStreamTrack])")
            val element = document.createElement("audio").asDynamic()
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
        val node = nodes.remove(key) ?: return
        release(node)
    }

    /** Ends every source (the room was left or torn down). */
    fun detachAll() {
        nodes.keys.toList().forEach { detach(it) }
    }

    /** Moves the gain of [key] towards [setting] smoothly. */
    fun update(
        key: String,
        setting: EncounterProximitySetting,
    ) {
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
        if (ctx == null) ctx = factory.create()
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
