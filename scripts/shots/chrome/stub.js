// Demo stand-in for the extension's worker (background.js) and the Vulti app,
// for the Chrome Web Store screenshots only: the popup's own HTML and code run
// unchanged and get these replies. The scene is the page's ?scene= value;
// scene.js then presses what a user would. chrome-shots.sh fills in POPUP_API.
const scene = new URLSearchParams(location.search).get("scene") || "home";
const host = { home: "github.com", list: "amazon.com", account: "github.com", search: "github.com" }[scene] || "github.com";
const accounts = {
  "alexmorgan": { username: "alexmorgan", password: "q7-Vb!r2Lw9mTz", filledUser: true, filledPassword: true, filledCode: true,
                  totp: { code: "686418", period: 30, remaining: 21 } },
  "alex@morgan.example": { username: "alex@morgan.example", password: "x2!Kp9wQe-Rt4m", filledUser: true, filledPassword: true },
  "family@morgan.example": { username: "family@morgan.example", password: "Lm8_v3Qz!s0Pte", filledUser: true, filledPassword: true },
};
const replies = {
  state: () => ({ api: POPUP_API, host, app: "mac" }),
  fill: () => host === "amazon.com"
    ? { ok: true, count: 2, usernames: ["alex@morgan.example", "family@morgan.example"], recent: [true, false] }
    : { ok: true, count: 1, ...accounts.alexmorgan },
  "fill-choice": (m) => ({ ok: true, ...accounts[m.username] }),
  find: () => ({ ok: true, logins: [
    { site: "github.com", username: "alexmorgan", password: "q7-Vb!r2Lw9mTz" },
    { site: "gitlab.com", username: "alex.morgan", password: "Wn4!pZ8r-Qe2Lm" },
  ] }),
  "code-ask-status": () => ({ ok: true }),
};
window.chrome = {
  runtime: { sendMessage: async (m) => (replies[m.type] || (() => ({ ok: true })))(m), reload() {} },
  commands: { getAll: async () => [{ name: "fill", shortcut: "⌘⇧L" }] },
};
