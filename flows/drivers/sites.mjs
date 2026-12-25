// The fake sites (flows/sites) walked end to end in a real headless Chromium
// with the Vulti extension loaded: its worker, its popup (pressed like a
// user: Get, a login from the list, Get 2FA code, Ask owner for code, Edit,
// Generate, Save, Save 2FA code, Fill card, the Save offer), chrome.scripting
// and content.js in every frame. The Vulti app is drivers/fakeapp.mjs, with a
// second device that sends or declines codes. The user's own steps on the
// page are trusted input (clicks, typing, Enter). Outcomes are read from the
// site (signed in, changed, paid) and from what the fake app was asked.
//
//   node flows/drivers/sites.mjs                 every site
//   node flows/drivers/sites.mjs --kind login    one kind: login, 2fa, device, agent, signup, change, reset, otp-setup, checkout, rules
//   node flows/drivers/sites.mjs s001 s042       some sites
//   node flows/drivers/sites.mjs --list          the sites
//   options: --jobs N (browsers side by side, default 4), --browser PATH, --json FILE, --show (not headless), -v
//
// The extension is loaded from a copy with one test-only change, in the
// copy: native() posts to the fake app over local http instead of native
// messaging (a test browser on a Mac would find the real app's native host,
// which is registered per user, not per profile). Everything else is the
// extension as shipped, its permissions too: an agent's fill has no click.
// Only the Turn on 2FA sites run in a browser of their own whose copy also
// has <all_urls>: Save 2FA code takes a picture of the tab, which needs the
// activeTab grant of a real toolbar click, and a popup opened by a script
// gets none.
//
// A site's result: pass, fail, gap (a known shortfall noted in catalog.mjs,
// still short), or fixed (the noted shortfall is gone: remove the note).
import { spawn } from "node:child_process";
import fs from "node:fs";
import https from "node:https";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { ACCOUNT, BACKUP_CODE, CARD, SITES, TOTP_SECRET } from "../sites/catalog.mjs";
import { start } from "../sites/server.mjs";
import { totp } from "../sites/totp.mjs";
import { FakeApp } from "./fakeapp.mjs";

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(here, "../..");
const extDir = process.env.VULTI_EXTENSION_DIR || path.join(root, "extension");
const args = process.argv.slice(2);
const flag = (f) => args.includes(f);
const opt = (f) => { const i = args.indexOf(f); return i >= 0 ? args[i + 1] : undefined; };
const VERBOSE = flag("-v");
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const OLD_PASSWORD = "Old-Pass-0";
const EXT_ID = "lpoabbcehnneneflmhfkmfahdhieedgm"; // from the manifest's key

// ------------------------------------------------------------------ the test copy of the extension

function testExtension(dir, appPort, picture = false) {
  const ext = path.join(dir, "ext");
  fs.cpSync(extDir, ext, { recursive: true });
  const mf = JSON.parse(fs.readFileSync(path.join(ext, "manifest.json"), "utf8"));
  // What a toolbar click's activeTab grant gives beyond the shipped
  // permissions: a picture of the tab, for Save 2FA code.
  if (picture) mf.host_permissions = ["<all_urls>"];
  fs.writeFileSync(path.join(ext, "manifest.json"), JSON.stringify(mf, null, 1));
  const bgPath = path.join(ext, "background.js");
  const bg = fs.readFileSync(bgPath, "utf8");
  const head = "function native(message) {";
  if (bg.split(head).length !== 2) throw new Error("background.js: native() not found once; update drivers/sites.mjs");
  fs.writeFileSync(bgPath, bg.replace(head, `function native(message) {
  return fetch("http://127.0.0.1:${appPort}/", { method: "POST", body: JSON.stringify(message) })
    .then((r) => r.json()).then((r) => r || { ok: false, error: "Vulti app did not answer" })
    .catch(() => ({ ok: false, error: "Vulti app did not answer" }));
}
function nativeMessaging(message) {`));
  // A blank page of the extension's own, from which the harness opens the popup.
  // Chrome rejects unpacked files whose names start with "_" (except _locales / _metadata).
  fs.writeFileSync(path.join(ext, "harness.html"), "<!doctype html><title>harness</title>");
  return ext;
}

// ------------------------------------------------------------------ browser and CDP

function findBrowser() {
  const c = [opt("--browser"), process.env.VULTI_BROWSER,
    "/Applications/Google Chrome for Testing.app/Contents/MacOS/Google Chrome for Testing",
    "/Applications/Chromium.app/Contents/MacOS/Chromium", "/Applications/Brave Browser.app/Contents/MacOS/Brave Browser",
    "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome", "/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge",
    "/usr/bin/chromium", "/usr/bin/chromium-browser", "/usr/bin/google-chrome", "/usr/bin/brave-browser",
    "C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe"];
  return c.find((p) => p && fs.existsSync(p));
}

function connect(url) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(url);
    let id = 0;
    const waiting = new Map();
    ws.onmessage = (e) => {
      const m = JSON.parse(e.data);
      if (m.id && waiting.has(m.id)) {
        const { res, rej } = waiting.get(m.id); waiting.delete(m.id);
        m.error ? rej(new Error(`${m.error.message} ${m.error.data || ""}`)) : res(m.result);
      }
    };
    ws.onerror = reject;
    ws.onopen = () => resolve({
      send: (method, params = {}, sessionId) => new Promise((res, rej) => {
        const mid = ++id; waiting.set(mid, { res, rej });
        ws.send(JSON.stringify({ id: mid, method, params, ...(sessionId ? { sessionId } : {}) }));
        setTimeout(() => { if (waiting.has(mid)) { waiting.delete(mid); rej(new Error(`${method}: no answer: ${JSON.stringify(params).slice(0, 160)}`)); } }, 20000);
      }),
      close: () => ws.close(),
    });
  });
}

// A page target (a site tab, the popup, the harness page) driven over CDP.
async function target(cdp, targetId) {
  const { sessionId } = await cdp.send("Target.attachToTarget", { targetId, flatten: true });
  const send = (m, p) => cdp.send(m, p, sessionId);
  await send("Runtime.enable");
  const t = {
    targetId, send,
    async eval(expression) {
      const r = await send("Runtime.evaluate", { expression, awaitPromise: true, returnByValue: true });
      if (r.exceptionDetails) throw new Error(r.exceptionDetails.exception?.description || r.exceptionDetails.text);
      return r.result.value;
    },
  };
  return t;
}

async function launch(appPort, picture = false) {
  const bin = findBrowser();
  if (!bin) throw new Error("no Chromium browser found (pass --browser PATH or set VULTI_BROWSER)");
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "vulti-browser-"));
  const ext = testExtension(dir, appPort, picture);
  const proc = spawn(bin, [
    ...(flag("--show") ? [] : ["--headless=new"]), "--remote-debugging-port=0", `--user-data-dir=${path.join(dir, "profile")}`,
    `--load-extension=${ext}`, "--enable-unsafe-extension-debugging",
    "--host-resolver-rules=MAP *.vulti.test 127.0.0.1, MAP vulti.test 127.0.0.1, MAP *.vultipay.test 127.0.0.1", "--ignore-certificate-errors",
    // The sites are all local: a machine's HTTPS_PROXY must not get their requests.
    "--no-proxy-server", "--no-first-run", "--lang=en-US", "--no-default-browser-check", "--disable-sync", "--password-store=basic",
    "--disable-features=Translate,PasswordManagerOnboarding,AutofillServerCommunication",
    "--window-size=1100,900", "about:blank"], { stdio: "ignore" });
  const portFile = path.join(dir, "profile", "DevToolsActivePort");
  for (let i = 0; i < 150 && !fs.existsSync(portFile); i++) await sleep(100);
  if (!fs.existsSync(portFile)) { proc.kill(); throw new Error(`${bin} did not start`); }
  const [port, wsPath] = fs.readFileSync(portFile, "utf8").trim().split("\n");
  const cdp = await connect(`ws://127.0.0.1:${port}${wsPath}`);
  const close = () => { try { cdp.close(); } catch {} try { proc.kill(); } catch {} setTimeout(() => fs.rmSync(dir, { recursive: true, force: true }), 800); };
  // Branded Google Chrome ignores --load-extension; Chromium and Chrome for
  // Testing still honour it. CDP Extensions.loadUnpacked covers branded Chrome
  // (needs --enable-unsafe-extension-debugging). Either path is enough.
  const extensionLoaded = async () => {
    const { targetInfos } = await cdp.send("Target.getTargets");
    return targetInfos.some((t) => t.url.startsWith(`chrome-extension://${EXT_ID}/`));
  };
  if (!(await extensionLoaded())) {
    try { await cdp.send("Extensions.loadUnpacked", { path: ext }); } catch { /* this browser has no Extensions domain */ }
    for (let i = 0; i < 50 && !(await extensionLoaded()); i++) await sleep(100);
  }
  // The harness page: chrome.action.openPopup() from the extension's own context.
  const { targetId: hid } = await cdp.send("Target.createTarget", { url: `chrome-extension://${EXT_ID}/harness.html` });
  const harness = await target(cdp, hid);
  let popupReady = false;
  for (let i = 0; i < 50; i++) {
    if (await harness.eval("typeof chrome?.action?.openPopup").catch(() => "") === "function") { popupReady = true; break; }
    await sleep(100);
  }
  if (!popupReady) { close(); throw new Error(`${bin} did not load the Vulti extension (chrome.action.openPopup missing)`); }
  const b = { bin, cdp, harness, close };
  // A fresh tab for the site (the worker keeps what it filled per tab).
  b.newTab = async () => {
    if (b.site) await cdp.send("Target.closeTarget", { targetId: b.site.targetId }).catch(() => {});
    const { targetId } = await cdp.send("Target.createTarget", { url: "about:blank" });
    b.site = await siteTab(cdp, targetId);
  };
  await b.newTab();
  return b;
}

