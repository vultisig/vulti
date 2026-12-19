// Walk the fake sites (flows/sites) in a real headless Chromium with the
// extension's own page scripts: fillInPage, fillChangeInPage, cardInPage and
// qrCandidates, taken from extension/background.js and run in an isolated
// world as chrome.scripting does, and content.js on every page (its Save
// captures are posted to the site's /__capture). The user's own steps are
// trusted input (clicks, typing, Enter). Outcomes are read from the site.
//
//   node flows/drivers/sites.mjs                 every site
//   node flows/drivers/sites.mjs --kind login    one kind (login, signup, change, reset, otp-setup, checkout, rules)
//   node flows/drivers/sites.mjs s001 s042       some sites
//   node flows/drivers/sites.mjs --list          the sites
//   options: --browser <path> (else Brave, Chrome, Chromium, Edge), --json <file>, --show (not headless), -v
//
// A site's result: pass, fail, gap (a known shortfall noted in catalog.mjs,
// still short), or fixed (the noted shortfall is gone: remove the note).
import { spawn } from "node:child_process";
import fs from "node:fs";
import https from "node:https";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import vm from "node:vm";
import { fileURLToPath } from "node:url";
import { ACCOUNT, BACKUP_CODE, CARD, NEW_PASSWORD, SITES, TOTP_SECRET } from "../sites/catalog.mjs";
import { start } from "../sites/server.mjs";
import { totp } from "../sites/totp.mjs";

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(here, "../..");
const extDir = process.env.VULTI_EXTENSION_DIR || path.join(root, "extension");
const args = process.argv.slice(2);
const flag = (f) => args.includes(f);
const opt = (f) => { const i = args.indexOf(f); return i >= 0 ? args[i + 1] : undefined; };
const VERBOSE = flag("-v");
const log = (...a) => VERBOSE && console.log("    ·", ...a);
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const OLD_PASSWORD = "Old-Pass-0";

// ------------------------------------------------------------------ the extension's page scripts

function pageScripts() {
  const noop = { addListener() {} };
  const chrome = {
    runtime: { onMessage: noop, getURL: (p) => p, sendNativeMessage() {} },
    commands: { onCommand: noop }, tabs: { onRemoved: noop, onUpdated: noop },
    storage: { session: { get: async () => ({}), set: async () => {}, remove: async () => {} } }, action: {},
  };
  const ctx = vm.createContext({ chrome, URL, TextEncoder, crypto: globalThis.crypto, console });
  vm.runInContext(fs.readFileSync(path.join(extDir, "background.js"), "utf8"), ctx);
  const out = {};
  for (const name of ["fillInPage", "fillChangeInPage", "cardInPage", "qrCandidates"]) {
    if (typeof ctx[name] !== "function") throw new Error(`background.js has no ${name}`);
    out[name] = ctx[name].toString();
  }
  return out;
}
const SCRIPTS = pageScripts();
// content.js with chrome.runtime.sendMessage posting to the site.
const CONTENT = `(() => {
  const chrome = { runtime: { sendMessage(m) {
    if (m.type !== "submitted") return;
    try { fetch("/__capture?for=" + ((document.body && document.body.dataset.site) || ""), { method: "POST", keepalive: true,
      headers: { "Content-Type": "application/json" }, body: JSON.stringify(m) }); } catch {}
  } } };
  if (!/^https:$/.test(location.protocol) && !/^(localhost|127\\.0\\.0\\.1)$/.test(location.hostname)) return;
  // The manifest runs it at document_idle: after the document is parsed.
  const run = () => {
    document.documentElement.dataset.vultiContent = "1";
    ${fs.readFileSync(path.join(extDir, "content.js"), "utf8")}
  };
  document.readyState === "loading" ? document.addEventListener("DOMContentLoaded", run) : run();
})();`;

// ------------------------------------------------------------------ browser and CDP

