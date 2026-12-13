// simple-vc-web hub
//
// this runs on cloudflare and does two jobs:
//   1. on simple-vc-web.com it gives minecraft servers their own address (like myserver.simple-vc-web.com)
//   2. on every server address it shows the voice page, and passes voice traffic to that server
//
// servers never get to show their own pages here. we always show our page, and we only pass
// the voice connection (/ws), code checks (/code) and /health through. that way nobody can use
// a subdomain to host a fake login page or anything else.

const PAGE = "__PAGE__";

// the minecraft fonts, taken from the voice page when building
const FONTS = "__FONTS__";

// names nobody can take
const RESERVED = new Set(("www api admin administrator root mail email smtp ftp ns ns1 ns2 dns cdn static assets app apps dashboard " +
  "panel login logout signin signup register account accounts billing pay payment payments secure security verify verification " +
  "auth oauth sso support help status docs blog news shop store official staff team mod mods moderator owner hub server servers " +
  "test dev beta stage staging prod www1 www2 web voice voicechat vc minecraft mojang microsoft xbox google apple paypal discord " +
  "steam epic roblox twitch youtube tiktok instagram facebook cloudflare github simplevoicechat simple-voice-chat").split(" "));

// a few words we don't want in names. not a full filter, just the obvious ones.
const BAD = ["fuck", "shit", "nigg", "fag", "cunt", "porn", "sex", "nazi", "hitler", "kkk", "rape", "slut", "whore", "dick", "pussy", "bitch",
  "phish", "scam", "hack", "free-robux", "freerobux", "giftcard", "nitro"];

export default {
  async fetch(request, env, ctx) {
    const url = new URL(request.url);
    const domain = env.DOMAIN;
    const host = url.hostname.toLowerCase();
    try {
      if (host === domain || host === "www." + domain) return await main(request, env, url);
      if (host.endsWith("." + domain)) {
        const name = host.slice(0, -(domain.length + 1));
        if (name.includes(".")) return text("Not found", 404);
        return await serverSite(request, env, url, name);
      }
      return text("Not found", 404);
    } catch (e) {
      return json({ error: "Something went wrong. Try again in a minute." }, 500);
    }
  },

  // runs once a day: removes servers that haven't checked in for a long time
  async scheduled(event, env, ctx) {
    const days = Number(env.FORGET_AFTER_DAYS || 45);
    const cutoff = Date.now() - days * 86400000;
    let cursor;
    do {
      const list = await env.SERVERS.list({ prefix: "server:", cursor });
      for (const k of list.keys) {
        const s = await env.SERVERS.get(k.name, "json");
        if (s && s.lastSeen < cutoff) await removeServer(env, k.name.slice(7), s);
      }
      cursor = list.list_complete ? null : list.cursor;
    } while (cursor);
  }
};

// ------------------------------------------------------------------ a server's address

