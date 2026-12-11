import { dryRun, tmp } from './helpers.mjs';
import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync, readdirSync } from 'node:fs';
import { join } from 'node:path';
import { ProximityTracker, HEAR_TILES, KEEP_TILES, MAX_SOURCES, TARGET_SOURCES, MISSED_AFTER_MS } from '../lib/proximity.mjs';
import { Recorder, evaluateProximityGate, PROXIMITY_GATE } from '../lib/metrics.mjs';
import { FakeMediaHub, FakeProximityWorld } from '../lib/media/fake.mjs';
import { buildPlan, estimatePlan } from '../lib/scenarios.mjs';
import { parseConfig } from '../lib/config.mjs';
import { GuardError, FORBIDDEN_METHODS } from '../lib/guard.mjs';
import { KiluaClient } from '../lib/kilua.mjs';
import { CookieJar } from '../lib/http.mjs';
import { VirtualClock } from '../lib/scheduler.mjs';

const P_ARGS = ['--scenario', 'P', '--participants', '20', '--max-rps', '30', '--step-rate', '1'];

function rig() {
  const clock = { t: 0, now() { return this.t; } };
  const recorder = new Recorder({ clock });
  const tracker = new ProximityTracker({ clock, recorder });
  const ev = (name) => recorder.events.filter((e) => e.event === name);
  const place = (idx, x, y, { mic = true } = {}) => {
    if (!tracker.has?.(idx)) tracker.register(idx, `id-${idx}`, false);
    tracker.setConnected(idx, true);
    tracker.setPosition(idx, x, y);
    tracker.setMic(idx, mic);
  };
  return { clock, recorder, tracker, ev, place };
}

test('tracker: subscribe and audible latency run from the moment a speaker comes into reach', () => {
  const { clock, tracker, ev, place } = rig();
  place(1, 0, 0, { mic: false });
  place(2, 20, 0);
  clock.t = 1000;
  tracker.setPosition(2, 3, 0); // 3 tiles: in reach
  clock.t = 1400;
  tracker.onSubscribed(1, 'id-2');
  clock.t = 1500;
  tracker.onAudible(1, 'id-2');
  assert.deepEqual(ev('prox_subscribe').map((e) => e.value), [400]);
  assert.deepEqual(ev('prox_audible').map((e) => e.value), [500]);
  assert.equal(ev('prox_subscribe')[0].p, 1, 'the event carries only the listener index');
});

test('tracker: unsubscribe latency runs from leaving the keep radius; the hysteresis band keeps the subscription without a finding', () => {
  const { clock, tracker, ev, place } = rig();
  place(1, 0, 0, { mic: false });
  place(2, 3, 0);
  tracker.onSubscribed(1, 'id-2');
  clock.t = 1000;
  tracker.setPosition(2, 4.5, 0); // inside the band: nothing happens
  clock.t = 9000;
  tracker.tick();
  assert.equal(ev('prox_overreach').length, 0);
  tracker.setPosition(2, KEEP_TILES + 1, 0);
  clock.t = 10_800;
  tracker.onUnsubscribed(1, 'id-2');
  assert.deepEqual(ev('prox_unsubscribe').map((e) => e.value), [1800]);
});

test('tracker: staying subscribed outside the keep radius beyond linger + tolerance is exactly one over-reach', () => {
  const { clock, tracker, ev, place } = rig();
  place(1, 0, 0, { mic: false });
  place(2, 3, 0);
  tracker.onSubscribed(1, 'id-2');
  tracker.setPosition(2, 9, 0);
  for (let t = 500; t <= 10_000; t += 500) {
    clock.t = t;
    tracker.tick();
  }
  assert.equal(ev('prox_overreach').length, 1);
});