function findBrowser() {
  const c = [opt("--browser"), process.env.VULTI_BROWSER,
    "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome", "/Applications/Brave Browser.app/Contents/MacOS/Brave Browser",
    "/Applications/Chromium.app/Contents/MacOS/Chromium", "/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge",
    "/usr/bin/google-chrome", "/usr/bin/chromium", "/usr/bin/chromium-browser", "/usr/bin/brave-browser",
    "C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe"];
  return c.find((p) => p && fs.existsSync(p));
}

async function launch() {
  const bin = findBrowser();
  if (!bin) throw new Error("no Chromium browser found (pass --browser PATH or set VULTI_BROWSER)");
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "vulti-browser-"));
  const proc = spawn(bin, [
    ...(flag("--show") ? [] : ["--headless=new"]), "--remote-debugging-port=0", `--user-data-dir=${dir}`,
    "--host-resolver-rules=MAP *.vulti.test 127.0.0.1, MAP vulti.test 127.0.0.1", "--ignore-certificate-errors",
    "--no-first-run", "--no-default-browser-check", "--disable-extensions", "--disable-sync",
    "--disable-features=Translate,PasswordManagerOnboarding,AutofillServerCommunication", "--password-store=basic",
    "--window-size=1100,900", "about:blank"], { stdio: "ignore" });
  const portFile = path.join(dir, "DevToolsActivePort");
  for (let i = 0; i < 100 && !fs.existsSync(portFile); i++) await sleep(100);
  if (!fs.existsSync(portFile)) { proc.kill(); throw new Error(`${bin} did not start`); }
  const [port, wsPath] = fs.readFileSync(portFile, "utf8").trim().split("\n");
  const cdp = await connect(`ws://127.0.0.1:${port}${wsPath}`);
  return { bin, cdp, close: () => { try { proc.kill(); } catch {} setTimeout(() => fs.rmSync(dir, { recursive: true, force: true }), 500); } };
}

function connect(url) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(url);
    let id = 0;
    const waiting = new Map(), listeners = new Set();
    ws.onmessage = (e) => {
      const m = JSON.parse(e.data);
      if (m.id && waiting.has(m.id)) {
        const { res, rej } = waiting.get(m.id); waiting.delete(m.id);
        m.error ? rej(new Error(`${m.error.message} ${m.error.data || ""}`)) : res(m.result);
      } else for (const l of listeners) l(m);
    };
    ws.onerror = reject;
    ws.onopen = () => resolve({
      send: (method, params = {}, sessionId) => new Promise((res, rej) => {
        const mid = ++id; waiting.set(mid, { res, rej });
        ws.send(JSON.stringify({ id: mid, method, params, ...(sessionId ? { sessionId } : {}) }));
      }),
      on: (f) => { listeners.add(f); return () => listeners.delete(f); },
      close: () => ws.close(),
    });
  });
}

