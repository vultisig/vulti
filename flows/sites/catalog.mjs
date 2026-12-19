// The fake sites: 100+ variants of the sign-in, sign-up, change-password,
// reset-password, 2FA and checkout pages that real sites have. Each variant
// is data; server.mjs renders it and plays the site's side (accounts,
// sessions, TOTP, an outbox for emailed codes and reset links), and
// drivers/sites.mjs walks it in a real browser with the extension's own
// page scripts.
//
// Every variant has its own host, <id>.vulti.test, so cross-site frames and
// a tab moving to another site are real.
//
// `expect` is what a good password manager should do on the page, not what
// Vulti does today. Where Vulti falls short on purpose or for now, `gap`
// says so: the driver reports it as a known gap instead of a failure, and
// it fails only if the gap is gone (so the note gets removed).

export const ACCOUNT = { username: "ana@example.com", phone: "5550101", password: "Correct-Horse-1" };
export const NEW_PASSWORD = "Fresh-Battery-22";
export const TOTP_SECRET = "JBSWY3DPEHPK3PXP"; // base32
export const BACKUP_CODE = "8461-2203";
export const CARD = { number: "4111111111111111", expiry: "08/29", cvv: "737", holder: "Ana Example" };

const variants = [];
let n = 0;
function add(v) {
  n += 1;
  const id = v.id || `s${String(n).padStart(3, "0")}`;
  variants.push({ id, host: `${id}.vulti.test`, scheme: "https", extras: [], ...v, id });
}

// ------------------------------------------------------------------ sign-in pages

// How the username box looks. `fillable`: a good manager finds it.
const USER_STYLES = {
  "ac-username": { html: '<input type="text" name="username" autocomplete="username">', label: "autocomplete=username" },
  "email": { html: '<input type="email" name="email">', label: "type=email, no hints" },
  "login-name": { html: '<input type="text" name="login">', label: 'name="login"' },
  "j_username": { html: '<input id="j_username" name="j_username">', label: "Java-style j_username, no type" },
  "placeholder": { html: '<input type="text" placeholder="Email or phone">', label: "placeholder only, no name or id" },
  "tel": { html: '<input type="tel" name="phone" autocomplete="tel">', label: "phone number", phone: true },
};

// How the page is put together.
const LAYOUTS = {
  classic: "username and password in one form",
  idfirst: "identifier first: username page, then password page",
  reveal: "identifier first on one page: the password box appears after Next",
  modal: "a Sign in button opens a dialog with the form",
  spa: "the form is drawn by script after the page loads",
  iframe: "the form is in a same-site frame",
  xframe: "the form is in a frame from another site (an SSO widget)",
  shadow: "the form is inside a web component's shadow root",
};

// How the user sends it.
const SUBMITS = {
  form: "a real form submit button",
  fetch: "a button outside any form; the page posts with fetch",
  enter: "no button: Enter in the password box",
  role: 'a <div role="button">',
  link: "an <a> styled as a button",
};

const layoutGap = {
  iframe: { fill: "Vulti fills only the top frame of the tab (frameIds [0])", capture: "content.js runs in the top frame only (all_frames: false)" },
  xframe: { fill: "Vulti fills only the top frame of the tab (by design: a frame from another site could be anyone)",
            capture: "content.js runs in the top frame only (all_frames: false)" },
  shadow: { fill: "fillInPage searches document only, not shadow roots", capture: "content.js does not see inputs inside shadow roots" },
};

const users = Object.keys(USER_STYLES);
const submits = Object.keys(SUBMITS);
let k = 0;
for (const layout of Object.keys(LAYOUTS)) {
  for (const user of users) {
    const submit = submits[k++ % submits.length];
    const gap = { ...(layoutGap[layout] || {}) };
    if (submit === "link") gap.capture = gap.capture || "content.js notices clicks on buttons and role=button, not on a plain <a>";
    if (user === "placeholder" && (layout === "idfirst" || layout === "reveal")) {
      gap.fill = gap.fill || "a username page with no name, id or autocomplete hint is not recognised";
    }
    if (layout === "idfirst") gap.capture = gap.capture || "the password page has no username field: Save is offered without a username";
    add({
      kind: "login", layout, user, submit, twofa: "none",
      title: `Sign in: ${LAYOUTS[layout]}; ${USER_STYLES[user].label}; ${SUBMITS[submit]}`,
      gap: Object.keys(gap).length ? gap : undefined,
      expect: { signedIn: !(gap.fill), fill: !(gap.fill), capture: !(gap.capture) },
    });
  }
}

