// Vulti extension background worker.
//
// Trust rules:
//  * The host name sent to the native app always comes from the browser
//    (tab URL / message sender), never from anything the page says.
//  * Credentials are requested only on a user action (popup click or the
//    keyboard shortcut), for the top frame of the active tab. One request is
//    one approval in the app. The login picked is shown in the popup (its
//    username, password and code, with Copy). They are not stored; when a site has several
//    logins they are held in session storage (memory, not readable by pages,
//    and kept when the browser stops this worker) for a minute after the
//    last pick while the user picks
//    (and may go back and pick another).
//  * The popup's search field asks the app for anything the user typed
//    (one approval). What it finds is shown in the popup with Copy and is
//    never filled into a page: it may be another site's login.
//  * A captured login waiting to be saved lives only in session storage
//    (memory, not readable by pages) and expires after a few minutes.
//  * Agent fills (docs/SPEC.md 6.22): when the top frame of a tab has a
//    password field, the worker asks the app whether an agent's password
//    change is armed for that tab's host. The app answers only for an armed
//    rotation of that site; the worker fills that page once and tells the
//    app which fields it filled (never their values). No user action is
//    needed: the user allowed the agent in the app.

// Registered by the Vulti app on launch (Mac: its bundled vulti-native-host;
// Windows, Linux: vulti-relay), for this extension's id: in Chromium browsers
// the one fixed by the `key` in manifest.json, in Firefox the gecko id that
// scripts/build-extension.sh adds. This file runs unchanged in both, as
// Chrome's service worker and as Firefox's background script.
const NATIVE_HOST = "com.vulti.host";
// Raised whenever the popup and this worker change what they say to each
// other. Brave and Chrome read an unpacked popup from disk on every open but
// keep this worker until the extension reloads; the popup reloads it when
// the numbers differ (popup.js API).
const API = 12;
const PENDING_TTL_MS = 5 * 60 * 1000; // a captured login waiting to be saved
const HELD_TTL_MS = 60 * 1000; // several logins: a minute from the last pick
const HTTPS_ONLY = "Vulti only works on https pages";

function hostOf(url) {
  try {
    const u = new URL(url);
    const local = u.hostname === "localhost" || u.hostname === "127.0.0.1";
    if (u.protocol === "https:" || (u.protocol === "http:" && local)) return u.hostname;
  } catch {}
  return null;
}

const tabHost = (tab) => (tab ? hostOf(tab.url) : null);

// No host for the tab: an http page, or one Vulti may no longer read. The
// toolbar click lets Vulti read the tab until it goes to another site
// (account.proton.me -> mail.proton.me), so then it asks to be opened again.
const MOVED = "This tab went to another site. Close Vulti and open it again.";
const noHost = (tab) => ({ ok: false, error: tab && !tab.url ? MOVED : HTTPS_ONLY });

// The site a host belongs to: mail.proton.me and account.proton.me are
// proton.me; www.bbc.co.uk is bbc.co.uk. Near enough for the popup's card
// (the app looks logins up by the same site).
function siteOf(host) {
  const parts = String(host || "").split(".");
  if (parts.length <= 2 || /^\d+$/.test(parts.at(-1))) return host;
  const two = parts.at(-1).length === 2 && /^(co|com|org|net|ac|gov|edu|ne|or)$/.test(parts.at(-2));
  return parts.slice(two ? -3 : -2).join(".");
}

// The page a login was submitted on, without its query or fragment: sent
// with a save as the login page. The app normalises it again.
function pageOf(url) {
  try {
    const u = new URL(url);
    return u.origin + u.pathname;
  } catch {}
  return "";
}

function native(message) {
  return new Promise((resolve) => {
    chrome.runtime.sendNativeMessage(NATIVE_HOST, message, (reply) => {
      if (chrome.runtime.lastError || !reply) {
        resolve({ ok: false, error: chrome.runtime.lastError?.message || "Vulti app did not answer" });
      } else {
        resolve(reply);
      }
    });
  });
}

async function activeTab() {
  const [tab] = await chrome.tabs.query({ active: true, lastFocusedWindow: true });
  return tab;
}

// Several logins while the user picks: { tabId, host, credentials, at (the
// lookup), used (the last pick) }. In session storage, not a variable: the
// browser stops an idle worker after about 30 s, and a variable with it.
const HELD_KEY = "held";
const getHeld = async () => (await chrome.storage.session.get(HELD_KEY))[HELD_KEY] || null;
const setHeld = (held) => (held ? chrome.storage.session.set({ [HELD_KEY]: held }) : chrome.storage.session.remove(HELD_KEY));

const pendingKey = (tabId) => `pending:${tabId}`;

// Passwords Vulti put into a tab (a Get, or a new password after Edit or
// Add), as SHA-256 digests with their site: a form sent with one of them is
// a login Vulti already has, so no Save is offered for it. Session storage
// only, the newest few per tab, for as long as a captured login waits.
const filledKey = (tabId) => `filled:${tabId}`;
// The login Vulti last filled in a tab, by site (no password): the popup's card.
const lastKey = (tabId) => `last:${tabId}`;
const digest = async (s) =>
  [...new Uint8Array(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(s)))]
    .map((b) => b.toString(16).padStart(2, "0")).join("");