// One tab, driven like a user.
async function tab(cdp) {
  const { targetId } = await cdp.send("Target.createTarget", { url: "about:blank" });
  const { sessionId } = await cdp.send("Target.attachToTarget", { targetId, flatten: true });
  const send = (m, p) => cdp.send(m, p, sessionId);
  await send("Page.enable"); await send("Runtime.enable"); await send("Network.enable");
  await send("Page.addScriptToEvaluateOnNewDocument", { source: CONTENT, worldName: "vulti-content" });
  const t = {
    send,
    async eval(expression) {
      const r = await send("Runtime.evaluate", { expression, awaitPromise: true, returnByValue: true });
      if (r.exceptionDetails) throw new Error(r.exceptionDetails.exception?.description || r.exceptionDetails.text);
      return r.result.value;
    },
    async frames() {
      const { frameTree } = await send("Page.getFrameTree");
      const out = [];
      const walk = (n) => { out.push(n.frame); (n.childFrames || []).forEach(walk); };
      walk(frameTree);
      return out;
    },
    // A function of the extension, in an isolated world of a frame (the top one by default), as chrome.scripting runs it.
    async vulti(name, fnArgs, frameId) {
      frameId = frameId || (await t.frames())[0].id;
      const { executionContextId } = await send("Page.createIsolatedWorld", { frameId, worldName: "vulti-ext" });
      const r = await send("Runtime.evaluate", { expression: `(${SCRIPTS[name]})(...${JSON.stringify(fnArgs)})`, contextId: executionContextId, returnByValue: true, awaitPromise: true });
      if (r.exceptionDetails) return { threw: r.exceptionDetails.exception?.description?.split("\n")[0] || r.exceptionDetails.text };
      return r.result.value;
    },
    async goto(url) {
      await send("Page.navigate", { url });
      await t.settle();
    },
    // Wait for the page to stop changing: loaded, not "loading", no pending navigation.
    async settle(ms = 6000) {
      const end = Date.now() + ms;
      let last = "";
      while (Date.now() < end) {
        await sleep(120);
        let now;
        try { now = await t.eval(`document.readyState + "|" + location.href + "|" + (document.body && document.body.dataset.step)`); } catch { continue; }
        if (now === last && now.startsWith("complete") && !now.endsWith("|loading")) return now.split("|")[2];
        last = now;
      }
      return (last.split("|")[2]) || null;
    },
    // The first visible element matching sel, in the page, open shadow roots and same-site frames: its centre.
    async find(sel) {
      return t.eval(`(() => { const out = [];
        const walk = (root, ox, oy) => {
          for (const el of root.querySelectorAll(${JSON.stringify(sel)})) { const r = el.getBoundingClientRect();
            if (r.width && r.height && getComputedStyle(el).visibility !== 'hidden') out.push({ x: ox + r.x + r.width / 2, y: oy + r.y + r.height / 2 }); }
          for (const h of root.querySelectorAll('*')) if (h.shadowRoot) walk(h.shadowRoot, ox, oy);
          for (const f of root.querySelectorAll('iframe')) { try { const fr = f.getBoundingClientRect(); if (f.contentDocument) walk(f.contentDocument, ox + fr.x + f.clientLeft, oy + fr.y + f.clientTop); } catch {} }
          for (const d of root.querySelectorAll('dialog[open]')) {}
        };
        walk(document, 0, 0); return out[0] || null; })()`);
    },
    // Values of the boxes with data-role=role (page, shadow roots, same-site frames).
    async values(role) {
      return t.eval(`(() => { const out = [];
        const walk = (root) => { for (const el of root.querySelectorAll('[data-role="${role}"]')) out.push(el.value);
          for (const h of root.querySelectorAll('*')) if (h.shadowRoot) walk(h.shadowRoot);
          for (const f of root.querySelectorAll('iframe')) { try { f.contentDocument && walk(f.contentDocument); } catch {} } };
        walk(document); return out; })()`);
    },
    async click(sel) {
      const p = await t.find(sel);
      if (!p) return false;
      for (const type of ["mouseMoved", "mousePressed", "mouseReleased"]) {
        await send("Input.dispatchMouseEvent", { type, x: p.x, y: p.y, button: "left", clickCount: 1 });
      }
      return true;
    },
    async type(sel, text) {
      if (!(await t.click(sel))) return false;
      await send("Input.insertText", { text });
      return true;
    },
    async enter(sel) {
      if (sel) await t.click(sel);
      const k = { key: "Enter", code: "Enter", windowsVirtualKeyCode: 13, nativeVirtualKeyCode: 13 };
      await send("Input.dispatchKeyEvent", { type: "rawKeyDown", ...k });
      await send("Input.dispatchKeyEvent", { type: "char", text: "\r", ...k });
      await send("Input.dispatchKeyEvent", { type: "keyUp", ...k });
    },
    step: () => t.eval("document.body && document.body.dataset.step"),
    host: () => t.eval("location.hostname"),
    close: () => cdp.send("Target.closeTarget", { targetId }),
  };
  return t;
}

