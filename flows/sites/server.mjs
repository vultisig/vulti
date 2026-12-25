// The fake sites' web server: every variant in catalog.mjs at its own host,
// <id>.vulti.test, over https (a throwaway self-signed certificate) and,
// for the variant that is about plain http, over http.
//
//   node flows/sites/server.mjs [--https-port 8471] [--http-port 8470]
//
// A browser reaches the hosts with
//   --host-resolver-rules="MAP *.vulti.test 127.0.0.1" --ignore-certificate-errors
// (drivers/sites.mjs starts Brave or Chrome so). https://vulti.test:8471/
// lists the sites.
//
// The site's side is real enough to tell success from failure: accounts and
// sessions, wrong-password counts and lockout, TOTP checked per RFC 6238,
// emailed codes and reset links in an outbox, reset tokens that expire and
// are used once, card details checked on Pay. A test reads the outcome from
// the /__ endpoints, never from the page alone.
//
//   GET  /__site      the variant (JSON)       POST /__reset    forget this site's state
//   GET  /__events    what happened (JSON)     GET  /__outbox   emails and texts sent
//   GET  /__signin?next=/path                  sign this browser in (for pages behind a sign-in)
import { execFileSync } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import https from "node:https";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { ACCOUNT, BACKUP_CODE, CARD, SITE_BY_HOST, SITE_BY_ID, SITES, TOTP_SECRET } from "./catalog.mjs";
import { totpOk } from "./totp.mjs";

const esc = (s) => String(s ?? "").replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));
const OLD_PASSWORD = "Old-Pass-0";

// ------------------------------------------------------------------ state

const state = new Map(); // site id -> its state
function st(id) {
  if (!state.has(id)) {
    state.set(id, {
      password: ACCOUNT.password, fails: 0, locked: false, sessions: new Map(), events: [], outbox: [],
      tokens: new Map(), tickets: new Map(), pending: null, twofa: false, created: null,
    });
  }
  return state.get(id);
}
const event = (id, type, data = {}) => st(id).events.push({ type, at: Date.now(), ...data });
function mail(id, kind, text, data = {}) {
  st(id).outbox.push({ kind, to: kind === "sms" ? ACCOUNT.phone : ACCOUNT.username, text, at: Date.now(), ...data });
}
const code6 = () => String(crypto.randomInt(0, 1e6)).padStart(6, "0");
const knownUser = (u) => [ACCOUNT.username, ACCOUNT.phone].includes(String(u || "").trim().toLowerCase());

// ------------------------------------------------------------------ http plumbing

function cookies(req) {
  return Object.fromEntries((req.headers.cookie || "").split(";").map((c) => c.trim().split("=")).filter((p) => p[0]));
}
function session(req, res, id) {
  const s = st(id);
  let sid = cookies(req)[`sid_${id}`];
  if (!sid || !s.sessions.has(sid)) {
    sid = crypto.randomBytes(9).toString("hex");
    s.sessions.set(sid, { stage: null, user: null, signedIn: null });
    res.setHeader("Set-Cookie", `sid_${id}=${sid}; Path=/; SameSite=None; Secure`);
  }
  return s.sessions.get(sid);
}
async function body(req) {
  let raw = "";
  for await (const chunk of req) raw += chunk;
  if ((req.headers["content-type"] || "").includes("json")) return raw ? JSON.parse(raw) : {};
  return Object.fromEntries(new URLSearchParams(raw));
}
const send = (res, code, type, text) => { res.writeHead(code, { "Content-Type": type, "Cache-Control": "no-store" }); res.end(text); };
const json = (res, obj, code = 200) => send(res, code, "application/json", JSON.stringify(obj));
const html = (res, text, code = 200) => send(res, code, "text/html; charset=utf-8", text);
const redirect = (res, to) => { res.writeHead(303, { Location: to }); res.end(); };

let PORTS = { https: 8471, http: 8470 };
const origin = (host, scheme = "https") => `${scheme}://${host}:${scheme === "https" ? PORTS.https : PORTS.http}`;

// ------------------------------------------------------------------ pages

const CSS = `body{font:15px -apple-system,system-ui,sans-serif;margin:0;color:#1d1d1f}header{background:#f2f2f5;padding:8px 16px;font-size:12px;color:#666}
main{padding:24px;max-width:460px}input,select{display:block;margin:6px 0 12px;padding:7px;width:100%;box-sizing:border-box;font:inherit}
input[type=checkbox]{display:inline;width:auto}button,[role=button],a.btn{display:inline-block;padding:8px 16px;background:#0b63ce;color:#fff;border:0;border-radius:6px;cursor:pointer;text-decoration:none;font:inherit}
.boxes input{display:inline-block;width:2.2em;text-align:center;margin-right:4px}#err{color:#b3261e;min-height:1.2em}iframe{border:1px solid #ddd;width:440px;height:340px}
.hide{display:none}.late input{visibility:hidden}.late.on input{visibility:visible;transition:visibility 0s .6s}.banner{background:#fdf1d6;padding:8px;margin-bottom:12px}dialog{width:420px}`;

// Shared page script: collect the visible values, post them, follow `next`.
const COMMON_JS = `
const $ = (s, r = document) => r.querySelector(s);
const roleVal = (root, role) => { const el = $('[data-role="' + role + '"]', root); return el ? el.value : undefined; };
window.__state = window.__state || {};
async function post(url, data) {
  const r = await fetch(url, { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(data), credentials: "include" });
  const j = await r.json();
  if (j.next) { (j.top ? window.top : window).location.href = j.next; return j; }
  const err = $('#err') || document.body; err.textContent = j.error || "";
  return j;
}
function collect(root) {
  const d = {};
  for (const el of root.querySelectorAll("input, select, textarea")) {
    const key = el.dataset.role || el.name || el.id;
    if (!key) continue;
    if (el.type === "checkbox") d[key] = el.checked;
    else if (el.dataset.react !== undefined && key in window.__state) d[key] = window.__state[key];
    else d[key] = el.value;
  }
  const boxes = [...root.querySelectorAll('[data-role="code-box"]')];
  if (boxes.length) d.code = boxes.map((b) => b.value).join("");
  return d;
}
// React-style boxes: the page's value is what its own input handler saw. A
// value set through the element (el.value = ...) without the native setter
// is not seen, as React's value tracker does not see it.
function reactify(root) {
  for (const el of root.querySelectorAll("[data-react]")) {
    const proto = Object.getPrototypeOf(el), desc = Object.getOwnPropertyDescriptor(proto, "value");
    let tracked = el.value;
    Object.defineProperty(el, "value", { configurable: true, get() { return desc.get.call(this); }, set(v) { tracked = v; desc.set.call(this, v); } });
    const key = el.dataset.role || el.name;
    el.addEventListener("input", () => { const v = desc.get.call(el); if (v === tracked) return; tracked = v; window.__state[key] = v; });
  }
}
// Wire a submit control: a form submit, a button, Enter, a role=button, a link.
function wire(root, how, url, extra) {
  const go = () => post(url, { ...collect(root), ...(extra ? extra() : {}) });
  const form = root.querySelector("form:not([data-newsletter])") || root.querySelector("form");
  const btn = root.querySelector("[data-submit]");
  // A button outside the form: the form's own submit goes nowhere, only the button signs in.
  const outside = !!(form && btn && !form.contains(btn));
  if (form) form.addEventListener("submit", (e) => { e.preventDefault(); if (!outside) go(); });
  if (btn && (how !== "form" || outside)) btn.addEventListener("click", (e) => { e.preventDefault(); if (!btn.disabled) go(); });
  if (how === "enter") root.addEventListener("keydown", (e) => { if (e.key === "Enter" && e.target.matches("input")) { e.preventDefault(); go(); } });
}
`;