async function noteFilled(tabId, host, password) {
  if (!password) return;
  const key = filledKey(tabId);
  const now = Date.now();
  const kept = ((await chrome.storage.session.get(key))[key] || []).filter((f) => now - f.at < PENDING_TTL_MS);
  kept.unshift({ host, digest: await digest(password), at: now });
  await chrome.storage.session.set({ [key]: kept.slice(0, 5) });
}

async function wasFilled(tabId, host, password) {
  const key = filledKey(tabId);
  const d = await digest(password);
  return ((await chrome.storage.session.get(key))[key] || [])
    .some((f) => f.host === host && f.digest === d && Date.now() - f.at < PENDING_TTL_MS);
}

async function getPending(tabId, host) {
  const key = pendingKey(tabId);
  const pending = (await chrome.storage.session.get(key))[key];
  if (!pending) return null;
  // Kept across the site's own hosts: signing in often lands on another one
  // (login.example.com -> app.example.com).
  // Its 5 minutes run from the sign-in, or from the popup last offering it:
  // a login the popup shows with Save is still there when Save is pressed.
  if (siteOf(pending.host) !== siteOf(host) || Date.now() - Math.max(pending.at, pending.shown || 0) > PENDING_TTL_MS) {
    await clearPending(tabId);
    return null;
  }
  return pending;
}

// The "+" on the toolbar button: a captured login waits to be saved. The
// browser drops a tab's badge whenever the tab loads a page, so it is put
// back for each page of the site while the login waits.
function showPendingBadge(tabId) {
  chrome.action.setBadgeBackgroundColor({ color: "#7d581d" });
  chrome.action.setBadgeText({ tabId, text: "+" }).catch(() => {});
}

async function clearPending(tabId) {
  await chrome.storage.session.remove(pendingKey(tabId));
  chrome.action.setBadgeText({ tabId, text: "" }).catch(() => {});
}

// Runs inside the page. Must be self-contained. `code`: the login's current
// one-time code ("" for none), put in a one-time-code field when the page has one.
// codeOnly: the one-time-code field only, nothing else touched (a code the
// owner sent, docs/SPEC.md 6.30).
function fillInPage(host, username, password, code, codeOnly = false) {
  // Checked again here, in the page that is about to be filled: it may have
  // navigated between the background worker's check and this script running.
  const local = location.hostname === "localhost" || location.hostname === "127.0.0.1";
  if (location.hostname !== host || !(location.protocol === "https:" || (location.protocol === "http:" && local))) {
    return { moved: true };
  }
  const visible = (el) => {
    const r = el.getBoundingClientRect();
    const s = getComputedStyle(el);
    return r.width > 0 && r.height > 0 && s.visibility !== "hidden" && s.display !== "none";
  };
  const set = (el, value) => {
    const proto = Object.getPrototypeOf(el);
    const setter = Object.getOwnPropertyDescriptor(proto, "value")?.set;
    setter ? setter.call(el, value) : (el.value = value);
    el.dispatchEvent(new Event("input", { bubbles: true }));
    el.dispatchEvent(new Event("change", { bubbles: true }));
  };
  const usable = (el) => visible(el) && !el.disabled && !el.readOnly;
  const textish = 'input[type="text"], input[type="email"], input[type="tel"], input[type="number"], input:not([type])';
  // The one-time-code field: marked as one, or named like one and short or numeric.
  // Or a row of one-character boxes, one per digit.
  const fields = [...document.querySelectorAll(textish)].filter(usable);
  const label = (el) => `${el.name} ${el.id} ${el.placeholder} ${el.getAttribute("aria-label") || ""}`;
  const short = (el) => el.inputMode === "numeric" || el.type === "tel" || el.type === "number" || (el.maxLength >= 4 && el.maxLength <= 10);
  const looksLikeCode = (el) =>
    /one-time-code/.test(el.autocomplete) ||
    /otp|totp|2fa|mfa|one.?time|passcode|verif|backup.?code/i.test(label(el)) ||
    (/code|token/i.test(label(el)) && short(el));
  let codeField = null;
  let codeBoxes = [];
  if (code) {
    codeField =
      fields.find((el) => /one-time-code/.test(el.autocomplete)) ||
      fields.find((el) => /otp|totp|2fa|mfa|one.?time|passcode|verif/i.test(label(el))) ||
      fields.find((el) => /code|token/i.test(label(el)) && short(el)) ||
      null;
    if (!codeField) {
      const ones = fields.filter((el) => el.maxLength === 1);
      if (ones.length === code.length) codeBoxes = ones;
    }
  }
  const notCode = (el) => el !== codeField && !codeBoxes.includes(el) && !looksLikeCode(el);
  const passwords = [...document.querySelectorAll('input[type="password"]')].filter(usable);
  // `let`: a code-only fill clears both below.
  let pw = passwords.find((p) => p.autocomplete !== "new-password") || passwords[0];
  let user = null;
  if (pw) {
    const scope = pw.form || document;
    const candidates = [...scope.querySelectorAll(textish)].filter(usable).filter(notCode);
    user =
      candidates.find((c) => /username|email/.test(c.autocomplete)) ||
      candidates.filter((c) => c.compareDocumentPosition(pw) & Node.DOCUMENT_POSITION_FOLLOWING).pop() ||
      null;
  } else {
    // Username-first flows: no password box on this step yet.
    const candidates = [...document.querySelectorAll(textish)].filter(usable).filter(notCode);
    const hint = (c) => `${c.name} ${c.id} ${c.placeholder} ${c.getAttribute("aria-label") || ""}`;
    user =
      candidates.find((c) => /username|email|tel/.test(c.autocomplete)) ||
      candidates.find((c) => c.type === "email" || c.type === "tel") ||
      candidates.find((c) => /user|email|login|phone|mobile|tel/i.test(hint(c))) ||
      (candidates.length === 1 ? candidates[0] : null);
  }
  if (codeOnly) { user = null; pw = null; }
  if (user && username) set(user, username);
  if (pw) set(pw, password);
  if (codeField) set(codeField, code);
  codeBoxes.forEach((el, i) => set(el, code[i]));
  return { filledUser: !!(user && username), filledPassword: !!pw, filledCode: !!(codeField || codeBoxes.length) };
}