// ------------------------------------------------------------------ 2FA

const TWOFA = {
  "totp-ac": "a TOTP page with autocomplete=one-time-code",
  "totp-name": 'a TOTP page with name="otp", no autocomplete',
  "totp-verify": 'a TOTP field labelled "Verification code", inputmode=numeric',
  "split6": "six one-digit boxes",
  "totp8": "an 8-digit TOTP",
  "same-page": "the code box on the password page",
  "email": "a code emailed to the user (Vulti cannot know it)",
  "sms": "a code texted to the user (Vulti cannot know it)",
  "backup": "a backup code instead of the app",
  "remember": "a TOTP page with 'Trust this device' ticked",
};
for (const twofa of Object.keys(TWOFA)) {
  for (const layout of ["classic", "idfirst", "spa"]) {
    if (twofa === "same-page" && layout !== "classic") continue;
    const vulti = !["email", "sms", "backup"].includes(twofa);
    add({
      kind: "login", layout, user: "ac-username", submit: "form", twofa,
      title: `2FA: ${TWOFA[twofa]} (after a ${LAYOUTS[layout]} sign-in)`,
      gap: layout === "idfirst" ? { capture: "the password page has no username field: Save is offered without a username" } : undefined,
      expect: { signedIn: true, fill: true, code: vulti, capture: layout !== "idfirst" },
    });
  }
}

// ------------------------------------------------------------------ odd sign-in pages

const ODD = [
  ["honeypot", "a hidden decoy password box before the real one (bots fill it)", {}],
  ["show-toggle", "a show-password eye that turns the box into type=text", {}],
  ["disabled-submit", "Sign in stays disabled until both boxes have input events", {}],
  ["react", "React-style boxes: the page reads values only from its own input handlers", {}],
  ["mask-user", "the username box reformats what is typed (lower-cases, trims)", {}],
  ["readonly-user", "the username is shown read-only (re-authenticate)", {}],
  ["two-accounts", "an account chooser: pick one of two remembered accounts, then the password", {}],
  ["remember-me", "a Remember me box next to Sign in", {}],
  ["wrong-first", "the first password is wrong (an old one); the second is right", {}],
  ["lockout", "three wrong passwords lock the account for this test", {}],
  ["captcha", "a CAPTCHA box beside the password (left to the user)", {}],
  ["session-expired", "a 'session expired, sign in again' banner over the form", {}],
  ["sso-redirect", "Sign in sends the browser to another site (sso) and back", {}],
  ["new-password-ac", "the sign-in password box is wrongly marked autocomplete=new-password", {}],
  ["many-forms", "a newsletter form with an email box above the sign-in form", {}],
  ["autofocus-search", "a search box with focus at the top of the page", {}],
];
for (const [extra, title, opts] of ODD) {
  add({
    kind: "login", layout: "classic", user: "ac-username", submit: "form", twofa: "none", extras: [extra],
    title: `Sign in: ${title}`, gap: opts.gap,
    expect: { signedIn: extra !== "lockout", locked: extra === "lockout", fill: true, capture: !(opts.gap && opts.gap.capture) },
  });
}

// ------------------------------------------------------------------ the extension's own rules

add({ kind: "login", layout: "classic", user: "ac-username", submit: "form", twofa: "none", scheme: "http",
  title: "Sign in on plain http (not localhost): Vulti must refuse", expect: { refused: true } });
add({ kind: "moved", layout: "classic", user: "ac-username", submit: "form", twofa: "none",
  title: "The tab went to another site before the fill ran: nothing filled", expect: { refused: true } });
