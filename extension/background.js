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
const API = 13;
const PENDING_TTL_MS = 5 * 60 * 1000; // a captured login waiting to be saved
const HELD_TTL_MS = 60 * 1000; // several logins: a minute from the last pick
// English text the popup translates and shows (popup.js: say; scripts/i18n.py finds it here).
const shown = (text) => text;
const HTTPS_ONLY = shown("Vulti only works on https pages");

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
const MOVED = shown("This tab went to another site. Close Vulti and open it again.");
const noHost = (tab) => ({ ok: false, error: tab && !tab.url ? MOVED : HTTPS_ONLY });

// The site a host belongs to: mail.proton.me and account.proton.me are
// proton.me; www.bbc.co.uk is bbc.co.uk. Near enough for the popup's card
// and the offer to save, never for what is filled (fillsTogether).
function siteOf(host) {
  const parts = String(host || "").split(".");
  if (parts.length <= 2 || /^\d+$/.test(parts.at(-1))) return host;
  const two = parts.at(-1).length === 2 && /^(co|com|org|net|ac|gov|edu|ne|or)$/.test(parts.at(-2));
  return parts.slice(two ? -3 : -2).join(".");
}

// Domains whose every host is known to have one owner. Apple's sign-in is a
// frame of idmsa.apple.com in account.apple.com.
const ONE_OWNER = ["apple.com"];

// Whether a fill for one host may go to the other: the exact same host, or
// two hosts of one domain above. No other two hosts are taken for one site.
// The page functions check the frame's host and https again as they fill.
function fillsTogether(a, b) {
  if (!a || !b) return false;
  return a === b || ONE_OWNER.some((d) => [a, b].every((h) => h === d || h.endsWith("." + d)));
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
        resolve({ ok: false, error: chrome.runtime.lastError?.message || shown("Vulti app did not answer") });
      } else {
        resolve(reply);
      }
    });
  });
}

// A device may hold two vaults (docs/SPEC.md 6.37). The app answers the
// extension from the one in front only, and every row it sends (a login,
// a found login, a card) carries "mark": which vault served it. What is
// then asked about a row (used, code-ask, edit, add-code) echoes that
// mark; when another vault is in front by then the app answers "gone" and
// does nothing, and what this tab held of the row is dropped. Nothing
// else about the vaults is kept here: no vault is ever named in a save.
const marked = (message, mark) => (typeof mark === "string" && mark ? { ...message, mark } : message);
// The vaults for the popup's two logos, the one in front first, from the
// app's status; none with one vault. [{ colour, mark, active }]
const vaultsOf = (status) => (Array.isArray(status?.homes) ? status.homes : [])
  .filter((h) => typeof h?.mark === "string" && h.mark)
  .map((h) => ({ colour: String(h.colour || "").slice(0, 16), mark: h.mark, active: h.active === true }))
  .slice(0, 2);
