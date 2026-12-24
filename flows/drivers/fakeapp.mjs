// The Vulti app as the extension sees it, for flows/drivers/sites.mjs: it
// answers the extension's messages (query, used, save, edit, generate,
// cards, add-code, code-ask, code-ask-status, find, status) from a vault the
// test sets up, and records every message.
//
// A second device: a login's code that this device does not hold. Two
// ways, as in the apps:
//   "elsewhere": a code that needs two devices (docs/SPEC.md 6.23). Get on
//     this device asks the vault's other device; the user presses Send code
//     there, and the code comes back and is filled.
//   "owner": a login shared with this device whose code its owner keeps
//     (docs/SPEC.md 6.30). Ask owner for code asks the owner's device.
// The other device answers after `answerMs`: it sends the live TOTP of the
// login's secret (worked out when it answers, as the real one does), or
// declines, or never answers.
import http from "node:http";
import { CARD } from "../sites/catalog.mjs";
import { totp } from "../sites/totp.mjs";

const STEP = 30;

export class OtherDevice {
  constructor() {
    this.answer = "send"; // send, decline, silent
    this.answerMs = 1500;
    this.asks = new Map();
    this.n = 0;
  }
  ask(kind, login) {
    const id = `ask-${++this.n}`;
    this.asks.set(id, { id, kind, login, at: Date.now(), state: "asking", code: null });
    return id;
  }
  status(id) {
    const a = this.asks.get(id);
    if (!a) return { ok: true, state: "ended" };
    if (a.state === "asking" && Date.now() - a.at >= this.answerMs && this.answer !== "silent") {
      if (this.answer === "send") {
        a.state = "given";
        const digits = a.login.digits || 6, now = Math.floor(Date.now() / 1000);
        // As the apps send it: until when it lasts, and the one after it.
        a.until = now - (now % STEP) + STEP;
        a.code = totp(a.login.secret, { digits });
        a.next = totp(a.login.secret, { digits, at: a.until * 1000 });
      } else a.state = "declined";
    }
    if (a.state === "given") {
      return { ok: true, state: "given", code: a.code, remaining: a.until - Math.floor(Date.now() / 1000), next: a.next };
    }
    return { ok: true, state: a.state };
  }
}

