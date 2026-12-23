#!/usr/bin/env node
// SPDX-License-Identifier: EUPL-1.2
"use strict";

/**
 * Joins a run's builds to the published index (docs/PLAN.md §9.1), in a job of its own:
 *
 *   node prebuilds/index.js --built <build.js's --out> --out <dir> [--published <index.json>]
 *
 * build.js runs the packages' own build code, which could write anything into its output, so what
 * it says is checked here, where none of that code has run (lib.js's admitted): a build is taken
 * only for a version the registry has of a package on the list, under that package's own asset
 * name, with the SHA-256 its file really has, and never in place of one already published. So a
 * package gone bad can spoil what was built beside it in the same run, and nothing before it.
 *
 * <out> gets the builds taken and index.json, and is all that is attested and published.
 */

const fs = require("node:fs");
const path = require("node:path");
const { parseArgs } = require("node:util");
const lib = require("./lib.js");
const { view, sha256 } = require("./build.js");

function main() {
  const { values: o } = parseArgs({ options: { built: { type: "string" }, out: { type: "string" }, published: { type: "string" } } });
  if (!o.built || !o.out) throw new Error("--built and --out are needed");
  const config = JSON.parse(fs.readFileSync(path.join(__dirname, "packages.json"), "utf8"));
  const nodejsMobile = /^nodejsMobile\.version=(\S+)\s*$/m.exec(fs.readFileSync(path.join(__dirname, "..", "gradle.properties"), "utf8"))?.[1];
  if (!nodejsMobile) throw new Error("gradle.properties names no nodejsMobile.version");
  const published = o.published ? lib.parseIndex(fs.readFileSync(o.published, "utf8")) : null;
  const built = JSON.parse(fs.readFileSync(path.join(o.built, "built.json"), "utf8"));

  const files = new Map();
  for (const f of fs.readdirSync(o.built)) {
    if (!f.endsWith(".tar.gz")) continue;
    const file = path.join(o.built, f);
    if (!fs.lstatSync(file).isFile()) throw new Error(`${f} is not a file`);
    files.set(f, { sha256: sha256(file), size: fs.statSync(file).size });
  }
  const entries = lib.admitted(published, built?.entries, files, config.packages, view);
  const index = lib.mergeIndex(published, entries, nodejsMobile);

  fs.mkdirSync(o.out, { recursive: true });
  for (const e of entries) fs.copyFileSync(path.join(o.built, e.file), path.join(o.out, e.file));
  fs.writeFileSync(path.join(o.out, "index.json"), JSON.stringify(index, null, 2) + "\n");
  console.log(`${entries.length} new, ${index.entries.length} in the index`);
}

if (require.main === module) main();
