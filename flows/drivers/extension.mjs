// The browser extension's user actions, run against the real
// extension/background.js in a VM with a fake `chrome.*` and a fake Vulti app
// on the other end of native messaging. No browser and no app needed.
//
//   node flows/drivers/extension.mjs            every case
//   node flows/drivers/extension.mjs --list     the case names
//   node flows/drivers/extension.mjs get_single save_captured ...
//
// What this covers: the worker's own rules (https only, popup-only requests,
// the held list's minute, a moved tab, save capture and its suppression,
// agent fills). It does not cover the page scripts (fillInPage and friends
// run in the page; their results are scripted here), the native host or the
// app. Those are apple/Harness --relay (Mac) and desktop BrowserBridgeTest.
import fs from "node:fs";
import path from "node:path";
import vm from "node:vm";
import { fileURLToPath } from "node:url";

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(here, "../..");
// VULTI_EXTENSION_DIR: another copy of extension/ (a worktree, a build).
const extDir = process.env.VULTI_EXTENSION_DIR || path.join(root, "extension");
const source = fs.readFileSync(path.join(extDir, "background.js"), "utf8");
const POPUP = "chrome-extension://vulti/popup.html";
// Hosts and their sites, as the core's normalize_host gives them (crates/vulti-core/tests/quick.rs checks the file).
const SITES = JSON.parse(fs.readFileSync(path.join(root, "flows/tests/site_hosts.json"), "utf8"));

// ------------------------------------------------------------------ the world

