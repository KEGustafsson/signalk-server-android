// SPDX-License-Identifier: EUPL-1.2
"use strict";

const test = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const { Readable } = require("node:stream");
const { Files, FilesError, validFolder, validName, bytes, MAX_PIECE, UPLOADS } = require("../lib/files");

function config() {
  return fs.mkdtempSync(path.join(os.tmpdir(), "files-"));
}

const body = (s) => Readable.from([Buffer.from(s)]);
const plenty = async () => 1024 ** 4;

async function rejects(p, status) {
  await assert.rejects(p, (e) => e instanceof FilesError && e.status === status);
}

test("data folders are plain names, never the plugins or their settings", () => {
  for (const ok of ["charts", "applicationData", "my-tiles_2", "v1.2"]) assert.ok(validFolder(ok), ok);
  for (const bad of ["node_modules", "plugin-config-data", ".hidden", "../x", "a/b", "", "charts.partial", "charts.moved", "charts.moved-2", "Node_Modules", "PLUGIN-CONFIG-DATA", "charts.Partial", "x".repeat(65), null]) {
    assert.ok(!validFolder(bad), String(bad));
  }
  for (const ok of ["bay.mbtiles", "Coast 2026.mbtiles", "ä.pmtiles"]) assert.ok(validName(ok), ok);
  for (const bad of ["", ".bay.mbtiles", "a/b", "a\\b", " lead", "x\0y", "x\ny", "x\ty", "x\u007fy", "x\u0085y", "x".repeat(201), 3]) assert.ok(!validName(bad), String(bad));
  assert.equal(bytes("123"), 123);
  for (const bad of [undefined, "", "-1", "1.5", "1e3", "9".repeat(16)]) assert.equal(bytes(bad), null);
});

test("a file sent in pieces is whole in the folder at the end, not before", async () => {
  const dir = config();
  const files = new Files({ configDir: dir, free: plenty });
  assert.deepEqual(await files.put("charts", "bay.mbtiles", 0, 10, 4, body("0123")), { received: 4, done: false });
  assert.ok(!fs.existsSync(path.join(dir, "charts", "bay.mbtiles")), "half a chart is not in the folder");
  const listed = await files.list("charts");
  assert.deepEqual(listed.files, []);
  assert.deepEqual(listed.uploads, [{ name: "bay.mbtiles", size: 10, received: 4 }]);
  assert.deepEqual(await files.put("charts", "bay.mbtiles", 4, 10, 6, body("456789")), { received: 10, done: true });
  assert.equal(fs.readFileSync(path.join(dir, "charts", "bay.mbtiles"), "utf8"), "0123456789");
  const after = await files.list("charts");
  assert.deepEqual(after.uploads, []);
  assert.equal(after.files[0].name, "bay.mbtiles");
  assert.equal(after.files[0].size, 10);
  assert.ok(fs.existsSync(path.join(dir, UPLOADS, "charts")), "the pieces gather beside the folder");
});

test("a piece that does not follow on is told where the upload is", async () => {
  const files = new Files({ configDir: config(), free: plenty });
  await files.put("charts", "bay.mbtiles", 0, 10, 4, body("0123"));
  await assert.rejects(files.put("charts", "bay.mbtiles", 8, 10, 2, body("89")), (e) => e.status === 409 && e.extra.received === 4);
  // Offset 0 starts the file again.
  assert.deepEqual(await files.put("charts", "bay.mbtiles", 0, 10, 10, body("abcdefghij")), { received: 10, done: true });
});

test("a piece longer or shorter than it said is refused, what arrived kept", async () => {
  const files = new Files({ configDir: config(), free: plenty });
  await rejects(files.put("charts", "a.mbtiles", 0, 10, 2, body("0123")), 400);
  await assert.rejects(files.put("charts", "b.mbtiles", 0, 10, 4, body("01")), (e) => e.status === 400 && e.extra.received === 2);
  assert.deepEqual((await files.list("charts")).uploads.find((u) => u.name === "b.mbtiles"), { name: "b.mbtiles", size: 10, received: 2 });
});

