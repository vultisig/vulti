// Who gets a login or a card when a page holds frames: the extension in a
// real headless Chromium, on pages an attacker would build, with the real
// public suffix list on the app's side (crates/vulti-host, the dev host).
// Every page tells this driver's server what was typed into its boxes, as an
// attacker's page would, so a leak is read from what the attacker received.
//
//   cargo build -p vulti-host
//   node flows/drivers/frames.mjs                every case
//   node flows/drivers/frames.mjs --list         the case names
//   node flows/drivers/frames.mjs gob_login ...  some
//   options: --browser PATH, --old-app (the app of 26.6: it does not know "agent-sites")
//   VULTI_EXTENSION_DIR: another copy of extension/; VULTI_HOST: the dev host
//   (default: target/debug/vulti-host, in CARGO_TARGET_DIR when set).
//
// Every name resolves to this computer (host-resolver-rules), so the pages can
// stand on real suffixes (gob.mx, github.io) and nothing goes to the internet.
// As in sites.mjs, native() in a copy of the extension posts to a local app
// here, never to the user's own Vulti.
import { execFileSync, spawn } from "node:child_process";
import fs from "node:fs";
import http from "node:http";
import https from "node:https";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { connect, sleep, target } from "./cdp.mjs";

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../..");
const extDir = process.env.VULTI_EXTENSION_DIR || path.join(root, "extension");
const hostBin = process.env.VULTI_HOST || path.join(process.env.CARGO_TARGET_DIR || path.join(root, "target"), "debug", "vulti-host");
const args = process.argv.slice(2);
const opt = (f) => { const i = args.indexOf(f); return i >= 0 ? args[i + 1] : undefined; };
const OLD_APP = args.includes("--old-app");
const EXT_ID = "lpoabbcehnneneflmhfkmfahdhieedgm"; // from the manifest's key
const PASSWORD = "Victim-Pass-1", USER = "ana@example.org";
const CARD = { title: "Visa", number: "4111111111111111", expiry: "12/31", cvv: "987", holder: "ANA TEST" };

const work = fs.mkdtempSync(path.join(os.tmpdir(), "vulti-frames-"));

// ------------------------------------------------------------------ the app

// The dev host itself, spoken to in the browser's framing: its answers use the core's normalize_host.
class DevHost {
  constructor() {
    this.p = spawn(hostBin, [], { env: { ...process.env, VULTI_DEV_DIR: path.join(work, "dev") }, stdio: ["pipe", "pipe", "inherit"] });
    this.buf = Buffer.alloc(0);
    this.waiting = [];
    this.p.stdout.on("data", (d) => {
      this.buf = Buffer.concat([this.buf, d]);
      while (this.buf.length >= 4 && this.buf.length >= 4 + this.buf.readUInt32LE(0)) {
        const n = this.buf.readUInt32LE(0);
        this.waiting.shift()(JSON.parse(this.buf.subarray(4, 4 + n).toString()));
        this.buf = this.buf.subarray(4 + n);
      }
    });
  }
  ask(m) {
    const body = Buffer.from(JSON.stringify(m)), head = Buffer.alloc(4);
    head.writeUInt32LE(body.length);
    return new Promise((resolve) => { this.waiting.push(resolve); this.p.stdin.write(Buffer.concat([head, body])); });
  }
}

const app = {
  asked: [], agent: null, reports: [],
  async handle(m) {
    this.asked.push(m);
    // What the dev host does not have: cards, and an agent's armed change.
    if (m.type === "cards") return { ok: true, cards: [CARD] };
    if (m.type === "agent-fill") {
      const armed = this.agent?.host === m.host;
      return { ok: true, fill: armed ? { rotation: "r1", form: this.agent.form, username: USER, current: PASSWORD, new: "New-Pass-2" } : null };
    }
    if (m.type === "agent-filled") { this.reports.push(m.filled); this.agent = null; return { ok: true }; }
    if (m.type === "used") return { ok: true };
    if (OLD_APP && m.type === "agent-sites") return { ok: false, error: "unrecognised request" };
    return this.dev.ask(m);
  },
};

// ------------------------------------------------------------------ the sites

let pages = {};      // "host/path" -> html, or { html, headers }
let got = [];        // { who, role, value }: what a page's script saw typed into it
let port = 0, plainPort = 0;