// Runs inside the page (each frame of the tab's own site). Must be
// self-contained. A payment-card form (SPEC.md 6.24): its fields told apart
// by autocomplete (cc-number, cc-exp, cc-exp-month, cc-exp-year, cc-csc,
// cc-name), else by an unmistakable name or id (android CardFill.kt's
// rules). `card` null: only says whether the frame has a card number field.
// Otherwise fills them: number, expiry (whole, or month and year, text or a
// list), CVV and cardholder. Never submits.
function cardInPage(host, card) {
  if (location.hostname !== host || location.protocol !== "https:") return { moved: true };
  const visible = (el) => {
    const r = el.getBoundingClientRect();
    const st = getComputedStyle(el);
    return r.width > 0 && r.height > 0 && st.visibility !== "hidden" && st.display !== "none";
  };
  const kindOf = (el) => {
    const ac = (el.autocomplete || el.getAttribute("autocomplete") || "").toLowerCase().split(/\s+/);
    const has = (...t) => t.some((x) => ac.includes(x));
    if (has("cc-number")) return "number";
    if (has("cc-csc")) return "cvv";
    if (has("cc-exp-month")) return "month";
    if (has("cc-exp-year")) return "year";
    if (has("cc-exp")) return "expiry";
    if (has("cc-name")) return "holder";
    const nm = `${el.name || ""} ${el.id || ""}`.toLowerCase();
    if (/card.?num|cc.?num|ccnumber|cardno/.test(nm)) return "number";
    if (/(^|[^a-z])(cvv|cvc|csc|cvv2|cid)([^a-z]|$)|card.?(security|verification)|card.?code/.test(nm)) return "cvv";
    if (/(exp|expiry|expiration).?(month|mm)|cc.?month|card.?month/.test(nm)) return "month";
    if (/(exp|expiry|expiration).?(year|yy)|cc.?year|card.?year/.test(nm)) return "year";
    if (/cc.?exp|card.?exp|expiry.?date|expiration.?date|exp.?date/.test(nm)) return "expiry";
    if (/card.?holder|name.?on.?card|cc.?name|holder.?name/.test(nm)) return "holder";
    return null;
  };
  const fields = [...document.querySelectorAll("input, select")]
    .filter((el) => visible(el) && !el.disabled && !el.readOnly && el.type !== "hidden" && el.type !== "password")
    .map((el) => ({ el, kind: kindOf(el) }))
    .filter((f) => f.kind);
  const has = fields.some((f) => f.kind === "number");
  if (!card) return { cardForm: has };
  if (!has) return { filled: [] };
  const set = (el, value) => {
    if (el.tagName === "SELECT") {
      const opt = [...el.options].find((o) => value.match(o));
      if (!opt) return false;
      el.value = opt.value;
    } else {
      const setter = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(el), "value")?.set;
      setter ? setter.call(el, value.text) : (el.value = value.text);
      el.dispatchEvent(new Event("input", { bubbles: true }));
    }
    el.dispatchEvent(new Event("change", { bubbles: true }));
    return true;
  };
  const text = (t) => ({ text: t, match: (o) => o.value.trim() === t || o.text.trim() === t });
  const m = /^\s*(\d{1,2})\s*[/\-. ]?\s*(\d{2}|\d{4})\s*$/.exec(card.expiry || "");
  const month = m && +m[1] >= 1 && +m[1] <= 12 ? +m[1] : null;
  const year = m ? +m[2] % 100 : null;
  const two = (n) => String(n).padStart(2, "0");
  const filled = new Set();
  for (const { el, kind } of fields) {
    let v = null;
    if (kind === "number" && card.number) v = text(card.number);
    else if (kind === "cvv" && card.cvv) v = text(card.cvv);
    else if (kind === "holder" && card.holder) v = text(card.holder);
    else if (kind === "expiry" && month) {
      // MM/YY unless the field is long enough for MM/YYYY and asks for it.
      const long = el.maxLength >= 7 || /yyyy/i.test(el.placeholder || "");
      v = text(`${two(month)}/${long && el.maxLength !== 5 ? 2000 + year : two(year)}`);
      v.match = (o) => o.value.includes(two(month)) && o.value.includes(two(year));
    } else if (kind === "month" && month) {
      v = { text: two(month), match: (o) => +o.value === month || +o.text.trim().slice(0, 2) === month };
    } else if (kind === "year" && year !== null) {
      const four = el.tagName === "SELECT" ? null : !(el.maxLength > 0 && el.maxLength <= 3);
      v = { text: four ? String(2000 + year) : two(year), match: (o) => +o.value % 100 === year && /^\d{2}(\d{2})?$/.test(o.value.trim()) };
    }
    if (v && set(el, v)) filled.add(kind);
  }
  return { filled: [...filled] };
}

