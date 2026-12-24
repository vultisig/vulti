// Chrome on Android against the fake sites: Vulti's autofill service, for real.
//
// The phone side of drivers/sites.mjs. Chromium (org.chromium.chrome, a
// snapshot build: Chrome itself installs only from Play) runs on an Android
// EMULATOR and opens the fake sites (served here; the emulator reaches the
// Mac at 10.0.2.2). It hands each form to Android autofill, and a DEBUG
// build of Vulti answers: the only build that serves Chromium
// (BuildConfig.TEST_BROWSER; release builds serve the listed browsers alone).
//
// What a person does is done as they do it: the box is focused by a click on
// the page, then, through adb and the screen's accessibility tree, Vulti's
// suggestion is tapped, the PIN entered for the app's check, and the login
// picked. The page itself is read over DevTools (drivers/cdp.mjs): which step
// it is on, what the boxes hold, the site's own buttons. Outcomes are read
// from the site (signed in). Vulti's limit on fills (GetThrottle) is reset every 8 sites,
// on the emulator only: a long run is not what it tests.
//
//   node flows/drivers/android-sites.mjs prepare      once per emulator: CA certificate, Chromium flags, autofill service
//   node flows/drivers/android-sites.mjs              every phone site (sign-in and 2FA)
//   node flows/drivers/android-sites.mjs --kind 2fa   login (no 2FA) or 2fa
//   node flows/drivers/android-sites.mjs s001 s050    some sites
//   options: --list, --json FILE, -v
//
// Never a physical device: only serials that start with "emulator-" are
// used (VULTI_ANDROID_SERIAL, or the only emulator running), because the test
// vault and the sites' CA certificate must not land on a real phone.
//
// The emulator needs, once (flows/README.md "Android Chrome"): Chromium
// installed, "Autofill using another service" on in its settings, a screen
// lock PIN (VULTI_PIN, default 1234), and the Vulti debug build with a vault
// holding the flows login: ana@example.com, Correct-Horse-1, at vulti.test,
// with the 2FA key JBSWY3DPEHPK3PXP (catalog.mjs ACCOUNT, TOTP_SECRET).
// The login's "Code on one device" is on: the emulator's vault has no second
// device, so a split code would wait for a Send code that never comes (the
// desktop run, sites.mjs, plays that second device).
import { spawnSync } from "node:child_process";
import fs from "node:fs";
import https from "node:https";
import { ACCOUNT, BACKUP_CODE, SITES, TOTP_SECRET } from "../sites/catalog.mjs";
import { certificatePath, start } from "../sites/server.mjs";
import { totp } from "../sites/totp.mjs";
import { connect, siteTab, sleep } from "./cdp.mjs";

const args = process.argv.slice(2);
const flag = (f) => args.includes(f);
const opt = (f) => { const i = args.indexOf(f); return i >= 0 ? args[i + 1] : undefined; };
const VERBOSE = flag("-v");
const CHROMIUM = "org.chromium.chrome";
const VULTI = "org.vulti.app";
const PIN = process.env.VULTI_PIN || "1234";

// Sites a phone run leaves out, and why: the one test vault cannot be what they need.
function phoneSkip(v) {
  if (v.kind !== "login") return "not a sign-in site";
  if (v.scheme !== "https") return "plain http (Android autofill: Vulti serves https only)";
  if (v.user === "tel") return "needs a login with a phone number as username";
  if (v.twofa === "totp8") return "needs an 8-digit 2FA key";
  // The one test login has an authenticator key, so Vulti rightly offers it on any code box;
  // the desktop run gives these sites a login without one.
  if (v.twofa === "email" || v.twofa === "sms") return "needs a login without a 2FA key (the code is emailed or texted)";
  if (v.extras.some((e) => ["wrong-first", "lockout", "two-accounts"].includes(e))) return "needs a second login in the vault";
  return null;
}
// Known shortfalls on Android, per site, as catalog.mjs `gap` is for the extension:
// a check that fails here is a gap, not a failure, until it works ("fixed": remove it).
const ANDROID_GAP = {};
// The same, for a whole layout ({ layout: { check: why } }) and for a style of
// 2FA page ({ twofa: { check: why } }). The username-first and code-box gaps
// found here on 2026-12-21 are fixed (FormParser, AutofillPolicy.codeField,
// codeBoxes and userField).
const ANDROID_GAP_LAYOUT = {};
const ANDROID_GAP_TWOFA = {};

// ------------------------------------------------------------------ the emulator

