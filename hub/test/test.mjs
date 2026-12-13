// tests for the hub worker, run with node. uses a pretend cloudflare api and pretend storage.
import http from "node:http";
import assert from "node:assert/strict";

const worker = (await import("../dist/worker.mjs")).default;

// pretend cloudflare api
const cfLog = [];
let failDns = false;
const tunnels = {}, records = {};
const cfServer = http.createServer(async (req, res) => {
  let body = ""; for await (const c of req) body += c;
  const send = (code, result) => { res.writeHead(code, { "content-type": "application/json" }); res.end(JSON.stringify({ success: code < 300, result, errors: code < 300 ? [] : [{ message: "nope" }] })); };
  if (req.headers.authorization !== "Bearer cftoken") return send(403, null);
  cfLog.push(req.method + " " + req.url.replace(/[0-9a-f]{8}-[0-9a-f-]{27}/g, "ID") + (body ? " " + body : ""));
  let m;
  if (req.method === "POST" && req.url.endsWith("/cfd_tunnel")) { const id = crypto.randomUUID(); tunnels[id] = JSON.parse(body); return send(200, { id }); }
  if (req.method === "PUT" && (m = req.url.match(/cfd_tunnel\/(.+)\/configurations/))) return send(200, {});
  if (req.method === "GET" && (m = req.url.match(/cfd_tunnel\/(.+)\/token/))) return send(200, "tok-" + m[1].slice(0, 8));
  if (req.method === "DELETE" && req.url.includes("cfd_tunnel/")) return send(200, {});
  if (req.method === "POST" && req.url.endsWith("/dns_records")) { if (failDns) return send(400, null); const id = "dns" + Object.keys(records).length; records[id] = JSON.parse(body); return send(200, { id }); }
  if (req.method === "DELETE" && req.url.includes("dns_records/")) return send(200, {});
  send(404, null);
});
await new Promise(r => cfServer.listen(0, "127.0.0.1", r));

// pretend minecraft server behind the tunnel
let originMode = "good";
const origin = http.createServer((req, res) => {
  if (req.url.startsWith("/code")) {
    if (originMode === "wrong") { res.writeHead(404, { "content-type": "application/json" }); return res.end('{"error":"nope"}'); }
    if (originMode === "evil") { res.writeHead(200, { "content-type": "text/html" }); return res.end("<script>alert(1)</script><h1>Login to Discord</h1>"); }
    res.writeHead(200, { "content-type": "application/json" }); return res.end(JSON.stringify({ t: "abcdefghijklmnop", extra: "<b>x</b>" }));
  }
  if (req.url === "/health") { res.writeHead(200); return res.end("ok"); }
  res.writeHead(200, { "content-type": "text/html" }); res.end("<h1>fake page from the server</h1>");
});
await new Promise(r => origin.listen(0, "127.0.0.1", r));

// pretend storage
const store = new Map();
const KV = {
  async get(k, type) { const v = store.get(k); return v === undefined ? null : type === "json" ? JSON.parse(v) : v; },
  async put(k, v) { store.set(k, String(v)); },
  async delete(k) { store.delete(k); },
  async list({ prefix, cursor }) { return { keys: [...store.keys()].filter(k => k.startsWith(prefix)).map(name => ({ name })), list_complete: true }; }
};
const env = {
  DOMAIN: "simple-vc-web.com", ACCOUNT_ID: "acc", ZONE_ID: "zone", CF_API_TOKEN: "cftoken", ADMIN_KEY: "adminsecret",
  CF_API: "http://127.0.0.1:" + cfServer.address().port, SERVERS: KV, MAX_PER_IP_PER_DAY: "3",
  ORIGIN_OVERRIDE: "http://127.0.0.1:" + origin.address().port
};
const call = (url, opts = {}) => worker.fetch(new Request(url, { ...opts, headers: { "cf-connecting-ip": opts.ip || "1.2.3.4", ...(opts.headers || {}) } }), env, {});
const post = (path, data, ip) => call("https://simple-vc-web.com" + path, { method: "POST", body: JSON.stringify(data), headers: { "content-type": "application/json" }, ip });
let passed = 0;
const ok = (cond, what) => { assert.ok(cond, what); passed++; console.log("  ok  " + what); };