// What this tab holds of a vault's rows: the login last filled, a code
// asked for it, the list being picked from.
async function dropRows(tabId) {
  await chrome.storage.session.remove([lastKey(tabId), askKey(tabId)]);
  const held = await getHeld();
  if (held && held.tabId === tabId) await setHeld(null);
}
// A row this tab still holds, when the app says another vault is in front
// now: it is dropped, and nothing of it is filled or shown. True: gone.
async function rowGone(tab, mark, status = null) {
  if (typeof mark !== "string" || !mark) return false;
  const front = vaultsOf(status || (await native({ type: "status" }).catch(() => null))).find((v) => v.active)?.mark;
  if (!front || front === mark) return false;
  if (tab) await dropRows(tab.id);
  return true;
}
// A request about a row, with its mark; "gone": this tab's rows go.
async function aboutRow(tab, message, mark) {
  const reply = await native(marked(message, mark));
  if (reply?.error === "gone" && tab) await dropRows(tab.id);
  return reply;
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
// The username sent on an identifier-first sign-in's first step.
const identKey = (tabId) => `ident:${tabId}`;
// A content script's message from the tab's top frame, or from a frame of
// the same host as the tab (a sign-in form in a same-site frame).
const ownFrame = (sender) =>
  !!sender.tab && (sender.frameId === 0 || (!!hostOf(sender.url) && hostOf(sender.url) === tabHost(sender.tab)));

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
// In the colour of the vault in front, whose save it will be (the popup's light accents).
const BADGE = { gold: "#7d581d", teal: "#206967", blue: "#2a5fa5", violet: "#753ec9", magenta: "#a13183", red: "#a93830", green: "#246c33", grey: "#5c5f66" }; // colours: ok
async function showPendingBadge(tabId) {
  chrome.action.setBadgeText({ tabId, text: "+" }).catch(() => {});
  const front = vaultsOf(await native({ type: "status" }).catch(() => null)).find((v) => v.active);
  chrome.action.setBadgeBackgroundColor({ tabId, color: BADGE[front?.colour] || BADGE.gold })?.catch(() => {});
}

async function clearPending(tabId) {
  await chrome.storage.session.remove(pendingKey(tabId));
  chrome.action.setBadgeText({ tabId, text: "" }).catch(() => {});
}

// Runs inside the page. Must be self-contained. `code`: the login's current
// one-time code ("" for none), put in a one-time-code field when the page has one.
// codeOnly: the one-time-code field only, nothing else touched (a code the
// owner sent, docs/SPEC.md 6.30).
// submit: once filled, the form is sent as the user's Enter would send it
// (a person's Get or a code that came; never an agent's fill, which sends
// its own). Only when nothing is left for the user: no empty box in the
// form (a CAPTCHA, a code Vulti does not have), no CAPTCHA widget still
// waiting to be solved, one password box at most.
// keepUser: a username box that already holds something is left as it is.
// agent: an agent's armed sign-in fill, which is for a sign-in form only: a
// sign-up form (on the site's front page, say) gets nothing.
function fillInPage(host, username, password, code, codeOnly = false, submit = false, keepUser = false, agent = false) {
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
  // Not one faded out, or under something hidden (where the browser can tell).
  const shown = (el) => getComputedStyle(el).opacity !== "0" && (!el.checkVisibility || el.checkVisibility({ opacityProperty: true, visibilityProperty: true }));
  const usable = (el) => visible(el) && shown(el) && !el.disabled && !el.readOnly;
  // Fields in the page and in its open shadow roots (web components).
  const deep = (root, sel) => {
    const out = [...root.querySelectorAll(sel)];
    for (const el of root.querySelectorAll("*")) if (el.shadowRoot) out.push(...deep(el.shadowRoot, sel));
    return out;
  };
  const textish = 'input[type="text"], input[type="email"], input[type="tel"], input[type="number"], input:not([type])';
  // The one-time-code field: marked as one, or named like one and short or numeric.
  // Or a row of one-character boxes, one per digit.
  const label = (el) => `${el.name} ${el.id} ${el.placeholder} ${el.getAttribute("aria-label") || ""}`;
  // A one-time-code box drawn as a password box (dots for the digits) is a
  // code box, not a second password.
  const pwCode = (p) => /one-time-code/.test(p.autocomplete) || /otp|totp|2fa|mfa|one.?time/i.test(label(p));
  const allPasswords = deep(document, 'input[type="password"]').filter(usable);
  const fields = [...deep(document, textish).filter(usable), ...allPasswords.filter(pwCode)];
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
  const passwords = allPasswords.filter((p) => !pwCode(p));
  // A box too short for this username, or for numbers only when it is not
  // one, is some other number's box (a card or customer number).
  const fits = (c) => !username || !((c.maxLength > 0 && c.maxLength < username.length) || (c.type === "number" && !/^\d+$/.test(username)));
  // `let`: a code-only fill clears both below.
  let pw = passwords.find((p) => p.autocomplete !== "new-password") || passwords[0];
  let user = null;
  if (pw) {
    // Its form, else the page or shadow root it is in.
    const scope = pw.form || pw.getRootNode();
    const candidates = deep(scope, textish).filter(usable).filter(notCode).filter(fits);
    user =
      candidates.find((c) => /username|email/.test(c.autocomplete)) ||
      candidates.filter((c) => c.compareDocumentPosition(pw) & Node.DOCUMENT_POSITION_FOLLOWING).pop() ||
      null;
  } else {
    // Username-first flows: no password box on this step yet.
    const candidates = deep(document, textish).filter(usable).filter(notCode).filter(fits);
    const hint = (c) => `${c.name} ${c.id} ${c.placeholder} ${c.getAttribute("aria-label") || ""}`;
    user =
      candidates.find((c) => /username|email|tel/.test(c.autocomplete)) ||
      candidates.find((c) => c.type === "email" || c.type === "tel") ||
      candidates.find((c) => /user|email|login|phone|mobile|tel/i.test(hint(c))) ||
      null;
  }
  if (codeOnly) { user = null; pw = null; }
  // A form that makes an account, not one that signs in: two password
  // boxes, a form or its button named for signing up, or boxes for a name.
  // A "Sign up" button beside the one that goes on (Continue, Next, Sign
  // in) is only the way over to the other form.
  // (Not autocomplete=new-password alone: some sign-in forms carry it.)
  const signUp = (box) => {
    let area = box.form;
    if (!area) {
      const buttons = (el) => deep(el, 'button, input[type="submit"], [role="button"]').filter(visible).length;
      area = box.parentElement;
      for (let up = 0; area && up < 6 && !buttons(area); up++) area = area.parentElement;
    }
    if (!area) return false;
    if (deep(area, 'input[type="password"]').filter(usable).filter((p) => !pwCode(p)).length >= 2) return true;
    const makes = /sign.?up|register|registration|create.{0,12}account|new.?account|join (now|us|free|today)|get started|free trial/i;
    const signs = /sign.?in|log.?in|log.?on/i;
    const goes = /sign.?in|log.?in|log.?on|continue|next/i;
    const withOther = /google|apple|facebook|microsoft|github|sso|passkey/i;
    const f = box.form;
    const attrs = f ? `${f.id} ${f.getAttribute("name") || ""} ${f.getAttribute("class") || ""} ${f.getAttribute("action") || ""}` : "";
    if (makes.test(attrs) && !signs.test(attrs)) return true;
    const said = deep(area, 'button, input[type="submit"], input[type="button"], [role="button"]').filter(visible)
      .map((el) => `${el.textContent || ""} ${el.value || ""} ${el.getAttribute("aria-label") || ""}`).filter((t) => !withOther.test(t));
    if (said.some((t) => makes.test(t)) && !said.some((t) => goes.test(t))) return true;
    // (An example address in a placeholder, "name@company.com", is not a box for a company.)
    return deep(area, textish).filter(usable).some((el) => /first.?name|last.?name|full.?name|given.?name|surname|company|confirm.?e?.?mail/i.test(label(el).replace(/\S+@\S+/g, " ")));
  };
  if (agent && !codeOnly && (pw || user) && signUp(pw || user)) return { signUp: true };
  // For an agent's report of why nothing went in: a box was there (and
  // would not keep the value), or none was, perhaps in a frame of another host.
  const found = !!(pw || user || codeField || codeBoxes.length);
  const frames = deep(document, "iframe").filter(visible)
    .map((f) => { try { return new URL(f.src, location.href).hostname; } catch { return ""; } }).filter((h) => h && h !== location.hostname);
  // A box left as it is that already holds this username counts as filled.
  let kept = false;
  if (keepUser && user && user.value) {
    kept = !!username && user.value.trim().toLowerCase() === username.trim().toLowerCase();
    user = null;
  }
  if (user && username) set(user, username);
  if (pw) set(pw, password);
  if (codeField) set(codeField, code);
  codeBoxes.forEach((el, i) => set(el, code[i]));
  // The last box filled is where Enter would be pressed.
  const last = codeBoxes.at(-1) || codeField || pw || (user && username ? user : null);
  let submitted = false;
  if (submit && last) {
    const form = last.form;
    const boxes = 'input[type="password"], ' + textish;
    // Left for the user: an empty box in the form; with no form, an empty
    // password or code box anywhere (a search box elsewhere does not count).
    const open = form
      ? deep(form, boxes).filter(usable).some((el) => !el.value)
      : deep(document, boxes).filter(usable).some((el) => !el.value && (el.type === "password" || looksLikeCode(el) || /captcha/i.test(label(el))));
    // A CAPTCHA widget on the page (a tick box, a puzzle) that has no answer
    // yet. Not one that shows nothing until the form is sent (a badge).
    const captchaWaiting = () => {
      const widgets = deep(document, '.g-recaptcha, .h-captcha, .cf-turnstile, .frc-captcha, [data-sitekey], iframe[src*="captcha"], iframe[src*="challenges.cloudflare.com"], iframe[src*="arkoselabs"], iframe[title*="captcha" i]')
        .filter(visible).filter((el) => !el.closest(".grecaptcha-badge") && el.dataset.size !== "invisible");
      if (!widgets.length) return false;
      const answers = deep(document, '[name="g-recaptcha-response"], [name="h-captcha-response"], [name="cf-turnstile-response"], [name="frc-captcha-solution"]');
      // Solved: the widget has put its answer in the form (".…": one still working).
      return !answers.some((a) => a.value && !a.value.startsWith("."));
    };
    // Two password boxes, or one for a new password: a sign-up, change or
    // reset form, which the user checks.
    const fresh = pw && (pw.autocomplete === "new-password" || /new|confirm|create|choose/i.test(`${pw.name} ${pw.id} ${pw.placeholder}`));
    // A password box the form has not shown yet (username first, on one
    // page): only a button named like Next is pressed, the form is not sent.
    const later = !pw && form && deep(form, 'input[type="password"]').some((el) => !usable(el));
    if (!open && passwords.length <= 1 && !fresh) {
      submitted = true;
      const words = (el) => `${el.textContent || ""} ${el.value || ""} ${el.getAttribute("aria-label") || ""}`.trim();
      const other = /forgot|reset|cancel|back|sign.?up|register|create|show|hide|help|passkey|google|apple|facebook|microsoft|github|sso|another|different/i;
      const sends = /sign.?in|log.?in|next|continue|verify|confirm|submit|enter|send|go\b/i;
      // The control that sends it: the form's submit button; with no form,
      // or a form whose button stands outside it, the one button beside
      // the boxes (or the one named like a send).
      const pick = (root) => {
        const found = deep(root, 'button, input[type="submit"], input[type="button"], [role="button"], a').filter(visible)
          .filter((el) => !other.test(words(el)) && (el.tagName !== "A" || sends.test(words(el))));
        if (found.length === 1) return found;
        const named = found.filter((el) => sends.test(words(el)));
        return named.length === 1 ? named : found;
      };
      const control = () => {
        if (form) {
          const own = deep(form, 'button[type="submit"], input[type="submit"], button:not([type])').filter(visible)[0];
          if (own) return own;
          const found = pick(form);
          if (found.length) return found.length === 1 ? found[0] : null;
        }
        let at = (form || last).parentElement || (form || last).getRootNode().host || null;
        for (let up = 0; at && up < (form ? 3 : 8); up++) {
          const found = pick(at);
          if (found.length) return found.length === 1 ? found[0] : null;
          // Not past a dialog: what is behind it is not this sign-in's.
          if (at.matches?.('dialog, [role="dialog"], [aria-modal="true"]')) break;
          at = at.parentElement || at.getRootNode().host || null;
        }
        return null;
      };
      // After the page has taken the input events (a button it enables then).
      let tries = 0, waits = 0;
      const press = () => {
        if (!last.isConnected) return;
        // One that solves itself gets a few seconds; otherwise the user solves it and sends.
        if (captchaWaiting()) { if (++waits < 8) setTimeout(press, 500); return; }
        const c = control();
        if (c) {
          if (c.disabled || c.getAttribute("aria-disabled") === "true") { if (++tries < 5) setTimeout(press, 250); return; }
          c.click();
        } else if (later) {
          // Nothing to press: the user goes on.
        } else if (form) {
          form.requestSubmit ? form.requestSubmit() : form.submit();
        } else {
          for (const type of ["keydown", "keypress", "keyup"]) {
            last.dispatchEvent(new KeyboardEvent(type, { key: "Enter", code: "Enter", keyCode: 13, which: 13, bubbles: true, cancelable: true, composed: true }));
          }
        }
      };
      setTimeout(press, 150);
    }
  }
  // What is reported filled is what holds the value now: a box that would
  // not take it is not counted.
  const holds = (el, v) => el.value === v || el.value.trim().toLowerCase() === v.trim().toLowerCase();
  return {
    filledUser: kept || !!(user && username && holds(user, username)), filledPassword: !!(pw && pw.value === password),
    filledCode: !!((codeField && codeField.value) || codeBoxes.some((el) => el.value)), submitted, found, frames,
  };
}

// `hosts`: the tab's host and the hosts of its frames on the same site (a
// shop's card form in a frame on its payments host).
// Runs inside the page (each frame of the tab's own site). Must be
// self-contained. A payment-card form (SPEC.md 6.24): its fields told apart
// by autocomplete (cc-number, cc-exp, cc-exp-month, cc-exp-year, cc-csc,
// cc-name), else by an unmistakable name or id (android CardFill.kt's
// rules), else by its label or the text drawn around it. `card` null: only
// says whether the frame has a card number field. (content.js isCvv knows a
// CVV by the same signs: change both.)
// Otherwise fills them: number, expiry (whole, or month and year, text or a
// list), CVV and cardholder. Never submits.
// `providers`: the hosts among them that are a payment provider's: there a
// frame may hold one box only (the number in one frame, the expiry in the
// next), so each is filled for what it has.
function cardInPage(hosts, card, providers = []) {
  if (!hosts.includes(location.hostname) || location.protocol !== "https:") return { moved: true };
  const provider = providers.includes(location.hostname);
  // A provider's frame too small to be read is not typed into.
  if (provider && (window.innerWidth < 40 || window.innerHeight < 12)) return { moved: true };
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
    if (/(^|[^a-z])(cvv|cvc|cvn|csc|cvv2|cid)([^a-z]|$)|card.?(security|verification)|card.?code|security.?code/.test(nm)) return "cvv";
    // "expiryDateMonth", "exp_month", "expirationMM".
    if (/(exp|expiry|expiration)[^a-z]?(date)?[^a-z]?(month|mm)|cc.?month|card.?month/.test(nm)) return "month";
    if (/(exp|expiry|expiration)[^a-z]?(date)?[^a-z]?(year|yy)|cc.?year|card.?year/.test(nm)) return "year";
    if (/cc.?exp|card.?exp|expiry.?date|expiration.?date|exp.?date/.test(nm)) return "expiry";
    if (/card.?holder|name.?on.?card|cc.?name|holder.?name/.test(nm)) return "holder";
    // Named by nothing in its name or id: by its label ("Card Verification Number (CVN)").
    const said = `${[...(el.labels || [])].map((l) => l.textContent).join(" ")} ${el.getAttribute("aria-label") || ""} ${el.placeholder || ""} ${el.title || ""}`.toLowerCase();
    if (/\b(cvv|cvc|cvn|csc|cvv2)\b|security code|verification (number|code|value)/.test(said)) return "cvv";
    if (el.tagName !== "SELECT" && /(credit |debit )?card (number|no\b)/.test(said)) return "number";
    if (/card ?holder|name on (the )?card/.test(said)) return "holder";
    if (el.tagName !== "SELECT" && (/expir/.test(said) || /\bmm\s*[\/\- ]\s*yy(yy)?\b/.test(said))) return "expiry";
    return null;
  };
  // Fields in the page and in its open shadow roots (web components).
  const deep = (root, sel) => {
    const out = [...root.querySelectorAll(sel)];
    for (const el of root.querySelectorAll("*")) if (el.shadowRoot) out.push(...deep(el.shadowRoot, sel));
    return out;
  };
  const fields = deep(document, "input, select")
    .filter((el) => visible(el) && !el.disabled && !el.readOnly && el.type !== "hidden")
    .map((el) => ({ el, kind: kindOf(el) }))
    // Many payment pages dot the CVV out: the only password box that is a card's.
    .filter((f) => f.kind && (f.el.type !== "password" || f.kind === "cvv"));
  const has = fields.some((f) => f.kind === "number");
  // A CVV or cardholder box named by nothing of its own: by the text drawn
  // around it, up to the element that holds another box too. Only in the
  // card number's form.
  if (has) {
    const form = fields.find((f) => f.kind === "number").el.form;
    const boxes = deep(form || document, "input, select, textarea").filter((el) => el.type !== "hidden");
    const near = (el) => {
      let at = el;
      while (at.parentElement && at !== form && !boxes.some((b) => b !== el && at.parentElement.contains(b))) at = at.parentElement;
      const said = at === el ? "" : at.textContent.trim().replace(/\s+/g, " ").toLowerCase();
      return said.length <= 80 ? said : ""; // a box's name, not a sentence that mentions a CVV
    };
    for (const el of boxes) {
      if (!/^(text|tel|number|password)$/.test(el.type) || !visible(el) || el.disabled || el.readOnly || fields.some((f) => f.el === el)) continue;
      const said = near(el);
      const kind = /\b(cvv|cvc|cvn|csc|cvv2)\b|security code/.test(said) ? "cvv" : /card ?holder|name on (the )?card/.test(said) ? "holder" : null;
      if (kind && !fields.some((f) => f.kind === kind) && (el.type !== "password" || kind === "cvv")) fields.push({ el, kind });
    }
  }
  // Expiry as two lists that say nothing of themselves ("Expiry Date" over
  // both): in the card number's form, the list of the twelve months and
  // the list of years.
  if (has && !fields.some((f) => f.kind === "month" || f.kind === "year" || f.kind === "expiry")) {
    const number = fields.find((f) => f.kind === "number").el;
    const lists = deep(number.form || document, "select").filter((el) => visible(el) && !el.disabled && !kindOf(el));
    const values = (el) => [...el.options].map((o) => (o.value || o.text).trim()).filter(Boolean);
    const month = lists.find((el) => { const v = values(el); return v.length === 12 && v.every((x, i) => +x === i + 1); });
    const year = lists.find((el) => { const v = values(el); return el !== month && v.length >= 3 && v.every((x) => /^(\d{2}|20\d{2})$/.test(x)) && v.every((x, i) => i === 0 || +x === +v[i - 1] + 1); });
    if (month && year) fields.push({ el: month, kind: "month" }, { el: year, kind: "year" });
  }
  if (!card) return { cardForm: has, host: location.hostname };
  if (!has && !(provider && fields.length)) return { filled: [] };
  // As a person's typing is seen: the box is entered, changed and left. Pages
  // move a label off the box, and check it, on focus and blur.
  const tell = (el, type, bubbles) => el.dispatchEvent(new FocusEvent(type, { bubbles, composed: true }));
  const set = (el, value) => {
    if (el.tagName === "SELECT") {
      const opt = [...el.options].find((o) => value.match(o));
      if (!opt) return false;
      el.value = opt.value;
    } else {
      tell(el, "focus", false); tell(el, "focusin", true);
      const setter = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(el), "value")?.set;
      setter ? setter.call(el, value.text) : (el.value = value.text);
      el.dispatchEvent(new Event("input", { bubbles: true }));
    }
    el.dispatchEvent(new Event("change", { bubbles: true }));
    if (el.tagName !== "SELECT") { tell(el, "blur", false); tell(el, "focusout", true); }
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
function fillChangeInPage(host, current, next, username = "", was = "") {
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
  // Not one faded out, or under something hidden (where the browser can tell).
  const shown = (el) => getComputedStyle(el).opacity !== "0" && (!el.checkVisibility || el.checkVisibility({ opacityProperty: true, visibilityProperty: true }));
  const usable = (el) => visible(el) && shown(el) && !el.disabled && !el.readOnly;
  const label = (el) =>
    `${el.name} ${el.id} ${el.placeholder} ${el.getAttribute("aria-label") || ""} ${[...(el.labels || [])].map((l) => l.textContent).join(" ")}`;
  // Fields in the page and in its open shadow roots (web components).
  const deep = (root, sel) => {
    const out = [...root.querySelectorAll(sel)];
    for (const el of root.querySelectorAll("*")) if (el.shadowRoot) out.push(...deep(el.shadowRoot, sel));
    return out;
  };
  // A box is told by whole words of its name, id and labels ("txtOldPassword",
  // "new_password", "oldpass"), not by letters inside another word: the
  // "old" in "ContentPlaceHolder1" names nothing.
  // What the page writes beside a box: the element just before it, and
  // the text of the nearest block that holds no other password box
  // ("Current password" over a box with no name, id or label).
  const near = (el) => {
    let t = "";
    const prev = el.previousElementSibling;
    if (prev && prev.tagName !== "INPUT" && !prev.querySelector("input")) t = prev.textContent || "";
    let at = el.parentElement;
    for (let up = 0; at && up < 3; up++, at = at.parentElement) {
      if (at.querySelectorAll('input[type="password"]').length !== 1) break;
      const said = (at.textContent || "").trim();
      if (said.length > 120) break;
      if (said) t = `${t} ${said}`;
    }
    return t;
  };
  const words = (el) => `${label(el)} ${near(el)}`.replace(/([a-z0-9])([A-Z])/g, "$1 $2").toLowerCase().split(/[^a-z]+/).filter(Boolean);
  const says = (el, keys) => {
    const re = new RegExp(`^(?:pass(?:word)?|pwd|pw)?(?:${keys})(?:pass(?:word)?|pwd|pw)?$`);
    return words(el).some((w) => re.test(w));
  };
  // Not a one-time-code box drawn as a password box.
  let pws = deep(document, 'input[type="password"]').filter(usable).filter((p) => !/one-time-code/.test(p.autocomplete));
  // Not the box that confirms deleting or closing the account, on the same page.
  const others = pws.filter((p) => !says(p, "delete|deletion|remove|deactivate|close|terminate|destroy"));
  if (others.length) pws = others;
  let cur = pws.filter((p) => p.autocomplete === "current-password" || says(p, "current|cur|old|existing|present"));
  // "Confirm password", "Re-enter password", "Password again".
  const confirms = (p) => says(p, "confirm|confirmation|reconfirm|repeat|again|retype|reenter|verify") || /re[-_ ]?(enter|type)/i.test(label(p));
  let neu = pws.filter((p) => !cur.includes(p) && (p.autocomplete === "new-password" || says(p, "new") || confirms(p)));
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
    // The boxes after the current one are new and confirm, whatever else the page has.
    const after = cur.length ? pws.slice(pws.indexOf(cur[0]) + 1).filter((p) => !cur.includes(p)).slice(0, 2) : [];
    // Only the confirm box is named ("Password", "Confirm password"): the
    // unnamed box just before it is the new one, wherever the current
    // password is asked (above them, below them, or after another box).
    const at = neu.length === 1 && confirms(neu[0]) ? pws.indexOf(neu[0]) : -1;
    // Only the new box is named ("New password", then a box that says nothing): the next one confirms it.
    const next = neu.length === 1 && at < 0 ? pws[pws.indexOf(neu[0]) + 1] : null;
    if (at > 0 && rest.includes(pws[at - 1])) {
      neu = [pws[at - 1], neu[0]];
      // No box says "current": an unnamed one before the pair is it.
      if (cur.length === 0) cur = rest.filter((p) => pws.indexOf(p) < at - 1).slice(0, 1);
    } else if (at >= 0 && cur.length && rest.length === 1) {
      // Current and confirm are named and one box is not ("password"): the new one, wherever it stands.
      neu = [rest[0], neu[0]];
    } else if (next && cur.length && rest.includes(next)) neu = [neu[0], next];
    else if (cur.length === 0 && pws.indexOf(rest[0]) < pws.indexOf(neu[0])) cur = [rest[0]];
    else if (neu.length === 0) neu = after.length ? after : rest.slice(0, 2);
  }
  cur = cur.slice(0, 1);
  neu = neu.slice(0, 2);
  cur.forEach((el) => set(el, current));
  neu.forEach((el) => set(el, next));
  // Reported: the boxes that hold the value now.
  cur = cur.filter((el) => el.value === current);
  neu = neu.filter((el) => el.value === next);
  // A new login (a sign-up form): the username typed in Vulti goes into the
  // form's username box, when it is empty and plainly that box: marked
  // autocomplete=username or named like one; an email address also into a
  // box for the email. Never a box for a name, an address or a phone.
  // `was`: an Edit changed the login's username: the box that holds the old
  // one takes the new.
  let user = null;
  // An Edit: wherever the old username stands on the page; else the box
  // for it in the password's form, whatever that holds (the user changed
  // it in Vulti and saved), however the password box itself was told.
  const anchor = neu[0] || (was ? cur[0] || pws[0] : null);
  if (username && (was ? true : !current && neu.length)) {
    const scope = anchor ? anchor.form || anchor.getRootNode() : document;
    const text = 'input[type="text"], input[type="email"], input:not([type])';
    const same = (el) => !!was && el.value.trim().toLowerCase() === was.trim().toLowerCase();
    const boxes = !anchor ? [] : deep(scope, text).filter(usable).filter((el) => !el.value || same(el) || !!was);
    const email = username.includes("@");
    const forEmail = (el) => el.type === "email" || el.autocomplete === "email" || /e-?mail/i.test(label(el));
    user =
      (was ? deep(document, text).filter(usable).find(same) : null) ||
      boxes.find((el) => el.autocomplete === "username" && (email || el.type !== "email")) ||
      boxes.find((el) => /user.?name|user.?id|login|handle|nick/i.test(`${el.name} ${el.id}`) && !forEmail(el)) ||
      (email ? boxes.find(forEmail) : boxes.find((el) => /user.?name|login name|handle/i.test(label(el)) && !forEmail(el))) ||
      null;
    if (user) set(user, username);
  }
  const frames = deep(document, "iframe").filter(visible)
    .map((f) => { try { return new URL(f.src, location.href).hostname; } catch { return ""; } }).filter((h) => h && h !== location.hostname);
  return { current: cur.length > 0, newFields: neu.length, user: !!user, found: pws.length > 0, frames };
}