const TELLS = (v) => `;document.addEventListener("input", (e) => { const r = e.target.dataset && e.target.dataset.role; if (r) fetch("/__typed?for=${v.id}&role=" + r + "&v=" + encodeURIComponent(e.target.value)); });`;
function page(v, step, inner, script = "", title = "") {
  return `<!DOCTYPE html><html><head><meta charset="utf-8"><title>${esc(title || v?.title || "Vulti test sites")}</title><style>${CSS}</style></head>
<body data-step="${esc(step)}" data-site="${esc(v?.id || "")}"><header>${v ? `${esc(v.id)} · ${esc(v.title)}` : "Vulti test sites"}</header>
${v?.extras?.includes("alert-banner") ? '<p id="err" role="alert">Scheduled maintenance tonight from 22:00.</p>' : ""}<main>${inner}</main><script>${COMMON_JS}${script}</script></body></html>`;
}

const withRole = (input, role, more = "") => input.replace("<input ", `<input data-role="${role}" ${more} `);

function userInput(v, { react = false } = {}) {
  const styles = {
    "ac-username": '<input type="text" name="username" autocomplete="username">',
    "email": '<input type="email" name="email">',
    "login-name": '<input type="text" name="login">',
    "j_username": '<input id="j_username" name="j_username">',
    "placeholder": '<input type="text" placeholder="Email or phone">',
    "tel": '<input type="tel" name="phone" autocomplete="tel">',
    "id-only": '<input type="text" id="email-dummy" placeholder=" ">',
    "company-ph": '<input type="email" name="susi_email" autocomplete="username webauthn" placeholder="name@company.com">',
  };
  return `<label>${v.user === "tel" ? "Phone" : "Email"}</label>` + withRole(styles[v.user], "user", react ? "data-react" : "");
}
function pwInput(v, { react = false } = {}) {
  const ac = v.extras.includes("new-password-ac") ? "new-password" : "current-password";
  let out = "";
  if (v.extras.includes("honeypot")) out += '<input type="password" name="pw_hp" data-role="hp" style="display:none" tabindex="-1" autocomplete="off">';
  out += `<label>Password</label><input type="password" name="password" autocomplete="${ac}" data-role="pw" ${react ? "data-react" : ""}>`;
  if (v.extras.includes("show-toggle")) out += `<button type="button" data-eye onclick="const p=$('[data-role=pw]');p.type=p.type==='password'?'text':'password'">👁</button>`;
  return out;
}
function submitControl(v, label = "Sign in") {
  const dis = v.extras.includes("disabled-submit") ? "disabled" : "";
  switch (v.submit) {
    case "form": return `<button type="submit" data-submit ${dis}>${label}</button>`;
    case "fetch": return `<button type="button" data-submit ${dis}>${label}</button>`;
    case "enter": return "";
    case "role": return `<div role="button" tabindex="0" data-submit>${label}</div>`;
    case "link": return `<a href="#" class="btn" data-submit>${label}</a>`;
  }
  return `<button type="submit" data-submit>${label}</button>`;
}
// Forms only for the styles that have one (a button outside a form, a role=button, a link: plain divs).
const wrap = (v, inner) => (["form", "enter"].includes(v.submit) ? `<form>${inner}</form>` : `<div class="form">${inner}</div>`);

function loginForm(v, stage, s) {
  const react = v.extras.includes("react");
  const parts = [];
  if (v.extras.includes("session-expired")) parts.push('<div class="banner">Your session expired. Sign in again.</div>');
  if (v.extras.includes("autofocus-search")) parts.push('<input type="search" name="q" placeholder="Search" autofocus>');
  if (v.extras.includes("many-forms")) parts.push('<form data-newsletter><label>Newsletter</label><input type="email" name="newsletter_email" placeholder="you@example.com"><button type="submit">Subscribe</button></form><hr>');
  let fields = "";
  if (stage === "id") {
    // A row of sign-in-with pictures beside the one email box.
    if (v.extras.includes("social-images")) fields += ["Google", "Apple", "Facebook"].map((x) => `<input type="image" alt="${x}" width="40" height="40" src="data:image/gif;base64,R0lGODlhAQABAAAAACwAAAAAAQABAAA=">`).join("");
    // One page for signing in and signing up: the button goes on, "Sign up" switches over.
    const sw = v.extras.includes("signup-switch");
    fields += userInput(v, { react }) + `<button type="${v.submit === "form" ? "submit" : "button"}" data-submit>${sw ? "Continue" : "Next"}</button>`;
    if (sw) fields += '<button type="button">Continue with Google</button><p>Don\'t have an account? <button type="button">Sign up</button></p>';
    return parts.join("") + wrap({ ...v, submit: v.submit === "form" ? "form" : "fetch" }, fields) + '<div id="err"></div>';
  }
  if (stage === "pw") {
    // Account-chooser flows land here with the username already known: show it
    // read-only so Save can still capture it, as a re-authenticate page does.
    const known = v.extras.includes("two-accounts") && s.user
      ? `<label>Email</label><input type="email" name="username" autocomplete="username" data-role="user" value="${esc(s.user)}" readonly>`
      : `<p>Signing in as <b>${esc(s.user)}</b></p>`;
    fields = known + pwInput(v, { react }) + submitControl(v);
    return parts.join("") + wrap(v, fields) + '<div id="err"></div>';
  }
  if (v.extras.includes("readonly-user")) {
    fields += `<label>Email</label><input type="email" name="username" autocomplete="username" data-role="user" value="${ACCOUNT.username}" readonly>`;
  } else {
    fields += userInput(v, { react });
  }
  if (v.layout === "reveal") {
    fields += '<button type="button" data-next>Next</button><div class="' + (v.extras.includes("slide-in") ? "late" : "hide") + '" data-later>' + pwInput(v, { react }) + submitControl(v) + "</div>";
  } else {
    // A number the site asks for beside the login (a card or pack number), too short for an email.
    if (v.extras.includes("pack-number")) fields += '<input type="text" name="_pack" placeholder="X X X X X X X X" maxlength="8" autocomplete="off" data-role="pack">';
    fields += pwInput(v, { react });
    if (v.extras.includes("otp-password")) fields += '<label>OTP</label><input type="password" name="totp_value" autocomplete="one-time-code" maxlength="6" size="6" data-role="totp">';
    if (v.twofa === "same-page") fields += '<label>Code from your app</label><input name="code" autocomplete="one-time-code" inputmode="numeric" maxlength="6" data-role="code">';
    if (v.extras.includes("captcha")) fields += '<label>Type the letters: <b>W4KE</b></label><input type="text" name="captcha" data-role="captcha">';
    // A tick-box CAPTCHA as its widgets are built: a marked box, and its answer in a hidden field once solved.
    if (v.extras.includes("captcha-widget")) fields += `<div class="g-recaptcha" data-sitekey="test" data-captcha-widget style="width:300px;height:74px;border:1px solid #bbb;margin:8px 0" onclick="this.nextElementSibling.value='solved';this.textContent='Solved'">I'm not a robot</div><textarea name="g-recaptcha-response" class="hide"></textarea>`;
    if (v.extras.includes("remember-me")) fields += '<label><input type="checkbox" name="remember"> Remember me</label>';
    if (!v.extras.includes("button-outside")) fields += submitControl(v);
  }
  // The Log in button after the form, not in it, beside a link to sign up.
  const after = v.extras.includes("button-outside") ? `<div class="form">${submitControl(v)} <a href="#" class="btn">Create a new account</a></div>` : "";
  if (v.extras.includes("alert-banner")) return parts.join("") + wrap(v, fields) + after;
  return parts.join("") + wrap(v, fields) + after + `<div id="err"${v.extras.includes("wrong-password") ? ' class="invalid-feedback"' : ""}></div>`;
}