// Runs inside the page. Must be self-contained. A change-password form:
// the current password into its current-password field, the new one into
// each new-password field (new and confirm). Fields are told apart by
// autocomplete, then by their labels, then by order.
function fillChangeInPage(host, current, next) {
  const local = location.hostname === "localhost" || location.hostname === "127.0.0.1";
  if (location.hostname !== host || !(location.protocol === "https:" || (location.protocol === "http:" && local))) {
    return { moved: true };
  }
  const visible = (el) => {
    const r = el.getBoundingClientRect();
    const s = getComputedStyle(el);
    return r.width > 0 && r.height > 0 && s.visibility !== "hidden" && s.display !== "none";
  };
  const set = (el, value) => {
    const proto = Object.getPrototypeOf(el);
    const setter = Object.getOwnPropertyDescriptor(proto, "value")?.set;
    setter ? setter.call(el, value) : (el.value = value);
    el.dispatchEvent(new Event("input", { bubbles: true }));
    el.dispatchEvent(new Event("change", { bubbles: true }));
  };
  const usable = (el) => visible(el) && !el.disabled && !el.readOnly;
  const label = (el) =>
    `${el.name} ${el.id} ${el.placeholder} ${el.getAttribute("aria-label") || ""} ${[...(el.labels || [])].map((l) => l.textContent).join(" ")}`;
  const pws = [...document.querySelectorAll('input[type="password"]')].filter(usable);
  let cur = pws.filter((p) => p.autocomplete === "current-password" || /current|old|existing|present/i.test(label(p)));
  let neu = pws.filter((p) => !cur.includes(p) && (p.autocomplete === "new-password" || /new|confirm|repeat|again|retype/i.test(label(p))));
  const rest = pws.filter((p) => !cur.includes(p) && !neu.includes(p));
  if (!current) {
    // A new login (a sign-up form): there is no current password, so every
    // field not marked as one is new or confirm ("Password", "Confirm").
    neu = pws.filter((p) => !cur.includes(p));
    cur = [];
  } else if (cur.length === 0 && neu.length === 0) {
    // Nothing says which is which: three fields are current, new, confirm;
    // fewer are new and confirm (a reset form).
    if (pws.length >= 3) [cur, neu] = [[pws[0]], pws.slice(1, 3)];
    else neu = pws.slice(0, 2);
  } else if (rest.length > 0) {
    if (cur.length === 0 && pws.indexOf(rest[0]) < pws.indexOf(neu[0])) cur = [rest[0]];
    else if (neu.length === 0) neu = rest.slice(0, 2);
  }
  cur = cur.slice(0, 1);
  neu = neu.slice(0, 2);
  cur.forEach((el) => set(el, current));
  neu.forEach((el) => set(el, next));
  return { current: cur.length > 0, newFields: neu.length };
}

// Tabs an agent fill went into: their next "submitted" is the agent's
// change, which Vulti already holds, so no save is offered for it.
const agentTabs = new Map(); // tabId -> time of the fill
let agentQuietUntil = 0; // the app is not running: do not start a helper per page

async function agentCheck(tab, url) {
  const host = hostOf(url);
  if (!host || Date.now() < agentQuietUntil) return;
  const reply = await native({ type: "agent-fill", host });
  if (!reply.ok) {
    agentQuietUntil = Date.now() + 5000;
    return;
  }
  const f = reply.fill;
  if (!f || !f.rotation) return;
  const now = await chrome.tabs.get(tab.id);
  let filled = { username: false, current_password: false, new_password_fields: 0, code: false };
  if (hostOf(now.url) === host) {
    if (f.form === "login") {
      const [r] = await chrome.scripting.executeScript({
        target: { tabId: tab.id, frameIds: [0] },
        func: fillInPage,
        args: [host, f.username || "", f.current || "", f.code || ""],
      });
      const x = r?.result || {};
      if (!x.moved) filled = { ...filled, username: !!x.filledUser, current_password: !!x.filledPassword, code: !!x.filledCode };
    } else {
      const [r] = await chrome.scripting.executeScript({
        target: { tabId: tab.id, frameIds: [0] },
        func: fillChangeInPage,
        args: [host, f.current || "", f.new || ""],
      });
      const x = r?.result || {};
      if (!x.moved) filled = { ...filled, current_password: !!x.current, new_password_fields: x.newFields || 0 };
    }
    agentTabs.set(tab.id, Date.now());
  }
  await native({ type: "agent-filled", rotation: f.rotation, filled });
}

