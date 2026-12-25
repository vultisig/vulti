// The fake sites: 100+ variants of the sign-in, sign-up, change-password,
// reset-password, 2FA and checkout pages that real sites have. Each variant
// is data; server.mjs renders it and plays the site's side (accounts,
// sessions, TOTP, an outbox for emailed codes and reset links), and
// drivers/sites.mjs walks it in a real browser with the extension loaded,
// driven through its popup, and a fake Vulti app (drivers/fakeapp.mjs) with
// a second device that sends or declines codes.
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
  subframe: "the form is in a frame on another host of the same site (id.<site>)",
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

// Known shortfalls by layout: none left (frames of the page's own host, shadow
// roots, link submits and identifier-first saves are handled). A frame from
// another host is not filled with the tab's login, by design: see the expect
// of xframe and subframe below.
const layoutGap = {};

const users = Object.keys(USER_STYLES);
const submits = Object.keys(SUBMITS);
let k = 0;
// Not "subframe" in every style: one site below, and an agent's fill (further below).
for (const layout of Object.keys(LAYOUTS).filter((l) => l !== "subframe")) {
  for (const user of users) {
    const submit = submits[k++ % submits.length];
    const gap = { ...(layoutGap[layout] || {}) };
    add({
      kind: "login", layout, user, submit, twofa: "none",
      title: `Sign in: ${LAYOUTS[layout]}; ${USER_STYLES[user].label}; ${SUBMITS[submit]}`,
      gap: Object.keys(gap).length ? gap : undefined,
      // expect is what a good manager should do; gap records where Vulti still falls short.
      // A frame from another site (an SSO widget): the tab's login never goes in.
      expect: layout === "xframe" ? { fill: false, crossSite: true } : { signedIn: true, fill: true, capture: true },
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
      expect: { signedIn: true, fill: true, code: vulti, capture: true },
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
  ["captcha-widget", "a tick-box CAPTCHA widget (left to the user: nothing is sent before it is solved)", {}],
  ["button-outside", "the Log in button stands outside the form, whose own submit goes nowhere", {}],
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

// ------------------------------------------------------------------ codes from another device, and a choice of logins

// The login's code is not on this device: the fake app's other device
// sends it (or declines). docs/SPEC.md 6.23 (a code that needs two devices)
// and 6.30 (a shared login whose owner keeps the code).
const DEVICE = [
  ["elsewhere", "send", "a code that needs two devices: Send code on the other device fills it here"],
  ["elsewhere", "decline", "a code that needs two devices: Decline on the other device; nothing filled, the popup says so"],
  ["elsewhere", "unlock", "a code that needs two devices: the other device is silent, Vulti unlocks here, and this device's code is shown and filled"],
  ["owner", "send", "a shared login: Ask owner for code; the owner's device sends it and it is filled"],
  ["owner", "decline", "a shared login: Ask owner for code; the owner declines"],
];
for (const [code, answer, title] of DEVICE) {
  add({ kind: "device-code", layout: "classic", user: "ac-username", submit: "form", twofa: "totp-ac", code, answer,
    title: `2FA from another device: ${title}`, expect: { code: answer !== "decline", signedIn: answer !== "decline", declined: answer === "decline" } });
}
add({ kind: "choose", layout: "classic", user: "ac-username", submit: "form", twofa: "none",
  title: "Three logins saved for the site: the list (Recent first), pick one, it is filled", expect: { fill: true, signedIn: true } });

// ------------------------------------------------------------------ an agent's armed fill (docs/SPEC.md 6.22)

for (const [layout, extra, more, user, submit] of [
  ["classic"], ["idfirst"], ["reveal"], ["modal"], ["spa"], ["iframe"], ["shadow"],
  ["reveal", "slide-in", "; the password box is shown only when its transition ends"],
  ["idfirst", "social-images", "; no form, an email box named only by its id, beside sign-in-with pictures", "id-only", "fetch"],
  ["subframe", null, ": left alone"],
  ["xframe", null, ": left alone"],
  ["classic", "armed-late", "; armed once the page is already open, then a click into the password box"],
  ["classic", "wrong-password", "; the password Vulti holds is refused, and the page marks the error"],
  ["classic", "otp-password", "; a one-time-code box drawn as a second password box"],
  ["classic", "pack-number", "; an 8-digit number box between the email and the password", "id-only"],
  ["classic", "alert-banner", "; the password is refused, and the page says so in a banner at its top (role=alert), far from the form"],
  ["idfirst", "company-placeholder", "; a \"Log in or sign up\" email step whose box shows name@company.com", "company-ph"],
  ["idfirst", "signup-switch", "; Continue, Continue with Google and a small Sign up button in the same form"],
]) {
  add({ kind: "agent", layout, user: user || "ac-username", submit: submit || "form", twofa: "none", extras: extra ? [extra] : [],
    title: `Agent fill: ${LAYOUTS[layout]}${more || ""}`, expect: { signedIn: true } });
}

// ------------------------------------------------------------------ sign-up

const SIGNUP = [
  ["ac", "new-password and confirm, autocomplete=new-password"],
  ["labels", "Password / Repeat password, no autocomplete"],
  ["single", "one new-password box, no confirm"],
  ["rules", "password rules shown; the generated password must pass them"],
  ["email-verify", "sign-up, then a code emailed to confirm the address"],
  ["spa", "a sign-up drawn by script"],
  ["username", "a username of its own, with email and name boxes beside it"],
];
for (const [style, title] of SIGNUP) {
  add({ kind: "signup", style, title: `Sign up: ${title}`, expect: { created: true, capture: true } });
}

// ------------------------------------------------------------------ change password

const CHANGE = [
  ["ac", "current / new / confirm with autocomplete"],
  ["labels", "Old password / New password / Confirm new password, no autocomplete"],
  ["order", "three unlabelled password boxes: current, new, confirm"],
  ["webforms", "one page-wide form, ids with PlaceHolder in them, and a delete-account password box"],
  ["drupal", "an account page as Drupal draws it: Current password, an email box, then Password and Confirm password (pass[pass1], pass[pass2])"],
  ["drupal-below", "the same account page with the current password asked last"],
  ["drupal-between", "the same account page with another password box between Current password and Password"],
  ["one-unnamed", "a box called only \"password\" (the new one) above Current password and Confirm password"],
  ["reenter", "Current password / New password / Re-enter password"],
  ["new-next", "Current password / New password, then a box that says nothing"],
  ["ghost", "a faded-out copy of the three boxes before the ones on show"],
  ["beside", "two boxes with no name, id or label, only \"Current password\" and \"New password\" written over them"],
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
    expect: { qrFound: style !== "key-only", enabled: true } });
}

// ------------------------------------------------------------------ checkout (Fill card)

const CHECKOUT = [
  ["ac", "autocomplete cc-number, cc-exp, cc-csc, cc-name"],
  ["split-select", "expiry as month and year lists"],
  ["split-text", "expiry as MM and YY boxes"],
  ["yyyy", "one expiry box asking MM/YYYY"],
  ["names", "no autocomplete, number boxes of type tel: cardnumber, exp-date, cvc, cardholder"],
  ["frame-same", "the card fields in a same-site frame"],
  ["frame-psp", "the card fields in a payment provider's frame (another site)"],
  ["frame-provider", "a known payment provider's frames, one box to a frame, beside a frame from an unknown site"],
  ["frame-host", "the card fields in a frame on the site's own payments host, named only by what each box shows"],
  ["no-holder", "no cardholder box"],
  ["year-4-select", "year list with four-digit years"],
  ["amex", "a 4-digit CVV box (maxlength 4)"],
  ["bank-names", "a bank's payment page: cardholderName, creditCardNumber, expiryDateMonth and expiryDateYear lists, cvn"],
  ["labels-only", "boxes with no telling names: labels only, and two unnamed expiry lists"],
];
for (const [style, title] of CHECKOUT) {
  add({ kind: "checkout", style, title: `Checkout: ${title}`,
    expect: { paid: !["frame-psp", "frame-provider", "frame-host"].includes(style) } });
}

// A frame on another host of the site: left alone, and the popup says nothing was filled. (Hosts known to
// have one owner, idmsa.apple.com in account.apple.com, are filled: drivers/extension.mjs, frames_exact_host.)
add({ kind: "login", layout: "subframe", user: users[0], submit: "form", twofa: "none",
  title: `Sign in: ${LAYOUTS.subframe}; left alone`, expect: { fill: false, crossSite: true } });

// A refusal that takes the form away and says so elsewhere on the page.
for (const [layout, extra, more] of [
  ["iframe", "refused-away", "the password is refused: the frame is removed and the page around it shows the error"],
  ["modal", "refused-away", "the password is refused: the dialog closes and the page shows the error"],
  ["iframe", "refused-unmarked", "the frame is removed and the page announces something not marked as an error"],
  ["iframe", "accepted-away", "accepted: the frame is removed and nothing is said"],
]) {
  add({ kind: "agent", layout, user: "ac-username", submit: "form", twofa: "none", extras: [extra], title: `Agent fill: ${more}`, expect: {} });
}

// (Last, so the sites before it keep their numbers.)
add({ kind: "checkout", style: "hosted-overlay", title: "Checkout: a payment company's hosted page: words over the boxes tied to none of them, the CVV a password box",
  expect: { paid: true } });
add({ kind: "checkout", style: "with-account", title: "Checkout: an account made while paying, its password and the CVV both password boxes", expect: { paid: true } });

export const SITES = variants;
export const SITE_BY_ID = Object.fromEntries(variants.map((v) => [v.id, v]));
export const SITE_BY_HOST = Object.fromEntries(variants.map((v) => [v.host, v]));
export { USER_STYLES, LAYOUTS, SUBMITS, TWOFA };