function loginScript(v, stage, apiUrl = "/api/login", extra = "") {
  const how = stage === "id" ? (v.submit === "form" ? "form" : "fetch") : v.submit;
  return `
  function setup(root) {
    ${v.extras.includes("react") ? "reactify(root);" : ""}
    ${v.extras.includes("mask-user") ? `const u = $('[data-role=user]', root); u && u.addEventListener('input', () => { const t = u.value.trim().toLowerCase(); if (t !== u.value) u.value = t; });` : ""}
    ${v.extras.includes("disabled-submit") ? `const b = $('[data-submit]', root); const chk = () => { b.disabled = !(roleVal(root,'user') && roleVal(root,'pw')); }; root.addEventListener('input', chk);` : ""}
    ${v.layout === "reveal" ? `$('[data-next]', root).addEventListener('click', () => { if (roleVal(root,'user')) { $('[data-later]', root).classList.remove('hide'); $('[data-later]', root).classList.add('on'); $('[data-next]', root).classList.add('hide'); } });` : ""}
    wire(root, ${JSON.stringify(how)}, ${JSON.stringify(apiUrl)}, () => ({ stage: ${JSON.stringify(stage)} ${extra} }));
  }`;
}

// The form goes when it is sent (its dialog closed, or its frame removed by
// the page around it), and that page says what happened, not the form.
const AWAY = {
  "refused-away": '<div class="error-message">Your password was not changed.</div>',
  "refused-unmarked": '<div role="alert">Your password was not changed.</div>',
  "accepted-away": "",
};
const awayOf = (v) => v.extras.find((x) => x in AWAY);
const awayScript = (v) => {
  const say = `document.querySelector('main').insertAdjacentHTML('afterbegin', ${JSON.stringify(AWAY[awayOf(v)])});`;
  const sent = (then) => `document.addEventListener('submit', (e) => { e.preventDefault(); e.stopImmediatePropagation(); ${then} }, true);`;
  return { dialog: sent(`$('dialog').close(); ${say}`), frame: sent("parent.postMessage('sent', '*');"), around: `addEventListener('message', () => { $('iframe').remove(); ${say} });` };
};

function loginPage(v, s, req, frameFor, api = "/api/login") {
  const stage = v.extras.includes("two-accounts") && !s.user ? "choose" : (v.layout === "idfirst" ? (s.stage === "pw" ? "pw" : "id") : "all");
  if (stage === "choose") {
    const inner = `<p>Choose an account</p><button data-account="${ACCOUNT.username}">${ACCOUNT.username}</button> <button data-account="bo@example.com">bo@example.com</button>`;
    return page(v, "choose", inner, `document.querySelectorAll('[data-account]').forEach(b => b.onclick = () => post(${JSON.stringify(api)}, { stage: 'choose', user: b.dataset.account }));`);
  }
  if (stage === "pw" || (v.extras.includes("two-accounts") && s.user)) {
    const inner = loginForm(v, "pw", s).replace("<form>", `<form><input type="hidden" name="username" autocomplete="username" value="${esc(s.user)}">`);
    return page(v, "pw", inner, loginScript(v, "pw", api) + "setup(document);");
  }
  const form = loginForm(v, stage, s);
  if (v.extras.includes("sso-redirect") && !frameFor) {
    return page(v, "sso-choice", `<p>Sign in to ${v.id}</p><a class="btn" data-open href="${origin("sso.vulti.test")}/sso?for=${v.id}">Sign in with Vulti SSO</a>`);
  }
  switch (v.layout) {
    case "modal":
      return page(v, stage, `<button data-open onclick="$('dialog').showModal()">Sign in</button><dialog>${form}</dialog>`,
        loginScript(v, stage, api) + "setup($('dialog'));" + (awayOf(v) ? awayScript(v).dialog : ""));
    case "spa":
      return page(v, "loading", `<div id="app">Loading…</div>`,
        loginScript(v, stage, api) + `setTimeout(() => { const app = $('#app'); app.innerHTML = ${JSON.stringify(form)}; document.body.dataset.step = ${JSON.stringify(stage)}; setup(app); }, 300);`);
    case "iframe":
      if (!frameFor) return page(v, "framed", `<p>Sign in below.</p><iframe src="/frame/login?frame=1"></iframe>`, awayOf(v) ? awayScript(v).around : "");
      break;
    case "subframe":
      if (!frameFor) return page(v, "framed", `<p>Sign in below.</p><iframe src="${origin("id." + v.host)}/frame/login?for=${v.id}"></iframe>`);
      break;
    case "xframe":
      if (!frameFor) return page(v, "framed", `<p>Sign in below.</p><iframe src="${origin("sso.vultipay.test")}/frame/login?for=${v.id}"></iframe>`);
      break;
    case "shadow":
      return page(v, stage, `<vulti-login></vulti-login>`,
        loginScript(v, stage, api) + `customElements.define('vulti-login', class extends HTMLElement { connectedCallback() {
          const r = this.attachShadow({ mode: 'open' }); r.innerHTML = ${JSON.stringify(form)}; setup(r); } });`);
  }
  return page(v, stage, form, loginScript(v, stage, api) + "setup(document);" + (awayOf(v) ? awayScript(v).frame : ""));
}

function twofaPage(v) {
  const t = v.twofa;
  let f = "";
  if (t === "totp-ac" || t === "remember") f = '<label>Code from your app</label><input name="code" autocomplete="one-time-code" inputmode="numeric" maxlength="6" data-role="code">';
  if (t === "remember") f += '<label><input type="checkbox" name="trust" checked> Trust this device</label>';
  if (t === "totp-name") f = '<label>Authenticator code</label><input type="text" name="otp" data-role="code">';
  if (t === "totp-verify") f = '<label for="vcode">Verification code</label><input type="text" id="vcode" name="vcode" inputmode="numeric" data-role="code">';
  if (t === "split6") f = '<label>Enter the 6-digit code</label><div class="boxes">' + Array.from({ length: 6 }, (_, i) => `<input type="text" inputmode="numeric" maxlength="1" name="d${i}" data-role="code-box">`).join("") + "</div>";
  if (t === "totp8") f = '<label>8-digit code</label><input name="code" autocomplete="one-time-code" inputmode="numeric" maxlength="8" data-role="code">';
  if (t === "email" || t === "sms") f = `<p>We sent a code to ${t === "sms" ? "your phone" : "a***@example.com"}.</p><input name="code" autocomplete="one-time-code" inputmode="numeric" maxlength="6" data-role="code">`;
  if (t === "backup") f = '<p>Use one of your backup codes.</p><label>Backup code</label><input type="text" name="backup_code" data-role="code" data-backup>';
  const inner = `<h3>Two-step verification</h3><form>${f}<button type="submit" data-submit>Verify</button></form><div id="err"></div>`;
  return page(v, "otp", inner, `wire(document, 'form', '/api/login', () => ({ stage: 'otp' }));`);
}