async function query(tab) {
  const host = tabHost(tab);
  if (!host) return noHost(tab);
  const reply = await native({ type: "query", host });
  if (!reply.ok) return reply;
  // Those in Recent first (the app sends them so; a stable order otherwise).
  const creds = reply.credentials || [];
  return { ok: true, host, credentials: [...creds.filter((c) => c.recent === true), ...creds.filter((c) => c.recent !== true)] };
}

async function fill(tab, host, credential) {
  // The tab may have navigated while the app was asking for approval.
  const now = await chrome.tabs.get(tab.id);
  if (hostOf(now.url) !== host) return { ok: false, error: "The page changed; nothing was filled" };
  const [result] = await chrome.scripting.executeScript({
    target: { tabId: tab.id, frameIds: [0] },
    func: fillInPage,
    args: [host, credential.username, credential.password, credential.totp?.code || ""],
  });
  if (result?.result?.moved) return { ok: false, error: "The page changed; nothing was filled" };
  if (result?.result?.filledPassword) await noteFilled(tab.id, host, credential.password);
  // The popup opens on this login's card while the tab stays on the site.
  await chrome.storage.session.set({ [lastKey(tab.id)]: {
    host, username: credential.username, hasCode: !!credential.totp || credential.codeElsewhere === true || credential.ownerCode === true,
    ownerCode: credential.ownerCode === true } });
  // A login got here is used, as a Copy from Get is: it moves up the site's
  // list (Recent) at the vault's next unlock. Not waited for.
  native({ type: "used", host, username: credential.username }).catch(() => {});
  // The popup shows the login too (username, password, code), whatever the page took.
  return {
    ok: true, filledUser: false, filledPassword: false, filledCode: false, ...result?.result,
    username: credential.username, password: credential.password, totp: credential.totp || null,
    codeElsewhere: !credential.totp && credential.codeElsewhere === true,
    // A login shared with this device whose code its owner keeps: the popup can ask for it (docs/SPEC.md 6.30).
    ownerCode: credential.ownerCode === true,
  };
}

// A member's ask for a login's code (docs/SPEC.md 6.30), kept per tab while it lasts.
const askKey = (tabId) => `ask:${tabId}`;
const ASK_TTL_MS = 3 * 60 * 1000;

// The owner's code, once given, into the page's one-time-code field (only that), once.
async function fillAskedCode(tab, ask, code) {
  const now = await chrome.tabs.get(tab.id);
  if (hostOf(now.url) !== ask.host) return false;
  const [r] = await chrome.scripting.executeScript({
    target: { tabId: tab.id, frameIds: [0] },
    func: fillInPage,
    args: [ask.host, "", "", code, true],
  });
  return !r?.result?.moved && r?.result?.filledCode === true;
}

// `page`: where a captured login was submitted. A login typed into the
// popup has none: the open tab need not be the sign-in page.
// After Vulti saved a new password: into the page's new-password fields
// (new and confirm), and the old one into a current-password field, so a
// change-password or sign-up form only needs its button pressed. Nothing
// is submitted. The number of new-password fields filled; 0 if none.
// `saved` false: a generated password Vulti has not saved yet (Generate
// fills at once). It is not noted as Vulti's, so a page submitted before
// Save still raises the offer to save it.
async function fillNew(tab, host, current, next, saved = true) {
  const now = await chrome.tabs.get(tab.id);
  if (hostOf(now.url) !== host) return 0;
  const [r] = await chrome.scripting.executeScript({
    target: { tabId: tab.id, frameIds: [0] },
    func: fillChangeInPage,
    args: [host, current, next],
  });
  const n = r?.result?.moved ? 0 : r?.result?.newFields || 0;
  if (n && saved) await noteFilled(tab.id, host, next);
  return n;
}

// `host`: a captured login's own host, where it was typed; the tab may be
// on another host of the site by now.
async function save(tab, username, password, page, host = tabHost(tab)) {
  if (!host) return noHost(tab);
  const message = { type: "save", host, username, password };
  if (page) message.url = page;
  const reply = await native(message);
  if (reply.ok) await clearPending(tab.id);
  return reply;
}

