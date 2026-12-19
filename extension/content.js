// Vulti content script. Its jobs: "fast save" (notice when a login or
// sign-up form is submitted and hand the typed username/password to the
// background worker, which offers to save it), and telling the worker when
// password fields appear, for an agent's armed fill. It never receives credentials
// from Vulti; filling is injected separately by the background worker.

(() => {
  if (window.top !== window) return;

  // Each page says it loaded: the browser drops the toolbar button's "+"
  // when a tab loads, and the worker puts it back while a login captured
  // on this site still waits to be saved.
  try {
    chrome.runtime.sendMessage({ type: "page" });
  } catch {}

  const TEXTISH = 'input[type="text"], input[type="email"], input[type="tel"], input:not([type])';
  let lastSent = "";

  function capture(scope) {
    const passwords = [...scope.querySelectorAll('input[type="password"]')].filter((p) => p.value);
    if (passwords.length === 0) return null;
    // Sign-up and change-password forms: prefer the new password.
    const pw =
      passwords.find((p) => p.autocomplete === "new-password") ||
      (passwords.length > 1 ? passwords[passwords.length - 1] : passwords[0]);
    const candidates = [...scope.querySelectorAll(TEXTISH)].filter((c) => c.value);
    const user =
      candidates.find((c) => /username|email/.test(c.autocomplete)) ||
      candidates.filter((c) => c.compareDocumentPosition(pw) & Node.DOCUMENT_POSITION_FOLLOWING).pop();
    return { username: user ? user.value.trim() : "", password: pw.value };
  }

  function report(scope) {
    const found = capture(scope);
    if (!found) return;
    const fingerprint = `${found.username}\n${found.password}`;
    if (fingerprint === lastSent) return;
    lastSent = fingerprint;
    try {
      chrome.runtime.sendMessage({ type: "submitted", ...found });
    } catch {
      // Extension was reloaded; this page's script is orphaned.
    }
  }

  // An agent changing this site's password (docs/SPEC.md 6.22): when a
  // password field is on the page, the background worker asks the Vulti app
  // whether a fill is armed for this site; the app answers, the worker
  // fills. Nothing from the app reaches this script. Asked again when the
  // number of password fields changes (forms drawn later, multi-step sign-ins).
  let passwordFields = 0;
  let askTimer = null;
  function askAgent() {
    askTimer = null;
    const n = document.querySelectorAll('input[type="password"]').length;
    if (n === passwordFields) return;
    passwordFields = n;
    if (n === 0) return;
    try {
      chrome.runtime.sendMessage({ type: "agent-check" });
    } catch {}
  }
  askAgent();
  new MutationObserver(() => {
    if (!askTimer) askTimer = setTimeout(askAgent, 400);
  }).observe(document.documentElement, { childList: true, subtree: true });

  // Only events the browser raised: one a page dispatches itself must not
  // raise a save prompt with values the page chose.
  document.addEventListener("submit", (e) => e.isTrusted && report(e.target), true);

  // Many sites log in with a button click or Enter and no real form submit.
  document.addEventListener(
    "click",
    (e) => {
      if (!e.isTrusted) return;
      const button = e.target.closest?.('button, input[type="submit"], [role="button"]');
      if (button) report(button.form || button.closest("form") || document);
    },
    true
  );
  document.addEventListener(
    "keydown",
    (e) => {
      if (e.isTrusted && e.key === "Enter" && e.target.matches?.("input")) {
        report(e.target.form || document);
      }
    },
    true
  );
})();