add({ kind: "code-only", layout: "classic", user: "ac-username", submit: "form", twofa: "same-page",
  title: "A member's code from the owner: only the code box is filled (docs/SPEC.md 6.30)", expect: { codeOnly: true } });

// ------------------------------------------------------------------ sign-up

const SIGNUP = [
  ["ac", "new-password and confirm, autocomplete=new-password"],
  ["labels", "Password / Repeat password, no autocomplete"],
  ["single", "one new-password box, no confirm"],
  ["rules", "password rules shown; the generated password must pass them"],
  ["email-verify", "sign-up, then a code emailed to confirm the address"],
  ["spa", "a sign-up drawn by script"],
];
for (const [style, title] of SIGNUP) {
  add({ kind: "signup", style, title: `Sign up: ${title}`, expect: { created: true, capture: true } });
}

// ------------------------------------------------------------------ change password

const CHANGE = [
  ["ac", "current / new / confirm with autocomplete"],
  ["labels", "Old password / New password / Confirm new password, no autocomplete"],
  ["order", "three unlabelled password boxes: current, new, confirm"],
  ["no-confirm", "current and new only"],
  ["with-2fa", "the change asks for a TOTP code too"],
  ["wrong-current", "the current password Vulti has is out of date: the site refuses"],
];
for (const [style, title] of CHANGE) {
  add({ kind: "change", style, title: `Change password: ${title}`,
    expect: { changed: style !== "wrong-current", refusedByPage: style === "wrong-current" } });
}

// ------------------------------------------------------------------ reset password

const RESET = [
  ["link", "Forgot password: email, then a link, then new + confirm"],
  ["code", "Forgot password: email, then a 6-digit code, then new + confirm"],
  ["link-single", "the reset page has one new-password box"],
  ["expired", "the reset link has expired: the page says so"],
  ["link-2fa", "the reset asks for the TOTP code before the new password"],
  ["used-twice", "the reset link is opened a second time after use"],
];
for (const [style, title] of RESET) {
  add({ kind: "reset", style, title: `Reset password: ${title}`,
    expect: { reset: !["expired", "used-twice"].includes(style), refusedByPage: ["expired", "used-twice"].includes(style) } });
}

// ------------------------------------------------------------------ 2FA setup (Save 2FA code)

const SETUP = [
  ["qr", "a QR code and the key in text"],
  ["qr-only", "a QR code alone"],
  ["key-only", "the setup key in text alone, grouped in fours"],
  ["qr-small", "a small QR code beside a large logo"],
];
for (const [style, title] of SETUP) {
  add({ kind: "otp-setup", style, title: `Turn on 2FA: ${title}`,
    gap: style === "key-only" ? { qr: "Save 2FA code reads pictures; a key in text must be typed into the popup" } : undefined,
    expect: { qrFound: style !== "key-only", enabled: true } });
}

// ------------------------------------------------------------------ checkout (Fill card)

const CHECKOUT = [
  ["ac", "autocomplete cc-number, cc-exp, cc-csc, cc-name"],
  ["split-select", "expiry as month and year lists"],
  ["split-text", "expiry as MM and YY boxes"],
  ["yyyy", "one expiry box asking MM/YYYY"],
  ["names", "no autocomplete: cardnumber, exp-date, cvc, cardholder"],
  ["frame-same", "the card fields in a same-site frame"],
  ["frame-psp", "the card fields in a payment provider's frame (another site)"],
  ["no-holder", "no cardholder box"],
  ["year-4-select", "year list with four-digit years"],
  ["amex", "a 4-digit CVV box (maxlength 4)"],
];
for (const [style, title] of CHECKOUT) {
  add({ kind: "checkout", style, title: `Checkout: ${title}`,
    gap: style === "frame-psp" ? { fill: "card fields in another site's frame are left alone (Vulti fills the tab's own site's frames)" } : undefined,
    expect: { paid: style !== "frame-psp" } });
}

export const SITES = variants;
export const SITE_BY_ID = Object.fromEntries(variants.map((v) => [v.id, v]));
export const SITE_BY_HOST = Object.fromEntries(variants.map((v) => [v.host, v]));
export { USER_STYLES, LAYOUTS, SUBMITS, TWOFA };