chrome.runtime.onMessage.addListener((msg, sender, sendResponse) => {
  (async () => {
    // From the content script: the page has password fields.
    if (msg.type === "agent-check" && sender.tab && sender.frameId === 0) {
      await agentCheck(sender.tab, sender.url);
      return;
    }
    // From the content script: a login form was submitted.
    if (msg.type === "submitted" && sender.tab && sender.frameId === 0) {
      const agentAt = agentTabs.get(sender.tab.id);
      if (agentAt && Date.now() - agentAt < PENDING_TTL_MS) return;
      const host = hostOf(sender.url);
      if (!host || typeof msg.password !== "string" || !msg.password) return;
      // Vulti filled this password here: it has it already.
      if (await wasFilled(sender.tab.id, host, msg.password)) return;
      await chrome.storage.session.set({
        [pendingKey(sender.tab.id)]: {
          host,
          page: pageOf(sender.url),
          username: String(msg.username || ""),
          password: msg.password,
          at: Date.now(),
        },
      });
      showPendingBadge(sender.tab.id);
      return;
    }
    // From the content script: a page loaded. Signing in usually reloads or
    // moves the tab, which drops the badge: a login still waiting gets its
    // "+" back (one for another site, or too old, is dropped instead).
    if (msg.type === "page" && sender.tab && sender.frameId === 0) {
      const host = hostOf(sender.url);
      if (host && (await getPending(sender.tab.id, host))) showPendingBadge(sender.tab.id);
      return;
    }
    // Everything below is only accepted from the extension's own popup.
    if (sender.tab || sender.url !== chrome.runtime.getURL("popup.html")) return;
    const tab = await activeTab();
    if (msg.type === "state") {
      const host = tabHost(tab);
      const pending = host ? await getPending(tab.id, host) : null;
      // Offered in the popup now: kept long enough to press Save.
      if (pending) await chrome.storage.session.set({ [pendingKey(tab.id)]: { ...pending, shown: Date.now() } });
      const last = host ? (await chrome.storage.session.get(lastKey(tab.id)))[lastKey(tab.id)] : null;
      const status = await native({ type: "status" });
      return {
        api: API,
        host,
        app: status.ok ? (status.dev ? "dev" : "ok") : "missing",
        pending: pending && { username: pending.username },
        // The login last filled in this tab, while it is still on that site.
        // hasCode: it has a 2FA code (Get 2FA code), or not (Save 2FA code there).
        // ownerCode: a shared login whose code its owner keeps (Ask owner for code, docs/SPEC.md 6.30).
        last: last && siteOf(last.host) === siteOf(host) ? { username: last.username, hasCode: last.hasCode === true, ownerCode: last.ownerCode === true } : null,
        // The page has a card form: the popup offers Fill card.
        cardForm: host ? (await inFrames(tab, cardInPage, [host, null])).some((r) => r.cardForm) : false,
      };
    }
    // The search field: the app's locked-home Get for what was typed. The
    // popup shows the logins with Copy; nothing goes into the page.
    if (msg.type === "find") {
      const query = String(msg.query || "").trim().slice(0, 253);
      if (!query) return { ok: false, error: "missing query" };
      return native({ type: "find", query });
    }
    if (msg.type === "fill") {
      // From a login's page: Get that login only (a fresh approval, a fresh
      // code). The list stays held, so Back still picks from it.
      if (typeof msg.username === "string") {
        const found = await query(tab);
        if (!found.ok) return found;
        const creds = found.credentials;
        const credential = creds[msg.index]?.username === msg.username ? creds[msg.index] : creds.find((c) => c.username === msg.username);
        if (!credential) return { ok: false, error: "This login is no longer saved for this site." };
        if (creds.length > 1) await setHeld({ tabId: tab.id, host: found.host, credentials: creds, at: Date.now(), used: Date.now() });
        return { count: 1, ...(await fill(tab, found.host, credential)) };
      }
      await setHeld(null);
      const found = await query(tab);
      if (!found.ok) return found;
      if (found.credentials.length === 0) return { ok: true, count: 0 };
      if (found.credentials.length === 1) {
        return { count: 1, ...(await fill(tab, found.host, found.credentials[0])) };
      }
      await setHeld({ tabId: tab.id, host: found.host, credentials: found.credentials, at: Date.now(), used: Date.now() });
      return {
        ok: true, count: found.credentials.length, usernames: found.credentials.map((c) => c.username),
        // In the vault's Recent when the app last built its quick store (most recent first).
        recent: found.credentials.map((c) => c.recent === true),
      };
    }
    if (msg.type === "fill-choice") {
      // Kept for the rest of the minute: back to the list, another login, no new approval.
      // By its place in the list: two logins may share a username.
      const mine = await getHeld();
      const credential =
        mine && tab && mine.tabId === tab.id && Date.now() - mine.used < HELD_TTL_MS
          ? (Number.isInteger(msg.index) ? mine.credentials[msg.index] : mine.credentials.find((c) => c.username === msg.username))
          : null;
      if (credential && typeof msg.username === "string" && credential.username !== msg.username) {
        return { ok: false, error: "The list changed. Press Get again." };
      }
      if (!credential) {
        await setHeld(null);
        return { ok: false, error: "That took too long. Press Get again." };
      }
      await setHeld({ ...mine, used: Date.now() });
      // The code's seconds count from the lookup.
      const left = credential.totp ? credential.totp.remaining - Math.floor((Date.now() - mine.at) / 1000) : 0;
      if (!credential.totp || left > 0) {
        return fill(tab, mine.host, credential.totp ? { ...credential, totp: { code: credential.totp.code, remaining: left } } : credential);
      }
      // Run out while the user picked: not put in the page; the popup says so.
      const result = await fill(tab, mine.host, { ...credential, totp: null });
      return { ...result, totp: { code: credential.totp.code, remaining: 0 } };
    }
    if (msg.type === "code-ask") {
      // Ask the owner's devices for this login's code; the app sends the ask.
      const host = tabHost(tab);
      if (!host) return noHost(tab);
      const username = String(msg.username || "");
      const reply = await native({ type: "code-ask", host, username });
      if (reply.ok) await chrome.storage.session.set({ [askKey(tab.id)]: { id: reply.id, host, username, at: Date.now(), filled: false } });
      return reply;
    }
    if (msg.type === "code-ask-status") {
      const ask = tab && (await chrome.storage.session.get(askKey(tab.id)))[askKey(tab.id)];
      if (!ask || Date.now() - ask.at > ASK_TTL_MS) return { ok: true, state: "none" };
      const reply = await native({ type: "code-ask-status", id: ask.id });
      if (!reply.ok) return reply;
      // Given: into the page once, the first time the popup sees it.
      if (reply.state === "given" && !ask.filled) {
        reply.filledCode = await fillAskedCode(tab, ask, reply.code).catch(() => false);
        await chrome.storage.session.set({ [askKey(tab.id)]: { ...ask, filled: true } });
      }
      if (reply.state !== "asking" && reply.state !== "given") await chrome.storage.session.remove(askKey(tab.id));
      return { ...reply, username: ask.username };
    }
    if (msg.type === "save-pending") {
      const host = tabHost(tab);
      const pending = host && (await getPending(tab.id, host));
      if (!pending) return { ok: false, error: "Nothing to save" };
      return save(tab, pending.username, pending.password, pending.page, pending.host);
    }
    if (msg.type === "dismiss-pending") {
      if (tab) await clearPending(tab.id);
      return { ok: true };
    }
    if (msg.type === "edit") {
      // The app saves the changes to that login after its user check.
      // `site`: a login the search found, edited under its own site (the
      // app's, from its find reply). It may be another site's than the
      // page's, so nothing of it is filled into the page.
      const site = String(msg.site || "");
      const host = site || tabHost(tab);
      if (!host) return noHost(tab);
      const password = String(msg.password || "");
      const request = { type: "edit", host, username: String(msg.username || ""),
        new_username: String(msg.newUsername || ""), password };
      // The form's Site was changed: the login moves to it. The app names
      // the new site in its answer; an older app leaves the site as it was.
      const newSite = String(msg.newSite || "").trim();
      if (newSite) request.new_host = newSite;
      const reply = await native(request);
      if (reply.ok && newSite) reply.siteChanged = typeof reply.site === "string" && reply.site !== "";
      // A new password: onto the page too (a change-password form).
      if (reply.ok && msg.fillPage && !site) reply.filledNew = await fillNew(tab, host, String(msg.current || ""), password);
      return reply;
    }
    // A new password from the app's generator (the forms' Generate).
    // It goes onto the page's new-password fields at once (new and confirm),
    // before any Save.
    if (msg.type === "generate") {
      const reply = await native({ type: "generate" });
      const host = tabHost(tab);
      // `fill` false: for a login the search found, never onto this page.
      if (reply?.ok && host && msg.fill !== false && typeof reply.password === "string") {
        reply.filledNew = await fillNew(tab, host, String(msg.current || ""), reply.password, false).catch(() => 0);
      }
      return reply;
    }
    // Fill a card (SPEC.md 6.24): the open vault's cards, after the app's
    // user check; locked, none. The popup holds them only while it is open.
    if (msg.type === "cards") {
      const host = tabHost(tab);
      if (!host) return noHost(tab);
      return native({ type: "cards", host });
    }
    if (msg.type === "fill-card") {
      const host = tabHost(tab);
      if (!host) return noHost(tab);
      const c = msg.card || {};
      const card = { number: String(c.number || ""), expiry: String(c.expiry || ""), cvv: String(c.cvv || ""), holder: String(c.holder || "") };
      const results = await inFrames(tab, cardInPage, [host, card]);
      const filled = [...new Set(results.flatMap((r) => r?.filled || []))];
      return { ok: true, filled };
    }
    // Save 2FA code: the page's QR codes as pictures, or a setup key typed in,
    // for the login named `username` (empty: the site's only one).
    if (msg.type === "add-code") {
      // `site`: onto a login the search found, under its own site; the QR
      // is still read from this page.
      const host = String(msg.site || "") || tabHost(tab);
      if (!host) return noHost(tab);
      const text = String(msg.text || "");
      const images = text ? [] : await pageCodes(tab);
      return native({ type: "add-code", host, username: String(msg.username || ""), images, text });
    }
    if (msg.type === "save") {
      const password = String(msg.password || "");
      const reply = await save(tab, String(msg.username || ""), password);
      // A generated password for a new login: onto the page's sign-up form too.
      if (reply.ok && msg.fillPage) reply.filledNew = await fillNew(tab, tabHost(tab), "", password);
      return reply;
    }
  })().then(sendResponse, (e) => sendResponse({ ok: false, error: String(e?.message || e) }));
  return true;
});

