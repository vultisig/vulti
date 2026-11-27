// Vulti content script. Its only job is "fast save": notice when a login or
// sign-up form is submitted and hand the typed username/password to the
// background worker, which offers to save it. It never receives credentials
// from Vulti; filling is injected separately by the background worker.

(() => {
  if (window.top !== window) return;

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

  document.addEventListener("submit", (e) => report(e.target), true);

  // Many sites log in with a button click or Enter and no real form submit.
  document.addEventListener(
    "click",
    (e) => {
      const button = e.target.closest?.('button, input[type="submit"], [role="button"]');
      if (button) report(button.form || button.closest("form") || document);
    },
    true
  );
  document.addEventListener(
    "keydown",
    (e) => {
      if (e.key === "Enter" && e.target.matches?.("input")) {
        report(e.target.form || document);
      }
    },
    true
  );
})();
