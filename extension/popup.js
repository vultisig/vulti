// The toolbar popup: Get (fill this page from Vulti) and Add (save a login
// for this site), the same words as the apps (APP-UI.md: Get, Add).
const $ = (id) => document.getElementById(id);
// "gone": what was asked about belongs to a vault that is no longer the
// one in front (docs/SPEC.md 6.37). Nothing was done. The popup drops
// what it shows and starts again, on the vault in front now.
const NOTE_KEY = "note";
function startAgain(note = "") {
  try { if (note) sessionStorage.setItem(NOTE_KEY, note); } catch (e) { /* no note then */ }
  location.reload();
  // Never answered: the page is going.
  return new Promise(() => {});
}
const send = async (msg) => {
  const reply = await chrome.runtime.sendMessage(msg);
  if (reply?.error === "gone") return startAgain(tr("You switched vaults. Press Get again."));
  return reply;
};

// Two vaults on this device: their logos at the top, the one in front
// large and in its colour, the other small beside it. A press on the
// other brings it to the front, while Vulti is locked. The popup wears
// the colour of the one in front. The colours' values are in popup.html;
// a name this build does not know is drawn as gold.
const VAULT_COLOURS = ["gold", "teal", "blue", "violet", "magenta", "red", "green", "grey"];
const vaultColour = (name) => (VAULT_COLOURS.includes(name) ? name : "gold");
// The mark of the vault the popup shows: what it asks about a row goes with the row's own, else with this.
let shownMark = "";
const markOf = (row) => (typeof row?.mark === "string" && row.mark ? row.mark : shownMark) || undefined;
// The shield with its keyhole (the apps' mark), filled in the vault's colour.
function vaultLogo(colour) {
  const name = colour[0].toUpperCase() + colour.slice(1);
  return `<svg data-vault="${colour}" viewBox="0 0 100 100" role="img" aria-label="${name} vault"><title>${name} vault</title>` +
    '<path fill-rule="evenodd" d="M50 10L84 22V46C84 68 70 84 50 92C30 84 16 68 16 46V22ZM45.58 54.67A8 8 0 1 1 54.42 54.67L56.5 68H43.5Z"/></svg>';
}
function showVaults(vaults) {
  const two = Array.isArray(vaults) && vaults.length === 2;
  $("vaults").hidden = !two;
  $("mark").hidden = two;
  if (!two) { delete document.body.dataset.vault; shownMark = ""; return; }
  const front = vaults.find((v) => v.active) || vaults[0];
  const other = vaults.find((v) => v !== front);
  shownMark = front.mark;
  document.body.dataset.vault = vaultColour(front.colour);
  const b = document.createElement("button");
  b.id = "other-vault";
  b.innerHTML = vaultLogo(vaultColour(other.colour));
  b.title = tr("Switch to your other vault");
  b.addEventListener("click", async () => {
    b.disabled = true;
    const reply = await send({ type: "front", mark: other.mark });
    b.disabled = false;
    if (reply?.ok) return startAgain();
    // "busy": something of the vault in front is still up in the app (a check, a setup): nothing changed.
    notice(reply?.error === "open" ? tr("Lock Vulti to switch vaults")
      : reply?.error === "busy" ? tr("Finish what is open in Vulti first") : reply?.error || tr("Failed"));
  });
  $("vaults").innerHTML = vaultLogo(vaultColour(front.colour));
  $("vaults").append(b);
}

// The browser's language (i18n/README.md). The English text is the key: its
// hash names the message in _locales, and it shows when there is none.
// {0}, {1}: the values. `scripts/i18n.py` finds the text in tr("…") and
// trn(n, "…"), so it is always written out there, never put together.
const LANG = chrome.i18n?.getMessage("lang") || "en";
function message(en, form = "") {
  let h = 0x811c9dc5;
  for (const b of new TextEncoder().encode(en)) h = Math.imul(h ^ b, 0x01000193) >>> 0;
  return chrome.i18n?.getMessage(`m${h.toString(16).padStart(8, "0")}${form}`) || "";
}
const put = (text, values) => text.replace(/\{(\d)\}/g, (all, i) => (i in values ? String(values[i]) : all));
const tr = (en, ...values) => put(message(en) || en, values);
// A count: {0} is the number, the form is the language's own (one, few, many, other).
const trn = (n, en, ...values) => put(message(en, `_${new Intl.PluralRules(LANG).select(n)}`) || message(en) || en, [n, ...values]);
// What the worker or the app answered. The worker's own text is English and
// has a message; the app's comes in the app's language already.
const say = (error) => (error ? tr(error) : tr("Failed"));
const listed = (parts) => new Intl.ListFormat(LANG, { type: "conjunction" }).format(parts);

// The page's own text, once: every text, label, title and placeholder in popup.html.
function translatePage() {
  document.documentElement.lang = LANG;
  const walk = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT);
  while (walk.nextNode()) {
    const n = walk.currentNode, en = n.data.trim();
    if (en && n.parentElement.tagName !== "SCRIPT") n.data = n.data.replace(en, () => tr(en));
  }
  for (const a of ["aria-label", "title", "placeholder"]) {
    for (const el of document.body.querySelectorAll(`[${a}]`)) el.setAttribute(a, tr(el.getAttribute(a)));
  }
}
translatePage();

function show(el, text, error = false) {
  el.textContent = text || "";
  el.classList.toggle("error", !!error);
  el.hidden = !text;
}

function notice(text) {
  show($("notice"), text, true);
}

// One page at a time: home (Get, Add), add, list (several logins), account (the one picked).
function page(name) {
  for (const p of ["home", "add-page", "list-page", "account-page", "edit-page", "code-page", "cards-page", "found-page"]) $(p).hidden = p !== name;
  if (name === "add-page") {
    show($("add-status"), "");
    $("add-user").focus();
  }
}

