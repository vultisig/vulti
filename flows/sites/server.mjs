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
.hide{display:none}.banner{background:#fdf1d6;padding:8px;margin-bottom:12px}dialog{width:420px}`;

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
  for (const el of root.querySelectorAll("input, select")) {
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
  if (form) form.addEventListener("submit", (e) => { e.preventDefault(); go(); });
  const btn = root.querySelector("[data-submit]");
  if (btn && how !== "form") btn.addEventListener("click", (e) => { e.preventDefault(); if (!btn.disabled) go(); });
  if (how === "enter") root.addEventListener("keydown", (e) => { if (e.key === "Enter" && e.target.matches("input")) { e.preventDefault(); go(); } });
}
`;

function page(v, step, inner, script = "", title = "") {
  return `<!DOCTYPE html><html><head><meta charset="utf-8"><title>${esc(title || v?.title || "Vulti test sites")}</title><style>${CSS}</style></head>
<body data-step="${esc(step)}" data-site="${esc(v?.id || "")}"><header>${v ? `${esc(v.id)} · ${esc(v.title)}` : "Vulti test sites"}</header>
<main>${inner}</main><script>${COMMON_JS}${script}</script></body></html>`;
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
    fields = userInput(v, { react }) + `<button type="${v.submit === "form" ? "submit" : "button"}" data-submit>Next</button>`;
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
    fields += '<button type="button" data-next>Next</button><div class="hide" data-later>' + pwInput(v, { react }) + submitControl(v) + "</div>";
  } else {
    fields += pwInput(v, { react });
    if (v.twofa === "same-page") fields += '<label>Code from your app</label><input name="code" autocomplete="one-time-code" inputmode="numeric" maxlength="6" data-role="code">';
    if (v.extras.includes("captcha")) fields += '<label>Type the letters: <b>W4KE</b></label><input type="text" name="captcha" data-role="captcha">';
    if (v.extras.includes("remember-me")) fields += '<label><input type="checkbox" name="remember"> Remember me</label>';
    fields += submitControl(v);
  }
  return parts.join("") + wrap(v, fields) + '<div id="err"></div>';
}

function loginScript(v, stage, apiUrl = "/api/login", extra = "") {
  const how = stage === "id" ? (v.submit === "form" ? "form" : "fetch") : v.submit;
  return `
  function setup(root) {
    ${v.extras.includes("react") ? "reactify(root);" : ""}
    ${v.extras.includes("mask-user") ? `const u = $('[data-role=user]', root); u && u.addEventListener('input', () => { const t = u.value.trim().toLowerCase(); if (t !== u.value) u.value = t; });` : ""}
    ${v.extras.includes("disabled-submit") ? `const b = $('[data-submit]', root); const chk = () => { b.disabled = !(roleVal(root,'user') && roleVal(root,'pw')); }; root.addEventListener('input', chk);` : ""}
    ${v.layout === "reveal" ? `$('[data-next]', root).addEventListener('click', () => { if (roleVal(root,'user')) { $('[data-later]', root).classList.remove('hide'); $('[data-next]', root).classList.add('hide'); } });` : ""}
    wire(root, ${JSON.stringify(how)}, ${JSON.stringify(apiUrl)}, () => ({ stage: ${JSON.stringify(stage)} ${extra} }));
  }`;
}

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
        loginScript(v, stage, api) + "setup($('dialog'));");
    case "spa":
      return page(v, "loading", `<div id="app">Loading…</div>`,
        loginScript(v, stage, api) + `setTimeout(() => { const app = $('#app'); app.innerHTML = ${JSON.stringify(form)}; document.body.dataset.step = ${JSON.stringify(stage)}; setup(app); }, 300);`);
    case "iframe":
      if (!frameFor) return page(v, "framed", `<p>Sign in below.</p><iframe src="/frame/login?frame=1"></iframe>`);
      break;
    case "xframe":
      if (!frameFor) return page(v, "framed", `<p>Sign in below.</p><iframe src="${origin("sso.vulti.test")}/frame/login?for=${v.id}"></iframe>`);
      break;
    case "shadow":
      return page(v, stage, `<vulti-login></vulti-login>`,
        loginScript(v, stage, api) + `customElements.define('vulti-login', class extends HTMLElement { connectedCallback() {
          const r = this.attachShadow({ mode: 'open' }); r.innerHTML = ${JSON.stringify(form)}; setup(r); } });`);
  }
  return page(v, stage, form, loginScript(v, stage, api) + "setup(document);");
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
  switch (style) {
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
      return '<label>Card number</label><input name="cardnumber" data-role="number"><label>Expiry</label><input name="exp-date" placeholder="MM / YY" data-role="expiry">' +
        '<label>CVC</label><input name="cvc" data-role="cvv"><label>Cardholder</label><input name="cardholder" data-role="holder">';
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
    : s === "frame-psp" ? `<iframe src="${origin("psp.vulti.test")}/frame/card?for=${v.id}" data-card-frame></iframe>` : "";
  const fields = framed || cardFields(s);
  // Pay reads the frame's fields when it can (same site); a payment provider's frame it cannot.
  return page(v, "checkout", `<h3>Checkout — €12.00</h3><form>${fields}<button type="submit" data-submit>Pay</button></form><div id="err"></div>`,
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
  if ((host === "sso.vulti.test" || host === "psp.vulti.test") && SITE_BY_ID[url.searchParams.get("for")]) {
    v = SITE_BY_ID[url.searchParams.get("for")];
    inFrame = host === "sso.vulti.test" && url.pathname === "/sso" || url.searchParams.get("sso") ? "sso" : "xframe";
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
    case "login": case "moved": case "code-only":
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
      if (p === "/frame/card") return html(res, page(v, "card-frame", `<form>${cardFields("ac")}</form>`));
      break;
  }
  return html(res, page(v, "missing", "<p>Not found.</p>"), 404);
}

// ------------------------------------------------------------------ start

function certificate() {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "vulti-sites-"));
  const key = path.join(dir, "key.pem"), cert = path.join(dir, "cert.pem");
  execFileSync("openssl", ["req", "-x509", "-newkey", "rsa:2048", "-nodes", "-keyout", key, "-out", cert, "-days", "2",
    "-subj", "/CN=vulti.test", "-addext", "subjectAltName=DNS:vulti.test,DNS:*.vulti.test"], { stdio: "ignore" });
  const out = { key: fs.readFileSync(key), cert: fs.readFileSync(cert) };
  fs.rmSync(dir, { recursive: true, force: true });
  return out;
}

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
