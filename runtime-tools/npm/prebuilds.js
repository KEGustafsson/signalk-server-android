// SPDX-License-Identifier: EUPL-1.2
"use strict";

/**
 * Puts the Android builds of native addons in place after npm has installed packages
 * (docs/PLAN.md §9.2). npm-launch.js runs it once an install-like npm command has succeeded; it
 * walks the installed tree for packages with a `binding.gyp` that were left without their
 * addon, finds each one's build in the index the Prebuilds workflow publishes (prebuilds/,
 * docs/PLAN.md §9.1), and unpacks it into the package's `build/Release`, where both `bindings`
 * and `node-gyp-build` look first. A node-pre-gyp package (sqlite3 up to 5.1.6) looks in neither
 * but where its own package.json says, so its addon is put there as well ([preGypFile]).
 *
 * Why after npm, not as npm's node-gyp: Signal K's App Store installs plugins with
 * `npm install --ignore-scripts`, so npm never calls node-gyp for them, and better-sqlite3 13 has
 * no install script at all. A package's own scripts are not needed either: what they would
 * build is what the Release holds, and nothing here is exec'd by name, which an app's data
 * directory forbids (W^X, §4.2).
 *
 * A build is used only when its tarball matches the SHA-256 the index gives, checked before a
 * byte is unpacked, and only the files the index lists are taken from it. The index and the
 * builds are kept in the cache directory, so a package installed again offline still gets its
 * addon. Each placed build leaves a marker naming the asset, so the next run knows the build is
 * its own and replaces it when the index names another (a C++ API build for a new runtime);
 * an addon the package brought or built itself is never touched.
 *
 * What is left without a build is recorded too, in [MISSING_DIR] in the cache directory, one file
 * for each tree an install went into: the Dock reads them to name those packages and offer to
 * request their build (docs/PLAN.md §16 12.4), since the App Store's log, where [report]'s lines
 * go, is gone once the install is over. Each run replaces its own tree's file, so a build placed
 * later, or a tree with nothing missing any more, clears its own, and two installs into different
 * trees (the App Store's and the app's own update of the server) never write the same file; the
 * Dock checks each package is still there.
 *
 * The Play version of the app (docs/PLAY.md) may run no native code but what came with it. It
 * brings the index and the builds itself, and says so with `POCKETSK_OWN_BUILDS=1`: then nothing
 * is fetched, and the native code the installed packages brought is removed first ([dropForeign]),
 * so a package that shipped an addon of its own gets the app's like any other.
 *
 * Plain CommonJS with no dependencies, like the preloads. Nothing here throws out of [place]:
 * whatever fails is reported, and npm's own result stands.
 */

const crypto = require("node:crypto");
const fs = require("node:fs");
const path = require("node:path");
const zlib = require("node:zlib");

/** Where the Prebuilds workflow publishes: the Release tagged `prebuilds` of this repository. */
const RELEASE_URL = "https://github.com/KEGustafsson/signalk-server-android/releases/download/prebuilds/";

/** The index format this file reads; prebuilds/lib.js writes it. */
const INDEX_FORMAT = 1;

/** An N-API build's ABI, which loads under every later Node; prebuilds/lib.js's NAPI. */
const NAPI = "napi";

/** Left beside a placed build: the asset it came from, that asset's SHA-256 and the files put there. */
const MARKER = ".pocketsk-prebuild";

/** Where the records of packages left without a build go, in the cache directory; MissingBuilds names it too. */
const MISSING_DIR = "missing";
const MISSING_FORMAT = 1;

/**
 * Packages that build an addon no phone can use, and load without it: no build is looked for, and
 * none is missed. MissingBuilds names them too, for the records made before.
 *
 * - @canboat/canboatjs, one of signalk-server's own packages: its addon opens SocketCAN interfaces,
 *   which Android keeps from apps; everything else in it works without.
 */
const NOT_NEEDED = ["@canboat/canboatjs"];

/**
 * A package that is given its build where there is one, and not missed where there is none: Android
 * gives apps no serial port to open with it, and signalk-server, which brings it, runs the same
 * without. It ships Android builds of its own, so only the Play version can be left without one.
 */