// `frames`: the hosts of the tab's frames, all on show. With them the page
// itself has nothing to fill; each frame's script checks its host as the real
// ones do first, and `filled` lists the hosts a login or a card went into.
function world({ app = {}, tabUrl = "https://shop.example/login", page = {}, frames = [] } = {}) {
  let skew = 0;
  const RealDate = Date;
  class FakeDate extends RealDate {
    static now() { return RealDate.now() + skew; }
  }
  const session = new Map();
  const native = []; // every message the worker sent the app
  const badges = [];
  let onMessage, onCommand, onUpdated;
  const tab = { id: 7, windowId: 1, url: tabUrl, active: true };
  const w = {
    tab, native, badges, session, page, frames, filled: [],
    app: { missing: false, ...app },
    // The tab navigates while the app is asking: tabs.get sees this url.
    navigateDuringAsk: null,
    advance(ms) { skew += ms; },
  };
  const answer = (m) => {
    const a = w.app;
    if (a.missing) return null;
    if (typeof a[m.type] === "function") return a[m.type](m);
    if (a[m.type]) return a[m.type];
    switch (m.type) {
      case "status": return { ok: true };
      case "query": return { ok: true, credentials: a.credentials || [] };
      case "used": case "save": case "edit": case "agent-filled": return { ok: true };
      case "find": return { ok: true, credentials: [{ username: "found", site: m.query }] };
      case "generate": return { ok: true, password: "Gen-erated-1" };
      case "cards": return { ok: true, cards: [{ number: "4111111111111111", expiry: "12/30", cvv: "123", holder: "A B" }] };
      case "agent-fill": return { ok: true, fill: null };
      case "agent-sites": return { ok: true, sites: m.hosts.map((h) => SITES[h] ?? null) };
      default: return { ok: false, error: "unknown " + m.type };
    }
  };
  const inFrames = (top, target, func, args) => [top, ...w.frames].map((host, frameId) => ({ host, frameId }))
    .filter(({ frameId }) => !target.frameIds || target.frameIds.includes(frameId))
    .map(({ host, frameId }) => {
      const mine = [].concat(args[0] ?? []).includes(host);
      const got = (result) => { w.filled.push(host); return { frameId, result }; };
      if (func.name === "shownFrames") return { frameId, result: mine && frameId === 0 ? w.frames : [] };
      if (func.name === "stepProbe" || func.name === "agentProbe") return { frameId, result: null };
      if (!args.length) return { frameId, result: host };
      if (!mine) return { frameId, result: { moved: true } };
      if (func.name === "cardInPage") return args[1] ? got({ filled: ["number"] }) : { frameId, result: { cardForm: true, host } };
      return frameId === 0 && func.name === "fillInPage" ? { frameId, result: { found: false, frames: w.frames } } : got({ filledUser: true, filledPassword: true, current: true, newFields: 1 });
    });
  const chrome = {
    runtime: {
      lastError: undefined,
      getURL: (p) => "chrome-extension://vulti/" + p,
      sendNativeMessage(host, message, cb) {
        native.push(message);
        const reply = answer(message);
        if (message.type === "query" && w.navigateDuringAsk) { tab.url = w.navigateDuringAsk; w.navigateDuringAsk = null; }
        queueMicrotask(() => {
          chrome.runtime.lastError = reply ? undefined : { message: "Specified native messaging host not found." };
          cb(reply || undefined);
          chrome.runtime.lastError = undefined;
        });
      },
      onMessage: { addListener: (f) => { onMessage = f; } },
    },
    tabs: {
      query: async () => [tab],
      get: async () => ({ ...tab }),
      captureVisibleTab: async () => { throw new Error("no screen in the harness"); },
      onRemoved: { addListener() {} },
      onUpdated: { addListener: (f) => { onUpdated = f; } },
    },
    scripting: {
      async executeScript({ target, func, args }) {
        const host = new URL(tab.url).hostname;
        if (w.frames.length) return inFrames(host, target, func, args || []);
        // The frames' hosts (cardHosts): this page's own.
        if (!args?.length && func.name !== "stepProbe" && func.name !== "agentProbe" && /location\.hostname/.test(String(func))) return [{ result: host }];
        if (args && args[0] && ![].concat(args[0]).includes(host)) return [{ result: { moved: true } }];
        switch (func.name) {
          case "fillInPage": return [{ result: page.fill || { filledUser: true, filledPassword: true, filledCode: !!(args[3]) } }];
          case "fillChangeInPage": return [{ result: page.change || { current: true, newFields: 2 } }];
          case "cardInPage": return [{ result: args[1] ? { filled: ["number", "expiry", "cvv"] } : { cardForm: !!page.cardForm } }];
          default: return [{ result: null }];
        }
      },
    },
    storage: {
      session: {
        async get(k) { return session.has(k) ? { [k]: structuredClone(session.get(k)) } : {}; },
        async set(o) { for (const [k, v] of Object.entries(o)) session.set(k, structuredClone(v)); },
        async remove(k) { for (const key of [].concat(k)) session.delete(key); },
      },
    },
    action: {
      setBadgeText: async (b) => { badges.push(b.text); },
      setBadgeBackgroundColor() {},
      openPopup: async () => { w.popupOpened = true; },
    },
    commands: { onCommand: { addListener: (f) => { onCommand = f; } } },
  };
  const ctx = vm.createContext({
    chrome, URL, TextEncoder, crypto: globalThis.crypto, console, Date: FakeDate,
    queueMicrotask, structuredClone, setTimeout, clearTimeout,
  });
  vm.runInContext(source, ctx, { filename: "extension/background.js" });
  const send = (msg, sender) => new Promise((resolve) => {
    const keep = onMessage(msg, sender, resolve);
    if (keep !== true) resolve(undefined);
  });
  // The popup names the site it opened on with what it sends (popup.js: send).
  const openedOn = new URL(tabUrl).protocol === "https:" ? new URL(tabUrl).hostname : null;
  w.popup = (msg) => send({ on: openedOn, ...msg }, { url: POPUP });
  w.page_ = (msg) => send(msg, { tab: { ...tab }, frameId: 0, url: tab.url });
  // A message from the content script of a frame.
  w.frame_ = (msg, i) => send(msg, { tab: { ...tab }, frameId: i + 1, url: `https://${w.frames[i]}/` });
  w.goto = async (url) => { tab.url = url; await onUpdated(tab.id, { url }); };
  w.shortcut = () => onCommand("fill", { ...tab });
  w.flush = () => new Promise((r) => setTimeout(r, 5));
  return w;
}

// ------------------------------------------------------------------ checks

let failed = 0;
function check(ok, what) {
  if (ok) console.log("  ok    " + what);
  else { failed++; console.log("  FAIL  " + what); }
}
const one = { credentials: [{ username: "ana", password: "pw-1" }] };
const three = {
  credentials: [
    { username: "old", password: "pw-o" },
    { username: "work", password: "pw-w", recent: true },
    { username: "home", password: "pw-h", totp: { code: "123456", remaining: 20 } },
  ],
};

