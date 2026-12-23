// SPDX-License-Identifier: EUPL-1.2
"use strict";

/**
 * The pure part of the prebuild job (docs/PLAN.md §9.1), kept apart from build.js so the rules
 * are tested without a compiler: which versions are built, what each built file is called, what
 * passes as an Android arm64 library, and how a run's results join the published index.
 *
 * The index is what the phone's npm launcher (§9.2, runtime-tools/npm) reads to find a package's build: one entry
 * per package, version, platform and ABI, naming the release asset and its SHA-256, which the
 * launcher checks before unpacking a byte.
 *
 * The ABI is what the build loads under. Most of the list is N-API ("napi"), which every later
 * Node release keeps loading; better-sqlite3 is written against Node's C++ API and loads only
 * under the NODE_MODULE_VERSION it was built for ("node-137" for Node 24), so a build of it
 * stays useful only while the app ships that runtime, and a new runtime builds it again.
 */

/** The index's own version, which the launcher checks before reading the rest. */
const INDEX_FORMAT = 1;

/** The ELF machine number of AArch64 (e_machine, at byte 18). */
const EM_AARCH64 = 183;

/**
 * A version as numbers, for sorting: "13.0.1" is [13, 0, 1]. A prerelease ("13.1.0-beta.1")
 * gives null, since the registry's prereleases are never what a plugin's range resolves to.
 */
function parseVersion(v) {
  const m = /^(\d+)\.(\d+)\.(\d+)$/.exec(String(v));
  return m ? [Number(m[1]), Number(m[2]), Number(m[3])] : null;
}

function compareVersions(a, b) {
  const x = parseVersion(a);
  const y = parseVersion(b);
  for (let i = 0; i < 3; i++) if (x[i] !== y[i]) return x[i] - y[i];
  return 0;
}

/**
 * The versions of one range to build: the newest [keep] of those the registry gave for it
 * (`npm view <name>@<range> version --json`, a string for one, an array for several). The newest
 * is what an App Store install resolves a plugin's range to; the one before it covers a plugin
 * whose lockfile is a release behind.
 */
function pickVersions(viewed, keep) {
  const all = (Array.isArray(viewed) ? viewed : viewed == null ? [] : [viewed]).filter((v) => parseVersion(v));
  if (!(keep > 0)) return [];
  return [...new Set(all)].sort(compareVersions).slice(-keep).reverse();
}

/**
 * The release asset of one build: npm pack's name for the package ("@serialport/bindings-cpp"
 * packs as "serialport-bindings-cpp"), then the version and the platform. A release asset's name
 * may hold neither "/" nor a leading "@".
 */
