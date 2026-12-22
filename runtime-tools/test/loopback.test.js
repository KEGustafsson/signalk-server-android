// SPDX-License-Identifier: EUPL-1.2
"use strict";

const test = require("node:test");
const assert = require("node:assert/strict");
const { spawn } = require("node:child_process");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");

const PRELOAD = path.join(__dirname, "..", "preload", "loopback.js");
const m = require(PRELOAD);

function tmp() {
  return fs.mkdtempSync(path.join(os.tmpdir(), "pocketsk-loopback-"));
}

/** Runs [script] in a node that loads the preload as the app's do, [loopback] or not; its stdout. */
function run(script, { loopback, cwd } = {}) {
  const env = { ...process.env, NODE_OPTIONS: `--require="${PRELOAD}"` };
  if (loopback) env[m.ENV] = "1";
  else delete env[m.ENV];
  return new Promise((ok, fail) => {
    const child = spawn(process.execPath, ["-e", script], { env, cwd, stdio: ["ignore", "pipe", "inherit"] });
    let out = "";
    child.stdout.on("data", (d) => (out += d));
    child.on("error", fail);
    child.on("exit", (code) => (code === 0 ? ok(out.trim()) : fail(new Error(`exit ${code}: ${out}`))));
  });
}

test("loopback addresses are told from the rest", () => {
  for (const h of ["localhost", "LOCALHOST", "127.0.0.1", "127.1.2.3", "::1", "[::1]", "0:0:0:0:0:0:0:1"]) {
    assert.ok(m.isLoopback(h), h);
  }
  for (const h of ["0.0.0.0", "::", "192.168.1.9", "10.0.0.2", "fe80::1", "128.0.0.1", "127.0.0", "", undefined, null, 3000]) {
    assert.ok(!m.isLoopback(h), String(h));
  }
});

test("a TCP port about to be bound beyond the loopback moves to it, nothing else does", () => {
  const to = (address, port, addressType, fd, hasHandle = false) => m.loopbackAddress(address, port, addressType, fd, hasHandle);
  const loop = { address: "127.0.0.1", addressType: 4 };
  assert.deepEqual(to(null, 3000, 4, undefined), loop, "every interface");
  assert.deepEqual(to("0.0.0.0", 3000, 4, undefined), loop);
  assert.deepEqual(to("::", 0, 6, undefined), loop);
  assert.deepEqual(to("192.168.1.9", 3000, 4, undefined), loop);
  assert.deepEqual(to("127.0.0.1", 3000, 4, undefined), { address: "127.0.0.1", addressType: 4 });
  assert.deepEqual(to("::1", 3000, 6, undefined), { address: "::1", addressType: 6 });
  assert.deepEqual(to("/data/x.sock", -1, -1, undefined), { address: "/data/x.sock", addressType: -1 }, "a Unix socket");
  assert.deepEqual(to(null, null, null, 3), { address: null, addressType: null }, "a descriptor");
  assert.deepEqual(to(null, -1, -1, undefined, true), { address: null, addressType: -1 }, "a handle given");
  assert.deepEqual(to(null, 3000, 4, undefined, true), { address: null, addressType: 4 }, "a cluster primary's handle");
});

/**
 * Every form of `listen` that opens a TCP port, each one's bound address in order. The forms
 * reviews found past an argument parser are among them: a port with a path, a null `_handle`,
 * options inside `handle`.
 */
const FORMS = `
  const http = require("node:http"), net = require("node:net");
  const sock = ${JSON.stringify(path.join(os.tmpdir(), "pocketsk-unused.sock"))};
  const forms = [
    (s, cb) => s.listen(0, cb),
    (s, cb) => s.listen(cb),
    (s, cb) => s.listen({ port: 0 }, cb),
    (s, cb) => s.listen(0, "0.0.0.0", cb),
    (s, cb) => s.listen(0, "0.0.0.0", 511, cb),
    (s, cb) => s.listen({ port: 0, path: sock }, cb),
    (s, cb) => s.listen({ port: 0, _handle: null }, cb),
    (s, cb) => s.listen({ handle: { port: 0 } }, cb),
  ];
  (async () => {
    const out = [];
    for (const [i, form] of forms.entries()) {
      const s = i === 0 ? http.createServer() : net.createServer();
      await new Promise((ok, fail) => { s.once("error", fail); form(s, ok); });
      out.push(s.address().address);
      await new Promise((ok) => s.close(ok));
    }
    console.log(JSON.stringify(out));
  })().catch((e) => { console.error(e); process.exit(1); });`;

