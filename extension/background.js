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
//  * A captured login waiting to be saved lives only in session storage
//    (memory, not readable by pages) and expires after a few minutes.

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
const API = 3;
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

async function getPending(tabId, host) {
  const key = pendingKey(tabId);
  const pending = (await chrome.storage.session.get(key))[key];
  if (!pending) return null;
  if (pending.host !== host || Date.now() - pending.at > PENDING_TTL_MS) {
    await clearPending(tabId);
    return null;
  }
  return pending;
}

async function clearPending(tabId) {
  await chrome.storage.session.remove(pendingKey(tabId));
  chrome.action.setBadgeText({ tabId, text: "" }).catch(() => {});
}

// Runs inside the page. Must be self-contained. `code`: the login's current
// one-time code ("" for none), put in a one-time-code field when the page has one.
function fillInPage(host, username, password, code) {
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
  let codeField = null;
  let codeBoxes = [];
  if (code) {
    const fields = [...document.querySelectorAll(textish)].filter(usable);
    const label = (el) => `${el.name} ${el.id} ${el.placeholder} ${el.getAttribute("aria-label") || ""}`;
    const short = (el) => el.inputMode === "numeric" || el.type === "tel" || el.type === "number" || (el.maxLength >= 4 && el.maxLength <= 10);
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
  const notCode = (el) => el !== codeField && !codeBoxes.includes(el);
  const passwords = [...document.querySelectorAll('input[type="password"]')].filter(usable);
  const pw = passwords.find((p) => p.autocomplete !== "new-password") || passwords[0];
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
    user =
      candidates.find((c) => /username|email/.test(c.autocomplete)) ||
      candidates.find((c) => /user|email|login/i.test(`${c.name} ${c.id}`)) ||
      null;
  }
  if (user && username) set(user, username);
  if (pw) set(pw, password);
  if (codeField) set(codeField, code);
  codeBoxes.forEach((el, i) => set(el, code[i]));
  return { filledUser: !!(user && username), filledPassword: !!pw, filledCode: !!(codeField || codeBoxes.length) };
}

async function query(tab) {
  const host = tabHost(tab);
  if (!host) return { ok: false, error: HTTPS_ONLY };
  const reply = await native({ type: "query", host });
  if (!reply.ok) return reply;
  return { ok: true, host, credentials: reply.credentials || [] };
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
  // The popup shows the login too (username, password, code), whatever the page took.
  return {
    ok: true, filledUser: false, filledPassword: false, filledCode: false, ...result?.result,
    username: credential.username, password: credential.password, totp: credential.totp || null,
  };
}

// `page`: where a captured login was submitted. A login typed into the
// popup has none: the open tab need not be the sign-in page.
async function save(tab, username, password, page) {
  const host = tabHost(tab);
  if (!host) return { ok: false, error: HTTPS_ONLY };
  const message = { type: "save", host, username, password };
  if (page) message.url = page;
  const reply = await native(message);
  if (reply.ok) await clearPending(tab.id);
  return reply;
}

chrome.runtime.onMessage.addListener((msg, sender, sendResponse) => {
  (async () => {
    // From the content script: a login form was submitted.
    if (msg.type === "submitted" && sender.tab && sender.frameId === 0) {
      const host = hostOf(sender.url);
      if (!host || typeof msg.password !== "string" || !msg.password) return;
      await chrome.storage.session.set({
        [pendingKey(sender.tab.id)]: {
          host,
          page: pageOf(sender.url),
          username: String(msg.username || ""),
          password: msg.password,
          at: Date.now(),
        },
      });
      chrome.action.setBadgeBackgroundColor({ color: "#7d581d" });
      chrome.action.setBadgeText({ tabId: sender.tab.id, text: "+" });
      return;
    }
    // Everything below is only accepted from the extension's own popup.
    if (sender.tab || sender.url !== chrome.runtime.getURL("popup.html")) return;
    const tab = await activeTab();
    if (msg.type === "state") {
      const host = tabHost(tab);
      const pending = host ? await getPending(tab.id, host) : null;
      const status = await native({ type: "status" });
      return {
        api: API,
        host,
        app: status.ok ? (status.dev ? "dev" : "ok") : "missing",
        pending: pending && { username: pending.username },
      };
    }
    if (msg.type === "fill") {
      await setHeld(null);
      const found = await query(tab);
      if (!found.ok) return found;
      if (found.credentials.length === 0) return { ok: true, count: 0 };
      if (found.credentials.length === 1) {
        return { count: 1, ...(await fill(tab, found.host, found.credentials[0])) };
      }
      await setHeld({ tabId: tab.id, host: found.host, credentials: found.credentials, at: Date.now(), used: Date.now() });
      return { ok: true, count: found.credentials.length, usernames: found.credentials.map((c) => c.username) };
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
    if (msg.type === "save-pending") {
      const host = tabHost(tab);
      const pending = host && (await getPending(tab.id, host));
      if (!pending) return { ok: false, error: "Nothing to save" };
      return save(tab, pending.username, pending.password, pending.page);
    }
    if (msg.type === "dismiss-pending") {
      if (tab) await clearPending(tab.id);
      return { ok: true };
    }
    if (msg.type === "save") return save(tab, String(msg.username || ""), String(msg.password || ""));
  })().then(sendResponse, (e) => sendResponse({ ok: false, error: String(e?.message || e) }));
  return true;
});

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

chrome.tabs.onRemoved.addListener((tabId) => chrome.storage.session.remove(pendingKey(tabId)));
