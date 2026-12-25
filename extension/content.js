// Vulti content script. Its jobs: "fast save" (notice when a login or
// sign-up form is submitted and hand the typed username/password to the
// background worker, which offers to save it), and telling the worker when
// password fields appear, for an agent's armed fill. It never receives credentials
// from Vulti; filling is injected separately by the background worker.

(() => {
  // In every frame (manifest all_frames): a sign-in form can be in a frame of
  // the site's own. The worker takes a frame's capture only when the frame
  // is on the tab's own host, and so with a frame's ask for an agent's
  // fill. Only the top frame says a page loaded.
  const top = window.top === window;

  // Fields in the page and in its open shadow roots (web components).
  const deep = (root, sel) => {
    const out = [...root.querySelectorAll(sel)];
    for (const el of root.querySelectorAll("*")) if (el.shadowRoot) out.push(...deep(el.shadowRoot, sel));
    return out;
  };

  // Each page says it loaded: the browser drops the toolbar button's "+"
  // when a tab loads, and the worker puts it back while a login captured
  // on this site still waits to be saved.
  try {
    if (top) chrome.runtime.sendMessage({ type: "page" });
  } catch {}

  const TEXTISH = 'input[type="text"], input[type="email"], input[type="tel"], input:not([type])';
  let lastSent = "";

  // A password box that is a card's CVV, typed or filled: never a login's
  // password. The signs are those of background.js cardInPage (keep the two
  // the same). A CVV's own names say it anywhere (a page that asks for a
  // saved card's CVV alone); "security code" and the like, which a sign-in
  // may also use, and the text around the box only beside a card number box.
  const wordsOf = (el) => `${[...(el.labels || [])].map((l) => l.textContent).join(" ")} ${el.getAttribute("aria-label") || ""} ${el.placeholder || ""} ${el.title || ""}`.toLowerCase();
  const nameOf = (el) => `${el.name || ""} ${el.id || ""}`.toLowerCase();
  const tokens = (el) => (el.getAttribute("autocomplete") || "").toLowerCase().split(/\s+/);
  const isCardNumber = (el) => tokens(el).includes("cc-number") || /card.?num|cc.?num|ccnumber|cardno/.test(nameOf(el)) ||
    /(credit |debit )?card (number|no\b)/.test(wordsOf(el));
  function isCvv(el) {
    if (tokens(el).includes("cc-csc") || /(^|[^a-z])(cvv|cvc|cvn|cvv2)([^a-z]|$)/.test(nameOf(el)) || /\b(cvv|cvc|cvn|cvv2)\b/.test(wordsOf(el))) return true;
    const number = deep(document, "input").find((i) => i !== el && i.type !== "hidden" && i.type !== "password" && isCardNumber(i));
    if (!number) return false;
    if (/(^|[^a-z])(csc|cid)([^a-z]|$)|card.?(security|verification)|card.?code|security.?code/.test(nameOf(el)) ||
      /\bcsc\b|security code|verification (number|code|value)/.test(wordsOf(el))) return true;
    const form = number.form;
    const boxes = deep(form || document, "input, select, textarea").filter((i) => i.type !== "hidden");
    if (!boxes.includes(el)) return false;
    let at = el;
    while (at.parentElement && at !== form && !boxes.some((i) => i !== el && at.parentElement.contains(i))) at = at.parentElement;
    const said = at === el ? "" : at.textContent.trim().replace(/\s+/g, " ").toLowerCase();
    return said.length <= 80 && /\b(cvv|cvc|cvn|csc|cvv2)\b|security code/.test(said);
  }

  function capture(scope) {
    const passwords = deep(scope, 'input[type="password"]').filter((p) => p.value && !isCvv(p));
    if (passwords.length === 0) return null;
    // Sign-up and change-password forms: prefer the new password.
    const pw =
      passwords.find((p) => p.autocomplete === "new-password") ||
      (passwords.length > 1 ? passwords[passwords.length - 1] : passwords[0]);
    const candidates = deep(scope, TEXTISH).filter((c) => c.value);
    const user =
      candidates.find((c) => /username|email/.test(c.autocomplete)) ||
      candidates.filter((c) => c.compareDocumentPosition(pw) & Node.DOCUMENT_POSITION_FOLLOWING).pop();
    return { username: user ? user.value.trim() : "", password: pw.value };
  }

  // An identifier-first sign-in's first step: a username sent with no
  // password box on the page yet. The worker keeps it for the password step.
  let lastIdentifier = "";
  function identifier(scope) {
    if (deep(document, 'input[type="password"]').length) return;
    // A card form is no sign-in: its number, in a "tel" box on many pages, is nobody's username.
    if (deep(scope, "input").some((i) => i.type !== "hidden" && (isCardNumber(i) || isCvv(i)))) return;
    const hint = (c) => `${c.name} ${c.id} ${c.placeholder} ${c.getAttribute("aria-label") || ""}`;
    const user = deep(scope, TEXTISH).find((c) => c.value.trim() &&
      (/username|email|tel/.test(c.autocomplete) || c.type === "email" || c.type === "tel" || /user|email|login|phone|mobile|account/i.test(hint(c))));
    if (!user || user.value.trim() === lastIdentifier) return;
    lastIdentifier = user.value.trim();
    try {
      chrome.runtime.sendMessage({ type: "identifier", username: lastIdentifier });
    } catch {}
  }

  function report(scope) {
    const found = capture(scope);
    if (!found) return identifier(scope);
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
  // sign-in field is on the page, the background worker asks the Vulti app
  // whether a fill is armed for this site; the app answers, the worker
  // fills. Nothing from the app reaches this script. Only fields that can
  // be typed in count (a form still hidden or drawing in does not), and a
  // username-first step counts too. Asked again when they change: forms
  // drawn later, shown from a menu, multi-step sign-ins. The app keeps the
  // arm until a password goes in.
  const usableField = (el) => {
    if (el.disabled || el.readOnly) return false;
    const r = el.getBoundingClientRect();
    const s = getComputedStyle(el);
    if (!(r.width > 0 && r.height > 0 && s.visibility !== "hidden" && s.display !== "none" && s.opacity !== "0")) return false;
    // Nor under something hidden or faded out (where the browser can tell).
    return !el.checkVisibility || el.checkVisibility({ opacityProperty: true, visibilityProperty: true });
  };
  // The page and its open shadow roots (web components), each watched once:
  // what changes inside a shadow root does not reach the page's observer.
  const watching = { childList: true, subtree: true, attributes: true,
    attributeFilter: ["open", "style", "class", "hidden", "disabled", "readonly", "type", "aria-hidden"] };
  let askTimer = null;
  const later = (ms) => () => { if (!askTimer) askTimer = setTimeout(askAgent, ms); };
  const observer = new MutationObserver(later(400));
  const watched = new WeakSet();
  const roots = (root, out = [root]) => {
    for (const el of root.querySelectorAll("*")) if (el.shadowRoot) { out.push(el.shadowRoot); roots(el.shadowRoot, out); }
    return out;
  };
  // Each field keeps a number while it lives: a form the page draws again
  // (the same boxes, new elements) is a change, and is asked for again.
  const numbers = new WeakMap();
  let lastNumber = 0;
  const numberOf = (el) => numbers.get(el) || (numbers.set(el, ++lastNumber), lastNumber);
  let agentFields = "";
  function askAgent() {
    askTimer = null;
    const all = roots(document);
    for (const r of all) {
      if (watched.has(r)) continue;
      watched.add(r);
      observer.observe(r === document ? document.documentElement : r, watching);
      // A field that fades or slides in changes no attribute when it ends.
      r.addEventListener("transitionend", later(100), true);
      r.addEventListener("animationend", later(100), true);
    }
    const find = (sel) => all.flatMap((r) => [...r.querySelectorAll(sel)]);
    const passwords = find('input[type="password"]').filter(usableField);
    // A username-first step: a username or email box alone in its form (not
    // a newsletter or search box, nor one among others), so not every page asks.
    // Boxes to type in; not buttons, pictures (a row of sign-in-with images) or ticks.
    const typed = 'input[type="password"], input[type="search"], input[type="number"], input[type="url"], ' + TEXTISH;
    const hint = (el) => `${el.name} ${el.id} ${el.placeholder} ${el.getAttribute("aria-label") || ""}`;
    const alone = (el) => {
      const scope = el.form || el.parentElement?.closest("form, [role=dialog], main, body") || el.getRootNode();
      if (/newsletter|subscri|search/i.test(`${hint(el)} ${el.form?.id || ""} ${el.form?.className || ""} ${el.form?.getAttribute("action") || ""}`)) return false;
      return [...scope.querySelectorAll(typed)].filter(usableField).length <= 2;
    };
    // The boxes the worker's fill takes for a username (background.js fillInPage).
    const named = (el) => /username|email|tel/.test(el.autocomplete) || el.type === "email" || el.type === "tel" ||
      /user|email|login|phone|mobile/i.test(hint(el));
    const users = passwords.length > 0 ? [] : find(TEXTISH).filter((el) => named(el) && usableField(el) && alone(el));
    const now = `${passwords.map(numberOf).join(",")}:${users.map(numberOf).join(",")}`;
    if (now === agentFields) return;
    agentFields = now;
    if (passwords.length === 0 && users.length === 0) return;
    try {
      chrome.runtime.sendMessage({ type: "agent-check" });
    } catch {}
  }
  askAgent();
  // A click into a sign-in box asks again: a fill armed after the box was
  // already on the page (the next step of a sign-in, drawn in place).
  let focusAsked = 0;
  document.addEventListener("focusin", (e) => {
    const target = e.composedPath?.()[0] || e.target;
    if (!target?.matches?.("input") || !usableField(target) || !agentFields || agentFields === ":") return;
    if (Date.now() - focusAsked < 2000) return;
    focusAsked = Date.now();
    try {
      chrome.runtime.sendMessage({ type: "agent-check" });
    } catch {}
  }, true);

  // Only events the browser raised: one a page dispatches itself must not
  // raise a save prompt with values the page chose.
  document.addEventListener("submit", (e) => e.isTrusted && report(e.target), true);

  // Many sites log in with a button click or Enter and no real form submit.
  document.addEventListener(
    "click",
    (e) => {
      if (!e.isTrusted) return;
      // The element clicked, inside a shadow root too (the event's target is its host there).
      // A link styled as a button signs in on many sites.
      const target = e.composedPath?.()[0] || e.target;
      const button = target.closest?.('button, input[type="submit"], [role="button"], a');
      if (button) report(button.form || button.closest("form") || document);
    },
    true
  );
  document.addEventListener(
    "keydown",
    (e) => {
      const target = e.composedPath?.()[0] || e.target;
      if (e.isTrusted && e.key === "Enter" && target.matches?.("input")) {
        report(target.form || document);
      }
    },
    true
  );
  // The worker's roll call: each frame answers for itself, so the worker
  // learns its id (a page the browser lets no extension script as a whole).
  chrome.runtime.onMessage.addListener((m) => {
    if (m?.type === "frames?") chrome.runtime.sendMessage({ type: "frame-here" }).catch(() => {});
  });
})();
