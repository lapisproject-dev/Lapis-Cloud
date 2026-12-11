// Scenario P (proximity audio): the measuring side. The tool walks the participants and knows where everybody stands; the server decides who is
// subscribed to whom; this module compares the two and turns the difference into numbers.
//
// RAM ONLY. Positions, pairs and identities live in this object while the run lasts and are never written: the recorder gets event names with the
// LISTENER's index and a duration, nothing else (no coordinates, no speaker, no pair, no LiveKit identity, no room name). A static test pins that.
// No static import of @livekit/rtc-node here (CI never installs it).

/** Mirrors of the product constants (EncounterProximity.kt). The tool measures against the PRODUCT's promise, so they are deliberately copied. */
export const HEAR_TILES = 4.0;
export const KEEP_TILES = 5.0;
export const LINGER_MS = 1500;
/** Extra time granted to the server before staying subscribed outside the keep radius counts as over-reach (backoff, call latency). */
export const OVERREACH_TOLERANCE_MS = 3000;
export const MAX_SOURCES = 8;
/** A listener that already holds this many sources normally takes no further one (only a clearly nearer one displaces): waiting is not a miss. */
export const TARGET_SOURCES = 6;
/** In reach with the microphone on, but not subscribed for this long (and below the cap): a missed subscription. */
export const MISSED_AFTER_MS = 10_000;
/** A person who sat down at a table must vanish from the listeners' subscriptions within this time. */
export const TABLE_REMOVAL_TOLERANCE_MS = 5000;

const distance = (a, b) => Math.hypot(a.x - b.x, a.y - b.y);

export class ProximityTracker {
  #clock;
  #recorder;
  #people = new Map(); // idx -> {identity, relay, pos|null, mic, connected}
  #byIdentity = new Map(); // identity -> idx
  #pairs = new Map(); // `${listener}|${speaker}` -> state
  #subCount = new Map(); // listener idx -> number of current subscriptions

  constructor({ clock, recorder }) {
    this.#clock = clock;
    this.#recorder = recorder;
  }