test("pieces, names and folders out of bounds are refused before anything is written", async () => {
  const dir = config();
  const files = new Files({ configDir: dir, free: plenty });
  await rejects(files.put("charts", "../x", 0, 1, 1, body("x")), 400);
  await rejects(files.put("node_modules", "x", 0, 1, 1, body("x")), 400);
  await rejects(files.put("charts", "x", null, 1, 1, body("x")), 400);
  await rejects(files.put("charts", "x", 2, 1, 0, body("")), 400);
  await rejects(files.put("charts", "x", 0, 1, null, body("x")), 400);
  await rejects(files.put("charts", "x", 0, MAX_PIECE * 2, MAX_PIECE + 1, body("x")), 400);
  await rejects(files.put("charts", "x", 0, 2, 3, body("xxx")), 400);
  assert.ok(!fs.existsSync(path.join(dir, "node_modules")));
});

test("a file that will not fit is refused with the room there is", async () => {
  const files = new Files({ configDir: config(), free: async () => 10 * 1024 * 1024 });
  await assert.rejects(files.put("charts", "big.mbtiles", 0, 1024 ** 3, 1, body("x")), (e) => e.status === 507 && /MB free/.test(e.message));
});

test("one writer at a time for one upload", async () => {
  const files = new Files({ configDir: config(), free: plenty });
  const slow = new Readable({ read() {} });
  const first = files.put("charts", "bay.mbtiles", 0, 4, 4, slow);
  while (files.busy.size === 0) await new Promise((r) => setImmediate(r));
  await rejects(files.put("charts", "bay.mbtiles", 0, 4, 4, body("abcd")), 409);
  slow.push("abcd");
  slow.push(null);
  assert.deepEqual(await first, { received: 4, done: true });
});

test("a whole file replaces one of the same name", async () => {
  const dir = config();
  const files = new Files({ configDir: dir, free: plenty });
  await files.put("charts", "bay.mbtiles", 0, 3, 3, body("old"));
  // What SQLite left beside it is of the old one, and would be played into the new.
  for (const n of ["bay.mbtiles-wal", "bay.mbtiles-shm", "coast.mbtiles-wal"]) fs.writeFileSync(path.join(dir, "charts", n), "old");
  await files.put("charts", "bay.mbtiles", 0, 3, 3, body("new"));
  assert.equal(fs.readFileSync(path.join(dir, "charts", "bay.mbtiles"), "utf8"), "new");
  assert.deepEqual(fs.readdirSync(path.join(dir, "charts")).sort(), ["bay.mbtiles", "coast.mbtiles-wal"]);
});

test("files and unfinished uploads can be deleted", async () => {
  const dir = config();
  const files = new Files({ configDir: dir, free: plenty });
  await files.put("charts", "done.mbtiles", 0, 1, 1, body("x"));
  await files.put("charts", "half.mbtiles", 0, 2, 1, body("x"));
  await files.remove("charts", "done.mbtiles", false);
  await files.remove("charts", "half.mbtiles", true);
  const listed = await files.list("charts");
  assert.deepEqual(listed.files, []);
  assert.deepEqual(listed.uploads, []);
  await rejects(files.remove("charts", "done.mbtiles", false), 404);
  await rejects(files.remove("charts", "half.mbtiles", true), 404);
  await rejects(files.remove("charts", "../settings.json", false), 400);
});

test("a folder the phone keeps on a card is written through the link, its pieces on the card", { skip: process.platform === "win32" }, async () => {
  const dir = config();
  const card = config();
  fs.mkdirSync(path.join(card, "signalk", "charts"), { recursive: true });
  fs.symlinkSync(path.join(card, "signalk", "charts"), path.join(dir, "charts"));
  const files = new Files({ configDir: dir, free: plenty });
  await files.put("charts", "bay.mbtiles", 0, 4, 2, body("ab"));
  assert.ok(fs.existsSync(path.join(card, "signalk", UPLOADS, "charts")), "staged on the card's volume");
  await files.put("charts", "bay.mbtiles", 2, 4, 2, body("cd"));
  assert.equal(fs.readFileSync(path.join(card, "signalk", "charts", "bay.mbtiles"), "utf8"), "abcd");
});

