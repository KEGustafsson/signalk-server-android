// SPDX-License-Identifier: EUPL-1.2
"use strict";

/**
 * The Dock's "LAN access" switch, off (docs/PLAN.md §11): nothing in the node processes the app
 * starts listens beyond this phone. NodeRuntime loads this file into every one of them
 * (`NODE_OPTIONS=--require`), and it does nothing unless the app started the process with
 * `POCKETSK_LOOPBACK=1`, which the supervisor sets for the server while the switch is off and
 * the installer always sets for its trial run.
 *
 * signalk-server has no setting for the address it listens on: its HTTP server, its Signal K
 * over TCP (8375) and its NMEA 0183 over TCP (10110) all call `listen(port)`, which is every
 * interface, and a plugin may open listeners of its own. `listen` takes a dozen forms of
 * arguments (a port, a host, an options object, an options object inside `handle`, ...), and
 * reading them the way Node does proved a parser to keep in step with Node's: each form missed
 * was a listener left open. So the address is moved where Node has already read them all:
 * `net.Server.prototype._listen2`, which every TCP listener of an `http`, `https`, `tls`, `http2`
 * or plain `net` server goes through with the address it is about to bind (a host name already
 * looked up), and which Node keeps under that name for wrappers like this one ("to avoid breaking
 * code that wraps this method", lib/net.js, Node 22 and 24). A TCP listener whose address is not
 * a loopback one gets 127.0.0.1. One given a socket already bound (Node 24's `net.BoundSocket`, a
 * file descriptor, a handle passed in) has nothing left to move, so where it is bound is asked of
 * the socket itself, and one bound beyond the phone is closed and bound again on 127.0.0.1, at its
 * own port. A Unix socket is left alone: no other device reaches one.
 *
 * A plugin can start code of its own that listens, and each way it has is covered here:
 *
 *  - `cluster` with NODE_CLUSTER_SCHED_POLICY=none binds in the primary through
 *    `net._createServerHandle` and hands its workers the bound socket, so that is wrapped too (the
 *    default policy listens in the primary, through `_listen2`).
 *  - A worker thread or a child process started with an `env` of its own would run without this
 *    file or without the variable. Both go into whatever it is given ([kept]), and this file, loaded
 *    there in turn, does the same for what that one starts. A plugin that takes them out of its own
 *    `process.env` changes nothing either.
 *
 * What is out of reach is what does not listen through a `net.Server`: a native addon's own
 * sockets, Node's debugger opened on another address, a program that is not Node, and a shell
 * command that clears the environment before it starts one.
 *
 * UDP is left alone too. A UDP socket the server opens is an input the owner set up (NMEA 0183
 * from a Wi-Fi multiplexer, the discovery of such devices), not a way into the server, and the
 * `.local` lookups of mdns-lookup.js send from one. The server's own two announcements are the
 * exception: they would tell the tablets and the chartplotters on board about a server they cannot
 * reach. signalk-server's `./mdns` module (its mDNS advertisement) and its `mfd_webapp` interface
 * (the tile it multicasts to Navico and B&G displays every 10 s) are each replaced, while this is
 * on, by one that announces nothing, which is what the server itself does with them switched off in
 * its settings.
 *
 * Plain CommonJS with no dependencies. Unlike the other preloads it fails closed: a process asked
 * to stay on the loopback that cannot be kept there (a Node without `_listen2`, say) says so and
 * exits, rather than run on every interface while the Dock says only this phone reaches it.
 * Without the variable it does nothing, so npm and every other node the app starts are never in
 * its way.
 */

const childProcess = require("node:child_process");
const Module = require("node:module");
const net = require("node:net");
const path = require("node:path");
const workerThreads = require("node:worker_threads");

const ENV = "POCKETSK_LOOPBACK";
const LOOPBACK = "127.0.0.1";
const INSTALLED = Symbol.for("pocketsk.loopback");
/** This file as a NODE_OPTIONS names it: its directory too, but not where that is, which has two names on Android. */
const PRELOAD_NAME = `${path.basename(__dirname)}/${path.basename(__filename)}`;
/**
 * signalk-server's modules that announce it: the request, the file that makes it (`dist` was `lib`
 * in the server's early 2.x releases) and what is given instead.
 */
const ANNOUNCEMENTS = [
  // `require('./mdns')(app)`: undefined is the module's own answer with mDNS off.
  { request: /^\.\/mdns$/, parent: /[\\/]signalk-server[\\/](dist|lib)[\\/]index\.js$/, instead: () => undefined },
  // An interface the server makes with the app, starts and stops.
  { request: /^\.\/mfd_webapp(\.js)?$/, parent: /[\\/]signalk-server[\\/](dist|lib)[\\/]interfaces[\\/]index\.js$/, instead: () => ({ start() {}, stop() {} }) },
];