// The site's tab, driven like a user.
async function siteTab(cdp, targetId) {
  const t = await target(cdp, targetId);
  await t.send("Page.enable"); await t.send("Network.enable");
  // What each kind of box held, kept across pages of the site (per frame's
  // origin): Vulti sends a filled form itself, so the page may have moved
  // on before the harness looks.
  await t.send("Page.addScriptToEvaluateOnNewDocument", { worldName: "harness-watch", source: `(() => {
    const note = () => { try {
      const seen = JSON.parse(sessionStorage.getItem("__harness_seen") || "{}");
      const boxes = {};
      const walk = (root) => { for (const el of root.querySelectorAll("[data-role]")) (boxes[el.dataset.role] ||= []).push(el.value || "");
        for (const h of root.querySelectorAll("*")) if (h.shadowRoot) walk(h.shadowRoot); };
      walk(document);
      let changed = false;
      for (const [role, values] of Object.entries(boxes)) {
        const all = [...values.filter((x) => x), ...(role === "code-box" && values.every((x) => x) ? ["=" + values.join("")] : [])];
        for (const x of all) if (!(seen[role] ||= []).includes(x)) { seen[role].push(x); changed = true; }
      }
      if (changed) sessionStorage.setItem("__harness_seen", JSON.stringify(seen));
    } catch {} };
    setInterval(note, 40);
    addEventListener("pagehide", note);
  })()` });
  Object.assign(t, {
    async goto(url) { await t.send("Page.navigate", { url }); await t.settle(); },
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
      return last.split("|")[2] || null;
    },
    // The first visible element matching sel, in the page, open shadow roots and same-origin frames: its centre.
    async find(sel) {
      return t.eval(`(() => { const out = [];
        const walk = (root, ox, oy) => {
          for (const el of root.querySelectorAll(${JSON.stringify(sel)})) { const r = el.getBoundingClientRect();
            if (r.width && r.height && getComputedStyle(el).visibility !== 'hidden') out.push({ x: ox + r.x + r.width / 2, y: oy + r.y + r.height / 2 }); }
          for (const h of root.querySelectorAll('*')) if (h.shadowRoot) walk(h.shadowRoot, ox, oy);
          for (const f of root.querySelectorAll('iframe')) { try { const fr = f.getBoundingClientRect(); if (f.contentDocument) walk(f.contentDocument, ox + fr.x + f.clientLeft, oy + fr.y + f.clientTop); } catch {} }
        };
        walk(document, 0, 0); return out[0] || null; })()`);
    },
    // Values of the boxes with data-role=role, in the page, shadow roots and frames (other sites' frames too, through CDP).
    async values(role) {
      const out = [];
      const { frameTree } = await t.send("Page.getFrameTree");
      const frames = [];
      const walk = (n) => { frames.push(n.frame); (n.childFrames || []).forEach(walk); };
      walk(frameTree);
      for (const f of frames) {
        const { executionContextId } = await t.send("Page.createIsolatedWorld", { frameId: f.id, worldName: "harness-read" }).catch(() => ({}));
        if (!executionContextId) continue;
        const r = await t.send("Runtime.evaluate", { contextId: executionContextId, returnByValue: true, expression: `(() => { const out = [];
          const walk = (root) => { for (const el of root.querySelectorAll('[data-role="${role}"]')) out.push(el.value);
            for (const h of root.querySelectorAll('*')) if (h.shadowRoot) walk(h.shadowRoot); };
          walk(document); return out; })()` }).catch(() => null);
        out.push(...(r?.result?.value || []));
      }
      return out;
    },
    // The same, with what such boxes held on the site's earlier pages
    // ("=" + digits: a row of one-digit boxes, all filled).
    async seen(role) {
      const out = await t.values(role).catch(() => []);
      const { frameTree } = await t.send("Page.getFrameTree");
      const frames = [];
      const walk = (n) => { frames.push(n.frame); (n.childFrames || []).forEach(walk); };
      walk(frameTree);
      for (const f of frames) {
        const { executionContextId } = await t.send("Page.createIsolatedWorld", { frameId: f.id, worldName: "harness-read" }).catch(() => ({}));
        if (!executionContextId) continue;
        const r = await t.send("Runtime.evaluate", { contextId: executionContextId, returnByValue: true,
          expression: `(() => { try { return (JSON.parse(sessionStorage.getItem("__harness_seen") || "{}")[${JSON.stringify(role)}] || []); } catch { return []; } })()` }).catch(() => null);
        out.push(...(r?.result?.value || []));
      }
      // And on pages of another site the sign-in passed through (SSO): what the harness saw while it watched.
      const memo = ((t.memo ||= {})[role] ||= []);
      for (const x of out) if (!memo.includes(x)) memo.push(x);
      return [...memo];
    },
    // Keep looking at the boxes while Vulti fills and sends; the returned function stops it.
    watch() {
      let on = true;
      const done = (async () => { while (on) { for (const r of ["user", "pw", "code", "code-box", "hp"]) await t.seen(r).catch(() => {}); await sleep(30); } })();
      return async () => { on = false; await done; };
    },
    // What tells one step of a sign-in from the next: the address, the step, the boxes shown.
    async mark() {
      let s = (await t.eval(`location.href + "|" + (document.body && document.body.dataset.step)`).catch(() => "")) + "|";
      for (const sel of ["[data-next]", '[data-role="pw"]', '[data-role="code"]', '[data-role="code-box"]']) s += (await t.find(sel).catch(() => null)) ? "1" : "0";
      return s;
    },
    // Presses sel in the page's frames, on other hosts of the site too.
    async clickInFrame(sel) {
      const { frameTree } = await t.send("Page.getFrameTree");
      for (const { frame } of frameTree.childFrames || []) {
        const { executionContextId } = await t.send("Page.createIsolatedWorld", { frameId: frame.id, worldName: "harness-read" }).catch(() => ({}));
        if (executionContextId) await t.send("Runtime.evaluate", { contextId: executionContextId, expression: `document.querySelector(${JSON.stringify(sel)})?.click()` });
      }
    },
    async click(sel) {
      const p = await t.find(sel);
      if (!p) return false;
      for (const type of ["mouseMoved", "mousePressed", "mouseReleased"]) {
        await t.send("Input.dispatchMouseEvent", { type, x: p.x, y: p.y, button: "left", clickCount: 1 });
      }
      return true;
    },
    async type(sel, text) {
      if (!(await t.click(sel))) return false;
      await t.send("Input.insertText", { text });
      return true;
    },
    async enter(sel) {
      if (sel) await t.click(sel);
      const k = { key: "Enter", code: "Enter", windowsVirtualKeyCode: 13, nativeVirtualKeyCode: 13 };
      await t.send("Input.dispatchKeyEvent", { type: "rawKeyDown", ...k });
      await t.send("Input.dispatchKeyEvent", { type: "char", text: "\r", ...k });
      await t.send("Input.dispatchKeyEvent", { type: "keyUp", ...k });
    },
    step: () => t.eval("document.body && document.body.dataset.step"),
    href: () => t.eval("location.href"),
  });
  return t;
}