test('tracker: more than the cap of simultaneous subscriptions is recorded', () => {
  const { tracker, ev, place } = rig();
  place(1, 0, 0, { mic: false });
  for (let s = 2; s <= MAX_SOURCES + 3; s++) {
    place(s, 1, 0);
    tracker.onSubscribed(1, `id-${s}`);
  }
  assert.equal(tracker.subscriptionsOf(1), MAX_SOURCES + 2);
  assert.equal(ev('prox_cap').length, 2); // the 9th and the 10th
});

test('tracker: an in-reach speaker that is not subscribed for 10 s is a miss, but not while the listener is full or disconnected', () => {
  const { clock, tracker, ev, place } = rig();
  place(1, 0, 0, { mic: false });
  place(2, 2, 0);
  for (let t = 500; t <= MISSED_AFTER_MS + 1000; t += 500) {
    clock.t = t;
    tracker.tick();
  }
  assert.equal(ev('prox_missed').length, 1);

  const full = rig();
  full.place(1, 0, 0, { mic: false });
  for (let s = 2; s < 2 + TARGET_SOURCES; s++) {
    full.place(s, 1, 0);
    full.tracker.onSubscribed(1, `id-${s}`);
  }
  full.place(20, 2, 0);
  for (let t = 500; t <= 30_000; t += 500) {
    full.clock.t = t;
    full.tracker.tick();
  }
  assert.equal(full.ev('prox_missed').filter((e) => e.p === 1).length, 0, 'a listener at its target number of sources is not "missing" a further one');
});

test('tracker: a person who sat down at a table must vanish from the subscriptions, and how long that took is measured', () => {
  const { clock, tracker, ev, place } = rig();
  place(1, 0, 0, { mic: false });
  place(2, 2, 0);
  tracker.onSubscribed(1, 'id-2');
  clock.t = 5000;
  tracker.leftMapForTable(2);
  clock.t = 5300;
  tracker.onUnsubscribed(1, 'id-2');
  assert.deepEqual(ev('prox_table_removal').map((e) => e.value), [300]);

  const late = rig();
  late.place(1, 0, 0, { mic: false });
  late.place(2, 2, 0);
  late.tracker.onSubscribed(1, 'id-2');
  late.clock.t = 1000;
  late.tracker.leftMapForTable(2);
  for (let t = 1500; t <= 8000; t += 500) {
    late.clock.t = t;
    late.tracker.tick();
  }
  assert.equal(late.ev('prox_overreach').length, 1, 'still subscribed 5 s after the table was joined');
});

test('tracker: a disconnected listener forgets its subscriptions (no stale over-reach after a reconnect)', () => {
  const { clock, tracker, ev, place } = rig();
  place(1, 0, 0, { mic: false });
  place(2, 2, 0);
  tracker.onSubscribed(1, 'id-2');
  tracker.setConnected(1, false);
  assert.equal(tracker.subscriptionsOf(1), 0);
  tracker.setPosition(2, 30, 0);
  for (let t = 500; t <= 10_000; t += 500) {
    clock.t = t;
    tracker.tick();
  }
  assert.equal(ev('prox_overreach').length, 0);
});

test('gate: with --relay-share 0 the relay class (no samples by design) is skipped, not insufficient; direct still counts', () => {
  const stats = (count, p95) => ({ count, p50: p95, p95, p99: p95, max: p95 });
  const klass = (n, p95) => ({ subscribeMs: stats(n, p95), audibleMs: stats(n, p95), unsubscribeMs: stats(n, 100), tableAssignMs: stats(n, p95), tableRemovalMs: stats(n, 100) });
  const noRelay = { direct: klass(200, 1000), relay: klass(0, null), overreach: 0, capExceeded: 0, missed: 0 };
  assert.equal(evaluateProximityGate(noRelay).verdict, 'insufficient', 'without the share the empty class still blocks a verdict');
  const judged = evaluateProximityGate(noRelay, { relayShare: 0 });
  assert.equal(judged.verdict, 'pass');
  assert.equal(judged.checks.some((c) => c.class === 'relay'), false);
  assert.match(judged.notes.join(' '), /relay class skipped/);
  assert.equal(evaluateProximityGate({ ...noRelay, direct: klass(200, 3500) }, { relayShare: 0 }).verdict, 'fail', 'direct is still judged');
  assert.equal(evaluateProximityGate({ ...noRelay, direct: klass(5, 1000) }, { relayShare: 0 }).verdict, 'insufficient');
});

