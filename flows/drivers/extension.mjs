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

// ------------------------------------------------------------------ the world

// `frames`: the addresses of the frames the page shows. The page's own document
// then has no box, and each frame has a sign-in and a card form: what went into
// which address is kept in `w.put`.
function world({ app = {}, tabUrl = "https://shop.example/login", page = {}, frames = null } = {}) {
  let skew = 0;
  const RealDate = Date;
  class FakeDate extends RealDate {
    static now() { return RealDate.now() + skew; }
  }
  const session = new Map();
  const native = []; // every message the worker sent the app
  const badges = [];
  let onMessage, onCommand;
  const tab = { id: 7, windowId: 1, url: tabUrl, active: true };
  const w = {
    tab, native, badges, session, page, put: [],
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
      default: return { ok: false, error: "unknown " + m.type };
    }
  };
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
      onUpdated: { addListener() {} },
    },
    scripting: {
      async executeScript({ target, func, args }) {
        if (frames) {
          // As the page functions themselves do it: each checks its own host, and https.
          const docs = [tab.url, ...frames].map((u, i) => ({ i, u: new URL(u) }))
            .filter((d) => target.allFrames || (target.frameIds || [0]).includes(d.i));
          return docs.map(({ i, u }) => {
            const here = u.protocol === "https:" && args?.length > 0 && [].concat(args[0]).includes(u.hostname);
            const put = (what) => { w.put.push(`${what} ${u.href}`); };
            if (!args?.length) return { result: /location\.hostname/.test(String(func)) ? u.hostname : null };
            if (!here) return { result: func.name === "shownFrames" ? [] : { moved: true } };
            switch (func.name) {
              case "shownFrames": return { result: i ? [] : frames.map((f) => new URL(f).hostname) };
              case "fillInPage":
                if (!i) return { result: { found: false, frames: frames.map((f) => new URL(f).hostname) } };
                put("login");
                return { result: { found: true, filledUser: true, filledPassword: true } };
              case "cardInPage":
                if (!i) return { result: {} };
                if (!args[1]) return { result: { cardForm: true, host: u.hostname } };
                put("card");
                return { result: { filled: ["number", "expiry", "cvv"] } };
              default: return { result: null };
            }
          });
        }
        const host = new URL(tab.url).hostname;
        // The frames' hosts (cardHosts): this page's own.
        if (!args?.length && func.name !== "stepProbe" && func.name !== "agentProbe" && /location\.hostname/.test(String(func))) return [{ result: host }];
        if (args && args[0] && ![].concat(args[0]).includes(host)) return [{ result: { moved: true } }];
        switch (func.name) {
          case "fillInPage": return [{ result: page.fill || { filledUser: true, filledPassword: true, filledCode: !!(args[3]) } }];
          case "fillChangeInPage": return [{ result: page.change || { current: true, newFields: 2 } }];
          case "cardInPage": return [{ result: args[1] ? { filled: ["number", "expiry", "cvv"] } : { cardForm: !!page.cardForm } }];
          // `page.probes`: what each look after an agent's fill finds, the last one from then on.
          case "agentProbe": return [{ frameId: 0, result: page.probes ? (page.probes.length > 1 ? page.probes.shift() : page.probes[0]) : null }];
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
  w.popup = (msg) => send(msg, { url: POPUP });
  w.page_ = (msg) => send(msg, { tab: { ...tab }, frameId: 0, url: tab.url });
  w.frame_ = (msg, n) => send(msg, { tab: { ...tab }, frameId: n, url: frames[n - 1] });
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
  async frames_exact_host() {
    // [page, frame, filled]
    for (const [page, frame, fills] of [
      ["https://shop.example/login", "https://shop.example/box", true],
      ["https://www.shop.example/login", "https://id.shop.example/box", false],
      ["https://shop.example/login", "https://www.shop.example/box", false],
      ["https://a.unknown.zz/login", "https://b.unknown.zz/box", false],
      ["https://a.github.io/login", "https://b.github.io/box", false],
      ["https://shop.example/login", "https://other.example/box", false],
      ["https://account.apple.com/", "https://idmsa.apple.com/box", true],
      ["https://apple.com/", "https://idmsa.apple.com/box", true],
      ["https://account.apple.com/", "http://idmsa.apple.com/box", false],
      ["https://account.apple.com/", "https://notapple.com/box", false],
      ["https://account.apple.com/", "https://id.notapple.com/box", false],
      ["https://account.apple.com/", "https://apple.com.example/box", false],
      ["https://account.apple.com/", "https://idmsa.apple.com.example/box", false],
      ["https://www.notapple.com/", "https://idmsa.apple.com/box", false],
      ["https://apple.com.example/", "https://idmsa.apple.com/box", false],
      ["https://account.apple.com.example/", "https://idmsa.apple.com.example/box", false],
    ]) {
      const says = `${new URL(frame).protocol}//${new URL(frame).hostname} in ${new URL(page).hostname}: ${fills ? "filled" : "left alone"}`;
      const login = world({ app: one, tabUrl: page, frames: [frame] });
      const r = await login.popup({ type: "fill" });
      check(r.ok && !!r.filledPassword === fills && login.put.length === (fills ? 1 : 0), `login, ${says}`);
      const card = world({ tabUrl: page, frames: [frame] });
      const st = await card.popup({ type: "state" });
      const c = await card.popup({ type: "fill-card", card: { number: "4111111111111111" } });
      check(!!st.cardForm === fills && (c.filled.length > 0) === fills && card.put.length === (fills ? 1 : 0), `card, ${says}`);
      const agent = world({ app: { "agent-fill": { ok: true, fill: { rotation: "r1", form: "login", username: "ana", current: "pw-1" } } }, tabUrl: page, frames: [frame] });
      await agent.frame_({ type: "agent-check" }, 1);
      check(agent.put.length === (fills ? 1 : 0) && agent.native.some((m) => m.type === "agent-fill") === fills, `agent, ${says}`);
    }
  },
  async frames_beside_each_other() {
    const w = world({ app: one, frames: ["https://bad.example/box", "https://shop.example/box", "https://x.shop.example/box"] });
    const r = await w.popup({ type: "fill" });
    check(r.filledPassword && w.put.join() === "login https://shop.example/box", "beside other frames, only the one on the page's own host is filled");
    const c = world({ tabUrl: "https://www.paypal.com/pay", frames: ["https://js.stripe.com/box", "https://bad.example/box"] });
    await c.popup({ type: "fill-card", card: { number: "4111111111111111" } });
    check(c.put.join() === "card https://js.stripe.com/box", "a known payment provider's frame still takes a card, and no other host's");
  },
  async frame_left_alone_says_so() {
    const w = world({ app: one, frames: ["https://id.shop.example/box"] });
    await w.shortcut();
    await w.flush();
    check(w.popupOpened === true && w.put.length === 0, "the shortcut that fills nothing opens the popup");
    check((await w.popup({ type: "state" })).last?.nothing === true, "which is told that nothing was filled");
    w.advance(6000);
    check((await w.popup({ type: "state" })).last?.nothing === false, "and no longer says so when opened later");
    const a = world({ app: { "agent-fill": { ok: true, fill: { rotation: "r1", form: "login", username: "ana", current: "pw-1" } } }, frames: ["https://id.shop.example/box"] });
    await a.page_({ type: "agent-check" });
    check(a.native.find((m) => m.type === "agent-filled")?.filled.reason === "other_site_frame", "an agent is told the box is in another host's frame");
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
    // The page took the form away before the second look: its answer is on the page by then.
    const seen = (o) => ({ doc: 1, password: 0, error: 0, alerts: 0, marks: 0, code: false, ...o });
    const sent = async (...probes) => {
      const p = world({ app: { "agent-fill": { ok: true, fill: { rotation: "r1", form: "change", current: "a", new: "b" } } }, page: { probes } });
      await p.page_({ type: "agent-check" });
      await new Promise((r) => setTimeout(r, 2600));
      return p.native.filter((m) => m.type === "agent-filled").map((m) => m.filled.after_submit).find(Boolean);
    };
    const [marked, announced, quiet, old] = await Promise.all([
      sent(seen({ password: 1 }), seen({ marks: 30 })),
      sent(seen({ password: 1 }), seen({ alerts: 30 })),
      sent(seen({ password: 1 }), seen()),
      sent(seen({ password: 1, marks: 30 }), seen({ marks: 30 })),
    ]);
    check(marked?.left_form === true && marked.error_shown === true, "a refusal shown at once, the form gone, is reported as an error");
    check(announced === undefined, "something announced at once, the form gone, is not reported as a form left without an error");
    check(quiet?.left_form === true && quiet.error_shown === false, "a form gone at once with nothing said is reported as left");
    check(old?.left_form === true && old.error_shown === false, "an error that was there before the fill is not the page's answer");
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
