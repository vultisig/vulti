const $ = (id) => document.getElementById(id);
const send = (msg) => chrome.runtime.sendMessage(msg);

function notice(text) {
  $("notice-text").textContent = text;
  $("notice").hidden = !text;
}

async function init() {
  const state = await send({ type: "state" });
  $("host").textContent = state.host || "";
  if (!state.host) {
    notice("Vulti only works on https pages.");
    $("fill").hidden = $("add").hidden = true;
    return;
  }
  if (state.app === "missing") {
    notice("The Vulti app isn't reachable. Install it, then reopen this popup.");
    $("fill").hidden = $("add").hidden = true;
    return;
  }
  if (state.app === "dev") {
    notice("Development host: logins are stored without biometric protection.");
  }
  if (state.pending) {
    $("pending-user").textContent = state.pending.username || "(no username)";
    $("pending").hidden = false;
  }
}

// The apps answer `locked: false` when the save went straight into an open
// vault; a locked save, or the dev host (no `locked`), joins at next unlock
// (APP-UI.md: Add).
function savedText(reply) {
  return reply.locked === false ? "Saved." : "Saved. Joins the vault at next unlock.";
}

function afterFill(reply) {
  if (!reply.ok) {
    $("fill-status").textContent = reply.error;
  } else if (!reply.filledPassword && !reply.filledUser) {
    $("fill-status").textContent = "No login fields found on this page.";
  } else {
    window.close();
  }
}

$("fill-find").addEventListener("click", async () => {
  $("fill-find").disabled = true;
  $("fill-status").textContent = "";
  $("logins").replaceChildren();
  const reply = await send({ type: "fill" });
  $("fill-find").disabled = false;
  if (!reply.ok) {
    $("fill-status").textContent = reply.error;
  } else if (reply.count === 0) {
    $("fill-status").textContent = "None found";
  } else if (reply.count === 1) {
    afterFill(reply);
  } else {
    // Several logins: the popup only ever sees the usernames.
    $("logins").replaceChildren(
      ...reply.usernames.map((name) => {
        const b = document.createElement("button");
        b.className = "login";
        b.textContent = name || "(no username)";
        b.addEventListener("click", async () => afterFill(await send({ type: "fill-choice", username: name })));
        return b;
      })
    );
  }
});

$("pending-save").addEventListener("click", async () => {
  const reply = await send({ type: "save-pending" });
  if (reply.ok) {
    $("pending").hidden = true;
    notice(savedText(reply));
  } else {
    notice(reply.error);
  }
});

$("pending-dismiss").addEventListener("click", async () => {
  await send({ type: "dismiss-pending" });
  $("pending").hidden = true;
});

$("add-form").addEventListener("submit", async (e) => {
  e.preventDefault();
  const reply = await send({ type: "save", username: $("add-user").value.trim(), password: $("add-pass").value });
  if (reply.ok) {
    $("add-form").reset();
    $("add-status").textContent = savedText(reply);
  } else {
    $("add-status").textContent = reply.error;
  }
});

init();