const NOT_MISSED = ["@serialport/bindings-cpp"];

/** The only files a build may hold: addons straight under build/Release. */
const ADDON_FILE = /^build\/Release\/[A-Za-z0-9_.+-]+\.node$/;

/** Native code by its file name, and Java's, which Android would run too. */
const FOREIGN_FILE = /\.(node|so(\.\d+)*|dex|jar)$/i;

/** An asset's name, as prebuilds/lib.js's assetName makes it: one plain file name, kept under that name in the cache. */
const ASSET_FILE = /^[A-Za-z0-9_+-][A-Za-z0-9@_.+-]*\.tar\.gz$/;

const INDEX_TIMEOUT_MS = 15000;
const ASSET_TIMEOUT_MS = 60000;

/**
 * npm's commands that install packages, with their aliases (npm 11): install, ci, update,
 * install-test, install-ci-test and rebuild. Anything else (`--version`, `view`, `uninstall`)
 * leaves no new package without its addon.
 */
const INSTALL_COMMANDS = new Set([
  "install", "add", "i", "in", "ins", "inst", "insta", "instal", "isnt", "isnta", "isntal", "isntall",
  "ci", "clean-install", "ic", "install-clean", "isntall-clean",
  "update", "up", "upgrade", "udpate",
  "install-test", "it", "install-ci-test", "cit",
  "rebuild", "rb",
]);

/**
 * The node_modules directory an npm run with [args] installs into, or null when it installs
 * nothing. Arguments after `--` are package names, never the command. A global run installs
 * into `<prefix>/lib/node_modules`, the prefix from `--prefix` or npm's environment (NodeRuntime
 * sets `npm_config_prefix`); a local one into `<prefix or cwd>/node_modules`.
 */
function installRoot(args, cwd, env) {
  const end = args.indexOf("--");
  const opts = end < 0 ? args : args.slice(0, end);
  if (!opts.some((a) => INSTALL_COMMANDS.has(a))) return null;
  let prefix = null;
  for (let i = 0; i < opts.length; i++) {
    const a = opts[i];
    if (a.startsWith("--prefix=")) prefix = a.slice("--prefix=".length);
    else if ((a === "--prefix" || a === "-C") && i + 1 < opts.length) prefix = opts[++i];
  }
  const global =
    opts.includes("-g") || opts.includes("--global") || opts.includes("--location=global") ||
    env.npm_config_global === "true" || env.npm_config_location === "global";
  if (global) {
    const base = prefix ?? env.npm_config_prefix;
    return base ? path.resolve(cwd, base, "lib", "node_modules") : null;
  }
  return path.resolve(cwd, prefix ?? ".", "node_modules");
}

/** Whether a build of ABI [abi] loads under a runtime whose C++ API ABI is [runtimeAbi]. */
const loadsUnder = (abi, runtimeAbi) => abi === NAPI || abi === runtimeAbi;

/** This runtime's C++ API ABI, as prebuilds/lib.js names it: `node-<NODE_MODULE_VERSION>`. */
const runtimeAbi = () => `node-${process.versions.modules}`;

/**
 * [index] if it is one this file can read, else an Error saying why. An asset's name must be a
 * plain file name and its files addons in build/Release, since those name what is written here: a
 * build is never fetched on the word of a malformed entry. One such entry refuses the whole index,
 * so prebuilds/lib.js makes the same checks before an index is published; change both together.
 */
function checkIndex(index) {
  if (index === null || typeof index !== "object") return new Error("the index is not an object");
  if (index.format !== INDEX_FORMAT) return new Error(`the index is format ${JSON.stringify(index.format)}, this app reads ${INDEX_FORMAT}`);
  if (!Array.isArray(index.entries)) return new Error("the index has no entries list");
  const bad = index.entries.findIndex(
    (e) =>
      !e ||
      ["name", "version", "platform", "arch", "file"].some((k) => typeof e[k] !== "string" || e[k] === "") ||
      !ASSET_FILE.test(e.file) ||
      !/^[0-9a-f]{64}$/.test(e.sha256) ||
      !(e.abi === NAPI || /^node-\d+$/.test(e.abi)) ||
      !Array.isArray(e.files) ||
      e.files.length === 0 ||
      !e.files.every((f) => typeof f === "string" && ADDON_FILE.test(f)),
  );
  if (bad >= 0) return new Error(`entry ${bad} of the index is not a build`);
  return index;
}

