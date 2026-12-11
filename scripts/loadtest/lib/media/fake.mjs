// An in-process stand-in for the media layer, used by the tests, the dry run and the selftest. It models just enough of LiveKit:
// who is "connected" (the fake server's poller looks at that), table rooms, rotation notices and "a microphone is heard" with an
// injectable delay. It opens no socket at all.

const FAKE_HEAR = 4.0;
const FAKE_KEEP = 5.0;
const FAKE_TARGET = 6;

/**
 * The server's side of proximity audio, as far as the tool can see it: who gets subscribed to whom, with a delay. A stand-in for the real
 * coordinator, used by dry runs and selftests only. Switches for tests: `failRate` (every k-th subscription is never made), `rateLimit429` (every
 * third subscription is delayed by two seconds), `neverUnsubscribe`, `overSubscribe` (reach 6.5 tiles and no cap).
 */
export class FakeProximityWorld {
  #clock;
  #o;
  members = new Map(); // identity -> {session, pos|null, mic, connected}
  subs = new Map(); // listener identity -> Set<speaker identity>
  #pending = new Set();
  #attempts = 0;
  constructor({ clock, options = {} }) {
    this.#clock = clock;
    this.#o = { subscribeDelayMs: 300, unsubscribeDelayMs: 1500, audibleDelayMs: 20, failRate: 0, rateLimit429: false, neverUnsubscribe: false, overSubscribe: false, ...options };
  }
  #m(identity) {
    let m = this.members.get(identity);
    if (!m) {
      m = { session: null, pos: null, mic: false, connected: false };
      this.members.set(identity, m);
    }
    return m;
  }
  setPosition(identity, x, y) {
    this.#m(identity).pos = x === null ? null : { x, y };
    this.evaluate();
  }
  join(identity, session) {
    const m = this.#m(identity);
    m.session = session;
    m.connected = true;
    this.evaluate();
  }
  leave(identity) {
    const m = this.members.get(identity);
    if (!m) return;
    m.connected = false;
    m.mic = false;
    m.session = null;
    this.subs.delete(identity);
    this.evaluate();
  }
  setMic(identity, on) {
    this.#m(identity).mic = !!on;
    this.evaluate();
  }
  #d(a, b) {
    return a.pos && b.pos ? Math.hypot(a.pos.x - b.pos.x, a.pos.y - b.pos.y) : Infinity;
  }
  /** Looks at every ordered pair and schedules what the server would do. */
  evaluate() {
    const reach = this.#o.overSubscribe ? 6.5 : FAKE_HEAR;
    const keepR = this.#o.overSubscribe ? 6.5 : FAKE_KEEP;
    for (const [l, lm] of this.members) {
      if (!lm.connected) continue;
      for (const [s, sm] of this.members) {
        if (l === s) continue;
        const key = `${l}|${s}`;
        const have = this.subs.get(l)?.has(s) ?? false;
        const d = this.#d(lm, sm);
        const gone = !sm.connected || !sm.mic || !sm.pos;
        if (!have && !this.#pending.has(key) && sm.connected && sm.mic && d <= reach && (this.#o.overSubscribe || (this.subs.get(l)?.size ?? 0) < FAKE_TARGET)) {
          this.#attempts += 1;
          if (this.#o.failRate > 0 && this.#attempts % Math.max(1, Math.round(1 / this.#o.failRate)) === 0) continue; // never made
          const extra = this.#o.rateLimit429 && this.#attempts % 3 === 0 ? 2000 : 0;
          this.#later(key, this.#o.subscribeDelayMs + extra, () => this.#subscribe(l, s, reach));
        } else if (have && !this.#pending.has(key) && !this.#o.neverUnsubscribe && (gone || d > keepR)) {
          this.#later(key, gone ? 300 : this.#o.unsubscribeDelayMs, () => this.#unsubscribe(l, s, keepR));
        }
      }
    }
  }
  #later(key, ms, fn) {
    this.#pending.add(key);
    void this.#clock.sleep(ms).then(() => {
      this.#pending.delete(key);
      fn();
    });
  }
  #subscribe(l, s, reach) {
    const lm = this.members.get(l);
    const sm = this.members.get(s);
    if (!lm?.connected || !sm?.connected || !sm.mic || this.#d(lm, sm) > reach) return;
    if (!this.#o.overSubscribe && (this.subs.get(l)?.size ?? 0) >= FAKE_TARGET) return; // full by now: a pair that waits is picked up by the next evaluation
    if (!this.subs.has(l)) this.subs.set(l, new Set());
    this.subs.get(l).add(s);
    lm.session?._prox('subscribed', s);
    void this.#clock.sleep(this.#o.audibleDelayMs).then(() => this.members.get(l)?.session?._prox('audible', s));
  }
  #unsubscribe(l, s, keepR) {
    const lm = this.members.get(l);
    const sm = this.members.get(s);
    const gone = !sm?.connected || !sm.mic || !sm.pos;
    if (!this.subs.get(l)?.has(s)) return;
    if (!gone && lm && sm && this.#d(lm, sm) <= keepR) return; // came back meanwhile
    this.subs.get(l).delete(s);
    lm?.session?._prox('unsubscribed', s);
    this.evaluate();
  }
  /** Test aid: the identities `listener` is subscribed to right now. */
  subscribedOf(listener) {
    return [...(this.subs.get(listener) ?? [])];
  }
}