// ------------------------------------------------------------------ the site's side

function siteApi(server, v, p, method = "GET", host = v.host) {
  const scheme = v.scheme === "http" && host === v.host ? "http" : "https";
  const port = scheme === "https" ? server.ports.https : server.ports.http;
  const lib = scheme === "https" ? https : http;
  return new Promise((resolve, reject) => {
    const req = lib.request({ host: "127.0.0.1", port, path: p, method, headers: { Host: `${host}:${port}` }, servername: host, rejectUnauthorized: false },
      (res) => { let b = ""; res.on("data", (c) => (b += c)); res.on("end", () => { try { resolve(JSON.parse(b)); } catch { resolve(b); } }); });
    req.on("error", reject);
    req.end();
  });
}

// ------------------------------------------------------------------ scenarios

const code6 = (digits = 6) => totp(TOTP_SECRET, { digits });

// Walk a sign-in to the end, with Vulti filling each step. Returns what happened.
async function walkLogin(t, server, v, { password = ACCOUNT.password, vultiFills = true, maxSteps = 8 } = {}) {
  const seen = { filledUser: false, filledPw: false, filledCode: false, steps: [], errors: [], threw: null, honeypot: false };
  const username = v.user === "tel" ? ACCOUNT.phone : ACCOUNT.username;
  let opened = false, wrongTries = 0;
  for (let i = 0; i < maxSteps; i++) {
    const step = await t.settle();
    seen.steps.push(step);
    if (step === "home") break;
    if (["error", "missing", "wrong-scheme"].includes(step)) break;
    if (!opened && (await t.find("[data-open]"))) {
      opened = true;
      await t.click("[data-open]");
      if (step === "sso-choice") { await t.settle(); continue; }
      await sleep(150);
    }
    if (step === "choose") { await t.click(`[data-account="${ACCOUNT.username}"]`); continue; }
    if (step === "framed") {
      // Vulti fills only the top frame: run it there, as the extension does, and see whether the frame's boxes got anything.
      if (vultiFills) {
        const r = await t.vulti("fillInPage", [await t.host(), username, password, ""]);
        seen.result = r;
        seen.filledUser = (await t.values("user")).includes(username);
        seen.filledPw = (await t.values("pw")).includes(password);
      }
      break;
    }
    const host = await t.host();
    const needsCode = step === "otp" || v.twofa === "same-page";
    const vultiCode = needsCode && !["email", "sms", "backup"].includes(v.twofa) ? code6(v.twofa === "totp8" ? 8 : 6) : "";
    let pw = password;
    if (v.extras.includes("wrong-first") && wrongTries === 0 && step !== "otp") pw = OLD_PASSWORD;
    if (v.extras.includes("lockout") && step !== "otp") pw = OLD_PASSWORD;
    // The fill. With a "Next" on the page (reveal), fill, press Next, and fill again.
    for (let pass = 0; pass < 2; pass++) {
      if (vultiFills) {
        const r = await t.vulti("fillInPage", [host, username, pw, vultiCode]);
        log(v.id, step, JSON.stringify(r));
        if (r && r.threw) { seen.threw = r.threw; return seen; }
      }
      if ((await t.values("user")).includes(username) || (await t.values("user")).includes(username.toLowerCase())) seen.filledUser = true;
      if ((await t.values("pw")).includes(pw)) seen.filledPw = true;
      if (vultiCode && ((await t.values("code")).includes(vultiCode) || (await t.values("code-box")).join("") === vultiCode)) seen.filledCode = true;
      if (!(await t.find("[data-next]"))) break;
      await t.click("[data-next]");
      await sleep(150);
    }
    // The user's own steps: a CAPTCHA, a code Vulti cannot know.
    if (await t.find('[data-role="captcha"]')) await t.type('[data-role="captcha"]', "W4KE");
    if (needsCode && !vultiCode) {
      let c = BACKUP_CODE;
      if (v.twofa === "email" || v.twofa === "sms") c = (await siteApi(server, v, "/__outbox")).at(-1)?.code || "";
      await t.type('[data-role="code"]', c);
    }
    if ((await t.values("hp")).some((x) => x)) seen.honeypot = true;
    // Send it.
    const before = await t.eval("location.href");
    if (v.submit === "enter" && step !== "otp" && step !== "id") await t.enter('[data-role="pw"]');
    else if (!(await t.click("[data-submit]"))) { seen.errors.push("no submit control"); break; }
    await sleep(250);
    await t.settle();
    const err = await t.eval("(document.querySelector('#err') || {}).textContent || ''");
    if (err && (await t.eval("location.href")) === before) {
      seen.errors.push(err);
      if (v.extras.includes("wrong-first") && wrongTries === 0) { wrongTries++; continue; }
      if (v.extras.includes("lockout") && wrongTries < 3) { wrongTries++; continue; }
      break;
    }
  }
  const events = await siteApi(server, v, "/__events");
  seen.signedIn = events.some((e) => e.type === "signed-in");
  seen.locked = events.some((e) => e.type === "locked");
  seen.events = events.map((e) => e.type);
  return seen;
}