/**
 * The index's build of [name]@[version] for this platform that loads under [abi], an N-API one
 * before a C++ API one (it keeps loading when the runtime moves), or null.
 */
function pick(index, name, version, platform, arch, abi) {
  const fits = (index?.entries ?? []).filter(
    (e) => e.name === name && e.version === version && e.platform === platform && e.arch === arch && loadsUnder(e.abi, abi),
  );
  return fits.find((e) => e.abi === NAPI) ?? fits[0] ?? null;
}

/** The directory's entries, or none when it cannot be read. */
function list(dir) {
  try {
    return fs.readdirSync(dir, { withFileTypes: true });
  } catch {
    return [];
  }
}

function readJson(file) {
  try {
    return JSON.parse(fs.readFileSync(file, "utf8"));
  } catch {
    return null;
  }
}

/**
 * The packages under [root] (a node_modules directory) that build a native addon: those with a
 * `binding.gyp`, with their names and versions, nested node_modules and scopes included.
 * Links are not followed (npm links `file:` and workspace packages, which are someone's own
 * checkout), and neither are dot directories (`.bin`, npm's `.package-lock.json` and staging).
 */
function findAddons(root) {
  const found = [];
  const walk = (modules) => {
    for (const d of list(modules)) {
      if (!d.isDirectory() || d.name.startsWith(".")) continue;
      const dir = path.join(modules, d.name);
      if (d.name.startsWith("@")) {
        for (const s of list(dir)) {
          if (s.isDirectory() && !s.name.startsWith(".")) visit(path.join(dir, s.name));
        }
      } else {
        visit(dir);
      }
    }
  };
  const visit = (dir) => {
    if (fs.existsSync(path.join(dir, "binding.gyp"))) {
      const pkg = readJson(path.join(dir, "package.json"));
      if (pkg && typeof pkg.name === "string" && typeof pkg.version === "string") found.push({ dir, name: pkg.name, version: pkg.version });
    }
    walk(path.join(dir, "node_modules"));
  };
  walk(root);
  return found;
}

/** The marker a placed build left in [dir], or null. */
const markerOf = (dir) => readJson(path.join(dir, "build", "Release", MARKER));

/**
 * Where a node-pre-gyp package loads its addon from, by the `binary` of its package.json: the file
 * in `build/Release` that is the addon and the path under the package it is loaded from, or null
 * for any other package. sqlite3 5.1.6 asks for
 * `lib/binding/napi-v{napi_build_version}-{platform}-{libc}-{arch}/node_sqlite3.node`, which this
 * fills in as @mapbox/node-pre-gyp 1 does on the phone: the highest N-API version the package
 * names that this Node has, and `unknown` for the C library, which it knows on Linux alone. Throws
 * for a path it cannot fill in or that leaves the package, since the addon would not be found.
 */
function preGypFile(dir, o) {
  const pkg = readJson(path.join(dir, "package.json"));
  const { module_name: name, module_path: template, napi_versions: napis } = pkg?.binary ?? {};
  if (typeof name !== "string" || typeof template !== "string") return null;
  const napi = Math.max(0, ...(Array.isArray(napis) ? napis.filter((v) => Number.isInteger(v) && v <= o.napi) : []));
  const nodeAbi = `node-v${o.abi.replace(/^node-/, "")}`;
  const values = {
    module_name: name,
    name: pkg.name,
    version: pkg.version,
    configuration: "Release",
    toolset: "",
    platform: o.platform,
    arch: o.arch,
    libc: "unknown",
    node_abi: nodeAbi,
    napi_build_version: napi || "",
    node_napi_label: napi ? `napi-v${napi}` : nodeAbi,
  };
  const file = path.join(template.replace(/\{(\w+)\}/g, (all, key) => values[key] ?? all), `${name}.node`);
  if (/[{}]/.test(file) || path.isAbsolute(file) || file.split(path.sep).includes("..") || /[\\/]/.test(name)) {
    throw new Error(`it loads its addon from ${JSON.stringify(template)}, which is not understood`);
  }
  return { from: `build/Release/${name}.node`, to: file };
}