// The apps answer `locked: false` when the save went straight into an open
// vault; a locked save, or the dev host (no `locked`), joins at next unlock
// (APP-UI.md: Add).
function savedText(reply) {
  return reply.locked === false ? tr("Saved.") : tr("Saved. Joins the vault at next unlock.");
}

// background.js API: a worker started before the files changed answers with
// another number (or none), so the extension reloads and starts the new one.
const API = 13;

async function init() {
  const state = await send({ type: "state" });
  if (state?.api !== API) {
    notice(tr("Vulti was updated. Open it again."));
    $("actions").hidden = true;
    chrome.runtime.reload();
    return;
  }
  if (state.host) {
    $("host").textContent = state.host;
    $("host").title = state.host;
    $("host").hidden = false;
    $("add-site").value = state.host;
    $("get-label").textContent = tr("Get: {0}", state.host);
  }
  if (state.app === "missing") {
    notice(tr("The Vulti app isn't reachable. Open or install it, then try again."));
    if (state.appError) {
      const why = Object.assign(document.createElement("p"), { textContent: tr(state.appError) });
      why.style.cssText = "margin:6px 16px 12px;font-size:11px;opacity:.6;text-align:center;word-break:break-word";
      $("actions").after(why);
    }
    $("actions").hidden = true;
    return;
  }
  showVaults(state.vaults);
  // Why the popup started again (the vault in front changed under it).
  try {
    const note = sessionStorage.getItem(NOTE_KEY);
    sessionStorage.removeItem(NOTE_KEY);
    if (note) show($("status"), note);
  } catch (e) { /* none */ }
  // The search field works on any page: it never fills one.
  $("search-box").hidden = false;
  if (!state.host) {
    notice(tr("Get and Add work on https pages only."));
    $("actions").hidden = true;
    return;
  }
  if (state.app === "dev") notice(tr("Development build: logins are kept without biometric protection."));
  if (state.pending) {
    const who = state.pending.username;
    $("pending-text").textContent = who ? tr("Save the login you just used as {0}?", who) : tr("Save the login you just used?");
    $("pending").hidden = false;
  }
  // A payment form on the page: Fill card (the open vault's cards).
  $("fill-card").hidden = !state.cardForm;
  // In a payment provider's frame: named, since the card leaves this site for it.
  $("fill-card").querySelector(".label").textContent = state.cardVia ? tr("Fill card ({0})", state.cardVia) : tr("Fill card");
  // Still on the site Vulti last filled in this tab: that login's card,
  // with its Get (a fresh approval shows the password and code again).
  if (state.last) {
    fromList = false;
    openAccountPage(state.last.username, -1, state.last.hasCode, state.last.ownerCode === true);
    if (current && state.last.mark) current.mark = state.last.mark;
    if (state.last.nothing) {
      $("account-filled").textContent = tr("Nothing to fill on this page");
      $("account-filled").classList.add("none");
      $("account-filled").hidden = false;
    }
    // Its code waits on another device; already unlocked here by now: this device gives it.
    if (state.last.elsewhere) { showCodeElsewhere(); codeButtons(); if (state.locked === false) unlocked(); }
    // An ask still waiting (or just answered) for this tab: carry on with it.
    // An ask still open for this tab (the owner's code, or this device's own): where it stands.
    pollAsk();
  } else if (state.ask) {
    // The page moved on (the code signed in) and the ask is still this tab's: its code, on the login's page.
    fromList = false;
    openAccountPage(state.ask.username, -1, true, !state.ask.own);
    $("account-get").hidden = true;
    pollAsk();
  }
  watchLock(state.locked);
  // The keyboard shortcut, if the user kept one.
  const cmd = (await chrome.commands.getAll()).find((c) => c.name === "fill");
  if (cmd?.shortcut) {
    const [before, after = ""] = tr("Get on any page: {0}").split("{0}");
    $("shortcut").replaceChildren(before, Object.assign(document.createElement("kbd"), { textContent: cmd.shortcut }), after);
    $("shortcut").hidden = false;
  }
}

// A Get button's spinner takes the place of its words until the answer shows.
function busy(on, b = $("get")) {
  b.disabled = on;
  b.querySelector(".spin").hidden = !on;
  for (const el of b.querySelectorAll("svg, .label")) el.hidden = on;
}

// The login's 2FA code, when no field on the page took it: grouped for
// reading (123 456), with Copy and the seconds it has left.
let codeTimer = null;

function hideCode() {
  clearInterval(codeTimer);
  $("code").hidden = true;
}

// Get 2FA code, under Edit: the login has a code and none shows (not got
// yet, or run out). Not while that is not known (Get tells). Save 2FA code
// is on the Edit page.
function codeButtons() {
  const showing = !$("code").hidden && !$("code").classList.contains("expired");
  const owners = current?.ownerCode === true;
  $("account-code-get").hidden = owners || !(current?.hasCode === true && !showing);
  $("ask-code").hidden = !owners || showing || asking;
}

// A login shared with this device whose code its owner keeps (docs/SPEC.md
// 6.30): Ask owner for code asks the owner's devices; the popup waits for the
// answer, and the worker fills the code into the page once it comes.
let asking = false;
let askTimer = null;
// The ask is this device's own (a code that needs two devices), not a member's of the owner.
let askOwn = false;

function askStatus(text, error = false) { show($("account-status"), text, error); }

async function pollAsk() {
  clearTimeout(askTimer);
  const reply = await send({ type: "code-ask-status" });
  if (!reply.ok) { asking = false; askStatus(say(reply.error), true); codeButtons(); return; }
  if (reply.own) askOwn = true;
  if (reply.state === "asking") {
    asking = true;
    askStatus(askOwn ? tr("Asked. Press Share in Vulti on your other device.") : tr("Asking the owner's devices…"));
    codeButtons();
    askTimer = setTimeout(pollAsk, 1000);
    return;
  }
  asking = false;
  if (reply.state === "given") {
    showCode({ code: reply.code, remaining: reply.remaining, next: reply.next, asked: true });
    askStatus(reply.filledCode ? tr("Filled 2FA code") : "");
  } else if (reply.state === "declined") {
    askStatus(askOwn ? tr("Declined on your other device.") : tr("Declined."), true);
  } else if (reply.state === "ended") {
    askStatus(askOwn ? tr("No code came. Open Vulti on your other device, then Get again.")
      : tr("No answer. Ask the owner to open Vulti, then try again."), true);
  }
  codeButtons();
}