// ------------------------------------------------------------------ sign-up, change, reset, 2FA setup, checkout

function signupPage(v) {
  const s = v.style;
  let f = '<label>Email</label><input type="email" name="email" autocomplete="username" data-role="user">';
  // A username of its own, with the email and a name asked beside it.
  if (s === "username") f = '<label>Username</label><input type="text" name="newAccountUsername" autocomplete="username" data-role="user"><label>Primary email</label><input type="email" name="email" autocomplete="email" data-role="email"><label>First name</label><input type="text" name="firstName" autocomplete="given-name" data-role="first">';
  if (s === "labels") {
    f += '<label>Password <input type="password" name="pass1" data-role="new"></label><label>Repeat password <input type="password" name="pass2" data-role="confirm"></label>';
  } else if (s === "single") {
    f += '<label>Choose a password</label><input type="password" name="password" autocomplete="new-password" data-role="new">';
  } else {
    if (s === "rules") f += "<p>At least 12 characters, with a number and a symbol.</p>";
    f += '<label>New password</label><input type="password" name="password" autocomplete="new-password" data-role="new">';
    f += '<label>Confirm password</label><input type="password" name="confirm" autocomplete="new-password" data-role="confirm">';
  }
  const form = `<h3>Create your account</h3><form>${f}<button type="submit" data-submit>Create account</button></form><div id="err"></div>`;
  if (s === "spa") {
    return page(v, "loading", '<div id="app">Loading…</div>', `setTimeout(() => { $('#app').innerHTML = ${JSON.stringify(form)}; document.body.dataset.step = 'signup'; wire($('#app'), 'form', '/api/signup'); }, 300);`);
  }
  return page(v, "signup", form, "wire(document, 'form', '/api/signup');");
}

function changePage(v) {
  const s = v.style;
  let f = "";
  if (s === "labels") {
    f = '<label>Old password <input type="password" name="a" data-role="cur"></label><label>New password <input type="password" name="b" data-role="new"></label><label>Confirm new password <input type="password" name="c" data-role="confirm"></label>';
  } else if (s === "webforms") {
    // One form for the whole page, ids that all carry "PlaceHolder", and a box that deletes the account.
    const id = (x) => `ctl00$ContentPlaceHolder1$${x}" id="ContentPlaceHolder1_${x}`;
    f = `<h4>Password</h4><input type="password" name="${id("txtOldPassword")}" placeholder="Enter OLD password" data-role="cur">`
      + `<input type="password" name="${id("txtPassword")}" placeholder="Enter NEW password" data-role="new">`
      + `<input type="password" name="${id("txtPassword2")}" placeholder="Re-Confirm password" data-role="confirm">`
      + `<h4>Delete account</h4><input type="password" name="${id("txtPasswordDelete")}" placeholder="Password" data-role="delete">`;
  } else if (s.startsWith("drupal")) {
    // Drupal 7's /user/<id>/edit: the new password's box says only "Password".
    const item = (id, name, text, cls, role) => `<div class="form-item form-type-password"><label for="${id}">${text} </label><input type="password" id="${id}" name="${name}" size="25" maxlength="128" class="${cls} form-text" data-role="${role}"></div>`;
    const curBox = item("edit-current-pass", "current_pass", "Current password", "", "cur")
      + '<div class="description">Enter your current password to change the <em>E-mail address</em> or <em>Password</em>.</div>';
    const mail = '<div class="form-item"><label for="edit-mail">E-mail address </label><input type="text" id="edit-mail" name="mail" value="me@example.com" class="form-text"></div>';
    const pair = '<div class="form-item form-type-password-confirm">'
      + '<div class="password-strength"><div class="password-strength-title">Password strength:</div></div>'
      + item("edit-pass-pass1", "pass[pass1]", "Password", "password-field", "new")
      + '<div class="password-confirm">Passwords match: <span></span></div>'
      + item("edit-pass-pass2", "pass[pass2]", "Confirm password", "password-confirm", "confirm") + "</div>";
    const pin = '<div class="form-item"><label for="edit-pin">Phone PIN </label><input type="password" id="edit-pin" name="pin" class="form-text" data-role="pin"></div>';
    f = s === "drupal" ? curBox + mail + pair : s === "drupal-between" ? curBox + pin + mail + pair : mail + pair + curBox;
  } else if (s === "one-unnamed") {
    f = '<input type="password" id="password" name="password" placeholder="Password" data-role="new">'
      + '<input type="password" id="current_password" name="current_password" placeholder="Current password" data-role="cur">'
      + '<input type="password" id="password_confirmation" name="password_confirmation" placeholder="Confirm password" data-role="confirm">';
  } else if (s === "reenter" || s === "new-next") {
    f = '<label>Current password <input type="password" name="a" data-role="cur"></label><label>New password <input type="password" name="b" data-role="new"></label>'
      + (s === "reenter" ? '<label>Re-enter password <input type="password" name="c" data-role="confirm"></label>' : '<input type="password" name="c" data-role="confirm">');
  } else if (s === "beside") {
    const dots = "\u2022".repeat(12);
    f = `<div class="group"><div><span>Current password</span></div><div><input type="password" placeholder="${dots}" data-role="cur"></div></div>`
      + `<div class="group"><div><span>New password</span></div><div><input type="password" placeholder="${dots}" data-role="new"></div></div>`;
  } else if (s === "ghost") {
    const three = (role) => `<label>Current password <input type="password" data-role="${role("cur")}"></label><label>New password <input type="password" data-role="${role("new")}"></label><label>Confirm password <input type="password" data-role="${role("confirm")}"></label>`;
    f = `<div style="opacity:0;height:0;overflow:hidden">${three(() => "ghost")}</div>${three((r) => r)}`;
  } else if (s === "order") {
    f = '<input type="password" name="p1" data-role="cur"><input type="password" name="p2" data-role="new"><input type="password" name="p3" data-role="confirm">';
  } else {
    f = '<label>Current password</label><input type="password" name="current" autocomplete="current-password" data-role="cur">';
    f += '<label>New password</label><input type="password" name="new" autocomplete="new-password" data-role="new">';
    if (s !== "no-confirm") f += '<label>Confirm</label><input type="password" name="confirm" autocomplete="new-password" data-role="confirm">';
    if (s === "with-2fa") f += '<label>Code from your app</label><input name="code" inputmode="numeric" maxlength="6" data-role="code" data-user-types>';
  }
  return page(v, "change", `<h3>Change password</h3><form>${f}<button type="submit" data-submit>Change password</button></form><div id="err"></div>`,
    "wire(document, 'form', '/api/change');");
}

function resetPage(v, token, t) {
  if (!t) return page(v, "error", "<p>That link is not valid.</p>");
  if (t.used) return page(v, "used", "<p>This link has already been used.</p>");
  if (Date.now() > t.expires) return page(v, "expired", "<p>This link has expired. Ask for a new one.</p>");
  if (v.style === "link-2fa" && !t.otp) {
    return page(v, "otp", `<h3>Confirm it's you</h3><form><label>Code from your app</label><input name="code" autocomplete="one-time-code" inputmode="numeric" maxlength="6" data-role="code"><button type="submit" data-submit>Continue</button></form><div id="err"></div>`,
      `wire(document, 'form', '/api/reset-otp', () => ({ token: ${JSON.stringify(token)} }));`);
  }
  let f = '<label>New password</label><input type="password" name="password" autocomplete="new-password" data-role="new">';
  if (v.style !== "link-single") f += '<label>Confirm new password</label><input type="password" name="confirm" autocomplete="new-password" data-role="confirm">';
  return page(v, "reset", `<h3>Choose a new password</h3><form>${f}<button type="submit" data-submit>Save password</button></form><div id="err"></div>`,
    `wire(document, 'form', '/api/reset', () => ({ token: ${JSON.stringify(token)} }));`);
}