test("a file is listed with the id it was uploaded under, until another takes its place", async () => {
  const dir = config();
  const files = new Files({ configDir: dir, free: plenty });
  const listed = async () => (await files.list("charts")).files.map((f) => f.upload);
  await files.put("charts", "bay.mbtiles", 0, 4, 2, body("ab"), "mine-1");
  assert.deepEqual(await listed(), []);
  await files.put("charts", "bay.mbtiles", 2, 4, 2, body("cd"), "mine-1");
  assert.deepEqual(await listed(), ["mine-1"]);
  await files.put("charts", "bay.mbtiles", 0, 4, 4, body("efgh"), "theirs");
  assert.deepEqual(await listed(), ["theirs"]);
  await files.put("charts", "bay.mbtiles", 0, 4, 4, body("ijkl"));
  assert.deepEqual(await listed(), [undefined]);
});

test("a file put there by hand since has not the id of the upload it replaced", async () => {
  const dir = config();
  const files = new Files({ configDir: dir, free: plenty });
  const file = path.join(dir, "charts", "bay.mbtiles");
  const listed = async () => (await files.list("charts")).files.map((f) => f.upload);
  const upload = async () => {
    await files.put("charts", "bay.mbtiles", 0, 4, 4, body("abcd"), "mine");
    assert.deepEqual(await listed(), ["mine"]);
    const { atime, mtime } = fs.statSync(file);
    // Longer than a file system's clock may stand still.
    await new Promise((r) => setTimeout(r, 30));
    return { atime, mtime };
  };
  await upload();
  fs.writeFileSync(file, "another size");
  assert.deepEqual(await listed(), [undefined]);
  // The same size, and the time of the one before put on it, as a copy that keeps times does.
  let was = await upload();
  fs.writeFileSync(`${file}.new`, "efgh");
  fs.utimesSync(`${file}.new`, was.atime, was.mtime);
  fs.renameSync(`${file}.new`, file);
  assert.deepEqual(await listed(), [undefined]);
  // Deleted here, and such a one come after it.
  was = await upload();
  await files.remove("charts", "bay.mbtiles", false);
  assert.equal(files.finished.size, 0);
  fs.writeFileSync(file, "efgh");
  fs.utimesSync(file, was.atime, was.mtime);
  assert.deepEqual(await listed(), [undefined]);
});

/** Has `then` run right after the next of `fs`'s `method` whose first path fits `which`, before its caller goes on. */
function after(t, method, which, then) {
  const original = fs.promises[method];
  let ran = false;
  t.mock.method(fs.promises, method, async (...args) => {
    const result = await original(...args);
    if (!ran && which(String(args[0]))) {
      ran = true;
      await then();
    }
    return result;
  });
}

test("a file put there by hand just as an upload takes its place has not its id", async (t) => {
  const dir = config();
  const files = new Files({ configDir: dir, free: plenty });
  const file = path.join(dir, "charts", "bay.mbtiles");
  after(t, "rename", (from) => from.endsWith(".part"), () => {
    const { atime, mtime } = fs.statSync(file);
    fs.writeFileSync(`${file}.new`, "efgh");
    fs.utimesSync(`${file}.new`, atime, mtime);
    fs.renameSync(`${file}.new`, file);
  });
  assert.equal((await files.put("charts", "bay.mbtiles", 0, 4, 4, body("abcd"), "mine")).done, true);
  const [listed] = (await files.list("charts")).files;
  assert.deepEqual([fs.readFileSync(file, "utf8"), listed.upload], ["efgh", undefined]);
});

test("an upload that ends while the folder is listed, or the file before it deleted, keeps its id", async (t) => {
  const dir = config();
  const files = new Files({ configDir: dir, free: plenty });
  const inFolder = (p) => path.basename(p) === "bay.mbtiles";
  const upload = (text, id) => files.put("charts", "bay.mbtiles", 0, text.length, text.length, body(text), id);
  await upload("old", "a");
  after(t, "stat", inFolder, () => upload("newer", "b"));
  assert.equal((await files.list("charts")).files[0].upload, undefined, "the file before, looked at");
  assert.equal((await files.list("charts")).files[0].upload, "b");
  t.mock.restoreAll();
  after(t, "rm", inFolder, () => upload("newest", "c"));
  await files.remove("charts", "bay.mbtiles", false);
  assert.equal((await files.list("charts")).files[0].upload, "c");
});