async function askOwner() {
  askOwn = false;
  hideCode();
  busy(true, $("ask-code"));
  const reply = await send({ type: "code-ask", username: current?.username || "", mark: markOf(current) });
  busy(false, $("ask-code"));
  if (!reply.ok) { askStatus(say(reply.error), true); return; }
  asking = true;
  askStatus(tr("Asking the owner's devices…"));
  codeButtons();
  askTimer = setTimeout(pollAsk, 1000);
}

// Vulti unlocked while the popup was open (the apps tell, docs/SPEC.md
// 8): a code that waited on the other device is this device's to give
// now, so the popup gets it (the app's user check, as for any Get), shows
// it and puts it in the page's code box.
let lockTimer = null;
function watchLock(was) {
  clearInterval(lockTimer);
  if (typeof was !== "boolean") return;
  lockTimer = setInterval(async () => {
    const reply = await send({ type: "locked?" }).catch(() => null);
    // Another vault came to the front in the app: everything here was the other one's.
    if (shownMark && typeof reply?.front === "string" && reply.front !== shownMark) return startAgain();
    if (typeof reply?.locked !== "boolean" || reply.locked === was) return;
    was = reply.locked;
    if (!was) unlocked();
  }, 1500);
}
async function unlocked() {
  const login = current;
  if ($("account-page").hidden || !login || !$("code").classList.contains("elsewhere") || $("code").hidden) return;
  const reply = await send({ type: "code-again", username: login.username, index: login.index, fill: true }).catch(() => null);
  // Another login meanwhile, or the other device's code came first.
  if (current !== login || $("code").hidden || !$("code").classList.contains("elsewhere")) return;
  if (!reply?.ok || !reply.totp || !(reply.totp.remaining > 0)) return;
  clearTimeout(askTimer);
  asking = false;
  showCode(reply.totp);
  askStatus(reply.filledCode ? tr("Filled 2FA code") : "");
  codeButtons();
}

// A code that needs two devices (docs/SPEC.md 6.23): this Get sent the
// app's piece of it to the vault's other devices, where Show code joins it.
function showCodeElsewhere() {
  clearInterval(codeTimer);
  $("code-text").textContent = tr("Code ready on your other device");
  $("code-left").textContent = "";
  $("code-bar").style.width = "0%";
  $("code").classList.remove("expired");
  $("code").classList.add("elsewhere");
  $("code").hidden = false;
}

// The code ran out while it showed: a new one takes its place (the app
// checks the user again, as for every Get). Struck out only if none came.
let renewing = 0;
async function renewCode() {
  const mine = ++renewing, login = current;
  const gone = (why) => {
    $("code").classList.remove("renewing");
    $("code").classList.add("expired");
    show($("account-status"), why);
    codeButtons();
  };
  if (!login || typeof login.username !== "string") return gone(tr("Expired."));
  $("code").classList.add("renewing");
  $("code-left").textContent = "";
  const reply = await send({ type: "code-again", username: login.username, index: login.index }).catch(() => null);
  // Another login, another code or the page left meanwhile.
  if (mine !== renewing || current !== login || $("code").hidden || !$("code").classList.contains("renewing")) return;
  $("code").classList.remove("renewing");
  if (!reply?.ok || !reply.totp || !(reply.totp.remaining > 0)) return gone(tr("Expired."));
  showCode(reply.totp);
}

function showCode(totp) {
  clearInterval(codeTimer);
  const code = totp.code;
  const period = totp.period > 0 ? totp.period : 30;
  const span = period;
  const end = Date.now() + totp.remaining * 1000;
  $("code-text").textContent = code.length > 4 ? `${code.slice(0, Math.ceil(code.length / 2))} ${code.slice(Math.ceil(code.length / 2))}` : code;
  $("code-copy").disabled = false;
  $("code").classList.remove("expired", "elsewhere", "renewing");
  $("code").hidden = false;
  const tick = () => {
    const left = Math.max(0, Math.ceil((end - Date.now()) / 1000));
    $("code-left").textContent = left ? tr("{0} s", left) : "";
    $("code-bar").style.width = `${(Math.min(left, period) / period) * 100}%`;
    if (!left) {
      clearInterval(codeTimer);
      // The code after it came with this one: shown at once, no second check.
      const over = Math.floor((Date.now() - end) / 1000);
      if (typeof totp.next === "string" && totp.next && over < span - 3) return showCode({ code: totp.next, remaining: span - over, period: span, asked: totp.asked });
      $("code-copy").disabled = true;
      if (totp.asked) { $("code").classList.add("expired"); codeButtons(); return; }
      renewCode();
    }
  };
  tick();
  codeTimer = setInterval(tick, 1000);
  $("code-copy").onclick = async () => {
    await copy(code, $("code-copy"));
  };
}

// What a fill put in the page, as one line: "Filled username, password and 2FA code".
function filledLine(reply) {
  const parts = [reply.filledUser && tr("username"), reply.filledPassword && tr("password"), reply.filledCode && tr("2FA code")].filter(Boolean);
  if (!parts.length) return "";
  return tr("Filled {0}", listed(parts));
}