// Tabs an agent fill went into: their next "submitted" is the agent's
// change, which Vulti already holds, so no save is offered for it.
const agentTabs = new Map(); // tabId -> time of the fill
let agentQuietUntil = 0; // the app is not running: do not start a helper per page
// The page (tab and document) whose username-first step an agent's fill
// already filled: later steps on that same page leave the username box as
// it is, so a page that draws itself again is not typed over each time.
const agentUsers = new Map(); // tabId -> the document

// Runs inside the page (each frame). Must be self-contained. What an agent
// needs to know after it sends a filled form: counts and marks only, no
// text. Password boxes on show, error marks in their form (aria-invalid,
// or a class or id named error, invalid or danger, shown and not empty),
// and whether a one-time code is asked for.
function agentProbe() {
  const visible = (el) => {
    const r = el.getBoundingClientRect();
    const s = getComputedStyle(el);
    return r.width > 0 && r.height > 0 && s.visibility !== "hidden" && s.display !== "none" && s.opacity !== "0";
  };
  const deep = (root, sel) => {
    const out = [...root.querySelectorAll(sel)];
    for (const el of root.querySelectorAll("*")) if (el.shadowRoot) out.push(...deep(el.shadowRoot, sel));
    return out;
  };
  const named = (el) => `${el.name} ${el.id} ${el.placeholder} ${el.autocomplete}`;
  const isCode = (el) => /one-time-code|otp|totp|2fa|mfa|one.?time|verif/i.test(named(el));
  const boxes = deep(document, "input").filter((el) => visible(el) && !el.disabled);
  const passwords = boxes.filter((el) => el.type === "password" && !isCode(el));
  let error = 0;
  if (passwords.length) {
    let area = passwords[0].form;
    if (!area) { area = passwords[0].parentElement; for (let up = 0; area?.parentElement && up < 3; up++) area = area.parentElement; }
    // The form, and the block it sits in (a message drawn just above or below it).
    const scope = area?.parentElement || area || document;
    error = deep(scope, '[aria-invalid="true"], [class*="error" i], [class*="invalid" i], [class*="danger" i], [id*="error" i]')
      .filter((el) => visible(el) && !/success/i.test(el.getAttribute("class") || ""))
      .filter((el) => el.matches("input, textarea, select") || (el.textContent || "").trim().length > 0).length;
  }
  // What the page announces, wherever it is drawn (a banner at the top):
  // how much it says, to tell a new message from one that was there before.
  const alerts = deep(document, '[role="alert"], [aria-live="assertive"]').filter(visible)
    .reduce((n, el) => n + (el.textContent || "").trim().length, 0);
  // Errors marked anywhere on the page, for when the form that held them is
  // gone: how much they say. "danger" also names delete buttons, so it counts
  // on a message only.
  const marks = deep(document, '[class*="error" i], [class*="invalid" i], [id*="error" i], [class*="danger" i]')
    .filter((el) => visible(el) && !el.closest("button, a") && !/success/i.test(el.getAttribute("class") || ""))
    .filter((el) => /error|invalid/i.test(`${el.getAttribute("class")} ${el.id}`) || el.matches('[role="alert"], [class*="alert" i], [class*="message" i], [class*="notice" i], [class*="toast" i], [class*="flash" i], [class*="banner" i]'))
    .reduce((n, el) => n + (el.textContent || "").trim().length, 0);
  return { doc: performance.timeOrigin, password: passwords.length, error, alerts, marks, code: boxes.some((el) => el.type !== "password" ? isCode(el) && el.type !== "hidden" : isCode(el)) };
}