async function serverSite(request, env, url, name) {
  const path = url.pathname;

  // our voice page. the server can't change it.
  if ((path === "/" || path === "/index.html") && request.method === "GET" && !isUpgrade(request)) {
    return new Response(PAGE, { headers: pageHeaders(url.hostname) });
  }

  // the voice connection. only real websocket upgrades get through.
  if (path === "/ws") {
    if (!isUpgrade(request)) return text("This address is only for the voice page.", 426);
    try {
      return await fetch(toServer(request, url, env));
    } catch (e) {
      return text("The Minecraft server isn't connected right now.", 503);
    }
  }

  // code checks and health checks: we pass them on, but we rebuild the reply so it can
  // only ever be plain data, never a page.
  if ((path === "/code" || path === "/health") && request.method === "GET") {
    let reply;
    try {
      reply = await fetch(toServer(request, url, env));
    } catch (e) {
      return path === "/code" ? json({ error: "That Minecraft server isn't connected right now. Try again in a minute." }, 503) : text("offline", 503);
    }
    const body = (await reply.text()).slice(0, 2000);
    if (path === "/health") return text(body === "ok" ? "ok" : "offline", reply.ok ? 200 : 503);
    let data;
    try { data = JSON.parse(body); } catch (e) { data = { error: "The server sent a bad reply." }; }
    const safe = {};
    if (typeof data.t === "string" && /^[A-Za-z0-9_-]{10,64}$/.test(data.t)) safe.t = data.t;
    if (typeof data.error === "string") safe.error = data.error.slice(0, 200);
    if (path === "/code" && !safe.t && reply.status === 404) {
      // maybe the code is for a different server on simple-vc-web.com
      const code = cleanCode(url.searchParams.get("c"));
      const other = code.length === 8 ? await env.SERVERS.get("tag:" + code.slice(0, 2)) : null;
      if (other && other !== name) {
        safe.error = "That code is for a different server. Taking you there…";
        safe.go = "https://" + other + "." + env.DOMAIN + "/?c=" + code;
      }
    }
    return json(safe, reply.status >= 200 && reply.status < 600 ? reply.status : 502);
  }

  if (path === "/favicon.ico") return new Response(null, { status: 204 });
  return text("Not found", 404);
}

function isUpgrade(request) {
  return (request.headers.get("upgrade") || "").toLowerCase() === "websocket";
}

// the same request, sent on to the minecraft server through its tunnel.
// we add who the player is (their ip) so the server can slow down people guessing codes.
function toServer(request, url, env) {
  const headers = new Headers(request.headers);
  headers.set("x-dv-client", request.headers.get("cf-connecting-ip") || "");
  headers.delete("cookie");
  // ORIGIN_OVERRIDE is only for testing on a computer, never set it on cloudflare
  const target = env && env.ORIGIN_OVERRIDE ? env.ORIGIN_OVERRIDE + url.pathname + url.search : url.toString();
  return new Request(target, { method: request.method, headers, redirect: "manual" });
}

function pageHeaders(host) {
  return {
    "content-type": "text/html; charset=utf-8",
    "cache-control": "no-cache",
    "x-frame-options": "DENY",
    "x-content-type-options": "nosniff",
    "referrer-policy": "no-referrer",
    "permissions-policy": "microphone=(self), camera=(), geolocation=()",
    "content-security-policy": [
      "default-src 'self'",
      "script-src 'self' 'unsafe-inline' blob:",
      "worker-src 'self' blob:",
      "style-src 'self' 'unsafe-inline'",
      "font-src data:",
      "img-src 'self' data: blob: https://mc-heads.net",
      "media-src 'self' blob:",
      "connect-src 'self' wss://" + host,
      "frame-ancestors 'none'",
      "form-action 'self'",
      "base-uri 'none'"
    ].join("; ")
  };
}

// ------------------------------------------------------------------ simple-vc-web.com itself

async function main(request, env, url) {
  const path = url.pathname;
  if (path === "/api/register" && request.method === "POST") return register(request, env);
  if (path === "/api/start" && request.method === "POST") return start(request, env);
  if (path === "/api/delete" && request.method === "POST") return deleteOwn(request, env);
  if (path === "/api/check" && request.method === "GET") return check(env, url.searchParams.get("name"));
  if (path === "/api/admin" && request.method === "POST") return admin(request, env);
  if (path === "/api/where" && request.method === "GET") return where(request, env, url);
  if (path === "/admin" && request.method === "GET") return new Response(ADMIN_PAGE, { headers: { ...pageHeaders(url.hostname), "content-security-policy": "default-src 'self'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; font-src data:; connect-src 'self'; frame-ancestors 'none'" } });
  // simple-vc-web.com/?c=CODE goes straight to the right server
  if (path === "/" && request.method === "GET" && url.searchParams.get("c")) {
    const found = await serverForCode(request, env, url.searchParams.get("c"));
    if (found.url) return new Response(null, { status: 302, headers: { location: found.url, "cache-control": "no-store", "referrer-policy": "no-referrer" } });
  }
  if ((path === "/" || path === "/index.html") && request.method === "GET") return new Response(HOME_PAGE.replaceAll("__DOMAIN__", env.DOMAIN), { headers: { ...pageHeaders(url.hostname), "content-security-policy": "default-src 'self'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; font-src data:; frame-ancestors 'none'" } });
  if (path === "/favicon.ico") return new Response(null, { status: 204 });
  return text("Not found", 404);
}

