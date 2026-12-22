// SPDX-License-Identifier: EUPL-1.2
"use strict";

const test = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const vm = require("node:vm");
const { Readable } = require("node:stream");
const { Files, FilesError, bytes } = require("../lib/files");
const { until } = require("./helpers");

const API = "/plugins/pocketsk-android-bridge/files";

/** As much of an element as the page's script uses. */
function element() {
  return {
    children: [],
    textContent: "",
    append(...e) { this.children.push(...e); },
    replaceChildren(...e) { this.children = e; },
    classList: { add() {}, remove() {} },
  };
}

/**
 * The files page's own script, run against lib/files.js in a directory of its own: `drop(request)`
 * says which requests lose their answer on the way back, the server having done them, and
 * `asked` keeps every upload request in order.
 */
function page(t, { drop = () => false, before = () => {} } = {}) {
  const configDir = fs.mkdtempSync(path.join(os.tmpdir(), "page-"));
  t.after(() => fs.rmSync(configDir, { recursive: true, force: true }));
  for (const f of ["charts", "tiles"]) fs.mkdirSync(path.join(configDir, f));
  const files = new Files({ configDir, free: async () => 1024 ** 4 });
  const asked = [];
  const elements = new Map();
  const $ = (id) => elements.get(id) ?? elements.set(id, element()).get(id);
  const answer = (status, body) => ({ status, ok: status < 300, json: async () => body });
  const fetch = async (url, { method = "GET", body } = {}) => {
    const at = new URL(url, "http://phone");
    const [folder, name] = at.pathname.slice(API.length + 1).split("/").map(decodeURIComponent);
    const request = { method, folder, name, offset: bytes(at.searchParams.get("offset")) };
    if (method === "PUT") asked.push(request);
    await before(request);
    let res;
    try {
      if (method === "GET") res = answer(200, folder ? await files.list(folder) : { folders: await files.folders() });
      else if (method === "DELETE") res = answer(200, await files.remove(folder, name, at.searchParams.get("upload") === "1"));
      else res = answer(200, await files.put(folder, name, request.offset, bytes(at.searchParams.get("total")), body.length, Readable.from([body]), at.searchParams.get("id")));
    } catch (e) {
      if (!(e instanceof FilesError)) throw e;
      res = answer(e.status, { message: e.message, ...e.extra });
    }
    if (drop(request)) throw new TypeError("Failed to fetch");
    return res;
  };
  const html = fs.readFileSync(path.join(__dirname, "../public/index.html"), "utf8");
  // Its one script, between the tags as index.html writes them.
  const script = html.slice(html.indexOf("<script>") + "<script>".length, html.lastIndexOf("</script>"))
    // Pieces a test can hold: the page's own are of 16 MB.
    .replace("16 * 1024 * 1024", "4");
  vm.runInNewContext(script, {
    document: { getElementById: $, createElement: element },
    Option: function (text) { return { text }; },
    confirm: () => true,
    setTimeout: (fn) => setImmediate(fn),
    fetch,
  });
  const file = (name, text) => ({ name, size: text.length, slice: (a, b) => Buffer.from(text).subarray(a, b) });
  const read = (folder, name) => fs.readFileSync(path.join(configDir, folder, name), "utf8");
  const labels = () => $("queue").children.map((line) => line.children[0].textContent);
  return { $, asked, configDir, file, read, labels, error: () => $("error").textContent, offsets: () => asked.map((a) => a.offset) };
}

test("the last piece's answer lost on the way: the file is there, and is not sent again", async (t) => {
  const p = page(t, { drop: (r) => r.method === "PUT" && r.offset === 8 });
  await p.$("pick").onchange({ target: { files: [p.file("bay.mbtiles", "0123456789")] } });
  assert.deepEqual(p.offsets(), [0, 4, 8]);
  assert.equal(p.read("charts", "bay.mbtiles"), "0123456789");
  assert.match(p.labels()[0], /^bay\.mbtiles: done/);
  assert.equal(p.error(), "");
});

test("the same, and the server cannot be asked at first either", async (t) => {
  let deaf = 0;
  const p = page(t, {
    drop: (r) => {
      if (deaf === 0 && r.method === "PUT" && r.offset === 8) deaf = 1;
      return deaf > 0 && deaf++ < 4;
    },
  });
  await p.$("pick").onchange({ target: { files: [p.file("bay.mbtiles", "0123456789")] } });
  assert.equal(p.offsets().filter((o) => o === 0).length, 1, "never from the start again");
  assert.equal(p.read("charts", "bay.mbtiles"), "0123456789");
  assert.match(p.labels()[0], /done/);
});

test("another file of the same name and size is not taken for the one being sent", async (t) => {
  for (const when of ["there before", "come meanwhile"]) {
    let lost = false;
    const file = (p) => path.join(p.configDir, "charts", "bay.mbtiles");
    const p = page(t, {
      // The first piece never reached the server: nothing of the upload is there, only the other file.
      before: (r) => {
        if (r.method === "PUT" && r.offset === 0 && !lost) {
          lost = true;
          if (when === "come meanwhile") fs.writeFileSync(file(p), "otherother");
          throw new TypeError("Failed to fetch");
        }
      },
    });
    if (when === "there before") fs.writeFileSync(file(p), "otherother");
    await p.$("pick").onchange({ target: { files: [p.file("bay.mbtiles", "0123456789")] } });
    assert.deepEqual(p.offsets(), [0, 0, 4, 8], when);
    assert.equal(p.read("charts", "bay.mbtiles"), "0123456789", when);
  }
});

test("the files go into the folder they were dropped on, whichever is shown by then", async (t) => {
  const p = page(t, {
    before: (r) => {
      if (r.method === "PUT" && r.offset === 4) p.$("folder").onchange({ target: { value: "tiles" } });
    },
    drop: (r) => r.method === "PUT" && r.offset === 4 && r.name === "a.mbtiles",
  });
  await p.$("pick").onchange({ target: { files: [p.file("a.mbtiles", "0123456789"), p.file("b.mbtiles", "abcdef")] } });
  assert.deepEqual(p.asked.map((a) => `${a.folder}/${a.name}@${a.offset}`), [
    "charts/a.mbtiles@0", "charts/a.mbtiles@4", "charts/a.mbtiles@8", "charts/b.mbtiles@0", "charts/b.mbtiles@4",
  ]);
  assert.equal(p.read("charts", "a.mbtiles"), "0123456789");
  assert.equal(p.read("charts", "b.mbtiles"), "abcdef");
  assert.deepEqual(fs.readdirSync(path.join(p.configDir, "tiles")), []);
  assert.deepEqual(p.$("files").children, [], "the page shows the folder chosen, not the one written to");
});

test("Delete deletes in the folder its row was shown for", async (t) => {
  const p = page(t);
  for (const f of ["charts", "tiles"]) fs.writeFileSync(path.join(p.configDir, f, "same.mbtiles"), f);
  await p.$("folder").onchange({ target: { value: "charts" } });
  await until(() => p.$("files").children.length === 1);
  const button = p.$("files").children[0].children.at(-1).children[0];
  p.$("folder").onchange({ target: { value: "tiles" } });
  await button.onclick();
  assert.equal(fs.existsSync(path.join(p.configDir, "charts", "same.mbtiles")), false);
  assert.equal(p.read("tiles", "same.mbtiles"), "tiles");
});
