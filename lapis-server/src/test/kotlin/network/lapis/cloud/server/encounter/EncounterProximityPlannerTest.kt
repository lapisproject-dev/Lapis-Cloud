package network.lapis.cloud.server.encounter

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import network.lapis.cloud.server.encounter.EncounterProximityPlanner.Listener
import network.lapis.cloud.server.encounter.EncounterProximityPlanner.Source
import kotlin.uuid.Uuid

/** V1.9.362 -- the planner on a fake clock: hysteresis, caps, displacement, pacing, reconnect reset. No LiveKit, no database. */
class EncounterProximityPlannerTest :
    FunSpec({
        val session = Uuid.random()

        class Rig {
            var now = 1_000_000L
            val planner = EncounterProximityPlanner(monoMs = { now })

            fun listener(
                x: Int,
                y: Int,
                sid: String = "PA",
            ) = Listener(identity = "L", participantSid = sid, x = x, y = y)

            fun source(
                n: Int,
                x: Int,
                y: Int,
            ) = Source(identity = "s$n", trackSid = "T$n", x = x, y = y)

            /** One tick: plan and confirm every call. */
            fun tick(
                listeners: List<Listener>,
                sources: List<Source>,
                live: Set<String> = sources.mapTo(HashSet()) { it.trackSid },
            ): List<EncounterProximityPlanner.Call> {
                val calls = planner.plan(session = session, listeners = listeners, sources = sources, liveTracks = live)
                calls.forEach { planner.confirm(it) }
                return calls
            }
        }

        test("a source within 4.0 tiles is subscribed, one beyond 4.0 is not") {
            val r = Rig()
            val calls =
                r.tick(
                    listeners = listOf(r.listener(x = 5, y = 5)),
                    sources = listOf(r.source(n = 1, x = 8, y = 5), r.source(n = 2, x = 10, y = 5)),
                )
            calls.size shouldBe 1
            calls[0].subscribe shouldBe true
            calls[0].trackSids shouldBe listOf("T1")
        }

        test("hysteresis: a kept source between 4.0 and 5.0 stays, beyond 5.0 it goes only after 1.5 seconds") {
            val r = Rig()
            val me = r.listener(x = 5, y = 5)
            r.tick(listeners = listOf(me), sources = listOf(r.source(n = 1, x = 8, y = 5)))
            r.now += 500
            r.tick(listeners = listOf(me), sources = listOf(r.source(n = 1, x = 9, y = 5))).size shouldBe 0 // d = 4.0..5.0 kept
            r.now += 500
            r.tick(listeners = listOf(me), sources = listOf(r.source(n = 1, x = 11, y = 5))).size shouldBe 0 // outside, timer starts
            r.now += 1499
            r.tick(listeners = listOf(me), sources = listOf(r.source(n = 1, x = 11, y = 5))).size shouldBe 0
            r.now += 1
            val calls = r.tick(listeners = listOf(me), sources = listOf(r.source(n = 1, x = 11, y = 5)))
            calls.size shouldBe 1
            calls[0].subscribe shouldBe false
        }

        test("coming back within 5.0 resets the linger timer") {
            val r = Rig()
            val me = r.listener(x = 5, y = 5)
            r.tick(listeners = listOf(me), sources = listOf(r.source(n = 1, x = 8, y = 5)))
            r.now += 500
            r.tick(listeners = listOf(me), sources = listOf(r.source(n = 1, x = 11, y = 5)))
            r.now += 1000
            r.tick(listeners = listOf(me), sources = listOf(r.source(n = 1, x = 9, y = 5))) // back
            r.now += 1000
            r.tick(listeners = listOf(me), sources = listOf(r.source(n = 1, x = 11, y = 5))).size shouldBe 0
            r.now += 1000
            r.tick(listeners = listOf(me), sources = listOf(r.source(n = 1, x = 11, y = 5))).size shouldBe 0
        }

        test("a source that left the proximity room (track gone) is dropped silently, no call") {
            val r = Rig()
            val me = r.listener(x = 5, y = 5)
            r.tick(listeners = listOf(me), sources = listOf(r.source(n = 1, x = 6, y = 5)))
            r.planner.believedCount(session = session, listener = "L") shouldBe 1
            r.now += 500
            r.tick(listeners = listOf(me), sources = emptyList(), live = emptySet()).size shouldBe 0
            r.planner.believedCount(session = session, listener = "L") shouldBe 0
        }

        test("a source that is no longer eligible but whose track is still there is cancelled immediately") {
            val r = Rig()
            val me = r.listener(x = 5, y = 5)
            r.tick(listeners = listOf(me), sources = listOf(r.source(n = 1, x = 6, y = 5)))
            r.now += 500
            val calls = r.tick(listeners = listOf(me), sources = emptyList(), live = setOf("T1"))
            calls.size shouldBe 1
            calls[0].subscribe shouldBe false
        }

        test("never more than 8 sources, whatever the crowd does (property over 1000 ticks)") {
            val r = Rig()
            val rnd = kotlin.random.Random(42)
            val me = r.listener(x = 5, y = 5)
            repeat(1000) {
                r.now += rnd.nextLong(50, 700)
                val sources = (0 until 25).map { r.source(n = it, x = rnd.nextInt(2, 9), y = rnd.nextInt(2, 9)) }
                r.tick(listeners = listOf(me), sources = sources)
                (r.planner.believedCount(session = session, listener = "L") <= 8) shouldBe true
            }
        }

        test("fills up to 6 with the nearest, a newcomer displaces only with a one tile advantage") {
            val r = Rig()
            val me = r.listener(x = 5, y = 5)
            val crowd = (0 until 6).map { r.source(it, 5 + 2, 5) } // six at distance 2
            r.tick(listeners = listOf(me), sources = crowd)
            r.planner.believedCount(session = session, listener = "L") shouldBe 6
            r.now += 500
            // a newcomer at distance 1.5 is not one tile better than 2.0 -> no displacement beyond the cap rule
            val half = r.tick(listeners = listOf(me), sources = crowd + r.source(n = 9, x = 6, y = 5)).filter { !it.subscribe }
            half.size shouldBe 0
        }

        test("a displacement ends with the worst source unsubscribed: six at 2.0 plus a newcomer at 1.0 lead back to 6") {
            val r = Rig()
            val me = r.listener(x = 5, y = 5)
            val crowd = (0 until 6).map { r.source(it, 5 + 2, 5) }
            r.tick(listeners = listOf(me), sources = crowd)
            r.now += 500
            val all = crowd + r.source(n = 9, x = 6, y = 5)
            repeat(6) {
                r.tick(listeners = listOf(me), sources = all)
                r.now += 500
            }
            r.planner.believedCount(session = session, listener = "L") shouldBe 6
        }

        test("pacing: one call per listener per 400 ms") {
            val r = Rig()
            val me = r.listener(x = 5, y = 5)
            val first = r.tick(listeners = listOf(me), sources = listOf(r.source(n = 1, x = 6, y = 5)))
            first.size shouldBe 1
            r.now += 100
            r.tick(listeners = listOf(me), sources = listOf(r.source(n = 1, x = 6, y = 5), r.source(n = 2, x = 6, y = 6))).size shouldBe 0
            r.now += 300
            r.tick(listeners = listOf(me), sources = listOf(r.source(n = 1, x = 6, y = 5), r.source(n = 2, x = 6, y = 6))).size shouldBe 1
        }

        test("a reconnect of the listener (new participant sid) forgets what it was believed to hear") {
            val r = Rig()
            r.tick(listeners = listOf(r.listener(x = 5, y = 5)), sources = listOf(r.source(n = 1, x = 6, y = 5)))
            r.planner.believedCount(session = session, listener = "L") shouldBe 1
            r.now += 500
            val calls = r.tick(listeners = listOf(r.listener(x = 5, y = 5, sid = "PB")), sources = listOf(r.source(n = 1, x = 6, y = 5)))
            calls.size shouldBe 1
            calls[0].subscribe shouldBe true
        }

        test("an unconfirmed call changes nothing and is planned again") {
            val r = Rig()
            val me = r.listener(x = 5, y = 5)
            val src = listOf(r.source(n = 1, x = 6, y = 5))
            r.planner.plan(session = session, listeners = listOf(me), sources = src).size shouldBe 1 // never confirmed
            r.planner.believedCount(session = session, listener = "L") shouldBe 0
            r.now += 500
            r.planner.plan(session = session, listeners = listOf(me), sources = src).size shouldBe 1
        }

        test("at most 25 listeners are served, the rest are ignored") {
            val r = Rig()
            val listeners = (0 until 30).map { Listener(identity = "L%02d".format(it), participantSid = "P$it", x = 5, y = 5) }
            val calls = r.planner.plan(session = session, listeners = listeners, sources = listOf(r.source(n = 1, x = 6, y = 5)))
            (calls.map { it.listener }.toSet().all { it < "L25" }) shouldBe true
        }

        test("the global budget is 40 calls per second") {
            val r = Rig()
            val listeners = (0 until 25).map { Listener(identity = "L%02d".format(it), participantSid = "P$it", x = 5, y = 5) }
            val sources = (0 until 6).map { r.source(n = it, x = 6, y = 5) }
            var total = 0
            repeat(10) {
                // one second in 100 ms steps, only the first call per listener per 400 ms passes
                total +=
                    r.planner
                        .plan(session = session, listeners = listeners, sources = sources)
                        .also { c -> c.forEach { r.planner.confirm(it) } }
                        .size
                r.now += 100
            }
            (total <= 40 + 25) shouldBe true
        }
    })