export class FakeApp {
  constructor() {
    this.device = new OtherDevice();
    this.reset();
  }
  // logins: [{ host, username, password, secret?, digits?, code: "here" | "elsewhere" | "owner" | undefined, recent? }]
  reset(logins = []) {
    this.logins = logins.map((l) => ({ ...l }));
    this.queries = 0;
    this.locked = undefined;
    this.log = [];
    this.saved = [];
    this.edits = [];
    this.codesAdded = [];
    this.generated = [];
    this.onQuery = null;
    this.agent = null; // an armed rotation: { host, form, username, current, new }
    this.agentReports = [];
    this.qrOnPage = true; // a test's hook: runs before the query is answered (the tab moving meanwhile)
    this.device.asks.clear();
    this.device.answer = "send";
  }
  forHost(host) {
    return this.logins.filter((l) => l.host === host);
  }
  async handle(m) {
    this.log.push(m);
    switch (m.type) {
      case "status":
        return { ok: true, ...(typeof this.locked === "boolean" ? { locked: this.locked } : {}) };
      // Each host's site. Every host here is under .test, which is one suffix: the last two names.
      case "agent-sites":
        return { ok: true, sites: m.hosts.map((h) => (h.endsWith(".test") ? h.split(".").slice(-2).join(".") : null)) };
      case "query": {
        this.queries = (this.queries || 0) + 1;
        if (this.onQuery) await this.onQuery(m);
        const now = Math.floor(Date.now() / 1000);
        return {
          ok: true,
          credentials: this.forHost(m.host).map((l) => ({
            username: l.username,
            password: l.password,
            ...(l.recent ? { recent: true } : {}),
            ...(l.secret && l.code === "here" ? { totp: { code: totp(l.secret, { digits: l.digits || 6 }), remaining: STEP - (now % STEP), ...(this.nextCode ? { next: totp(l.secret, { digits: l.digits || 6, at: (now - (now % STEP) + STEP) * 1000 }), period: STEP } : {}) } } : {}),
            // Unlocked here, the vault's whole code is this device's to give.
            ...(l.code === "elsewhere" && this.locked === false && l.secret ? { totp: { code: totp(l.secret, { digits: l.digits || 6 }), remaining: STEP - (now % STEP) } } : {}),
            ...(l.code === "elsewhere" && this.locked !== false ? { codeElsewhere: true } : {}),
            ...(l.code === "owner" ? { ownerCode: true } : {}),
          })),
        };
      }
      case "used": {
        const l = this.forHost(m.host).find((x) => x.username === m.username);
        if (l && l.code === "elsewhere") return { ok: true, codeId: this.device.ask("elsewhere", l) };
        // Used on another site: that site joins the login's alternate sites.
        return { ok: true, ...(m.on ? { added: true } : {}) };
      }
      case "code-ask": {
        const l = this.forHost(m.host).find((x) => x.username === m.username) || this.forHost(m.host)[0];
        if (!l || l.code !== "owner") return { ok: false, error: "This login's code is not kept by another member" };
        return { ok: true, id: this.device.ask("owner", l) };
      }
      case "code-ask-status":
        return this.device.status(m.id);
      case "save": {
        this.saved.push({ host: m.host, username: m.username, password: m.password, url: m.url });
        const l = this.forHost(m.host).find((x) => x.username === m.username);
        if (l) l.password = m.password;
        else this.logins.push({ host: m.host, username: m.username, password: m.password });
        return { ok: true, username: m.username, host: m.host };
      }
      case "edit": {
        this.edits.push(m);
        const l = this.forHost(m.host).find((x) => x.username === m.username);
        if (!l) return { ok: false, error: "This login is no longer saved for this site." };
        if (m.new_username) l.username = m.new_username;
        if (m.password) l.password = m.password;
        return { ok: true };
      }
      case "generate": {
        // The app's kept options, changed by a style that comes with the ask; `max` is for that one password.
        const st = (this.genStyle = { words: 3, digits: true, special: true, ...(this.genStyle || {}), ...(m.style || {}) });
        this.genAsks = [...(this.genAsks || []), m.style || null];
        let p = `Gen-${Math.random().toString(36).slice(2, 8)}-${Math.random().toString(36).slice(2, 8)}-7Q`;
        if (st.max) p = p.slice(0, st.max);
        const { max, ...kept } = st;
        this.genStyle = kept;
        this.generated.push(p);
        return { ok: true, password: p, style: kept };
      }
      case "cards":
        return { ok: true, cards: [{ ...CARD, name: "Visa" }] };
      case "add-code": {
        this.codesAdded.push({ host: m.host, username: m.username, images: (m.images || []).length, text: m.text });
        // The app reads the pictures for a QR code. This one cannot decode them: the test says
        // whether the page shows one (qrOnPage), and a picture is taken as it only then.
        if (!m.text && !((m.images || []).length && this.qrOnPage)) return { ok: false, error: "no-code" };
        const l = (m.username && this.forHost(m.host).find((x) => x.username === m.username)) || this.forHost(m.host)[0];
        if (!l) return { ok: false, error: "No login for this site" };
        return { ok: true, username: l.username };
      }
      // The search: logins of other sites (`findable`, set by a test).
      case "find":
        return { ok: true, logins: this.findable || [] };
      // An agent's armed fill (docs/SPEC.md 6.22): given while armed, and armed
      // again when the extension reports that no password went in.
      case "agent-fill": {
        const a = this.agent;
        // The login's site: its host, or a host under it (the app goes by the public suffix list).
        if (!a || a.state !== "armed" || !(a.host === m.host || String(m.host).endsWith("." + a.host))) return { ok: true, fill: null };
        a.state = "filled";
        // Each arm its own id: a report that comes late for an earlier site's arm is not this one's.
        a.rotation = `r${(this.agentSeq = (this.agentSeq || 0) + 1)}`;
        this.agentAfter = null;
        return { ok: true, fill: { rotation: a.rotation, form: a.form, username: a.username, current: a.current, new: a.new || "" } };
      }
      case "agent-filled": {
        const a = this.agent;
        // After the fill that ended the arm: what the page did once the form was sent.
        if (a && m.rotation !== a.rotation) return { ok: true };
        if (a && a.state === "done" && m.filled.after_submit) { this.agentAfter = m.filled.after_submit; return { ok: true }; }
        if (!a || a.state !== "filled") return { ok: true };
        this.agentReports.push(m.filled);
        a.state = !m.filled.current_password && !m.filled.new_password_fields ? "armed" : "done";
        return { ok: true };
      }
      default:
        return { ok: false, error: "unrecognised request" };
    }
  }
  // An http server the test extension's native() posts to.
  listen() {
    return new Promise((resolve) => {
      this.server = http.createServer((req, res) => {
        let b = "";
        req.on("data", (c) => (b += c));
        req.on("end", async () => {
          let reply;
          try {
            reply = await this.handle(JSON.parse(b));
          } catch (e) {
            reply = { ok: false, error: String(e) };
          }
          res.setHeader("Content-Type", "application/json");
          res.end(JSON.stringify(reply));
        });
      }).listen(0, "127.0.0.1", () => resolve(this.server.address().port));
    });
  }
  close() {
    this.server?.close();
  }
}