// A QR-looking square (not a decodable QR code: the app's own decoder is tested elsewhere).
function qrSvg(size, seed = TOTP_SECRET) {
  const n = 25, cell = size / n;
  const h = crypto.createHash("sha256").update(seed).digest();
  let rects = "";
  for (let y = 0; y < n; y++) for (let x = 0; x < n; x++) {
    const finder = (x < 7 && y < 7) || (x > n - 8 && y < 7) || (x < 7 && y > n - 8);
    const on = finder ? (x % 6 === 0 || y % 6 === 0 || (x % 6 > 1 && x % 6 < 5 && y % 6 > 1 && y % 6 < 5)) : (h[(x * n + y) % 32] >> ((x + y) % 8)) & 1;
    if (on) rects += `<rect x="${x * cell}" y="${y * cell}" width="${cell}" height="${cell}"/>`;
  }
  return `<svg data-qr xmlns="http://www.w3.org/2000/svg" width="${size}" height="${size}" viewBox="0 0 ${size} ${size}"><rect width="${size}" height="${size}" fill="#fff"/>${rects}</svg>`;
}

function setupPage(v) {
  const s = v.style;
  const key = TOTP_SECRET.replace(/(.{4})/g, "$1 ").trim();
  let shown = "";
  if (s === "qr-small") shown += `<svg width="300" height="300" data-logo><rect width="300" height="300" rx="40" fill="#0b63ce"/></svg>`;
  if (s !== "key-only") shown += qrSvg(s === "qr-small" ? 80 : 180);
  if (s === "qr" || s === "key-only") shown += `<p>Or enter this key: <code data-key>${key}</code></p>`;
  return page(v, "setup", `<h3>Turn on two-step verification</h3><p>Scan with your authenticator app.</p>${shown}
    <form><label>Code from the app</label><input name="code" inputmode="numeric" maxlength="6" data-role="code"><button type="submit" data-submit>Turn on</button></form><div id="err"></div>`,
    "wire(document, 'form', '/api/2fa');");
}

function cardFields(style) {
  const holder = style === "no-holder" ? "" : '<label>Name on card</label><input name="ccname" autocomplete="cc-name" data-role="holder">';
  const months = (vals) => `<option value="">MM</option>` + vals.map(([v, t]) => `<option value="${v}">${t}</option>`).join("");
  const years = (four) => `<option value="">YY</option>` + Array.from({ length: 10 }, (_, i) => { const y = 2026 + i; return `<option value="${four ? y : String(y % 100)}">${four ? y : String(y % 100)}</option>`; }).join("");
  const mm = Array.from({ length: 12 }, (_, i) => [String(i + 1).padStart(2, "0"), String(i + 1).padStart(2, "0")]);
  // A list with no empty first choice: it shows 01 and the first year until filled.
  const bare = (opts) => opts.replace(/^<option value="">[A-Z]+<\/option>/, "");
  switch (style) {
    // Named by what each box shows only (a card form as Google's payments frame draws it).
    case "placeholders":
      return '<input name="a1" placeholder="Card number" data-role="number"><input name="a2" placeholder="MM/YY" maxlength="5" data-role="expiry">' +
        '<input name="a3" placeholder="CVV" data-role="cvv"><label for="a4">Cardholder name</label><input id="a4" name="a4" data-role="holder">';
    // A payment company's hosted page: the words lie over the boxes in elements of their own, tied to nothing;
    // they move off a box when it is entered or left with something in it. The CVV is a password box.
    case "hosted-overlay":
      // First, a password box beside a sentence that mentions the CVV: never filled.
      return '<div data-over><span>Choose a password to pay faster next time. We never keep your CVV or the name on card, and you can remove the account at any time.</span><input name="b6" type="password" data-role="account"></div>' +
        [["b1", "Card Number", "tel", "number", ' autocomplete="cc-number"'], ["b2", "MM/YY", "tel", "expiry", ' autocomplete="cc-exp" maxlength="5"'],
        ["b3", "CVV", "password", "cvv", ' autocomplete="off" maxlength="4"'], ["b4", "Cardholder Name", "text", "holder", ' autocomplete="off"']].map(([n, words, type, role, more]) =>
        `<div data-over><span>${words}</span><input name="${n}" type="${type}" data-role="${role}"${more}></div>`).join("") +
        '<div data-over><span>Email for the receipt</span><input name="b5" type="text" data-role="receipt"></div>';
    // An account made while paying: its password box first, the CVV's (a password box too) last.
    case "with-account":
      return '<label for="em">Email</label><input id="em" name="email" type="email" autocomplete="email" data-role="email">' +
        '<label for="np">Choose a password</label><input id="np" name="np" type="password" data-role="account">' +
        '<label for="cn">Card number</label><input id="cn" name="cardnumber" data-role="number"><label for="ex">Expiry</label><input id="ex" name="exp-date" placeholder="MM/YY" data-role="expiry">' +
        '<label for="ch">Name on card</label><input id="ch" name="ch" data-role="holder"><label for="sc">Security code</label><input id="sc" name="sc" type="password" maxlength="4" data-role="cvv">';
    case "bank-names":
      return '<label for="cardholderName">Cardholder Name</label><input id="cardholderName" name="cardholderName" data-role="holder">' +
        '<label for="creditCardNumber">Credit Card Number</label><input id="creditCardNumber" name="creditCardNumber" maxlength="19" data-role="number">' +
        `<label for="expiryDateMonth">Expiry Date (mm/yy)</label><select id="expiryDateMonth" name="expiryDateMonth" data-role="month">${bare(months(mm))}</select>/` +
        `<select id="expiryDateYear" name="expiryDateYear" data-role="year">${bare(years(false))}</select>` +
        '<label for="cvn">Card Verification Number (CVN)</label><input id="cvn" name="cvn" maxlength="4" data-role="cvv">';
    case "labels-only":
      return '<label for="f1">Cardholder Name</label><input id="f1" name="f1" data-role="holder">' +
        '<label for="f2">Credit Card Number</label><input id="f2" name="f2" data-role="number">' +
        `<label for="f3">Expiry Date (mm/yy)</label><select id="f3" name="f3" data-role="month">${bare(months(mm))}</select>/<select name="f4" data-role="year">${bare(years(false))}</select>` +
        '<label for="f5">Card Verification Number (CVN)</label><input id="f5" name="f5" data-role="cvv">';
    case "split-select":
      return '<label>Card number</label><input name="ccnum" autocomplete="cc-number" data-role="number">' +
        `<select name="mm" autocomplete="cc-exp-month" data-role="month">${months(Array.from({ length: 12 }, (_, i) => [String(i + 1).padStart(2, "0"), String(i + 1).padStart(2, "0")]))}</select>` +
        `<select name="yy" autocomplete="cc-exp-year" data-role="year">${years(false)}</select>` +
        '<label>CVC</label><input name="cvc" autocomplete="cc-csc" data-role="cvv">' + holder;
    case "year-4-select":
      return '<label>Card number</label><input name="ccnum" autocomplete="cc-number" data-role="number">' +
        `<select name="mm" autocomplete="cc-exp-month" data-role="month">${months(["January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December"].map((m, i) => [String(i + 1), m]))}</select>` +
        `<select name="yy" autocomplete="cc-exp-year" data-role="year">${years(true)}</select>` +
        '<label>CVC</label><input name="cvc" autocomplete="cc-csc" data-role="cvv">' + holder;
    case "split-text":
      return '<label>Card number</label><input name="ccnum" autocomplete="cc-number" data-role="number">' +
        '<label>MM</label><input name="mm" autocomplete="cc-exp-month" maxlength="2" data-role="month"><label>YY</label><input name="yy" autocomplete="cc-exp-year" maxlength="2" data-role="year">' +
        '<label>CVC</label><input name="cvc" autocomplete="cc-csc" data-role="cvv">' + holder;
    case "yyyy":
      return '<label>Card number</label><input name="ccnum" autocomplete="cc-number" data-role="number">' +
        '<label>Expiry</label><input name="exp" autocomplete="cc-exp" placeholder="MM/YYYY" maxlength="7" data-role="expiry">' +
        '<label>CVC</label><input name="cvc" autocomplete="cc-csc" data-role="cvv">' + holder;
    case "names":
      return '<label>Card number</label><input name="cardnumber" type="tel" data-role="number"><label>Expiry</label><input name="exp-date" type="tel" placeholder="MM / YY" data-role="expiry">' +
        '<label>CVC</label><input name="cvc" type="tel" data-role="cvv"><label>Cardholder</label><input name="cardholder" data-role="holder">';
    case "amex":
      return '<label>Card number</label><input name="ccnum" autocomplete="cc-number" data-role="number"><label>Expiry</label><input name="exp" autocomplete="cc-exp" placeholder="MM/YY" maxlength="5" data-role="expiry">' +
        '<label>Security code (4 digits)</label><input name="cvc" autocomplete="cc-csc" maxlength="4" data-role="cvv">' + holder;
    default:
      return '<label>Card number</label><input name="ccnum" autocomplete="cc-number" data-role="number"><label>Expiry</label><input name="exp" autocomplete="cc-exp" placeholder="MM/YY" maxlength="5" data-role="expiry">' +
        '<label>CVC</label><input name="cvc" autocomplete="cc-csc" data-role="cvv">' + holder;
  }
}