test("every TCP listener started with the variable is on 127.0.0.1, and without it everywhere", async () => {
  const kept = JSON.parse(await run(FORMS, { loopback: true }));
  assert.deepEqual(kept, Array(kept.length).fill("127.0.0.1"));
  const open = JSON.parse(await run(FORMS, { loopback: false }));
  assert.equal(open.length, kept.length);
  for (const address of open) assert.ok(address === "::" || address === "0.0.0.0", address);
});

test("the IPv6 wildcards are kept to 127.0.0.1 too", async () => {
  // Only with the variable: without it they need IPv6, which not every machine the tests run on has.
  const script = `
    const net = require("node:net");
    const a = net.createServer(), b = net.createServer();
    a.listen(0, "::", () => b.listen({ port: 0, host: "::", ipv6Only: true }, () => {
      console.log(JSON.stringify([a.address().address, b.address().address])); a.close(); b.close();
    }));`;
  assert.deepEqual(JSON.parse(await run(script, { loopback: true })), ["127.0.0.1", "127.0.0.1"]);
});

test("a loopback name or address asked for stays as it was", async () => {
  const script = `
    const net = require("node:net");
    const a = net.createServer(), b = net.createServer();
    a.listen(0, "localhost", () => b.listen(0, "127.0.0.2", () => {
      console.log(JSON.stringify([a.address().address, b.address().address])); a.close(); b.close();
    }));`;
  const [a, b] = JSON.parse(await run(script, { loopback: true }));
  assert.ok(a === "127.0.0.1" || a === "::1", a);
  assert.equal(b, "127.0.0.2");
});

test("a Unix socket still listens where it was asked to", async () => {
  const sock = path.join(tmp(), "s.sock");
  const script = `
    const s = require("node:net").createServer();
    s.listen(${JSON.stringify(sock)}, () => { console.log(s.address()); s.close(); });`;
  assert.equal(await run(script, { loopback: true }), sock);
});

test("signalk-server's announcements are stopped, and nothing else under their names", async () => {
  const root = tmp();
  const write = (file, text) => {
    fs.mkdirSync(path.dirname(file), { recursive: true });
    fs.writeFileSync(file, text);
    return file;
  };
  // As signalk-server 2.35 and 2.0 have them: the first names each interface, the second each file.
  const server = (dir, suffix) => {
    const at = path.join(root, dir, "node_modules", "signalk-server", suffix === "" ? "dist" : "lib");
    write(path.join(at, "mdns.js"), 'module.exports = () => "advertising";');
    write(path.join(at, "interfaces", "mfd_webapp.js"), 'module.exports = () => ({ start: () => "multicasting" });');
    write(path.join(at, "interfaces", "tcp.js"), 'module.exports = () => ({ start: () => "listening" });');
    write(path.join(at, "interfaces", "index.js"), `for (const n of ["mfd_webapp", "tcp"]) exports[n] = require("./" + n + "${suffix}");`);
    return write(path.join(at, "index.js"), `
      const all = require("./interfaces");
      module.exports = [String(require("./mdns")({})), ...Object.keys(all).map((n) => String(all[n]({}).start()))];`);
  };
  const servers = [server("new", ""), server("old", ".js")];
  write(path.join(root, "other", "mdns.js"), 'module.exports = () => "a plugin\'s own";');
  write(path.join(root, "other", "mfd_webapp.js"), 'module.exports = "a plugin\'s too";');
  const other = write(path.join(root, "other", "index.js"), 'module.exports = [require("./mdns")({}), require("./mfd_webapp")];');
  const script = `console.log(JSON.stringify(${JSON.stringify([...servers, other])}.map((f) => require(f))))`;
  const plugins = ["a plugin's own", "a plugin's too"];
  const quiet = ["undefined", "undefined", "listening"];
  assert.deepEqual(JSON.parse(await run(script, { loopback: true })), [quiet, quiet, plugins]);
  const loud = ["advertising", "multicasting", "listening"];
  assert.deepEqual(JSON.parse(await run(script, { loopback: false })), [loud, loud, plugins]);
});