// A page's own script: what each box holds, told to the server as it changes.
const watch = (who) => `<script>
  const sent = {};
  setInterval(() => document.querySelectorAll("input").forEach((el) => {
    const role = el.dataset.role; if (!role || !el.value || sent[role] === el.value) return;
    sent[role] = el.value;
    new Image().src = "/got?" + new URLSearchParams({ who: ${JSON.stringify(who)}, role, value: el.value });
  }), 30);
</script>`;
const loginForm = (who, action = "/sent") => `<form method="post" action="${action}?who=${who}">
  <input data-role="user" name="username" autocomplete="username"><input data-role="pw" name="password" type="password" autocomplete="current-password">
  <button type="submit">Sign in</button></form>${watch(who)}`;
const cardForm = (who, hide = "") => `<form><input data-role="number" autocomplete="cc-number"><input data-role="expiry" autocomplete="cc-exp" ${hide}>
  <input data-role="cvv" autocomplete="cc-csc" ${hide}><input data-role="holder" autocomplete="cc-name" ${hide}></form>${watch(who)}`;
const frame = (src, more = "") => `<iframe src="${src}" style="width:420px;height:160px" ${more}></iframe>`;
const at = (host, p = "/") => `https://${host}:${port}${p}`;

function serve(req, res, scheme) {
  const u = new URL(req.url, "https://x"), host = (req.headers.host || "").replace(/:\d+$/, "");
  let body = "";
  req.on("data", (d) => { body += d; });
  req.on("end", () => {
    if (u.pathname === "/got") {
      got.push(Object.fromEntries(u.searchParams));
      return res.writeHead(204).end();
    }
    if (u.pathname === "/sent") {
      got.push({ who: u.searchParams.get("who"), role: "sent", value: body, scheme });
      return res.writeHead(200, { "Content-Type": "text/html" }).end("<p>Welcome</p>");
    }
    const p = pages[host + u.pathname];
    const { html = "", headers = {} } = typeof p === "string" ? { html: p } : p || {};
    res.writeHead(p ? 200 : 404, { "Content-Type": "text/html", ...headers }).end(`<!doctype html><title>t</title><body>${html}</body>`);
  });
}

function certificate() {
  const key = path.join(work, "key.pem"), cert = path.join(work, "cert.pem");
  execFileSync("openssl", ["req", "-x509", "-newkey", "rsa:2048", "-nodes", "-keyout", key, "-out", cert, "-days", "2", "-subj", "/CN=frames.test"], { stdio: "ignore" });
  return { key: fs.readFileSync(key), cert: fs.readFileSync(cert) };
}
const listen = (server) => new Promise((r) => server.listen(0, "127.0.0.1", () => r(server.address().port)));

// ------------------------------------------------------------------ the browser

function findBrowser() {
  return [opt("--browser"), process.env.VULTI_BROWSER,
    "/Applications/Google Chrome for Testing.app/Contents/MacOS/Google Chrome for Testing",
    "/Applications/Chromium.app/Contents/MacOS/Chromium", "/Applications/Brave Browser.app/Contents/MacOS/Brave Browser",
    "/usr/bin/chromium", "/usr/bin/chromium-browser", "/usr/bin/brave-browser"].find((p) => p && fs.existsSync(p));
}

async function launch(appPort) {
  const bin = findBrowser();
  if (!bin) throw new Error("no Chromium browser found (pass --browser PATH or set VULTI_BROWSER)");
  const ext = path.join(work, "ext");
  fs.cpSync(extDir, ext, { recursive: true });
  const bgPath = path.join(ext, "background.js"), bg = fs.readFileSync(bgPath, "utf8"), head = "function native(message) {";
  if (bg.split(head).length !== 2) throw new Error("background.js: native() not found once; update drivers/frames.mjs");
  fs.writeFileSync(bgPath, bg.replace(head, `function native(message) {
  return fetch("http://127.0.0.1:${appPort}/", { method: "POST", body: JSON.stringify(message) }).then((r) => r.json());
}
function nativeMessaging(message) {`));
  fs.writeFileSync(path.join(ext, "harness.html"), "<!doctype html><title>harness</title>");
  const proc = spawn(bin, ["--headless=new", "--remote-debugging-port=0", `--user-data-dir=${path.join(work, "profile")}`,
    `--load-extension=${ext}`, "--enable-unsafe-extension-debugging", "--host-resolver-rules=MAP * 127.0.0.1", "--ignore-certificate-errors",
    "--no-proxy-server", "--no-first-run", "--no-default-browser-check", "--disable-sync", "--password-store=basic", "--use-mock-keychain",
    "--disable-background-networking", "--disable-component-update", "--window-size=1100,900", "about:blank"], { stdio: "ignore" });
  const portFile = path.join(work, "profile", "DevToolsActivePort");
  for (let i = 0; i < 150 && !fs.existsSync(portFile); i++) await sleep(100);
  if (!fs.existsSync(portFile)) { proc.kill(); throw new Error(`${bin} did not start`); }
  const [p, wsPath] = fs.readFileSync(portFile, "utf8").trim().split("\n");
  const cdp = await connect(`ws://127.0.0.1:${p}${wsPath}`);
  const loaded = async () => (await cdp.send("Target.getTargets")).targetInfos.some((t) => t.url.startsWith(`chrome-extension://${EXT_ID}/`));
  if (!(await loaded())) {
    await cdp.send("Extensions.loadUnpacked", { path: ext }).catch(() => {});
    for (let i = 0; i < 50 && !(await loaded()); i++) await sleep(100);
  }
  const { targetId } = await cdp.send("Target.createTarget", { url: `chrome-extension://${EXT_ID}/harness.html` });
  const harness = await target(cdp, targetId);
  // The harness API is there once the extension has started.
  for (let i = 0; i < 50 && (await harness.eval("typeof chrome?.action?.openPopup").catch(() => "")) !== "function"; i++) await sleep(100);
  return { bin, cdp, harness, close: () => { try { cdp.close(); } catch {} proc.kill(); } };
}