// ------------------------------------------------------------------ codes typed on the main site

// every server gets 2 letters (its "tag") and every code from that server starts with them.
// so from a code like K7Q4-MXP2 we know it's for the server with tag K7.
const CODE_LETTERS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

function cleanCode(raw) {
  return String(raw || "").toUpperCase().replace(/[^A-Z0-9]/g, "").slice(0, 12);
}

// a few lookups a minute per person is plenty. this is per cloudflare machine, so it's rough, but
// it stops someone hammering it to list every server.
const lookups = new Map();
function tooManyLookups(ip) {
  const now = Date.now();
  if (lookups.size > 5000) lookups.clear();
  const t = lookups.get(ip) || { start: now, n: 0 };
  if (now - t.start > 60000) { t.start = now; t.n = 0; }
  t.n++;
  lookups.set(ip, t);
  return t.n > 20;
}

async function serverForCode(request, env, raw) {
  const code = cleanCode(raw);
  if (code.length === 6) return { error: "That's an old style code. Click the link in game chat instead, or type /voice." };
  if (code.length !== 8 || ![...code].every(c => CODE_LETTERS.includes(c))) return { error: "That doesn't look like a code. It's 8 letters and numbers, like ABCD-1234." };
  if (tooManyLookups(request.headers.get("cf-connecting-ip") || "unknown")) return { error: "Too many tries. Wait a minute and try again.", status: 429 };
  const name = await env.SERVERS.get("tag:" + code.slice(0, 2));
  if (!name) return { error: "That code isn't right. Check game chat for your newest code." };
  return { url: "https://" + name + "." + env.DOMAIN + "/?c=" + code };
}

async function where(request, env, url) {
  const found = await serverForCode(request, env, url.searchParams.get("c"));
  if (found.url) return json({ url: found.url });
  return json({ error: found.error }, found.status || 404);
}

async function newTag(env, name) {
  for (let i = 0; i < 60; i++) {
    const tag = CODE_LETTERS[Math.floor(Math.random() * 32)] + CODE_LETTERS[Math.floor(Math.random() * 32)];
    if (!(await env.SERVERS.get("tag:" + tag))) {
      await env.SERVERS.put("tag:" + tag, name);
      return tag;
    }
  }
  return null;
}

// ------------------------------------------------------------------ servers signing up

function cleanName(raw) {
  return String(raw || "").toLowerCase().trim().replace(/[^a-z0-9-]+/g, "-").replace(/-+/g, "-").replace(/^-|-$/g, "").slice(0, 24).replace(/-$/, "");
}

// why a name can't be used, or null if it's fine
function nameProblem(name) {
  if (!/^[a-z0-9][a-z0-9-]{1,22}[a-z0-9]$/.test(name)) return "Names are 3 to 24 letters, numbers or dashes.";
  if (name.startsWith("xn--") || name.includes("--")) return "Names can't have two dashes in a row.";
  if (RESERVED.has(name)) return "That name is reserved.";
  const squashed = name.replace(/-/g, "");
  if (BAD.some(w => squashed.includes(w.replace(/-/g, "")))) return "Please pick a different name.";
  return null;
}

async function check(env, raw) {
  const name = cleanName(raw);
  const problem = nameProblem(name);
  if (problem) return json({ name, available: false, error: problem });
  const taken = await env.SERVERS.get("server:" + name) || await env.SERVERS.get("banned:" + name);
  return json({ name, available: !taken, error: taken ? "That name is taken." : undefined });
}

