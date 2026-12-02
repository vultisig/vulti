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
  for (const p of ["home", "add-page", "list-page", "account-page"]) $(p).hidden = p !== name;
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
const API = 3;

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
  }
  if (!state.host) {
    notice("Vulti works on https pages only.");
    $("actions").hidden = true;
    return;
  }
  if (state.app === "missing") {
    notice("The Vulti app isn't reachable. Open or install it, then try again.");
    $("actions").hidden = true;
    return;
  }
  if (state.app === "dev") notice("Development build: logins are kept without biometric protection.");
  if (state.pending) {
    const who = state.pending.username;
    $("pending-for").textContent = who ? ` as ${who}` : "";
    $("pending").hidden = false;
  }
  // The keyboard shortcut, if the user kept one.
  const cmd = (await chrome.commands.getAll()).find((c) => c.name === "fill");
  if (cmd?.shortcut) {
    $("shortcut").replaceChildren("Get on any page: ", Object.assign(document.createElement("kbd"), { textContent: cmd.shortcut }));
    $("shortcut").hidden = false;
  }
}

function busy(on) {
  const b = $("get");
  b.disabled = on;
  b.replaceChildren(
    ...(on
      ? [Object.assign(document.createElement("span"), { className: "spin" })]
      : [$("get-icon").content.cloneNode(true), Object.assign(document.createElement("span"), { textContent: "Get" })])
  );
}

// The login's 2FA code, when no field on the page took it: grouped for
// reading (123 456), with Copy and the seconds it has left.
let codeTimer = null;

function hideCode() {
  clearInterval(codeTimer);
  $("code").hidden = true;
}

function showCode(totp) {
  clearInterval(codeTimer);
  const code = totp.code;
  const period = 30;
  const end = Date.now() + totp.remaining * 1000;
  $("code-text").textContent = code.length > 4 ? `${code.slice(0, Math.ceil(code.length / 2))} ${code.slice(Math.ceil(code.length / 2))}` : code;
  $("code-copy").textContent = "Copy";
  $("code-copy").disabled = false;
  $("code").classList.remove("expired");
  $("code").hidden = false;
  const tick = () => {
    const left = Math.max(0, Math.ceil((end - Date.now()) / 1000));
    $("code-left").textContent = left ? `${left} s` : "";
    $("code-bar").style.width = `${(Math.min(left, period) / period) * 100}%`;
    if (!left) {
      clearInterval(codeTimer);
      $("code").classList.add("expired");
      $("code-copy").disabled = true;
      show($("account-status"), "Expired. Press Get again.");
      $("account-again").hidden = false;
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
    $("account-again").hidden = false;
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
  if (reply.totp) showCode(reply.totp);
}

function openAccountPage(title) {
  hideCode();
  $("account-name").textContent = title || "(no username)";
  show($("account-status"), "");
  $("account-filled").hidden = true;
  $("details").hidden = true;
  $("account-again").hidden = true;
  page("account-page");
}

// A login picked from the list: filled, then shown on its own page.
async function openAccount(name, index) {
  fromList = true;
  openAccountPage(name);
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
    openAccountPage(reply.username);
    showAccount(reply);
  } else {
    // Several logins: a page of them; the popup only ever sees the usernames.
    $("logins").replaceChildren(
      ...reply.usernames.map((name, index) => {
        const b = document.createElement("button");
        b.className = "row";
        b.innerHTML = '<svg viewBox="0 0 24 24"><circle cx="12" cy="8" r="4"/><path d="M4 21c0-4 4-6 8-6s8 2 8 6"/></svg>';
        b.append(Object.assign(document.createElement("span"), { textContent: name || "(no username)" }));
        b.insertAdjacentHTML("beforeend", '<svg class="chev" viewBox="0 0 24 24"><path d="M9 6l6 6-6 6"/></svg>');
        b.addEventListener("click", () => openAccount(name, index));
        return b;
      })
    );
    $("list-title").textContent = `${reply.usernames.length} logins`;
    page("list-page");
    $("logins").querySelector(".row")?.focus();
  }
});

$("add").addEventListener("click", () => page("add-page"));
$("back").addEventListener("click", () => page("home"));
$("list-back").addEventListener("click", () => page("home"));
$("account-back").addEventListener("click", () => { hideCode(); page(fromList ? "list-page" : "home"); });
// After a refusal or an expired code: Get from the start (a new approval, a fresh code).
$("account-again").addEventListener("click", () => { hideCode(); page("home"); $("get").click(); });

$("reveal").addEventListener("click", () => {
  const p = $("add-pass");
  const hidden = p.type === "password";
  p.type = hidden ? "text" : "password";
  $("reveal").textContent = hidden ? "Hide" : "Show";
});

$("pending-save").addEventListener("click", async () => {
  const reply = await send({ type: "save-pending" });
  $("pending").hidden = true;
  if (reply.ok) show($("status"), savedText(reply));
  else notice(reply.error);
});

$("pending-dismiss").addEventListener("click", async () => {
  await send({ type: "dismiss-pending" });
  $("pending").hidden = true;
});

$("add-form").addEventListener("submit", async (e) => {
  e.preventDefault();
  $("add-save").disabled = true;
  const reply = await send({ type: "save", username: $("add-user").value.trim(), password: $("add-pass").value });
  $("add-save").disabled = false;
  if (reply.ok) {
    $("add-form").reset();
    $("add-site").value = $("host").textContent;
    page("home");
    show($("status"), savedText(reply));
  } else {
    show($("add-status"), reply.error, true);
  }
});

init();
