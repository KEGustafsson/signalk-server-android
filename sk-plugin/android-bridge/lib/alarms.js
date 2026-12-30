// SPDX-License-Identifier: EUPL-1.2
"use strict";

/**
 * The boat's alarms for the phone (docs/PLAN.md §7.1, alarms in): the server's notifications at or
 * above a level (alarm, by default), as one list the app is sent whenever it changes, so the phone
 * can ring and wake its screen for an anchor alarm, which no webapp can do. Silence on the phone
 * comes back as `silence(id)` and is done through the server's own notification API, as its admin
 * UI and every other client do it, so the alarm goes quiet everywhere at once.
 *
 * signalk-server 2.x manages notifications (unless its `manageNotifications` setting is off): each
 * one carries an `id` and a `status` (silenced, acknowledged, and whether either may be done), and
 * an emergency cannot be silenced, only acknowledged. So the phone is offered what the server
 * allows: `silence` while it may be silenced, else `acknowledge` while it may be acknowledged,
 * else nothing, and then the phone's Silence quiets the phone alone. A notification the server does
 * not manage (no id) is the same: nothing is written for it, since a delta of this plugin's own on
 * that path would stay behind as a second source after the alarm's own source went back to normal.
 *
 * The action is the alarm's own, from its id and status, whether or not this server has the API to
 * do it: one that came from the boat's main server in satellite mode (lib/satellite.js) is done
 * there, so the phone must be offered it, and its Silence must come back, even where this server
 * manages no notifications of its own. Here it is then done only when the API is there.
 */

/** Signal K's notification states, by rank; normal and nominal are no alarm. */
const RANK = { nominal: 0, normal: 0, alert: 1, warn: 2, alarm: 3, emergency: 4 };
/** The levels a phone may be woken from (the plugin's setting). */
const LEVELS = ["warn", "alarm", "emergency"];
/** More than this is not a boat's alarms but a broken source; the most urgent are kept. */
const MAX_ALARMS = 32;
const MAX_MESSAGE = 200;
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
/**
 * A notification's path, as the server takes it: whatever its parts are named (a vessel's URN, a
 * sensor called "fridge 1" or "jääkaappi"), since an alarm that rings on the server must not be
 * missing on the phone.
 */
const PATH = /^notifications(\.[^.\u0000-\u001f\u007f]+)+$/;
const MAX_PATH = 256;

/** The rank of a state, 0 for one that is no alarm or not a state at all. */
function rank(state) {
  return Object.hasOwn(RANK, state) ? RANK[state] : 0;
}

/**
 * The alarms: `update(path, value)` for every notification delta, `resend()` once the phone is
 * connected, `silence(id)` for the phone's Silence. `send(msg)` gives the phone a message, `api` is
 * the server's notification API (`app.notifications`; null where there is none), `level` the
 * lowest state the phone hears of. `main(path, value)` is what the boat's main server says of the
 * alarm there, undefined when none is followed (lib/satellite.js, says).
 */
class Alarms {
  constructor({ send, api = null, level = "alarm", main = () => undefined, debug = () => {} }) {
    this.send = send;
    this.main = main;
    this.api = api && typeof api.silence === "function" && typeof api.acknowledge === "function" ? api : null;
    this.level = LEVELS.includes(level) ? level : "alarm";
    this.debug = debug;
    this.byPath = new Map();
    this.told = null;
    /** Whether this run has told the phone of an alarm; until it has, an empty list is not sent. */
    this.toldAny = false;
  }

  /** A notification's value at `path`: an alarm at or above the level is kept, anything else let go. */
  update(path, value) {
    if (typeof path !== "string" || path.length > MAX_PATH || !PATH.test(path)) return;
    if (value !== null && typeof value === "object" && rank(value.state) >= rank(this.level)) {
      this.byPath.set(path, value);
    } else {
      this.byPath.delete(path);
    }
    this.publish();
  }