// Show/Hide on a password: an eye, struck through while the password shows.
const EYE_ICON = '<svg class="glyph" viewBox="0 0 24 24"><path d="M12,4.5C7,4.5 2.73,7.61 1,12c1.73,4.39 6,7.5 11,7.5s9.27,-3.11 11,-7.5c-1.73,-4.39 -6,-7.5 -11,-7.5zM12,17c-2.76,0 -5,-2.24 -5,-5s2.24,-5 5,-5 5,2.24 5,5 -2.24,5 -5,5zM12,9c-1.66,0 -3,1.34 -3,3s1.34,3 3,3 3,-1.34 3,-3 -1.34,-3 -3,-3z" /></svg>';
const EYE_OFF_ICON = '<svg class="glyph" viewBox="0 0 24 24"><path d="M12,7c2.76,0 5,2.24 5,5 0,0.65 -0.13,1.26 -0.36,1.83l2.92,2.92c1.51,-1.26 2.7,-2.89 3.43,-4.75 -1.73,-4.39 -6,-7.5 -11,-7.5 -1.4,0 -2.74,0.25 -3.98,0.7l2.16,2.16C10.74,7.13 11.35,7 12,7zM2,4.27l2.28,2.28 0.46,0.46C3.08,8.3 1.78,10.02 1,12c1.73,4.39 6,7.5 11,7.5 1.55,0 3.03,-0.3 4.38,-0.84l0.42,0.42L19.73,22 21,20.73 3.27,3 2,4.27zM7.53,9.8l1.55,1.55c-0.05,0.21 -0.08,0.43 -0.08,0.65 0,1.66 1.34,3 3,3 0.22,0 0.44,-0.03 0.65,-0.08l1.55,1.55c-0.67,0.33 -1.41,0.53 -2.2,0.53 -2.76,0 -5,-2.24 -5,-5 0,-0.79 0.2,-1.53 0.53,-2.2zM11.84,9.02l3.15,3.15 0.02,-0.16c0,-1.66 -1.34,-3 -3,-3l-0.17,0.01z" /></svg>';
function eye(button, shown) {
  button.innerHTML = shown ? EYE_OFF_ICON : EYE_ICON;
  button.setAttribute("aria-label", shown ? tr("Hide password") : tr("Show password"));
  button.title = button.getAttribute("aria-label");
}

// Copy, and show a tick on the copy icon for a moment.
const COPY_ICON = '<svg class="glyph" viewBox="0 0 24 24"><path d="M16,1H4C2.9,1 2,1.9 2,3v14h2V3h12V1zM19,5H8C6.9,5 6,5.9 6,7v14c0,1.1 0.9,2 2,2h11c1.1,0 2,-0.9 2,-2V7C21,5.9 20.1,5 19,5zM19,21H8V7h11V21z" /></svg>';
const COPIED_ICON = '<svg class="glyph" viewBox="0 0 24 24"><path d="M9,16.17L4.83,12l-1.42,1.41L9,19 21,7l-1.41,-1.41z" /></svg>';
async function copy(text, button) {
  try {
    await navigator.clipboard.writeText(text);
  } catch {
    return;
  }
  button.innerHTML = COPIED_ICON;
  setTimeout(() => (button.innerHTML = COPY_ICON), 1500);
}

// After a fill: the login's own page, whatever the page took. What was
// filled, then the username, the password (hidden until Show) and the 2FA
// code, each with Copy.
let fromList = false;

// The login the popup holds while it is open (Fill uses it).
let held = null;
$("account-fill").addEventListener("click", async () => {
  if (!held) return;
  // The code only while it lasts.
  const t = held.totp, left = t ? t.remaining - (Date.now() - held.at) / 1000 : 0, period = t?.period > 0 ? t.period : 30;
  const code = !t ? "" : left > 2 ? t.code : typeof t.next === "string" && left > 2 - period ? t.next : "";
  busy(true, $("account-fill"));
  const reply = await send({ type: "fill-again", username: held.username, password: held.password, code });
  busy(false, $("account-fill"));
  if (!reply.ok) {
    // Not this tab's login any more: back to Get.
    held = null;
    $("account-fill").hidden = true;
    $("account-get").hidden = false;
    return show($("account-status"), say(reply.error), true);
  }
  const line = filledLine(reply);
  $("account-filled").textContent = line || tr("Nothing to fill on this page");
  $("account-filled").classList.toggle("none", !line);
  if (reply.filledCode) hideCode();
});

function showAccount(reply) {
  $("account-busy").hidden = true;
  if (!reply.ok) {
    show($("account-status"), say(reply.error), true);
    return;
  }
  const line = filledLine(reply);
  $("account-filled").textContent = line || tr("Nothing to fill on this page");
  $("account-filled").classList.toggle("none", !line);
  $("account-filled").hidden = false;
  // The row's name stays the title; the login's own username fills the row below.
  if (typeof reply.username === "string" && reply.username) $("account-name").textContent = reply.username;
  $("d-user").textContent = reply.username || tr("(no username)");
  $("d-user-copy").hidden = !reply.username;
  $("d-user-copy").onclick = () => copy(reply.username, $("d-user-copy"));
  $("d-pass").textContent = "••••••••";
  $("d-pass").classList.add("masked");
  eye($("d-pass-show"), false);
  $("d-pass-show").onclick = () => {
    const masked = $("d-pass").classList.toggle("masked");
    $("d-pass").textContent = masked ? "••••••••" : reply.password;
    eye($("d-pass-show"), !masked);
  };
  $("d-pass-copy").onclick = () => copy(reply.password, $("d-pass-copy"));
  $("details").hidden = false;
  $("account-edit").hidden = false;
  $("account-edit").onclick = () => openEdit(reply.username || "", reply.password, "", reply.mark);
  // The login is here now: the button under it fills the page again (the
  // next step of a sign-in), with no new Get.
  held = typeof reply.password === "string" && reply.password ? { username: reply.username || "", password: reply.password, totp: reply.totp || null, at: Date.now() } : null;
  $("account-fill").hidden = !held;
  $("account-get").hidden = !!held;
  if (reply.totp) showCode(reply.totp);
  else if (reply.codeElsewhere) showCodeElsewhere();
  // Asked of the other devices: the popup follows the ask while it is open.
  if (reply.codeAsked) {
    askOwn = true;
    asking = true;
    askStatus(tr("Asked. Press Share in Vulti on your other device."));
    clearTimeout(askTimer);
    askTimer = setTimeout(pollAsk, 1000);
  }
  if (current) {
    if (reply.mark) current.mark = reply.mark;
    current.hasCode = !!reply.totp || !!reply.codeElsewhere || !!reply.ownerCode;
    current.ownerCode = !!reply.ownerCode;
  }
  codeButtons();
}

