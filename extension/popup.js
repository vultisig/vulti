// The toolbar popup: Get (fill this page from Vulti) and Add (save a login
// for this site), the same words as the apps (APP-UI.md: Get, Add).
const $ = (id) => document.getElementById(id);
const send = (msg) => chrome.runtime.sendMessage(msg);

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
  return reply.locked === false ? "Saved." : "Saved. Joins the vault at next unlock.";
}

// background.js API: a worker started before the files changed answers with
// another number (or none), so the extension reloads and starts the new one.
const API = 12;

async function init() {
  const state = await send({ type: "state" });
  if (state?.api !== API) {
    notice("Vulti was updated. Open it again.");
    $("actions").hidden = true;
    chrome.runtime.reload();
    return;
  }
  if (state.host) {
    $("host").textContent = state.host;
    $("host").title = state.host;
    $("host").hidden = false;
    $("add-site").value = state.host;
    $("get-label").textContent = `Get: ${state.host}`;
  }
  if (state.app === "missing") {
    notice("The Vulti app isn't reachable. Open or install it, then try again.");
    $("actions").hidden = true;
    return;
  }
  // The search field works on any page: it never fills one.
  $("search-box").hidden = false;
  if (!state.host) {
    notice("Get and Add work on https pages only.");
    $("actions").hidden = true;
    return;
  }
  if (state.app === "dev") notice("Development build: logins are kept without biometric protection.");
  if (state.pending) {
    const who = state.pending.username;
    $("pending-for").textContent = who ? ` as ${who}` : "";
    $("pending").hidden = false;
  }
  // A payment form on the page: Fill card (the open vault's cards).
  $("fill-card").hidden = !state.cardForm;
  // Still on the site Vulti last filled in this tab: that login's card,
  // with its Get (a fresh approval shows the password and code again).
  if (state.last) {
    fromList = false;
    openAccountPage(state.last.username, -1, state.last.hasCode, state.last.ownerCode === true);
    // An ask still waiting (or just answered) for this tab: carry on with it.
    if (state.last.ownerCode === true) pollAsk();
  }
  // The keyboard shortcut, if the user kept one.
  const cmd = (await chrome.commands.getAll()).find((c) => c.name === "fill");
  if (cmd?.shortcut) {
    $("shortcut").replaceChildren("Get on any page: ", Object.assign(document.createElement("kbd"), { textContent: cmd.shortcut }));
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

function askStatus(text, error = false) { show($("account-status"), text, error); }

async function pollAsk() {
  clearTimeout(askTimer);
  const reply = await send({ type: "code-ask-status" });
  if (!reply.ok) { asking = false; askStatus(reply.error || "Failed", true); codeButtons(); return; }
  if (reply.state === "asking") {
    asking = true;
    askStatus("Asking the owner's devices…");
    codeButtons();
    askTimer = setTimeout(pollAsk, 1000);
    return;
  }
  asking = false;
  if (reply.state === "given") {
    showCode({ code: reply.code, remaining: reply.remaining });
    askStatus(reply.filledCode ? "Filled 2FA code" : "");
  } else if (reply.state === "declined") {
    askStatus("Declined.", true);
  } else if (reply.state === "ended") {
    askStatus("No answer. Ask the owner to open Vulti, then try again.", true);
  }
  codeButtons();
}

async function askOwner() {
  hideCode();
  busy(true, $("ask-code"));
  const reply = await send({ type: "code-ask", username: current?.username || "" });
  busy(false, $("ask-code"));
  if (!reply.ok) { askStatus(reply.error || "Failed", true); return; }
  asking = true;
  askStatus("Asking the owner's devices…");
  codeButtons();
  askTimer = setTimeout(pollAsk, 1000);
}

// A code that needs two devices (docs/SPEC.md 6.23): this Get sent the
// app's piece of it to the vault's other devices, where Show code joins it.
function showCodeElsewhere() {
  clearInterval(codeTimer);
  $("code-text").textContent = "Code ready on your other device";
  $("code-left").textContent = "";
  $("code-bar").style.width = "0%";
  $("code").classList.remove("expired");
  $("code").classList.add("elsewhere");
  $("code").hidden = false;
}

function showCode(totp) {
  clearInterval(codeTimer);
  const code = totp.code;
  const period = 30;
  const end = Date.now() + totp.remaining * 1000;
  $("code-text").textContent = code.length > 4 ? `${code.slice(0, Math.ceil(code.length / 2))} ${code.slice(Math.ceil(code.length / 2))}` : code;
  $("code-copy").textContent = "Copy";
  $("code-copy").disabled = false;
  $("code").classList.remove("expired", "elsewhere");
  $("code").hidden = false;
  const tick = () => {
    const left = Math.max(0, Math.ceil((end - Date.now()) / 1000));
    $("code-left").textContent = left ? `${left} s` : "";
    $("code-bar").style.width = `${(Math.min(left, period) / period) * 100}%`;
    if (!left) {
      clearInterval(codeTimer);
      $("code").classList.add("expired");
      $("code-copy").disabled = true;
      show($("account-status"), "Expired.");
      codeButtons();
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
  const parts = [reply.filledUser && "username", reply.filledPassword && "password", reply.filledCode && "2FA code"].filter(Boolean);
  if (!parts.length) return "";
  return `Filled ${parts.length > 1 ? `${parts.slice(0, -1).join(", ")} and ${parts.at(-1)}` : parts[0]}`;
}

// Copy, and say so on the button for a moment.
async function copy(text, button) {
  try {
    await navigator.clipboard.writeText(text);
  } catch {
    return;
  }
  button.textContent = "Copied";
  setTimeout(() => (button.textContent = "Copy"), 1500);
}

// After a fill: the login's own page, whatever the page took. What was
// filled, then the username, the password (hidden until Show) and the 2FA
// code, each with Copy.
let fromList = false;

function showAccount(reply) {
  $("account-busy").hidden = true;
  if (!reply.ok) {
    show($("account-status"), reply.error, true);
    return;
  }
  const line = filledLine(reply);
  $("account-filled").textContent = line || "Nothing to fill on this page";
  $("account-filled").classList.toggle("none", !line);
  $("account-filled").hidden = false;
  // The row's name stays the title; the login's own username fills the row below.
  if (typeof reply.username === "string" && reply.username) $("account-name").textContent = reply.username;
  $("d-user").textContent = reply.username || "(no username)";
  $("d-user-copy").hidden = !reply.username;
  $("d-user-copy").onclick = () => copy(reply.username, $("d-user-copy"));
  $("d-pass").textContent = "••••••••";
  $("d-pass").classList.add("masked");
  $("d-pass-show").textContent = "Show";
  $("d-pass-show").onclick = () => {
    const masked = $("d-pass").classList.toggle("masked");
    $("d-pass").textContent = masked ? "••••••••" : reply.password;
    $("d-pass-show").textContent = masked ? "Show" : "Hide";
  };
  $("d-pass-copy").onclick = () => copy(reply.password, $("d-pass-copy"));
  $("details").hidden = false;
  $("account-edit").hidden = false;
  $("account-edit").onclick = () => openEdit(reply.username || "", reply.password);
  if (reply.totp) showCode(reply.totp);
  else if (reply.codeElsewhere) showCodeElsewhere();
  if (current) {
    current.hasCode = !!reply.totp || !!reply.codeElsewhere || !!reply.ownerCode;
    current.ownerCode = !!reply.ownerCode;
  }
  codeButtons();
}

// The login on its page, by username and place in the site's list: its
// Get ("Get: github.com:jpthor") gets that login only.
let current = null;

function openAccountPage(title, index, hasCode = null, ownerCode = false) {
  hideCode();
  current = { username: title || "", index, hasCode, ownerCode };
  $("account-name").textContent = title || "(no username)";
  const host = $("host").textContent;
  $("account-get-label").textContent = title ? `Get: ${host}:${title}` : `Get: ${host}`;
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
function openEdit(username, password, site = "") {
  // `shown`: the login's site as the form opened; Site changed from it moves the login.
  editing = { username, password, site, shown: site || $("host").textContent };
  $("edit-site").value = editing.shown;
  $("edit-user").value = username;
  $("edit-pass").value = password;
  $("edit-pass").type = "password";
  $("edit-reveal").textContent = "Show";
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
    show($("status"), reply.error, true);
  } else if (reply.count === 0) {
    show($("status"), "None found");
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
        b.append(Object.assign(document.createElement("span"), { textContent: name || "(no username)" }));
        if (recent) {
          b.insertAdjacentHTML("beforeend",
            '<svg class="recent" viewBox="0 0 24 24" role="img" aria-label="Recent"><path d="M3 12a9 9 0 1 0 2.6-6.4L3 8"/><path d="M3 3v5h5"/><path d="M12 7v5l3 2"/></svg>');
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
        ? [heading("Recent"), ...recent.map((r) => row(r.name, r.index, true)), heading("All"), ...rest.map((r) => row(r.name, r.index, false))]
        : [...recent, ...rest].map((r) => row(r.name, r.index, r.recent)))
    );
    $("list-title").textContent = `${reply.usernames.length} logins`;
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
    return show($("status"), reply.error === "unrecognised request" ? "Update the Vulti app to search." : reply.error, true);
  }
  found = reply.logins || [];
  if (!found.length) return show($("status"), `None found for ${query}`);
  if (found.length === 1) return openFound(0);
  // Several: username, and the site under it.
  $("found-list").replaceChildren(...found.map((f, i) => {
    const b = document.createElement("button");
    b.className = "row";
    b.innerHTML = '<svg viewBox="0 0 24 24"><circle cx="12" cy="8" r="4"/><path d="M4 21c0-4 4-6 8-6s8 2 8 6"/></svg>';
    const two = Object.assign(document.createElement("span"), { className: "two" });
    two.append(document.createTextNode(f.username || "(no username)"), Object.assign(document.createElement("small"), { textContent: f.site }));
    b.append(two);
    b.insertAdjacentHTML("beforeend", '<svg class="chev" viewBox="0 0 24 24"><path d="M9 6l6 6-6 6"/></svg>');
    b.addEventListener("click", () => openFound(i));
    return b;
  }));
  $("found-title").textContent = `${found.length} logins`;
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
  $("f-user").textContent = f.username || "(no username)";
  $("f-user-copy").hidden = !f.username;
  $("f-user-copy").onclick = () => copy(f.username, $("f-user-copy"));
  $("f-pass").textContent = "••••••••";
  $("f-pass").classList.add("masked");
  $("f-pass-show").textContent = "Show";
  $("f-pass-show").onclick = () => {
    const masked = $("f-pass").classList.toggle("masked");
    $("f-pass").textContent = masked ? "••••••••" : f.password;
    $("f-pass-show").textContent = masked ? "Show" : "Hide";
  };
  $("f-pass-copy").onclick = () => copy(f.password, $("f-pass-copy"));
  // Edit, as on a login Get filled; not a shared login (its owner's to change).
  $("found-edit").hidden = f.shared === true;
  $("found-edit").onclick = () => openEdit(f.username || "", f.password, f.site);
  $("found-list").hidden = true;
  $("found-one").hidden = false;
  page("found-page");
}

$("found-back").addEventListener("click", () => {
  // From a login back to the list when there was one; otherwise home.
  if (found.length > 1 && $("found-list").hidden) {
    $("found-edit").hidden = true;
    $("found-title").textContent = `${found.length} logins`;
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
const cardName = (c) => `${(c.title || "").trim() || "Card"} ending ${c.number.slice(-4)}`;

function cardFilledText(reply) {
  const words = { number: "number", expiry: "expiry", month: "expiry", year: "expiry", cvv: "CVV", holder: "name" };
  const parts = [...new Set((reply.filled || []).map((k) => words[k]))];
  if (!parts.length) return "Nothing to fill on this page";
  return `Filled card ${parts.length > 1 ? `${parts.slice(0, -1).join(", ")} and ${parts.at(-1)}` : parts[0]}`;
}

async function fillCard(card, status) {
  const reply = await send({ type: "fill-card", card });
  if (!reply.ok) return show(status, reply.error, true);
  show(status, cardFilledText(reply), !(reply.filled || []).length);
}

$("fill-card").addEventListener("click", async () => {
  show($("status"), "");
  busy(true, $("fill-card"));
  const reply = await send({ type: "cards" });
  busy(false, $("fill-card"));
  if (!reply.ok) {
    return show($("status"), reply.error === "locked" ? "Unlock Vulti to fill a card." : reply.error, true);
  }
  const cards = (reply.cards || []).filter((c) => c.number);
  if (!cards.length) return show($("status"), "No cards in Vulti");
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

function codeSaved(reply) {
  return reply.locked
    ? `2FA code saved to ${reply.username}. Approve it at next unlock.`
    : `2FA code saved to ${reply.username}. It's open in Vulti and ready on your other device.`;
}

async function saveCode(username, button) {
  // The button's spinner where it has one; a picked row is just disabled.
  const spin = !!button?.querySelector(".spin");
  if (spin) busy(true, button); else if (button) button.disabled = true;
  const reply = await send({ type: "add-code", text: codeText, username, site: codeSite });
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
  const why = reply.error === "no-code" ? "That isn't a setup key." : reply.error;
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
    b.append(Object.assign(document.createElement("span"), { textContent: name || "(no username)" }));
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
async function generate(input, reveal, status, current = "", fill = true) {
  const reply = await send({ type: "generate", current, fill });
  if (!reply?.ok) {
    show(status, reply?.error === "unrecognised request" ? "Update the Vulti app to generate passwords." : reply?.error, true);
    return false;
  }
  input.value = reply.password;
  input.type = "text";
  reveal.textContent = "Hide";
  show(status, reply.filledNew ? "Filled on this page. Save to keep it." : "");
  return true;
}

// What a save says once the page has the new password.
function filledText(saved, reply) {
  return reply.filledNew ? `${saved} New password filled on this page.` : saved;
}

$("edit-gen").addEventListener("click", () => generate($("edit-pass"), $("edit-reveal"), $("edit-status"), editing?.password || "", !editing?.site));
let addGenerated = false;
$("add-gen").addEventListener("click", async () => {
  if (await generate($("add-pass"), $("reveal"), $("add-status"))) addGenerated = true;
});

$("edit-back").addEventListener("click", () => page(editing?.site ? "found-page" : "account-page"));
$("edit-reveal").addEventListener("click", () => {
  const p = $("edit-pass");
  const hidden = p.type === "password";
  p.type = hidden ? "text" : "password";
  $("edit-reveal").textContent = hidden ? "Hide" : "Show";
});
$("edit-form").addEventListener("submit", async (e) => {
  e.preventDefault();
  const newUsername = $("edit-user").value.trim();
  const password = $("edit-pass").value;
  const typedSite = $("edit-site").value.trim();
  const newSite = typedSite !== editing.shown ? typedSite : "";
  if (newUsername === editing.username && password === editing.password && !newSite) {
    show($("edit-status"), "Nothing changed", true);
    return;
  }
  $("edit-save").disabled = true;
  show($("edit-status"), "Approve in Vulti…");
  const reply = await send({ type: "edit", username: editing.username, newUsername, password,
    current: editing.password, fillPage: password !== editing.password, site: editing.site || "", newSite });
  $("edit-save").disabled = false;
  if (reply.ok) {
    page("home");
    // An older app saves the rest and leaves the site.
    if (newSite && !reply.siteChanged) {
      return show($("status"), `Saved, but the site is still ${editing.shown}. Update the Vulti app to change a site.`, true);
    }
    show($("status"), filledText(reply.locked ? "Saved. Approve it at next unlock." : "Saved.", reply));
  } else {
    show($("edit-status"), reply.error, true);
  }
});

$("reveal").addEventListener("click", () => {
  const p = $("add-pass");
  const hidden = p.type === "password";
  p.type = hidden ? "text" : "password";
  $("reveal").textContent = hidden ? "Hide" : "Show";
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
    notice(reply.error);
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
    show($("add-status"), reply.error, true);
  }
});

init();
