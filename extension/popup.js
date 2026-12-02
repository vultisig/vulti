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

function page(add) {
  $("home").hidden = add;
  $("add-page").hidden = !add;
  if (add) {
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

async function init() {
  const state = await send({ type: "state" });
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

function afterFill(reply) {
  if (!reply.ok) {
    show($("status"), reply.error, true);
  } else if (!reply.filledPassword && !reply.filledUser) {
    show($("status"), "No sign-in fields on this page.");
  } else {
    window.close();
  }
}

$("get").addEventListener("click", async () => {
  show($("status"), "");
  $("logins").hidden = true;
  $("logins").replaceChildren($("logins").firstElementChild);
  busy(true);
  const reply = await send({ type: "fill" });
  busy(false);
  if (!reply.ok) {
    show($("status"), reply.error, true);
  } else if (reply.count === 0) {
    show($("status"), "None found");
  } else if (reply.count === 1) {
    afterFill(reply);
  } else {
    // Several logins: the popup only ever sees the usernames.
    for (const name of reply.usernames) {
      const b = document.createElement("button");
      b.className = "row";
      b.innerHTML = '<svg viewBox="0 0 24 24"><circle cx="12" cy="8" r="4"/><path d="M4 21c0-4 4-6 8-6s8 2 8 6"/></svg>';
      b.append(Object.assign(document.createElement("span"), { textContent: name || "(no username)" }));
      b.addEventListener("click", async () => afterFill(await send({ type: "fill-choice", username: name })));
      $("logins").append(b);
    }
    $("logins").hidden = false;
    $("logins").querySelector(".row")?.focus();
  }
});

$("add").addEventListener("click", () => page(true));
$("back").addEventListener("click", () => page(false));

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
    page(false);
    show($("status"), savedText(reply));
  } else {
    show($("add-status"), reply.error, true);
  }
});

init();