const CASES = {
  async get_single() {
    const w = world({ app: one });
    const r = await w.popup({ type: "fill" });
    check(r.ok && r.count === 1 && r.filledPassword, "one login: filled at once");
    await w.flush();
    check(w.native.some((m) => m.type === "used" && m.username === "ana"), "the login is marked used");
    const st = await w.popup({ type: "state" });
    check(st.last && st.last.username === "ana", "the popup reopens on that login's card");
  },
  async get_many_then_choose() {
    const w = world({ app: three });
    const r = await w.popup({ type: "fill" });
    check(r.ok && r.count === 3 && r.usernames[0] === "work", "several: a list, Recent first");
    const c = await w.popup({ type: "fill-choice", index: 2, username: "home" });
    check(c.ok && c.username === "home" && c.totp && c.totp.code === "123456", "the picked login is filled with its code");
    check(w.native.filter((m) => m.type === "query").length === 1, "no second approval while picking");
  },
  async choice_timeout() {
    const w = world({ app: three });
    await w.popup({ type: "fill" });
    w.advance(61_000);
    const c = await w.popup({ type: "fill-choice", index: 0, username: "work" });
    check(!c.ok && /too long/.test(c.error), "a pick after a minute asks for Get again");
  },
  async code_ran_out() {
    const w = world({ app: three });
    await w.popup({ type: "fill" });
    w.advance(25_000);
    const c = await w.popup({ type: "fill-choice", index: 2, username: "home" });
    check(c.ok && c.totp.remaining === 0, "a code that ran out while picking is not put in the page");
  },
  async get_none() {
    const w = world({ app: { credentials: [] } });
    const r = await w.popup({ type: "fill" });
    check(r.ok && r.count === 0, "no login for the site: nothing filled, says none");
  },
  async http_page() {
    const w = world({ app: one, tabUrl: "http://shop.example/login" });
    const r = await w.popup({ type: "fill" });
    check(!r.ok && /https/.test(r.error), "http page: refused, says https only");
    check(!w.native.some((m) => m.type === "query"), "the app is not asked");
  },
  async app_missing() {
    const w = world({ app: { missing: true } });
    const st = await w.popup({ type: "state" });
    check(st.app === "missing", "no app: the popup says so");
    const r = await w.popup({ type: "fill" });
    check(!r.ok && /native messaging host/.test(r.error), "Get without the app: an error, nothing filled");
  },
  async tab_moved() {
    const w = world({ app: one });
    w.navigateDuringAsk = "https://evil.example/login";
    const r = await w.popup({ type: "fill" });
    check(!r.ok && /page changed/.test(r.error), "the tab went elsewhere during approval: nothing filled");
  },
  // The page goes to another site by itself while the popup is open on the first.
  async tab_moved_under_popup() {
    const evil = "https://evil.example/";
    const card = { number: "4111111111111111", expiry: "12/30", cvv: "123" };
    const spy = async (msg, first) => {
      const w = world({ app: one });
      if (first) await w.popup(first);
      w.tab.url = evil;
      w.frames.push("evil.example"); // counts what goes into the page now there
      const r = await w.popup(msg);
      return { w, r };
    };
    const a = await spy({ type: "fill-card", card }, { type: "cards" });
    check(!a.w.filled.length && !a.r.ok, "a card approved for the shop is not filled into the page that took its place");
    const b = await spy({ type: "fill-found", username: "ana", password: "other-site-pw", site: "other.example" });
    check(!b.w.filled.length && !b.r.ok && !b.w.native.some((m) => m.type === "used"), "Fill on shop.example does not fill, or remember, another site");
    const c = await spy({ type: "generate", current: "pw-1", username: "ana" });
    check(!c.w.filled.length && c.r.password, "Generate gives a password and puts neither it nor the current one into another site's page");
    const d = await spy({ type: "save", username: "ana", password: "typed-1", fillPage: true });
    check(!d.w.filled.length && d.w.native.find((m) => m.type === "save")?.host === "shop.example", "Add saves for the site the popup shows and fills no other");
    const e = await spy({ type: "edit", username: "ana", newUsername: "ana", password: "pw-2", current: "pw-1", fillPage: true });
    check(!e.w.filled.length && e.w.native.find((m) => m.type === "edit")?.host === "shop.example", "Edit changes the login of the site the popup shows and fills no other");
    const f = await spy({ type: "cards" });
    check(!f.r.ok && !f.w.native.some((m) => m.type === "cards"), "the app is not asked for cards for a site the popup does not show");
  },
  async page_cannot_ask() {
    const w = world({ app: one });
    const r = await w.page_({ type: "fill" });
    check(r === undefined && !w.native.length, "a page asking for logins is ignored");
  },
  async save_captured() {
    const w = world();
    await w.page_({ type: "submitted", username: "new@x", password: "S3cret!" });
    check(w.badges.at(-1) === "+", "a new sign-in: the toolbar shows +");
    const st = await w.popup({ type: "state" });
    check(st.pending && st.pending.username === "new@x", "the popup offers Save");
    const r = await w.popup({ type: "save-pending" });
    const sent = w.native.find((m) => m.type === "save");
    check(r.ok && sent && sent.url === "https://shop.example/login" && sent.host === "shop.example", "saved for the tab's site and page");
    check(!(await w.popup({ type: "state" })).pending, "nothing left to save");
  },
  async save_after_fill_suppressed() {
    const w = world({ app: one });
    await w.popup({ type: "fill" });
    await w.page_({ type: "submitted", username: "ana", password: "pw-1" });
    check(!(await w.popup({ type: "state" })).pending, "a password Vulti filled is not offered for saving");
  },
  async dismiss_save() {
    const w = world();
    await w.page_({ type: "submitted", username: "u", password: "p" });
    await w.popup({ type: "dismiss-pending" });
    check(!(await w.popup({ type: "state" })).pending, "Not now: the offer goes");
  },
  async save_expires() {
    const w = world();
    await w.page_({ type: "submitted", username: "u", password: "p" });
    w.advance(5 * 60_000 + 1);
    const r = await w.popup({ type: "save-pending" });
    check(!r.ok && /Nothing to save/.test(r.error), "a captured login expires after five minutes");
  },
  async search() {
    const w = world();
    const r = await w.popup({ type: "find", query: "  bank " });
    check(r.ok && w.native.at(-1).query === "bank", "Search asks the app for what was typed, trimmed");
    const e = await w.popup({ type: "find", query: "   " });
    check(!e.ok, "an empty search is refused");
  },
  async generate_and_save_new() {
    const w = world();
    const g = await w.popup({ type: "generate" });
    const r = await w.popup({ type: "save", username: "me", password: g.password, fillPage: true });
    check(r.ok && r.filledNew === 2, "a generated password is saved and put in the sign-up form");
  },
  async change_password() {
    const w = world({ app: one });
    const r = await w.popup({ type: "edit", username: "ana", password: "pw-2", current: "pw-1", fillPage: true });
    const sent = w.native.find((m) => m.type === "edit");
    check(r.ok && sent.password === "pw-2" && r.filledNew === 2, "Edit saves the new password and fills the change form");
  },
  async fill_card() {
    const w = world({ page: { cardForm: true } });
    const st = await w.popup({ type: "state" });
    check(st.cardForm, "a card form: the popup offers Fill card");
    const cards = await w.popup({ type: "cards" });
    const r = await w.popup({ type: "fill-card", card: cards.cards[0] });
    check(r.ok && r.filled.includes("number"), "the card's fields are filled");
  },
  async shortcut_single() {
    const w = world({ app: one });
    await w.shortcut();
    await w.flush();
    check(w.native.some((m) => m.type === "used"), "the shortcut fills one login straight away");
  },
  async shortcut_many_opens_popup() {
    const w = world({ app: three });
    await w.shortcut();
    check(w.popupOpened === true, "the shortcut with several logins opens the popup");
  },
  async agent_fill() {
    const w = world({ app: { "agent-fill": { ok: true, fill: { rotation: "r1", form: "change", current: "a", new: "b" } } } });
    await w.page_({ type: "agent-check" });
    const done = w.native.find((m) => m.type === "agent-filled");
    check(done && done.rotation === "r1" && done.filled.new_password_fields === 2, "an armed agent rotation is filled once and reported (no values)");
    check(!JSON.stringify(done).includes('"b"'), "the report carries no password");
    await w.page_({ type: "submitted", username: "x", password: "b" });
    check(!(await w.popup({ type: "state" })).pending, "the agent's own submit is not offered for saving");
  },
  // Every two hosts of the table: a frame gets the page's login only when both are one site.
  async frame_sites() {
    let wrong = [], filled = 0, n = 0;
    for (const top of Object.keys(SITES)) for (const frame of Object.keys(SITES)) {
      if (top === frame) continue;
      n++;
      const w = world({ app: one, tabUrl: `https://${top}/`, frames: [frame] });
      await w.popup({ type: "fill" });
      if (w.filled.length) filled++;
      if (w.filled.length && SITES[top] !== SITES[frame]) wrong.push(`${top} -> ${frame}`);
    }
    check(!wrong.length, `${n} pairs of page and frame: no login into a frame of another site${wrong.length ? ": " + wrong.join(", ") : ""}`);
    // proton.me (3 hosts), bank.co.uk, tramites.gob.mx and the punycode shop (2 each), both ways.
    check(filled === 12, `a frame of the same site is filled (${filled} of 12)`);
  },
  async frame_cards() {
    for (const [top, frame, own] of [["tramites.gob.mx", "evil.gob.mx", false], ["victim.github.io", "evil.github.io", false],
      ["victim.com.", "evil.com.", false], ["www.bank.co.uk", "login.bank.co.uk", true]]) {
      const w = world({ tabUrl: `https://${top}/`, frames: [frame] });
      await w.popup({ type: "fill-card", card: { number: "4111111111111111" } });
      check(w.filled.includes(top) && w.filled.includes(frame) === own, `a card on ${top}: its frame of ${frame} ${own ? "is filled" : "gets nothing"}`);
    }
  },
  // An app from before "agent-sites", or none at all: only the very same host.
  async frame_sites_old_app() {
    for (const reply of [{ ok: false, error: "unrecognised request" }, null, { ok: true }, { ok: true, sites: ["proton.me"] }, { ok: true, sites: [null, null] }]) {
      const w = world({ app: { ...one, "agent-sites": () => reply }, tabUrl: "https://mail.proton.me/", frames: ["account.proton.me"] });
      await w.popup({ type: "fill" });
      await w.popup({ type: "fill-card", card: { number: "4111111111111111" } });
      check(!w.filled.includes("account.proton.me"), `the app answers ${JSON.stringify(reply)}: a frame on another host gets nothing`);
    }
    const w = world({ app: { ...one, "agent-sites": { ok: false } }, tabUrl: "https://mail.proton.me/", frames: ["mail.proton.me"] });
    await w.popup({ type: "fill" });
    check(w.filled.includes("mail.proton.me"), "a frame on the page's own host is filled as before");
  },
  async agent_frame_sites() {
    const armed = { "agent-fill": { ok: true, fill: { rotation: "r1", form: "login", username: "ana", current: "a" } } };
    const x = world({ app: armed, tabUrl: "https://evil.gob.mx/", frames: ["tramites.gob.mx"] });
    await x.frame_({ type: "agent-check" }, 0);
    check(!x.filled.length && !x.native.some((m) => m.type === "agent-fill"), "a site framed by another site's page asks for no agent's fill");
    const y = world({ app: armed, tabUrl: "https://account.proton.me/", frames: ["mail.proton.me"] });
    await y.frame_({ type: "agent-check" }, 0);
    check(y.filled.includes("mail.proton.me"), "a frame on another host of the page's own site is filled");
  },
  async save_across_hosts() {
    const from = async (url, app = {}) => {
      const w = world({ app, tabUrl: "https://account.proton.me/" });
      await w.page_({ type: "submitted", username: "u", password: "p" });
      await w.goto(url);
      const st = await w.popup({ type: "state" });
      return { w, offered: !!st.pending };
    };
    check((await from("https://mail.proton.me/")).offered, "a login typed on another host of the site is still offered");
    check(!(await from("https://other.example/")).offered, "not on another site");
    const old = await from("https://mail.proton.me/", { "agent-sites": { ok: false } });
    check(!old.offered, "an app that cannot say: not offered on another host");
    await old.w.goto("https://account.proton.me/");
    check(!!(await old.w.popup({ type: "state" })).pending, "and still there on the host it was typed on");
  },
  async code_ask_owner() {
    let state = "asking";
    const w = world({ app: { "code-ask": { ok: true, id: "q1" }, "code-ask-status": () => ({ ok: true, state, code: "654321" }) } });
    await w.popup({ type: "code-ask", username: "ana" });
    check((await w.popup({ type: "code-ask-status" })).state === "asking", "asking the owner for the code");
    state = "given";
    const r = await w.popup({ type: "code-ask-status" });
    check(r.state === "given" && r.filledCode === true, "the owner's code goes into the page once");
  },
};

// ------------------------------------------------------------------ main

const args = process.argv.slice(2);
if (args.includes("--list")) { console.log(Object.keys(CASES).join("\n")); process.exit(0); }
const names = args.length ? args : Object.keys(CASES);
for (const n of names) {
  if (!CASES[n]) { console.log(`unknown case ${n}`); process.exit(2); }
  console.log(n);
  try { await CASES[n](); } catch (e) { failed++; console.log("  FAIL  threw: " + (e.stack || e)); }
}
console.log(failed ? `${failed} check(s) failed` : "all checks passed");
process.exit(failed ? 1 : 0);