async function register(request, env) {
  const ip = request.headers.get("cf-connecting-ip") || "unknown";
  const body = await readJson(request);
  const name = cleanName(body.name);
  const port = Number(body.port);
  const problem = nameProblem(name);
  if (problem) return json({ error: problem }, 400);
  if (!Number.isInteger(port) || port < 1 || port > 65535) return json({ error: "Bad port." }, 400);
  if (await env.SERVERS.get("banned:" + name)) return json({ error: "That name can't be used." }, 409);
  if (await env.SERVERS.get("server:" + name)) return json({ error: "That name is taken." }, 409);

  // limits, so nobody can grab hundreds of names
  const day = new Date().toISOString().slice(0, 10);
  const ipKey = "limit:ip:" + (await sha256(ip)).slice(0, 32) + ":" + day;
  const dayKey = "limit:day:" + day;
  const ipCount = Number(await env.SERVERS.get(ipKey) || 0);
  const dayCount = Number(await env.SERVERS.get(dayKey) || 0);
  if (ipCount >= Number(env.MAX_PER_IP_PER_DAY || 3)) return json({ error: "Too many new servers from your network today. Try again tomorrow." }, 429);
  if (dayCount >= Number(env.MAX_NEW_PER_DAY || 50)) return json({ error: "Lots of new servers today. Try again tomorrow." }, 429);
  if (await countServers(env) >= Number(env.MAX_SERVERS || 180)) return json({ error: "simple-vc-web is full right now. Try again later." }, 503);
  await env.SERVERS.put(ipKey, String(ipCount + 1), { expirationTtl: 172800 });
  await env.SERVERS.put(dayKey, String(dayCount + 1), { expirationTtl: 172800 });

  // make the tunnel and the address on cloudflare
  let tunnelId, dnsId;
  try {
    const tunnel = await cf(env, "POST", `/accounts/${env.ACCOUNT_ID}/cfd_tunnel`, { name: "svw-" + name, config_src: "cloudflare" });
    tunnelId = tunnel.id;
    await setPort(env, tunnelId, name, port);
    const dns = await cf(env, "POST", `/zones/${env.ZONE_ID}/dns_records`,
      { type: "CNAME", name: name + "." + env.DOMAIN, content: tunnelId + ".cfargotunnel.com", proxied: true, comment: "simple-vc-web server" });
    dnsId = dns.id;
  } catch (e) {
    if (tunnelId) await cf(env, "DELETE", `/accounts/${env.ACCOUNT_ID}/cfd_tunnel/${tunnelId}`).catch(() => {});
    return json({ error: "Couldn't make the address right now. Try again later." }, 502);
  }
  const token = await cf(env, "GET", `/accounts/${env.ACCOUNT_ID}/cfd_tunnel/${tunnelId}/token`);
  const key = randomKey();
  const tag = await newTag(env, name);
  const record = { tunnelId, dnsId, port, tag, keyHash: await sha256(key), created: Date.now(), lastSeen: Date.now() };
  await env.SERVERS.put("server:" + name, JSON.stringify(record));
  return json({ name, key, token, tag, url: "https://" + name + "." + env.DOMAIN });
}

// a server starting up: checks its key, updates its port, and hands back its tunnel token
async function start(request, env) {
  const body = await readJson(request);
  const name = cleanName(body.name);
  const s = await ownServer(env, name, body.key);
  if (!s) return json({ error: "Wrong name or key." }, 401);
  const port = Number(body.port);
  let changed = false;
  if (Number.isInteger(port) && port > 0 && port < 65536 && port !== s.port) {
    await setPort(env, s.tunnelId, name, port);
    s.port = port;
    changed = true;
  }
  if (!s.tag) {
    s.tag = await newTag(env, name);
    changed = true;
  }
  // only write the "last seen" time now and then, to stay inside cloudflare's free limits
  if (changed || Date.now() - s.lastSeen > 43200000) {
    s.lastSeen = Date.now();
    await env.SERVERS.put("server:" + name, JSON.stringify(s));
  }
  const token = await cf(env, "GET", `/accounts/${env.ACCOUNT_ID}/cfd_tunnel/${s.tunnelId}/token`);
  return json({ name, token, tag: s.tag, url: "https://" + name + "." + env.DOMAIN });
}