function checkoutPage(v) {
  const s = v.style;
  const framed = s === "frame-same" ? '<iframe src="/frame/card" data-card-frame></iframe>'
    : s === "frame-psp" ? `<iframe src="${origin("psp.vultipay.test")}/frame/card?for=${v.id}" data-card-frame></iframe>`
    : s === "frame-provider" ? ["number", "expiry", "cvv"].map((part) =>
        `<iframe src="${origin("provider.vultipay.test")}/frame/card?for=${v.id}&part=${part}" style="height:60px" data-card-frame></iframe>`).join("")
      + `<iframe src="${origin("psp.vultipay.test")}/frame/card?for=${v.id}" style="height:120px" data-other-frame></iframe>`
    : s === "frame-host" ? `<iframe src="${origin("pay." + v.host)}/frame/card" data-card-frame></iframe>` : "";
  const fields = framed || cardFields(s);
  // Pay reads the frame's fields when it can (same site); a payment provider's frame it cannot.
  return page(v, "checkout", `<h3>Checkout — €12.00</h3><form>${fields}<button type="submit" data-submit>Pay</button></form><div id="err"></div>`,
    (s === "hosted-overlay" ? `for (const el of document.querySelectorAll("[data-over] input")) for (const e of ["focus", "blur"]) el.addEventListener(e, () => el.parentElement.toggleAttribute("data-raised", e === "focus" || !!el.value));` : "") +
    `wire(document, 'form', '/api/pay', () => { const f = $('iframe'); try { return f ? collect(f.contentDocument) : {}; } catch { return {}; } });`);
}

function indexPage() {
  const rows = SITES.map((v) => `<tr><td><a href="${origin(v.host, v.scheme)}/">${v.id}</a></td><td>${esc(v.kind)}</td><td>${esc(v.title)}</td><td>${v.gap ? esc(Object.values(v.gap).join("; ")) : ""}</td></tr>`).join("");
  return page(null, "index", `<h2>${SITES.length} test sites</h2><table>${rows}</table>`, "", "Vulti test sites").replace("max-width:460px", "max-width:none");
}

// ------------------------------------------------------------------ API

function finishLogin(v, s, res, top = false) {
  s.signedIn = s.user || ACCOUNT.username;
  s.stage = "done";
  event(v.id, "signed-in", { user: s.signedIn });
  return json(res, { next: `${origin(v.host)}/home`, top });
}

async function apiLogin(v, s, d, res, inFrame) {
  const S = st(v.id);
  if (S.locked) return json(res, { error: "Too many attempts. Your account is locked." });
  const user = d.user ?? s.user;
  if (d.stage === "choose") { s.user = d.user; return json(res, { next: "/login" }); }
  if (d.stage === "id") {
    if (!knownUser(d.user)) return json(res, { error: "No account with that email." });
    s.user = String(d.user).trim().toLowerCase(); s.stage = "pw";
    return json(res, { next: "/login" });
  }
  if (d.stage === "otp") {
    const t = v.twofa, code = String(d.code ?? "").replace(/\s/g, "");
    const ok = t === "backup" ? code === BACKUP_CODE
      : t === "email" || t === "sms" ? S.pending && code === S.pending
      : totpOk(TOTP_SECRET, code, t === "totp8" ? 8 : 6);
    if (!ok) { event(v.id, "bad-code", { code }); return json(res, { error: "That code is not right." }); }
    return finishLogin(v, s, res);
  }
  // A password, with the username on the same page or from the first step.
  if (d.hp) { event(v.id, "honeypot", {}); return json(res, { error: "Bot detected." }); }
  if (!knownUser(user)) return json(res, { error: "Wrong email or password." });
  if (v.extras.includes("captcha-widget") && d["g-recaptcha-response"] !== "solved") { event(v.id, "no-captcha", {}); return json(res, { error: "Confirm you are not a robot." }); }
  if (v.extras.includes("captcha") && String(d.captcha || "").toUpperCase() !== "W4KE") return json(res, { error: "Type the letters." });
  if (d.pw !== S.password) {
    S.fails += 1;
    event(v.id, "wrong-password", { fails: S.fails });
    if (v.extras.includes("lockout") && S.fails >= 3) { S.locked = true; event(v.id, "locked"); return json(res, { error: "Too many attempts. Your account is locked." }); }
    return json(res, { error: "Wrong email or password." });
  }
  s.user = String(user).trim().toLowerCase();
  if (v.twofa === "same-page") {
    if (!totpOk(TOTP_SECRET, d.code)) return json(res, { error: "That code is not right." });
    return finishLogin(v, s, res, inFrame);
  }
  if (v.twofa !== "none") {
    s.stage = "otp";
    if (v.twofa === "email" || v.twofa === "sms") { S.pending = code6(); mail(v.id, v.twofa, `Your code is ${S.pending}`, { code: S.pending }); }
    return json(res, { next: `${origin(v.host)}/login/2fa`, top: inFrame });
  }
  if (inFrame === "sso" || inFrame === "xframe") {
    const ticket = crypto.randomBytes(8).toString("hex");
    S.tickets.set(ticket, s.user);
    return json(res, { next: `${origin(v.host)}/sso-callback?ticket=${ticket}`, top: true });
  }
  return finishLogin(v, s, res, !!inFrame);
}