function emulator() {
  const out = spawnSync("adb", ["devices"], { encoding: "utf8" }).stdout || "";
  const serials = out.split("\n").slice(1).filter((l) => /\tdevice$/.test(l)).map((l) => l.split("\t")[0]);
  const want = process.env.VULTI_ANDROID_SERIAL;
  if (want) {
    if (!want.startsWith("emulator-")) throw new Error(`${want} is not an emulator: this driver never runs on a physical device`);
    if (!serials.includes(want)) throw new Error(`${want} is not running`);
    return want;
  }
  const emus = serials.filter((s) => s.startsWith("emulator-"));
  if (emus.length !== 1) throw new Error(`name the emulator with VULTI_ANDROID_SERIAL (running: ${emus.join(", ") || "none"})`);
  return emus[0];
}

let SERIAL;
const adb = (...a) => spawnSync("adb", ["-s", SERIAL, ...a], { encoding: "utf8" });
const shell = (cmd) => adb("shell", cmd).stdout || "";

// The screen's accessibility tree: what a person sees outside the page (the
// suggestion list, the PIN prompt).
function screen() {
  let x = "";
  for (let i = 0; i < 3 && !x.includes("<hierarchy"); i++) {
    shell("uiautomator dump /sdcard/flows-ui.xml >/dev/null 2>&1");
    x = shell("cat /sdcard/flows-ui.xml");
  }
  return [...x.matchAll(/<node ([^>]*?)\/?>/g)].map((m) => {
    const a = Object.fromEntries([...m[1].matchAll(/([\w-]+)="([^"]*)"/g)].map((p) => [p[1], p[2]]));
    return { text: a.text || "", desc: a["content-desc"] || "", id: a["resource-id"] || "", pkg: a.package || "", bounds: (a.bounds || "").match(/\d+/g)?.map(Number) };
  });
}
async function waitScreen(pred, ms = 6000) {
  const end = Date.now() + ms;
  do { const n = screen().find(pred); if (n) return n; await sleep(300); } while (Date.now() < end);
  return null;
}
function tap(n) {
  const [x1, y1, x2, y2] = n.bounds;
  shell(`input tap ${(x1 + x2) >> 1} ${(y1 + y2) >> 1}`);
}

// Vulti allows 30 fills that find a login, then one every 2 minutes
// (engine/GetThrottle.kt): a run of 60 sites would meet that limit, which is
// not what it tests. On the test emulator only (root), the allowance is
// reset: the app stopped and its throttle state deleted.
const RESET_EVERY = 8; // up to 3 Gets a site (username step, password step, code)
function freshAllowance() {
  adb("root");
  shell(`am force-stop ${VULTI}; rm -f /data/data/${VULTI}/shared_prefs/throttle.xml`);
}

function prepare() {
  const cert = certificatePath();
  const hash = spawnSync("openssl", ["x509", "-subject_hash_old", "-noout", "-in", cert], { encoding: "utf8" }).stdout.trim();
  if (!shell(`pm path ${CHROMIUM}`).includes("package:")) throw new Error("Chromium (org.chromium.chrome) is not installed on the emulator (flows/README.md)");
  if (!shell(`pm path ${VULTI}`).includes("package:")) throw new Error("Vulti is not installed: the DEBUG build (cd android && ./gradlew :vault:installDebug)");
  adb("root");
  spawnSync("sleep", ["2"]);
  // The sites' CA as a user certificate (Chromium trusts the user store; a page with a
  // certificate error gets no autofill).
  adb("push", cert, `/data/local/tmp/${hash}.0`);
  const f = `/data/misc/user/0/cacerts-added/${hash}.0`;
  shell(`mkdir -p /data/misc/user/0/cacerts-added && cp /data/local/tmp/${hash}.0 ${f} && chown system:system ${f} && chmod 644 ${f}`);
  // Chromium reads its flags from here on a debuggable image: the sites' names go to the Mac.
  shell(`echo '_ --host-resolver-rules="MAP *.vulti.test 10.0.2.2, MAP vulti.test 10.0.2.2" --disable-fre --no-default-browser-check --no-first-run' > /data/local/tmp/chrome-command-line`);
  shell(`settings put secure autofill_service ${VULTI}/com.vulti.app.VultiAutofillService`);
  shell(`am force-stop ${CHROMIUM}`);
  console.log(`prepared ${SERIAL}: CA ${hash}.0, Chromium's flags, Vulti as the autofill service`);
  console.log("By hand, once: Chromium > Settings > Autofill services > Autofill using another service; a screen lock PIN; the vault (header of this file).");
}

// Chromium's DevTools, forwarded from its socket on the emulator.
async function chromium(fresh = false) {
  // Fresh: Chromium stopped and started again on a blank tab (its other tabs are closed below).
  if (fresh) shell(`am force-stop ${CHROMIUM}`);
  if (fresh || !shell("cat /proc/net/unix").includes("@chrome_devtools_remote")) {
    shell(`am start -a android.intent.action.VIEW -d about:blank ${CHROMIUM}`);
    for (let i = 0; i < 30 && !shell("cat /proc/net/unix").includes("@chrome_devtools_remote"); i++) await sleep(500);
    await sleep(1500);
  }
  const port = adb("forward", "tcp:0", "localabstract:chrome_devtools_remote").stdout.trim();
  const v = await (await fetch(`http://127.0.0.1:${port}/json/version`)).json();
  if (v["Android-Package"] !== CHROMIUM) throw new Error(`DevTools answers for ${v["Android-Package"]}, not ${CHROMIUM}`);
  const cdp = await connect(v.webSocketDebuggerUrl);
  const b = { cdp, version: v.Browser, port };
  // A new tab, then the old one closed: Chromium on Android needs a tab open at all times.
  b.newTab = async () => {
    const old = b.site;
    const { targetId } = await cdp.send("Target.createTarget", { url: "about:blank" });
    b.site = await siteTab(cdp, targetId);
    await b.site.send("Page.bringToFront");
    if (old) await cdp.send("Target.closeTarget", { targetId: old.targetId }).catch(() => {});
  };
  b.close = () => { try { cdp.close(); } catch {} adb("forward", "--remove", `tcp:${port}`); };
  // Tabs left from earlier runs slow Chromium down until DevTools stops answering: all but one closed.
  const { targetInfos } = await cdp.send("Target.getTargets");
  for (const x of targetInfos.filter((x) => x.type === "page").slice(1)) await cdp.send("Target.closeTarget", { targetId: x.targetId }).catch(() => {});
  return b;
}

// ------------------------------------------------------------------ Vulti, through Android autofill

// A finger's tap on the box (touch events, as a phone sends them).
async function touch(t, sel) {
  if (!(await t.find(sel, true))) return false;
  const p = await t.find(sel);
  if (!p) return false;
  await t.send("Input.dispatchTouchEvent", { type: "touchStart", touchPoints: [{ x: p.x, y: p.y }] });
  await t.send("Input.dispatchTouchEvent", { type: "touchEnd", touchPoints: [] });
  return true;
}

// Focus the box (the user's tap); Vulti's suggestion; the app's check (PIN); the login.
async function vultiFill(t, sel, username) {
  let offer = null;
  // Right after another tab closes, the first focus can go unanswered: a person taps again.
  for (let i = 0; i < 2 && !offer; i++) {
    if (i) { await t.eval("document.activeElement && document.activeElement.blur()"); await sleep(500); }
    if (!(await (i ? touch(t, sel) : t.click(sel)))) return { error: `no ${sel}` };
    offer = await waitScreen((n) => n.pkg === VULTI && /^Vulti/.test(n.text), 4000);
  }
  if (!offer) return { offered: false };
  // The list slides in: a tap while it moves is lost. Tap once it is still, again if nothing opened.
  const isPin = (n) => n.id.endsWith("lockPassword") || /PIN/i.test(n.desc);
  let pin = null;
  for (let i = 0; i < 2 && !pin; i++) {
    await sleep(800);
    const now = screen().find((n) => n.pkg === VULTI && /^Vulti/.test(n.text));
    if (!now) { pin = await waitScreen(isPin, 6000); break; }
    tap(now);
    pin = await waitScreen(isPin, 6000);
  }
  if (pin) { shell(`input text ${PIN}`); shell("input keyevent 66"); }
  // The logins found (datasets); a code may go in at once.
  const pick = await waitScreen((n) => n.pkg !== CHROMIUM && (n.text === username || n.text === `One-time code: ${username}` || n.desc.startsWith(username + ",")), 8000);
  if (pick) tap(pick);
  await sleep(700);
  // Nothing to pick: what was on screen instead (outside the page), for the report.
  const shown = pick ? undefined : screen().filter((n) => n.pkg !== CHROMIUM && (n.text || n.desc)).map((n) => n.text || n.desc).slice(0, 8);
  return { offered: offer.text, pin: !!pin, picked: pick ? pick.text : null, shown };
}

function siteApi(server, v, p, method = "GET") {
  const port = server.ports.https;
  return new Promise((resolve, reject) => {
    const req = https.request({ host: "127.0.0.1", port, path: p, method, headers: { Host: `${v.host}:${port}` }, servername: v.host, rejectUnauthorized: false },
      (res) => { let d = ""; res.on("data", (c) => (d += c)); res.on("end", () => { try { resolve(JSON.parse(d)); } catch { resolve(d); } }); });
    req.on("error", reject);
    req.end();
  });
}
const code6 = (digits = 6) => totp(TOTP_SECRET, { digits });

// The sign-in, as drivers/sites.mjs walkLogin, with Vulti through autofill.
async function walkLogin(b, server, v, { maxSteps = 8 } = {}) {
  const t = b.site;
  const seen = { filledUser: false, filledPw: false, filledCode: false, steps: [], said: [], errors: [], honeypot: false };
  const username = ACCOUNT.username;
  let opened = false;
  for (let i = 0; i < maxSteps; i++) {
    const step = await t.settle();
    seen.steps.push(step);
    if (step === "home" || ["error", "missing", "wrong-scheme"].includes(step)) break;
    if (!opened && (await t.find("[data-open]"))) {
      opened = true;
      await t.click("[data-open]");
      if (step === "sso-choice") { await t.settle(); continue; }
      await sleep(300);
    }
    if (step === "choose") { await t.click(`[data-account="${ACCOUNT.username}"]`); continue; }
    const needsCode = step === "otp" || v.twofa === "same-page";
    for (let pass = 0; pass < 2; pass++) {
      // The box a person would tap: the code, else the password, else the username.
      const sel = needsCode && (await t.find('[data-role="code"],[data-role="code-box"]')) ? '[data-role="code"],[data-role="code-box"]'
        : (await t.find('[data-role="pw"]')) ? '[data-role="pw"]' : '[data-role="user"]';
      const said = await vultiFill(t, sel, username);
      seen.said.push(said);
      if ((await t.values("user")).some((x) => x.toLowerCase() === username)) seen.filledUser = true;
      if ((await t.values("pw")).includes(ACCOUNT.password)) seen.filledPw = true;
      const codes = await t.values("code"), boxes = (await t.values("code-box")).join("");
      const got = codes.find((c) => c) || boxes;
      if (/^\d{6}$/.test(got) && [code6(), totp(TOTP_SECRET, { at: Date.now() - 30000 })].includes(got)) seen.filledCode = true;
      if (!(await t.find("[data-next]"))) break;
      await t.click("[data-next]");
      await sleep(300);
      await t.settle();
    }
    // The user's own steps: a CAPTCHA, a code Vulti cannot know.
    if (await t.find('[data-role="captcha"]')) await t.type('[data-role="captcha"]', "W4KE");
    if (await t.find("[data-captcha-widget]")) await t.click("[data-captcha-widget]");
    if (needsCode && !seen.filledCode && ["email", "sms", "backup"].includes(v.twofa)) {
      let c = BACKUP_CODE;
      if (v.twofa === "email" || v.twofa === "sms") c = (await siteApi(server, v, "/__outbox")).at(-1)?.code || "";
      await t.type('[data-role="code"]', c);
    }
    if ((await t.values("hp")).some((x) => x)) seen.honeypot = true;
    if (step === "framed" && v.layout === "xframe") break; // another site's frame: the person stops here
    const before = await t.href();
    if (v.submit === "enter" && step !== "otp" && step !== "id") await t.enter('[data-role="pw"]');
    else if (!(await t.click("[data-submit]"))) { seen.errors.push("no submit control"); break; }
    await sleep(400);
    await t.settle();
    const err = await t.eval("(document.querySelector('#err') || {}).textContent || ''").catch(() => "");
    if (err && (await t.href()) === before) { seen.errors.push(err); break; }
  }
  const ev = await siteApi(server, v, "/__events");
  seen.signedIn = ev.some((e) => e.type === "signed-in");
  seen.events = ev.map((e) => e.type);
  return seen;
}

function judge(v, checks) {
  let status = "pass";
  const gaps = { ...(ANDROID_GAP_LAYOUT[v.layout] || {}), ...(ANDROID_GAP_TWOFA[v.twofa] || {}), ...(ANDROID_GAP[v.id] || {}) };
  // A code gap is about a code Vulti should fill; where none is wanted, the check stands.
  if (!v.expect.code) delete gaps.code;
  const out = checks.map((c) => {
    const same = JSON.stringify(c.got) === JSON.stringify(c.want);
    const s = gaps[c.key] ? (same ? "fixed" : "gap") : same ? "pass" : "fail";
    if (s === "fail" || s === "fixed") status = "fail";
    else if (s === "gap" && status === "pass") status = "gap";
    return { ...c, status: s, gap: gaps[c.key] };
  });
  return { status, checks: out };
}

async function runSite(b, server, v) {
  await siteApi(server, v, "/__reset", "POST");
  await b.newTab();
  await b.site.send("Network.clearBrowserCookies");
  const t = b.site;
  await t.goto(`https://${v.host}:${server.ports.https}/`);
  const w = await walkLogin(b, server, v);
  const detail = { steps: w.steps, said: w.said, errors: w.errors, events: w.events };
  const checks = [];
  const add = (key, name, want, got) => checks.push({ key, name, want, got, detail });
  if (v.expect.crossSite) add("fill", "a frame from another site: the tab's login is not put in it", false, w.filledUser || w.filledPw);
  else if (v.expect.fill !== undefined) add("fill", "password filled (and the username, unless the page asked for it alone)", v.expect.fill, w.filledPw && w.filledUser);
  if (v.expect.code !== undefined) add("code", v.expect.code ? "2FA code filled" : "a code Vulti does not have is left to the user", v.expect.code, w.filledCode);
  if (v.expect.signedIn !== undefined) add("signin", "signed in", v.expect.signedIn, w.signedIn);
  if (v.extras.includes("honeypot")) add("honeypot", "the hidden decoy box left empty", false, w.honeypot);
  return judge(v, checks);
}

// ------------------------------------------------------------------ main

function selected() {
  const ids = args.filter((a) => /^s\d+$/.test(a));
  const kinds = args.flatMap((a, i) => (args[i - 1] === "--kind" ? [a] : []));
  return SITES.filter((v) => {
    if (ids.length) return ids.includes(v.id);
    if (!kinds.length) return v.kind === "login";
    return kinds.some((k) => (k === "2fa" && v.kind === "login" && v.twofa !== "none") || (k === "login" && v.kind === "login" && v.twofa === "none"));
  });
}

if (flag("--list")) {
  for (const v of SITES.filter((x) => x.kind === "login")) console.log(`${v.id}  ${phoneSkip(v) ? "skip: " + phoneSkip(v) : "     "}  ${v.title}`);
  process.exit(0);
}

try { SERIAL = emulator(); } catch (e) { console.log(e.message); process.exit(2); }
if (args[0] === "prepare") {
  try { prepare(); } catch (e) { console.log(e.message); process.exit(2); }
  process.exit(0);
}

const chosen = selected();
const sites = chosen.filter((v) => !phoneSkip(v));
const server = await start({ httpsPort: 0, httpPort: 0 });
let b;
try { b = await chromium(true); } catch (e) { console.log(`Chromium on ${SERIAL}: ${e.message}`); server.close(); process.exit(2); }
console.log(`${sites.length} sites on ${SERIAL}, Chromium ${b.version}, Vulti's autofill service (${chosen.length - sites.length} left out: --list says why)`);
const counts = { pass: 0, fail: 0, gap: 0 };
const results = [];
for (const [i, v] of sites.entries()) {
  if (i % RESET_EVERY === 0) freshAllowance();
  let r;
  for (let attempt = 0; attempt < 2; attempt++) {
    try { r = await runSite(b, server, v); break; } catch (e) {
      r = { status: "fail", checks: [{ name: "the run", status: "fail", detail: String(e.stack || e).split("\n").slice(0, 3).join(" ") }] };
      // DevTools stopped answering: Chromium is restarted and the site tried once more.
      if (attempt || !/no answer/.test(String(e.message))) break;
      console.log(`          (Chromium stopped answering: restarting it, ${v.id} again)`);
      b.close();
      try { b = await chromium(true); } catch (e2) { r.checks[0].detail += ` / restart: ${e2.message}`; break; }
    }
  }
  counts[r.status]++;
  results.push({ id: v.id, title: v.title, ...r });
  console.log(`  ${{ pass: "ok  ", fail: "FAIL", gap: "gap " }[r.status]}  ${v.id}  ${v.title}`);
  for (const c of r.checks) {
    if (c.status === "fail") console.log(`          ✗ ${c.name}: wanted ${JSON.stringify(c.want)}, got ${JSON.stringify(c.got)}  ${JSON.stringify(c.detail).slice(0, VERBOSE ? 2000 : 300)}`);
    if (c.status === "fixed") console.log(`          ! ${c.name} works now: remove ANDROID_GAP.${v.id}.${c.key}`);
    if (c.status === "gap" && VERBOSE) console.log(`          ~ ${c.name}: ${c.gap}`);
  }
}
b.close();
server.close();
if (opt("--json")) fs.writeFileSync(opt("--json"), JSON.stringify(results, null, 1));
console.log(`${counts.pass} passed, ${counts.fail} failed, ${counts.gap} known gaps`);
process.exit(counts.fail ? 1 : 0);