  /** The list as the phone is sent it: the most urgent first, then by path. */
  list() {
    return [...this.byPath.entries()]
      .map(([path, value]) => {
        const main = this.main(path, value);
        return {
          id: idOf(path, value),
          path,
          state: value.state,
          message: text(value.message, MAX_MESSAGE),
          sound: wantsSound(value),
          action: this.actionOf(value),
          ...(main === undefined ? {} : { main }),
        };
      })
      .sort((a, b) => rank(b.state) - rank(a.state) || (a.path < b.path ? -1 : a.path > b.path ? 1 : 0))
      .slice(0, MAX_ALARMS);
  }

  /** The phone has just connected: it hears the list, which is otherwise sent on change only. */
  resend() {
    this.told = null;
    this.publish();
  }

  /**
   * The phone's Silence for the alarm `id`: silenced or acknowledged through the server, `asked`
   * being the one the owner was shown. An alarm that offers the other by now has changed since
   * (an emergency is acknowledged, not silenced), and is left for the owner to see. Returns the alarm's action (`silence`, `acknowledge`) whether or not this server could
   * do it, since the boat's main server may still (index.js); null when it does not offer it.
   */
  silence(id, asked) {
    for (const [path, value] of this.byPath) {
      if (idOf(path, value) !== id) continue;
      const action = this.actionOf(value);
      if (action === null || action !== asked) return null;
      // Nothing to do it with here: the boat's main server may still do it (index.js).
      if (!this.api) return action;
      try {
        this.api[action](value.id);
        return action;
      } catch (err) {
        // Silenced elsewhere in the meantime, or gone: the server's next delta says how it stands.
        // signalk-server with manageNotifications off has the API, and it throws.
        this.debug(`could not ${action} ${path}: ${err.message}`);
        return action;
      }
    }
    return null;
  }

  /** The alarm the phone knows as `id`, its path and its value; null for none it was told of. */
  find(id) {
    for (const [path, value] of this.byPath) if (idOf(path, value) === id) return { path, value };
    return null;
  }

  /** What the server allows done to `value` from here: `silence`, `acknowledge` or null. */
  actionOf(value) {
    if (typeof value.id !== "string" || !UUID.test(value.id)) return null;
    const status = value.status !== null && typeof value.status === "object" ? value.status : {};
    if (value.state !== "emergency" && status.canSilence !== false && !status.silenced && !status.acknowledged) return "silence";
    if (status.canAcknowledge !== false && !status.acknowledged) return "acknowledge";
    return null;
  }

  /**
   * The list to the phone when it changed. An empty one only once this run has sent an alarm: a
   * plugin just started (a server restart) knows nothing yet, since the alarm's own source raises
   * it again only a moment later, and an empty list then would end on the phone an alarm that is
   * still on and ring it a second time. The phone keeps what it has for a while after the plugin
   * goes, and lets it go itself when nobody tells it otherwise.
   */
  publish() {
    const msg = { t: "alarms", list: this.list() };
    if (msg.list.length === 0 && !this.toldAny) return;
    const line = JSON.stringify(msg);
    if (line === this.told) return;
    this.told = line;
    if (msg.list.length > 0) this.toldAny = true;
    this.send(msg);
  }
}

/** Whether a notification wants to be heard. One without a method says nothing about how to alert: an alarm rings. */
function wantsSound(value) {
  return !Array.isArray(value.method) || value.method.includes("sound");
}

/** The id the phone knows an alarm by: the server's, or its path when the server gives none. */
function idOf(path, value) {
  return typeof value.id === "string" && UUID.test(value.id) ? value.id : path;
}

/** A string for the phone's screen: no control characters, at most `max` long. */
function text(value, max) {
  if (typeof value !== "string") return "";
  return value.replace(/[\u0000-\u001f\u007f]/g, " ").replace(/\s+/g, " ").trim().slice(0, max);
}

module.exports = { Alarms, LEVELS, MAX_ALARMS, rank, wantsSound };