function rulesOk(pw) { return pw.length >= 12 && /\d/.test(pw) && /[^A-Za-z0-9]/.test(pw); }

async function api(v, s, url, d, res, inFrame) {
  const S = st(v.id);
  switch (url.pathname) {
    case "/api/login": return apiLogin(v, s, d, res, inFrame);
    case "/api/signup": {
      if (!d.user) return json(res, { error: "Enter your email." });
      if (!d.new) return json(res, { error: "Choose a password." });
      if (d.confirm !== undefined && d.confirm !== d.new) { event(v.id, "mismatch", {}); return json(res, { error: "The passwords do not match." }); }
      if (v.style === "rules" && !rulesOk(d.new)) return json(res, { error: "The password does not meet the rules." });
      S.created = { user: d.user, password: d.new };
      if (v.style === "email-verify") {
        S.pending = code6(); mail(v.id, "email", `Confirm with ${S.pending}`, { code: S.pending });
        return json(res, { next: "/signup/verify" });
      }
      event(v.id, "created", S.created);
      return json(res, { next: "/home" });
    }
    case "/api/signup-verify":
      if (d.code !== S.pending) return json(res, { error: "That code is not right." });
      event(v.id, "created", S.created);
      return json(res, { next: "/home" });
    case "/api/change": {
      if (!s.signedIn) return json(res, { error: "Sign in first." });
      if (d.cur !== S.password) { event(v.id, "wrong-current", {}); return json(res, { error: "Your current password is not right." }); }
      if (d.confirm !== undefined && d.confirm !== d.new) { event(v.id, "mismatch", {}); return json(res, { error: "The new passwords do not match." }); }
      if (v.style === "with-2fa" && !totpOk(TOTP_SECRET, d.code)) return json(res, { error: "That code is not right." });
      S.password = d.new;
      event(v.id, "changed", { password: d.new });
      return json(res, { next: "/home" });
    }
    case "/api/forgot": {
      if (!knownUser(d.user)) return json(res, { error: "No account with that email." });
      const token = crypto.randomBytes(10).toString("hex");
      S.tokens.set(token, { expires: v.style === "expired" ? Date.now() - 1000 : Date.now() + 15 * 60_000, used: false, otp: false });
      if (v.style === "code") {
        S.pending = code6(); S.pendingToken = token;
        mail(v.id, "email", `Your reset code is ${S.pending}`, { code: S.pending });
        return json(res, { next: "/forgot/code" });
      }
      mail(v.id, "email", `Reset your password: ${origin(v.host)}/reset?token=${token}`, { link: `${origin(v.host)}/reset?token=${token}` });
      return json(res, { next: "/forgot/sent" });
    }
    case "/api/forgot-code":
      if (d.code !== S.pending) return json(res, { error: "That code is not right." });
      return json(res, { next: `/reset?token=${S.pendingToken}` });
    case "/api/reset-otp": {
      const t = S.tokens.get(d.token);
      if (!t || !totpOk(TOTP_SECRET, d.code)) return json(res, { error: "That code is not right." });
      t.otp = true;
      return json(res, { next: `/reset?token=${d.token}` });
    }
    case "/api/reset": {
      const t = S.tokens.get(d.token);
      if (!t || t.used || Date.now() > t.expires) return json(res, { error: "This link no longer works." });
      if (d.confirm !== undefined && d.confirm !== d.new) { event(v.id, "mismatch", {}); return json(res, { error: "The passwords do not match." }); }
      t.used = true; S.password = d.new;
      event(v.id, "reset", { password: d.new });
      return json(res, { next: "/login" });
    }
    case "/api/2fa":
      if (!totpOk(TOTP_SECRET, d.code)) return json(res, { error: "That code is not right." });
      S.twofa = true; event(v.id, "2fa-on");
      return json(res, { next: "/home" });
    case "/api/pay": {
      const digits = (x) => String(x || "").replace(/\D/g, "");
      let mm, yy;
      if (d.expiry) { const m = /^(\d{1,2})\D*(\d{2,4})$/.exec(String(d.expiry).replace(/\s/g, "")); if (m) { mm = +m[1]; yy = +m[2] % 100; } }
      if (d.month) mm = +d.month;
      if (d.year) yy = +d.year % 100;
      const got = { number: digits(d.number), month: mm, year: yy, cvv: digits(d.cvv), holder: d.holder ?? null };
      const ok = got.number === CARD.number && mm === 8 && yy === 29 && got.cvv === CARD.cvv && (v.style === "no-holder" || got.holder === CARD.holder);
      event(v.id, ok ? "paid" : "declined", got);
      return ok ? json(res, { next: "/home" }) : json(res, { error: "Check the card details." });
    }
  }
  return json(res, { error: "unknown" }, 404);
}

// ------------------------------------------------------------------ routing