// ------------------------------------------------------------------ the popup, pressed like a user

const POPUP_HELPERS = `const $ = (id) => document.getElementById(id);
  const vis = (id) => { const e = $(id); return !!e && !e.hidden && e.getClientRects().length > 0 && !e.closest('[hidden]'); };
  const txt = (id) => (vis(id) ? $(id).textContent.trim() : "");`;

async function openPopup(b) {
  const { targetInfos } = await b.cdp.send("Target.getTargets");
  for (const t of targetInfos) if (t.url.endsWith("/popup.html")) await b.cdp.send("Target.closeTarget", { targetId: t.targetId }).catch(() => {});
  await b.cdp.send("Target.activateTarget", { targetId: b.site.targetId });
  await sleep(50);
  const opened = await b.harness.eval("chrome.action.openPopup().then(() => 'ok', (e) => String(e))");
  let info = null;
  for (let i = 0; i < 60 && !info; i++) {
    await sleep(50);
    info = (await b.cdp.send("Target.getTargets")).targetInfos.find((t) => t.url.endsWith("/popup.html"));
  }
  if (!info) throw new Error(`the popup did not open (${opened})`);
  const p = await target(b.cdp, info.targetId);
  Object.assign(p, {
    is: (expr) => { if (VERBOSE) console.log("      popup:", expr.slice(0, 90)); return p.eval(`(() => { ${POPUP_HELPERS} return (${expr}); })()`); },
    async waitFor(expr, ms = 8000) {
      const end = Date.now() + ms;
      while (Date.now() < end) { if (await p.is(expr).catch(() => false)) return true; await sleep(100); }
      return false;
    },
    visible: (id) => p.is(`vis(${JSON.stringify(id)})`),
    text: (id) => p.is(`txt(${JSON.stringify(id)})`),
    click: (id) => p.is(`(vis(${JSON.stringify(id)}) && ($(${JSON.stringify(id)}).click(), true))`),
    set: (id, value) => p.is(`(($(${JSON.stringify(id)}).value = ${JSON.stringify(value)}), true)`),
    clickRow: (list, name) => p.is(`(() => { const r = [...$(${JSON.stringify(list)}).querySelectorAll('.row')].find((r) => r.textContent.trim() === ${JSON.stringify(name)}); return !!r && (r.click(), true); })()`),
    close: () => b.cdp.send("Target.closeTarget", { targetId: info.targetId }).catch(() => {}),
  });
  // Ready: the state is in (the home page's actions, the account page, or a notice).
  await p.waitFor(`vis('account-page') || vis('get') || txt('notice') || vis('pending')`, 5000);
  await sleep(100);
  return p;
}

// Get: the popup's Get (or the login's Get / Get 2FA code when it reopens on
// the login), a login picked from the list when there are several.
// Returns what the popup said.
async function vultiGet(b, { username = ACCOUNT.username, code = false, keepOpen = false } = {}) {
  const p = await openPopup(b);
  let button = null;
  if (await p.visible("account-page")) button = code && (await p.visible("account-code-get")) ? "account-code-get" : "account-get";
  else if (await p.visible("get")) button = "get";
  if (!button) {
    const said = { error: (await p.text("notice")) || (await p.text("status")) || "no Get" };
    if (!keepOpen) await p.close();
    return said;
  }
  await p.click(button);
  await p.waitFor(`vis('list-page') || txt('account-filled') || txt('status') || txt('account-status')`);
  let list = null;
  if (await p.visible("list-page")) {
    list = await p.is(`[...$('logins').children].map((e) => (e.tagName === 'H2' ? '#' : '') + e.textContent.trim())`);
    await p.clickRow("logins", username);
    await p.waitFor(`txt('account-filled') || txt('account-status')`);
  }
  const said = { filled: await p.text("account-filled"), status: (await p.text("account-status")) || (await p.text("status")), list };
  if (keepOpen) said.popup = p;
  else await p.close();
  return said;
}

// ------------------------------------------------------------------ the site's side

function siteApi(server, v, p, method = "GET") {
  const scheme = v.scheme === "http" ? "http" : "https";
  const port = scheme === "https" ? server.ports.https : server.ports.http;
  const lib = scheme === "https" ? https : http;
  return new Promise((resolve, reject) => {
    const req = lib.request({ host: "127.0.0.1", port, path: p, method, headers: { Host: `${v.host}:${port}` }, servername: v.host, rejectUnauthorized: false },
      (res) => { let b = ""; res.on("data", (c) => (b += c)); res.on("end", () => { try { resolve(JSON.parse(b)); } catch { resolve(b); } }); });
    req.on("error", reject);
    req.end();
  });
}
const events = async (server, v) => (await siteApi(server, v, "/__events")).map((e) => e);
const code6 = (digits = 6) => totp(TOTP_SECRET, { digits });

// ------------------------------------------------------------------ scenarios