// Save 2FA code. The page's square pictures (img, canvas, svg) that could be
// a QR code, where they are on screen; run in the page.
function qrCandidates() {
  const out = [];
  for (const el of document.querySelectorAll("img, canvas, svg")) {
    const r = el.getBoundingClientRect();
    if (r.width < 64 || r.height < 64 || r.width > 900 || r.height > 900) continue;
    if (Math.abs(r.width - r.height) > Math.max(r.width, r.height) * 0.2) continue;
    if (r.bottom <= 0 || r.right <= 0 || r.top >= innerHeight || r.left >= innerWidth) continue;
    out.push({ x: r.left, y: r.top, w: r.width, h: r.height });
  }
  // The biggest first: a setup QR is the largest square on its page.
  out.sort((a, b) => b.w * b.h - a.w * a.h);
  return { rects: out.slice(0, 6), width: innerWidth };
}

async function pngBase64(canvas) {
  const bytes = new Uint8Array(await (await canvas.convertToBlob({ type: "image/png" })).arrayBuffer());
  let s = "";
  for (let i = 0; i < bytes.length; i += 0x8000) s += String.fromCharCode(...bytes.subarray(i, i + 0x8000));
  return btoa(s);
}

// What the tab shows, cut to those pictures (with a margin, so a code's
// quiet zone is there), as PNG. With none, the whole view, smaller. The
// app reads the codes; every message to it stays under 1 MiB.
// A page function in each frame of the tab that Vulti may read (the tab's
// own site; a payment provider's frame on another site is out of reach),
// falling back to the top frame. Its results, frames that moved left out.
async function inFrames(tab, func, args) {
  let runs;
  try {
    runs = await chrome.scripting.executeScript({ target: { tabId: tab.id, allFrames: true }, func, args });
  } catch {
    runs = await chrome.scripting.executeScript({ target: { tabId: tab.id, frameIds: [0] }, func, args }).catch(() => []);
  }
  return runs.map((r) => r?.result).filter((r) => r && !r.moved);
}