async function deleteOwn(request, env) {
  const body = await readJson(request);
  const name = cleanName(body.name);
  const s = await ownServer(env, name, body.key);
  if (!s) return json({ error: "Wrong name or key." }, 401);
  await removeServer(env, name, s);
  return json({ ok: true });
}

async function ownServer(env, name, key) {
  if (!name || typeof key !== "string" || key.length < 20) return null;
  const s = await env.SERVERS.get("server:" + name, "json");
  if (!s) return null;
  return safeEqual(s.keyHash, await sha256(key)) ? s : null;
}

async function setPort(env, tunnelId, name, port) {
  // the tunnel only ever points at the minecraft server's own computer (127.0.0.1)
  await cf(env, "PUT", `/accounts/${env.ACCOUNT_ID}/cfd_tunnel/${tunnelId}/configurations`, {
    config: { ingress: [{ hostname: name + "." + env.DOMAIN, service: "http://127.0.0.1:" + port }, { service: "http_status:404" }] }
  });
}

async function removeServer(env, name, s) {
  if (s.dnsId) await cf(env, "DELETE", `/zones/${env.ZONE_ID}/dns_records/${s.dnsId}`).catch(() => {});
  if (s.tunnelId) await cf(env, "DELETE", `/accounts/${env.ACCOUNT_ID}/cfd_tunnel/${s.tunnelId}?cascade=true`).catch(() => {});
  if (s.tag && (await env.SERVERS.get("tag:" + s.tag)) === name) await env.SERVERS.delete("tag:" + s.tag);
  await env.SERVERS.delete("server:" + name);
}

async function countServers(env) {
  let n = 0, cursor;
  do {
    const list = await env.SERVERS.list({ prefix: "server:", cursor });
    n += list.keys.length;
    cursor = list.list_complete ? null : list.cursor;
  } while (cursor);
  return n;
}

// ------------------------------------------------------------------ admin (you)

async function admin(request, env) {
  const body = await readJson(request);
  if (!env.ADMIN_KEY || typeof body.adminKey !== "string" || !safeEqual(await sha256(body.adminKey), await sha256(env.ADMIN_KEY))) {
    await new Promise(r => setTimeout(r, 1000));
    return json({ error: "Wrong admin key." }, 401);
  }
  if (body.action === "list") {
    const out = [];
    let cursor;
    do {
      const list = await env.SERVERS.list({ prefix: "server:", cursor });
      for (const k of list.keys) {
        const s = await env.SERVERS.get(k.name, "json");
        if (s) out.push({ name: k.name.slice(7), created: s.created, lastSeen: s.lastSeen });
      }
      cursor = list.list_complete ? null : list.cursor;
    } while (cursor);
    return json({ servers: out });
  }
  if (body.action === "ban" || body.action === "remove") {
    const name = cleanName(body.name);
    const s = await env.SERVERS.get("server:" + name, "json");
    if (s) await removeServer(env, name, s);
    if (body.action === "ban") await env.SERVERS.put("banned:" + name, String(body.reason || "banned").slice(0, 200));
    return json({ ok: true, removed: !!s });
  }
  if (body.action === "unban") {
    await env.SERVERS.delete("banned:" + cleanName(body.name));
    return json({ ok: true });
  }
  return json({ error: "Unknown action." }, 400);
}

// ------------------------------------------------------------------ small helpers

async function cf(env, method, path, body) {
  const base = env.CF_API || "https://api.cloudflare.com/client/v4";
  const r = await fetch(base + path, {
    method,
    headers: { authorization: "Bearer " + env.CF_API_TOKEN, "content-type": "application/json" },
    body: body === undefined ? undefined : JSON.stringify(body)
  });
  const data = await r.json().catch(() => ({}));
  if (!r.ok || data.success === false) throw new Error(method + " " + path + " failed: " + r.status + " " + JSON.stringify(data.errors || []));
  return data.result;
}