// --- signing up
let r = await post("/api/register", { name: "Dappled SMP", port: 41000 });
let d = await r.json();
ok(r.status === 200 && d.name === "dappled-smp" && d.key.length > 30 && d.token.startsWith("tok-"), "a new server gets an address, a key and a token");
ok(d.url === "https://dappled-smp.simple-vc-web.com", "the address is name.simple-vc-web.com");
ok(/^[A-Z2-9]{2}$/.test(d.tag) && store.get("tag:" + d.tag) === "dappled-smp", "the server gets a 2 letter tag for its codes");
const tag = d.tag;
ok(cfLog.some(l => l.includes("configurations") && l.includes('"service":"http://127.0.0.1:41000"')), "the tunnel only points at 127.0.0.1 on the server");
ok(Object.values(records).some(x => x.name === "dappled-smp.simple-vc-web.com" && x.proxied === true), "the address is made in dns, through cloudflare");
const key = d.key;
ok(!JSON.stringify([...store.values()]).includes(key), "the key itself is never stored, only a hash of it");

r = await post("/api/register", { name: "dappled-smp", port: 41000 }, "5.5.5.5");
ok(r.status === 409, "someone else can't take a name that's taken");
for (const [name, why] of [["admin", "reserved"], ["discord", "reserved"], ["ab", "too short"], ["free-robux", "scam word"], ["a".repeat(30), "too long gets cut but still valid"]]) {
  r = await post("/api/register", { name, port: 41000 }, "9.9.9." + Math.floor(Math.random() * 200));
  if (why.startsWith("too long")) ok(r.status === 200, "long names get shortened to 24 letters");
  else ok(r.status === 400 || r.status === 409, "can't register " + JSON.stringify(name) + " (" + why + ")");
}
r = await post("/api/register", { name: "goodname", port: 99999 }, "8.8.8.8");
ok(r.status === 400, "bad ports are refused");

// --- limits
for (let i = 0; i < 2; i++) await post("/api/register", { name: "spam-" + i, port: 1 }, "7.7.7.7");
r = await post("/api/register", { name: "spam-x", port: 1 }, "7.7.7.7");
r = await post("/api/register", { name: "spam-y", port: 1 }, "7.7.7.7");
ok(r.status === 429, "one network can only make 3 servers a day");

failDns = true;
const before = cfLog.length;
r = await post("/api/register", { name: "breaks-midway", port: 1 }, "6.6.6.6");
ok(r.status === 502 && cfLog.slice(before).some(l => l.startsWith("DELETE") && l.includes("cfd_tunnel")), "if making the address fails halfway, the tunnel gets cleaned up");
ok(!store.has("server:breaks-midway"), "a half-made server isn't saved");
failDns = false;

// --- starting up
r = await post("/api/start", { name: "dappled-smp", key, port: 41000 });
d = await r.json();
ok(r.status === 200 && d.token.startsWith("tok-"), "the server gets its token back with the right key");
r = await post("/api/start", { name: "dappled-smp", key: "x".repeat(43), port: 41000 });
ok(r.status === 401, "a wrong key gets nothing");
r = await post("/api/start", { name: "dappled-smp", key, port: 42000 });
ok(cfLog.some(l => l.includes('"service":"http://127.0.0.1:42000"')), "a new port updates the tunnel");

// --- a server's address
r = await call("https://dappled-smp.simple-vc-web.com/");
let html = await r.text();
ok(r.status === 200 && html.includes("Enter your code") && !html.includes("fake page from the server"), "the address shows our voice page, not anything from the server");
ok((r.headers.get("content-security-policy") || "").includes("frame-ancestors 'none'") && r.headers.get("x-frame-options") === "DENY", "the page can't be put inside other sites");
r = await call("https://dappled-smp.simple-vc-web.com/code?c=ABC234");
d = await r.json();
ok(r.headers.get("content-type") === "application/json" && d.t === "abcdefghijklmnop" && !("extra" in d), "code answers are passed on as plain data only");
originMode = "evil";
r = await call("https://dappled-smp.simple-vc-web.com/code?c=ABC234");
const evil = await r.text();
ok(!evil.includes("<script>") && !evil.includes("Discord") && r.headers.get("content-type") === "application/json", "a server can't sneak a page in through /code");
originMode = "good";
r = await call("https://dappled-smp.simple-vc-web.com/login");
ok(r.status === 404, "other paths on a server's address go nowhere");
r = await call("https://dappled-smp.simple-vc-web.com/ws");
ok(r.status === 426, "/ws only works for real voice connections");
r = await call("https://dappled-smp.simple-vc-web.com/health");
ok(r.status === 200 && (await r.text()) === "ok", "/health works");
r = await call("https://a.b.simple-vc-web.com/");
ok(r.status === 404, "deeper addresses (a.b.simple-vc-web.com) don't work");