test('a dry run with --relay-share 0 writes a gate that skips the relay class', async () => {
  const { result } = await dryRun({ args: [...P_ARGS, '--relay-share', '0'] });
  const gate = result.summary.proximityGate;
  assert.equal(gate.checks.some((c) => c.class === 'relay'), false);
  assert.match(gate.notes.join(' '), /relay class skipped/);
});

test('tracker: an unknown source is counted, never guessed', () => {
  const { tracker, ev, place } = rig();
  place(1, 0, 0, { mic: false });
  tracker.onSubscribed(1, 'somebody-else');
  assert.equal(ev('prox_unknown_source').length, 1);
});

test('gate: thresholds, insufficient samples and the dry-run notice', () => {
  const stats = (count, p95) => ({ count, p50: p95, p95, p99: p95, max: p95 });
  const klass = (n, p95) => ({ subscribeMs: stats(n, p95), audibleMs: stats(n, p95), unsubscribeMs: stats(n, 100), tableAssignMs: stats(n, p95), tableRemovalMs: stats(n, 100) });
  const base = (over = {}) => ({ direct: klass(200, 1000), relay: klass(200, 1000), overreach: 0, capExceeded: 0, missed: 0, ...over });
  assert.equal(evaluateProximityGate(base(), { unexpectedErrorRate: 0 }).verdict, 'pass');
  assert.equal(evaluateProximityGate(base({ direct: klass(200, 3000) })).verdict, 'fail', 'the limit itself is already too slow');
  assert.equal(evaluateProximityGate(base({ relay: klass(200, 3500) })).verdict, 'pass', 'relay may take up to 4 s');
  assert.equal(evaluateProximityGate(base({ relay: klass(200, 4000) })).verdict, 'fail');
  assert.equal(evaluateProximityGate(base({ overreach: 1 })).verdict, 'fail');
  assert.equal(evaluateProximityGate(base({ capExceeded: 1 })).verdict, 'fail');
  assert.equal(evaluateProximityGate(base(), { unexpectedErrorRate: 0.01 }).verdict, 'fail');
  assert.equal(evaluateProximityGate(base({ relay: klass(PROXIMITY_GATE.minEvents - 1, 100) })).verdict, 'insufficient');
  assert.equal(evaluateProximityGate(base({ relay: klass(5, 99_999) })).verdict, 'insufficient', 'five samples prove nothing, not even a failure');
  assert.match(evaluateProximityGate(base(), { dryRun: true }).notes.join(' '), /says nothing about the system/);
});

test('fake world: subscribes after the delay within reach, drops after the linger beyond the keep radius, respects the cap', async () => {
  const clock = new VirtualClock();
  const world = new FakeProximityWorld({ clock });
  const heard = [];
  const session = (id) => ({ _prox: (type, who) => heard.push([id, type, who]) });
  world.join('L', session('L'));
  world.join('S', session('S'));
  world.setPosition('L', 0, 0);
  world.setPosition('S', 3, 0);
  world.setMic('S', true);
  await clock.sleep(1000);
  assert.deepEqual(world.subscribedOf('L'), ['S']);
  assert.ok(heard.some((h) => h[1] === 'subscribed') && heard.some((h) => h[1] === 'audible'));
  world.setPosition('S', 9, 0);
  await clock.sleep(1000);
  assert.deepEqual(world.subscribedOf('L'), ['S'], 'still lingering');
  await clock.sleep(1000);
  assert.deepEqual(world.subscribedOf('L'), []);
  // a crowd: never more than the target number
  for (let i = 0; i < 12; i++) {
    world.join(`C${i}`, session(`C${i}`));
    world.setPosition(`C${i}`, 1, i % 3);
    world.setMic(`C${i}`, true);
  }
  await clock.sleep(5000);
  assert.ok(world.subscribedOf('L').length <= 6);
});

