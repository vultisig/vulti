# Vulti app screens v2

The same app on Mac, iPhone and Android. Owner's rules: minimal steps,
minimal text, one primary action per screen, and never leave the user
guessing what to do next (one short line of guidance where needed). System
fonts and colours, light and dark.

Words used the same way on every platform: **Unlock**, **Lock**, **Scan**,
**Get**, **Add**, **Save**, **Copy**, **Linked**.

## States

| State | What the device has | Home screen |
|---|---|---|
| No vault | nothing | Mac: **Create vault**. Phone: **Scan** |
| Locked | key share, vault, quick store | Get + Add + Unlock (below) |
| Unlocked | the above plus the vault key in memory | Vault list |

## No vault

- **Mac**: button "Create vault"; hint "Have 2 phones ready, on this
  Wi-Fi". Then the QR with "Scan with phone 1", then "Now scan with
  phone 2", then "Creating vault", then straight to the **unlocked, empty
  vault list**.
- **Phone**: button "Scan"; hint "Click Create vault on your Mac first".
  Then "Finding Mac", then (first phone) a tick with "Paired / Now scan the
  Mac with your other phone", then "Creating vault", then the locked home.
- Not on Wi-Fi: the hint line says "No Wi-Fi. Join the Mac's network".

## Locked home (all three devices)

One screen:

- **Get**: a site field ("Site, e.g. bank.com") and a "Get" button. On
  submit: biometrics / device passcode, then one quick-store lookup.
  - Found: for each login, username and password (password masked, with
    reveal) each with a **Copy** button. Clears when leaving the screen;
    copied passwords are cleared from the clipboard after 60 s where the
    platform allows.
  - Not found: "None found" and an "Add" button prefilled with that site.
- **Add**: opens a form with Site, Username, Password and "Save". This is a
  locked save: it goes into the vault log as a proposal and into this
  device's quick store, so Get works for it here straight away. After
  saving: "Saved. Joins the vault at next unlock."
- **Unlock**: Mac: shows the QR with "Scan with a phone". Phone: two ways,
  "Scan" (scan another device's QR) as the primary, and "Show code" (host
  the QR for another phone) as the secondary.

## Unlocked: the vault list (identical on all three)

- Search field. Sort menu: **Name** (default), **Newest**, **Recently
  changed**.
- Row: site, username. Tap/click: detail with username, password (masked,
  reveal), Copy buttons, notes, "Added <date>", **Edit**, **Delete**
  (confirm).
- **+** adds an entry: Site, Username, Password, Notes. New entries have
  `quick = true` and `createdAt = now`. Edit keeps `id` and `createdAt`.
  The form has a "Quick access" switch (default on) for `quick`.
- **Link status**, always visible, small: a green dot and "Linked to
  <device name>", or a grey dot and "Not linked". Under it or on tap:
  "Synced <time>".
- **Pending saves**: if `reconcile` returns pending saves, show a banner
  "N saved logins to review"; each shows site, username and offers
  **Update**, **Keep both**, **Discard** (`SaveResolution.update` /
  `addAsNew` / `reject`).
- **Lock** button. Auto-lock after the idle time in Settings; phones also
  lock when the app goes to the background.
- An empty vault shows "No logins yet" and a prominent **+**.

## Settings (from the list; a gear)

- Auto-lock: 1 / 5 (default) / 15 minutes.
- This device: "Device N of 3", key storage ("Secure Enclave" /
  "StrongBox" / "Software").
- **Delete vault** (red, confirm by typing DELETE): wipes this device only
  (key share, vault, log, quick store, identity key) and returns to "No
  vault". Line under it: "Your other two devices keep the vault."

## Unlock

1. Host shows the QR. A phone host asks for biometrics first.
2. Guest scans: "Finding <device>" then "Unlock with <name>?" with
   biometrics / passcode.
3. Both devices open the vault list and show "Linked to <name>".
4. Denied or failed: a cross with one line saying why, and "Done".

## Open in app (browser to Vulti)

The browser hands Vulti a site, and for saves a username and password.

- **Fill** = the Get flow for that site: biometrics, then the login is
  returned to the browser. No login: nothing is filled, and the user sees
  "None found".
- **Save** = the Add flow prefilled with site, username and password. If
  the device is unlocked it is saved as a normal (authenticated) entry;
  if locked, as a locked save.