// The login on its page, by username and place in the site's list: its
// Get ("Get: github.com:samrivera") gets that login only.
let current = null;

function openAccountPage(title, index, hasCode = null, ownerCode = false) {
  hideCode();
  current = { username: title || "", index, hasCode, ownerCode };
  held = null;
  $("account-fill").hidden = true;
  $("account-get").hidden = false;
  $("account-name").textContent = title || tr("(no username)");
  const host = $("host").textContent;
  $("account-get-label").textContent = title ? tr("Get: {0}", `${host}:${title}`) : tr("Get: {0}", host);
  show($("account-status"), "");
  $("account-filled").hidden = true;
  $("details").hidden = true;
  $("account-edit").hidden = true;
  codeButtons();
  page("account-page");
}

// Edit: the app saves the changes after its user check ("Save github.com");
// the login's notes and code stay as they are (APP-UI.md: Fill).
let editing = null;

// `site`: a login the search found, edited under its own site, which may
// not be this page's; nothing of it is filled into the page.
// `mark`: the vault that served the login; the Edit and its Save 2FA code go with it.
function openEdit(username, password, site = "", mark = "") {
  // `shown`: the login's site as the form opened; Site changed from it moves the login.
  editing = { username, password, site, mark: mark || current?.mark || "", shown: site || $("host").textContent };
  $("edit-site").value = editing.shown;
  $("edit-user").value = username;
  $("edit-pass").value = password;
  $("edit-pass").type = "password";
  eye($("edit-reveal"), false);
  show($("edit-status"), "");
  $("edit-save").disabled = false;
  page("edit-page");
  $("edit-pass").focus();
}

// A login picked from the list: filled, then shown on its own page.
async function openAccount(name, index) {
  fromList = true;
  openAccountPage(name, index);
  $("account-busy").hidden = false;
  // Both: the place in the list picks it, the username checks it (and is
  // what a background worker started before this popup changed looks for).
  showAccount(await send({ type: "fill-choice", index, username: name }));
}

$("get").addEventListener("click", async () => {
  show($("status"), "");
  hideCode();
  busy(true);
  const reply = await send({ type: "fill" });
  busy(false);
  if (!reply.ok) {
    show($("status"), say(reply.error), true);
  } else if (reply.count === 0) {
    show($("status"), tr("None found"));
  } else if (reply.count === 1) {
    fromList = false;
    openAccountPage(reply.username, 0);
    showAccount(reply);
  } else {
    // Several logins: a page of them; the popup only ever sees the usernames.
    // Those in Recent first under their own heading, then the rest.
    // A login in Recent: the small clock (the apps' clock.arrow.circlepath) by its name.
    const row = (name, index, recent) => {
        const b = document.createElement("button");
        b.className = "row";
        b.innerHTML = '<svg viewBox="0 0 24 24"><circle cx="12" cy="8" r="4"/><path d="M4 21c0-4 4-6 8-6s8 2 8 6"/></svg>';
        b.append(Object.assign(document.createElement("span"), { textContent: name || tr("(no username)") }));
        if (recent) {
          b.insertAdjacentHTML("beforeend",
            '<svg class="recent" viewBox="0 0 24 24" role="img"><path d="M3 12a9 9 0 1 0 2.6-6.4L3 8"/><path d="M3 3v5h5"/><path d="M12 7v5l3 2"/></svg>');
          b.querySelector(".recent").setAttribute("aria-label", tr("Recent"));
        }
        b.insertAdjacentHTML("beforeend", '<svg class="chev" viewBox="0 0 24 24"><path d="M9 6l6 6-6 6"/></svg>');
        b.addEventListener("click", () => openAccount(name, index));
        return b;
    };
    const heading = (text) => Object.assign(document.createElement("h2"), { textContent: text });
    const rows = reply.usernames.map((name, index) => ({ name, index, recent: !!reply.recent?.[index] }));
    const recent = rows.filter((r) => r.recent);
    const rest = rows.filter((r) => !r.recent);
    $("logins").replaceChildren(
      ...(recent.length && rest.length
        ? [heading(tr("Recent")), ...recent.map((r) => row(r.name, r.index, true)), heading(tr("All")), ...rest.map((r) => row(r.name, r.index, false))]
        : [...recent, ...rest].map((r) => row(r.name, r.index, r.recent)))
    );
    $("list-title").textContent = trn(reply.usernames.length, "{0} logins");
    page("list-page");
    $("logins").querySelector(".row")?.focus();
  }
});

$("add").addEventListener("click", () => page("add-page"));

// The search field: anything typed ("github", "bank.com") goes to the app's
// locked-home Get, after its user check. The logins found show here with
// Copy and are never filled into this page: they may be another site's.
let found = [];

function searchText() { return $("search").value.trim(); }
$("search").addEventListener("input", () => { $("search-go").hidden = !searchText(); });
$("search").addEventListener("keydown", (e) => { if (e.key === "Enter") { e.preventDefault(); search(); } });
$("search-go").addEventListener("click", search);