// After an agent's fill put a password in: watch the page until the form
// is sent and say what it did then (docs/SPEC.md 6.22): left the form, or
// shows it with an error marked, or asks for a code. Sent as the same
// report again with `after_submit`. Nothing is said if nothing changes, or
// if the form went and the page announces something not marked as an error:
// that may be a refusal, and the agent has to read it.
const agentWatch = new Map(); // tabId -> the watch now running
async function watchAfter(tabId, rotation, filled, frameId) {
  const token = {};
  agentWatch.set(tabId, token);
  const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
  const target = frameId === null ? { tabId, allFrames: true } : { tabId, frameIds: [frameId] };
  const look = async () => {
    const rs = await chrome.scripting.executeScript({ target, func: agentProbe }).catch(() => null);
    const all = (rs || []).filter((r) => r?.result);
    const top = frameId === null ? all.find((r) => r.frameId === 0) : all[0];
    if (!top) return null;
    return { doc: top.result.doc, password: all.reduce((n, r) => n + r.result.password, 0), error: all.reduce((n, r) => n + r.result.error, 0), alerts: all.reduce((n, r) => n + (r.result.alerts || 0), 0), marks: top.result.marks || 0, code: all.some((r) => r.result.code) };
  };
  // The page around the frame that was filled, without that frame.
  const around = async () => {
    const rs = await chrome.scripting.executeScript({ target: { tabId, allFrames: true }, func: agentProbe }).catch(() => null);
    const all = (rs || []).filter((r) => r?.result && r.frameId !== frameId);
    const top = all.find((r) => r.frameId === 0);
    return top ? { ...top.result, password: all.reduce((n, r) => n + r.result.password, 0), code: all.some((r) => r.result.code) } : null;
  };
  const say = (left_form, error_shown, asks_code) => {
    if (agentWatch.get(tabId) === token) agentWatch.delete(tabId);
    return native({ type: "agent-filled", rotation, filled: { ...filled, after_submit: { left_form, error_shown, asks_code } } }).catch(() => {});
  };
  const drop = () => { if (agentWatch.get(tabId) === token) agentWatch.delete(tabId); };
  const loaded = async () => {
    for (let w = 0; w < 12; w++) {
      const t = await chrome.tabs.get(tabId).catch(() => null);
      if (!t || t.status === "complete") break;
      await sleep(300);
    }
    await sleep(700);
  };
  // The form is no longer on show in `p`, which was `was` when it was filled
  // (null: another page). A refusal can look like this too: the page closes
  // the form and says so elsewhere.
  const went = (p, was) => {
    if (p.marks > (was?.marks || 0)) return say(true, true, p.code);
    if (p.alerts > 0 && p.alerts !== was?.alerts) return drop();
    return say(true, false, p.code);
  };
  // Another page than the one filled: once it has loaded. The form again is
  // a refusal, with or without a mark. `alerts`: what was announced before.
  const other = async (p, alerts) => {
    await loaded();
    if (agentWatch.get(tabId) !== token) return; // a later fill in this tab watches now
    const q = (await look()) || p;
    return q.password ? say(false, q.error > 0 || (q.alerts > 0 && q.alerts !== alerts), false) : went(q, null);
  };
  // The frame that was filled is gone: what the page around it shows now.
  const frameGone = async () => {
    await loaded();
    if (agentWatch.get(tabId) !== token) return;
    const p = await around();
    if (!p) return drop();
    const was = outside?.doc === p.doc ? outside : null;
    // A password box that was not there: the form, in a new frame.
    if (p.password > (was?.password || 0)) return say(false, p.marks > (was?.marks || 0) || (p.alerts > 0 && p.alerts !== was?.alerts), false);
    return went(p, was);
  };
  const [filledPage, outside] = await Promise.all([look(), frameId === null ? null : around()]);
  // After the page has taken the fill (its own checks of the new values).
  await sleep(500);
  // No answer while the tab is between two pages: a form sent at once.
  let base = await look();
  for (let i = 0; !base && i < 10; i++) {
    await sleep(300);
    if (agentWatch.get(tabId) !== token) return;
    base = await look();
  }
  if (!base) return filledPage && frameId !== null ? frameGone() : drop();
  if (filledPage && base.doc !== filledPage.doc) return other(base, filledPage.alerts);
  // A form gone by now was sent, and the page may show its answer already: what is new is new since the fill.
  const before = filledPage?.password && !base.password ? filledPage : base;
  let gone = 0, missed = 0;
  for (let i = 0; i < 80; i++) {
    await sleep(700);
    if (agentWatch.get(tabId) !== token) return; // a later fill in this tab watches now
    const p = await look();
    if (!p) {
      if (frameId !== null && ++missed >= 4) return frameGone();
      continue;
    }
    missed = 0;
    if (p.doc !== base.doc) return other(p, base.alerts);
    if (p.password === 0) {
      if (++gone < 2) continue;
      // In a frame, the page around it may say it instead.
      const out = frameId === null ? null : await around();
      if (out && outside?.doc === out.doc && (out.marks > outside.marks || (out.alerts > 0 && out.alerts !== outside.alerts))) return went(out, outside);
      return went(p, before);
    }
    gone = 0;
    if (p.error > base.error || (p.alerts > 0 && p.alerts !== base.alerts)) return say(false, true, false);
  }
  drop();
}