test('scenario P: the plan has the steps of the proximity run, the estimate is honest about its limits, and an over-hungry plan is refused', () => {
  const cfg = parseConfig(['plan', ...P_ARGS], {});
  const plan = buildPlan('P', cfg);
  const ops = new Set(plan.map((s) => s.op));
  for (const op of ['enter', 'mapEnter', 'proxJoin', 'proxMicOn', 'step', 'proxMicOff', 'mapLeave', 'leave']) assert.ok(ops.has(op), op);
  const estimate = estimatePlan('P', cfg);
  assert.equal(estimate.exceedsServerLimit, false);
  assert.equal(estimate.proximity.estimate, true);
  assert.equal(estimate.proximity.exceedsRunRps, false);
  assert.ok(estimate.proximity.totalRpsPeak <= 30);
  const hungry = estimatePlan('P', parseConfig(['plan', '--scenario', 'P', '--participants', '40', '--step-rate', '4'], {}));
  assert.equal(hungry.proximity.exceedsRunRps, true);
  assert.throws(() => buildPlan('P', parseConfig(['plan', '--scenario', 'P', '--participants', '40', '--duration-min', '2'], {})), GuardError);
});

test('scenario P runs end to end against the fake: fills the proximity block, stays inside every limit, leaves the room empty and never switches the function', async () => {
  const { result, fake, dir } = await dryRun({ args: P_ARGS });
  const s = result.summary;
  assert.equal(result.exitCode, 0);
  assert.equal(s.unexpectedErrors, 0, JSON.stringify(s.perMethod));
  assert.deepEqual(fake.stats.rejected, {}, 'the server never had to throttle a participant');
  assert.equal(fake.stats.setProximityAudioCalls, 0);
  assert.ok(s.proximity.direct.subscribeMs.count > 50, 'listeners got subscribed');
  assert.ok(s.proximity.direct.unsubscribeMs.count > 20);
  assert.ok(s.proximity.direct.tableRemovalMs.count > 0, 'somebody sat down at a table');
  assert.equal(s.proximity.overreach, 0);
  assert.equal(s.proximity.capExceeded, 0);
  assert.equal(s.proximityGate.verdict === 'fail', false);
  assert.match(s.proximityGate.notes.join(' '), /dry run/);
  assert.equal(fake.presentCount(), 0);
  assert.equal(fake.openSessions(), 0);
  assert.equal(readdirSync(dir).includes('events.csv'), true);
});

test('scenario P with a fake that never unsubscribes, over-subscribes or fails shows exactly that', async () => {
  const stuck = await dryRun({ args: P_ARGS, fake: { proximityOptions: { neverUnsubscribe: true } }, mediaFakeOptions: { proximity: { neverUnsubscribe: true } } });
  assert.ok(stuck.result.summary.proximity.overreach > 0, 'a server that never lets go is caught');
  assert.equal(stuck.result.summary.proximityGate.verdict, 'fail');
  const greedy = await dryRun({ args: P_ARGS, fake: { proximityOptions: { overSubscribe: true } }, mediaFakeOptions: { proximity: { overSubscribe: true } } });
  assert.ok(greedy.result.summary.proximity.capExceeded > 0 || greedy.result.summary.proximity.overreach > 0, 'a server that subscribes too much is caught');
  const flaky = await dryRun({ args: P_ARGS, fake: { proximityOptions: { failRate: 0.2 } }, mediaFakeOptions: { proximity: { failRate: 0.2 } } });
  assert.ok(flaky.result.summary.proximity.missed > 0, 'subscriptions that never happen are counted as misses');
  const slow = await dryRun({ args: P_ARGS, fake: { proximityOptions: { rateLimit429: true } }, mediaFakeOptions: { proximity: { rateLimit429: true } } });
  const p95 = slow.result.summary.proximity.direct.subscribeMs.p95;
  assert.ok(p95 >= 2000, `a delayed server shows in the latency (p95 ${p95})`);
});