function assetName(name, version, platform, arch, abi = NAPI) {
  const base = name.replace(/^@/, "").replace(/\//g, "-");
  const suffix = abi === NAPI ? "" : `-${abi.replace("-", "")}`;
  return `${base}@${version}-${platform}-${arch}${suffix}.tar.gz`;
}

/** An N-API build's ABI: it loads under every Node release from the one it names on. */
const NAPI = "napi";

/** The ABI of a build for the C++ API of the Node whose NODE_MODULE_VERSION is [moduleVersion]. */
const nodeAbi = (moduleVersion) => `node-${moduleVersion}`;

/**
 * The ABI of a build from the dynamic symbols its `.node` files define (`llvm-nm -D
 * --defined-only`): N-API modules register through `napi_register_module_v1`, the others through
 * `node_register_module_v<NODE_MODULE_VERSION>`. A file defining neither (better-sqlite3's
 * test_extension, an SQLite extension) does not decide; one C++ API file makes the whole build
 * that ABI, being the stricter. Null when no file is a Node module at all.
 */
function abiOf(symbolLists) {
  let abi = null;
  for (const symbols of symbolLists) {
    for (const s of symbols) {
      const m = /^node_register_module_v(\d+)$/.exec(s);
      if (m) return nodeAbi(Number(m[1]));
      if (s === "napi_register_module_v1") abi = NAPI;
    }
  }
  return abi;
}

/** Whether a build of ABI [abi] loads under a runtime whose C++ API ABI is [runtimeAbi]. */
const loadsUnder = (abi, runtimeAbi) => abi === NAPI || abi === runtimeAbi;

/** Whether [bytes] begin an ELF 64-bit little-endian shared object for AArch64. */
function isAarch64SharedObject(bytes) {
  if (!bytes || bytes.length < 20) return false;
  const elf = bytes[0] === 0x7f && bytes[1] === 0x45 && bytes[2] === 0x4c && bytes[3] === 0x46;
  const is64 = bytes[4] === 2;
  const little = bytes[5] === 1;
  const shared = bytes.readUInt16LE(16) === 3; // ET_DYN
  return elf && is64 && little && shared && bytes.readUInt16LE(18) === EM_AARCH64;
}

/**
 * The gyp variables a node-pre-gyp package's binding.gyp expects (sqlite3 5.1.6 and before):
 * node-pre-gyp passes them to node-gyp from package.json's `binary`, and gyp stops at the first
 * it lacks. The module is built as usual into build/Release, where the asset takes it from;
 * [modulePath] is only where binding.gyp's own copy step puts a second copy. The highest N-API
 * version the package names, which nodejs-mobile's Node has. None for any other package.
 */
function preGypArgs(packageJson, modulePath) {
  const binary = packageJson?.binary;
  if (!binary?.module_name) return [];
  const napi = Math.max(3, ...(Array.isArray(binary.napi_versions) ? binary.napi_versions.filter(Number.isInteger) : []));
  return [`--module_name=${binary.module_name}`, `--module_path=${modulePath}`, `--napi_build_version=${napi}`];
}

/**
 * A package's own gyp variables from packages.json (`"gyp": ["--force_build=1"]`): each a
 * `--name=value` option, which node-gyp hands gyp as a variable, and nothing else, so the list
 * can set what a binding.gyp asks of its builder and never add a command of its own.
 */
function gypArgs(entry) {
  const list = entry?.gyp ?? [];
  if (!Array.isArray(list)) throw new Error(`${entry.name}: "gyp" is not a list`);
  for (const a of list) {
    if (typeof a !== "string" || !/^--[a-z_][a-z0-9_]*=[A-Za-z0-9_.-]*$/.test(a)) throw new Error(`${entry.name}: "${a}" is not a --name=value gyp variable`);
  }
  return list;
}

/**
 * What an entry may name, as the phone checks it (runtime-tools/npm/prebuilds.js's ASSET_FILE and
 * ADDON_FILE): an asset by one plain file name, which it keeps the build under, and addons straight
 * under build/Release, which it unpacks.
 */
const ASSET_FILE = /^[A-Za-z0-9_+-][A-Za-z0-9@_.+-]*\.tar\.gz$/;
const ADDON_FILE = /^build\/Release\/[A-Za-z0-9_.+-]+\.node$/;

/** Whether [e] is an index entry the phone takes: every field it needs, each in the form it reads. */
function isEntry(e) {
  return (
    Boolean(e) &&
    ["name", "version", "platform", "arch", "file"].every((k) => typeof e[k] === "string" && e[k] !== "") &&
    ASSET_FILE.test(e.file) &&
    /^[0-9a-f]{64}$/.test(e.sha256) &&
    (e.abi === NAPI || /^node-\d+$/.test(e.abi)) &&
    Array.isArray(e.files) &&
    e.files.length > 0 &&
    e.files.every((f) => typeof f === "string" && ADDON_FILE.test(f))
  );
}

const key = (e) => `${e.name}@${e.version}/${e.platform}-${e.arch}/${e.abi}`;

/**
 * Whether [index] already has a build of that package, version and platform that loads under a
 * runtime of C++ API ABI [runtimeAbi]: an N-API one, or one built for that same runtime. A build
 * for another runtime's C++ API is not one; it stays listed for the APKs that ship that runtime.
 */
function has(index, name, version, platform, arch, runtimeAbi) {
  return (index?.entries ?? []).some((e) => e.name === name && e.version === version && e.platform === platform && e.arch === arch && loadsUnder(e.abi, runtimeAbi));
}

/**
 * [index] as an index this script can extend, or an Error saying why not: another format, or
 * entries that are not each a build ([isEntry]). Such an index is refused rather than replaced,
 * since a run that started afresh from it would publish an index that has lost every earlier
 * build. The checks are the phone's own (runtime-tools/npm/prebuilds.js; change both together): it
 * refuses a whole index for one entry it cannot read, and so must whoever publishes it.
 */
function checkIndex(index) {
  if (index === null || typeof index !== "object") return new Error("the published index is not an object");
  if (index.format !== INDEX_FORMAT) return new Error(`the published index is format ${JSON.stringify(index.format)}, this script writes ${INDEX_FORMAT}`);
  if (!Array.isArray(index.entries)) return new Error("the published index has no entries list");
  const bad = index.entries.findIndex((e) => !isEntry(e));
  if (bad >= 0) return new Error(`entry ${bad} of the published index is not a build`);
  return index;
}

/**
 * A published index read from [text]: parsed and checked, or thrown. Whatever the file holds,
 * `null` included, it is never taken for no index, which only the first run (no file) may be.
 */
function parseIndex(text) {
  const checked = checkIndex(JSON.parse(text));
  if (checked instanceof Error) throw checked;
  return checked;
}

/**
 * The published index with this run's [built] entries joined in: a new build of a package,
 * version, platform and ABI already listed replaces the old entry; everything else is kept,
 * builds for an older runtime's C++ API among them, sorted so the file changes only where a
 * build did. An index [checkIndex] refuses throws, and so does a new build that is no entry
 * ([isEntry]), which would make the whole index one the phones refuse. [nodejsMobile] is the runtime the run built
 * against, recorded for whoever reads the index.
 */
function mergeIndex(published, built, nodejsMobile) {
  const byKey = new Map();
  if (published != null) {
    const checked = checkIndex(published);
    if (checked instanceof Error) throw checked;
    for (const e of checked.entries) byKey.set(key(e), e);
  }
  for (const e of built) {
    if (!isEntry(e)) throw new Error(`${e?.name}@${e?.version} would be an entry the phone refuses`);
    byKey.set(key(e), e);
  }
  const entries = [...byKey.values()].sort((a, b) =>
    a.name !== b.name ? (a.name < b.name ? -1 : 1) : a.version !== b.version ? compareVersions(a.version, b.version) : key(a) < key(b) ? -1 : 1,
  );
  return { format: INDEX_FORMAT, nodejsMobile, entries };
}

/**
 * The entries of [built], a run's builds as build.js lists them, once each is found to be what it
 * says; otherwise an Error thrown, since a listing that is wrong anywhere is not to be published
 * in part. [files] is what the run really left, by name, with each file's SHA-256 and size;
 * [packages] is packages.json's list and [view] gives the registry's versions of a range of one.
 * A build may be new only: neither its entry nor its file may be one that [published] has, nor may
 * it come before one that is there. The phone takes a version's N-API build over its C++ API ones,
 * so a version has either the one or the others, never both.
 */
function admitted(published, built, files, packages, view) {
  if (!Array.isArray(built)) throw new Error("the run's builds are not a list");
  const known = [...(published?.entries ?? [])];
  const taken = new Set(known.flatMap((e) => [key(e), e.file]));
  const named = new Set();
  for (const e of built) {
    if (!isEntry(e)) throw new Error(`${e?.name}@${e?.version} would be an entry the phone refuses`);
    const what = `${e.name}@${e.version}`;
    const ranges = packages.find((p) => p.name === e.name && !p.skip)?.versions ?? [];
    // pickVersions with no limit: every release of the range, and no prerelease.
    if (!ranges.some((r) => pickVersions(view(e.name, r), Infinity).includes(e.version))) throw new Error(`${what} is not a version on the list`);
    if (e.file !== assetName(e.name, e.version, e.platform, e.arch, e.abi)) throw new Error(`${what} is not to be called ${e.file}`);
    if (taken.has(key(e)) || taken.has(e.file)) throw new Error(`${what} is published already`);
    const beside = known.filter((o) => key({ ...o, abi: e.abi }) === key(e));
    if (beside.some((o) => o.abi === NAPI || e.abi === NAPI)) throw new Error(`${what} has a build for ${beside[0].abi}, which one for ${e.abi} would stand in for`);
    const file = files.get(e.file);
    if (!file || file.sha256 !== e.sha256 || file.size !== e.size) throw new Error(`${e.file} is not the file its entry describes`);
    known.push(e);
    taken.add(key(e)).add(e.file);
    named.add(e.file);
  }
  for (const f of files.keys()) if (!named.has(f)) throw new Error(`${f} is in no entry`);
  return built;
}

module.exports = { INDEX_FORMAT, NAPI, nodeAbi, parseVersion, compareVersions, pickVersions, assetName, isAarch64SharedObject, abiOf, loadsUnder, preGypArgs, gypArgs, has, isEntry, checkIndex, parseIndex, mergeIndex, admitted };