async function readJson(request) {
  const raw = await request.text();
  if (raw.length > 4000) return {};
  try { return JSON.parse(raw); } catch (e) { return {}; }
}

function json(data, status = 200) {
  return new Response(JSON.stringify(data), {
    status,
    headers: { "content-type": "application/json", "cache-control": "no-store", "x-content-type-options": "nosniff", "content-security-policy": "default-src 'none'" }
  });
}

function text(body, status = 200) {
  return new Response(body, {
    status,
    headers: { "content-type": "text/plain; charset=utf-8", "cache-control": "no-store", "x-content-type-options": "nosniff", "content-security-policy": "default-src 'none'" }
  });
}

function randomKey() {
  const b = new Uint8Array(32);
  crypto.getRandomValues(b);
  return btoa(String.fromCharCode(...b)).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

async function sha256(s) {
  const d = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(String(s)));
  return [...new Uint8Array(d)].map(x => x.toString(16).padStart(2, "0")).join("");
}

function safeEqual(a, b) {
  if (typeof a !== "string" || typeof b !== "string" || a.length !== b.length) return false;
  let x = 0;
  for (let i = 0; i < a.length; i++) x |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return x === 0;
}

// ------------------------------------------------------------------ the home page and the admin page

const STYLE = `${FONTS}
html,body{margin:0;min-height:100%;background:#0c130b;color:#eef6e9}
body{font-family:"Minecraft",ui-sans-serif,system-ui,sans-serif;font-size:20px;line-height:1.5;padding:40px 48px;box-sizing:border-box;min-height:100vh;display:flex}
main{width:100%;max-width:1600px;margin:0 auto;display:flex;flex-direction:column}
h1,.box b{font-family:"Minecraft Ten","Minecraft",sans-serif;font-weight:400}
h1{font-size:42.8571px;line-height:52px;margin:0}
.box b{display:block;font-size:28.5714px;line-height:36px}
p{color:#b5c8ab;margin:10px 0}
.top{display:flex;justify-content:space-between;align-items:flex-end;gap:24px;flex-wrap:wrap;padding-bottom:24px;border-bottom:1px solid #2e4329}
.top p{margin:0}
.grid{flex:1;display:grid;grid-template-columns:3fr 2fr;gap:24px;margin-top:24px;align-items:stretch}
.box{border:1px solid #2e4329;background:#152013;padding:40px;margin:0;box-sizing:border-box;display:flex;flex-direction:column}
.box.main{justify-content:center}.box.main b{font-size:42.8571px;line-height:52px}
.box.side{justify-content:center;background:#111a0f}
.steps{margin:14px 0 0;padding:0;list-style:none;color:#b5c8ab}.steps li{padding:10px 0;border-top:1px solid #2e4329}.steps li span{color:#62b83f;margin-right:12px}
input,button,textarea{font-family:inherit;font-size:20px;line-height:1.2;color:#eef6e9;background:#1d2b1a;border:1px solid #2e4329;padding:16px 18px;box-sizing:border-box;border-radius:0}
input{width:100%}button{background:#62b83f;color:#0f2a07;border-color:#62b83f;cursor:pointer;margin-top:12px}
.row{display:flex;gap:12px;align-items:stretch}.row input{flex:1;min-width:0}.row button{margin-top:0;padding:16px 32px}
#c{font-size:28.5714px;line-height:36px;letter-spacing:6px;text-align:center;text-transform:uppercase}
button:hover,input:focus{border-color:#fff;outline:none}
button:disabled{opacity:.6}.err{color:#ff9a85;min-height:30px;margin:14px 0 0}
code{background:#1d2b1a;padding:2px 6px}table{width:100%;border-collapse:collapse}td{border-bottom:1px solid #2e4329;padding:6px 4px}
.admin .box{margin-top:24px}
@media (max-width:900px){body{padding:24px 16px}.box.main b{font-size:28.5714px;line-height:36px}.grid{grid-template-columns:1fr;flex:none}.box{padding:24px 20px}h1{font-size:28.5714px;line-height:40px}.row{flex-direction:column}.row button{padding:16px}}`;

