// Presses what a user would for each screenshot (see stub.js).
const go = async () => {
  await new Promise((r) => setTimeout(r, 300));
  const q = (id) => document.getElementById(id);
  if (scene === "account" || scene === "list") q("get").click();
  if (scene === "search") { q("search").value = "git"; q("search").dispatchEvent(new Event("input")); q("search-go").click(); }
};
go();