/**
 * Whether the package in [dir] has an addon this file did not put there: one in build/Release
 * without a marker (built, or shipped, by the package), one in its `prebuilds/<platform>-<arch>`
 * for node-gyp-build, or one where node-pre-gyp loads it from. Such a package is left as it is.
 */
function hasOwnBuild(dir, o) {
  if (markerOf(dir)) return false;
  const nodeIn = (d) => list(d).some((e) => e.isFile() && e.name.endsWith(".node"));
  if (nodeIn(path.join(dir, "build", "Release")) || nodeIn(path.join(dir, "prebuilds", `${o.platform}-${o.arch}`))) return true;
  try {
    const preGyp = preGypFile(dir, o);
    return preGyp !== null && fs.existsSync(path.join(dir, preGyp.to));
  } catch {
    // A path not understood holds nothing known; [place] says so.
    return false;
  }
}

/**
 * Whether [entry]'s build is the one in place in [dir], all its files there, and where [preGyp]
 * says too: a build an earlier version of this file put in build/Release alone is not in place.
 */
function placed(dir, entry, preGyp) {
  const m = markerOf(dir);
  const files = preGyp ? [...entry.files, preGyp.to] : entry.files;
  return m?.file === entry.file && m?.sha256 === entry.sha256 && m?.pending !== true && files.every((f) => fs.existsSync(path.join(dir, f)));
}

/**
 * The regular files of a tar archive, by name. Only what GNU tar writes for the Prebuilds
 * workflow's assets is needed: ustar headers, short names, no extended headers. Anything else
 * (a directory, a link, a pax header) is skipped rather than followed.
 */