async function pageCodes(tab) {
  const budget = 900_000;
  let found = { rects: [], width: 0 };
  try {
    [{ result: found }] = await chrome.scripting.executeScript({ target: { tabId: tab.id }, func: qrCandidates });
  } catch {}
  const shot = await chrome.tabs.captureVisibleTab(tab.windowId, { format: "png" });
  const view = await createImageBitmap(await (await fetch(shot)).blob());
  const scale = found.width ? view.width / found.width : 1;
  const images = [];
  let size = 0;
  for (const r of found.rects) {
    const pad = 16;
    const x = Math.max(0, Math.floor((r.x - pad) * scale)), y = Math.max(0, Math.floor((r.y - pad) * scale));
    const w = Math.min(view.width - x, Math.ceil((r.w + 2 * pad) * scale));
    const h = Math.min(view.height - y, Math.ceil((r.h + 2 * pad) * scale));
    if (w <= 0 || h <= 0) continue;
    const c = new OffscreenCanvas(w, h);
    c.getContext("2d").drawImage(view, x, y, w, h, 0, 0, w, h);
    const png = await pngBase64(c);
    if (size + png.length > budget) break;
    images.push(png);
    size += png.length;
  }
  if (!images.length) {
    for (let k = Math.min(1, 1600 / view.width); k > 0.2; k *= 0.7) {
      const c = new OffscreenCanvas(Math.round(view.width * k), Math.round(view.height * k));
      c.getContext("2d").drawImage(view, 0, 0, c.width, c.height);
      const png = await pngBase64(c);
      if (png.length <= budget) { images.push(png); break; }
    }
  }
  return images;
}

// Keyboard shortcut: fill straight away when there is exactly one login.
chrome.commands.onCommand.addListener(async (command, tab) => {
  if (command !== "fill") return;
  tab = tab || (await activeTab());
  const found = await query(tab);
  if (found.ok && found.credentials.length === 1) {
    await fill(tab, found.host, found.credentials[0]);
  } else {
    // None, several, or an error: let the popup show it.
    chrome.action.openPopup?.().catch(() => {});
  }
});

chrome.tabs.onRemoved.addListener((tabId) => {
  agentTabs.delete(tabId);
  chrome.storage.session.remove([pendingKey(tabId), filledKey(tabId), lastKey(tabId), askKey(tabId)]);
});

// The tab left the site (another site, not another page of it): the popup
// opens on Get again.
chrome.tabs.onUpdated.addListener(async (tabId, change) => {
  if (!change.url) return;
  const last = (await chrome.storage.session.get(lastKey(tabId)))[lastKey(tabId)];
  if (last && siteOf(hostOf(change.url)) !== siteOf(last.host)) chrome.storage.session.remove(lastKey(tabId));
});
