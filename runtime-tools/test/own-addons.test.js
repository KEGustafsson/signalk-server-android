// SPDX-License-Identifier: EUPL-1.2
"use strict";

const test = require("node:test");
const assert = require("node:assert/strict");
const crypto = require("node:crypto");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const { spawnSync } = require("node:child_process");

/** The Play Store's version carries it as an asset of its own; it is tested here with the preloads. */
const OWN_ADDONS = path.join(__dirname, "../../app/src/play/assets/own-addons.js");

/** What a node with own-addons.js loaded says on loading [file], from a worker thread if [worker]. */
function load(file, env, worker = false) {
  const code = `process.dlopen({ exports: {} }, ${JSON.stringify(file)})`;
  const run = worker ? `new (require("node:worker_threads").Worker)(${JSON.stringify(code)}, { eval: true })` : code;
  return spawnSync(process.execPath, ["--require", OWN_ADDONS, "-e", run], { env: { ...process.env, ...env }, encoding: "utf8" }).stderr;
}

test("own-addons: only a build the app brought is loaded", () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "pocketsk-own-"));
  const file = (name, text) => {
    fs.writeFileSync(path.join(dir, name), text);
    return path.join(dir, name);
  };
  const own = file("own.node", "own");
  const other = file("other.node", "other");
  file("addons.sha256", crypto.createHash("sha256").update("own").digest("hex") + "\n");
  const play = { POCKETSK_OWN_BUILDS: "1", POCKETSK_PREBUILDS: dir };
  const refused = /did not come with the app/;
  // Neither is a library: one let through is refused by the system's own loader instead.
  const loaded = /ERR_DLOPEN_FAILED/;
  assert.match(load(other, play), refused);
  assert.match(load(other, play, true), refused, "in a worker thread too");
  assert.match(load(own, play), loaded);
  assert.doesNotMatch(load(own, play), refused);
  assert.match(load(other, { POCKETSK_OWN_BUILDS: "", POCKETSK_PREBUILDS: dir }), loaded, "in no other version");
  fs.rmSync(path.join(dir, "addons.sha256"));
  assert.doesNotMatch(load(own, play), loaded, "without the list, nothing is");
});