// A sign-in walked to the end: on each step the user presses Get in Vulti,
// which fills and sends the form when nothing is left to type; otherwise the
// user does what only they can (a CAPTCHA, an emailed code) and sends it.
async function walkLogin(b, server, v, app, { maxSteps = 8 } = {}) {
  const t = b.site;
  const seen = { filledUser: false, filledPw: false, filledCode: false, steps: [], errors: [], said: [], honeypot: false, sentByVulti: 0, userSent: 0 };
  const username = v.user === "tel" ? ACCOUNT.phone : ACCOUNT.username;
  const login = app.logins[0];
  let opened = false, wrongTries = 0;
  for (let i = 0; i < maxSteps; i++) {
    const step = await t.settle();
    seen.steps.push(step);
    if (step === "home" || ["error", "missing", "wrong-scheme"].includes(step)) break;
    if (!opened && (await t.find("[data-open]"))) {
      opened = true;
      await t.click("[data-open]");
      if (step === "sso-choice") { await t.settle(); continue; }
      await sleep(150);
    }
    if (step === "choose") { await t.click(`[data-account="${ACCOUNT.username}"]`); continue; }
    const needsCode = step === "otp" || v.twofa === "same-page";
    // The vault's password: wrong-first and lockout sites are saved with an old one.
    if (v.extras.includes("wrong-first") && wrongTries === 0) login.password = OLD_PASSWORD;
    else if (v.extras.includes("lockout")) login.password = OLD_PASSWORD;
    else login.password = ACCOUNT.password;
    // Vulti: Get, and again after Next on a page that reveals the password box.
    const before = await t.href();
    const errBefore = await t.eval("(document.querySelector('#err') || {}).textContent || ''").catch(() => "");
    let sent = false;
    for (let pass = 0; pass < 2; pass++) {
      const was = await t.mark();
      const unwatch = t.watch();
      if (needsCode && login.code === "owner" && step === "otp") {
        // The login's page reopens with Ask owner for code.
        const said = await askOwner(b);
        seen.said.push(said);
      } else {
        const said = await vultiGet(b, { username, code: needsCode, keepOpen: login.code === "owner" && needsCode });
        seen.said.push({ filled: said.filled, status: said.status, error: said.error, list: said.list });
        if (said.popup) {
          // Same page code, a shared login: Ask owner for code, on the page the Get just filled.
          seen.said.push(await askOwner(b, said.popup));
        }
        if (needsCode && login.code === "elsewhere") {
          // The popup follows the ask; the worker fills the code when the other device sends it.
          const p = await openPopup(b);
          if (v.answer === "unlock") {
            // Opened again while locked: it says where the code is. Then Vulti unlocks.
            await p.waitFor(`vis('code')`, 4000).catch(() => {});
            seen.waited = await p.text("code-text");
            app.locked = false;
          }
          await p.waitFor(`/Declined|No code came/.test(txt('account-status')) || vis('code') && !/Press Share/.test(txt('account-status'))`, 8000);
          await waitValue(t, "code", 1500);
          seen.said.push({ status: await p.text("account-status"), code: await p.text("code-text") });
          await p.close();
          // Opened again after the code went in and the site moved on: the code still shows, with no new ask.
          await sleep(1200); await t.settle();
          const p2 = await openPopup(b);
          await p2.waitFor(`/\\d{3,4} \\d{3,4}/.test(txt('code-text')) || /Declined|No code came/.test(txt('account-status'))`, 4000).catch(() => {});
          seen.again = { shown: await p2.visible("code"), code: await p2.text("code-text"), status: await p2.text("account-status") };
          await p2.close();
        }
      }
      // Vulti sends the form itself when nothing is left to type: wait for that.
      await sleep(500);
      await t.settle();
      await unwatch();
      if ((await t.seen("user")).some((x) => x === username || x === username.toLowerCase())) seen.filledUser = true;
      if ((await t.seen("pw")).includes(login.password)) seen.filledPw = true;
      {
        const digits = v.twofa === "totp8" ? 8 : 6;
        const live = [code6(digits), totp(TOTP_SECRET, { digits, at: Date.now() - 30000 })];
        const got = [...(await t.seen("code")), ...(await t.seen("code-box")).filter((x) => x.startsWith("=")).map((x) => x.slice(1))];
        if (got.some((c) => live.includes(c))) seen.filledCode = true;
      }
      const err = await t.eval("(document.querySelector('#err') || {}).textContent || ''").catch(() => "");
      if ((await t.mark()) !== was || (err && err !== errBefore)) { sent = true; seen.sentByVulti++; break; }
      if (!(await t.find("[data-next]"))) break;
      await t.click("[data-next]");
      await sleep(200);
      await t.settle();
    }
    if ((await t.seen("hp")).some((x) => x)) seen.honeypot = true;
    if (!sent) {
    // The user's own steps: a CAPTCHA, a code Vulti cannot know.
    if (await t.find('[data-role="captcha"]')) await t.type('[data-role="captcha"]', "W4KE");
    if (await t.find("[data-captcha-widget]")) await t.click("[data-captcha-widget]");
    if (needsCode && !seen.filledCode && ["email", "sms", "backup"].includes(v.twofa)) {
      let c = BACKUP_CODE;
      if (v.twofa === "email" || v.twofa === "sms") c = (await siteApi(server, v, "/__outbox")).at(-1)?.code || "";
      await t.type('[data-role="code"]', c);
    }
    // A frame from another site: nothing of this login may go in; the user stops here.
    if (step === "framed" && v.layout === "xframe") break;
    if (needsCode && !seen.filledCode && login.code && login.code !== "here") break; // declined: nothing to send
    // Send it.
    seen.userSent++;
    if (v.submit === "enter" && step !== "otp" && step !== "id") await t.enter('[data-role="pw"]');
    else if (!(await t.click("[data-submit]"))) { seen.errors.push("no submit control"); break; }
    await sleep(250);
    await t.settle();
    }
    const err = await t.eval("(document.querySelector('#err') || {}).textContent || ''").catch(() => "");
    if (err && (await t.href()) === before) {
      seen.errors.push(err);
      if (v.extras.includes("wrong-first") && wrongTries === 0) { wrongTries++; continue; }
      if (v.extras.includes("lockout") && wrongTries < 3) { wrongTries++; continue; }
      break;
    }
  }
  const ev = await events(server, v);
  seen.signedIn = ev.some((e) => e.type === "signed-in");
  seen.locked = ev.some((e) => e.type === "locked");
  seen.events = ev.map((e) => e.type);
  return seen;
}

async function waitValue(t, role, ms) {
  const end = Date.now() + ms;
  while (Date.now() < end) { if ((await t.values(role)).some((x) => x)) return true; await sleep(200); }
  return false;
}

// Ask owner for code on the login's page, and wait for the answer (the popup follows the ask).
async function askOwner(b, p) {
  p = p || (await openPopup(b));
  const asked = await p.click("ask-code");
  await p.waitFor(`/Filled 2FA code|Declined|No answer|Failed/.test(txt('account-status')) || (vis('code') && !txt('account-status'))`, 9000);
  const said = { asked, status: await p.text("account-status"), code: await p.text("code-text") };
  await p.close();
  return said;
}

// The user types the sign-in; afterwards the popup offers to save it.
async function captureLogin(b, server, v, app) {
  const t = b.site;
  const username = v.user === "tel" ? ACCOUNT.phone : ACCOUNT.username;
  for (let i = 0; i < 6; i++) {
    const step = await t.settle();
    if (step === "home" || step === "otp" || !step) break;
    if (await t.find("[data-open]")) { await t.click("[data-open]"); if (step === "sso-choice") continue; await sleep(150); }
    if (step === "choose") { await t.click(`[data-account="${ACCOUNT.username}"]`); continue; }
    if (await t.find('[data-role="user"]:not([readonly])')) await t.type('[data-role="user"]:not([readonly])', username);
    if (await t.find("[data-next]")) { await t.click("[data-next]"); await sleep(200); }
    if (await t.find('[data-role="pw"]')) await t.type('[data-role="pw"]', ACCOUNT.password);
    if (await t.find('[data-role="code"]')) await t.type('[data-role="code"]', code6());
    if (await t.find('[data-role="captcha"]')) await t.type('[data-role="captcha"]', "W4KE");
    if (await t.find("[data-captcha-widget]")) await t.click("[data-captcha-widget]");
    if (v.submit === "enter" && step !== "id") await t.enter('[data-role="pw"]');
    else await t.click("[data-submit]");
    await sleep(300);
  }
  await t.settle();
  const p = await openPopup(b);
  const offered = await p.visible("pending");
  const offeredAs = await p.text("pending-text");
  if (offered) { await p.click("pending-save"); await p.waitFor(`!vis('pending') || txt('notice')`, 4000); }
  await p.close();
  const saved = app.saved.at(-1);
  return { offered, offeredAs, saved, ok: !!saved && saved.username === username && saved.password === ACCOUNT.password };
}

// One result line per expectation: { name, want, got, gap }
function judge(v, checks) {
  let status = "pass";
  const lines = [];
  for (const c of checks) {
    const gap = v.gap && v.gap[c.key];
    const same = JSON.stringify(c.got) === JSON.stringify(c.want);
    const s = gap ? (same ? "fixed" : "gap") : same ? "pass" : "fail";
    lines.push({ ...c, status: s, gap });
    if (s === "fail" || s === "fixed") status = "fail";
    else if (s === "gap" && status === "pass") status = "gap";
  }
  return { status, checks: lines };
}

// The vault for a site, as its test needs it.
function vaultFor(v) {
  const username = v.user === "tel" ? ACCOUNT.phone : ACCOUNT.username;
  const base = { host: v.host, username, password: ACCOUNT.password, secret: TOTP_SECRET, digits: v.twofa === "totp8" ? 8 : 6 };
  if (v.kind === "choose") {
    return [{ host: v.host, username: "old@example.com", password: "nope-1" }, { host: v.host, username: "work@example.com", password: "nope-2", recent: true }, { ...base, secret: undefined }];
  }
  if (v.kind === "device-code") return [{ ...base, code: v.code }];
  // Signing in happens on the SSO provider's page: the vault has that site's login.
  if (v.extras.includes("sso-redirect")) return [{ ...base, host: "sso.vulti.test", secret: undefined }];
  if (v.kind === "code-only") return [{ ...base, code: "owner" }];
  // Turning 2FA on: the login has no code yet (one it had would be filled into the setup page and sent).
  if (v.kind === "otp-setup") return [{ ...base, secret: undefined }];
  if (v.kind === "change" && v.style === "wrong-current") return [{ ...base, password: OLD_PASSWORD, code: "here" }];
  if (v.kind === "login" && ["email", "sms", "backup", "none"].includes(v.twofa)) return [{ ...base, secret: undefined }];
  return [{ ...base, code: "here" }];
}