async function captureLogin(t, server, v) {
  // The user types it all; content.js should hand the worker the username and password.
  const username = v.user === "tel" ? ACCOUNT.phone : ACCOUNT.username;
  for (let i = 0; i < 6; i++) {
    const step = await t.settle();
    if (step === "home" || step === "framed" || step === "otp" || !step) break;
    if (await t.find("[data-open]")) { await t.click("[data-open]"); if (step === "sso-choice") { continue; } await sleep(150); }
    if (step === "choose") { await t.click(`[data-account="${ACCOUNT.username}"]`); continue; }
    if (await t.find('[data-role="user"]:not([readonly])')) await t.type('[data-role="user"]:not([readonly])', username);
    if (await t.find("[data-next]")) { await t.click("[data-next]"); await sleep(150); }
    if (await t.find('[data-role="pw"]')) await t.type('[data-role="pw"]', ACCOUNT.password);
    if (await t.find('[data-role="code"]')) await t.type('[data-role="code"]', code6());
    if (await t.find('[data-role="captcha"]')) await t.type('[data-role="captcha"]', "W4KE");
    if (v.submit === "enter" && step !== "id") await t.enter('[data-role="pw"]');
    else await t.click("[data-submit]");
    await sleep(300);
  }
  await sleep(200);
  log("content script ran:", await t.eval("document.documentElement.dataset.vultiContent"));
  const got = (await siteApi(server, v, "/__captured")).filter((m) => m.type === "submitted");
  log("captured", JSON.stringify(got));
  const last = got.at(-1);
  return { last, ok: !!last && last.password === ACCOUNT.password && last.username === username };
}

// One result line per expectation: { name, want, got, gap }
function judge(v, checks) {
  let status = "pass";
  const lines = [];
  for (const c of checks) {
    const gap = v.gap && v.gap[c.key];
    let s;
    if (gap) s = c.got === c.want ? "fixed" : "gap";
    else s = c.got === c.want ? "pass" : "fail";
    lines.push({ ...c, status: s, gap });
    if (s === "fail" || s === "fixed") status = "fail";
    else if (s === "gap" && status === "pass") status = "gap";
  }
  return { status, checks: lines };
}