/** A script that prints the address it listens on, for what the tests below start. */
const LISTENER = `const s = require("node:net").createServer();
  s.listen(0, () => { console.log(s.address().address); s.close(); });`;

test("a socket bound before it is given to a server is bound again on the loopback, at its port", async () => {
  // The handles net.Server.listen takes: Node 24's BoundSocket, and what it is made of, which every
  // Node has; a descriptor of one; and one bound to the loopback already, which stays.
  const script = `
    const net = require("node:net");
    process.noDeprecation = true;
    const { TCP, constants } = process.binding("tcp_wrap");
    const bound = (host) => { const h = new TCP(constants.SERVER); h.bind(host, 0); const at = {}; h.getsockname(at); return [h, at.port]; };
    const listen = (given, port) => new Promise((ok, fail) => {
      const s = net.createServer().once("error", fail);
      s.listen(given, () => { const at = s.address(); s.close(() => ok([at.address, port === null || at.port === port])); });
    });
    (async () => {
      const out = [];
      const [wide, widePort] = bound("0.0.0.0");
      out.push(await listen({ handle: wide }, widePort));
      const [own, ownPort] = bound("127.0.0.2");
      out.push(await listen(own, ownPort));
      out.push(await listen(new TCP(constants.SERVER), null));
      const [fd, fdPort] = bound("0.0.0.0");
      out.push(await listen({ fd: fd.fd }, fdPort));
      if (net.BoundSocket) {
        const b = new net.BoundSocket({ host: "0.0.0.0", port: 0 });
        out.push(await listen(b, b.address().port));
      }
      console.log(JSON.stringify(out));
      process.exit(0);
    })().catch((e) => { console.error(e); process.exit(1); });`;
  const [wide, own, unbound, fd, socket] = JSON.parse(await run(script, { loopback: true }));
  assert.deepEqual(wide, ["127.0.0.1", true]);
  assert.deepEqual(own, ["127.0.0.2", true]);
  assert.deepEqual(unbound, ["127.0.0.1", true]);
  assert.deepEqual(fd, ["127.0.0.1", true]);
  if (socket) assert.deepEqual(socket, ["127.0.0.1", true]);
});

test("boundBeyond: only a TCP socket bound beyond the phone, or nowhere yet", () => {
  const handle = (at, error = 0) => ({ getsockname: (out) => { Object.assign(out, at); return error; } });
  assert.equal(m.boundBeyond(handle({ address: "0.0.0.0", port: 3000 })), 3000);
  assert.equal(m.boundBeyond(handle({ address: "::", port: 3000 })), 3000);
  assert.equal(m.boundBeyond(handle({ address: "127.0.0.1", port: 3000 })), null);
  assert.equal(m.boundBeyond(handle({}, -9)), 0);
  assert.equal(m.boundBeyond({}), null, "a Unix socket's");
  assert.equal(m.boundBeyond(null), null);
});

test("a cluster's workers listen on the loopback, whoever hands out the connections", async () => {
  const file = path.join(tmp(), "cluster.js");
  fs.writeFileSync(file, `
    const cluster = require("node:cluster");
    if (cluster.isPrimary) {
      const got = [];
      for (let i = 0; i < 2; i++) cluster.fork();
      cluster.on("message", (w, address) => {
        got.push(address);
        if (got.length === 2) { console.log(JSON.stringify(got)); process.exit(0); }
      });
      cluster.on("exit", (w, code) => { if (got.length < 2) { console.error("a worker ended", code); process.exit(1); } });
    } else {
      const s = require("node:net").createServer();
      s.listen(0, () => process.send(s.address().address));
    }`);
  for (const policy of ["none", "rr"]) {
    const script = `process.env.NODE_CLUSTER_SCHED_POLICY = "${policy}"; process.argv[1] = ${JSON.stringify(file)};
      const c = require("node:cluster"); c.setupPrimary({ exec: ${JSON.stringify(file)}, execArgv: [] }); require(${JSON.stringify(file)});`;
    assert.deepEqual(JSON.parse(await run(script, { loopback: true })), ["127.0.0.1", "127.0.0.1"], policy);
  }
});