function untar(buffer) {
  const files = new Map();
  let at = 0;
  while (at + 512 <= buffer.length) {
    const header = buffer.subarray(at, at + 512);
    if (header.every((b) => b === 0)) break;
    const field = (start, length) => {
      const raw = header.subarray(start, start + length);
      const end = raw.indexOf(0);
      return raw.subarray(0, end < 0 ? length : end).toString("utf8");
    };
    const size = parseInt(field(124, 12).trim() || "0", 8);
    if (!Number.isFinite(size) || size < 0) throw new Error("a tar header has no size");
    const prefix = field(345, 155);
    const name = prefix ? `${prefix}/${field(0, 100)}` : field(0, 100);
    const type = String.fromCharCode(header[156]);
    const start = at + 512;
    if (start + size > buffer.length) throw new Error(`${name} runs past the end of the archive`);
    if (type === "0" || type === "\0") files.set(name.replace(/^\.\//, ""), buffer.subarray(start, start + size));
    at = start + Math.ceil(size / 512) * 512;
  }
  return files;
}

const sha256 = (bytes) => crypto.createHash("sha256").update(bytes).digest("hex");

/** Writes [bytes] to [file] beside it first, then renamed, so a reader sees the old file or the new one. */
function writeWhole(file, bytes) {
  fs.mkdirSync(path.dirname(file), { recursive: true });
  // A name of its own for each writer: two at once never write into, or rename, the other's.
  const partial = path.join(path.dirname(file), `.${path.basename(file)}.${process.pid}.${crypto.randomBytes(4).toString("hex")}.part`);
  fs.writeFileSync(partial, bytes);
  fs.renameSync(partial, file);
}

async function download(url, timeoutMs, fetchFn) {
  const res = await fetchFn(url, { signal: AbortSignal.timeout(timeoutMs) });
  if (!res.ok) throw new Error(`${url}: HTTP ${res.status}`);
  return Buffer.from(await res.arrayBuffer());
}

/**
 * The published index, fetched now and kept in [cacheDir]; the kept one when it cannot be
 * fetched (offline, at sea) or is the app's own; null when there is neither, with the reason in
 * [problems].
 */
async function loadIndex(o, problems) {
  const cached = path.join(o.cacheDir, "index.json");
  try {
    if (o.own) throw new Error("the app brought none");
    const index = JSON.parse((await download(`${o.baseUrl}index.json`, INDEX_TIMEOUT_MS, o.fetch)).toString("utf8"));
    const checked = checkIndex(index);
    if (checked instanceof Error) throw checked;
    writeWhole(cached, JSON.stringify(checked));
    return checked;
  } catch (e) {
    const kept = checkIndex(readJson(cached));
    if (!(kept instanceof Error)) return kept;
    problems.push(`no index of Android builds: ${e.message}`);
    return null;
  }
}

/** [entry]'s tarball, from [cacheDir] or the Release, checked against its SHA-256 and kept. */
async function asset(entry, o) {
  const cached = path.join(o.cacheDir, entry.file);
  try {
    const bytes = fs.readFileSync(cached);
    if (sha256(bytes) === entry.sha256) return bytes;
  } catch {
    // not kept yet
  }
  if (o.own) throw new Error(`${entry.file} did not come with the app`);
  const bytes = await download(o.baseUrl + encodeURIComponent(entry.file), ASSET_TIMEOUT_MS, o.fetch);
  const sum = sha256(bytes);
  if (sum !== entry.sha256) throw new Error(`${entry.file} has SHA-256 ${sum}, the index says ${entry.sha256}`);
  writeWhole(cached, bytes);
  return bytes;
}

/**
 * Unpacks [entry]'s files from [tarball] into the package in [dir], the addon a second time where
 * [preGyp] ([preGypFile]) says the package loads it from. The marker is written twice:
 * pending before the first file, so a run cut short leaves files that are known to be this
 * file's and are put in place again next time (not taken for the package's own build), and
 * whole after the last.
 */
function unpack(dir, entry, tarball, preGyp) {
  const files = untar(zlib.gunzipSync(tarball));
  const missing = entry.files.find((f) => !files.has(f));
  if (missing) throw new Error(`${entry.file} holds no ${missing}`);
  const marker = path.join(dir, "build", "Release", MARKER);
  const stamp = { file: entry.file, sha256: entry.sha256, files: preGyp ? [...entry.files, preGyp.to] : entry.files };
  writeWhole(marker, JSON.stringify({ ...stamp, pending: true }) + "\n");
  for (const f of entry.files) writeWhole(path.join(dir, f), files.get(f));
  if (preGyp) writeWhole(path.join(dir, preGyp.to), files.get(preGyp.from));
  writeWhole(marker, JSON.stringify(stamp) + "\n");
}

/**
 * Removes from [root] the native code its packages brought, for whatever platform; the builds this
 * file put there stay, as their markers list them.
 */
function dropForeign(root) {
  const ours = new Set(findAddons(root).flatMap(({ dir }) => (markerOf(dir)?.files ?? []).map((f) => path.join(dir, f))));
  for (const e of fs.readdirSync(root, { recursive: true, withFileTypes: true })) {
    const file = path.join(e.parentPath, e.name);
    if (e.isFile() && FOREIGN_FILE.test(e.name) && !ours.has(file)) fs.rmSync(file);
  }
}

/** [root]'s record of packages left without a build: a file of its own, named after it. */
function missingFile(cacheDir, root) {
  return path.join(cacheDir, MISSING_DIR, `${sha256(Buffer.from(root, "utf8")).slice(0, 32)}.json`);
}

/**
 * Records [absent], the packages under [root] left without a build (`name`, `version`, `dir`), in
 * [root]'s own file ([missingFile]) in place of what an earlier run recorded there; a root left with
 * none has no file, and the file is written only when it changes. No other root's record is read
 * or written, so installs into different trees cannot undo each other.
 */
function remember(cacheDir, root, absent) {
  const file = missingFile(cacheDir, root);
  if (absent.length === 0) {
    fs.rmSync(file, { force: true });
    return;
  }
  const text = JSON.stringify({ format: MISSING_FORMAT, root, missing: absent }) + "\n";
  try {
    if (fs.readFileSync(file, "utf8") === text) return;
  } catch {
    // none yet
  }
  writeWhole(file, text);
}

/**
 * Puts in place, under [root], every build the index has for a package installed without its
 * addon, and records the packages it has none for ([remember]). Returns what it did: `placed`
 * and `missing` (no build for this phone) as `name@version`, `failed` with the reason.
 * [options] are for tests: `baseUrl`, `cacheDir`, `own`, `fetch`, `platform`, `arch`, `abi`, `napi`.
 */
async function place(root, options = {}) {
  const o = {
    baseUrl: options.baseUrl ?? process.env.POCKETSK_PREBUILDS_URL ?? RELEASE_URL,
    cacheDir: options.cacheDir ?? process.env.POCKETSK_PREBUILDS,
    own: options.own ?? process.env.POCKETSK_OWN_BUILDS === "1",
    fetch: options.fetch ?? globalThis.fetch,
    platform: options.platform ?? process.platform,
    arch: options.arch ?? process.arch,
    abi: options.abi ?? runtimeAbi(),
    napi: options.napi ?? Number(process.versions.napi),
  };
  const result = { placed: [], missing: [], failed: [] };
  if (!o.cacheDir) {
    result.failed.push("POCKETSK_PREBUILDS is not set");
    return result;
  }
  const absent = [];
  const record = () => {
    try {
      remember(o.cacheDir, root, absent);
    } catch (e) {
      result.failed.push(`the list of packages without a build could not be written: ${e.message}`);
    }
  };
  if (o.own && fs.existsSync(root)) {
    try {
      dropForeign(root);
    } catch (e) {
      result.failed.push(`the native code the packages brought could not be removed: ${e.message}`);
    }
  }
  const wanting = findAddons(root).filter((a) => !NOT_NEEDED.includes(a.name) && !hasOwnBuild(a.dir, o));
  if (wanting.length === 0) {
    record();
    return result;
  }
  // Without an index nothing is known about what is missing, so the record stands as it was.
  const index = await loadIndex(o, result.failed);
  if (!index) return result;
  for (const a of wanting) {
    const what = `${a.name}@${a.version}`;
    const entry = pick(index, a.name, a.version, o.platform, o.arch, o.abi);
    if (!entry) {
      if (NOT_MISSED.includes(a.name)) continue;
      if (!result.missing.includes(what)) result.missing.push(what);
      absent.push({ name: a.name, version: a.version, dir: a.dir });
      continue;
    }
    // A second place that cannot be filled is said, and does not cost the package the first: its
    // own code may still look in build/Release.
    let preGyp = null;
    try {
      preGyp = preGypFile(a.dir, o);
      if (preGyp && !entry.files.includes(preGyp.from)) throw new Error(`${entry.file} holds no ${preGyp.from}, which it loads`);
    } catch (e) {
      preGyp = null;
      result.failed.push(`${what}: ${e.message}`);
    }
    try {
      if (placed(a.dir, entry, preGyp)) continue;
      unpack(a.dir, entry, await asset(entry, o), preGyp);
      result.placed.push(what);
    } catch (e) {
      result.failed.push(`${what}: ${e.message}`);
    }
  }
  record();
  return result;
}

/**
 * [result] as lines for the install's log: what was put in place for stdout, what was not for
 * stderr, where Signal K's App Store and the app's own log show npm's warnings.
 */
function report(result) {
  return {
    out: result.placed.map((p) => `pocketsk: put the Android build of ${p} in place`),
    err: [
      ...result.missing.map((m) => `pocketsk: no Android build of ${m} yet; it will not load until there is one`),
      ...result.failed.map((f) => `pocketsk: an Android build could not be put in place: ${f}`),
    ],
  };
}

module.exports = { MARKER, MISSING_DIR, missingFile, installRoot, loadsUnder, runtimeAbi, checkIndex, pick, findAddons, preGypFile, untar, place, report };
