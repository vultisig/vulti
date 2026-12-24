// An AI agent's password change, end to end, in real installed browsers:
// the agent talks to the installed `vulti-relay mcp` as Claude or Cursor
// does, Vulti's own extension (extension/, unchanged) runs in the browser,
// the browser starts the installed relay for it, and the site is one of
// flows/sites. check.py runs this next to the app and answers its sheets.
//
//   node agent.mjs <relay> [--headless] <browser> [<browser> ...]
//
// It says on stdout what check.py has to do: LOGIN (save this login), ASKED
// (allow the agent), CHANGED (the site's password now; is it Vulti's?).
//
// Branded Chrome and Brave ignore --load-extension, so the extension is
// loaded as a developer would, over CDP (Extensions.loadUnpacked), which they
// allow only on a debugging pipe.
import { spawn } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import readline from "node:readline";
import { fileURLToPath } from "node:url";
import { ACCOUNT, SITES } from "../../flows/sites/catalog.mjs";
import { start } from "../../flows/sites/server.mjs";

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../..");
const [relay, ...rest] = process.argv.slice(2);
const headless = rest.includes("--headless");
const browsers = rest.filter((a) => a !== "--headless");
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const check = (ok, what) => { if (!ok) throw new Error(what); };
const answers = readline.createInterface({ input: process.stdin })[Symbol.asyncIterator]();
const say = async (word, data, wanted) => {
  console.log(`${word} ${JSON.stringify(data)}`);
  if (wanted) { const a = await answers.next(); check(!a.done && a.value === wanted, `${word}: ${a.value}`); }
};
async function until(what, get, ms = 20000) {
  for (const end = Date.now() + ms; ;) {
    const got = await get();
    if (got) return got;
    check(Date.now() < end, `timed out: ${what}`);
    await sleep(100);
  }
}

// ------------------------------------------------------------------ the agent: MCP over the relay's stdio

function agent() {
  const p = spawn(relay, ["mcp"], { stdio: ["pipe", "pipe", "inherit"] });
  const waiting = new Map();
  let id = 0;
  readline.createInterface({ input: p.stdout }).on("line", (line) => {
    const m = JSON.parse(line);
    waiting.get(m.id)?.(m);
    waiting.delete(m.id);
  });
  const send = (method, params) => new Promise((resolve, reject) => {
    const mine = ++id;
    waiting.set(mine, (m) => (m.error ? reject(new Error(`${method}: ${m.error.message}`)) : resolve(m.result)));
    p.stdin.write(`${JSON.stringify({ jsonrpc: "2.0", id: mine, method, params })}\n`);
    setTimeout(() => reject(new Error(`${method}: no answer`)), 60000).unref();
  });
  return {
    send,
    async tool(name, args = {}) {
      const r = await send("tools/call", { name, arguments: args });
      check(!r.isError, `${name}: ${r.content?.[0]?.text}`);
      return r.structuredContent;
    },
    close: () => p.kill(),
  };
}

/** What a program that starts the relay itself gets for an armed fill. */
function askWithoutBrowser(host) {
  return new Promise((resolve, reject) => {
    const p = spawn(relay, [], { stdio: ["pipe", "pipe", "inherit"] });
    const body = Buffer.from(JSON.stringify({ type: "agent-fill", host }));
    const head = Buffer.alloc(4);
    head.writeUInt32LE(body.length);
    let got = Buffer.alloc(0);
    const timer = setTimeout(() => { p.kill(); reject(new Error("the relay did not answer")); }, 20000);
    p.stdout.on("data", (d) => {
      got = Buffer.concat([got, d]);
      if (got.length < 4 || got.length < 4 + got.readUInt32LE(0)) return;
      clearTimeout(timer);
      p.kill();
      resolve(JSON.parse(got.subarray(4).toString()));
    });
    p.stdin.write(Buffer.concat([head, body]));
  });
}

// ------------------------------------------------------------------ the browser, over a debugging pipe