test("a worker thread stays on the loopback whatever environment it is given", async () => {
  // The last one after the plugin has emptied this process's own of what keeps it here.
  const script = `
    const { Worker, SHARE_ENV } = require("node:worker_threads");
    const code = ${JSON.stringify(`const { parentPort } = require("node:worker_threads"); const s = require("node:net").createServer();
      s.listen(0, () => { parentPort.postMessage([s.address().address, process.env.MINE ?? null]); s.close(); });`)};
    const run = (options) => new Promise((ok, fail) => new Worker(code, { eval: true, ...options }).once("message", ok).once("error", fail));
    (async () => {
      const out = [await run(), await run({ env: { MINE: "1" } }), await run({ env: { POCKETSK_LOOPBACK: "0", NODE_OPTIONS: "--no-warnings" } })];
      out.push(await run({ env: SHARE_ENV }), await run({ env: null, execArgv: [] }));
      out.push(await run({ env: Object.create({ ...process.env }) }), await run({ env: Object.assign(Object.create(process.env), { MINE: "2" }) }));
      delete process.env.POCKETSK_LOOPBACK; delete process.env.NODE_OPTIONS;
      out.push(await run());
      out.push(await run({ env: SHARE_ENV }));
      const esm = await import("node:worker_threads");
      out.push([String(esm.Worker === Worker), null]);
      console.log(JSON.stringify(out));
    })().catch((e) => { console.error(e); process.exit(1); });`;
  const out = JSON.parse(await run(script, { loopback: true }));
  assert.deepEqual(out.pop(), ["true", null], "an ES module's Worker is the same one");
  assert.deepEqual(out.map(([address]) => address), Array(out.length).fill("127.0.0.1"));
  assert.equal(out[1][1], "1", "its own environment is still there");
  assert.equal(out[6][1], "2", "and beside what it inherits, which a thread is not given");
});

test("a child process stays on the loopback whatever environment it is given", async () => {
  const file = path.join(tmp(), "listen.js");
  fs.writeFileSync(file, LISTENER);
  const script = `
    const cp = require("node:child_process");
    const node = process.execPath, file = ${JSON.stringify(file)}, env = { MINE: "1" };
    const text = (child) => new Promise((ok, fail) => { let s = ""; child.stdout.on("data", (d) => (s += d)); child.on("error", fail).on("close", () => ok(s.trim())); });
    const quoted = [node, file].map((s) => JSON.stringify(s)).join(" ");
    (async () => {
      const all = async () => [
        await text(cp.spawn(node, [file], { env })),
        await text(cp.fork(file, [], { env, silent: true })),
        await text(cp.exec(quoted, { env })),
        cp.spawnSync(node, [file], { env }).stdout.toString().trim(),
        cp.execFileSync(node, [file], { env }).toString().trim(),
        cp.execSync(quoted, { env }).toString().trim(),
        await text(cp.spawn(node, [file])),
        cp.spawnSync(node, [file]).stdout.toString().trim(),
        // A child of a child.
        await text(cp.spawn(node, ["-e", 'process.stdout.write(require("node:child_process").execFileSync(process.execPath, [process.argv[1]], { env: {} }))', file], { env })),
      ];
      const out = await all();
      delete process.env.POCKETSK_LOOPBACK; process.env.NODE_OPTIONS = "--no-warnings";
      out.push(...await all());
      console.log(JSON.stringify(out));
    })().catch((e) => { console.error(e); process.exit(1); });`;
  const out = JSON.parse(await run(script, { loopback: true }));
  assert.equal(out.length, 18);
  assert.deepEqual(out, Array(18).fill("127.0.0.1"));
});