// `doc`: the document that asked (the page as loaded; a frame's own).
// `frameId`: the one frame to fill, when it is on another host of the tab's
// owner (fillsTogether): `url` is then the frame's, and the tab must still be there.
async function agentCheck(tab, url, doc = "", frameId = null) {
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
  // Why nothing went in, for the report: the tab left the site; the form
  // makes an account; no box to type in (perhaps in a frame of another
  // host); or a box that would not keep the value.
  let reason = "page_moved";
  const why = (x) => (x.moved ? "page_moved" : x.signUp ? "sign_up_form" : x.found ? "box_refused"
    : (x.frames || []).some((h) => !fillsTogether(h, host)) ? "other_site_frame" : "no_fields");
  const one = frameId !== null;
  const inFrame = (func, args) => chrome.scripting.executeScript({ target: { tabId: tab.id, frameIds: [frameId] }, func, args }).then(([r]) => r?.result || {}).catch(() => ({}));
  if (one ? fillsTogether(hostOf(now.url), host) : hostOf(now.url) === host) {
    if (f.form === "login") {
      // The top frame, else the site's own frames (fillFrames); never sent.
      const again = !!doc && agentUsers.get(tab.id) === doc;
      const args = [host, f.username || "", f.current || "", f.code || "", false, false, again, true];
      const x = (one ? await inFrame(fillInPage, args) : await fillFrames(tab, args)) || {};
      reason = why(x);
      if (!x.moved && !x.signUp) filled = { ...filled, username: !!x.filledUser, current_password: !!x.filledPassword, code: !!x.filledCode };
      if (x.filledUser && !x.filledPassword && doc) agentUsers.set(tab.id, doc);
    } else {
      const run = (target) => chrome.scripting.executeScript({ target, func: fillChangeInPage, args: [host, f.current || "", f.new || ""] });
      let x = one ? await inFrame(fillChangeInPage, [host, f.current || "", f.new || ""]) : (await run({ tabId: tab.id, frameIds: [0] }))[0]?.result || {};
      if (!one && !x.moved && !x.current && !x.newFields) {
        // A change form in a frame of the site's own: each frame checks its host itself.
        const inFrames = (await run({ tabId: tab.id, allFrames: true }).catch(() => [])).map((y) => y?.result).filter((y) => y && !y.moved);
        x = inFrames.find((y) => y.newFields) || inFrames.find((y) => y.current) || x;
      }
      reason = why(x);
      if (!x.moved) filled = { ...filled, current_password: !!x.current, new_password_fields: x.newFields || 0 };
    }
    agentTabs.set(tab.id, Date.now());
  }
  if (!filled.username && !filled.current_password && !filled.new_password_fields && !filled.code) filled.reason = reason;
  await native({ type: "agent-filled", rotation: f.rotation, filled });
  // A password is in: once the agent sends the form, what the page did.
  if (filled.current_password || filled.new_password_fields) watchAfter(tab.id, f.rotation, filled, one ? frameId : null).catch(() => {});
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

// What a sign-in's next step shows (in the page): one password box to
// type in, or a box for a one-time code.
function stepProbe() {
  const visible = (el) => {
    const r = el.getBoundingClientRect();
    const s = getComputedStyle(el);
    return r.width > 0 && r.height > 0 && s.visibility !== "hidden" && s.display !== "none" && s.opacity !== "0";
  };
  const deep = (root, sel) => {
    const out = [...root.querySelectorAll(sel)];
    for (const el of root.querySelectorAll("*")) if (el.shadowRoot) out.push(...deep(el.shadowRoot, sel));
    return out;
  };
  const named = (el) => `${el.name} ${el.id} ${el.placeholder} ${el.autocomplete} ${el.getAttribute("aria-label") || ""}`;
  const isCode = (el) => /one-time-code|otp|totp|2fa|mfa|one.?time|verif/i.test(named(el));
  const boxes = deep(document, "input").filter((el) => visible(el) && !el.disabled && !el.readOnly);
  const passwords = boxes.filter((el) => el.type === "password" && !isCode(el) && el.autocomplete !== "new-password");
  return { password: passwords.length === 1, code: boxes.some((el) => isCode(el) && !["hidden", "checkbox", "radio", "submit", "button"].includes(el.type)) };
}

// A sign-in in steps (username, then a password page, then a code page):
// the Get that filled the first step goes on with the rest as each shows,
// on the same site, for half a minute. One fill per step: a password the
// site refused is not typed again.
const stepWatch = new Map(); // tabId -> the watch now running
async function continueSteps(tab, host, credential, first) {
  let needPw = !first?.filledPassword && !!credential.password;
  let needCode = !!credential.totp && !first?.filledCode;
  if (!needPw && !needCode) return stepWatch.delete(tab.id);
  const token = {};
  stepWatch.set(tab.id, token);
  const at = Date.now();
  // The code now: the one that came, or the one after it once that has run out.
  const code = () => {
    const t = credential.totp;
    if (!t) return "";
    const left = t.remaining - (Date.now() - at) / 1000, period = t.period > 0 ? t.period : 30;
    return left > 2 ? t.code : typeof t.next === "string" && left > 2 - period ? t.next : "";
  };
  const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
  for (let i = 0; i < 75 && (needPw || needCode); i++) {
    await sleep(400);
    if (stepWatch.get(tab.id) !== token) return; // a later fill in this tab
    const t = await chrome.tabs.get(tab.id).catch(() => null);
    if (!t || hostOf(t.url) !== host) break;
    if (t.status !== "complete") continue;
    const rs = await chrome.scripting.executeScript({ target: { tabId: tab.id, allFrames: true }, func: stepProbe }).catch(() => null);
    const shows = (k) => (rs || []).some((r) => r?.result?.[k]);
    if (needPw && shows("password")) {
      const r = await fillFrames(tab, [host, credential.username, credential.password, code(), false, true, true]).catch(() => null);
      if (r?.filledPassword) {
        needPw = false;
        if (r.filledCode) needCode = false;
        await noteFilled(tab.id, host, credential.password);
        i = 0;
      }
    } else if (!needPw && needCode && shows("code") && code()) {
      const r = await fillFrames(tab, [host, "", "", code(), true, true]).catch(() => null);
      if (r?.filledCode) needCode = false;
    }
  }
  if (stepWatch.get(tab.id) === token) stepWatch.delete(tab.id);
}

async function fill(tab, host, credential) {
  // The tab may have navigated while the app was asking for approval.
  const now = await chrome.tabs.get(tab.id);
  if (hostOf(now.url) !== host) return { ok: false, error: shown("The page changed; nothing was filled") };
  const result = { result: await fillFrames(tab, [host, credential.username, credential.password, credential.totp?.code || "", false, true]) };
  if (result.result?.moved) return { ok: false, error: shown("The page changed; nothing was filled") };
  if (result.result?.filledPassword) await noteFilled(tab.id, host, credential.password);
  // The steps still to come (a password page, a code page): filled as they show.
  if (result.result?.filledUser || result.result?.filledPassword) continueSteps(tab, host, credential, result.result);
  else stepWatch.delete(tab.id);
  // The popup opens on this login's card while the tab stays on the site.
  await chrome.storage.session.set({ [lastKey(tab.id)]: {
    // The vault that served it: what is asked about this login later says so.
    ...marked({}, credential.mark),
    host, at: Date.now(), nothing: !(result.result?.filledUser || result.result?.filledPassword || result.result?.filledCode),
    username: credential.username, hasCode: !!credential.totp || credential.codeElsewhere === true || credential.ownerCode === true,
    ownerCode: credential.ownerCode === true,
    // The code waits on another device: the popup says so when opened again, and gets it here if the vault unlocks.
    elsewhere: !credential.totp && credential.codeElsewhere === true } });
  // A login got here is used, as a Copy from Get is: it moves up the site's
  // list (Recent) at the vault's next unlock. Not waited for, unless its
  // code needs two devices: then the app asks the vault's other devices to
  // send the code back and names the ask ("codeId"), and the code is
  // filled into this page when it comes (docs/SPEC.md 6.23).
  const elsewhere = !credential.totp && credential.codeElsewhere === true;
  const used = aboutRow(tab, { type: "used", host, username: credential.username }, credential.mark).catch(() => null);
  let codeAsked = false;
  if (elsewhere) {
    const reply = await used;
    if (reply?.ok && typeof reply.codeId === "string" && reply.codeId) {
      const ask = { id: reply.codeId, host, username: credential.username, at: Date.now(), filled: false, own: true };
      await chrome.storage.session.set({ [askKey(tab.id)]: ask });
      codeAsked = true;
      awaitOwnCode(tab, ask);
    }
  }
  // The popup shows the login too (username, password, code), whatever the page took.
  return {
    ok: true, filledUser: false, filledPassword: false, filledCode: false, ...result?.result,
    username: credential.username, password: credential.password, totp: credential.totp || null,
    ...marked({}, credential.mark),
    codeElsewhere: elsewhere,
    // Asked of the other devices: Send code there fills it here.
    codeAsked,
    // A login shared with this device whose code its owner keeps: the popup can ask for it (docs/SPEC.md 6.30).
    ownerCode: credential.ownerCode === true,
  };
}

// fillInPage into the tab's top frame; when that found nothing to fill,
// into its frames (a sign-in form in a frame of the same host). Each frame
// checks its own host against the login's: a frame from another host (an
// SSO widget, an ad) is never filled with this site's login.
async function fillFrames(tab, args) {
  const [top] = await chrome.scripting.executeScript({ target: { tabId: tab.id, frameIds: [0] }, func: fillInPage, args });
  const r = top?.result;
  if (!r || r.moved || r.filledUser || r.filledPassword || r.filledCode) return r;
  let runs = [];
  try {
    runs = await chrome.scripting.executeScript({ target: { tabId: tab.id, allFrames: true }, func: fillInPage, args });
  } catch {}
  let done = runs.map((x) => x?.result).filter((x) => x && !x.moved && (x.filledUser || x.filledPassword || x.filledCode));
  // Still nothing: a frame the page shows from another host of the same owner
  // (idmsa.apple.com in appstoreconnect.apple.com), filled as that host.
  // Not an agent's fill (it asks by the frame's own host).
  if (!done.length && !args[7]) {
    const host = args[0];
    const shown = (await inFrames(tab, shownFrames, [[host]])).flat();
    const near = [...new Set(shown.filter((h) => typeof h === "string" && h !== host && fillsTogether(h, host)))];
    for (const h of near.slice(0, 3)) {
      let more = [];
      try {
        more = await chrome.scripting.executeScript({ target: { tabId: tab.id, allFrames: true }, func: fillInPage, args: [h, ...args.slice(1)] });
      } catch {}
      done = more.map((x) => x?.result).filter((x) => x && !x.moved && (x.filledUser || x.filledPassword || x.filledCode));
      if (done.length) break;
    }
  }
  if (!done.length) return r;
  return {
    found: true, filledUser: done.some((x) => x.filledUser), filledPassword: done.some((x) => x.filledPassword),
    filledCode: done.some((x) => x.filledCode), submitted: done.some((x) => x.submitted), inFrame: true,
  };
}

// A member's ask for a login's code (docs/SPEC.md 6.30), kept per tab while it lasts.
const askKey = (tabId) => `ask:${tabId}`;
const ASK_TTL_MS = 3 * 60 * 1000;

// The owner's code, once given, into the page's one-time-code field (only that), once.
async function fillAskedCode(tab, ask, code) {
  const now = await chrome.tabs.get(tab.id);
  if (hostOf(now.url) !== ask.host) return false;
  const r = await fillFrames(tab, [ask.host, "", "", code, true, true]);
  return !r?.moved && r?.filledCode === true;
}

// This device's own ask for a code that needs two devices: the worker asks
// the app each second until Send code (or Deny) on another device, and
// fills the code into the page, popup open or not. Each ask keeps the
// worker awake; it gives up with the ask (OWN_ASK_MS).
const OWN_ASK_MS = 2 * 60 * 1000;
async function awaitOwnCode(tab, ask) {
  while (Date.now() - ask.at < OWN_ASK_MS) {
    await new Promise((r) => setTimeout(r, 1000));
    const now = (await chrome.storage.session.get(askKey(tab.id)))[askKey(tab.id)];
    // Another ask took the tab's place, or the tab closed.
    if (!now || now.id !== ask.id) return;
    const reply = await native({ type: "code-ask-status", id: ask.id }).catch(() => null);
    if (!reply?.ok) return;
    if (reply.state === "given") {
      const filled = await fillAskedCode(tab, ask, reply.code).catch(() => false);
      // Kept with the ask for as long as the code lasts: the popup shows it
      // whenever it is opened, whatever the app says of the ask by then.
      const until = Date.now() + (reply.remaining > 0 ? reply.remaining : 30) * 1000;
      await chrome.storage.session.set({ [askKey(tab.id)]: { ...ask, filled: true, filledCode: filled,
        given: { code: String(reply.code), until, ...(typeof reply.next === "string" && reply.next ? { next: reply.next } : {}) } } });
      return;
    }
    if (reply.state !== "asking") return;
  }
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
// `username`: a new login's, for the sign-up form's username box.
async function fillNew(tab, host, current, next, saved = true, username = "", was = "", out = {}) {
  const now = await chrome.tabs.get(tab.id);
  if (hostOf(now.url) !== host) return 0;
  const [r] = await chrome.scripting.executeScript({
    target: { tabId: tab.id, frameIds: [0] },
    func: fillChangeInPage,
    args: [host, current, next, username, was],
  });
  const n = r?.result?.moved ? 0 : r?.result?.newFields || 0;
  out.user = !r?.result?.moved && r?.result?.user === true;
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
    // From the content script: the page, or a frame of the tab's own host,
    // shows sign-in fields.
    if (msg.type === "agent-check" && sender.tab) {
      const doc = sender.documentId || `${sender.frameId}:${sender.url}`;
      const frame = hostOf(sender.url), top = tabHost(sender.tab);
      if (ownFrame(sender)) await agentCheck(sender.tab, sender.frameId === 0 ? sender.url : sender.tab.url || sender.url, doc);
      // A frame on another host of the tab's owner (idmsa.apple.com in
      // account.apple.com): asked for by its own host, which the app checks
      // against the login as it would a page's, and only that frame is filled.
      else if (fillsTogether(frame, top)) await agentCheck(sender.tab, sender.url, doc, sender.frameId);
      return;
    }
    // From the content script: an identifier-first sign-in's first step was
    // sent (a username, no password box yet). Kept for the password step,
    // whose page often shows the username only as text.
    if (msg.type === "identifier" && ownFrame(sender)) {
      const host = hostOf(sender.url);
      const username = String(msg.username || "").trim();
      if (host && username) await chrome.storage.session.set({ [identKey(sender.tab.id)]: { host, username, at: Date.now() } });
      return;
    }
    // From a frame's content script, answering the worker's roll call (tabFrames).
    if (msg.type === "frame-here") {
      if (sender.tab) frameRoll.get(sender.tab.id)?.push({ frameId: sender.frameId, host: hostOf(sender.url) });
      return;
    }
    // From the content script: a login form was submitted.
    if (msg.type === "submitted" && ownFrame(sender)) {
      const agentAt = agentTabs.get(sender.tab.id);
      if (agentAt && Date.now() - agentAt < PENDING_TTL_MS) return;
      const host = hostOf(sender.url);
      if (!host || typeof msg.password !== "string" || !msg.password) return;
      // Vulti filled this password here: it has it already.
      if (await wasFilled(sender.tab.id, host, msg.password)) return;
      let username = String(msg.username || "");
      if (!username) {
        const ident = (await chrome.storage.session.get(identKey(sender.tab.id)))[identKey(sender.tab.id)];
        if (ident && siteOf(ident.host) === siteOf(host) && Date.now() - ident.at < PENDING_TTL_MS) username = ident.username;
      }
      await chrome.storage.session.set({
        [pendingKey(sender.tab.id)]: {
          host,
          page: pageOf(sender.url),
          username,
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
      const status = await native({ type: "status" });
      // The login last filled here was another vault's than the one in front now: not shown again.
      const was = host ? (await chrome.storage.session.get(lastKey(tab.id)))[lastKey(tab.id)] : null;
      const last = was && (await rowGone(tab, was.mark, status)) ? null : was;
      const asked = (await chrome.storage.session.get(askKey(tab.id)))[askKey(tab.id)];
      return {
        // A code asked of another device for this tab, still open or just come: the popup follows it,
        // wherever the page went meanwhile (a filled code signs in and the site moves on).
        ...(asked && Date.now() - asked.at <= ASK_TTL_MS ? { ask: { username: asked.username, own: asked.own === true } } : {}),
        api: API,
        host,
        app: status.ok ? (status.dev ? "dev" : "ok") : "missing",
        // Why the app did not answer, as the browser or the helper put it: shown small under the notice.
        ...(status.ok ? {} : { appError: String(status.error || "").slice(0, 200) }),
        ...(typeof status.locked === "boolean" ? { locked: status.locked } : {}),
        // Two vaults on this device, the one in front first: the popup's two logos.
        ...(status.ok && vaultsOf(status).length === 2 ? { vaults: vaultsOf(status) } : {}),
        pending: pending && { username: pending.username },
        // The login last filled in this tab, while it is still on that site.
        // hasCode: it has a 2FA code (Get 2FA code), or not (Save 2FA code there).
        // ownerCode: a shared login whose code its owner keeps (Ask owner for code, docs/SPEC.md 6.30).
        // nothing: the shortcut just found no box to fill: the popup it opens says so.
        last: last && siteOf(last.host) === siteOf(host) ? { username: last.username, hasCode: last.hasCode === true, ownerCode: last.ownerCode === true, elsewhere: last.elsewhere === true, nothing: last.nothing === true && Date.now() - (last.at || 0) < 5000, ...marked({}, last.mark) } : null,
        // The page has a card form: the popup offers Fill card.
        ...(await cardState(tab, host)),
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
        if (!credential) return { ok: false, error: shown("This login is no longer saved for this site.") };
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
    // The code a login's page shows ran out: a new one for that login (a
    // fresh check by the app, as every Get). Nothing goes into the page:
    // the code shows in the popup because no field took it.
    // The open popup asks each second or two: whether the vault is locked (the apps tell; an older one does not).
    if (msg.type === "locked?") {
      const status = await native({ type: "status" }).catch(() => null);
      // `front`: the mark of the vault in front, with two; the popup starts again when it is another.
      const front = vaultsOf(status).find((v) => v.active)?.mark;
      return { ok: true, ...(typeof status?.locked === "boolean" ? { locked: status.locked } : {}), ...(front ? { front } : {}) };
    }
    // A press on the other vault's logo: the app brings that vault to the
    // front, only while none is open ("open"). What this tab held was the
    // other vault's.
    if (msg.type === "front") {
      const mark = String(msg.mark || "");
      if (!mark) return { ok: false, error: "gone" };
      // (Both names of the request's kind: the apps read either.)
      const reply = await native({ type: "front", t: "front", mark });
      if (reply?.ok || reply?.error === "gone") { if (tab) await dropRows(tab.id); }
      return reply?.ok ? { ok: true, vaults: vaultsOf(reply) } : reply;
    }
    if (msg.type === "code-again") {
      const found = await query(tab);
      if (!found.ok) return found;
      const creds = found.credentials;
      const credential = creds[msg.index]?.username === msg.username ? creds[msg.index] : creds.find((c) => c.username === msg.username);
      if (!credential?.totp) return { ok: false, error: shown("No code for this login.") };
      // `fill`: the vault unlocked while the popup waited for this code: into the page's code box too, as a sent code is.
      let filledCode = false;
      if (msg.fill === true) {
        const r = await fillFrames(tab, [tabHost(tab), "", "", String(credential.totp.code), true, true]).catch(() => null);
        filledCode = !r?.moved && r?.filledCode === true;
        // The other device need not answer any more.
        if (filledCode) await chrome.storage.session.remove(askKey(tab.id));
        const last = (await chrome.storage.session.get(lastKey(tab.id)))[lastKey(tab.id)];
        if (last) await chrome.storage.session.set({ [lastKey(tab.id)]: { ...last, elsewhere: false } });
      }
      return { ok: true, totp: credential.totp, filledCode };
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
        return { ok: false, error: shown("The list changed. Press Get again.") };
      }
      if (!credential) {
        await setHeld(null);
        return { ok: false, error: shown("That took too long. Press Get again.") };
      }
      // Picked from a list another vault served, and that vault is no longer in front: nothing of it is filled.
      if (await rowGone(tab, credential.mark)) return { ok: false, error: "gone" };
      await setHeld({ ...mine, used: Date.now() });
      // The code's seconds count from the lookup.
      const left = credential.totp ? credential.totp.remaining - Math.floor((Date.now() - mine.at) / 1000) : 0;
      if (!credential.totp || left > 0) {
        return fill(tab, mine.host, credential.totp ? { ...credential, totp: { ...credential.totp, remaining: left } } : credential);
      }
      // Run out, and the app gave the code after it: that one, for what is left of it.
      const period = credential.totp.period > 0 ? credential.totp.period : 30;
      if (typeof credential.totp.next === "string" && left > 3 - period) {
        return fill(tab, mine.host, { ...credential, totp: { code: credential.totp.next, remaining: left + period } });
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
      const reply = await aboutRow(tab, { type: "code-ask", host, username }, msg.mark);
      if (reply.ok) await chrome.storage.session.set({ [askKey(tab.id)]: { id: reply.id, host, username, at: Date.now(), filled: false } });
      return reply;
    }
    if (msg.type === "code-ask-status") {
      const ask = tab && (await chrome.storage.session.get(askKey(tab.id)))[askKey(tab.id)];
      if (!ask || Date.now() - ask.at > ASK_TTL_MS) return { ok: true, state: "none" };
      // The code the worker already took and filled: shown while it lasts, then nothing more of this ask.
      if (ask.own && ask.given) {
        const left = Math.ceil((ask.given.until - Date.now()) / 1000);
        if (left > 0) return { ok: true, state: "given", code: ask.given.code, remaining: left, ...(ask.given.next ? { next: ask.given.next } : {}),
          username: ask.username, own: true, filledCode: ask.filledCode === true };
        if (ask.given.next && left > -27) return { ok: true, state: "given", code: ask.given.next, remaining: left + 30, username: ask.username, own: true, filledCode: ask.filledCode === true };
        await chrome.storage.session.remove(askKey(tab.id));
        return { ok: true, state: "none" };
      }
      const reply = await native({ type: "code-ask-status", id: ask.id });
      // "gone": the ask was the other vault's. Said once: the ask is dropped here, so the popup,
      // which starts again on hearing it, is not told the same on every start.
      if (reply.error === "gone") await chrome.storage.session.remove(askKey(tab.id));
      if (!reply.ok) return reply;
      // This device's own ask: the worker fills it (awaitOwnCode); the popup only shows where it stands.
      if (ask.own) {
        if (reply.state !== "asking" && reply.state !== "given") await chrome.storage.session.remove(askKey(tab.id));
        return { ...reply, username: ask.username, own: true, filledCode: ask.filledCode === true };
      }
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
      if (!pending) return { ok: false, error: shown("Nothing to save") };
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
      const reply = await aboutRow(tab, request, msg.mark);
      if (reply.ok && newSite) reply.siteChanged = typeof reply.site === "string" && reply.site !== "";
      // What changed, onto the page too: a new password into a change-password
      // or sign-up form, and a new username into the box that holds the old one.
      if (reply.ok && msg.fillPage && !site) {
        const renamed = request.new_username && request.new_username !== request.username;
        const out = {};
        reply.filledNew = await fillNew(tab, host, String(msg.current || ""), password, true,
          renamed ? request.new_username : "", renamed ? request.username : "", out);
        reply.filledUser = out.user === true;
      }
      return reply;
    }
    // A login the search found, filled into this page at the user's press
    // (Fill on this site). It is saved for another site: the app adds this
    // page's site to the login's alternate sites (docs/SPEC.md 6.32), so
    // Get finds it here from then on.
    if (msg.type === "fill-found") {
      const host = tabHost(tab);
      if (!host) return noHost(tab);
      const username = String(msg.username || ""), password = String(msg.password || ""), site = String(msg.site || "");
      if (!site || !password) return { ok: false, error: shown("Nothing to fill") };
      // Another vault is in front since the search found it: it is not filled from here any more.
      if (await rowGone(tab, msg.mark)) return { ok: false, error: "gone" };
      // Filled and sent, as Get does: the press is the user's sign-in.
      const result = { result: await fillFrames(tab, [host, username, password, "", false, true]) };
      if (result?.result?.moved) return { ok: false, error: shown("The page changed; nothing was filled") };
      if (result?.result?.filledPassword) await noteFilled(tab.id, host, password);
      const filled = result?.result?.filledUser === true || result?.result?.filledPassword === true;
      // Only a login that went into the page gains the site.
      const used = await aboutRow(tab, { type: "used", host: site, username, ...(filled ? { on: host } : {}) }, msg.mark).catch(() => null);
      return { ok: true, filledUser: false, filledPassword: false, ...result?.result, host, added: used?.added === true };
    }
    // Fill, on the page of a login the popup just got: what the page shows
    // now (the next step of its sign-in), from what the popup holds. No new
    // check: it is the login this tab's Get was approved for, on its site.
    if (msg.type === "fill-again") {
      const host = tabHost(tab);
      if (!host) return noHost(tab);
      const last = (await chrome.storage.session.get(lastKey(tab.id)))[lastKey(tab.id)];
      const username = String(msg.username || ""), password = String(msg.password || "");
      if (!last || last.host !== host || last.username !== username || !password) return { ok: false, error: shown("Press Get again.") };
      if (await rowGone(tab, last.mark)) return { ok: false, error: "gone" };
      stepWatch.delete(tab.id);
      const r = await fillFrames(tab, [host, username, password, String(msg.code || ""), false, true, true]);
      if (r?.moved) return { ok: false, error: shown("The page changed; nothing was filled") };
      if (r?.filledPassword) await noteFilled(tab.id, host, password);
      return { ok: true, filledUser: false, filledPassword: false, filledCode: false, ...r };
    }
    // A new password from the app's generator (the forms' Generate).
    // It goes onto the page's new-password fields at once (new and confirm),
    // before any Save.
    if (msg.type === "generate") {
      // `style`: the popup's options (words, digits, special, max), when one was changed.
      const style = msg.style && typeof msg.style === "object" ? { style: msg.style } : {};
      const reply = await native({ type: "generate", ...style });
      const host = tabHost(tab);
      // `fill` false: for a login the search found, never onto this page.
      if (reply?.ok && host && msg.fill !== false && typeof reply.password === "string") {
        reply.filledNew = await fillNew(tab, host, String(msg.current || ""), reply.password, false, String(msg.username || "")).catch(() => 0);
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
      const to = await cardHosts(tab, host);
      const results = await inFrames(tab, cardInPage, [to.hosts, card, Object.keys(to.providers)]);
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
      const reply = await aboutRow(tab, { type: "add-code", host, username: String(msg.username || ""), images, text }, msg.mark);
      // Saved in the open vault: the app gives its code now. Into the page's
      // code box when its setup asks for one (this page's own login only);
      // not sent: the user confirms the setup.
      if (reply?.ok && reply.totp?.code && !msg.site) {
        const r = await fillFrames(tab, [host, "", "", String(reply.totp.code), true, false]).catch(() => null);
        reply.filledCode = r?.filledCode === true;
      }
      return reply;
    }
    if (msg.type === "save") {
      const password = String(msg.password || "");
      const reply = await save(tab, String(msg.username || ""), password);
      // A generated password for a new login: onto the page's sign-up form too.
      if (reply.ok && msg.fillPage) reply.filledNew = await fillNew(tab, tabHost(tab), "", password, true, String(msg.username || ""));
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
// own site; another site's frame is reached only by Fill card, by its hosts),
// falling back to the top frame. Its results, frames that moved left out.
// The payment providers whose card frames Fill card reaches from a shop's
// page (docs/SPEC.md 6.24): the hosts their card boxes are served from.
// Any other frame from another site gets nothing.
const CARD_PROVIDERS = [
  [/^js\.stripe\.com$/, "Stripe"],
  [/^assets\.braintreegateway\.com$/, "Braintree"],
  [/^checkoutshopper-(live|test)(-[a-z]+)?\.adyen\.com$/, "Adyen"],
  [/^(js|checkout-web-components)\.checkout\.com$/, "Checkout.com"],
  [/^(sandbox\.)?web\.squarecdn\.com$/, "Square"],
  [/^www\.(sandbox\.)?paypal\.com$/, "PayPal"],
  [/^provider\.vultipay\.test$/, "Test Pay"], // flows/sites: the test sites' provider (.test never resolves)
];
const cardProvider = (host) => CARD_PROVIDERS.find(([re]) => re.test(host))?.[1] || "";

// In a frame of the tab's own site: the hosts of the frames it shows (a
// frame that is on show, large enough to hold a box).
function shownFrames(hosts) {
  if (!hosts.includes(location.hostname)) return [];
  const out = [];
  for (const f of document.querySelectorAll("iframe")) {
    const r = f.getBoundingClientRect(), s = getComputedStyle(f);
    if (r.width < 40 || r.height < 12 || s.visibility === "hidden" || s.display === "none" || s.opacity === "0") continue;
    try { out.push(new URL(f.src, location.href).hostname); } catch {}
  }
  return out;
}

// The hosts a card may go to in this tab: its own, those of its frames that
// fill with it (fillsTogether), and those of a known payment provider's
// frames that the site's own pages show. Never any other host's frame.
// { hosts, providers: { host: name } }
async function cardHosts(tab, host) {
  const all = await inFrames(tab, () => location.hostname, []);
  const own = [...new Set([host, ...all.filter((h) => typeof h === "string" && fillsTogether(h, host))])];
  const providers = {};
  for (const h of (await inFrames(tab, shownFrames, [own])).flat()) {
    if (typeof h === "string" && cardProvider(h) && !own.includes(h)) providers[h] = cardProvider(h);
  }
  return { hosts: [...own, ...Object.keys(providers)], providers };
}

// The frames of a tab whose content scripts answer: for a page the browser
// lets no extension script (the Chrome Web Store), whose frames from other
// hosts (its payments frame) can still be reached one by one.
const frameRoll = new Map(); // tabId -> the frames that answered this call
async function tabFrames(tab) {
  const roll = [];
  frameRoll.set(tab.id, roll);
  await chrome.tabs.sendMessage(tab.id, { type: "frames?" }).catch(() => {});
  await new Promise((r) => setTimeout(r, 250));
  if (frameRoll.get(tab.id) === roll) frameRoll.delete(tab.id);
  return roll;
}

// For the popup: whether the page has a card form, and the provider's name
// when the card number box is in its frame ("Fill card (Stripe)").
async function cardState(tab, host) {
  if (!host) return { cardForm: false };
  const to = await cardHosts(tab, host);
  const found = (await inFrames(tab, cardInPage, [to.hosts, null, Object.keys(to.providers)])).filter((r) => r.cardForm);
  const via = found.length && found.every((r) => to.providers[r.host]) ? to.providers[found[0].host] : "";
  return { cardForm: found.length > 0, ...(via ? { cardVia: via } : {}) };
}

async function inFrames(tab, func, args) {
  let runs;
  try {
    runs = await chrome.scripting.executeScript({ target: { tabId: tab.id, allFrames: true }, func, args });
  } catch {
    // The top frame cannot be scripted: each frame that answers, on its own.
    runs = [];
    for (const f of await tabFrames(tab)) {
      runs.push(...(await chrome.scripting.executeScript({ target: { tabId: tab.id, frameIds: [f.frameId] }, func, args }).catch(() => [])));
    }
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
    const r = await fill(tab, found.host, found.credentials[0]);
    // Nothing went in: the popup opens and says so.
    if (r.ok && !r.filledUser && !r.filledPassword && !r.filledCode) chrome.action.openPopup?.().catch(() => {});
  } else {
    // None, several, or an error: let the popup show it.
    chrome.action.openPopup?.().catch(() => {});
  }
});

chrome.tabs.onRemoved.addListener((tabId) => {
  agentTabs.delete(tabId);
  agentUsers.delete(tabId);
  chrome.storage.session.remove([pendingKey(tabId), filledKey(tabId), lastKey(tabId), askKey(tabId), identKey(tabId)]);
});

// The tab left the site (another site, not another page of it): the popup
// opens on Get again.
chrome.tabs.onUpdated.addListener(async (tabId, change) => {
  if (!change.url) return;
  const last = (await chrome.storage.session.get(lastKey(tabId)))[lastKey(tabId)];
  if (last && siteOf(hostOf(change.url)) !== siteOf(last.host)) chrome.storage.session.remove(lastKey(tabId));
});