async function search() {
  const query = searchText();
  if (!query || $("search-go").disabled) return;
  show($("status"), "");
  $("search-go").hidden = false;
  busy(true, $("search-go"));
  const reply = await send({ type: "find", query });
  busy(false, $("search-go"));
  if (!reply.ok) {
    return show($("status"), reply.error === "unrecognised request" ? tr("Update the Vulti app to search.") : say(reply.error), true);
  }
  found = reply.logins || [];
  if (!found.length) return show($("status"), tr("None found for {0}", query));
  if (found.length === 1) return openFound(0);
  // Several: username, and the site under it.
  $("found-list").replaceChildren(...found.map((f, i) => {
    const b = document.createElement("button");
    b.className = "row";
    b.innerHTML = '<svg viewBox="0 0 24 24"><circle cx="12" cy="8" r="4"/><path d="M4 21c0-4 4-6 8-6s8 2 8 6"/></svg>';
    const two = Object.assign(document.createElement("span"), { className: "two" });
    two.append(document.createTextNode(f.username || tr("(no username)")), Object.assign(document.createElement("small"), { textContent: f.site }));
    b.append(two);
    b.insertAdjacentHTML("beforeend", '<svg class="chev" viewBox="0 0 24 24"><path d="M9 6l6 6-6 6"/></svg>');
    b.addEventListener("click", () => openFound(i));
    return b;
  }));
  $("found-title").textContent = trn(found.length, "{0} logins");
  $("found-edit").hidden = true;
  $("found-list").hidden = false;
  $("found-one").hidden = true;
  page("found-page");
  $("found-list").querySelector(".row")?.focus();
}

// One login the search found: its site, username and password (hidden until Show), each with Copy.
function openFound(i) {
  const f = found[i];
  $("found-title").textContent = f.username || f.site;
  $("f-site").textContent = f.site;
  $("f-user").textContent = f.username || tr("(no username)");
  $("f-user-copy").hidden = !f.username;
  $("f-user-copy").onclick = () => copy(f.username, $("f-user-copy"));
  $("f-pass").textContent = "••••••••";
  $("f-pass").classList.add("masked");
  eye($("f-pass-show"), false);
  $("f-pass-show").onclick = () => {
    const masked = $("f-pass").classList.toggle("masked");
    $("f-pass").textContent = masked ? "••••••••" : f.password;
    eye($("f-pass-show"), !masked);
  };
  $("f-pass-copy").onclick = () => copy(f.password, $("f-pass-copy"));
  // Edit, as on a login Get filled; not a shared login (its owner's to change).
  $("found-edit").hidden = f.shared === true;
  $("found-edit").onclick = () => openEdit(f.username || "", f.password, f.site, f.mark);
  // Fill on this site: a login saved for another site, filled into this
  // page; this page's site then joins its alternate sites (docs/SPEC.md
  // 6.32), so Get finds it here next time. Not a shared login.
  const here = $("host").hidden ? "" : $("host").textContent;
  $("found-status").hidden = true;
  $("found-fill").hidden = !here || f.shared === true;
  $("found-fill").querySelector(".label").textContent = tr("Fill on {0}", here);
  $("found-fill").onclick = async () => {
    busy(true, $("found-fill"));
    const reply = await send({ type: "fill-found", username: f.username || "", password: f.password, site: f.site, mark: markOf(f) });
    busy(false, $("found-fill"));
    if (!reply.ok) return show($("found-status"), say(reply.error), true);
    const filled = reply.filledUser || reply.filledPassword;
    const kept = reply.added ? ` ${tr("{0} is now an alternate site of this login.", reply.host)}` : "";
    show($("found-status"), (filled ? tr("Filled.") : tr("No sign-in fields found on this page.")) + kept, !filled);
  };
  $("found-list").hidden = true;
  $("found-one").hidden = false;
  page("found-page");
}

$("found-back").addEventListener("click", () => {
  // From a login back to the list when there was one; otherwise home.
  if (found.length > 1 && $("found-list").hidden) {
    $("found-edit").hidden = true;
    $("found-title").textContent = trn(found.length, "{0} logins");
    $("found-list").hidden = false;
    $("found-one").hidden = true;
  } else {
    page("home");
  }
});

// Fill card (SPEC.md 6.24): unlocked only, the open vault's cards after
// Vulti's user check ("Fill a card on shop.com"). One card fills at once;
// several are listed by title and last four digits. They stay in this
// popup only, gone when it closes; never the PIN.
const cardName = (c) => tr("{0} ending {1}", (c.title || "").trim() || tr("Card"), c.number.slice(-4));

function cardFilledText(reply) {
  const words = { number: tr("number"), expiry: tr("expiry"), month: tr("expiry"), year: tr("expiry"), cvv: tr("CVV"), holder: tr("name") };
  const parts = [...new Set((reply.filled || []).map((k) => words[k]))];
  if (!parts.length) return tr("Nothing to fill on this page");
  return tr("Filled card {0}", listed(parts));
}

async function fillCard(card, status) {
  const reply = await send({ type: "fill-card", card });
  if (!reply.ok) return show(status, say(reply.error), true);
  show(status, cardFilledText(reply), !(reply.filled || []).length);
}

$("fill-card").addEventListener("click", async () => {
  show($("status"), "");
  busy(true, $("fill-card"));
  const reply = await send({ type: "cards" });
  busy(false, $("fill-card"));
  if (!reply.ok) {
    return show($("status"), reply.error === "locked" ? tr("Unlock Vulti to fill a card.") : say(reply.error), true);
  }
  const cards = (reply.cards || []).filter((c) => c.number);
  if (!cards.length) return show($("status"), tr("No cards in Vulti"));
  if (cards.length === 1) return fillCard(cards[0], $("status"));
  $("cards").replaceChildren(...cards.map((c) => {
    const b = document.createElement("button");
    b.className = "row";
    b.innerHTML = '<svg viewBox="0 0 24 24"><rect x="3" y="5" width="18" height="14" rx="2"/><path d="M3 10h18M7 15h4"/></svg>';
    b.append(Object.assign(document.createElement("span"), { textContent: cardName(c) }));
    b.addEventListener("click", () => fillCard(c, $("cards-status")));
    return b;
  }));
  show($("cards-status"), "");
  page("cards-page");
  $("cards").querySelector(".row")?.focus();
});
$("cards-back").addEventListener("click", () => page("home"));