/** Whether [host] is an address of this phone alone: `localhost`, 127.0.0.0/8 or ::1. */
function isLoopback(host) {
  if (typeof host !== "string") return false;
  const h = host.toLowerCase().replace(/^\[(.*)\]$/, "$1");
  if (h === "localhost" || h === "::1" || h === "0:0:0:0:0:0:0:1") return true;
  return net.isIPv4(h) && h.startsWith("127.");
}

/**
 * The address and family `_listen2(address, port, addressType, backlog, fd, flags)` binds with,
 * moved to the loopback when it would bind a TCP port beyond it. Node calls it with a port from 0
 * up for a TCP listener (`address` null for every interface, else the address looked up), with
 * port -1 for a Unix socket (`address` its path) and a handle given, and with a number in `fd`
 * for a descriptor; [hasHandle] is a server whose handle is already bound (one passed in, or a
 * cluster primary's), which `_listen2` does not bind again and [boundBeyond] looks at.
 */
function loopbackAddress(address, port, addressType, fd, hasHandle) {
  const tcp = !hasHandle && typeof port === "number" && port >= 0 && typeof fd !== "number";
  if (!tcp || isLoopback(address)) return { address, addressType };
  return { address: LOOPBACK, addressType: 4 };
}

/**
 * The port of [handle], a socket already bound, when it is a TCP one bound beyond this phone, else
 * null. Only a TCP handle can say where it is bound (`getsockname`), a cluster worker's stand-in
 * for the primary's socket among them. One that is a TCP socket and cannot answer is bound nowhere
 * yet and would listen on every interface: port 0, any.
 */
function boundBeyond(handle) {
  if (!handle || typeof handle.getsockname !== "function") return null;
  const at = {};
  const error = handle.getsockname(at);
  if (error) return 0;
  return isLoopback(at.address) ? null : (at.port ?? 0);
}

/** The arguments in a NODE_OPTIONS, as Node takes it apart: at spaces outside quotes, a backslash inside them before what it means. */
function argumentsOf(options) {
  const found = [];
  let quoted = false;
  let next = true;
  for (let i = 0; i < options.length; i++) {
    let c = options[i];
    if (c === "\\" && quoted) c = options[++i] ?? "";
    else if (c === '"') {
      quoted = !quoted;
      continue;
    } else if (c === " " && !quoted) {
      next = true;
      continue;
    }
    if (next) found.push("");
    next = false;
    found[found.length - 1] += c;
  }
  return found;
}

/** Whether a NODE_OPTIONS loads this file: names it in a `--require`, not only somewhere. */
function loadsThis(options) {
  if (typeof options !== "string") return false;
  const args = argumentsOf(options);
  return args.some((arg, i) => {
    const file = /^--require=(.*)$/s.exec(arg)?.[1] ?? (["--require", "-r"].includes(args[i - 1]) ? arg : "");
    return file.replace(/\\/g, "/").endsWith(`/${PRELOAD_NAME}`);
  });
}

/** [options] (a NODE_OPTIONS, or none) with this file loaded first; as it is when it loads it already. */
function withThis(options) {
  if (loadsThis(options)) return options;
  const load = `--require="${__filename.replace(/[\\"]/g, "\\$&")}"`;
  return options ? `${load} ${options}` : load;
}

/** Whether what is started with [env] is kept on the loopback as it is: by names of its own, since a thread is not given the inherited ones. */
const isKept = (env) => Object.hasOwn(env, ENV) && env[ENV] === "1" && Object.hasOwn(env, "NODE_OPTIONS") && loadsThis(env.NODE_OPTIONS);

/**
 * [env] with what keeps the node started with it on the loopback: the variable, and this file in
 * its NODE_OPTIONS. A copy, inherited names included as child_process takes them, or [env] itself
 * when nothing is missing, so the usual start, with this process's own environment, is untouched.
 */
function kept(env) {
  if (isKept(env)) return env;
  const copy = {};
  for (const name in env) copy[name] = env[name];
  copy[ENV] = "1";
  copy.NODE_OPTIONS = withThis(copy.NODE_OPTIONS);
  return copy;
}

/** [kept] for `NAME=value` pairs, the form child_process has made of an environment by then. */
function keptPairs(pairs) {
  const env = {};
  for (const pair of Array.isArray(pairs) ? pairs.map(String) : []) {
    const at = pair.indexOf("=");
    if (at > 0) env[pair.slice(0, at)] = pair.slice(at + 1);
  }
  return isKept(env) ? pairs : Object.entries(kept(env)).map(([name, value]) => `${name}=${value}`);
}