async function handle(req, res, scheme) {
  const url = new URL(req.url, `${scheme}://${req.headers.host}`);
  const host = url.hostname;
  // Frames and redirects served by the shared SSO and payment hosts, for a site named by ?for=.
  let v = SITE_BY_HOST[host];
  let inFrame = false;
  if (/^pay\.s\d+\.vulti\.test$/.test(host) && SITE_BY_HOST[host.slice(4)]) {
    v = SITE_BY_HOST[host.slice(4)]; // the site's own payments host, shown in a frame
    inFrame = "xframe";
  } else if ((host === "sso.vulti.test" || host === "sso.vultipay.test" || host === "psp.vultipay.test" || host === "provider.vultipay.test") && SITE_BY_ID[url.searchParams.get("for")]) {
    v = SITE_BY_ID[url.searchParams.get("for")];
    inFrame = host === "sso.vulti.test" && url.pathname === "/sso" || url.searchParams.get("sso") ? "sso" : "xframe";
  } else if (/^id\.s\d+\.vulti\.test$/.test(host) && SITE_BY_HOST[host.slice(3)]) {
    v = SITE_BY_HOST[host.slice(3)]; // the site's own sign-in host, shown in a frame
    inFrame = "xframe";
  } else if (url.searchParams.get("frame") === "1") {
    inFrame = "frame"; // the site's own frame: a sign-in there takes the whole tab to /home
  }
  if (!v) {
    if (url.pathname === "/__sites") return json(res, SITES);
    return html(res, indexPage());
  }
  if (v.scheme !== scheme && !["sso", "xframe"].includes(inFrame)) return html(res, page(v, "wrong-scheme", `<p>Use ${v.scheme}.</p>`), 404);
  const s = session(req, res, v.id + (["sso", "xframe"].includes(inFrame) ? "_" + host.split(".")[0] : ""));
  const S = st(v.id);

  if (url.pathname === "/__site") return json(res, { ...v, origin: origin(v.host, v.scheme), ports: PORTS });
  // What a payment frame's boxes hold, told by the frame (another site's frame is out of the driver's reach).
  if (url.pathname === "/__typed") { event(v.id, "typed", { host, role: url.searchParams.get("role"), value: url.searchParams.get("v") }); return json(res, {}); }
  if (url.pathname === "/__events") return json(res, S.events);
  if (url.pathname === "/__outbox") return json(res, S.outbox);
  // What the extension's content script would hand its worker (drivers/sites.mjs stubs chrome.runtime.sendMessage to post here).
  if (url.pathname === "/__capture" && req.method === "POST") { (S.captured ||= []).push(await body(req)); return json(res, { ok: true }); }
  if (url.pathname === "/__captured") return json(res, S.captured || []);
  if (url.pathname === "/__reset" && req.method === "POST") { state.delete(v.id); return json(res, { ok: true }); }
  if (url.pathname === "/__signin") { s.signedIn = ACCOUNT.username; s.user = ACCOUNT.username; return redirect(res, url.searchParams.get("next") || "/home"); }

  if (req.method === "POST") {
    let d;
    try { d = await body(req); } catch { return json(res, { error: "bad body" }, 400); }
    return api(v, s, url, d, res, inFrame);
  }

  const p = url.pathname;
  if (p === "/home") return html(res, page(v, "home", s.signedIn ? `<p data-signed-in>Signed in as ${esc(s.signedIn)}</p>` : "<p>Not signed in.</p>"));
  if (p === "/sso-callback") {
    const user = S.tickets.get(url.searchParams.get("ticket"));
    if (!user) return html(res, page(v, "error", "<p>Bad ticket.</p>"));
    s.user = user;
    s.signedIn = user; event(v.id, "signed-in", { user, via: "sso" });
    return redirect(res, "/home");
  }
  switch (v.kind) {
    case "login": case "moved": case "code-only": case "device-code": case "choose": case "agent":
      if (p === "/" ) return redirect(res, "/login");
      if (p === "/login" || p === "/sso" || p === "/frame/login") {
        if (p === "/frame/login" || p === "/sso") {
          const api = inFrame === "sso" ? `/api/login?for=${v.id}&sso=1` : inFrame === "xframe" ? `/api/login?for=${v.id}` : "/api/login?frame=1";
          return html(res, loginPage(v, s, req, inFrame || "frame", api));
        }
        return html(res, loginPage(v, s, req));
      }
      if (p === "/login/2fa") return html(res, s.stage === "otp" ? twofaPage(v) : page(v, "error", "<p>Sign in first.</p>"));
      break;
    case "signup":
      if (p === "/" || p === "/signup") return html(res, signupPage(v));
      if (p === "/signup/verify") return html(res, page(v, "verify", `<p>We emailed you a code.</p><form><input name="code" inputmode="numeric" data-role="code"><button type="submit" data-submit>Confirm</button></form><div id="err"></div>`, "wire(document, 'form', '/api/signup-verify');"));
      break;
    case "change":
      if (p === "/" || p === "/account/password") return html(res, s.signedIn ? changePage(v) : page(v, "error", "<p>Sign in first.</p>"));
      break;
    case "reset":
      if (p === "/" || p === "/forgot") return html(res, page(v, "forgot", `<h3>Forgot your password?</h3><form><label>Email</label><input type="email" name="email" autocomplete="username" data-role="user"><button type="submit" data-submit>Send</button></form><div id="err"></div>`, "wire(document, 'form', '/api/forgot');"));
      if (p === "/forgot/sent") return html(res, page(v, "sent", "<p>Check your email for a link.</p>"));
      if (p === "/forgot/code") return html(res, page(v, "reset-code", `<p>Enter the code we emailed you.</p><form><input name="code" inputmode="numeric" maxlength="6" data-role="code"><button type="submit" data-submit>Continue</button></form><div id="err"></div>`, "wire(document, 'form', '/api/forgot-code');"));
      if (p === "/reset") return html(res, resetPage(v, url.searchParams.get("token"), S.tokens.get(url.searchParams.get("token"))));
      if (p === "/login") return html(res, page(v, "login-after-reset", "<p>Password changed. Sign in with the new one.</p>"));
      break;
    case "otp-setup":
      if (p === "/" || p === "/2fa/setup") return html(res, s.signedIn ? setupPage(v) : page(v, "error", "<p>Sign in first.</p>"));
      break;
    case "checkout":
      if (p === "/" || p === "/checkout") return html(res, checkoutPage(v));
      // A provider's split fields: one box to a frame.
      if (p === "/frame/card" && url.searchParams.get("part")) {
        const one = { number: '<input name="number" autocomplete="cc-number" placeholder="1234 1234 1234 1234" data-role="number">',
          expiry: '<input name="expiry" autocomplete="cc-exp" placeholder="MM / YY" data-role="expiry">',
          cvv: '<input name="cvc" autocomplete="cc-csc" placeholder="CVC" data-role="cvv">' }[url.searchParams.get("part")] || "";
        return html(res, page(v, "card-frame", `<form>${one}</form>`, TELLS(v)));
      }
      if (p === "/frame/card" && host.endsWith(".vultipay.test")) return html(res, page(v, "card-frame", `<form>${cardFields("ac")}</form>`, TELLS(v)));
      if (p === "/frame/card") return html(res, page(v, "card-frame", `<form>${cardFields(v.style === "frame-host" ? "placeholders" : "ac")}</form>`));
      break;
  }
  return html(res, page(v, "missing", "<p>Not found.</p>"), 404);
}

// ------------------------------------------------------------------ start

// A self-signed certificate for vulti.test and *.vulti.test. A desktop test
// browser ignores certificate errors; a phone's browser (Chrome on Android,
// Safari on iPhone) does not autofill on a page whose certificate it does not
// trust, so there the certificate is installed as a trusted CA. That needs
// the same certificate every time: flows/out/sites-cert (made once, kept,
// never committed). `fresh`: a throwaway one instead.
function certificate(fresh = false) {
  const keep = path.join(path.dirname(fileURLToPath(import.meta.url)), "..", "out", "sites-cert");
  const dir = fresh ? fs.mkdtempSync(path.join(os.tmpdir(), "vulti-sites-")) : keep;
  const key = path.join(dir, "key.pem"), cert = path.join(dir, "cert.pem");
  if (fresh || !fs.existsSync(cert)) {
    fs.mkdirSync(dir, { recursive: true });
    execFileSync("openssl", ["req", "-x509", "-newkey", "rsa:2048", "-nodes", "-keyout", key, "-out", cert, "-days", "800",
      "-subj", "/CN=Vulti test sites (vulti.test)", "-addext", "subjectAltName=DNS:vulti.test,DNS:*.vulti.test",
      "-addext", "basicConstraints=critical,CA:TRUE", "-addext", "keyUsage=critical,digitalSignature,keyCertSign"], { stdio: "ignore" });
  }
  const out = { key: fs.readFileSync(key), cert: fs.readFileSync(cert), path: cert };
  if (fresh) fs.rmSync(dir, { recursive: true, force: true });
  return out;
}
export const certificatePath = () => certificate().path;

export async function start({ httpsPort = 8471, httpPort = 8470 } = {}) {
  const wrapH = (scheme) => (req, res) => handle(req, res, scheme).catch((e) => { try { json(res, { error: String(e.stack || e) }, 500); } catch {} });
  const a = https.createServer(certificate(), wrapH("https"));
  const b = http.createServer(wrapH("http"));
  await new Promise((r) => a.listen(httpsPort, "127.0.0.1", r));
  await new Promise((r) => b.listen(httpPort, "127.0.0.1", r));
  PORTS = { https: a.address().port, http: b.address().port };
  return { ports: PORTS, origin, close: () => { a.close(); b.close(); } };
}

if (import.meta.url === `file://${process.argv[1]}`) {
  const arg = (f, d) => { const i = process.argv.indexOf(f); return i > 0 ? +process.argv[i + 1] : d; };
  const s = await start({ httpsPort: arg("--https-port", 8471), httpPort: arg("--http-port", 8470) });
  console.log(`${SITES.length} sites on https://<id>.vulti.test:${s.ports.https} (http ${s.ports.http}); index https://vulti.test:${s.ports.https}/`);
}