// Save 2FA code: the page's QR code (or a setup key typed in) goes to
// Vulti, which reads it and, after its user check ("Save x.com"), saves it
// on the site's login, like Edit (docs/APP-UI.md "Open in app"). Unlocked,
// Vulti opens the login with its code, and the other device shows it too.
// Nothing is kept here.
let codeText = "";
// The site of the login the code is for, when the search found it; "" for this page's site.
let codeSite = "";
// The login the code is for (the one being edited, else the one on its page): its vault's mark goes with it.
let codeOf = null;

function codeSaved(reply) {
  if (reply.locked) return tr("2FA code saved to {0}. Approve it at next unlock.", reply.username);
  // Unlocked, the code is here too: shown on the login's page (or said, for a login the search found).
  const c = reply.totp?.code || "";
  const said = c && codeSite ? tr("Code: {0}.", c.length > 4 ? `${c.slice(0, Math.ceil(c.length / 2))} ${c.slice(Math.ceil(c.length / 2))}` : c) : "";
  return [tr("2FA code saved to {0}.", reply.username), reply.filledCode && tr("Filled on this page."), said].filter(Boolean).join(" ");
}

async function saveCode(username, button) {
  // The button's spinner where it has one; a picked row is just disabled.
  const spin = !!button?.querySelector(".spin");
  if (spin) busy(true, button); else if (button) button.disabled = true;
  const reply = await send({ type: "add-code", text: codeText, username, site: codeSite, mark: markOf(codeOf) });
  if (spin) busy(false, button); else if (button) button.disabled = false;
  if (reply.ok && codeSite) {
    // A login the search found has no page of its own here.
    page("home");
    return show($("status"), codeSaved(reply));
  }
  if (reply.ok) {
    page("account-page");
    // Unlocked it is in the vault: Get 2FA code gets it. Locked it waits for approval.
    if (current) current.hasCode = reply.locked ? null : true;
    if (reply.totp && !reply.locked) showCode(reply.totp);
    codeButtons();
    return show($("account-status"), codeSaved(reply));
  }
  if (reply.error === "pick") return pickCodeLogin(reply.usernames || []);
  if (reply.error === "no-code" && !codeText) {
    $("code-form").reset();
    $("code-form").hidden = false;
    $("code-pick").hidden = true;
    show($("code-status"), "");
    page("code-page");
    return $("code-key").focus();
  }
  const why = reply.error === "no-code" ? tr("That isn't a setup key.") : say(reply.error);
  if (!$("code-page").hidden && !$("code-form").hidden) return show($("code-status"), why, true);
  page("edit-page");
  show($("edit-status"), why, true);
}

// Several logins on this site: which one gets the code.
function pickCodeLogin(usernames) {
  $("code-logins").replaceChildren(...usernames.map((name) => {
    const b = document.createElement("button");
    b.className = "row";
    b.innerHTML = '<svg viewBox="0 0 24 24"><circle cx="12" cy="8" r="4"/><path d="M4 21c0-4 4-6 8-6s8 2 8 6"/></svg>';
    b.append(Object.assign(document.createElement("span"), { textContent: name || tr("(no username)") }));
    b.addEventListener("click", () => saveCode(name, b));
    return b;
  }));
  $("code-form").hidden = true;
  $("code-pick").hidden = false;
  page("code-page");
  $("code-logins").querySelector(".row")?.focus();
}

// Save 2FA code, from the login's page: onto that login.
// Save 2FA code, from the Edit page: onto the login being edited.
$("add-code").addEventListener("click", () => {
  show($("edit-status"), "");
  codeText = "";
  codeSite = editing?.site || "";
  codeOf = editing ?? current;
  saveCode(editing?.username ?? current?.username ?? "", $("add-code"));
});
$("code-back").addEventListener("click", () => page("edit-page"));
$("code-form").addEventListener("submit", async (e) => {
  e.preventDefault();
  codeText = $("code-key").value.trim();
  show($("code-status"), "");
  $("code-save").disabled = true;
  await saveCode(editing?.username ?? current?.username ?? "", null);
  $("code-save").disabled = false;
});
$("back").addEventListener("click", () => page("home"));
$("list-back").addEventListener("click", () => page("home"));
$("account-back").addEventListener("click", () => { hideCode(); page(fromList ? "list-page" : "home"); });
// This login again: a new approval, a fresh code, filled again. Get 2FA
// code does the same from its own button, for a code page.
async function getAgain(button) {
  hideCode();
  show($("account-status"), "");
  busy(true, button);
  const reply = await send({ type: "fill", username: current.username, index: current.index });
  busy(false, button);
  showAccount(reply);
}
$("account-get").addEventListener("click", () => getAgain($("account-get")));
$("account-code-get").addEventListener("click", () => getAgain($("account-code-get")));
$("ask-code").addEventListener("click", askOwner);

// Generate: a new password from the app (its generator and kept options),
// shown in the field and filled into the page's new-password fields (new
// and confirm) at once; `current` goes into a current-password field. A
// save fills the page again with what was saved.
// `fill` false: shown only (a login the search found may be another site's).
// `username`: Add's, for a sign-up form's username box.
// `opts`: where Generate's options go, once it is used: the number of
// words, Numbers, Special character (the app's kept options, changed here
// for the app's forms too) and a longest length for a site that limits it
// (this popup only). Each change makes a new password.
let genLongest = ""; // kept while the popup is open
async function generate(input, reveal, status, current = "", fill = true, username = "", opts = null, style = null) {
  const reply = await send({ type: "generate", current, fill, username, ...(style ? { style } : {}) });
  if (!reply?.ok) {
    show(status, reply?.error === "unrecognised request" ? tr("Update the Vulti app to generate passwords.") : say(reply?.error), true);
    return false;
  }
  input.value = reply.password;
  input.type = "text";
  eye(reveal, true);
  show(status, reply.filledNew ? tr("Filled on this page. Save to keep it.") : "");
  // An app from before the options says nothing of them: none are shown.
  if (opts && reply.style) genOptions(opts, reply.style, (next) => generate(input, reveal, status, current, fill, username, opts, next));
  return true;
}