const HOME_PAGE = `<!DOCTYPE html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>simple-vc-web</title><style>${STYLE}</style></head><body><main>
<div class="top"><h1>simple-vc-web</h1><p>Voice chat in your browser for Minecraft servers that use Simple Voice Chat. No mod needed.</p></div>
<div class="grid">
<div class="box main"><b>Got a voice code?</b>
<p>Type the code from game chat. It takes you to the right server.</p>
<form id="f"><div class="row"><input id="c" placeholder="ABCD-1234" maxlength="10" autocomplete="off" spellcheck="false" autocapitalize="characters" aria-label="Voice code">
<button type="submit" id="go">Connect</button></div><p id="err" class="err"></p></form></div>
<div class="box side"><b>Running a server?</b>
<ol class="steps"><li><span>1</span>Install Simple Voice Chat and the simple-vc-web plugin.</li><li><span>2</span>Restart. Your server gets its own address here automatically.</li><li><span>3</span>Players without the mod get a code in chat. That's it.</li></ol></div>
</div>
</main><script>
const f = document.getElementById("f"), err = document.getElementById("err"), go = document.getElementById("go");
f.onsubmit = async e => {
  e.preventDefault();
  const code = document.getElementById("c").value.toUpperCase().replace(/[^A-Z0-9]/g, "");
  err.textContent = ""; go.disabled = true;
  try {
    const r = await fetch("/api/where?c=" + encodeURIComponent(code), { cache: "no-store" });
    const d = await r.json();
    const u = d.url ? new URL(d.url) : null;
    if (u && u.protocol === "https:" && u.hostname.endsWith(".__DOMAIN__")) { location.href = d.url; return; }
    err.textContent = d.error || "That code didn't work.";
  } catch (x) { err.textContent = "Couldn't connect. Try again."; }
  go.disabled = false;
};
</script></body></html>`;

const ADMIN_PAGE = `<!DOCTYPE html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<meta name="robots" content="noindex"><title>simple-vc-web admin</title><style>${STYLE}</style></head><body class="admin"><main>
<h1>Admin</h1><div class="box"><input id="k" type="password" placeholder="Admin key"><button id="load">Show servers</button></div>
<div class="box"><div class="row"><input id="name" placeholder="server name"><input id="why" placeholder="reason (for bans)"></div>
<button id="ban">Ban</button> <button id="remove">Remove</button> <button id="unban">Unban</button><p id="msg"></p></div>
<div class="box"><table id="t"></table></div>
</main><script>
const $ = id => document.getElementById(id);
async function call(action, extra) {
  const r = await fetch("/api/admin", { method: "POST", headers: { "content-type": "application/json" }, body: JSON.stringify(Object.assign({ adminKey: $("k").value, action }, extra || {})) });
  return r.json();
}
function day(t) { return new Date(t).toLocaleDateString(); }
$("load").onclick = async () => {
  const d = await call("list"); const t = $("t"); t.textContent = "";
  if (d.error) { $("msg").textContent = d.error; return; }
  for (const s of d.servers) { const tr = t.insertRow(); tr.insertCell().textContent = s.name; tr.insertCell().textContent = "made " + day(s.created); tr.insertCell().textContent = "seen " + day(s.lastSeen); }
  $("msg").textContent = d.servers.length + " servers";
};
for (const a of ["ban", "remove", "unban"]) $(a).onclick = async () => { const d = await call(a, { name: $("name").value, reason: $("why").value }); $("msg").textContent = d.error || "Done."; };
</script></body></html>`;