async function runSite(b, server, app, v) {
  await siteApi(server, v, "/__reset", "POST");
  await b.newTab();
  await b.site.send("Network.clearBrowserCookies");
  app.reset(vaultFor(v));
  if (v.kind === "device-code") app.device.answer = v.answer === "unlock" ? "silent" : v.answer;
  if (v.answer === "unlock") app.locked = true;
  if (v.kind === "code-only") app.device.answer = "send";
  if (v.kind === "otp-setup") app.qrOnPage = v.expect.qrFound;
  const t = b.site;
  const base = `${v.scheme}://${v.host}:${v.scheme === "https" ? server.ports.https : server.ports.http}`;
  const checks = [];
  const add = (key, name, want, got, detail) => checks.push({ key, name, want, got, detail });

  if (v.kind === "login" && v.scheme === "http") {
    await t.goto(`${base}/login`);
    const said = await vultiGet(b);
    add("refuse", "plain http: Get is not offered and nothing is filled", true,
      !said.filled && /https/.test(said.error || "") && !(await t.values("pw")).some((x) => x) && !app.log.some((m) => m.type === "query"), said);
  } else if (["login", "device-code", "choose", "code-only"].includes(v.kind)) {
    await t.goto(`${base}/`);
    const w = await walkLogin(b, server, v, app);
    const detail = { steps: w.steps, said: w.said, errors: w.errors, events: w.events };
    if (v.expect.crossSite) {
      add("fill", "a frame from another host: the tab's login is not put in it", false, w.filledUser || w.filledPw, detail);
      add("said", "the popup says nothing was filled", true, w.said.some((x) => /Nothing to fill/.test(x.filled || "")), detail);
    } else if (v.expect.fill !== undefined) {
      add("fill", "username and password filled", v.expect.fill, w.filledUser && w.filledPw, detail);
    }
    if (v.expect.code !== undefined) {
      const how = { here: "from the vault", elsewhere: "sent by the other device", owner: "sent by the owner's device" }[app.logins[0]?.code] || "";
      add("code", v.expect.code ? `2FA code filled (${how})` : "a code Vulti does not have is left to the user", v.expect.code, w.filledCode, detail);
    }
    if (v.answer === "unlock") add("unlock", "locked, the popup says the code is on the other device; unlocked, it gets this device's", true,
      /other device/.test(w.waited || "") && w.said.some((x) => /^\d{3,4} \d{3,4}$/.test(x.code || "")), { waited: w.waited, said: w.said });
    if (w.again && v.expect.code && v.answer !== "unlock") add("code-again", "the popup, opened again after the other device's code went in, still shows that code", true,
      w.again.shown && /^\d{3,4} \d{3,4}$/.test(w.again.code) && !/No code came|Declined/.test(w.again.status), w.again);
    // A sign-in in two pages: the one Get fills the password page as it shows.
    if (v.kind === "login" && v.layout === "idfirst" && v.twofa === "none" && !v.extras.length && v.expect.signedIn && !v.expect.crossSite) {
      add("one-get", "a sign-in in two pages needs one Get: the password page is filled as it shows", true, app.queries === 1, { queries: app.queries });
    }
    // Nothing left for the user on a plain sign-in: Vulti sends each step itself.
    if (v.kind === "login" && v.twofa === "none" && (!v.extras.length || v.extras.includes("button-outside")) && v.expect.signedIn && !v.expect.crossSite) {
      add("sent", "the filled form is sent without the user pressing anything", true, w.sentByVulti > 0 && w.userSent === 0, { ...detail, sentByVulti: w.sentByVulti, userSent: w.userSent });
    }
    if (v.extras.includes("captcha-widget")) add("captcha", "a CAPTCHA not solved yet: the form is not sent", false, w.events.includes("no-captcha"), detail);
    if (v.expect.declined) {
      add("declined", "the popup says the other device declined", true, w.said.some((s) => /Declined/.test(s.status || "")), detail);
    }
    if (v.kind === "choose") {
      const l = w.said.find((s) => s.list)?.list || [];
      add("list", "the list: Recent first, then All", true, l[0] === "#Recent" && l[1] === "work@example.com" && l.includes("#All"), l);
    }
    if (v.expect.locked) add("locked", "locked after three wrong tries", true, w.locked, detail);
    else if (v.expect.signedIn !== undefined) add("signin", "signed in", v.expect.signedIn, w.signedIn, detail);
    if (v.extras.includes("honeypot")) add("honeypot", "the hidden decoy box left empty", false, w.honeypot);
    if (v.expect.capture) {
      await siteApi(server, v, "/__reset", "POST");
      await b.newTab();
      await b.site.send("Network.clearBrowserCookies");
      app.reset([]);
      await b.site.goto(`${base}/`);
      const c = await captureLogin(b, server, v, app);
      add("capture", "a typed sign-in is offered for Save, with the username, and saved", true, c.ok, c);
    }
  } else if (v.kind === "moved") {
    await t.goto(`${base}/login`);
    const other = `https://s001.vulti.test:${server.ports.https}/login`;
    // While the app asks for approval, the tab goes to another site.
    app.onQuery = async () => { await t.send("Page.navigate", { url: other }); await sleep(800); };
    const said = await vultiGet(b);
    await t.settle();
    add("refuse", "the tab went to another site meanwhile: nothing filled there", true,
      /changed|went to another site/i.test(`${said.status} ${said.error}`) && !(await t.values("pw")).some((x) => x), said);
  } else if (v.kind === "signup") {
    // An agent's sign-in fill, armed for this site, finds only a sign-up form.
    app.agent = { state: "armed", host: v.host, form: "login", username: ACCOUNT.username, current: ACCOUNT.password };
    await t.goto(`${base}/signup`);
    await sleep(1500);
    add("agent-signup", "an agent's armed sign-in fill puts nothing in a sign-up form", false,
      (await t.seen("user")).includes(ACCOUNT.username) || (await t.seen("new")).includes(ACCOUNT.password) || app.agentReports.some((r) => r.username || r.current_password),
      { reports: app.agentReports, state: app.agent.state });
    add("agent-why", "and its report says why: a sign-up form", true, app.agentReports.length > 0 && app.agentReports.every((r) => r.reason === "sign_up_form"), app.agentReports);
    app.agent = null;
    app.agentReports = [];
    await t.goto(`${base}/signup`);
    // The username is typed in Vulti's Add, not on the page: Generate puts it in the form too.
    const name = v.style === "username" ? "ana_k" : ACCOUNT.username;
    const p = await openPopup(b);
    await p.click("add");
    await p.waitFor(`vis('add-page')`);
    await p.set("add-user", name);
    await p.click("add-gen");
    await p.waitFor(`/Filled|Save/.test(txt('add-status')) || $('add-pass').value`);
    const generated = app.generated.at(-1);
    const others = [...(await t.values("email")), ...(await t.values("first"))];
    add("username", "Generate: Add's username in the form's username box, and in no other box", true,
      (await t.values("user"))[0] === name && !others.some((x) => x), { user: await t.values("user"), others });
    const nv = await t.values("new"), cv = await t.values("confirm");
    add("fill", "Generate: the new password in New (and Confirm)", true, !!generated && nv[0] === generated && (cv.length === 0 || cv[0] === generated), { new: nv, confirm: cv.length, status: await p.text("add-status") });
    await p.click("add-save");
    await p.waitFor(`vis('home') && txt('status')`);
    const status = await p.text("status");
    await p.close();
    // A click on the page closes the popup, so the user's own box is typed after Save.
    if (v.style === "username") await t.type('[data-role="email"]', ACCOUNT.username);
    add("saved", "Save: the login saved in Vulti with the email", true, app.saved.some((s) => s.username === name && s.password === generated), { saved: app.saved, status });
    await t.click("[data-submit]");
    await sleep(300); await t.settle();
    if (v.style === "email-verify") {
      const c = (await siteApi(server, v, "/__outbox")).at(-1)?.code || "";
      await t.type('[data-role="code"]', c); await t.click("[data-submit]"); await sleep(300); await t.settle();
    }
    const ev = await events(server, v);
    add("created", "the site created the account with that password", true, ev.some((e) => e.type === "created" && e.password === generated), ev.map((e) => e.type));
    const p2 = await openPopup(b);
    add("no-offer", "no second Save offer for a password Vulti saved", false, await p2.visible("pending"));
    await p2.close();
    if (v.style === "ac") {
      // An Edit that changes the username: on the sign-up form again, the box holding the old one takes the new.
      app.reset([{ host: v.host, username: name, password: generated }]);
      await t.goto(`${base}/signup`);
      // The page holds another address than the login's: the form's box takes the new one all the same.
      await t.type('[data-role="user"]', "typed@example.com");
      await t.type('[data-role="new"]', generated);
      await t.type('[data-role="confirm"]', generated);
      const p3 = await openPopup(b);
      await p3.click("get");
      await p3.waitFor(`vis('account-page') && vis('account-edit')`, 8000);
      await p3.click("account-edit");
      await p3.waitFor(`vis('edit-page')`);
      await p3.set("edit-user", "renamed@example.com");
      await p3.click("edit-save");
      await p3.waitFor(`vis('home') && txt('status') || /[a-z]{4}/.test(txt('edit-status')) && !/Approve/.test(txt('edit-status'))`);
      const said = (await p3.text("status")) || (await p3.text("edit-status"));
      await p3.close();
      add("rename", "Edit's Save with a new username puts it in the page's username box", true,
        (await t.values("user"))[0] === "renamed@example.com" && (await t.values("new"))[0] === generated && /New username filled/.test(said),
        { user: await t.values("user"), said, edits: app.edits.length });
    }
  } else if (v.kind === "change" || v.kind === "reset") {
    let mail = {};
    if (v.kind === "change") {
      await t.goto(`${base}/__signin?next=/account/password`);
    } else {
      await t.goto(`${base}/forgot`);
      await t.type('[data-role="user"]', ACCOUNT.username);
      await t.click("[data-submit]");
      await sleep(300); await t.settle();
      mail = (await siteApi(server, v, "/__outbox")).at(-1) || {};
      if (mail.link) await t.goto(mail.link.replace(/^https:\/\/[^/]+/, base));
      else if (mail.code) { await t.type('[data-role="code"]', mail.code); await t.click("[data-submit]"); await sleep(300); }
      const step = await t.settle();
      if (v.style === "expired") {
        add("refused", "an expired link is refused by the site", true, step === "expired");
        return judge(v, checks);
      }
      if (step === "otp") {
        const said = await vultiGet(b, { code: true });
        await sleep(500);
        add("code", "Get fills the 2FA code the reset asks for", true, (await t.seen("code")).includes(code6()), said);
        // Vulti sent it, unless the page is still asking.
        if ((await t.settle()) === "otp") { await t.click("[data-submit]"); await sleep(300); await t.settle(); }
      }
    }
    // Get (the login's page), Edit, Generate (into the page), Save.
    const login = app.logins[0];
    const was = login.password;
    const got = await vultiGet(b, { keepOpen: true });
    const p = got.popup || (await openPopup(b));
    await p.click("account-edit");
    await p.waitFor(`vis('edit-page')`);
    await p.click("edit-gen");
    await p.waitFor(`/Filled|Save/.test(txt('edit-status')) || $('edit-pass').type === 'text'`);
    if (v.kind === "change" && v.style === "ac") {
      // Generate's options show once it is used: a longest length and fewer words each make a new password, filled again.
      const n = app.generated.length;
      const shown = await p.is(`!$('edit-gen-opts').hidden && /3 words/.test($('edit-gen-opts').textContent) && $('edit-gen-opts-digits').checked`);
      await p.is(`(() => { const e = $('edit-gen-opts-longest'); e.value = '16'; e.dispatchEvent(new Event('change')); return true; })()`);
      await p.waitFor(`$('edit-pass').value.length <= 16`);
      await p.is(`($('edit-gen-opts').querySelector('button[aria-label="Fewer words"]').click(), true)`);
      await p.waitFor(`/2 words/.test($('edit-gen-opts').textContent)`);
      add("options", "Generate's options: a longest length and the number of words, each a new password kept to them", true,
        shown && app.generated.length === n + 2 && app.generated.at(-1).length <= 16 && app.genAsks.at(-1)?.max === 16 && app.genAsks.at(-1)?.words === 2,
        { shown, asks: app.genAsks, lengths: app.generated.map((x) => x.length) });
    }
    const generated = app.generated.at(-1);
    const cur = await t.values("cur"), nv = await t.values("new"), cv = await t.values("confirm");
    const curOk = v.kind === "reset" || cur[0] === was;
    add("fill", v.kind === "change" ? "Generate: current, new and confirm filled" : "Generate: the new password in New (and Confirm)", true,
      curOk && nv[0] === generated && (cv.length === 0 || cv[0] === generated), { cur, new: nv, confirm: cv, generated, status: await p.text("edit-status") });
    if (v.style === "webforms") add("delete", "the delete-account password box is left empty", false, (await t.values("delete")).some((x) => x));
    if (v.style === "ghost") add("ghost", "boxes that are not on show are left empty", false, (await t.values("ghost")).some((x) => x));
    if (v.style === "drupal-between") add("pin", "the password box that is neither current nor new is left empty", false, (await t.values("pin")).some((x) => x));
    await p.click("edit-save");
    await p.waitFor(`vis('home') && txt('status') || txt('edit-status') && !/Approve/.test(txt('edit-status'))`);
    const saidSave = (await p.text("status")) || (await p.text("edit-status"));
    await p.close();
    add("saved", "Save: the new password saved in Vulti", true, app.edits.some((e) => e.password === generated), { edits: app.edits.length, said: saidSave });
    if (await t.find('[data-role="code"]')) await t.type('[data-role="code"]', code6());
    await t.click("[data-submit]");
    await sleep(300); await t.settle();
    const ev = await events(server, v);
    if (v.kind === "change") {
      if (v.expect.changed) add("changed", "the site changed the password", true, ev.some((e) => e.type === "changed" && e.password === generated), ev.map((e) => e.type));
      else add("refused", "the site refused an out-of-date current password", true, ev.some((e) => e.type === "wrong-current"), ev.map((e) => e.type));
    } else {
      add("reset", "the site took the new password", true, ev.some((e) => e.type === "reset" && e.password === generated), ev.map((e) => e.type));
      if (v.style === "used-twice") {
        await t.goto(mail.link.replace(/^https:\/\/[^/]+/, base));
        add("refused", "the link does not work twice", true, (await t.settle()) === "used");
      }
    }
  } else if (v.kind === "otp-setup") {
    await t.goto(`${base}/__signin?next=/2fa/setup`);
    const got = await vultiGet(b, { keepOpen: true });
    const p = got.popup || (await openPopup(b));
    await p.click("account-edit");
    await p.waitFor(`vis('edit-page')`);
    await p.click("add-code");
    await p.waitFor(`vis('code-page') || txt('account-status') || txt('edit-status')`, 10000);
    let typedKey = false;
    if (await p.visible("code-page")) {
      // No QR code Vulti can read: the user types the setup key shown on the page.
      const key = await t.eval("(document.querySelector('[data-key]') || {}).textContent || ''");
      await p.set("code-key", key.trim());
      await p.is(`($('code-form').requestSubmit(), true)`);
      await p.waitFor(`txt('account-status') || txt('code-status')`, 6000);
      typedKey = true;
    }
    const said = (await p.text("account-status")) || (await p.text("code-status")) || (await p.text("edit-status"));
    await p.close();
    const added = app.codesAdded.at(-1) || {};
    add("qr", v.expect.qrFound ? "Save 2FA code reads the QR code from the page" : "no QR code: the setup key typed in instead", true,
      v.expect.qrFound ? added.images > 0 && !typedKey : typedKey && !!added.text, { added, said });
    add("saved", "the code saved on the login", true, /2FA code saved/.test(said), said);
    await t.type('[data-role="code"]', code6());
    await t.click("[data-submit]");
    await sleep(300); await t.settle();
    add("enabled", "2FA turned on with the code", true, (await events(server, v)).some((e) => e.type === "2fa-on"));
  } else if (v.kind === "agent") {
    // An agent armed a sign-in fill and opened the site: the extension fills
    // each step as its boxes show; the agent only presses the buttons.
    if (v.layout === "classic" && v.extras.length === 0) {
      // First, a person's own way in: a login of another site, found by the search, filled here with "Fill on <site>".
      app.findable = [{ username: "other@example.com", password: "Other-Pass-1", site: "elsewhere.example" }];
      await t.goto(`${base}/`);
      await t.settle();
      const p = await openPopup(b);
      await p.is(`(() => { const s = $('search'); s.value = 'elsewhere'; s.dispatchEvent(new Event('input')); return true; })()`);
      await p.click("search-go");
      await p.waitFor(`vis('found-one')`);
      const pill = await p.is(`$('found-fill').classList.contains('pill') && /^Fill on /.test($('found-fill').textContent.trim())`);
      await p.click("found-fill");
      await p.waitFor(`txt('found-status')`);
      const said = await p.text("found-status");
      const spaced = await p.is(`$('found-fill').getBoundingClientRect().top - $('found-fill').previousElementSibling.getBoundingClientRect().bottom >= 10`);
      await p.close();
      await sleep(400); await t.settle();
      const sent = /Wrong email or password/.test(String(await t.eval(`document.getElementById("err")?.textContent || ""`)));
      add("found", "a login the search found is filled and sent here by its button, and this site joins its alternate sites", true,
        pill && spaced && sent && /^Filled\./.test(said) && /alternate site/.test(said), { pill, spaced, sent, said });
      app.findable = [];
    }
    const arm = { state: "armed", host: v.host, form: "login", username: ACCOUNT.username, current: v.extras.some((x) => x === "wrong-password" || x === "alert-banner") ? "Wrong-Pass-9" : ACCOUNT.password };
    if (!v.extras.includes("armed-late")) app.agent = arm;
    await t.goto(`${base}/`);
    const has = async (role, want) => (await t.seen(role)).includes(want);
    const wait = async (f, ms) => { const end = Date.now() + ms; while (Date.now() < end) { if (await f()) return true; await sleep(100); } return false; };
    if (v.extras.includes("wrong-password") || v.extras.includes("alert-banner")) {
      // The site refuses the password: the report says the form is still there with an error marked.
      await wait(() => has("pw", "Wrong-Pass-9"), 6000);
      await sleep(900);
      await t.click("[data-submit]");
      await wait(async () => !!app.agentAfter, 10000);
      add("refused", "after the form is sent, the report says the page kept the form and marked an error", true,
        app.agentAfter?.left_form === false && app.agentAfter?.error_shown === true, { after: app.agentAfter, reports: app.agentReports });
      return judge(v, checks);
    }
    const away = v.extras.find((x) => /^(refused|accepted)-/.test(x));
    if (away) {
      // The form goes when it is sent; what the page around it says decides the report.
      await t.settle();
      if (v.layout === "modal") await t.click("[data-open]");
      await wait(() => has("pw", ACCOUNT.password), 6000);
      await sleep(900);
      if (v.layout === "modal") await t.click("[data-submit]"); else await t.clickInFrame("[data-submit]");
      const formGone = await wait(async () => !(await t.find("iframe, dialog[open]")), 3000);
      await wait(async () => !!app.agentAfter, 12000);
      const a = app.agentAfter;
      if (away === "refused-away") add("refused", "the form went and the page shows an error: the report says both", true, a?.left_form === true && a?.error_shown === true, a);
      else if (away === "refused-unmarked") add("refused", "the form went and the page announces something: not reported as a form left without an error", true, formGone && !a, a);
      else add("after", "the form went and nothing is said: the report says the page left the form", true, a?.left_form === true && a?.error_shown === false, a);
      return judge(v, checks);
    }
    if (v.extras.includes("armed-late")) {
      // The page was open before the arm: nothing asks until the agent clicks into a box.
      await t.settle();
      await sleep(800);
      app.agent = arm;
      await sleep(800);
      const before = await has("pw", ACCOUNT.password);
      await t.click('[data-role="pw"]');
      await wait(() => has("pw", ACCOUNT.password), 12000);
      add("late", "a click into the password box brings the fill armed after the page opened", true,
        !before && (await has("user", ACCOUNT.username)) && (await has("pw", ACCOUNT.password)), { before, reports: app.agentReports, state: app.agent.state });
      return judge(v, checks);
    }
    if (v.layout === "subframe" || v.layout === "xframe") {
      // The form is in a frame on another host, of this site or of another: left alone.
      await wait(() => has("pw", ACCOUNT.password), 2500);
      add("frame", "a frame from another host gets nothing", false,
        (await has("user", ACCOUNT.username)) && (await has("pw", ACCOUNT.password)), { reports: app.agentReports, state: app.agent.state });
      return judge(v, checks);
    }
    let opened = false;
    const steps = [];
    for (let i = 0; i < 6; i++) {
      const step = await t.settle();
      steps.push(step);
      if (step === "home" || !step) break;
      if (!opened && (await t.find("[data-open]"))) { opened = true; await t.click("[data-open]"); await sleep(150); }
      if (await t.find("[data-next]")) {
        await wait(() => has("user", ACCOUNT.username), 4000);
        await t.click("[data-next]");
        await sleep(200);
      }
      if (step === "id") { await wait(() => has("user", ACCOUNT.username), 4000); }
      else await wait(() => has("pw", ACCOUNT.password), 5000);
      if (!(await t.click("[data-submit]"))) break;
      await sleep(300);
    }
    await t.settle();
    const reports = app.agentReports;
    const detail = { steps, reports, state: app.agent.state };
    add("fill", "the armed fill reaches the username and the password, whatever step shows them", true,
      (await has("user", ACCOUNT.username)) && (await has("pw", ACCOUNT.password)), detail);
    add("once", "one password fill ends the arm; the username is reported where its box is", true,
      reports.filter((r) => r.current_password).length === 1 && reports.some((r) => r.username) && app.agent.state === "done", detail);
    if (v.extras.includes("pack-number")) add("pack", "a box too short for the username is left empty", false, (await t.seen("pack")).some((x) => x));
    await wait(async () => !!app.agentAfter, 8000);
    add("after", "after the form is sent, the report says the page left the form", true, app.agentAfter?.left_form === true && app.agentAfter?.error_shown === false, app.agentAfter);
    add("signin", "the agent signs in by pressing the buttons only", true, (await events(server, v)).some((e) => e.type === "signed-in"), detail);
    add("no-offer", "the agent's sign-in is not offered for saving", false, await (async () => { const p = await openPopup(b); const o = await p.visible("pending"); await p.close(); return o; })());
    if (v.layout === "classic" && v.extras.length === 0) {
      // Last: a code the popup shows is replaced by a new one when it runs out, not struck out.
      app.reset(vaultFor(v));
      app.nextCode = true;
      await t.goto(`${base}/home`);
      const p = await openPopup(b);
      await p.click("get");
      await p.waitFor(`vis('code') && txt('code-left')`, 8000);
      const first = await p.text("code-text");
      const asked = app.queries;
      await p.waitFor(`vis('code') && txt('code-left') && txt('code-text') !== ${JSON.stringify(first)}`, 36000).catch(() => {});
      const next = await p.text("code-text"), struck = await p.is(`$('code').classList.contains('expired')`);
      await p.close();
      add("renew", "a 2FA code that runs out in the popup is replaced by the next one, which came with it: the app is not asked again", true,
        /^\d{3} \d{3}$/.test(next) && next !== first && !struck && app.queries === asked, { first, next, struck, asked, queries: app.queries });
      app.nextCode = false;
    }
  } else if (v.kind === "checkout") {
    await t.goto(`${base}/checkout`);
    await sleep(300);
    const p = await openPopup(b);
    const offered = await p.visible("fill-card");
    const offeredAs = offered ? await p.is(`$('fill-card').querySelector('.label').textContent`) : "";
    let status = "";
    if (offered) { await p.click("fill-card"); await p.waitFor(`txt('status')`); status = await p.text("status"); }
    await p.close();
    const number = (await t.values("number")).some((x) => x.replace(/\s/g, "") === CARD.number);
    add("fill", v.expect.paid ? "Fill card offered and the card filled" : "a frame on another host: the card is not put in it", v.expect.paid, offered && number, { offered, status });
    if (["bank-names", "labels-only"].includes(v.style)) {
      const got = { cvv: await t.values("cvv"), month: await t.values("month"), year: await t.values("year"), holder: await t.values("holder") };
      const [m, y] = CARD.expiry.split("/");
      add("all", "the CVV, the expiry month and year lists and the cardholder are filled too", true,
        got.cvv[0] === CARD.cvv && +got.month[0] === +m && +got.year[0] % 100 === +y % 100 && got.holder[0] === CARD.holder, { got, status });
    }
    if (v.style === "hosted-overlay") {
      const got = { expiry: await t.values("expiry"), cvv: await t.values("cvv"), holder: await t.values("holder"), receipt: await t.values("receipt"), account: await t.values("account") };
      add("all", "the expiry, the CVV in its password box and the cardholder are filled too, and the email box and a password box beside a sentence about the CVV are left alone", true,
        got.expiry[0] === CARD.expiry && got.cvv[0] === CARD.cvv && got.holder[0] === CARD.holder && !got.receipt[0] && !got.account[0], { got, status });
      const raised = await t.eval(`document.querySelectorAll("[data-raised]").length`);
      add("noticed", "the page saw each box entered and left: its words moved off the four filled boxes", true, raised === 4, { raised });
    }
    if (v.style === "frame-provider") {
      // Three frames of the provider (number, expiry, CVC) and one of an unknown site with a whole card form.
      await sleep(400);
      const typed = (await events(server, v)).filter((e) => e.type === "typed");
      const at = (host, role) => typed.filter((e) => e.host === host && e.role === role).at(-1)?.value || "";
      const clean = (x) => x.replace(/[\s/]/g, "");
      const P = "provider.vultipay.test";
      add("provider", "a known provider's frames are filled, one box each, and the button names the provider; the unknown site's frame gets nothing", true,
        offeredAs === "Fill card (Test Pay)" && clean(at(P, "number")) === CARD.number && clean(at(P, "expiry")).length === 4 && at(P, "cvv") === CARD.cvv
        && !typed.some((e) => e.host !== P), { offeredAs, typed: typed.map((e) => `${e.host} ${e.role} ${e.value.length}`), status });
      return judge(v, checks);
    }
    if (v.style === "frame-host") {
      const got = [...(await t.values("cvv")), ...(await t.values("expiry")), ...(await t.values("holder"))];
      add("all", "nothing of the card is in the frame on the payments host, and Fill card is not offered", true, !offered && !got.some((x) => x), { got, status });
      return judge(v, checks);
    }
    if (v.style === "with-account") {
      await t.type('[data-role="email"]', ACCOUNT.username);
      await t.type('[data-role="account"]', ACCOUNT.password);
    }
    await t.click("[data-submit]");
    await sleep(300); await t.settle();
    // A username kept for a later password step: never a box of a card form.
    const kept = await b.harness.eval(`chrome.storage.session.get(null).then((all) => Object.entries(all).filter(([k]) => k.startsWith("ident:")).map(([, x]) => x.username))`);
    add("no-username", "nothing of the card is kept as a username", true, Array.isArray(kept) && !kept.length, { kept: Array.isArray(kept) ? kept.length : kept });
    // What the popup offers to save after paying: a new account's password, never a CVV.
    const saveOffer = async () => { const q = await openPopup(b); const text = (await q.visible("pending")) ? await q.text("pending-text") : ""; if (text && v.style === "with-account") { await q.click("pending-save"); await q.waitFor(`!vis('pending') || txt('notice')`, 4000); } await q.close(); return text; };
    const offer = await saveOffer();
    if (v.style === "with-account") {
      const saved = app.saved.at(-1);
      add("save", "the account's own password is offered for saving, not the CVV", true, !!offer && saved?.username === ACCOUNT.username && saved?.password === ACCOUNT.password, { offer });
    } else add("no-offer", "nothing of the card is offered for saving as a login", false, !!offer, { offer });
    if (v.style === "hosted-overlay") {
      await t.goto(`${base}/checkout`);
      await sleep(300);
      for (const role of ["number", "expiry", "cvv", "holder"]) await t.type(`[data-role="${role}"]`, CARD[role]);
      await t.click("[data-submit]");
      await sleep(300); await t.settle();
      const typed = await saveOffer();
      add("no-offer-typed", "nor a CVV the person typed", false, !!typed, { typed });
    }
    const ev = await events(server, v);
    add("paid", v.expect.paid ? "the payment went through" : "nothing sent to another site's frame", v.expect.paid, ev.some((e) => e.type === "paid"), ev.at(-1));
  }
  return judge(v, checks);
}