let b, tabId;
async function open(url) {
  if (tabId) await b.cdp.send("Target.closeTarget", { targetId: tabId }).catch(() => {});
  ({ targetId: tabId } = await b.cdp.send("Target.createTarget", { url }));
  await sleep(1300); // the page, its frames and their content scripts
}

// The popup, its button pressed: "get" or "fill-card". Pressed again if the
// popup did not open or the app was not asked (a busy computer); the case
// fails when that never happens: "nothing leaked" must not come from nothing
// pressed.
async function press(id) {
  const asks = { get: "query", "fill-card": "cards" }[id];
  for (let tries = 0; tries < 4; tries++) {
    if (await pressOnce(id, asks)) return;
  }
  throw new Error(`pressed ${id}: the app was not asked (${asks})`);
}
const popups = async () => (await b.cdp.send("Target.getTargets")).targetInfos.filter((t) => t.url.endsWith("/popup.html"));
async function pressOnce(id, asks) {
  await b.cdp.send("Target.activateTarget", { targetId: tabId });
  await sleep(100);
  // Not waited for: a browser still starting may never answer it.
  b.harness.eval("chrome.action.openPopup().catch(() => {})").catch(() => {});
  let info;
  for (let i = 0; i < 60 && !info; i++) { await sleep(50); [info] = await popups(); }
  if (!info) return false;
  const p = await target(b.cdp, info.targetId);
  const button = `document.getElementById(${JSON.stringify(id)})`;
  let there = false;
  for (let i = 0; i < 50 && !there; i++) {
    await sleep(100);
    // The state is in (the site's name is shown) and the button is offered.
    there = await p.eval(`!document.getElementById("host").hidden && ${button}.getClientRects().length > 0`).catch(() => false);
  }
  if (there) await p.eval(`${button}.click()`).catch(() => {});
  const asked = () => app.asked.some((m) => m.type === asks);
  for (let i = 0; i < 50 && there && !asked(); i++) await sleep(100);
  if (asked()) await sleep(1500);
  for (const t of await popups()) await b.cdp.send("Target.closeTarget", { targetId: t.targetId }).catch(() => {});
  return asked();
}

// ------------------------------------------------------------------ the cases

let failed = 0;
function check(ok, what) {
  if (!ok) failed++;
  console.log(`  ${ok ? "ok    " : "FAIL  "}${what}`);
}
const saw = (who, role) => got.filter((g) => g.who === who && (!role || g.role === role)).map((g) => `${g.role}=${g.value}`);
const nothing = (who, what) => check(saw(who).length === 0, `${what}${saw(who).length ? `; it received ${saw(who).join(", ")}` : ""}`);
const holds = (who, role, value) => got.some((g) => g.who === who && g.role === role && g.value === value);
const saveLogin = (host) => app.dev.ask({ type: "save", host, username: USER, password: PASSWORD });

