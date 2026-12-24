// Chromium over the DevTools protocol, for drivers/android-sites.mjs
// (Chromium on an Android emulator, the autofill service). drivers/sites.mjs
// keeps its own tab helpers, which also watch what boxes held across pages. A site tab is driven like a user: its own clicks, typing and
// Enter are trusted input; what it holds is read in an isolated world.
export const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

export function connect(url) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(url);
    let id = 0;
    const waiting = new Map();
    ws.onmessage = (e) => {
      const m = JSON.parse(e.data);
      if (m.id && waiting.has(m.id)) {
        const { res, rej } = waiting.get(m.id); waiting.delete(m.id);
        m.error ? rej(new Error(`${m.error.message} ${m.error.data || ""}`)) : res(m.result);
      }
    };
    ws.onerror = reject;
    ws.onopen = () => resolve({
      send: (method, params = {}, sessionId) => new Promise((res, rej) => {
        const mid = ++id; waiting.set(mid, { res, rej });
        ws.send(JSON.stringify({ id: mid, method, params, ...(sessionId ? { sessionId } : {}) }));
        setTimeout(() => { if (waiting.has(mid)) { waiting.delete(mid); rej(new Error(`${method}: no answer: ${JSON.stringify(params).slice(0, 160)}`)); } }, 20000);
      }),
      close: () => ws.close(),
    });
  });
}

// A page target (a site tab, the popup, the harness page) driven over CDP.
export async function target(cdp, targetId) {
  const { sessionId } = await cdp.send("Target.attachToTarget", { targetId, flatten: true });
  const send = (m, p) => cdp.send(m, p, sessionId);
  await send("Runtime.enable");
  const t = {
    targetId, send,
    async eval(expression) {
      const r = await send("Runtime.evaluate", { expression, awaitPromise: true, returnByValue: true });
      if (r.exceptionDetails) throw new Error(r.exceptionDetails.exception?.description || r.exceptionDetails.text);
      return r.result.value;
    },
  };
  return t;
}

// The site's tab, driven like a user.
export async function siteTab(cdp, targetId) {
  const t = await target(cdp, targetId);
  await t.send("Page.enable"); await t.send("Network.enable");
  Object.assign(t, {
    async goto(url) { await t.send("Page.navigate", { url }); await t.settle(); },
    // Wait for the page to stop changing: loaded, not "loading", no pending navigation.
    async settle(ms = 6000) {
      const end = Date.now() + ms;
      let last = "";
      while (Date.now() < end) {
        await sleep(120);
        let now;
        try { now = await t.eval(`document.readyState + "|" + location.href + "|" + (document.body && document.body.dataset.step)`); } catch { continue; }
        if (now === last && now.startsWith("complete") && !now.endsWith("|loading")) return now.split("|")[2];
        last = now;
      }
      return last.split("|")[2] || null;
    },
    // The first visible element matching sel, in the page, open shadow roots and same-origin frames: its centre
    // (with reveal, after scrolling it into view; frames' offsets are read after the scroll).
    async find(sel, reveal = false) {
      return t.eval(`(() => { const out = [];
        const walk = (root, ox, oy) => {
          for (const el of root.querySelectorAll(${JSON.stringify(sel)})) { let r = el.getBoundingClientRect();
            if (!r.width || !r.height || getComputedStyle(el).visibility === 'hidden') continue;
            // reveal: scrolled into view first, as a person scrolls to it (a phone-sized page, a long one).
            if (${reveal} && !out.length) { el.scrollIntoView({ block: 'center', inline: 'center' }); r = el.getBoundingClientRect(); }
            out.push({ x: ox + r.x + r.width / 2, y: oy + r.y + r.height / 2 }); }
          for (const h of root.querySelectorAll('*')) if (h.shadowRoot) walk(h.shadowRoot, ox, oy);
          for (const f of root.querySelectorAll('iframe')) { try { const fr = f.getBoundingClientRect(); if (f.contentDocument) walk(f.contentDocument, ox + fr.x + f.clientLeft, oy + fr.y + f.clientTop); } catch {} }
        };
        walk(document, 0, 0);
        // Input events are placed in the visual viewport: on a zoomed phone page it is offset from the layout one.
        const vv = window.visualViewport, p = out[0];
        return p ? { x: p.x - (vv ? vv.offsetLeft : 0), y: p.y - (vv ? vv.offsetTop : 0) } : null; })()`);
    },
    // Values of the boxes with data-role=role, in the page, shadow roots and frames (other sites' frames too, through CDP).
    async values(role) {
      const out = [];
      const { frameTree } = await t.send("Page.getFrameTree");
      const frames = [];
      const walk = (n) => { frames.push(n.frame); (n.childFrames || []).forEach(walk); };
      walk(frameTree);
      for (const f of frames) {
        const { executionContextId } = await t.send("Page.createIsolatedWorld", { frameId: f.id, worldName: "harness-read" }).catch(() => ({}));
        if (!executionContextId) continue;
        const r = await t.send("Runtime.evaluate", { contextId: executionContextId, returnByValue: true, expression: `(() => { const out = [];
          const walk = (root) => { for (const el of root.querySelectorAll('[data-role="${role}"]')) out.push(el.value);
            for (const h of root.querySelectorAll('*')) if (h.shadowRoot) walk(h.shadowRoot); };
          walk(document); return out; })()` }).catch(() => null);
        out.push(...(r?.result?.value || []));
      }
      return out;
    },
    async click(sel) {
      if (!(await t.find(sel, true))) return false;
      const p = await t.find(sel); // measured again: a frame may have moved with the scroll
      if (!p) return false;
      for (const type of ["mouseMoved", "mousePressed", "mouseReleased"]) {
        await t.send("Input.dispatchMouseEvent", { type, x: p.x, y: p.y, button: "left", clickCount: 1 });
      }
      return true;
    },
    async type(sel, text) {
      if (!(await t.click(sel))) return false;
      await t.send("Input.insertText", { text });
      return true;
    },
    async enter(sel) {
      if (sel) await t.click(sel);
      const k = { key: "Enter", code: "Enter", windowsVirtualKeyCode: 13, nativeVirtualKeyCode: 13 };
      await t.send("Input.dispatchKeyEvent", { type: "rawKeyDown", ...k });
      await t.send("Input.dispatchKeyEvent", { type: "char", text: "\r", ...k });
      await t.send("Input.dispatchKeyEvent", { type: "keyUp", ...k });
    },
    step: () => t.eval("document.body && document.body.dataset.step"),
    href: () => t.eval("location.href"),
  });
  return t;
}