test('scenario P with the function switched off: the tool says so and does not switch it on', async () => {
  const { result, fake } = await dryRun({ args: P_ARGS, fake: { proximityActive: false } });
  assert.ok(result.summary.proximity.stateOff > 0);
  assert.equal(fake.stats.setProximityAudioCalls, 0);
  assert.equal(result.summary.proximity.direct.subscribeMs.count, 0);
});

test('scenario P refuses what cannot give a meaningful result: shards, no media, too many requests per second', async () => {
  await assert.rejects(dryRun({ args: [...P_ARGS, '--shard', '1/2'] }), (e) => e instanceof GuardError && e.code === 'proximity-single-process');
  await assert.rejects(dryRun({ args: [...P_ARGS, '--media', 'none'] }), (e) => e instanceof GuardError && e.code === 'proximity-media');
  await assert.rejects(dryRun({ args: ['--scenario', 'P', '--participants', '25'] }), (e) => e instanceof GuardError && e.code === 'proximity-rps');
});

test('the result files of scenario P hold no position, no pair, no identity, no token and no room name', async () => {
  const { dir, fake } = await dryRun({ args: P_ARGS });
  const text = readdirSync(dir).map((f) => readFileSync(join(dir, f), 'utf8')).join('\n');
  assert.doesNotMatch(text, /identity-\d/);
  assert.doesNotMatch(text, /PROX-/);
  assert.doesNotMatch(text, new RegExp(fake.canaries.token));
  assert.doesNotMatch(text, /enc-prox-/);
  assert.doesNotMatch(text, /[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/);
  assert.equal(readFileSync(join(dir, 'events.csv'), 'utf8').split('\n')[0], 't_ms,p,event,value_ms', 'no column for a position or a pair');
  // events of scenario P carry the listener index and a duration: three columns
  for (const line of readFileSync(join(dir, 'events.csv'), 'utf8').split('\n').filter(Boolean)) assert.equal(line.split(',').length, 4);
});

test('the call layer refuses every forbidden method before anything is sent', async () => {
  let sent = 0;
  const fetchImpl = async () => {
    sent += 1;
    return new Response('{}');
  };
  const clock = new VirtualClock();
  const kilua = new KiluaClient({ baseUrl: 'http://127.0.0.1', jar: new CookieJar(), fetchImpl, recorder: new Recorder({ clock }), participantIdx: 1 });
  for (const method of FORBIDDEN_METHODS) await assert.rejects(kilua.call(method, ['x']), (e) => e instanceof GuardError && e.code === 'forbidden-method', method);
  assert.equal(sent, 0);
  assert.ok(FORBIDDEN_METHODS.includes('setProximityAudio'));
  assert.ok(Object.isFrozen(FORBIDDEN_METHODS));
});

test('static: no file of the tool except the route table and the guard names setProximityAudio', () => {
  const root = new URL('..', import.meta.url).pathname;
  const hits = [];
  const walk = (dir) => {
    for (const entry of readdirSync(dir, { withFileTypes: true })) {
      if (entry.name === 'node_modules' || entry.name === 'results') continue;
      const full = join(dir, entry.name);
      if (entry.isDirectory()) walk(full);
      else if (/\.mjs$/.test(entry.name) && readFileSync(full, 'utf8').includes('setProximityAudio')) hits.push(full.slice(root.length));
    }
  };
  walk(root);
  // allowed: the guard (the forbidden list), the fake server (the trap for a call that must never arrive) and the tests that check both
  const allowed = new Set(['lib/guard.mjs', 'test/fake-server.mjs', 'test/proximity.test.mjs', 'test/routes.test.mjs']);
  assert.deepEqual(hits.filter((h) => !allowed.has(h)), []);
  assert.equal(readFileSync(join(root, 'lib/routes.json'), 'utf8').includes('setProximityAudio'), true);
});