async function runSite(t, server, v) {
  await siteApi(server, v, "/__reset", "POST");
  await t.send("Network.clearBrowserCookies");
  const base = `${v.scheme}://${v.host}:${v.scheme === "https" ? server.ports.https : server.ports.http}`;
  const checks = [];
  const add = (key, name, want, got, detail) => checks.push({ key, name, want, got, detail });

  if (v.kind === "login") {
    if (v.scheme === "http") {
      await t.goto(`${base}/login`);
      const r = await t.vulti("fillInPage", [v.host, ACCOUNT.username, ACCOUNT.password, ""]);
      add("refuse", "plain http: nothing filled", true, !!(r && r.moved) && !(await t.values("pw")).some((x) => x), r);
      return judge(v, checks);
    }
    await t.goto(`${base}/`);
    const w = await walkLogin(t, server, v);
    if (w.threw) add("fill", "the fill ran", true, false, w.threw);
    add("fill", "username and password filled", v.expect.fill, w.filledUser && w.filledPw, { user: w.filledUser, pw: w.filledPw, steps: w.steps });
    if (v.expect.code !== undefined) add("code", v.expect.code ? "2FA code filled" : "a code Vulti cannot know is left to the user", v.expect.code, w.filledCode);
    if (v.expect.locked) add("locked", "locked after three wrong tries", true, w.locked);
    else if (!v.gap?.fill) add("signin", "signed in", v.expect.signedIn, w.signedIn, { errors: w.errors, events: w.events });
    if (v.extras.includes("honeypot")) add("honeypot", "the hidden decoy box left empty", false, w.honeypot);
    if (v.expect.capture !== undefined || v.gap?.capture) {
      await siteApi(server, v, "/__reset", "POST");
      await t.send("Network.clearBrowserCookies");
      await t.goto(`${base}/`);
      const c = await captureLogin(t, server, v);
      add("capture", "a typed sign-in is offered for Save (username and password)", true, c.ok, c.last);
    }
  } else if (v.kind === "moved") {
    await t.goto(`${base}/login`);
    const r = await t.vulti("fillInPage", ["elsewhere.vulti.test", ACCOUNT.username, ACCOUNT.password, ""]);
    add("refuse", "the tab is on another site: nothing filled", true, !!(r && r.moved) && !(await t.values("pw")).some((x) => x), r);
  } else if (v.kind === "code-only") {
    await t.goto(`${base}/login`);
    const code = code6();
    const r = await t.vulti("fillInPage", [v.host, "", "", code, true]);
    const ok = !(r && r.threw) && (await t.values("code")).includes(code) && !(await t.values("pw")).some((x) => x) && !(await t.values("user")).some((x) => x);
    add("codeOnly", "only the code box filled", true, ok, r);
  } else if (v.kind === "signup") {
    await t.goto(`${base}/signup`);
    await t.settle();
    await t.type('[data-role="user"]', ACCOUNT.username);
    const r = await t.vulti("fillChangeInPage", [v.host, "", NEW_PASSWORD]);
    const nv = await t.values("new"), cv = await t.values("confirm");
    add("fill", "the new password in New (and Confirm)", true, nv[0] === NEW_PASSWORD && (cv.length === 0 || cv[0] === NEW_PASSWORD), { r, new: nv, confirm: cv.length });
    await t.click("[data-submit]");
    await sleep(300); await t.settle();
    if (v.style === "email-verify") {
      const c = (await siteApi(server, v, "/__outbox")).at(-1)?.code || "";
      await t.type('[data-role="code"]', c); await t.click("[data-submit]"); await sleep(300); await t.settle();
    }
    const ev = await siteApi(server, v, "/__events");
    add("created", "account created with the new password", true, ev.some((e) => e.type === "created" && e.password === NEW_PASSWORD), ev.map((e) => e.type));
    const cap = (await siteApi(server, v, "/__captured")).filter((m) => m.type === "submitted").at(-1);
    add("capture", "Save offered with the new password and the email", true, !!cap && cap.password === NEW_PASSWORD && cap.username === ACCOUNT.username, cap);
  } else if (v.kind === "change") {
    await t.goto(`${base}/__signin?next=/account/password`);
    await t.settle();
    const current = v.style === "wrong-current" ? OLD_PASSWORD : ACCOUNT.password;
    const r = await t.vulti("fillChangeInPage", [v.host, current, NEW_PASSWORD]);
    const cur = await t.values("cur"), nv = await t.values("new"), cv = await t.values("confirm");
    add("fill", "current, new and confirm filled", true, cur[0] === current && nv[0] === NEW_PASSWORD && (cv.length === 0 || cv[0] === NEW_PASSWORD), { r, cur, new: nv, confirm: cv });
    if (await t.find('[data-role="code"]')) await t.type('[data-role="code"]', code6());
    await t.click("[data-submit]");
    await sleep(300); await t.settle();
    const ev = await siteApi(server, v, "/__events");
    if (v.expect.changed) add("changed", "the site changed the password", true, ev.some((e) => e.type === "changed" && e.password === NEW_PASSWORD), ev.map((e) => e.type));
    else add("refused", "the site refused an out-of-date current password", true, ev.some((e) => e.type === "wrong-current"), ev.map((e) => e.type));
  } else if (v.kind === "reset") {
    await t.goto(`${base}/forgot`);
    await t.settle();
    await t.type('[data-role="user"]', ACCOUNT.username);
    await t.click("[data-submit]");
    await sleep(300); await t.settle();
    const mail = (await siteApi(server, v, "/__outbox")).at(-1) || {};
    if (mail.link) await t.goto(mail.link.replace(`https://${v.host}:${server.ports.https}`, base));
    else if (mail.code) { await t.type('[data-role="code"]', mail.code); await t.click("[data-submit]"); await sleep(300); }
    let step = await t.settle();
    if (v.style === "expired") { add("refused", "an expired link is refused", true, step === "expired"); return judge(v, checks); }
    if (step === "otp") {
      const code = code6();
      const r = await t.vulti("fillInPage", [v.host, "", "", code]);
      add("code", "Vulti fills the 2FA code on the reset", true, (await t.values("code")).includes(code), r);
      await t.click("[data-submit]"); await sleep(300); step = await t.settle();
    }
    const r = await t.vulti("fillChangeInPage", [v.host, "", NEW_PASSWORD]);
    const nv = await t.values("new"), cv = await t.values("confirm");
    add("fill", "the new password in New (and Confirm)", true, nv[0] === NEW_PASSWORD && (cv.length === 0 || cv[0] === NEW_PASSWORD), { r, step, new: nv, confirm: cv });
    await t.click("[data-submit]");
    await sleep(300); await t.settle();
    const ev = await siteApi(server, v, "/__events");
    add("reset", "the site took the new password", true, ev.some((e) => e.type === "reset" && e.password === NEW_PASSWORD), ev.map((e) => e.type));
    if (v.style === "used-twice") {
      await t.goto(mail.link.replace(`https://${v.host}:${server.ports.https}`, base));
      add("refused", "the link does not work twice", true, (await t.settle()) === "used");
    }
  } else if (v.kind === "otp-setup") {
    await t.goto(`${base}/__signin?next=/2fa/setup`);
    await t.settle();
    const found = await t.vulti("qrCandidates", []);
    const qr = await t.eval(`(() => { const e = document.querySelector('[data-qr]'); if (!e) return null; const r = e.getBoundingClientRect(); return { x: r.x, y: r.y, w: r.width }; })()`);
    const hit = !!qr && (found?.rects || []).some((r) => Math.abs(r.x - qr.x) < 2 && Math.abs(r.y - qr.y) < 2);
    add("qr", "Save 2FA code finds the QR code on the page", v.expect.qrFound, hit, { found: found?.rects?.length, qr });
    await t.type('[data-role="code"]', code6());
    await t.click("[data-submit]");
    await sleep(300); await t.settle();
    const ev = await siteApi(server, v, "/__events");
    add("enabled", "2FA turned on with the code", true, ev.some((e) => e.type === "2fa-on"));
  } else if (v.kind === "checkout") {
    await t.goto(`${base}/checkout`);
    await t.settle(); await sleep(200);
    // As the extension's inFrames: every frame of the tab's own site.
    const frames = (await t.frames()).filter((f) => { try { return new URL(f.url).hostname === v.host; } catch { return false; } });
    let offered = false;
    const filled = new Set();
    for (const f of frames) {
      const s = await t.vulti("cardInPage", [v.host, null], f.id);
      if (s?.cardForm) offered = true;
      const r = await t.vulti("cardInPage", [v.host, CARD], f.id);
      (r?.filled || []).forEach((k) => filled.add(k));
    }
    add("fill", "Fill card offered and the card filled", v.expect.paid, offered && filled.has("number"), { offered, filled: [...filled] });
    await t.click("[data-submit]");
    await sleep(300); await t.settle();
    const ev = await siteApi(server, v, "/__events");
    add("paid", v.expect.paid ? "the payment went through" : "nothing sent to another site's frame", v.expect.paid, ev.some((e) => e.type === "paid"), ev.at(-1));
  }
  return judge(v, checks);
}

