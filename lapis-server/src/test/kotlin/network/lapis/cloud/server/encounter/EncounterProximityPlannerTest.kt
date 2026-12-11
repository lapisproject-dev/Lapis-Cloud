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

        // ---- V1.9.363 ----

        test("flutter: a source that pendulums between 4.9 and 5.1 every 200 ms causes one subscribe and no unsubscribe in 60 s") {
            val r = Rig()
            val me = r.listener(x = 5, y = 5)
            var subs = 0
            var unsubs = 0
            repeat(300) { i ->
                // x = 9 -> d 4.0 ; x = 10 -> d 5.0 ; use the in-between tiles: (9,5) is 4.0 (hear), (9,6)/(10,5) beyond keep is 5.0
                val src = if (i % 2 == 0) r.source(1, x = 9, y = 5) else r.source(1, x = 10, y = 5)
                r.tick(listOf(me), listOf(src)).forEach { if (it.subscribe) subs++ else unsubs++ }
                r.now += 200
            }
            subs shouldBe 1
            unsubs shouldBe 0
        }

        test("a source outside for 1.0 s pendulum (shorter than the linger) is never unsubscribed") {
            val r = Rig()
            val me = r.listener(x = 5, y = 5)
            var unsubs = 0
            repeat(120) { i ->
                val src = if ((i / 5) % 2 == 0) r.source(1, x = 8, y = 5) else r.source(1, x = 11, y = 5)
                r.tick(listOf(me), listOf(src)).forEach { if (!it.subscribe) unsubs++ }
                r.now += 200
            }
            unsubs shouldBe 0
        }

        test("no pair is flipped twice within 400 ms, whatever the movement") {
            val r = Rig()
            val me = r.listener(x = 5, y = 5)
            val changes = ArrayList<Long>()
            repeat(300) { i ->
                val src = if ((i / 20) % 2 == 0) r.source(1, x = 8, y = 5) else r.source(1, x = 14, y = 5)
                val calls = r.tick(listOf(me), listOf(src))
                if (calls.isNotEmpty()) changes += r.now
                r.now += 200
            }
            changes.zipWithNext().all { (a, b) -> b - a >= 400 } shouldBe true
        }

        test("25 listeners all in reach: one session sends at most 20 calls per second (plus the first bucket)") {
            val r = Rig()
            val listeners = (1..25).map { Listener(identity = "L%02d".format(it), participantSid = "P$it", x = 5 + it % 5, y = 5 + it / 5) }
            val sources = (1..25).map { Source(identity = "L%02d".format(it), trackSid = "T$it", x = 5 + it % 5, y = 5 + it / 5) }
            var total = 0
            repeat(150) {
                total += r.tick(listeners, sources).size
                r.now += 200
            }
            // 30 s: bucket of 20 plus 20 per second
            (total <= 20 + 20 * 30) shouldBe true
        }

        test("two sessions together send at most 40 calls per second") {
            val r = Rig()
            val other = Uuid.random()
            val listeners = (1..25).map { Listener(identity = "L%02d".format(it), participantSid = "P$it", x = 5 + it % 5, y = 5 + it / 5) }
            val sources = (1..25).map { Source(identity = "L%02d".format(it), trackSid = "T$it", x = 5 + it % 5, y = 5 + it / 5) }
            var total = 0
            repeat(75) {
                total +=
                    r.planner
                        .plan(session = session, listeners = listeners, sources = sources)
                        .also { c -> c.forEach { r.planner.confirm(it) } }
                        .size
                total +=
                    r.planner
                        .plan(session = other, listeners = listeners, sources = sources)
                        .also { c -> c.forEach { r.planner.confirm(it) } }
                        .size
                r.now += 200
            }
            (total <= 40 + 40 * 15) shouldBe true
        }

        test("random walk of 25 x 25 for 1000 ticks keeps 8 per listener and 200 per session") {
            val r = Rig()
            val rnd = kotlin.random.Random(42)
            val pos = (1..25).map { intArrayOf(rnd.nextInt(10), rnd.nextInt(10)) }
            repeat(1000) {
                pos.forEach { p ->
                    p[0] = (p[0] + rnd.nextInt(-1, 2)).coerceIn(0, 12)
                    p[1] = (p[1] + rnd.nextInt(-1, 2)).coerceIn(0, 12)
                }
                val listeners =
                    pos.mapIndexed {
                        i,
                        p,
                        ->
                        Listener(identity = "L%02d".format(i), participantSid = "P$i", x = p[0], y = p[1])
                    }
                val sources = pos.mapIndexed { i, p -> Source(identity = "L%02d".format(i), trackSid = "T$i", x = p[0], y = p[1]) }
                r.tick(listeners, sources)
                (0 until 25).forEach { i -> (r.planner.believedCount(session = session, listener = "L%02d".format(i)) <= 8) shouldBe true }
                (r.planner.totalBelieved(session) <= 200) shouldBe true
                r.now += 200
            }
        }

        test("generation: a confirm of a call planned before forget changes nothing") {
            val r = Rig()
            val me = r.listener(x = 5, y = 5)
            val calls = r.planner.plan(session = session, listeners = listOf(me), sources = listOf(r.source(1, 8, 5)))
            calls.size shouldBe 1
            r.planner.forget(session)
            r.planner.generationOf(session) shouldBe 1L
            // the listener is known again in the new generation, but the late confirm of the old call must not count
            // same track pending again, new generation
            r.planner.plan(session = session, listeners = listOf(me), sources = listOf(r.source(1, 8, 5))).size shouldBe 1
            r.planner.confirm(calls[0])
            r.planner.believedCount(session = session, listener = "L") shouldBe 0
        }

        test("plan refuses stale data: expectedGeneration of an earlier generation yields no call") {
            val r = Rig()
            val me = r.listener(x = 5, y = 5)
            val before = r.planner.generationOf(session)
            r.planner.forget(session)
            r.planner.plan(
                session = session,
                listeners = listOf(me),
                sources = listOf(r.source(1, 8, 5)),
                expectedGeneration = before,
            ) shouldBe
                emptyList()
        }

        test("forgetListener drops only that listener") {
            val r = Rig()
            val a = Listener(identity = "A", participantSid = "PA", x = 5, y = 5)
            val b = Listener(identity = "B", participantSid = "PB", x = 5, y = 6)
            val sources =
                listOf(
                    Source(identity = "A", trackSid = "TA", x = 5, y = 5),
                    Source(identity = "B", trackSid = "TB", x = 5, y = 6),
                    Source(identity = "C", trackSid = "TC", x = 6, y = 5),
                )
            r.tick(listOf(a, b), sources)
            r.planner.believedCount(session = session, listener = "A") shouldBe 2
            r.planner.forgetListener(session = session, listener = "A")
            r.planner.believedCount(session = session, listener = "A") shouldBe 0
            r.planner.believedCount(session = session, listener = "B") shouldBe 2
        }

        test("a rejoin with a new participant sid resets the believed state") {
            val r = Rig()
            r.tick(listOf(r.listener(5, 5, sid = "PA")), listOf(r.source(1, 8, 5)))
            r.planner.believedCount(session = session, listener = "L") shouldBe 1
            r.now += 500
            val again =
                r.planner.plan(
                    session = session,
                    listeners = listOf(r.listener(5, 5, sid = "PB")),
                    sources = listOf(r.source(1, 8, 5)),
                )
            again.size shouldBe 1
            again[0].subscribe shouldBe true
            r.planner.believedCount(session = session, listener = "L") shouldBe 0
        }

        test("a held listener keeps its believed state and gets no call") {
            val r = Rig()
            val me = r.listener(5, 5)
            r.tick(listOf(me), listOf(r.source(1, 8, 5)))
            r.now += 3000
            r.planner.plan(session = session, listeners = listOf(me), sources = listOf(r.source(1, 20, 20)), hold = setOf("L")) shouldBe
                emptyList()
            r.planner.believedCount(session = session, listener = "L") shouldBe 1
        }
    })