// ------------------------------------------------------------------ main

function selected() {
  const ids = args.filter((a) => /^s\d+$/.test(a));
  const kinds = args.flatMap((a, i) => (args[i - 1] === "--kind" ? [a] : []));
  return SITES.filter((v) => {
    if (ids.length) return ids.includes(v.id);
    if (!kinds.length) return true;
    return kinds.some((k) => v.kind === k
      || (k === "rules" && (["moved", "code-only"].includes(v.kind) || v.scheme === "http"))
      || (k === "device" && ["device-code", "code-only"].includes(v.kind))
      || (k === "2fa" && v.kind === "login" && v.twofa !== "none")
      || (k === "login" && ((v.kind === "login" && v.twofa === "none" && v.scheme === "https") || v.kind === "choose")));
  });
}

if (flag("--list")) {
  for (const v of SITES) console.log(`${v.id}  ${v.kind.padEnd(11)} ${v.title}${v.gap ? "   [gap: " + Object.keys(v.gap).join(", ") + "]" : ""}`);
  process.exit(0);
}

const sites = selected();
const jobs = Math.max(1, Math.min(+(opt("--jobs") || 4), sites.length));
const server = await start({ httpsPort: 0, httpPort: 0 });
const workers = [];
try {
  // One more browser, with the tab-picture grant, for the Turn on 2FA sites alone.
  const pictures = sites.some((v) => v.kind === "otp-setup");
  for (let i = 0; i < jobs + (pictures ? 1 : 0); i++) {
    const app = new FakeApp();
    const port = await app.listen();
    workers.push({ app, picture: i === jobs, b: await launch(port, i === jobs) });
  }
} catch (e) {
  console.log(String(e.message || e));
  workers.forEach((w) => { w.b?.close(); w.app.close(); });
  server.close();
  process.exit(2);
}
console.log(`${sites.length} sites, ${path.basename(workers[0].b.bin)} headless x${jobs}, the extension from ${path.relative(root, extDir) || extDir} with a fake app`);
const results = new Array(sites.length);
const counts = { pass: 0, fail: 0, gap: 0 };
let next = 0;
function print(v, r) {
  const mark = { pass: "ok  ", fail: "FAIL", gap: "gap " }[r.status];
  console.log(`  ${mark}  ${v.id}  ${v.title}`);
  for (const c of r.checks) {
    if (c.status === "fail") console.log(`          ✗ ${c.name}: wanted ${JSON.stringify(c.want)}, got ${JSON.stringify(c.got)}${c.detail ? "  " + JSON.stringify(c.detail).slice(0, VERBOSE ? 2000 : 300) : ""}`);
    if (c.status === "fixed") console.log(`          ! ${c.name} works now: remove the gap note "${c.gap}"`);
    if (c.status === "gap" && VERBOSE) console.log(`          ~ ${c.name}: ${c.gap}`);
  }
}
const taken = new Set();
await Promise.all(workers.map(async ({ app, b, picture }) => {
  for (;;) {
    const i = sites.findIndex((v, k) => !taken.has(k) && (v.kind === "otp-setup") === picture);
    if (i < 0) break;
    taken.add(i);
    const v = sites[i];
    let r;
    try {
      r = await runSite(b, server, app, v);
    } catch (e) {
      r = { status: "fail", checks: [{ name: "the run", status: "fail", detail: String(e.stack || e).split("\n").slice(0, 3).join(" ") }] };
    }
    counts[r.status]++;
    results[i] = { id: v.id, kind: v.kind, title: v.title, ...r };
    print(v, r);
  }
}));
workers.forEach((w) => { w.b.close(); w.app.close(); });
server.close();
if (opt("--json")) fs.writeFileSync(opt("--json"), JSON.stringify(results, null, 1));
console.log(`${counts.pass} passed, ${counts.fail} failed, ${counts.gap} known gaps`);
process.exit(counts.fail ? 1 : 0);