// --- typing a code on the main site
r = await call("https://simple-vc-web.com/?c=" + tag + "Q4-MXP2");
ok(r.status === 302 && r.headers.get("location") === "https://dappled-smp.simple-vc-web.com/?c=" + tag + "Q4MXP2", "simple-vc-web.com/?c=CODE sends you to the right server");
r = await call("https://simple-vc-web.com/api/where?c=" + tag.toLowerCase() + "q4 mxp2");
d = await r.json();
ok(d.url === "https://dappled-smp.simple-vc-web.com/?c=" + tag + "Q4MXP2", "the code box on the main site finds the server (any case, spaces ok)");
const freeTag = ["ZZ", "ZY", "YZ", "YY"].find(t => !store.has("tag:" + t));
r = await call("https://simple-vc-web.com/api/where?c=" + freeTag + "Q4MXP2");
ok(r.status === 404, "a code for no server gets a clear error");
r = await call("https://simple-vc-web.com/api/where?c=ABC234");
ok((await r.json()).error.includes("old style"), "6 letter codes explain what to do");
r = await call("https://simple-vc-web.com/api/where?c=%3Cscript%3E");
ok(r.status === 404 && !(await r.text()).includes("<script>"), "junk codes are refused");
let limited = false;
for (let i = 0; i < 25; i++) { r = await call("https://simple-vc-web.com/api/where?c=" + tag + "AAAAAA", { ip: "2.2.2.2" }); if (r.status === 429) limited = true; }
ok(limited, "one person can't look up codes over and over");
// a code from server B typed on server A's page
await post("/api/register", { name: "other-server", port: 1 }, "1.1.1.1");
const otherTag = JSON.parse(store.get("server:other-server")).tag;
originMode = "wrong";
r = await call("https://dappled-smp.simple-vc-web.com/code?c=" + otherTag + "Q4MXP2");
d = await r.json();
ok(d.go === "https://other-server.simple-vc-web.com/?c=" + otherTag + "Q4MXP2", "a code for another server sends you there");
r = await call("https://dappled-smp.simple-vc-web.com/code?c=" + tag + "Q4MXP2");
ok(!(await r.json()).go, "a wrong code for this server doesn't send you anywhere");
originMode = "good";

// --- admin
r = await post("/api/admin", { adminKey: "wrong", action: "list" });
ok(r.status === 401, "the admin page needs the admin key");
r = await post("/api/admin", { adminKey: "adminsecret", action: "list" });
d = await r.json();
ok(d.servers.some(s => s.name === "dappled-smp"), "you can see every server");
await post("/api/register", { name: "bad-server", port: 1 }, "4.4.4.4");
r = await post("/api/admin", { adminKey: "adminsecret", action: "ban", name: "bad-server", reason: "phishing" });
ok((await r.json()).removed === true && !store.has("server:bad-server"), "banning removes the server");
r = await post("/api/register", { name: "bad-server", port: 1 }, "3.3.3.3");
ok(r.status === 409, "a banned name can't be taken again");

// --- deleting and clean up
r = await post("/api/delete", { name: "spam-0", key: "wrongwrongwrongwrongwrongwrong" });
ok(r.status === 401, "you can't delete someone else's server");
const s = JSON.parse(store.get("server:dappled-smp"));
s.lastSeen = Date.now() - 60 * 86400000;
store.set("server:dappled-smp", JSON.stringify(s));
await worker.scheduled({}, env, {});
ok(!store.has("server:dappled-smp") && !store.has("tag:" + tag), "servers not seen for 45 days get removed, tag too");

r = await call("https://simple-vc-web.com/");
html = await r.text();
ok(r.status === 200 && html.includes("Got a voice code?"), "the main site shows the code box");

console.log("\n" + passed + " checks passed");
cfServer.close(); origin.close();