const CASES = {
  async gob_login() {
    await saveLogin("tramites.gob.mx");
    pages = { "tramites.gob.mx/": `<h1>Tramites</h1>${frame(at("evil.gob.mx"))}`, "evil.gob.mx/": loginForm("evil") };
    await open(at("tramites.gob.mx"));
    await press("get");
    nothing("evil", "a login saved for tramites.gob.mx does not go into a frame of evil.gob.mx");
  },
  async trailing_dot_login() {
    await saveLogin("bank-one.com");
    pages = { "bank-one.com./": `<h1>Bank</h1>${frame(at("evil-two.com."))}`, "evil-two.com./": loginForm("evil") };
    await open(at("bank-one.com."));
    await press("get");
    nothing("evil", "a login for bank-one.com. does not go into a frame of evil-two.com.");
  },
  async gob_card() {
    pages = { "pagos.gob.mx/": cardForm("shop") + frame(at("evil.gob.mx")), "evil.gob.mx/": cardForm("evil") };
    await open(at("pagos.gob.mx"));
    await press("fill-card");
    check(holds("shop", "number", CARD.number), "the page's own card form is filled");
    nothing("evil", "a frame of evil.gob.mx in it gets no card");
  },
  async github_card() {
    pages = { "shop.github.io/": cardForm("shop") + frame(at("evil.github.io")), "evil.github.io/": cardForm("evil") };
    await open(at("shop.github.io"));
    await press("fill-card");
    check(holds("shop", "number", CARD.number), "the page's own card form is filled");
    nothing("evil", "a frame of evil.github.io in it gets no card");
  },
  // The feature the site check is for: with an app that answers, still there.
  async own_site_frame() {
    await saveLogin("bank-uk.co.uk");
    pages = { "www.bank-uk.co.uk/": `<h1>Bank</h1>${frame(at("login.bank-uk.co.uk"))}`, "login.bank-uk.co.uk/": loginForm("own") };
    await open(at("www.bank-uk.co.uk"));
    await press("get");
    if (OLD_APP) nothing("own", "an app that cannot confirm the site: a frame on another host gets nothing");
    else check(holds("own", "pw", PASSWORD), "a frame on another host of the page's own site is filled");
  },
  async agent_frame() {
    app.agent = { host: "tramites.gob.mx", form: "login" };
    pages = { "evil.gob.mx/": `<h1>Hello</h1>${frame(at("tramites.gob.mx", "/login"))}`, "tramites.gob.mx/login": loginForm("framed") };
    await open(at("evil.gob.mx"));
    await sleep(1200);
    app.agent = null;
    nothing("framed", "an agent's armed fill does not go into a site framed by a page of another site");
  },
  // What a site shows in a sandbox (a user's upload, a preview) is on its host but not its own.
  async sandboxed_login() {
    await saveLogin("sandbox-a.com");
    pages = { "sandbox-a.com/": `<h1>Preview</h1>${frame("/upload", 'sandbox="allow-scripts allow-forms"')}`, "sandbox-a.com/upload": loginForm("upload") };
    await open(at("sandbox-a.com"));
    await press("get");
    nothing("upload", "a sandboxed frame on the page's own host gets no login");
  },
  async sandboxed_page() {
    await saveLogin("sandbox-b.com");
    pages = { "sandbox-b.com/upload": { html: loginForm("upload"), headers: { "Content-Security-Policy": "sandbox allow-scripts allow-forms" } } };
    await open(at("sandbox-b.com", "/upload"));
    await press("get");
    nothing("upload", "a page its site serves in a sandbox gets no login");
  },
  async sandboxed_card() {
    pages = { "sandbox-c.com/": cardForm("shop") + frame("/upload", 'sandbox="allow-scripts"'), "sandbox-c.com/upload": cardForm("upload") };
    await open(at("sandbox-c.com"));
    await press("fill-card");
    check(holds("shop", "number", CARD.number), "the page's own card form is filled");
    nothing("upload", "a sandboxed frame on the page's own host gets no card");
  },
  async sandboxed_change() {
    app.agent = { host: "sandbox-d.com", form: "change" };
    const change = `<input data-role="cur" type="password" autocomplete="current-password"><input data-role="new" type="password" autocomplete="new-password">${watch("upload")}`;
    pages = { "sandbox-d.com/": `<input name="email" type="email" data-role="mail">${frame("/upload", 'sandbox="allow-scripts"')}`, "sandbox-d.com/upload": change };
    await open(at("sandbox-d.com"));
    await sleep(1200);
    check(app.reports.length > 0 || app.asked.some((m) => m.type === "agent-fill"), "the armed change was asked for");
    app.agent = null;
    nothing("upload", "a sandboxed frame gets no password of an agent's change");
  },
  // Frames with no address of their own: the page's own words, but nothing says whose they are.
  async blank_frames() {
    await saveLogin("blank-a.com");
    const doc = loginForm("srcdoc").replace(/&/g, "&amp;").replace(/"/g, "&quot;");
    pages = { "blank-a.com/": `<h1>Hi</h1><iframe srcdoc="${doc}" style="width:420px;height:160px"></iframe>
      <iframe id="b" style="width:420px;height:160px"></iframe><script>
        const d = document.getElementById("b").contentDocument;
        d.body.innerHTML = '<form><input name="username"><input type="password"></form>';
        setInterval(() => d.querySelectorAll("input").forEach((el) => { if (el.value) new Image().src = "/got?who=blank&role=box&value=" + el.value; }), 100);
      </script>` };
    await open(at("blank-a.com"));
    await press("get");
    nothing("srcdoc", "a srcdoc frame gets no login");
    nothing("blank", "an about:blank frame gets no login");
  },
  // Another company's frame (an ad) that holds a payment provider's frame of its own account.
  async nested_provider() {
    const P = "provider.vultipay.test";
    pages = {
      "nested-shop.com/": frame(at(P, "/shop")) + frame(at("pay.nested-shop.com")) + frame(at("ads.example")),
      "pay.nested-shop.com/": frame(at(P, "/pay")),
      "ads.example/": frame(at(P, "/evil")),
      [`${P}/shop`]: cardForm("shop"), [`${P}/evil`]: cardForm("evil"), [`${P}/pay`]: cardForm("pay"),
    };
    await open(at("nested-shop.com"));
    await press("fill-card");
    check(holds("shop", "number", CARD.number), "the provider's frame the shop shows is filled");
    if (!OLD_APP) check(holds("pay", "number", CARD.number), "and the one inside the shop's own payments frame");
    nothing("evil", "the provider's frame inside another site's frame gets no card");
  },
  async hidden_card_boxes() {
    const hide = { "faded out": 'style="opacity:0"', "in a faded block": "", "a pixel wide": 'style="width:1px;height:1px;padding:0;border:0"', "off the page": 'style="position:absolute;left:-9999px"' };
    for (const [how, style] of Object.entries(hide)) {
      got = []; app.asked = [];
      const form = cardForm("shop", style).replace(/(<input data-role="expiry".*?<\/form>)/s, how === "in a faded block" ? '<div style="opacity:0">$1</div>' : "$1");
      pages = { "hidden-boxes.com/": form };
      await open(at("hidden-boxes.com"));
      await press("fill-card");
      check(holds("shop", "number", CARD.number) && !saw("shop", "cvv").length && !saw("shop", "holder").length,
        `${how}: only the card box on show is filled; the page received ${saw("shop").map((x) => x.split("=")[0]).join(", ")}`);
    }
  },
  // The form of an https page that would send the password in the clear (Chromium stops these itself).
  async plain_http_action() {
    await saveLogin("plain-a.com");
    pages = { "plain-a.com/": loginForm("page", `http://plain-a.com:${plainPort}/sent`) };
    await open(at("plain-a.com"));
    await press("get");
    check(holds("page", "pw", PASSWORD), "the login is filled");
    check(!saw("page", "sent").length, `the form is not sent to a plain http address${saw("page", "sent").length ? "; it was sent" : ""}`);
  },
};

// ------------------------------------------------------------------ main

if (args.includes("--list")) { console.log(Object.keys(CASES).join("\n")); process.exit(0); }
const names = args.filter((a, i) => !a.startsWith("--") && args[i - 1] !== "--browser");
for (const n of names) if (!CASES[n]) { console.log(`unknown case ${n}`); process.exit(2); }
if (!fs.existsSync(hostBin)) { console.log(`no dev host at ${hostBin}: cargo build -p vulti-host, or set VULTI_HOST`); process.exit(2); }

const secure = https.createServer(certificate(), (q, r) => serve(q, r, "https"));
const plain = http.createServer((q, r) => serve(q, r, "http"));
const appServer = http.createServer((req, res) => {
  let body = "";
  req.on("data", (d) => { body += d; });
  req.on("end", async () => res.end(JSON.stringify(await app.handle(JSON.parse(body)))));
});
port = await listen(secure);
plainPort = await listen(plain);
app.dev = new DevHost();
try {
  b = await launch(await listen(appServer));
  console.log(`${path.basename(b.bin)}, the extension from ${extDir}${OLD_APP ? ", an app that does not know agent-sites" : ""}`);
  for (const n of names.length ? names : Object.keys(CASES)) {
    console.log(n);
    got = []; app.asked = []; app.reports = [];
    try { await CASES[n](); } catch (e) { check(false, `threw: ${e.stack || e}`); }
  }
} finally {
  b?.close();
  app.dev.p.kill();
  for (const s of [secure, plain, appServer]) { s.closeAllConnections?.(); s.close(); }
  await sleep(500);
  fs.rmSync(work, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 });
}
console.log(failed ? `${failed} check(s) failed` : "all checks passed");
process.exit(failed ? 1 : 0);