  /** `identity` is the LiveKit identity the participant has in the proximity room (the one of its join answer). Kept in memory only. */
  register(idx, identity, relay) {
    const old = this.#people.get(idx);
    if (old) this.#byIdentity.delete(old.identity);
    this.#people.set(idx, { identity, relay: !!relay, pos: null, mic: false, connected: false });
    this.#byIdentity.set(identity, idx);
  }
  #p(idx) {
    return this.#people.get(idx);
  }
  setPosition(idx, x, y) {
    const p = this.#p(idx);
    if (p) p.pos = x === null ? null : { x, y };
    this.tick(); // the clock of a pair starts at the moment the tool learns of the move, not up to half a second later
  }
  setMic(idx, on) {
    const p = this.#p(idx);
    if (p) p.mic = !!on;
    this.tick();
  }
  setConnected(idx, on) {
    const p = this.#p(idx);
    if (!p) return;
    p.connected = !!on;
    if (!on) {
      // A disconnected listener holds no subscriptions any more (the server forgets them with the connection), and nobody can be missed meanwhile.
      for (const [key, st] of this.#pairs) {
        if (key.startsWith(`${idx}|`)) Object.assign(st, { subscribed: false, inReachSince: null, subMeasured: false, audibleMeasured: false, outsideSince: null, overreachMarked: false, missedMarked: false, removalSince: null });
      }
      this.#subCount.set(idx, 0);
    }
    this.tick();
  }
  /** The person left the map for a table (the server acknowledged it): every subscription to it must go. */
  leftMapForTable(idx) {
    const now = this.#clock.now();
    this.setPosition(idx, null, null);
    this.setMic(idx, false);
    for (const [key, st] of this.#pairs) if (key.endsWith(`|${idx}`) && st.subscribed) st.removalSince ??= now;
  }

  #pair(l, s) {
    const key = `${l}|${s}`;
    let st = this.#pairs.get(key);
    if (!st) {
      st = { subscribed: false, inReachSince: null, subMeasured: false, audibleMeasured: false, outsideSince: null, overreachMarked: false, missedMarked: false, removalSince: null };
      this.#pairs.set(key, st);
    }
    return st;
  }
  #kind(base, listener) {
    return this.#p(listener)?.relay ? `${base}_relay` : base;
  }
  #change() {
    this.#recorder.proxChange();
  }

  onSubscribed(listener, speakerIdentity) {
    const s = this.#byIdentity.get(speakerIdentity);
    if (s === undefined || !this.#p(listener)) return void this.#recorder.mark('prox_unknown_source', listener);
    const st = this.#pair(listener, s);
    if (st.subscribed) return;
    st.subscribed = true;
    const n = (this.#subCount.get(listener) ?? 0) + 1;
    this.#subCount.set(listener, n);
    if (n > MAX_SOURCES) this.#recorder.mark('prox_cap', listener, n);
    if (!st.subMeasured && st.inReachSince !== null) {
      st.subMeasured = true;
      this.#recorder.mark(this.#kind('prox_subscribe', listener), listener, this.#clock.now() - st.inReachSince);
    }
    this.#change();
  }

  onAudible(listener, speakerIdentity) {
    const s = this.#byIdentity.get(speakerIdentity);
    if (s === undefined || !this.#p(listener)) return;
    const st = this.#pair(listener, s);
    if (!st.audibleMeasured && st.inReachSince !== null) {
      st.audibleMeasured = true;
      this.#recorder.mark(this.#kind('prox_audible', listener), listener, this.#clock.now() - st.inReachSince);
    }
  }

  onUnsubscribed(listener, speakerIdentity) {
    const s = this.#byIdentity.get(speakerIdentity);
    if (s === undefined || !this.#p(listener)) return;
    const st = this.#pair(listener, s);
    if (!st.subscribed) return;
    const now = this.#clock.now();
    if (st.removalSince !== null) this.#recorder.mark(this.#kind('prox_table_removal', listener), listener, now - st.removalSince);
    else if (st.outsideSince !== null) this.#recorder.mark(this.#kind('prox_unsubscribe', listener), listener, now - st.outsideSince);
    st.subscribed = false;
    st.subMeasured = false;
    st.audibleMeasured = false;
    st.outsideSince = null;
    st.removalSince = null;
    st.overreachMarked = false;
    st.inReachSince = null; // a new episode starts at the next tick if the pair is still in reach
    this.#subCount.set(listener, Math.max(0, (this.#subCount.get(listener) ?? 1) - 1));
    this.#change();
  }

  /** Compares the planned world with the observed subscriptions. Call it a few times per second. */
  tick() {
    const now = this.#clock.now();
    for (const [l, lp] of this.#people) {
      for (const [s, sp] of this.#people) {
        if (l === s) continue;
        const st = this.#pair(l, s);
        // table removal that the server did not deliver in time
        if (st.removalSince !== null && st.subscribed && !st.overreachMarked && now - st.removalSince > TABLE_REMOVAL_TOLERANCE_MS) {
          st.overreachMarked = true;
          this.#recorder.mark('prox_overreach', l);
        }
        const placed = lp.pos && sp.pos && lp.connected;
        if (!placed) {
          if (!st.subscribed) this.#resetEpisode(st);
          continue;
        }
        const d = distance(lp.pos, sp.pos);
        const speaking = sp.mic && sp.connected;
        if (d <= HEAR_TILES && speaking) {
          st.outsideSince = null;
          // A full listener (target number of sources) normally takes no further one: the clock of a pair that has to wait for a free slot starts then.
          if (!st.subscribed && (this.#subCount.get(l) ?? 0) >= TARGET_SOURCES) {
            st.inReachSince = null;
            continue;
          }
          st.inReachSince ??= now;
          if (!st.subscribed && !st.missedMarked && now - st.inReachSince >= MISSED_AFTER_MS) {
            st.missedMarked = true;
            this.#recorder.mark('prox_missed', l);
          }
        } else if (d > KEEP_TILES) {
          st.inReachSince = null;
          st.missedMarked = false;
          if (st.subscribed) {
            st.outsideSince ??= now;
            if (!st.overreachMarked && now - st.outsideSince > LINGER_MS + OVERREACH_TOLERANCE_MS) {
              st.overreachMarked = true;
              this.#recorder.mark('prox_overreach', l);
            }
          }
        } else {
          st.outsideSince = null; // inside the hysteresis band: keeping the subscription is right
          if (!speaking) this.#resetEpisode(st);
        }
        if (!speaking && !st.subscribed) this.#resetEpisode(st);
      }
    }
  }
  #resetEpisode(st) {
    st.inReachSince = null;
    st.subMeasured = false;
    st.audibleMeasured = false;
    st.missedMarked = false;
  }

  /** Number of subscriptions the listener holds right now (test aid). */
  subscriptionsOf(listener) {
    return this.#subCount.get(listener) ?? 0;
  }
}