function genOptions(box, style, again) {
  const words = Math.min(Math.max(Number(style.words) || 3, 2), 5);
  const now = () => {
    const longest = parseInt(genLongest, 10);
    return { words, digits: style.digits !== false, special: style.special !== false, ...(longest >= 8 ? { max: Math.min(longest, 64) } : {}) };
  };
  const el = (tag, props = {}, ...kids) => { const e = Object.assign(document.createElement(tag), props); e.append(...kids); return e; };
  const step = (text, label, to) => {
    const b = el("button", { type: "button", className: "word", textContent: text, disabled: to < 2 || to > 5 });
    b.setAttribute("aria-label", label);
    b.addEventListener("click", () => again({ ...now(), words: to }));
    return b;
  };
  const tick = (id, text, key) => {
    const c = el("input", { type: "checkbox", id: `${box.id}-${id}`, checked: style[key] !== false });
    c.addEventListener("change", () => again({ ...now(), [key]: c.checked }));
    return el("label", {}, c, text);
  };
  const longest = el("input", { type: "number", id: `${box.id}-longest`, min: 8, max: 64, placeholder: tr("any"), value: genLongest });
  longest.addEventListener("change", () => {
    const n = parseInt(longest.value, 10);
    genLongest = n >= 8 ? String(Math.min(n, 64)) : "";
    again(now());
  });
  box.replaceChildren(
    el("span", {}, step("−", tr("Fewer words"), words - 1), el("span", { id: `${box.id}-words`, textContent: trn(words, "{0} words") }), step("+", tr("More words"), words + 1)),
    tick("digits", tr("Numbers"), "digits"),
    tick("special", tr("Special character"), "special"),
    el("label", {}, tr("Longest"), longest)
  );
  box.hidden = false;
}

// What a save says once the page has the new password.
function filledText(saved, reply) {
  return reply.filledNew ? `${saved} ${tr("New password filled on this page.")}` : saved;
}

// The longest length, once set, goes with every Generate while the popup is open.
const genStyle = () => (parseInt(genLongest, 10) >= 8 ? { max: parseInt(genLongest, 10) } : null);
$("edit-gen").addEventListener("click", () => generate($("edit-pass"), $("edit-reveal"), $("edit-status"), editing?.password || "", !editing?.site, "", $("edit-gen-opts"), genStyle()));
let addGenerated = false;
$("add-gen").addEventListener("click", async () => {
  if (await generate($("add-pass"), $("reveal"), $("add-status"), "", true, $("add-user").value.trim(), $("add-gen-opts"), genStyle())) addGenerated = true;
});

$("edit-back").addEventListener("click", () => page(editing?.site ? "found-page" : "account-page"));
$("edit-reveal").addEventListener("click", () => {
  const p = $("edit-pass");
  const hidden = p.type === "password";
  p.type = hidden ? "text" : "password";
  eye($("edit-reveal"), hidden);
});
$("edit-form").addEventListener("submit", async (e) => {
  e.preventDefault();
  const newUsername = $("edit-user").value.trim();
  const password = $("edit-pass").value;
  const typedSite = $("edit-site").value.trim();
  const newSite = typedSite !== editing.shown ? typedSite : "";
  if (newUsername === editing.username && password === editing.password && !newSite) {
    show($("edit-status"), tr("Nothing changed"), true);
    return;
  }
  $("edit-save").disabled = true;
  show($("edit-status"), tr("Approve in Vulti…"));
  const reply = await send({ type: "edit", mark: markOf(editing), username: editing.username, newUsername, password,
    current: editing.password, fillPage: password !== editing.password || newUsername !== editing.username, site: editing.site || "", newSite });
  $("edit-save").disabled = false;
  if (reply.ok) {
    page("home");
    // An older app saves the rest and leaves the site.
    if (newSite && !reply.siteChanged) {
      return show($("status"), tr("Saved, but the site is still {0}. Update the Vulti app to change a site.", editing.shown), true);
    }
    const saved = reply.locked ? tr("Saved. Approve it at next unlock.") : tr("Saved.");
    // What went onto the page: the new username, the new password, or both.
    const pw = reply.filledNew && password !== editing.password;
    show($("status"), reply.filledUser ? `${saved} ${pw ? tr("New username and password filled on this page.") : tr("New username filled on this page.")}`
      : pw ? filledText(saved, reply) : saved);
  } else {
    show($("edit-status"), say(reply.error), true);
  }
});

$("reveal").addEventListener("click", () => {
  const p = $("add-pass");
  const hidden = p.type === "password";
  p.type = hidden ? "text" : "password";
  eye($("reveal"), hidden);
});

$("pending-save").addEventListener("click", async () => {
  // One save per press: a second one would find the login already saved
  // and answer "Nothing to save".
  $("pending-save").disabled = true;
  const reply = await send({ type: "save-pending" });
  $("pending-save").disabled = false;
  if (reply.ok) {
    $("pending").hidden = true;
    notice("");
    show($("status"), savedText(reply));
  } else {
    // Not saved (the user check was cancelled, the app is busy): the offer
    // stays, to press Save again. Gone only when there is nothing left.
    if (reply.error === "Nothing to save") $("pending").hidden = true;
    notice(say(reply.error));
  }
});

$("pending-dismiss").addEventListener("click", async () => {
  await send({ type: "dismiss-pending" });
  $("pending").hidden = true;
});

$("add-form").addEventListener("submit", async (e) => {
  e.preventDefault();
  $("add-save").disabled = true;
  const reply = await send({ type: "save", username: $("add-user").value.trim(), password: $("add-pass").value,
    fillPage: addGenerated });
  $("add-save").disabled = false;
  if (reply.ok) {
    addGenerated = false;
    $("add-form").reset();
    $("add-site").value = $("host").textContent;
    page("home");
    show($("status"), filledText(savedText(reply), reply));
  } else {
    show($("add-status"), say(reply.error), true);
  }
});

init();