export class FakeMediaHub {
  #proximity = null;
  /** The proximity world of this hub (created on first use with the run's clock; the fake server and the fake media share it). */
  proximityWorld(clock, options) {
    this.#proximity ??= new FakeProximityWorld({ clock, options });
    return this.#proximity;
  }
  connected = new Set(); // identities with a plenum connection
  rooms = new Map(); // table room name -> Set<session>
  sessions = new Map(); // identity -> session
  isConnected(identity) {
    return this.connected.has(identity);
  }
  /** The server rotated a table room: the member is thrown out of it and has to ask for a new token. */
  notifyRotation(identity) {
    this.sessions.get(identity)?._rotated();
  }
}

export function createFakeMedia({ hub, clock, connectDelayMs = 0, audibleDelayMs = 20, dataDelayMs = 5, proximity: proximityOptions } = {}) {
  const proxCallbacks = [];
  let proxIdentity = null;
  const audible = [];
  const dataCallbacks = [];
  const disconnected = [];
  let identity = null;
  let tableRoom = null;
  let mic = false;
  // delays are in the milliseconds of the run's clock (virtual in a dry run)
  const delay = (ms) => (ms > 0 ? clock.sleep(ms) : Promise.resolve());

  const session = {
    isReal: false,
    async connect(join) {
      await delay(connectDelayMs);
      identity = join.identity;
      hub.connected.add(identity);
      hub.sessions.set(identity, session);
    },
    async connectTable(tokenDto) {
      await delay(connectDelayMs);
      await session.disconnectTable();
      tableRoom = tokenDto.join.livekitRoomName;
      if (!hub.rooms.has(tableRoom)) hub.rooms.set(tableRoom, new Set());
      hub.rooms.get(tableRoom).add(session);
    },
    async connectProximity(_tokenDto, { identity } = {}) {
      await delay(connectDelayMs);
      proxIdentity = identity ?? null;
      if (proxIdentity) hub.proximityWorld(clock, proximityOptions).join(proxIdentity, session);
    },
    async disconnectProximity() {
      if (proxIdentity) hub.proximityWorld(clock, proximityOptions).leave(proxIdentity);
      proxIdentity = null;
    },
    async setProximityMic(on) {
      if (proxIdentity) hub.proximityWorld(clock, proximityOptions).setMic(proxIdentity, on);
    },
    onProximity(cb) {
      proxCallbacks.push(cb);
    },
    _prox(type, identity) {
      for (const cb of proxCallbacks) cb({ type, identity });
    },
    async disconnectTable() {
      mic = false;
      if (tableRoom) hub.rooms.get(tableRoom)?.delete(session);
      tableRoom = null;
    },
    async setMic(on) {
      mic = on;
      if (!on || !tableRoom) return;
      for (const other of hub.rooms.get(tableRoom) ?? []) {
        if (other !== session) void delay(audibleDelayMs).then(() => other._heard(identity));
      }
    },
    /** Like LiveKit: a data packet goes to everybody else on the plenum connection, never back to the sender. */
    async publishData(topic, bytes) {
      for (const other of hub.sessions.values()) {
        if (other !== session) void delay(dataDelayMs).then(() => other._data({ topic, bytes }));
      }
    },
    onData(cb) {
      dataCallbacks.push(cb);
    },
    onAudible(cb) {
      audible.push(cb);
    },
    onDisconnect(cb) {
      disconnected.push(cb);
    },
    async close() {
      await session.disconnectProximity();
      await session.disconnectTable();
      if (identity) {
        hub.connected.delete(identity);
        hub.sessions.delete(identity);
      }
    },
    _data(packet) {
      for (const cb of dataCallbacks) cb(packet);
    },
    _heard(speakerIdentity) {
      if (tableRoom) for (const cb of audible) cb({ speakerIdentity });
    },
    _rotated() {
      if (!tableRoom) return;
      hub.rooms.get(tableRoom)?.delete(session);
      tableRoom = null;
      for (const cb of disconnected) cb('table', 'rotation');
    },
    get micOn() {
      return mic;
    },
  };
  return session;
}