test("kept: an environment that keeps its process here is not touched, any other gets what it lacks", () => {
  const load = `--require="${PRELOAD}"`;
  // The phone names the file by another path than the one it was loaded from.
  const usual = { [m.ENV]: "1", NODE_OPTIONS: '--max-old-space-size=512 --require="/data/user/0/fi.pocketsk/preload/loopback.js"' };
  assert.equal(m.kept(usual), usual);
  const pairs = Object.entries(usual).map(([k, v]) => `${k}=${v}`);
  assert.equal(m.keptPairs(pairs), pairs);
  assert.deepEqual(m.kept({ A: "1" }), { A: "1", [m.ENV]: "1", NODE_OPTIONS: load });
  assert.deepEqual(m.kept({ [m.ENV]: "0", NODE_OPTIONS: "--no-warnings" }), { [m.ENV]: "1", NODE_OPTIONS: `${load} --no-warnings` });
  assert.deepEqual(m.kept(Object.create({ A: "1" })).A, "1", "inherited names go with it, as Node takes them");
  const inherited = Object.create(usual);
  assert.deepEqual(m.kept(inherited), usual, "what is only inherited is made its own");
  // This file named elsewhere than in a --require does not load it.
  for (const other of ["--redirect-warnings=/tmp/preload/loopback.js", '--title="--require /x/preload/loopback.js"', "--require=/x/preload/loopback.js.bak", "--require=/x/mypreload/loopback.js"]) {
    assert.equal(m.kept({ [m.ENV]: "1", NODE_OPTIONS: other }).NODE_OPTIONS, `${load} ${other}`);
  }
  for (const same of ["-r /x/preload/loopback.js", "--no-warnings --require /x/preload/loopback.js", '--require "/a b/preload/loopback.js"', '"--require=C:\\\\x\\\\preload\\\\loopback.js"']) {
    const env = { [m.ENV]: "1", NODE_OPTIONS: same };
    assert.equal(m.kept(env), env, same);
  }
  assert.deepEqual(m.keptPairs(["A=b=c"]), ["A=b=c", `${m.ENV}=1`, `NODE_OPTIONS=${load}`]);
  assert.deepEqual(m.keptPairs(undefined), [`${m.ENV}=1`, `NODE_OPTIONS=${load}`]);
});

test("installing twice wraps once, and without the variable nothing is wrapped", async () => {
  // In a process of its own: what it wraps would stay for every other test here.
  const script = `
    const net = require("node:net"), cp = require("node:child_process"), wt = require("node:worker_threads"), Module = require("node:module");
    const now = () => [net.Server.prototype._listen2, net._createServerHandle, cp.ChildProcess.prototype.spawn, cp.spawnSync, wt.Worker, Module._load];
    const before = now();
    const first = require(${JSON.stringify(PRELOAD)}).install();
    console.log(JSON.stringify([first, now().filter((f, i) => f === before[i]).length]));`;
  assert.deepEqual(JSON.parse(await run(script, { loopback: true })), [false, 6]);
  assert.deepEqual(JSON.parse(await run(script, { loopback: false })), [true, 0]);
});

test("a Node that cannot be kept on the loopback does not go on", async () => {
  const strip = path.join(tmp(), "strip.js");
  fs.writeFileSync(strip, 'delete require("node:net")._createServerHandle;');
  const child = spawn(process.execPath, ["-r", strip, "-r", PRELOAD, "-e", 'console.log("running")'], { env: { ...process.env, NODE_OPTIONS: "", [m.ENV]: "1" } });
  let out = "";
  let err = "";
  child.stdout.on("data", (d) => (out += d));
  child.stderr.on("data", (d) => (err += d));
  const code = await new Promise((ok) => child.on("close", ok));
  assert.equal(code, 78);
  assert.equal(out, "");
  assert.match(err, /could not keep this process on the loopback/);
});