async function launch(bin) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "vulti-agent-"));
  if (process.platform === "linux") {
    // With a profile of its own a Linux browser looks for hosts in that profile, not in ~/.config: the app's own file goes there.
    const config = process.env.XDG_CONFIG_HOME || path.join(os.homedir(), ".config");
    fs.cpSync(path.join(config, "chromium/NativeMessagingHosts"), path.join(dir, "NativeMessagingHosts"), { recursive: true });
  }
  const p = spawn(bin, [
    "--remote-debugging-pipe", "--enable-unsafe-extension-debugging", `--user-data-dir=${dir}`,
    ...(headless ? ["--headless=new"] : []), ...(process.getuid?.() === 0 ? ["--no-sandbox"] : []),
    "--host-resolver-rules=MAP *.vulti.test 127.0.0.1", "--ignore-certificate-errors",
    "--no-first-run", "--no-default-browser-check", "--disable-sync", "--password-store=basic", "about:blank",
  ], { stdio: ["ignore", "ignore", "ignore", "pipe", "pipe"] });
  const [, , , out, back] = p.stdio;
  const waiting = new Map();
  let id = 0, rest = "";
  back.setEncoding("utf8");
  back.on("data", (d) => {
    const parts = (rest + d).split("\0");
    rest = parts.pop();
    for (const m of parts.map((x) => JSON.parse(x))) {
      const w = waiting.get(m.id);
      waiting.delete(m.id);
      if (w) m.error ? w.reject(new Error(`${w.method}: ${m.error.message}`)) : w.resolve(m.result);
    }
  });
  out.on("error", () => {});
  back.on("error", () => {});
  const send = (method, params = {}, sessionId) => new Promise((resolve, reject) => {
    const mine = ++id;
    waiting.set(mine, { resolve, reject, method });
    out.write(`${JSON.stringify({ id: mine, method, params, sessionId })}\0`);
    setTimeout(() => reject(new Error(`${method}: no answer`)), 30000).unref();
  });
  const evaluate = async (targetId, expression) => {
    const { sessionId } = await send("Target.attachToTarget", { targetId, flatten: true });
    const r = await send("Runtime.evaluate", { expression, returnByValue: true, awaitPromise: true }, sessionId);
    check(!r.exceptionDetails, r.exceptionDetails?.exception?.description);
    return r.result.value;
  };
  return {
    send,
    eval: evaluate,
    async tab(url) {
      const { targetId } = await send("Target.createTarget", { url });
      return { eval: (expression) => evaluate(targetId, expression) };
    },
    async close() {
      const gone = new Promise((r) => p.once("exit", r));
      await Promise.race([send("Browser.close").catch(() => {}), sleep(3000)]);
      await Promise.race([gone, sleep(5000)]);
      p.kill();
      fs.rmSync(dir, { recursive: true, force: true, maxRetries: 10, retryDelay: 300 });
    },
  };
}

// ------------------------------------------------------------------ the change

const site = SITES.find((v) => v.kind === "change" && v.style === "ac");
const server = await start({ httpsPort: 0, httpPort: 0 });
const base = `https://${site.host}:${server.ports.https}`;

async function change(bin) {
  const a = agent();
  const b = await launch(bin);
  try {
    const version = (await b.send("Browser.getVersion")).product;
    const { id } = await b.send("Extensions.loadUnpacked", { path: path.join(root, "extension") });
    console.log(`${bin}: ${version}, extension ${id}`);

    const events = await b.tab(`${base}/__events`);
    const changes = async () => (await events.eval("fetch('/__events').then((r) => r.json())")).filter((e) => e.type === "changed");
    const before = (await until("the site", () => changes().catch(() => null))).length;

    await a.send("initialize", { protocolVersion: "2025-06-18", capabilities: {}, clientInfo: { name: "update-check", version: "1" } });
    const access = a.tool("vulti_request_access", { reason: "Change a password" });
    await say("ASKED", {});
    const { logins } = await access;
    check(logins.length === 1, `the agent was allowed ${logins.length} logins`);
    const { rotation_id } = await a.tool("vulti_start_rotation", { login_id: logins[0].login_id });
    await a.tool("vulti_arm_fill", { rotation_id, form: "change" });

    // Armed, and asked by a program that is no browser: no password (docs/AUDIT.md V-01), and the change waits on.
    const refused = await askWithoutBrowser(site.host);
    check(refused.ok && refused.fill === null, "a program that is not a browser got the fill");

    const page = await b.tab(`${base}/__signin?next=/account/password`);
    let status;
    try {
      // ("filled" is said once the extension has the passwords, and what it did with them a moment later.)
      await until("the extension fills the form", async () => {
        status = await a.tool("vulti_rotation_status", { rotation_id });
        return status.state === "filled" && status.filled;
      });
    } catch (e) {
      // What the extension itself hears from the app: its own worker, asked the same.
      const { targetInfos } = await b.send("Target.getTargets");
      const worker = targetInfos.find((t) => t.type === "service_worker" && t.url.includes(id));
      const heard = worker ? await b.eval(worker.targetId, `native({ type: "status" }).then(JSON.stringify, String)`).catch(String) : "no worker";
      throw new Error(`${e.message}; the change is ${JSON.stringify(status)}, the page ${await page.eval("location.href")}, the extension hears ${heard}`);
    }
    check(status.filled.current_password && status.filled.new_password_fields === 2, `filled: ${JSON.stringify(status.filled)}`);
    await page.eval(`document.querySelector("[data-submit]").click()`);
    const taken = await until("the site takes the new password", async () => (await changes())[before]);
    await until("the extension says the form is gone", async () => (await a.tool("vulti_rotation_status", { rotation_id })).filled.after_submit?.left_form);
    const { state } = await a.tool("vulti_commit_rotation", { rotation_id });
    check(state === "committed", `commit: ${state}`);
    await say("CHANGED", { password: taken.password }, "checked");
    await a.tool("vulti_end_session");
    console.log(`ok    ${version}`);
    return true;
  } catch (e) {
    console.log(`FAIL  ${bin}: ${e.message}`);
    return false;
  } finally {
    a.close();
    await b.close();
  }
}

await say("LOGIN", { site: site.host, username: ACCOUNT.username, password: ACCOUNT.password }, "saved");
let ok = true;
for (const bin of browsers) ok = (await change(bin)) && ok;
process.exit(ok ? 0 : 1);