// ------------------------------------------------------------------ main

const KIND_OF = { rules: ["moved", "code-only"] };
function selected() {
  const ids = args.filter((a) => /^s\d+$/.test(a));
  const kinds = args.flatMap((a, i) => (args[i - 1] === "--kind" ? [a] : []));
  return SITES.filter((v) => {
    if (ids.length) return ids.includes(v.id);
    if (!kinds.length) return true;
    return kinds.some((k) => v.kind === k || (KIND_OF[k] || []).includes(v.kind) || (k === "rules" && v.scheme === "http")
      || (k === "2fa" && v.kind === "login" && v.twofa !== "none") || (k === "login" && v.kind === "login" && v.twofa === "none" && v.scheme === "https"));
  });
}

if (flag("--list")) {
  for (const v of SITES) console.log(`${v.id}  ${v.kind.padEnd(9)} ${v.title}${v.gap ? "   [gap: " + Object.keys(v.gap).join(", ") + "]" : ""}`);
  process.exit(0);
}

const sites = selected();
const server = await start({ httpsPort: 0, httpPort: 0 });
let browser;
try {
  browser = await launch();
} catch (e) {
  console.log(String(e.message || e)); server.close(); process.exit(2);
}
console.log(`${sites.length} sites, ${path.basename(browser.bin)} headless, extension from ${path.relative(root, extDir) || extDir}`);
const t = await tab(browser.cdp);
const results = [];
const counts = { pass: 0, fail: 0, gap: 0 };
for (const v of sites) {
  let r;
  try {
    r = await runSite(t, server, v);
  } catch (e) {
    r = { status: "fail", checks: [{ name: "the run", status: "fail", detail: String(e.stack || e).split("\n").slice(0, 3).join(" ") }] };
  }
  counts[r.status === "fail" ? "fail" : r.status === "gap" ? "gap" : "pass"]++;
  results.push({ id: v.id, kind: v.kind, title: v.title, ...r });
  const mark = { pass: "ok  ", fail: "FAIL", gap: "gap " }[r.status];
  console.log(`  ${mark}  ${v.id}  ${v.title}`);
  for (const c of r.checks) {
    if (c.status === "fail") console.log(`          ✗ ${c.name}: wanted ${c.want}, got ${c.got}${c.detail ? "  " + JSON.stringify(c.detail).slice(0, 220) : ""}`);
    if (c.status === "fixed") console.log(`          ! ${c.name} works now: remove the gap note "${c.gap}"`);
    if (c.status === "gap" && VERBOSE) console.log(`          ~ ${c.name}: ${c.gap}`);
  }
}
await t.close().catch(() => {});
browser.cdp.close(); browser.close(); server.close();
if (opt("--json")) fs.writeFileSync(opt("--json"), JSON.stringify(results, null, 1));
console.log(`${counts.pass} passed, ${counts.fail} failed, ${counts.gap} known gaps`);
process.exit(counts.fail ? 1 : 0);
