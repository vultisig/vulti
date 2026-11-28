# Vulti app screens v2

The same app on Mac, iPhone and Android. Owner's rules: minimal steps,
minimal text, one primary action per screen, and never leave the user
guessing what to do next (one short line of guidance where needed). System
fonts and colours, light and dark.

Words used the same way on every platform: **Unlock**, **Lock**, **Scan**,
**Get**, **Add**, **Save**, **Copy**, **Linked**.

## States

A device can hold several vaults and never lists them
(docs/APP-PROTOCOL.md, "Vaults on a device"). It therefore cannot know
whether it has any vault at all, and there is no "No vault" screen: every
device always starts on the locked home.

| State | What the device has in memory | Home screen |
|---|---|---|
| Locked | nothing | Locked home (below) |
| Unlocked | one vault, its key and its slot | That vault's list |

One vault per device can be its **main vault**: the one Get and Add (and
browser Fill and Save) use while locked. The first vault set up on a device
becomes its main vault.

## Vault name

Asked whenever this device starts an unlock or adds a vault. One screen: a
"Vault name" field, one primary button, Cancel.

- **Unlock**: the field starts empty, with no suggestions and no history
  (never prefilled, not even with "main"). Button "Unlock". Then biometrics /
  device passcode.
  - A vault with that name is here: the unlock QR, as below.
  - None here: "No vault named <name>". Mac: button **Add vault** (starts
    setup with that name). Phone: button **Scan** and the hint "Click Add
    vault on your Mac, then scan it". The screen for a wrong name and for a
    name that was never used are the same.
- **Add vault** (Mac only): the field is prefilled with "main". Button
  "Create". Then biometrics / device passcode. If a vault with that name is
  already on the Mac: a cross and "Already a vault with that name".
- Names are shown as `normalizeVaultName` returns them (lowercase).

## Adding a vault

- **Mac**: Add vault, the name, then the QR with "Scan with phone 1", then
  "Now scan with phone 2", then "Creating vault", then straight to the
  **unlocked, empty vault list**. Hint on the name screen: "Have 2 phones
  ready, on this Wi-Fi".
- **Phone**: Scan the Mac's QR (the name is in it), biometrics / device
  passcode ("Add vault <name>?"), "Finding Mac", then (first phone) a tick
  with "Paired / Now scan the Mac with your other phone", then "Creating
  vault", then the locked home.
- Not on Wi-Fi: the hint line says "No Wi-Fi. Join the Mac's network".

## Locked home (all three devices)

One screen. Get and Add are shown only when this device has a main vault;
without one the screen is just the Unlock part.

- **Get**: a site field ("Site, e.g. bank") and a "Get" button. On
  submit: biometrics / device passcode, then one quick-store lookup. A bare
  name ("bank") returns every login whose site has that name (bank.com,
  bank.co.uk); a full host ("bank.com") returns that site only.
  - Found: for each login, username and password (password masked, with
    reveal) each with a **Copy** button. Clears when leaving the screen;
    copied passwords are cleared from the clipboard after 60 s where the
    platform allows.
  - Not found: "None found" and an "Add" button prefilled with that site.
- **Add**: only offered under "None found". Opens a form with Site,
  Username, Password and "Save". This is a
  locked save: it goes into the vault log as a proposal and into this
  device's quick store, so Get works for it here straight away. After
  saving: "Saved. Joins the vault at next unlock."
- **Unlock**: Mac: "Unlock" (primary) and "Add vault" (secondary). Phone:
  "Scan" (scan another device's QR) as the primary, and "Unlock" (host the
  QR for another phone) as the secondary. Unlock always asks for the vault
  name first; Scan never does, because the QR carries it.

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
- This vault: its name, "Device N of 3", key storage ("Secure Enclave" /
  "StrongBox" / "Software").
- **Use for Get and Add**: a switch, on for the main vault. Turning it on
  makes this vault the main vault (replacing any other) and rebuilds the
  quick store from it. Turning it off removes the quick store, so the locked
  home shows only Unlock.
- **Delete vault** (red, confirm by typing DELETE): removes this
  vault from this device only (its slot; and, if it is the main vault, the
  quick store) and returns to the locked home. The device's identity key
  and quick key stay: other vaults use them. Line under it: "Your other two devices keep the vault."

## Unlock

1. Host: Unlock, the vault name, biometrics / passcode, then the QR.
2. Guest scans: biometrics / passcode ("Unlock <vault>?"), then "Finding
   <device>" and "Unlocking with <name>". No second question.
3. Both devices open the vault list and show "Linked to <name>".
4. Denied or failed: a cross with one line saying why, and "Done". A guest
   with no vault of that name: "No vault <vault> on this phone".

## Open in app (browser to Vulti)

The browser hands Vulti a site, and for saves a username and password.
Both always use the main vault; without one, Fill finds nothing and Save
answers "No vault".

- **Fill** = the Get flow for that site: biometrics, then the login is
  returned to the browser. No login: nothing is filled, and the user sees
  "None found".
- **Save** = the Add flow prefilled with site, username and password. If
  the device is unlocked it is saved as a normal (authenticated) entry;
  if locked, as a locked save.