/** Puts what [wrap] makes of [object]'s [method] in its place; throws when there is none, since this file fails closed. */
function replace(object, method, what, wrap) {
  const original = object[method];
  if (typeof original !== "function") throw new Error(`this Node has no ${what}`);
  object[method] = wrap(original);
}

/** The listeners of this thread: `_listen2`, and the sockets a cluster primary binds for its workers. */
function keepListeners() {
  const createHandle = net._createServerHandle;
  replace(net, "_createServerHandle", "net._createServerHandle", (original) => function (address, port, addressType, fd, flags) {
    const to = loopbackAddress(address, port, addressType, fd, false);
    return original.call(this, to.address, port, to.addressType, fd, flags);
  });
  replace(net.Server.prototype, "_listen2", "net.Server.prototype._listen2", (original) => function (address, port, addressType, backlog, fd, flags) {
    if (!this._handle && typeof fd === "number" && fd >= 0) {
      // The handle `_listen2` would make of the descriptor, made first to see where it is bound;
      // one that is no socket gives an error number, left for `_listen2` to meet and report.
      const handle = createHandle(null, null, null, fd, flags);
      if (typeof handle !== "number") this._handle = handle;
    }
    const beyond = boundBeyond(this._handle);
    if (beyond !== null) {
      this._handle.close();
      this._handle = null;
      return original.call(this, LOOPBACK, beyond, 4, backlog, undefined, undefined);
    }
    const to = loopbackAddress(address, port, addressType, fd, Boolean(this._handle));
    return original.call(this, to.address, port, to.addressType, backlog, fd, flags);
  });
}

/** What this thread starts, threads and processes, with an environment that keeps it here too. */
function keepStarted() {
  replace(workerThreads, "Worker", "worker_threads.Worker", (original) => class Worker extends original {
    constructor(filename, options) {
      // A thread that shares this one's environment reads the variable there.
      if (options?.env === workerThreads.SHARE_ENV) {
        if (!isKept(process.env)) Object.assign(process.env, kept(process.env));
        super(filename, options);
      } else {
        const env = options?.env ?? process.env;
        // Anything that is no environment is left for the constructor to refuse.
        if (typeof env !== "object" || isKept(env)) super(filename, options);
        // Its own names alone, as Node gives them to a thread.
        else super(filename, { ...options, env: kept({ ...env }) });
      }
    }
  });
  // spawn, exec, execFile and fork (and so cluster) all come to this one method.
  replace(childProcess.ChildProcess.prototype, "spawn", "ChildProcess.prototype.spawn", (original) => function (options) {
    if (options && typeof options === "object") options.envPairs = keptPairs(options.envPairs);
    return original.call(this, options);
  });
  // The synchronous ones share no method to be found here, and can leave a program running in the
  // background: (command, args?, options?), and (command, options?) for execSync.
  for (const method of ["spawnSync", "execFileSync", "execSync"]) {
    replace(childProcess, method, `child_process.${method}`, (original) => function (command, ...rest) {
      const at = rest.findIndex((a) => a !== null && typeof a === "object" && !Array.isArray(a));
      const env = (at < 0 ? null : rest[at].env) || process.env;
      if (typeof env === "object" && !isKept(env)) {
        if (at >= 0) rest[at] = { ...rest[at], env: kept(env) };
        else rest = [...rest.filter(Array.isArray), { env: kept(env) }];
      }
      return original.call(this, command, ...rest);
    });
  }
}

/** Stops the server's own announcements ([ANNOUNCEMENTS]). */
function keepQuiet() {
  replace(Module, "_load", "Module._load", (original) => function (request, parent, ...rest) {
    const from = parent && typeof parent.filename === "string" ? parent.filename : null;
    const announcement = from && ANNOUNCEMENTS.find((a) => a.request.test(request) && a.parent.test(from));
    return announcement ? announcement.instead : original.call(this, request, parent, ...rest);
  });
}

/** Keeps this thread, and what it starts, on the loopback; once. */
function install() {
  const proto = net.Server.prototype;
  if (proto[INSTALLED]) return false;
  keepListeners();
  keepStarted();
  keepQuiet();
  // `import { Worker } from "node:worker_threads"` reads a copy of the names made at start.
  Module.syncBuiltinESMExports();
  proto[INSTALLED] = true;
  return true;
}

if (process.env[ENV] === "1") {
  try {
    install();
  } catch (e) {
    process.stderr.write(`pocketsk: could not keep this process on the loopback (${e}); not starting\n`);
    process.exit(78);
  }
}

module.exports = { isLoopback, loopbackAddress, boundBeyond, kept, keptPairs, install, ENV, LOOPBACK };