test("two uploads of one name finished together: the file has the id it came under", async () => {
  const dir = config();
  const files = new Files({ configDir: dir, free: plenty });
  for (let i = 0; i < 50; i++) {
    await Promise.all([
      files.put("charts", "bay.mbtiles", 0, 4, 4, body("aaaa"), "a"),
      files.put("charts", "bay.mbtiles", 0, 8, 8, body("bbbbbbbb"), "b"),
    ]);
    const [{ size, upload }] = (await files.list("charts")).files;
    assert.equal(upload, size === 4 ? "a" : "b");
  }
  // One that cannot be put in place does not hold up the next.
  fs.rmSync(path.join(dir, "charts", "bay.mbtiles"));
  fs.mkdirSync(path.join(dir, "charts", "bay.mbtiles", "full"), { recursive: true });
  await assert.rejects(files.put("charts", "bay.mbtiles", 0, 1, 1, body("a"), "a"));
  assert.equal((await files.put("charts", "other.mbtiles", 0, 1, 1, body("a"), "a")).done, true);
});

test("an upload's id is letters, digits and dashes", async () => {
  const files = new Files({ configDir: config(), free: plenty });
  for (const id of ["", "a b", "x".repeat(65), ["a"], { a: "b" }]) await rejects(files.put("charts", "bay.mbtiles", 0, 1, 1, body("x"), id), 400);
});

test("a name with a line break is not taken, and what is there under one can be seen and deleted", { skip: process.platform === "win32" }, async () => {
  const dir = config();
  const files = new Files({ configDir: dir, free: plenty });
  await rejects(files.put("charts", "a\nb.mbtiles", 0, 1, 1, body("x")), 400);
  // From before they were refused.
  fs.mkdirSync(path.join(dir, UPLOADS, "charts"), { recursive: true });
  fs.mkdirSync(path.join(dir, "charts"));
  fs.writeFileSync(path.join(dir, UPLOADS, "charts", "a\nb.mbtiles.10.part"), "x");
  fs.writeFileSync(path.join(dir, "charts", "c\nd.mbtiles"), "x");
  assert.deepEqual((await files.list("charts")).uploads, [{ name: "a\nb.mbtiles", size: 10, received: 1 }]);
  await files.remove("charts", "a\nb.mbtiles", true);
  await files.remove("charts", "c\nd.mbtiles", false);
  const listed = await files.list("charts");
  assert.deepEqual([listed.files, listed.uploads], [[], []]);
});

test("the plugins' folders are refused in capitals too, which a card's file system takes for the same", async () => {
  const dir = config();
  const files = new Files({ configDir: dir, free: plenty });
  await rejects(files.put("Plugin-Config-Data", "charts.json", 0, 2, 2, body("{}")), 400);
  await rejects(files.list("NODE_MODULES"), 400);
  assert.deepEqual(fs.readdirSync(dir), []);
});

test("the folders are the data folders there are, and charts always", async () => {
  const dir = config();
  fs.mkdirSync(path.join(dir, "applicationData"));
  fs.mkdirSync(path.join(dir, "node_modules"));
  fs.mkdirSync(path.join(dir, "plugin-config-data"));
  fs.mkdirSync(path.join(dir, UPLOADS));
  fs.writeFileSync(path.join(dir, "settings.json"), "{}");
  const files = new Files({ configDir: dir, free: plenty });
  assert.deepEqual(await files.folders(), ["applicationData", "charts"]);
  await rejects(files.list("nothing-here"), 404);
  const none = new Files({ configDir: path.join(dir, "missing"), free: plenty });
  assert.deepEqual(await none.folders(), ["charts"]);
  // The folder offered is one that can be listed, and so uploaded into.
  assert.deepEqual((await none.list("charts")).files, []);
  assert.ok(fs.existsSync(path.join(dir, "missing", "charts")));
});

test("the room is the volume's own when none is given", async () => {
  const dir = config();
  fs.mkdirSync(path.join(dir, "charts"));
  const listed = await new Files({ configDir: dir }).list("charts");
  assert.ok(listed.free > 0);
});
