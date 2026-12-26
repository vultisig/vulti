# Vulti app screens

The screens of the same app on Mac and iPhone (`apple/`), Android
(`android/`), and Windows and Linux (`desktop/`, which show the Mac's
screens). On Windows and Linux "this Mac" reads "this computer", and an
account on the Mac is an account on this computer ("Windows account",
"Linux account"). The wire protocol behind these screens is
`docs/APP-PROTOCOL.md`; the design and its security properties are
`docs/SPEC.md`.

Owner's rules: minimal steps, minimal text, one primary action per screen,
and never leave the user guessing what to do next (one short line of
guidance where needed). System fonts and colours, light and dark.

Words used the same way on every platform: **Unlock**, **Lock**, **Scan**,
**Get**, **Add**, **Save**, **Copy**, **Linked**, **Open**, **Export**.

## Where each feature exists

Everything below is on every platform except:

| Feature | Not on |
|---|---|
| Credential exchange import ("Export to app") | everything but iOS / macOS 26+ |
| Passkeys | Windows, Linux; Android before 14 |
| Share sheet | Mac, Windows, Linux |
| Take Photo | Mac (Continuity Camera instead) |
| Agent access (an AI agent changes passwords) | iPhone, Android |
| SSH agent, and **New key on this Mac** | everything but the Mac |
| SSH keys two devices sign with: making one, and answering an ask | Android, Windows, Linux (not built yet) |
| Co-signers (SPEC.md 6.35); the watch apps (watchOS, Wear OS), which are only co-signers | iPhone with Apple Watch, Android phone with a Wear OS watch (the rest not built yet) |

## States

The apps show the locked home when a vault is present. They can also
offer to create or join a vault when there is none. The UI does not
list stored vault names. See [the app protocol](APP-PROTOCOL.md) for
the distinction between stored slots and the active vault.

| State | Access on this device | Home screen |
|---|---|---|
| Locked | No full session. Approved Get can return several matches from the local quick store. | Locked home |
| Unlocked | A full session holds the selected vault's secret and derived keys in memory. | That vault's list |

One vault per device can be its **main vault**: the one Get and Add (and
browser Fill and Save) use while locked. The first vault set up on a device
becomes its main vault.

## Vault name

The app looks up the normalized vault name. An unrecognized valid name
selects the decoy when one is present. Both paths still need the usual
approval and two matching shares to unlock. Changing capitalization or
adding extra spaces can leave the normalized name unchanged.

Asked whenever this device starts an unlock or adds a vault. One screen: a
"Vault name" field, one primary button, Cancel. The field always starts
empty, with no suggestions and no history.

- **Unlock**: button "Unlock". Then biometrics / device passcode, then the
  unlock QR, whatever was typed.
- **A device with no vault at all** is the only one that says so: "No
  vault on this device", hint "Create one with that name? Choose your
  setup", the setups of "Adding a vault", **Scan instead** and Cancel. A
  setup goes on to "Type the name again": "Vault name again", the warning
  "This name can't be recovered", **Create vault** (enabled once both names
  match), which starts setup with that name, and Back.
- Names are shown as `normalizeVaultName` returns them (lowercase).

## Decoy vault

Managed from inside the real vault. The decoy shows copies of the logins
the user chose and, unless turned off, the retired logins (SPEC.md 6.12). **The decoy vault has every screen and
control below too**, with nothing in its own "decoy" filter: nothing on any
screen says which of the two is open.

- **Filter pill** at the top of the list, three segments: `<vault name>` |
  `shared` | `decoy`. On a device someone shares with, a separate `with me`
  capsule sits at the right end of the same row (gold when chosen; tap
  again for everything), apart from this vault's segments. The first shows everything; `shared` only what other people get
  (see "Sharing"); `decoy` only what is in the decoy; `with me` what is
  shared with this device. Search and sort apply within each. The (?)
  beside it follows the pill: Your vault, Sharing (`shared`, `with me`) or
  The decoy vault. With `decoy` chosen, one quiet line under the pill:
  "Hold Get while locked to find only what the decoy shows." The decoy
  help repeats that line. Holding Get also searches incoming shared logins.
- **Row label**: an item that is in the decoy has a small "decoy" pill on
  its row.
- **Add / remove**: swipe a row (Mac: right-click) for **Add to decoy** /
  **Remove from decoy**; the same as a switch "Show in decoy" on the item's
  detail. No confirmation. Cards, IDs, Wi-Fi, notes and SSH keys can be in
  the decoy like logins. Files cannot be in the decoy and offer neither.
- **Use retired logins as decoy** (Settings, section **Decoy**; SPEC.md
  6.12): a switch, on by default, with "The decoy vault also shows every
  retired login." On, the decoy holds every retired login besides the ones
  chosen, as ordinary logins (in its list, no retired pill; Get held finds
  them), so the decoy fills itself as logins are retired. It is saved in
  the vault and syncs; off takes out the retired logins that were not
  chosen. While it is on, the real vault's `decoy` segment lists the
  retired logins too (by kind and search like the rest, each with its
  "retired <date>" and "decoy" pills; the only list besides sort Retired
  that shows them), and each has its
  **Show in decoy** (on) and Add / Remove from decoy disabled, as
  "Shared" is while its kind's switch is on (see "Sharing"). The decoy vault's own Settings has
  the same switch, on its own state.
- Inside the decoy vault all of this is present and works on what the decoy
  holds (the pill shows the name as typed). Settings are the same too;
  Delete vault there removes that vault and its decoy from the device (with
  two vaults, the other one stays).

## Sharing

The owner chooses what to share and people to share it with
(docs/APP-PROTOCOL.md, "Sharing"). Anything in the vault can be shared:
logins, secure notes, cards, IDs, Wi-Fi networks, SSH keys and files, one
by one or a whole kind at once (SPEC.md 6.11). Everyone the owner shares
with gets the same set. Those people can Get what is shared on their own
device. They can Edit shared logins and notes and Add new logins; every
change reaches the owner, who takes it in. Cards, IDs, Wi-Fi networks, SSH
keys and files they can only look at. They cannot unlock, list or delete,
and they never see anything that is not shared. A card goes without its
CVV and PIN and an SSH key without its private key; one-time codes are
never shared, and neither are the photos kept with a card or an ID.

**In the owner's vault (unlocked):**

- **Row label**: a shared item has a small "shared" pill on its row.
- **Add / remove**: swipe a row (Mac: right-click) for **Share** / **Stop
  sharing**; the same as a switch "Shared" on the item's detail. No
  confirmation. Every entry that can be shared has them
  (`shareableKinds`): logins, secure notes (its row's menu, and **Shared**
  in the note's own ⋯ menu), cards, IDs, Wi-Fi networks, SSH keys and
  files. An entry that cannot be shared offers neither: a login with only
  a passkey or only a one-time code, a retired entry, and a photo kept
  with a card or an ID. While the entry's kind is switched on in Settings,
  Sharing (below) the entry is shared anyway: the switch shows on and
  disabled, and the row offers neither Share nor Stop sharing.
- **The `shared` filter** (the middle segment of the pill) is where
  sharing is run from. Above its list:
  - the button **Show share code**: a QR with "Scan with their device" and
    the hint "Only the first time. After that it updates on its own while both have Vulti open". Under
    the QR, **Copy code** and **Send code…** (the share sheet; on Windows and
    Linux, a new email with the code) give the same code as text, for a device that cannot scan,
    such as an AI agent on its own server (REMOTE-AGENT.md), with "Keep this
    open until they answer". The copy is cleared like a copied password. When
    a new phone scans: "Share with <name>?", **Share** / **Don't**; then
    the same picture as on that phone, from this side: this device and
    theirs with the link between them, and under it three steps (scanned,
    their OK, sent). While their phone asks its user, it pulses with a "?"
    and "Confirm on <name>"; then logins flow to it with a bar and "n /
    total" as it reports them ("Sending to <name>"); at the end both tick,
    "Shared with <name>", **Done**. A failure marks its step red with the
    reason. A phone that already shares gets its update with no question,
    and the same picture. Shared files follow the logins on the same
    connection: the bar goes on with "Sending files to <name>", and
    "Shared with <name>" comes once they are across.
  - **Shared with**: one row per person or device. First line: the name.
    Second line: "Device" or "Account here", then the status, then when it
    last connected, for example "Device · Up to date · Last connected 2 h
    ago". Status is **Up to date**, **Update waiting** (it holds an older
    set) or **Nothing received yet**. A device that has never connected
    says "Never connected". With nobody yet: "Not shared with anyone yet".
  These come from the vault, so every device of the owner shows the same
  names, status and times.
- **Settings, Sharing**: one row **Sharing** in Settings that opens its
  own pane, titled "Sharing" (it is no longer a section inside Settings).
  Under the row's title one quiet line: "Off" while nobody is shared with,
  else "<p> people · <n> shared" ("1 person"), `p` the people and devices
  under Shared with and `n` everything they get, for example "2 people ·
  41 shared". The pane, top to bottom:
  1. **Show share code** (the same button), the **Shared with** rows (the
     same rows, no button on them) and **Other accounts on this
     computer**, all as described here. A member with its own choice says
     so in its line: "Device · Own choice · Up to date · …". Tapping a
     member's row opens **its page**, titled with its name:
     - a switch **Same as everyone else**, on by default, under it
       "<name> gets what Sharing chooses by default"; then the member's
       status line.
     - **What <name> gets**: Everything, the kind rows and their lists,
       exactly as below. While Same as everyone else is on they show the
       default, greyed out: every switch disabled, the lists still open
       (their switches greyed out too, and no "Turn off … to choose one by
       one" line).
     - Off ("Off: <name> gets only what you choose here"), they turn on,
       for this member alone. It starts as a copy of the
       default; changing it changes nothing for anyone else, and changing
       the default no longer changes it. On again, the member gets the
       default (its own choice is kept, unused).
     - **A bot only** (a member that joined with vulti-agent; its row says
       "Bot" in place of "Device"), after What <name> gets: **Logins**, a
       choice **Ask first** / **Always available** (SPEC.md 6.33). Under
       Ask first: "<name> sees its logins, and asks before it gets a
       password." Under
       Always available: "<name> holds the passwords of the logins it
       gets." With Ask first, a row **Always available** ("None" or "<n>
       logins") opens the logins <name> gets, each with a switch: on, that
       one is always available, for jobs that run with nobody to approve
       them (logins only: a secret key is always ask first). Then, while a grant runs: "Using <n> logins until 15:40" (the date, "until 24 Jan 2027", when it does not end today; "Using 1 secret key …",
       "Using 2 logins and 1 secret key …"), tapping it lists them (a key by its title and type), and
       **End access** (no confirmation; activity "Ended <name>'s access").
     - Last, **Remove** in red (the confirmation below); after it, back to
       the pane.
  2. **What they get** (**What they get by default** once any member has
     its own choice): what every member without its own choice gets.
     - a switch **Everything**. It is on exactly when Logins and every
       kind below are on. Turning it on turns them all on; turning it off
       turns them all off. Neither forgets what was chosen one by one:
       those entries are shared again once their kind's switch is off.
     - then one row per kind, in the order of `shareKinds()`: **Logins**,
       **Notes**, **Cards**, **IDs**, **Wi-Fi**, **Secret keys**, **SSH keys**,
       **Files**. A shared secret key goes to bots only, always ask first:
       the bot asks, you allow it for a while (SPEC.md 6.33); a person's
       device never gets it.
       Each row has the kind's plural name, under it "<n> of <m> shared"
       (of the vault's `m` entries of that kind, `n` are shared; "None
       yet" when the vault has none of that kind), and a switch for the
       whole kind. On, every entry of that kind is shared, now and later.
     - Tapping a row (not its switch) opens **that kind's list**, titled
       with the plural name: every entry of the kind that can be shared,
       by title (a login: its site and username; a file: its label), A to
       Z, with a switch each, the same as that entry's "Shared" switch.
       While the kind's switch is on they all show on and disabled, under
       the line "Turn off <plural> to choose one by one" ("Turn off Logins
       to choose one by one"). With none: "None yet".
  3. Under it, two quiet lines: "Cards go without their CVV and PIN, and
     SSH keys without the private key. One-time codes stay with you. Photos
     on a card or ID are not shared." and "They can look up, update and add
     to logins and notes, and only look at the rest. They can't unlock or
     see anything else."

  There is no "Share all logins" any more: it is the **Logins** switch.
  When a kind's switch is on, the `shared` filter shows every entry of
  that kind and their per-item controls are disabled. Also there:
  - No switch for one-time codes: members never get them, since a code
    needs two of the owner's devices (SPEC.md 6.23). A login that has a
    code and no password is not shared. A member is told a shared login
    needs one: its Get card reads "One-time code" / "Needed. Only the
    owner has it" with **Ask for code**, and a list of several reads
    "Needs a 2FA code from the owner" under it. Ask for code (SPEC.md
    6.30) reads "Asking <owner>'s devices. Open Vulti on one of them."
    with a spinner; then the code in large digits with its seconds left
    and **Copy**, and under it "Next: <code>", the one that takes over
    when it runs out; in memory only, gone when both run out ("Expired.", and
    Ask for code again); or "<owner> declined." / "No answer. Ask
    <owner> to open Vulti, then try again."
  - **A bot asking for logins** (SPEC.md 6.33): shown like a member's code
    ask, first, on every unlocked owner device the bot reaches, until
    answered or 10 minutes pass (locked: below).
    Title "<name> wants 3 logins" (whether it will use or change them;
    with secret keys "<name> wants 1 secret key" or "<name> wants 2 logins
    and 1 secret key"); under it the bot's words, in quotes:
    “pay the electricity bill”. Then a card with one row per login: the site whole
    (accounts.google.com, never shortened to google.com as in the list),
    and the username under it (a secret key: its title, and its type under
    it), and a tick box, all ticked; one login alone has no tick box (no
    health lines: the bot already has them). The bot's Always available
    list and its grants name sites the same way. A login with a
    2FA code reads "samrivera · 2FA", and while one of those is ticked a line
    under the rows says "Includes 2FA codes for the next 5 minutes." (a change:
    "Includes 2FA codes for the next 8 hours."): Allow covers them, with no
    second ask for that sign-in (SPEC.md 6.33).
    Then **For** **1 day** · 1 week · 1 month · 1 year, as wide as the card, and
    **Allow** (biometrics / device passcode) with **Decline** under it, the
    same size. Allow with no box
    ticked is Decline. Allow closes the ask, on every device; the bot's page
    shows what it allowed, with End access. (A change grant also answers
    the bot's 2FA code asks for those logins in its first 8 hours.)
    **Locked**, over the locked home of the vault in front: "A bot is asking
    for logins", "Review to see which bot and what it wants. The vault stays
    locked.", with **Review** and **Not now**: nothing about who, which or how
    many. Review takes one user check, then shows the prompt above for the
    logins in quick access; Allow needs no second check. Under the rows,
    "Unlock to answer for 1 more." when others need the vault open. With none
    in quick access: "What it asks for isn't in quick access. Unlock to
    answer." and **Unlock**. What Review opened is dropped when the app
    leaves the screen, and after 2 minutes.
  - **Remove** on the member's page (confirm: "Stop sharing with <name>? Their
    device deletes what you shared next time it connects to an unlocked
    device of yours. Anything they copied or saved stays, files too, so
    change those passwords if it matters."). It leaves at that contact ("No longer shared"; see
    `docs/APP-PROTOCOL.md` "A member"); a device that never connects again,
    or a changed app, keeps what it had (SPEC.md decision 25).
  - **Other accounts on this computer** (Mac, Windows, Linux; Windows and
    Linux head it "Share with a Windows account" / "Share with a Linux
    account"): the other accounts that have opened Vulti, each with
    **Share**. None: "No other account on this device has opened Vulti".
    An account with a vault of its own can be shared with too.
- The decoy vault has all of this, on what the decoy holds: the same row,
  pane, switches and lists. Files cannot be in the decoy, so its Files row
  reads "None yet".

**On the other person's device:**

- **Phone**: **Scan** the owner's QR. One picture from there to the end:
  this phone and the owner's device with the link between them, and under
  it three steps (find, the owner's OK, receive), ticked as they pass.
  - **Finding**: a dot searches along a dashed line, "Finding <device>".
    It keeps looking for 30 seconds (the code stays on the owner's screen).
  - **Waiting**: the line is made and the owner's device pulses, "Tap
    Share on <device>".
  - **Receiving**: biometrics / device passcode ("Get shared logins?"),
    then logins flow to the phone with a bar and "n / total". Each site is
    locked to the phone's key, which on Android works only for a short
    window after each check: a big share can ask again, and each answer
    carries on from where the bar is. Shared files come after that, with
    "Receiving files" and the bar; a file the owner's device does not have
    itself yet is skipped and arrives later.
  - The end: a tick on the phone, "Shared by <name>", **Done**. A failure
    marks its step red with the reason, **Try again** (opens Scan) and
    **Done**; a failed search also shows "Same Wi-Fi" and "Code on
    screen". The vault's own devices, or the owner chose Don't: "Not
    shared".
  - A phone that holds logins shared from another vault (the owner's
    decoy vault, or another vault on that device) is asked about like a
    new phone; on Share it moves to the vault that is open: "Shared by
    <name>".
- **Another account on the owner's computer**: the locked home shows "<name> shared logins with you",
  **Use** and **Not now**. Use: biometrics / device passcode, then the home
  below.
- A device with a vault of its own can take shared logins too; they sit
  beside its own. One of the shared vault's own devices gets "Not shared".
- **Locked home**: Get finds what is shared with the device's own, and
  AutoFill fills the shared logins. A shared result has the small green
  "shared" pill beside its site or title.
  - **Edit** on a shared result goes to the owner; on one of the device's
    own, to its own vault, as on any device.
  - **Add** on a device with its own vault and shared logins starts with
    **Save to**: **My vault** or **Shared by <name>** (the last choice is
    kept). With no vault of its own, Add goes to the owner, with no choice.
  - A save to the owner says "Saved. <name> gets it at their next unlock."
    on another account of the owner's computer and "Saved. Scan <name>'s
    code to send it." on a phone (automatic sync also delivers it; see
    APP-PROTOCOL.md "Automatic sync").
  - A phone member updates by scanning the owner's QR again: "Updated".
  - **A shared note**: Get finds it by its title (or "note"), with its text,
    the "shared" pill and **Edit**. Edit opens the note form (title and
    text); Save goes to the owner with the same lines as a login's save.
    Get keeps showing the note as it was until the owner takes the edit in
    and the next package arrives. A picture in the note does not travel:
    its reference shows as text.
  - **A shared card, ID, Wi-Fi network or SSH key**: Get finds it as it
    finds the device's own (a card by a word of its name or "card", the
    others by title or "id", "wifi", "ssh"), with the same card on screen,
    the "shared" pill and **no Edit**. A shared card shows its title,
    Cardholder, Number and Expiry, and no CVV row at all; a shared SSH key
    shows its public key only. A shared Wi-Fi network has **Show QR** as
    the device's own.
  - **A shared file**: Get finds it by its label, with the "shared" pill
    and no Edit. Its card shows the label, the file name and its type and
    size ("PDF · 1.2 MB"), and **Open** and **Save…** where the device's
    own file says "Unlock to open": no unlock is needed. Open shows it
    inside Vulti as an unlocked vault does (see "Files"); Save… is that
    section's Export. While the file itself has not arrived: "Not on this
    device yet. It arrives when <owner> has Vulti open", with Open and
    Save… disabled; the line and the buttons change by themselves when it
    arrives.
- **A member's note edit, on the owner** (the review list): headed by the
  note's title, "Shared note edited", then "Title: <new>" and/or
  "Text: <new>" for what it changes. **Update** sets those on the note,
  **Keep both** adds it as a new note, **Discard** drops it.
- **`with me`** (unlocked): one row per shared site, then one per shared
  note by title, then one per shared card, ID, Wi-Fi network and SSH key
  by title and one per shared file by label, names only, nothing to open. Under them "Shared by <name>" and a red **Leave** (confirm: "Remove
  the shared logins from this device?"). A device with no vault of its own
  has the same line under every Get
  result (what was found, or "None found") on the locked home.
- Removed by the owner: the line "No longer shared" once, and the device
  is back to having no vault. The shared files it held are deleted with
  the rest.
- The decoy vault shares the same way, so a device someone shares a decoy
  with sees all of the above.

## Adding a vault

- **The locked home with no vault**: **Scan**, then **Add vault** (the one
  filled button) under it, and the (?); no hint line.
- **The host** (any device: Mac, Windows/Linux, iPhone, Android), in two
  steps. **Choose your setup**, on its own screen: a row for each setup, its
  devices and keys drawn as pictures joined by "+" over one line of what it
  means. The device in hand is drawn first: on a computer every row starts
  with the laptop, on a phone with the phone. A tap goes on; there is no button but **Cancel**.
  - phone + key + code, or laptop + key + code (1 device): "Use the code or the key each time you
    open the vault"
  - phone + watch + code (a co-signer; phones only, not listed on a
    computer): "Your watch opens the vault when it's near. The code is for
    when it can't". Greyed with "Soon" on an iPhone with no watch paired, and with "No watch" on an
    Android phone with none (shown as usable until Android lets the app see
    the paired devices)
  - phone + phone + key, or laptop + phone + key (2 devices): "Plus an emergency key, if a device is
    lost"
  - phone + laptop + phone, or laptop + phone + phone (3 devices), gold: "Recommended. Any two of them
    open the vault"

  Then "Add vault" with the chosen setup's pictures under it (no badge, so
  the screen fits above the keyboard), **Vault name**, **Vault name again**,
  and one line under them: "Names don't match" while they differ, else the
  warning "This name can't be recovered". Then **Create vault** and **Back**
  (to the setups; Android's back does the same). "No vault on this device"
  (where Unlock with a new name leads) has the same two steps: the setups
  with **Scan instead** and **Cancel**, then "Type the name again".
- Every other screen of the flow ends with its one filled button, and Cancel or
  Not now as a smaller gold word under it.
- Three devices: the QR with "Scan with your second device", then "Scan
  with your third device", then "Creating vault", then straight to the
  **unlocked, empty vault list**.
- Two devices: the QR with "Scan with your other device", then "Creating
  vault", then **Make an emergency key** / "If you lose a device, it gets
  you back in": **Picture** (first, chosen; the warning "With one of your
  devices, this picture opens the vault. Keep it off your devices.") or
  **QR code** (**Passphrase**, **Repeat passphrase**, the warning "You'll
  need this passphrase to use the code. It can't be recovered."), **Make
  key** (a QR: the title is **Make an emergency code** and the button **Make
  code**; everywhere a picture is a "key" and a QR a "code") and **Saved on my other device** (this device drops its "not saved"
  line), with no Not now: the key must be saved. The other device shows
  the same screens at the same time, so the key can be saved on either
  device or both; both devices hold the same picture key (the host hands
  it over with share 4) and keep share 4 sealed under it, so a picture
  chosen on either device opens the vault with either. Once a picture is
  made on one device, the other, if it has made none, shows "Picture key
  made on <device>" with **Check key** (its check reads the saved picture
  back), and a check passed on either device shows the tick on both
  ("Checked on <device>"), while both are still on these screens. A
  picture is first chosen (the picture screen of "Export emergency
  key"). Then **Your
  emergency key** (a QR: **Your emergency code**): the key, its warning
  (a QR: "With its passphrase and one of your devices, this opens the
  vault. Keep it off your devices."), **Save image** and **Save to Files**
  side by side (Windows and Linux: Save to Files, and Choose another
  picture for a picture), and **Check key** (a QR: **Check code**). Tapping the picture or QR shows it alone,
  filling the screen on white with no status bar or buttons, for a
  screenshot (allowed on Android release builds too, which block
  screenshots of the key screen itself); a tap closes it. Then **Check your emergency
  key** (a QR: **Check your emergency code**), whose first button reads back the kind of key just made: a
  picture, "Choose the picture you saved" (Mac and Windows/Linux: "Choose
  or drop …") with **Choose image** first and **Scan**; a QR, "Scan the QR
  you saved, or choose its image" with **Scan** first, and nothing under
  them. A QR then asks "Enter its
  passphrase". Then a tick "Emergency key checked / Your vault is ready"
  and **Done** to the unlocked, empty vault list, on either device.
  Leaving before the check (locking, or the app closing): the vault is kept, and after each unlock until
  the key is exported and checked, the list's top line says "Your
  emergency key is not saved. With two devices it is the only way back if
  one is lost." with **Export emergency key**.
- One device (SPEC.md 6.27): no QR and no other device,
  and no choice of key form: always one QR code and one picture key.
  "Creating vault", then:
  1. **Your QR code** / "You'll scan it each time you open the vault":
     **Passphrase**, **Repeat passphrase**, the warning "You'll need this
     passphrase to use the code. It can't be recovered.", **Make code**. (On
     iPhone no badge is over the fields, so they fit above the keyboard; a
     small screen scrolls.) Then
     the QR with "With its passphrase and this device, this opens the
     vault. Print it, or keep it on another screen. Not on this device.",
     **Save image**, **Save to Files**, **Next**.
  2. **Your picture key** / "Choose a picture to hide it in" (as on the
     picture screen of "Export emergency key"), then "Your spare, for when
     the QR code is lost": the picture, **Choose another picture**, "With this device, this picture opens the
     vault, with no passphrase. Keep it off this device, somewhere other
     than the QR code.", **Save image**, **Save to Files**, **Next**.
  3. **Check your QR code**: "Scan the QR you saved, or choose its image"
     (**Scan** first), then "Enter its passphrase". Then **Check your
     picture key**: "Scan the picture you saved, or choose its image"
     (**Scan** first). The wrong kind: "That's your picture key. Check your QR code
     here." (or the other way round). A tick "Keys checked".
  4. **Back up your vault** / "Your keys open the vault but hold none of
     it. If this device is lost, only a backup brings your passwords
     back. Vulti can save one to a folder of yours after every change.":
     **Back up automatically…** (first; the folder picker, then the first
     backup is written and the step is done), **Save encrypted backup…**
     and **Not now**.
  5. **Add a second device** / "With a second device, losing one isn't the
     end, and you won't need a key to open the vault.": **Add device** (Add
     device as in Settings) and **Not now**, to the unlocked, empty vault
     list.
  **Phone + watch + code** (a phone with a watch paired) is such a vault with a watch:
  step 1 ("It opens the vault when your watch can't"), whose button is
  **Check code**, then its check; the vault is saved and opens there. Then
  the watch joins ("Answer on your watch"); if it does not, **Add your
  watch** with **Try again** and **Not now**. Then **Make a spare key** /
  "If you lose this phone, you get your vault back with a backup, your code
  and this picture. Your watch can't do that." with **Not now**: the
  picture key of step 2 and its check. Then steps 4 and 5.
  There is no "Saved on my other device". **Your QR code** has **Cancel**.
  Cancel, locking or the app closing before both checks pass leaves
  nothing: the vault is saved only then (it opens with nothing else), and
  opens at that moment, unlocked, before step 4. Steps 4 and 5 run with it
  open. Step 1 shows "Creating vault" while the vault is made.
- **Every other device** (guest): Scan the host's QR (the name is in it),
  biometrics / device passcode ("Add vault <name>?"), "Finding other
  device", then (first phone) a tick with "Paired / Now scan with your
  third device", then "Creating vault", then straight to the **unlocked,
  empty vault list**, as on the host: the host's part of the unlock comes
  with setup's end, so no other scan is needed (from an older host: "Vault
  created" with **Done**, to the locked home). In a two-device setup it goes on instead to **Make
  an emergency key**, as the host does (above): its own share and the key
  it was sent open the vault here, so it too is unlocked, with no link. From a host that sends no key, "Vault created" says "Finish on
  your other device: save the emergency key".

## Joining (every run that pairs devices)

While a vault is set up, a device is added, an emergency key is exported or
the vault is renamed, every device taking part
shows the run as numbered steps above its code or progress line, one per
device, under a progress bar headed "Step 2 of 3" ("All 3 devices joined"
at the end); a two-device setup has two steps. The vault's devices come in
id order, and in Add device the new device last. A step is done (a gold
tick, the device's name and "Joined") once that device joins; the new
device in Add device only once the key pieces are handed out ("Added";
until then "Receiving its key pieces", and on the new device itself, while
the vault's records come in more than one part, "Receiving the vault, part
2 of 5"). The first step not done is the one
under way: its number in a gold ring, "Waiting to join" and a small
spinner; later steps are grey. Before it joins a device goes by its place
("Second device", "Third device") or "New device", so the lost device's
name is never shown. Export emergency key and Rename vault need every
device of the vault, so each step has its device's name from the start
("Pixel", "Waiting to join"); on a device that scanned, the host and itself
are done and the rest tick together when the run goes on (the host does not
say who else has scanned before then). Add device after opening with the
emergency key has two steps, this device and the new one: the key stands in
for the other device. The steps replace the spinner and the tick on these
screens (iPhone, Mac, Android, Windows and Linux), and stay on the "Device
added" result. Names come from the devices (APP-PROTOCOL.md, setup steps
1-4); a device that sends none shows as "Other device".

## Locked home (every device)

One screen, over a faint gold grid: even lines, a square every 40 points,
edge to edge (under the bars too). It does not move and is not read aloud.
It fades away while Get is in use (text typed, a result showing, or on a
phone the field focused) and comes back after. So does everything else
but the field and Get, animated: the logo and line, the (+) and the (?)
beside Get (its place kept, so the field doesn't widen), the unsynced
label, Unlock, Scan and the lines under them, and the version. The
version and build are at the foot, tiny, as "26.5 (5)", the same
on every app and read from the app itself. The build is the version's last
part. What Get found shows under the field. Found logins scroll under
the field, however many there are. Get and Add are shown only when this device has a main vault;
without one the screen is the Unlock part: **Scan** and **Unlock**, and a
vault is created through Unlock ("No vault on this device", below).
A device known to hold no vault (it never had one, or its main vault was
deleted here) shows only **Scan** and **Add vault**: there is nothing to
unlock. The hint is then "Scan a Vulti code, or add a vault". It knows
this from a plain marker beside the slots, not from the slots, which still
cannot be told apart (APP-PROTOCOL.md "Vaults on a device"). Saving any
vault clears it.
A device with shared logins taken and no vault of its own shows **Get**
and **Add** as usual, then **Scan** and **Add vault** as words, and no
Unlock: Add vault takes its place (Apple devices and Android).

- **Get**: a site field ("Site, App or File") and a "Get" button, with a
  (+) under Get (a white sign on a filled gold button the size and
  shape of Get, so the grid doesn't show through it) that opens Add,
  hidden while searching (text typed, a result showing, or on a
  phone the field focused). On
  submit: biometrics / device passcode, then one quick-store lookup; a
  spinner takes the place of the word Get until the answer shows. A bare
  name ("bank") returns every login whose site has that name (bank.com,
  bank.co.uk); a full host ("bank.com") returns that site only.
  - **Holding Get** (half a second, with a tick on phones) searches
    the decoy quick store and incoming shared logins. A tap searches
    the usual quick store. Releasing a hold does not run a second search.
  - Found: one login shows as its card: username and password (password
    masked, with reveal) each with a **Copy** button. Several show as a
    list of usernames only (the site under each when they differ, and
    "2FA code on your other device" / "Has a 2FA code" for a login with a
    code, never the code itself; on a one-device vault "2FA code: open the
    vault with your key"); a tap opens that login's card, and
    "‹ N logins" (or Back) returns to the list. A site's logins come most recently
    used first: opened on any device of the vault (Recent), or copied from a
    Get here. A copy from a locked Get is noted sealed to this device's
    quick key (`uses.bin`, the newest 20, no user check) and read into
    Recent at the vault's next unlock, so it moves up from the Get after
    that; the quick store is rebuilt in Recent's order. It also goes into
    this device's activity box, sealed to the vault, so another device's
    Recent has it as soon as that device is unlocked and meets this one,
    or a locked device that met it, before this one unlocks. Shared logins keep
    their order. Clears when leaving the screen;
    copied passwords are cleared from the clipboard after 60 s where the
    platform allows.
  - Not found: "None found" and an "Add" button prefilled with that site.
  - A one-time code: by default this device holds only its piece of it
    (SPEC.md 6.23), and the row reads "One-time code" / "On your other
    device: open Vulti there". The Get sends that piece to the vault's
    devices connected by automatic sync. Once **Show code** is pressed
    there, the code shows here too, with its seconds left, **Copy** and
    "from your other device"; when it and the next one have run out, the
    row reads as before. With a co-signer near and
    showing Vulti, the code shows here instead ("Co-signers"). A code kept whole on every device
    (**Code on one device** on) shows here live, with its seconds left and **Copy**.
  - A card (SPEC.md 6.24): found by its title or "card". Its card shows
    the title, Cardholder, Number (masked, with reveal) and Expiry, each
    with **Copy**, and a CVV row that reads "On your other device: open
    Vulti there" until **Show CVV** is pressed there; then the CVV shows
    here too, as a code does above (never the PIN). In a list a card reads its title and
    "Card ending 1234", with "CVV on your other device" (one-device vault:
    "CVV: open the vault with your key").
- **CVV ask**: as the 2FA ask below, "<cardholder> · CVV" with **Show
  CVV**; the CVV has no seconds left. It shows here and on the device
  whose Get asked. No piece here: "No CVV here for this
  card."
- **Request screens** share one design, in every app: a bot asking for
  logins, the 2FA ask, a member's ask, an SSH signature and an agent's
  access. All centred: a headline in the vault's colour (with two vaults,
  that vault's logo above it), who or what under it, the choices if there
  are any, then the main button, filled, with the other answers under it
  as words. Phones, a low window and large text scroll or shorten the list
  before any button is cut off. A list too long to
  show whole says so: a phone scrolls the whole screen, with the buttons after
  the last row; elsewhere the list scrolls, with its bar showing.
- **2FA ask** (every device, locked or unlocked): when another device of
  the vault sends its piece after a Get or a fill (browser or system
  AutoFill), a sheet shows, first and over any screen (where a form or
  another sheet is open, as soon as it closes), the site, then
  "<username> · 2FA", and **Show code** and **Done**. Show code: the user
  check, then the code in large digits, live with its seconds left and **Copy**, in memory
  only; it shows on the device that asked too. No piece here for that login: "No code here for this login. It
  comes after this device's next unlock." The other device's piece is good
  for ten minutes; it is never stored. Showing the code, or Done, tells
  the other device; until then it keeps sending the piece whenever this
  device is reachable.
  When a code field waits on the other device (the AutoFill sheet on Mac
  and iPhone, Android's fill, the browser extension's fill; every app),
  the buttons are **Share** and a quieter **Show code**. Share is the
  same check; the sheet closes at once and the code is filled there with
  nothing typed. Show code fills it there too and shows it here, with
  **Done**. Closing the sheet with neither tells the other device there is
  none. There, meanwhile: the Mac's sheet says "Send the code
  from your other device" ("Asked. On your other device, press Share." / "The code is filled in here." / "Waiting for the code…", then
  after two minutes "No code came. Open Vulti on your other device, press
  Show code there and type it in.", or "Declined on your other device."),
  with **Cancel**; the extension's popup says "Asked. Press Share in
  Vulti on your other device.", then "Filled 2FA code", "Declined on your
  other device." or "No code came. Open Vulti on your other device, then
  Get again.", and the code is filled into the page whether or not the
  popup is still open.
- **A member's ask** (every owner device, locked or unlocked; SPEC.md
  6.30): first and over any screen, like the 2FA ask, "<member> asks for
  the 2FA code" (an agent: "<member>'s agent asks for the 2FA code"),
  "<site> · <username>" on one line (the site with its subdomain), and
  **Share** and **Decline**; closing it declines too. On Windows and Linux the window comes to the
  front, as for a bot's ask for logins.
  Share: the user check; unlocked, the code goes (the current one and the
  next; the member uses whichever is still good when typed in) and the
  ask closes at once; locked, "Approve on your other device too." and the
  vault's other devices on hand show "Share the 2FA code with <member>?"
  with the same button, whose Share sends it and closes.
  Answered on any device, the ask closes on every other one, including
  one still saying "Approve on your other device too.", and on one that
  was in the background as soon as Vulti opens there. Gone after 2
  minutes unanswered.
- **Add**: the (+) under Get lists every kind, the likeliest first: Login,
  Secure note, Card, File, ID, Wi-Fi, Secret key (the vault list's icons). Only a login
  can be saved while locked: any other kind asks for the unlock, then
  opens that kind's form (File: the file picker), if the unlock comes
  within five minutes. Login, or the Add under "None found" (Mac, iPhone,
  Android; the desktop's locked home has only this one), opens a form with Site,
  Username, Password and "Save". This is a
  locked save: it goes into the vault log as a proposal and into this
  device's quick store, so Get works for it here straight away. After
  saving: "Saved. Joins the vault at next unlock."
- **Unsynced changes**: saves made while locked that have not joined
  their vault yet. They are the Inbox tray's number and part of its
  "Pending Items" list (below), with no line on the home screen. With none
  waiting, the place above the Get field shows "Synced <time> (local)", "(direct)" or
  "(relay)" (quiet grey) after an
  automatic sync while locked with an unlocked device (Apple devices):
  its answer, or its `sync_none`, and how that session went, as the link
  status says it (a short session over tailcat or iroh has usually not
  left the relay yet). Two locked devices swapping copies
  change the count only, never this line: nothing reached a vault. It counts the
  inbox items for the main vault and, on a member, the saves waiting for
  the owner of the shared logins. The count needs no key and is read again
  when the app comes to the front, after a locked save, after every
  unlock, lock and share scan, and when automatic sync hands the saves
  over: the number goes by itself, with nothing done here. The daily
  reminder counts the same saves (on an owner device). The Inbox (below)
  lists them under "Pending Items", newest
  first: the site, the username if any, "Added" / "Edited" / "Passkey
  added", and when; a dropped file shows its label, its file name and "File
  added". A copy this device carries for another locked device of the
  vault (APP-PROTOCOL "Two locked devices") shows the same row as on the
  device that saved it: the saving device seals its note to the devices it
  has met. A member's save a locked owner device keeps for it (APP-PROTOCOL "A
  member, while locked") shows the same: the member seals its note to the
  owner's devices from its package. Without one (an older member, or a
  device it has no key for yet) it shows "Saved on <the member's name>" and
  "Not in the vault yet", with when it came here ("Came 2 hours ago"). One saved before the two first met shows "Saved on <that
  device's name>" and "Not in the vault yet", with no site. Copies count in the tray's number like
  the device's own saves, but not in the daily reminder. Never a password. A save without a note (from a
  version before notes) is the row "Saved change". At most 50 are listed,
  then "and N more". The Inbox says its lines under the one list
  (below). The list is gone when the app goes to the background.
- **Changes from the other devices**: in the Inbox tray's number and its
  "Pending Items" list, while locked, when an automatic sync has said how many entries the other
  devices added or changed since this device last saved its vault, and how
  many saves wait for review there (a member's edit, SPEC.md 6.26). Its own locked saves are not counted. The changes themselves
  are already on this device (its inbox log), so the unlock needs no other
  device to have them. With nothing changed and logins used there, the
  tray has no number, and the Inbox lists the uses. A device that only met another
  locked one shows the same count and list once that one has met an
  unlocked device and come back (APP-PROTOCOL "Changes by way of a locked
  device"). A device
  that had the vault unlocked keeps the lists for the others after it
  locks, so the count and the list also come from a locked device
  (APP-PROTOCOL "Lists kept for the other devices"). The Inbox (below)
  lists them under "Pending Items", in one list with the unsynced changes:
  each change newest first as a row of the unsynced list
  (site, username, "Added" / "Edited" / "Passkey added" / "File added" /
  "Waiting for review", and when), then
  "and N more" for those counted and not listed; under "Recent
  Activity", the logins
  used on the other devices since this one last had the vault and not
  changed (site, username, "Used", when), without the ones used here while
  locked. A login used on another device while that device was locked is
  listed too, told by that device with no device unlocked (APP-PROTOCOL
  "Uses told by a locked device"). Never a password. At most 30
  changes and 20 uses. With no list on the device (the count came from an
  earlier version) the Inbox says the count alone ("2 pending") and asks
  for no user check. It never starts the unlock. The
  list is gone when the app goes to the background; the unlock saves the
  vault and the number and the list go.
- **Inbox**: a tray at the top left of the locked
  home (on a device with a vault of its own, or with logins shared with
  it; hidden while Get is in use) and at the top right of the unlocked
  list, before Settings (Lock is at its top left). On the locked home it carries a number while something waits:
  the unsynced changes plus the changes from the other devices. A tap on
  it opens the Inbox: while locked, one user check ("Open
  your Inbox", the same check as Get) when there is a list to open, none
  when there is nothing to list. In an unlocked vault it never asks: a
  save still waiting is listed under the unlock's own check (Mac and
  iPhone, whose tray also shows the number), or counted ("1 pending").
  The decoy vault never lists or counts what waits for the real one.
  Three parts, each under its heading:
  - **Recent Activity**: the logins used on the vault's other devices and
    not changed, newest first: the site, the username, "Used on <device's
    name>" ("Used" when the device is not known: a list from an earlier
    version, or a use no device's history has) and when, in quiet grey.
    Five are shown, then **Show N more** opens the rest (at most 20).
    While locked it is the list described above (since this device last
    had the vault, without what it used itself while locked); unlocked it
    is read from the open vault: the last 30 days, without this device's
    own uses. With none: "No recent activity on your other devices."
  - **Pending Items**: one list of everything that is not in this device's
    vault yet, newest first: the unsynced changes (saved here while
    locked, or held for another device) and the changes from the other
    devices, each a row as described above, all in amber. It is one list
    because one thing saves all of it: an unlock with another device,
    which fetches and saves everything. Then "and N more" for those not
    listed ("N pending" with no row to show). Under it: "Not in your
    vault on this phone yet." ("Mac", "computer") and "Unlock with one of
    your other devices to save them." (a one-device vault: "Open the
    vault with your key to save them."), with Unlock and Scan while
    locked (the home screen's own). With saves for shared logins in the
    list, also "Saved for <name>." and "Sent when <name>'s device is
    unlocked nearby, or scan <name>'s share code." (a Mac or desktop
    account, whose saves go through the shared folder: "<name> gets them
    at their next unlock."); with only those, Scan alone (none for such
    an account). With nothing: "Nothing pending." (unlocked: "Nothing
    pending. Everything is in your vault.").
  - **Connection**: first one row for each device of the vault, and each
    person it shares with, that a session is open with right now: a dot,
    the name, and "Connected (local)", "(direct)" or "(relay)", as the
    link status says it and following the session the same way. A device
    reached two ways is one row: local before direct before relay. Then
    one row, with a grey dot, for each other device of the vault this
    device keeps trying (automatic sync's dials), saying what became of
    the last try:
    - "Connecting…": a dial is out now.
    - "No answer, <time>": neither tailcat nor iroh got through. Vulti
      is not open on that device, or it has no network.
    - "Refused, <time>": it answered and would not open a session.
    - "Failed, <time>": it answered and the session did not open.
    - "Disconnected, <time>": a session was open and has ended.
    - "No address yet": this device has no address for it, so only the
      local network can find it.
    Such a row has the device's name when a session has said it since the
    app started, or the vault's own name for it while unlocked; otherwise
    "Device <id>" (a member's owner device: "Owner's device"). Under the
    rows, "Last synced <time>." after a sync (Apple: an automatic sync
    while locked; Android: the last change that came over a link), and
    one line on what to do, the likeliest cause first: "Open Vulti on the
    other device." (no answer, or disconnected), "Unlock with it once, on
    the same Wi-Fi." (no address), "Tries again every minute." (refused or
    failed). With no row at all: "Not connected." and "Open Vulti on both
    devices." A locked device knows another only by the name it says in
    the session, so a row can come a moment after the session opens.
  The Inbox follows what happens while it is open, with no check asked
  again: the Connection rows as sessions open, change and end; a pending
  row goes when its save has reached the vault; and a save or a change
  that came since it opened is counted ("and 2 more"), not listed, since
  listing it takes the user check.
  Mac and iPhone: a sheet with Done; Android, Windows and Linux: a screen
  with a back arrow.
  It is gone when the app goes to the background, and at every lock and
  unlock.
- **Unlock** (host the QR for another device) and **Scan** (scan another
  device's QR, with the camera; a computer without one can take a picture
  or the clipboard). Mac, Windows and Linux: Unlock and Scan side by side,
  with "Needs one of your other devices". Phones: Scan as the primary,
  Unlock as the secondary, with "Scan a Vulti code, or Unlock to show one".
  When the main vault is a one-device vault (SPEC.md 6.27; the device
  knows from the main vault's roster, one device): the user opens it with
  the key (the picture), not the code. Unlock (first on phones) goes to
  **Open with your key** / "Choose the picture key you saved" (Mac: "…, or
  drop it here"): **Choose your key** (Photos or Files; Android: the
  system photo picker), Cancel, and the quiet **Lost your key? Use your
  code**, which goes to Scan for the QR code. Either is then read as in
  "Opening with the emergency key" (the name after the picture; the
  passphrase and the name after the code); that is this vault's normal
  unlock. With a watch added, Unlock asks for the name and the watch
  opens it; if the watch does not answer, **Your watch didn't answer** with
  **Try again**, **Scan code** and the quiet **Use a picture key**. The hint lines say "Needs your key" (Mac) and "Unlock with your
  key" (phones). A one-device vault's Get says
  "Open the vault with your key to see it" wherever another vault's says
  "On your other device: open Vulti there" (a one-time code, a CVV), and
  shows no "changes from your other devices".
  That line goes, with its (?), once Got it is pressed on the unlocking
  help.
  Unlock always asks for the vault name first; Scan never does, because
  the QR carries it.

## Homes

SPEC.md 6.37. A device has one or two vaults, each in its home, each with
its colour. Every screen above and below is drawn for one home; this
section says what two homes add.

- **The logo is the vault's card.** The locked home's logo (`Brand`) is
  the home in front, in its colour. Home 0 starts gold. It is large (128
  points) and is the page's title: there is no "VULTI" name under it (the
  logo is read out as "Vulti").
- **One home:** a small (+) in a circle to the right of the logo, quiet
  grey, the logo's centre line. It opens **Add another vault**: "Keep a
  second vault on this device, apart from this one. Each has its own
  code, decoy and inbox." with **Add vault**, **Scan** and **Cancel**
  (the same two a device with no vault has). There is no (+) on a device
  with no vault yet, and none while a vault is open.
- **Two homes:** the other home's logo, half the size, in its own
  colour, all of it showing, its centre 75% across the window, on the logo's
  centre line (further right only where the two shields would touch). It carries that home's Inbox number as a small badge at its top
  left when something waits there. A tap on it, or a swipe from the right
  across the logos, brings it to the front: the two slide past each
  other (0.3 s; no motion with Reduce Motion), the other goes to the
  right at half size, and everything on the home becomes the new home's. There is
  no (+).
- **Everything follows the home in front:** the Get field and its
  results, Add, the Inbox tray and its number, "Synced <time>", Unlock,
  the daily reminder's list when opened from the Inbox. Scan is the one
  button that is not of a home: the code says which vault it opens, and
  that home comes to the front.
- **The colour is the app's colour.** Every place the app is gold is the
  colour of the home in front while locked, and of the open vault's home
  while unlocked: buttons, links, switches, the tint of fields and
  sheets, the lattice behind the home, the shield in a QR code, the note
  editor's marks, the unlock tick. Each of the eight colours has a light
  and a dark value for the accent, for text on it, and for the tinted
  surfaces and outlines, chosen so text on the accent passes 4.5:1. The
  decoy looks as its home does. The app icon and the watch app stay gold.
- **A sheet that comes from a vault wears that vault's colour,** whatever
  is in front: the 2FA ask, a member's ask, a bot's login ask, "Open the
  camera?" from another device. With two homes its first line also has
  that home's logo, small, before the site.
- **Choosing the colour.** The first thing after **Add vault** or **Scan**
  in Add another vault, before the setup or the camera: "Pick a colour
  for this vault", the eight as round swatches with the logo drawn in the
  chosen one above them, the other home's colour greyed with "In use",
  and **Done**. The setup that follows is already in the colour picked;
  closing the picker any other way goes on with the colour shown. Later: Settings, under the vault's name row, **Colour**,
  the same swatches. A colour change shows at once and on this device
  only.
- **Unlocking the other vault** while one is open: the open one locks
  first, with no question, as Lock does (its unsaved form asks as Lock
  asks).
- **Outside the app, only the vault in front.** AutoFill, the browser
  extension, the share sheet and passkeys show, fill and save the vault in
  front and nothing of the other, so rows carry no vault label and there
  is no "Save to" choice between vaults. Their sheets wear the front
  vault's colour.
  - The browser extension's popup, with two vaults: the two logos at its
    top as on the locked home (the front one large, the other small beside
    it). A click on the other brings it to the front and the popup shows
    that vault's results. While a vault is open: "Lock Vulti to switch
    vaults".
  With one vault nothing is added.
- **Never opened here.** A vault that a join saved on this device and that
  was never unlocked on it has **Remove this vault** under the logo:
  "Remove this vault from this device? It was never opened here.",
  **Remove** and **Cancel**. The first unlock takes it away.
- **Set aside.** When the storage of an earlier version could not be read
  in, the whole page says "Vulti could not read its storage. Unlock this
  device and open Vulti again." with **Try again**. Only when the move has
  run to its end and left files, below it: "Some files from an earlier
  version are still beside the vault and could not be read in. You can set
  them aside: they stay on this device and nothing is deleted." and **Set
  aside and continue**.
- **Deleting a vault** on a device with two: Delete vault's last line
  adds "Your other vault on this device stays." Afterwards the other
  home is in front, in its own colour, with the (+) back.
- **Wording.** "Home" is never said to the user: the screens say "vault",
  "your other vault", "this vault".

## Unlocked: the vault list (the same on every device)

- **Passwords | Files**: a switch of two icons (a key, a folder) at the
  right end of the list's one top row. **Passwords** holds everything but
  files (logins, codes, items), with the pill (and "with me") on the left
  of that row, the filter (no "Files" option) and the sections below.
  **Files** is the file explorer (see "Files" below): the left of the row
  says where it is; sort and filter are hidden there.
- **+** is a round button floating at the bottom right of the list, always
  there on both sides. On the Files side its menu starts with **New
  Folder**.
- Search field. Sort menu: **Name** (default), **Newest**, **Recently
  changed**, **Label**, **Username**. Username groups the list under each
  username, so the logins on one email, number or name sit together: one
  heading a username whatever its case or spaces (written as the first
  login has it), A to Z, then **No username** (files and items too); Name
  order inside, no Recent group, and each heading folds like Label's.
  Label groups the list under each label's heading,
  in menu order (Finance, Work, Home, Health, Shopping, Social,
  Entertainment, Travel, Government, Education, the user's own labels A to
  Z, Other), then **No label**; Name order inside a group. Files, codes and
  items go under No label. There is no Recent group: every row sits under
  its label. Each heading shows its count and folds or opens its group
  (a chevron: right folded, down open); the iPhone and Mac remember the
  folded ones, Android and desktop while the app runs.
- **Label** (SPEC.md 6.29): a login's detail shows a Label row, a menu of
  No label, the built-in labels and the user's own in menu order, and
  **Your own…**, that saves at once; the edit form has the same menu. Your
  own… asks for a label in a box ("24 characters at most."); **Use** takes
  it, cleaned (a built-in's name is that built-in), and it is in the menu
  from then on while a login has it.
- **Sites without "www."** A new login (typed, imported, shared or saved
  from a browser) is kept without a leading "www.": an import of
  `https://www.bank.com/login` is the site `bank.com`, with that address as
  its login page. An edit keeps the site as typed.
- **Sites by their root domain.** The list, the headings and site rows
  name, sort and group a login by its site's registrable domain (the
  core's `normalizeHost`, by the public suffix list): `beta.foreflight.com`
  and `www.foreflight.com` are both `foreflight.com`, under F, in one site
  row with `foreflight.com`'s own logins; `login.bbc.co.uk` is `bbc.co.uk`.
  Search matches a login's site by its root name, the registrable domain
  without its suffix (`foreflight`, `bbc`), so neither a subdomain (`beta`)
  nor a suffix (`com`) finds it; a query with a dot also matches the start
  of the registrable domain (`foreflight.com`). What is stored is unchanged (the whole
  site, so the detail still shows `beta.foreflight.com`); an import tells
  duplicates by the root domain too. An address or a name
  that is not a domain (`localhost`) is shown as it is.
- **Long lists.** With sort **Name**, no search and the pill on **All**:
  - **Recent** comes first: up to 5 entries of the current filter opened
    on any device of this vault, newest first, hidden while there are
    none. An entry counts as used when its detail opens, and when it is
    added or changed anywhere: on this device or another, while locked,
    by a member (once its pending save is accepted). A use here is on top
    here at once and on the other devices once they sync; a change made
    elsewhere is on top once it is in the vault, at the time it was made.
    An import does not fill it: entries added together count only once
    edited. Each device keeps its
    own ids and times (at most 20) with the vault's state, sealed like the
    rest of it, and syncs them in the vault as its Recent record
    (docs/APP-PROTOCOL.md "Recent"); never in a member's package. The decoy
    vault keeps its own. A deleted entry drops out.
  - Then the entries in **letter sections**: A to Z by the row's title
    (site, file label or item title; letters folded, so "é" is under E),
    and **#** for anything else, first, each under a header with its
    letter.
  - **One row per site:** logins (not files or items) with the same site,
    two or more, are one row: the site and "N accounts". It opens a page
    titled with the site: a header (the site's letter on a gold tile, the
    site, "N accounts"), then the logins on one inset rounded card: those
    in Recent first, most recent first, then the rest by username. Each row: the username's letter in a circle, the username
    ("No username" when empty), and under it what tells two of the same
    name apart: another host if it differs, "Added <date>", and "changed
    <date>" once edited. A passkey icon, and the shared and decoy labels,
    show on the logins in it, not on the site row. Each opens its own detail.
  - **A passkey and its login are one entry.** A passkey saved for a site
    and username that has a login with a password is not a row of its own:
    the login's row has the passkey mark ("Passkey" beside the username on
    Android and the desktop), and its detail has "Passkey stored" with the
    site and **Remove passkey** ("Remove the passkey?" / "You can no longer
    sign in to <site> with it. The password stays."). Deleting such a login
    adds "Its passkey stays in the vault as its own entry." A passkey with
    no login for its site and username is its own entry (SPEC.md 6.13).
  - **Letter tiles**: when the sections hold 40 rows or more, they are not
    all listed. Under Recent, a grid of tiles holds **All** and then the
    letters present (# first), each with how many rows it holds. **All**
    opens every section at once. Tapping a tile opens its letter: the tile is marked and that letter's section
    (its site rows and entries) shows under the grid. Tapping it again
    closes it; tapping another letter opens that one instead. One letter is
    open at a time, and it stays open while the user opens an entry and
    comes back, until the vault locks. Fewer than 40 rows: every section
    shows, with no tiles.
  - Any other sort, a search or another pill: one flat list of entries, as
    before (no Recent, sections, site rows or tiles). It shows the first 50;
    under them a row "Show 100 more of <n>" (or "Show <n> more" for the
    last ones) adds 100 at a time. A new search, sort, filter or pill
    starts again from 50 (Mac and iPhone: the Mac's list draws every row at
    once, so a short search in a big vault would draw thousands per key).
- **Recent groups.** Every list that shows more than one result and has
  some in Recent (the vault's flat list, a site's page, a locked Get's
  results, AutoFill's and the share sheet's lists, the browser
  extension's) shows them as their own group: a **Recent** header with
  the clock, those rows, a gap (20 points), then an **All** header and
  the rest. With only Recent rows, or none, it is one list with no
  headers.
- **Retired** (SPEC.md 6.28): the sort menu has **Retired** (last) while
  the vault holds a retired login. It lists retired logins and nothing
  else, newest retired first, under one **Retired** header with their
  count, no Recent group and no kind filter; search still applies. Each
  row has a grey pill "retired <date>", and under the group: "Retired
  logins stay out of the list, Get and AutoFill. Open one to restore it."
  Every other sort and filter, the letter sections, site rows and site
  pages, Get, AutoFill and health leave retired logins out.
- Row: site, username. Tap/click: detail with username, password (masked,
  reveal), Copy buttons, notes, and **Retire** and **Delete** (confirm)
  side by side at the end (Retire on Windows and Linux confirms: "Retire
  it if the account is gone or you no longer use it. It leaves the list,
  Get and AutoFill, and stays under Retired."). At the top right: **Open
  site** (an icon) and **Edit** (the word). A retired login's detail starts with a **Retired**
  card and **Restore**.
- **Use** (SPEC.md 6.28): a login's detail has a card "Use": "Used 23
  times · mostly on iPhone", "N in the last 90 days" (or "None in the last
  90 days"), and a bar for each of the last 12 months, the current one
  last. Before the first counted use (opening the login counts one a
  moment later) the card is there already, "Not used yet" over flat bars,
  at the same height, so the page does not move when the count comes in.
  The card ends with "Added <date> · Last used <when>".
- **Other two-factor**: the form has, under the one-time code, a method
  (None, Authenticator app, Text message, Email, Security key, Other) and,
  once one is chosen, where it goes (Phone number, Email address, Which
  app, Which key, How). The detail shows "Other two-factor: Text message ·
  +1 555 0100". Not on a locked Add.
- **Last used**: the detail of a login, item or file says when it was last
  used before this open, on any device of the vault: "Last used today
  14:05", "yesterday 09:30", or the day and time; left out when it never
  was. A use is its detail opening (which is where it is viewed and
  copied), a Copy on a locked Get, or a fill by the browser extension, the
  same uses as Recent. Coming back to the detail within a minute (from
  Edit) shows the same time. Each device's Recent record keeps its newest
  500 uses (docs/APP-PROTOCOL.md "Recent"), so an entry not used among a
  vault's last 500 shows none.
- **Password history**: once a login's password has been changed, its
  detail has a folded section **Password history (N)** under the notes,
  with the line "Earlier passwords. Only the current one is filled, shared
  or shown in the decoy." Opened, it lists the earlier passwords newest
  first (at most 10), each as "Replaced <date>", masked until revealed,
  with Copy (cleared from the clipboard like the password). It changes
  only through an edit that changes the password (`withPasswordHistory`);
  there is nothing to edit or delete in it, and a deleted login takes its
  history with it. Never in the quick tier (Get, Fill), a member's
  package or the decoy vault.
- **+** (the floating button) offers what belongs to the side open, the
  likeliest first. On iPhone too the first is always at the top: no menu is
  turned over when it opens upward (`menuOrder(.fixed)`). On
  **Passwords**: **Login**, **Card**, **ID**, **Wi-Fi**, **Secret key**,
  **Import Passwords…** and **Import Codes…**. On **Files**: **New Note**,
  **Take Photo** (where there is a camera), **Choose from Photos**, **File**
  (on a computer File comes before the photos), then **New Folder** (see "Files", "Photos", "Cards, IDs, Wi-Fi, notes
  and SSH keys" and "Importing passwords" below).
  Login adds an entry: Site, Username,
  Password, Notes. New entries have
  `quick = true` and `createdAt = now`. Edit keeps `id` and `createdAt`.
  The form has a "Quick access" switch (default on) for `quick`.
- **Site takes the full sign-in address.** There is no separate Login page
  field: Site in Add (locked or unlocked) and Edit takes the whole address
  the user signs in at (`https://accounts.example.com/signin`). The site
  kept is its host (a new login without "www."), and the login page is the
  address through `normalizeLoginUrl` (scheme, host, path and a page's own query; SPEC 6.20),
  kept only when it is more than the site itself. Edit shows the login page
  in Site when there is one. A locked Edit keeps no login page.
  The detail shows **Login page** when there is one; **Open site** (an
  icon at the top right) opens it, or `https://<site>/` without one, in
  the browser.
- **Alternate sites** (SPEC 6.32; every app). Edit of a login, unlocked,
  has an **Alternate sites** field under the notes: the other sites the
  login also signs in on, commas between, with "Other sites this login
  also signs in on, with commas between. Filling it on another site adds
  that site here." Each is kept as its site (`login.microsoftonline.com`
  as `microsoftonline.com`); the login's own site and anything that is no
  site are dropped. The detail shows **Alternate sites** when there are
  any. A login filled from the AutoFill sheet on a site it is not saved
  for gains that site with no question (at the next unlock when locked).
  In the extension's popup, a login the search found has **Fill on
  <site>** under its password: it fills the page and says "Filled.
  <site> is now an alternate site of this login." ("Filled." alone when
  the app could not add it; "No sign-in fields found on this page." when
  nothing was filled, and then no site is added).
  Android's fill, when the form's site has no login: a dialog "None found
  for <site>" with "Saved under another site? Look for it; the one you
  pick is filled here, and <site> is added to it as an alternate site.",
  a field "Site or name, e.g. northbank", **Get** (the user check "Get
  <typed>") and **Cancel**; then the logins found, username over site,
  or "None found. Try the site's name, e.g. northbank." Tapping one fills
  it.
- **Generate password** (Add, Edit and the locked Change password): a wand
  beside the password (Apple) or a "Generate password" button under it
  (Android, Windows, Linux) fills in `generatePassword(style)` and shows it.
  The default is three capitalised words from the BIP-39 English list
  (Bitcoin's seed-phrase words), three digits and one special character
  from `!@#$%&*?`, e.g. `BridgeOrbitTiger482!` (about 45 bits; each word
  adds 11). Once used, the options show under the password: the number of
  words (2 to 5),
  **Numbers** and **Special character**, each change making a new password,
  and a strength line from `passwordStrength(style)`: how long guessing it
  takes from a leaked password list that the site stored properly (bcrypt
  and the like, 10^5 guesses a second), for an attacker who knows how Vulti
  makes passwords, e.g. "Takes about 11 years to guess." for the default, then
  "Turn off what a site does not allow; add a word to make up for it." The
  options are kept for the next form.
- Files and items are in the same list (see below). When the vault holds
  a file, a one-time code or an item, a filter sits beside the sort menu:
  **Passwords**, **Files**, **2FA** (anything with a one-time code, or a
  login whose Other two-factor is set), then
  **Cards**, **IDs**, **Wi-Fi**, **Notes**, **Secret keys** (SSH keys
  included) (each listed only
  while the vault holds one), **All** (default). A code saved alone is
  under 2FA only; Passwords never shows a file or an item. Under them (Mac
  and iPhone), **2FA by kind** lists how the logins' codes go, each with
  its count and each only while a login has it: **Vulti code** (a one-time
  code in Vulti), **Email · <address>** for each address, **Number ·
  <number>** for each phone number (text message; the same digits however
  spaced are one), **Other** (an authenticator app, a security key or
  another way) and **None** (a login with no 2FA at all). Picking one
  shows the 2FA filter with only those logins. Search also matches a
  login's 2FA address or number (a number typed with any spacing).
- **Link status**, always visible, small: a green dot and "Linked to
  <device name> (local)", "(direct)" or "(relay)", or a grey dot and "Not
  linked". How the link goes: "local" is any connection on the local
  network; "direct" is one over tailcat or iroh that goes straight
  between the two devices; "relay" is one that goes through a relay, and
  what a tailcat or iroh link says until it is known. Such a link starts
  through a relay and may go direct, or back, at any time: the line
  follows within a few seconds. Which of tailcat and iroh carries it is
  not said here (Settings, "On trial", counts them; APP-PROTOCOL.md "How a
  link goes"). With links to two devices
  the Apple apps name both ("Linked to A, B (local)", or "Linked to A
  (relay), B (local)" when they differ); Android and the desktop app
  name the first. **Opened with a key** (every vault opened with an
  emergency key: a one-device vault at every unlock, SPEC.md 6.27, or any
  vault after a recovery): the footer says instead "Opened with your key"
  with **Add device** beside it, always, with no Not now and no tap on the
  line. The footer is kept for this; no banner elsewhere asks for a
  device. A one-device vault's list's top line, after an unlock, shows one
  of (the first that applies, never two): a key not saved (Adding a
  vault); "Back up your vault. Your keys don't hold your passwords; a
  backup does." with **Back up** and **Not now**, when the vault has
  changed since the last backup and it is more than 7 days old (or there
  is none: "No backup yet. …"); with automatic backup on and its last
  write failed, at once: "Automatic backup failed. Choose the folder again
  in Settings, or save a backup here." Under the link status:
  "Synced <time>". A tap (Mac, Windows/Linux: a click) shows this
  device's unlock code again ("Scan with your other device", Cancel):
  another device of the vault scans it from its locked home and opens
  too, as at any unlock, and the two are linked. This device stays
  unlocked throughout; Cancel goes back to the list.
- **Pending saves**: if `reconcile` returns pending saves, show a banner
  "N saved logins to review"; each shows site, username and offers
  **Update**, **Keep both**, **Discard** (`SaveResolution.update` /
  `addAsNew` / `reject`). Against the login it matches, it says what
  Update changes. The password line comes from `pending_password`:
  - "New password" only for one the login never had;
  - "Earlier password, used until <date>" for one from its history;
  - "Older password, saved before the change on <date>" for one saved before
    the login's password last changed;
  - no line when it is the same, or when the locked Edit left the password
    as its form showed it (SPEC.md 6.20): Update keeps the login's own
    then.
  A locked Edit shows only what it changes (`PendingSave.changes`): "old
  → new" for a username, "Notes: …" or "Notes removed", "Note added: …"
  for an agent's line, "2FA code added" or "New 2FA code", and "Other two-factor: <method> · <detail>" when it
  names a different one (SPEC.md 6.28). The login keeps everything else.
  A member agent's Retire (`PendingSave.retire`) shows "Asked to retire:
  no longer used" with **Retire** (update) and **Keep it** (reject) only.
- **Lock** button. Auto-lock after 15 idle minutes, the same on
  every device, with no setting; phones also
  lock when the app goes to the background, and the Mac when its screen
  locks, it sleeps, or another account is switched to. One exception on
  phones: in the middle of a pair, a share or a sync (unlock or setup
  code, Add device, a second device, Share with a phone and "Share with
  <name>?", a code ask, a sync moving data), leaving the app neither
  locks nor cancels it, so a code can be copied and pasted in another
  app. Auto-lock waits too, and locks only once it is over and the idle
  time has passed. iPhone gets about 30 s in the background; after that
  iOS suspends the app until it comes back.
- An empty vault shows "Nothing here yet" on the Passwords side, and the
  floating **+**.
- After an unlock with another device the list shows at once what this
  device holds, read without changing anything; the first reconcile still
  waits for the other device's first delta. Until then the Apple apps show
  **Syncing with your other device…** with a small spinner above the
  entries, and the Android, Windows and Linux apps leave out **+** (and a
  device that holds nothing yet shows a spinner).
- **Getting your vault from <name>**, a progress bar and "340 of 1,234
  changes", above the list on every platform, while a link brings 50 or more
  records this device lacks (a new device's first unlock, or one long
  away). The count comes first, from the other device's `summary`, before
  any `delta`: every record and every retirement it lists that this
  device's log lacks (retirements come first, so counting records alone
  would stand at 0 for a long time). It rises whenever the log grows, by
  a delta part of this link or any other path, and goes once all have
  come, or when the link ends (the rest comes at the next link). Meanwhile
  "Nothing here yet" is not shown. Nothing new is sent: any version of the
  other device works.
- **Preparing Get and AutoFill for these logins…** with a small spinner,
  above the entries, while a quick-store rebuild has run for over a second
  (the first after a large import asks the device key once per site name).
  Only a rebuild that needs the device key (a new site name) needs a recent
  user check; an edit or a Recent change of a known site is rebuilt from the
  key's answers kept for this unlock, with no prompt, on every platform
  (iPhone and Mac keep one approval for the unlock; Android, Windows and
  Linux keep the answers). When a new site arrives after the check has
  lapsed (an unlock whose sync took a while), the app asks once
  ("Update quick access") while the list is open; after a No it asks
  again only at Lock.
- **Password health** row above the entries (see "Password health").

## Password health (unlocked only)

Computed from the unlocked vault each time it changes; nothing about it is
stored or synced, and none of it exists while locked (Get and AutoFill
never see it). One exception: a bot on Ask first gets a health line for
each of its ask-first logins in its package (SPEC.md 6.33), so it can pick
the ones to change before it asks for any password. The decoy vault shows the same on what it holds.

- **The list**: a "Password health" row above the entries (in the
  `<vault name>` segment of the pill), with the number of logins whose
  password wants changing (breached, reused, weak or old; a missing code
  alone does not count). Shown once the vault holds a login.
- **Unused and order** (SPEC.md 6.28): logins not used in 6 months (once
  the vault has counted that long) are listed under **Not used in 6
  months** ("Not used since March 2026"), each with **Retire** (confirmed),
  and a login's detail says the same with Retire. They do not count as
  wanting a new password. Logins that do are listed busiest first (uses
  in the last 90 days). A login with another second factor is not "No
  one-time code".
- **The page on the Mac**: three sections, and two lists behind them:
  - **Reused and weak passwords**: **Reused** "12 logins share 4
    passwords", **Weak** "7 logins" (or "None"), **To change** "15 of 120
    logins" (reused or weak, each login once; red when not 0). Footer:
    "Click Reused or Weak to see those logins." Reused and Weak (when not
    None) open their logins: **Reused passwords**, one section per shared
    password, "Same password on 3 logins", the largest first; **Weak
    passwords**, one section, each row with its "Weak. …" line. Each row:
    site, then username; a click opens the detail; **Change password on
    site** under it.
  - **Estimated time to change** (only with something to change): **By
    hand** "About 1 hour" (4 minutes a login), **With an agent** "About 30
    minutes, mostly unattended" (2 minutes a login).
  - **Let an agent change them** (the same): a segmented picker **Claude
    Code | Codex | Other | Grok bot / remote**, then numbered steps. For an
    agent on this Mac, two:
    1. "Copy this to your agent. It installs Vulti's MCP server, then
       changes them." The whole prompt in a box, with **Copy prompt**:
       "Install Vulti's MCP server, then change my weak and reused
       passwords." then 1. how to install it, naming this copy's
       `<app>/Contents/MacOS/vulti-mcp` (Claude Code: run `claude mcp add
       --scope user vulti -- <path>` in Terminal; Codex: add
       `[mcp_servers.vulti]` `command = "<path>"` to ~/.codex/config.toml;
       Other: add `{"mcpServers":{"vulti":{"command":"<path>"}}}`
       as a local (stdio) MCP server), and to say so if its tools need a
       restart; 2. to use the user's Chrome with the Vulti extension in it
       (Claude in Chrome, or a browser MCP server that attaches to it, such
       as Chrome DevTools MCP), not a new profile; 3. "Vulti is unlocked.
       Use the vulti tools to change my weak and reused passwords. Vulti
       asks me which logins you may change."
    2. "Keep Vulti unlocked. When Vulti asks which logins the agent may
       change, pick them, and Allow."
- **On Windows and Linux**: under the page's cards, while the browser
  relay is installed and something needs changing, a **Let an agent change
  them** card with the picker **Claude Code | Codex | Other** and the same
  prompt and **Copy prompt**, naming `<relay> mcp` (the bundled
  `vulti-relay`) as the command.

    **Grok bot / remote**, a bot on its own server (REMOTE-AGENT.md), three:
    1. "Copy this to the bot (Grok bot, Muse, Dot, or any bot on its own
       server). It installs Vulti's agent from the latest release, joins,
       then changes them." The prompt: install `vulti-agent` with `curl -fsSL
       https://github.com/vultisig/vulti/releases/latest/download/vulti-agent-linux-x64.tar.gz
       | tar xz` (arm64 likewise, Java included); run `vulti-agent/bin/vulti-agent
       --name "YOUR NAME" join 'CODE'` with the share code it is sent; add
       `{"mcpServers":{"vulti":{"command":"/full/path/vulti-agent/bin/vulti-agent","args":["mcp"]}}}`;
       then for each site in `vulti_list`: `vulti_get`, a new password from
       `vulti_generate_password` saved with `vulti_edit` before submitting
       it, 2FA codes asked for in its chat, and a report of what changed.
    2. "Share the logins it may change: mark them Shared, or turn on Logins
       in Sharing. A new bot is on Ask first: it sees which passwords need
       changing, never the passwords, until you allow it. Then Show share
       code, Copy code, and send the code to the bot. Keep the code open,
       and Share when Vulti asks."
    3. "When the bot asks to change passwords, untick any you want to
       keep, and Allow. Each new password waits under pending saves until
       you Update it."
    The prompt's tool steps become: `vulti_list` (each login's health),
    pick the ones to change, `vulti_need_logins` with purpose "change"
    and every one of them in one ask, then for each: `vulti_get`, a new
    password from `vulti_generate_password` saved with `vulti_edit` before
    submitting it, 2FA codes with `vulti_need_code`, and a report of what
    changed.

    Footer: "A bot on its own server gets the passwords and notes of the
    logins you allow it, for the time you pick or always, and nothing else.
    It never holds a 2FA secret: it asks your devices for a code, which you
    send or decline. Remove it under Sharing to stop it."

    Footer (on this Mac): "For an agent on this Mac. Chat websites (chatgpt.com, grok.com, Kimi, DeepSeek) cannot run it;
    their models can, through a tool like these. No tool gives the agent a
    password: the Vulti extension fills them in on each site, where an
    agent that reads the page can see them. Every new
    password waits under pending saves until the agent says the site took
    it." (Agent access, below.)
- **The page elsewhere**: one line, "N of M logins need a new password." (or "No
  password needs changing."), and "Turn on the breach check in Settings."
  while it is off. With it on and some replies missing (offline, or Have I
  Been Pwned failed): "Breach check incomplete: some passwords could not be
  checked. Logins without a breach warning may still be breached." and
  **Try again**, which asks for the missing ones. Then one section per issue, with its count, in this
  order: **Breached**, **Reused**, **Weak**, **Old**, **No one-time code**.
  Reused is one section per shared password, "Same password on 3 logins"
  (the largest first), in place of one Reused section.
  A login can be in several. Each row: site, then username (and for
  Breached "Seen N times in leaked password lists"); tap it for the detail. Every row except under No
  one-time code has **Change password on site**.
- **What counts**: reused: the same password on another login; weak:
  guessing it takes under seven hours if the site's list leaks and the site
  stored it properly (the least that passes: two capitalised words, a digit
  and a special character); old: the login unchanged for over a year; no
  one-time code: the login has none; breached: the breach check found it.
- **The detail** of a login: a small block under the password (and code)
  with one line per issue, the serious ones (breached, reused, weak) in
  red: "Seen N times in leaked password lists", "Also used on N other
  logins", "Weak. If the site's password list leaks, guessing it takes
  about 2 minutes, even where the site stored it properly.", "Unchanged for
  over a year", "No one-time code". On Mac and iPhone, "Also used on N other logins"
  is a row that opens its own page, "Same password on N logins": the
  other logins, each a row (site, then username) that opens its detail,
  with Change password on site under it. Then, on any login with a site, **Change
  password on site**, and "After changing it on the site, Edit this login to
  save the new password."
- **Change password on site** opens the login's login page if it has one,
  otherwise `https://<the login's site>/`, in the
  browser (the default one: Safari unless changed on Mac and iPhone; the
  default browser on Android). The phones lock when the browser comes up,
  as whenever Vulti leaves the screen; after changing it the user unlocks
  and edits the login as usual.
- **Settings, Password health**: a switch **Check for breached
  passwords**, off by default, with the one line "Sends Have I Been Pwned
  the first 5 characters of each password's SHA-1 hash, never the password,
  and compares the rest here." A setting of the device, the same in every
  vault on it. See docs/SPEC.md 6.14 for what it sends.

## Files (unlocked only)

A file is stored in the vault like a login and reaches the other devices
the same way. Nothing about files is available while locked, except
dropping one onto the locked app (below, "Files from other apps").

- **Files side** (the list's **Files**): a file explorer, for files and
  secure notes (above, "Notes").
  - **Folders.** A file or note sits at the top or in a folder; folders
    hold folders. The folder is part of the entry (`FileRef.folder` for a
    file, `Item.folder` for a note: a path of names joined by "/"), so it
    syncs. A folder with no file yet is only on the device that
    made it, in memory, until a file goes in; it is gone at lock (so no
    folder name is written outside the vault or seen from the decoy).
  - **Rows**: the top row says "Files", or inside a folder "‹" (up one
    level) and the folder's name; then its folders by name (a folder icon, the
    name, "N items" at any depth, files and notes), then its files and
    notes by label (a note: its title, "Note"). Empty: "No
    files yet" at the top, "This folder is empty" inside one.
  - **Search** lists the files of every folder whose label, file name or
    folder matches, and the notes whose title, text or folder does.
  - **New Note** (on **+**): a note in the folder open, on its own page
    (above, "Notes"). The passwords side's **+** has no Secure note.
  - **New Folder** (on **+**): one name; a name already used in that folder
    is refused ("There is already a folder with that name here."). A "/" in
    a name becomes "-".
  - **A folder's menu** (a long press, a right click or a swipe): **Rename…**
    and **Delete**. Delete asks first ("Its N items move to <parent>. Nothing is
    deleted.") and moves what the folder held, files, notes and folders,
    up one level.
  - **A file's or note's menu**: **Move to** the top ("Files") or any
    folder. A note's page has it too, under ⋯ (iPhone and Mac).
  - **Drag and drop**: a file's row can be dragged (on a phone, a long
    press, then drag) onto a folder's row, or onto "‹" to go up one level;
    the folder under it lights up, and dropping moves the file there, the
    same as Move to. Dropped anywhere else, nothing moves. The drag carries
    only the file's id, never its name or contents, so dropping it
    outside Vulti gives away nothing of the file.
  - A file added while the Files side is open goes into the open folder.
- **Add**: **+**, **File**, then the system file picker (one file). Then a
  form: **Label** (prefilled with the file's name without its extension),
  the file's name and size (not editable), Notes, "Save". Over 16 MB: the
  form is not shown; a line says "Too large. 16 MB at most".
- **After Save** the list shows the file at once and opens its detail.
- **Row**: the label, and under it the type and size: "PDF · 1.2 MB". The
  type is the file name's extension in capitals ("FILE" if it has none). A
  document icon instead of the login's icon. Search matches the label and
  the file name. Sort by Name uses the label.
- **Detail**: label, file name, size, notes, a switch "Shared" (see
  "Sharing"; not on a photo kept with a card or an ID), "Added <date>", and
  one status line:
  - "On this device" when the blob is here;
  - "Not on this device yet" otherwise, with the hint "Unlock with a device
    that has it". Open and Export are then disabled. The line changes by
    itself when the blob arrives over the link.
- **Open**: shows the file inside Vulti where the platform can (Apple:
  Quick Look; Android, Windows and Linux: images, text and PDF, from
  memory). Anything else: "No preview.
  Use Export".
- **Export**: the system "save as" dialog, prefilled with the file's name.
  This writes a decrypted copy outside Vulti; it is the only way a file
  leaves the app.
- **Edit**: Label and Notes only. **Delete** (confirm): "Deletes it from
  all your devices".
- A decrypted copy made for a preview lives only in the app's own
  temporary directory and is removed when the preview closes, when the
  vault locks and at app start.
- **Preview**: when the blob is on this device, the detail shows a preview
  under the label: an image (`mime` image/*, or an image extension) small
  enough to fit, a PDF's first page with an edge, or a text file's first
  12 lines (from its first 4 KB, "…" when there is more). "Tap to open"
  under it ("Click to open" on the Mac, Windows and Linux); a tap does
  what **Open** does. It is decoded in memory, with no decrypted copy
  written, and goes when the detail closes. A file of any other type, or
  one that can't be read as its type (a PDF with a password), shows none.

### Photos (unlocked only)

Photos are files (one file entry per photo) and follow everything above.

- **Take Photo** (iPhone, Android, Windows, Linux): the camera. iPhone: the system camera
  sheet (`UIImagePickerController`), which saves nothing to the photo
  library. Android: a camera screen inside Vulti (CameraX, the QR
  scanner's library) titled "Take Photo", with a **Take Photo** shutter and
  Close; the camera permission is asked the first time (the app already
  holds `CAMERA` for scanning). Refused: back to the list. Windows and
  Linux: + > **Take Photo**, the scanner's camera inside Vulti, with a
  **Take Photo** shutter and Close; no camera: "No camera found".
- **Choose from Photos** (iPhone, Mac, Android): the system photo picker,
  images only, up to 20 at once. It runs outside Vulti and needs no
  photo-library permission; only the chosen photos reach the app.
- **Mac**: also File > **Import from iPhone or iPad** > Take Photo
  (Continuity Camera), while the vault is unlocked.
- **One photo** opens the file form, as a picked file does: Label
  (prefilled "Photo 2026-11-28 140312"), the name and size, Notes, Save.
  **Several photos** are each saved at once as their own file entry
  ("Photo … .jpg", "Photo …-2.jpg", ...), without a form; the Apple apps
  say "N photos added". A photo that cannot be read is skipped with "1
  photo could not be read".
- **What is stored**: the photo re-encoded as a JPEG with no metadata (no
  location, time, camera or comment; orientation applied), at most 4096
  pixels on its longest side (a 12 MP photo keeps its size), quality 0.85
  (`docs/SPEC.md` 6.10). Nothing is written unencrypted: the photo is read,
  re-encoded and sealed in memory, and never saved to the photo library,
  the gallery or a cache.

## Cards, IDs, Wi-Fi, notes and SSH keys

Typed items, stored and synced like logins (docs/APP-PROTOCOL.md "Items").
While locked, Get finds them (SPEC.md 6.24, 6.25) by their title, by any
word of a title of several words ("Harbour Farm" by "harbour" or "farm",
then listed with harbour.com's logins), and by "card", "id", "wifi",
"note" or "ssh" (an ID also by its kind of document): a card shows its holder, number and expiry, with its CVV on
the other device and never its PIN; an ID its fields; a Wi-Fi network its
name, password and security; a note its text; an SSH key its public key
and "Private key: Unlock to see it". Each result is a card like a
login's: the kind's icon and the title, then each field with Copy, secret
ones masked with a reveal button; in a list of several, the row's second
line is the kind ("Wi-Fi", "SSH key"). A Wi-Fi network's card also has
**Show QR** and **Join**, as on its detail (Join on iPhone and Android).
Each row of a locked Get's list starts with the vault list's icon: the
site's letter in a circle for a login (on iPhone and Mac, the username's
letter), the kind's icon for a card or item, a document for a file. Fill never offers them.

**Adding while locked.** The locked home's **+** (every app, the desktop
included) lists Login, Secure note, Card, File, ID, Wi-Fi and Secret key, and
each opens its form at once, with no unlock: the same form as unlocked
(Scan included), without what needs the open vault (Show in decoy). Save
asks for the same check as a locked login Add and puts the new item in the
main vault's inbox, like a login saved while locked: it is in the vault at
the next unlock, or sooner when automatic sync hands it to an unlocked
device, and the home's "not yet in your vault" reminder counts it (by its
title). It is in a locked Get from the next unlock on. A card's or ID's
scan photos are kept too (see "Scan card and Scan ID"): each is sealed as
its own file save in "Scans", before the item that lists it, so they join
the vault together and each is a "File added" row in the reminder. A locked
device can only add an item, never change or delete one.

- **Add**: **+**, then the kind. A form with the kind's fields in order
  and **Notes**; no name to type: the row is named from the fields (core
  `itemTitle`: "ANZ Visa •• 4242", "AJ Passport AUS", "me@laptop"), and
  saving an older item drops the name it was given. A secure note opens its own page instead
  ("Notes" below), except from the locked home's **+**, where it is this
  form (**Title** and **Text**; Text is the note editor with its
  formatting bar, under it on iPhone and Android, along its top on the Mac
  and the desktop, without Picture):
  - Card: Bank or issuer, Network (a menu: Visa, Mastercard, Amex,
    Discover, UnionPay, JCB, Diners Club; left at "—" the name reads it
    from the number), Cardholder, Number, Expiry (MM/YY), CVV, PIN
    (optional).
  - ID: Kind (Passport, driver's licence...), Name, Date of birth,
    Number, Issuer or country, Issued, Expires. The three dates are picked
    from a date picker (shown as "8 Jul 2031", kept as YYYY-MM-DD), each
    with a clear button; a value that isn't a date shows as typed.
  - Wi-Fi: Network name, Password (empty for an open network).
  - Secure note: no fields.
  - Secret key: a tab bar across the top, **Private key** (a seed phrase
    too), **API key** and, on a new key, **SSH key** (which turns the form
    into the SSH key form below; Notes stay); then Title, Public key or address, Private key or
    mnemonic (both several lines), Passphrase, Notes. The tab is the key's
    type: kept with it, not a row, and its name when the Title is empty.
    An SSH key's Edit has no tab bar.
  - SSH key: Private key, Public key (both several lines, monospaced),
    Passphrase. Above them on a new key (unlocked; "SSH agent" below):
    **New key on this Mac** (Mac only) and **New key for two devices**
    (a vault of two or three devices). Either makes the key at once and
    the form becomes Name and the public key, read only, with a line
    saying who signs; there is no private key to type. Cancel drops a key
    made on this Mac. A vault from before these keys shows instead "To
    make a key that two devices sign with together, make a new emergency
    key first (Settings, Backup and export)."
  Secret fields (card number, CVV, PIN, Wi-Fi password, private key,
  passphrase) are masked while typing, with a reveal button; the number
  pad for card number, CVV and PIN. Save once anything is filled in. After
  Save the list shows the item and opens its detail.
- **Scan card** and **Scan ID** (camera icon) at the top of the Card and
  ID forms (Add and Edit) take a **photo** and read it: never a live
  camera feed. iPhone and Android: Vulti's own camera with frames in the
  document's shape, each photo cropped to its frame (that is what is
  read and kept). Scan card: one card-shaped frame, "Fit the card in the
  frame", **Take Photo**. Scan ID: **ID card** or **Passport** above the
  frames. ID card: two card-shaped frames, **Front** above **Back**, each
  taken with its own button (the photo then shows in its frame; tap again
  to retake), and **Done** once either is taken. Passport: one frame the
  shape of the photo page, "Fit the photo page in the frame", **Take
  Photo**. Mac, Windows and
  Linux: a picture chosen from a file. Everything is read on the device
  (Vision; Android: PaddleOCR's bundled English models run by ONNX
  Runtime, and ZXing; Windows and Linux: ZXing; nothing goes to the
  network).
  - Card: Cardholder, Number and Expiry from the front of the card
    (iPhone, Android, Mac; Windows and Linux have no text reader, so
    their **Add photo** keeps the photo and reads nothing). The number
    must pass the Luhn check; the expiry is MM/YY (the date by "VALID
    THRU" / "EXP", else the latest); the cardholder is a line of two or
    more words in capitals that is not the bank's, the network's or a
    label. "Check the details, then add the CVV"; the CVV is never read.
  - ID: first the barcode on the back of a US or Canadian driver's licence
    or state ID (PDF417, core `idFromBarcode`: Kind "Driver's licence",
    Name, Date of birth, Number, Issuer as "CA, USA", Issued, Expires); else the
    machine-readable lines at the bottom of a passport's photo page or an
    ID card (core `idFromText` over the photo's text lines: Kind
    "Passport" / "ID card", Name as "Given Names Surname", Number, Issuer
    as the printed country code, Expires; the number and expiry must pass
    their check digits; Date of birth); else the card's printed text,
    front and back (core `idFromPrintedText`; the name from the front
    only): a **Medicare card** (Kind "Medicare card", Number with the
    holder's reference number as "1234 56789 0, IRN 1", Name, Issuer
    "AUS", Expires as the last day of "Valid to"); a **driver's licence**
    with no barcode the app reads (Australia and others: Number and
    Expires after their labels, read through a lost space or one misread
    letter ("LICENCENO"); else the latest date printed; Issued; Date of
    birth as the earliest date; Issuer as "NSW, AUS", from the state's
    name or the address's "VIC 3116"; Name as the capitals near the top);
    any other card (Kind "ID card": a labelled number, a labelled expiry,
    a date or a month; a payment card's number is not taken). Windows and
    Linux read the barcode only.
    "Check the details".
  - What was read replaces those fields in the form (a card's number
    revealed); the rest of the form stays. Nothing read: "Couldn't read
    the card. Type it in instead." / "Couldn't read the ID. Type it in
    instead." (the photo is still kept).
  - **The photo is kept** with the item: a **Photos** row on the form
    shows each photo taken (a thumbnail, with a remove button), up to 4
    (front and back: scan each). Nothing is saved until Save; Cancel
    drops them. At Save each new photo becomes a photo file entry, cleaned
    like any photo (see "Photos": re-encoded, metadata stripped), labelled
    as core `itemPhotoLabel` says in the folder "Scans": an ID's own name
    from its fields, "<first name> <document> <issuer>" ("AJ Driver's
    licence NT photo"), so two IDs' photos never share a label; a card's
    "<item's name> photo". A scanned ID is named the same way ("AJ
    Driver's licence NT"), from its fields. The item's `photos`
    field lists their entry ids (core `itemWithPhotos`). A photo removed
    on the form is deleted at Save. A locked device's Add form keeps them
    too: at Save, under the one check, each photo is encrypted into the
    blob store and queued as a file save in "Scans", like a file dropped on
    the locked app, and the item lists them by the ids they will have in
    the vault (core `acceptedEntryId`), so card and photos join together
    at the next unlock. Tapping a photo (detail or form) opens a full-screen gallery
    of the item's photos: swipe (phones) or arrows and the arrow keys
    (Mac, Windows, Linux) between them, "1 of 2" with "Front" / "Back"
    when there are two, pinch to zoom on phones; Done, Back or Esc closes
    it. Photos are decrypted into memory only.
- **Scan** (QR icon) at the top of the Wi-Fi form (Add and Edit) reads a
  network's join code: a router's sticker, a printed card, or the "Share
  Wi-Fi" code Android and iOS show for a network the phone is on (a
  screenshot of it works too). It fills in Network name and Password
  (empty for `nopass`), and the Name when empty (core `wifiFromQr`). Nothing is saved until Save. iPhone and
  Android: the camera or a picture; Mac: the camera or an image file;
  Windows and Linux: an image file. Another code: "That isn't a Wi-Fi
  code."
- A card's number shows as printed, in groups of four ("4111 1111 1111
  1111"; Amex 3782 822463 10005), in the item and in Get; **Copy** copies
  the digits only.
- **Row**: the kind's icon (card, ID, Wi-Fi, note, key / terminal), the
  title (without one: the first field that is not secret, e.g. the network
  name; then the kind's name) and under it the kind: "Card", "Wi-Fi". The
  "decoy" pill as for a login. Search matches the title, the kind and the
  fields that are not secret, and the notes; never a secret. Sort by Name
  uses the title.
- **Detail**: title and kind; each filled-in field with **Copy**, secrets
  masked with a reveal button (a key shows in full, monospaced, once
  revealed); a card's or ID's **Photos** (thumbnails, from core
  `itemPhotos`; one whose entry is gone is skipped; a tap opens it as any
  photo); notes ("Text" for a note); **Show in decoy**; "Added <date>";
  **Edit**; **Delete** (confirm: "Deletes it from all your devices", with
  photos "Deletes it and its photos from all your devices": its photo
  entries are deleted too). A "Shared" switch as on a login (see
  "Sharing"); the item's photos are never shared with it.
  - Wi-Fi: **Show QR**: the network's join code (`WIFI:T:WPA;S:...;P:...;;`,
    `T:nopass` without a password)
    large, with the network name and "Scan with the camera to join".
    **Join** (iPhone, Android, Windows and Linux; hidden while the network
    has no name): the device joins the network. iPhone asks "Join <name>?" and keeps it
    as a known network ("Joined <name>"; declining shows nothing); Android
    11 and later shows the system's "Save this network?"
    ("Saved <name>"). A password joins as WPA (WPA2 or WPA3), none as an
    open network. Windows adds it as a Wi-Fi profile (the WLAN API) and Linux
    as a NetworkManager connection, then connects; the line under the
    buttons reads "Joining <name>…", then "Joined <name>". A failure shows
    the system's reason; Copy and Show QR still work. The Mac has no
    Join: macOS gives apps network names only with Location permission,
    which Vulti does not ask for.
  - SSH key: **Copy** on the public key copies it as plain text; the
    private key and passphrase copy as secrets. A key Vulti signs with
    shows only its public key, and under it who signs: "The key is in
    this Mac and never leaves it. Touch ID each time ssh or git uses it.",
    "The key is in another of your devices and never leaves it. Only that
    device signs with it.", or "Signs with two of your devices together.
    No device holds the whole key." That line describes SSH signing.
    A full vault unlock separately releases the vault secret on each
    endpoint (SPEC 6.4, 6.31). Deleting a key that is in this Mac
    says so: "Deletes it from all your devices, and the key from this
    Mac. Nothing signs with it again."
  - A field this version does not know (written by a newer app) is shown
    masked under "Other fields" and kept on Edit. An item of a kind this
    version does not know shows its title and notes, with no Edit.
- **Edit**: the same form, filled in. **Delete** removes it everywhere.
- Copied secrets leave the clipboard after 60 s where the platform allows.

## Notes

A secure note is Markdown, written on a page of its own like Apple's
Notes, on every app (iPhone and Mac: `apple/Shared/UI/NoteEditor.swift`;
Android and the desktop: one shared editor, `com.vulti.notes.NoteEditor`).
Notes live on the **Files side**, in folders beside the files (below,
"Files"), not in the passwords list; a search on the passwords side still
finds them, and so does the locked Get. **+**, New Note, on the Files side
(in the folder open there), or tapping a note, opens the page: just the
text, the cursor in it, no Save. It saves a moment after typing stops
and on leaving; a note left empty is deleted, as in Notes. The note's
title is its first line with words, without the marks. A note from before
(its title apart from its text) opens with the title as a `#` first line.

- **What it understands**: `#`, `##`, `###` headings; `**bold**`,
  `*italic*`, `~~struck~~`, `` `code` `` and fenced code blocks; `- ` bullets,
  `1. ` numbers, `- [ ] ` checklists (`[x]` ticked), `> ` quotes; links
  `[text](https://…)` and bare addresses; `|` tables; `---` rules. The
  page hides the marks and shows what they mean, as Notes does: headings
  large with no `#`, bold bold with no `**`, a checklist item a round box
  (gold with a tick when done, its words struck through), a bullet a gold
  dot, a quote a gold bar, a rule a line, a link only its words (gold,
  underlined), code on a tinted background, a picture the picture. An
  empty item keeps its dot or box. Numbers and tables show as typed.
  Typed Markdown works too: the marks hide once they are complete. What is
  saved is the Markdown, word for word, so every app and agent reads the
  same note.
- **Formatting bar** (over the keyboard on iPhone and Android, along the
  top on the Mac and the desktop): Heading (# → ## → ### → none), Bold,
  Italic, Strikethrough, Checklist, Bulleted list, Numbered list, Quote,
  Code, Link, Table, Picture. Each acts on the selection or on the
  selected lines, and off again where it is already on. Keys: ⌘B, ⌘I, ⌘K
  (link), ⇧⌘X (strikethrough), ⇧⌘L (checklist); Ctrl on Windows and Linux.
- **Typing**: Return in a list goes on with it (the next number, an empty
  box); Return on an empty item ends the list. Backspace at the start of
  an item (or a heading, or a quote) takes its mark away, so the line is
  plain text again; just after a hidden mark it deletes the letter before
  it. The cursor never stands inside a hidden mark: on a list line it
  stays after the dot or box, and moving back from there goes to the line
  above. A tap on a checklist's box ticks it, without moving the cursor. A link opens on a tap while the
  keyboard is down (on the Mac and the desktop, on a click); only web and
  mail links open. Pasted text comes in plain; dashes and quotes stay as
  typed.
- **Pictures**: Picture opens the photo picker (the desktop: an image
  file). The picture is re-encoded with only its pixels (no EXIF, GPS or
  other metadata), at most 2048 px, and saved as a file in the **Note
  pictures** folder; the note gets `![](vulti:<its id>)` on a line of its
  own, and the picture shows in place of that line, as wide as the page
  at most. A picture not on this device yet shows its line, small and faint. Pictures
  added on the page and taken out of the note again are deleted on
  leaving; deleting the note deletes its pictures, unless another note
  shows them.
- **More** (⋯): Show in decoy, Delete ("Deletes it from all your
  devices").

## Importing passwords (unlocked only)

- **+**, **Import Passwords…**, then the system file picker for a CSV
  export: Apple Passwords (**File → Export All Passwords to File…**),
  Safari, Chrome, or any CSV with URL / Username / Password columns
  (matched by name, case-insensitive; also Title, Notes, OTPAuth).
- Column names from other managers are matched too: Dashlane's
  `otpSecret` or `otpUrl` becomes the login's code and its `username2` /
  `username3` go to the notes; RoboForm's `Name` / `Url` / `Login` /
  `Pwd` / `Note`; and Keeper's export, which has **no header row**
  (Folder, Title, Login, Password, URL, Notes, Shared Folder, then custom
  field name/value pairs — the code is the field named `TFC:Keeper` or
  `$oneTimeCode`, other fields go to the notes).
- A sheet (Android: a page, **Import passwords**) shows how many logins are **New**, **Already in Vulti** (same
  root domain, username and password as a login in the vault, so
  `login.example.com` matches `example.com`), **Repeated in the
  file** (the same as an earlier row, imported once) and **Empty rows
  skipped**, then lists the new ones. A row without a password is the same
  only if its notes and code match too, so different notes are all kept. Nothing is saved before **Import**.
- Each row becomes a login: Site from the URL (or the title if it is a
  bare host), the password unchanged and Notes from Notes plus the OTPAuth
  URI, spaces at their ends kept in every layout (Keeper's other fields
  too), and the title when there is no site. A row without a site
  gets `quick = false`. All are saved in one batch (one reconcile, one
  quick-store rebuild) and sync like any other edit.
- After Import, the sheet offers **Move CSV to Trash** (iPhone, Android:
  **Delete CSV**) and says the file holds every password in plain text.
  Android then shows **Done**.
- The CSV that Settings, **Export passwords as CSV…** writes is in this
  layout and imports back unchanged (commas, quotes and line breaks
  included). Moving a whole vault, files included, is the encrypted backup
  instead ("Settings").
- **From another app** (iOS / macOS 26+): Passwords > **Export to app**
  (or any app using Apple's credential exchange) lists Vulti once its
  AutoFill extension is turned on in AutoFill & Passwords. The system opens
  Vulti with a one-time token. Locked: the token waits (never the
  passwords) and the home says "Unlock to finish the import"; at unlock the
  accounts are fetched and the same sheet opens, headed "From <app>". A
  login becomes an entry; its one-time-code setup (as an `otpauth://` URI)
  and note go to Notes; a note alone becomes a note; items with only
  passkeys, cards, IDs and the like are counted as skipped. No file is
  written, so there is no Trash step.

## Importing one-time codes (unlocked only)

- **+**, **Import Codes…** gathers one-time (TOTP) codes from another
  authenticator and places each on a login.
- **Scan codes**: the camera reads **Google Authenticator** transfer
  codes (its **Transfer accounts → Export** screen shows one or more QR
  **codes**; scan them one after another). A running count shows how many
  are in, and that it is still waiting when an export spans several codes.
  On the Mac and desktop, choose a **picture** of a code instead (a
  screenshot); a picture is a "key", a QR is a "code".
- **Choose an export file**: **Aegis** (its plain JSON **Export**),
  **2FAS** (a `.2fas` backup saved without a password), or a plain-text
  file of `otpauth://` links, one per line (Ente Auth and others). An
  **encrypted** backup cannot be read — the error says to export again
  without a password.
- Each code is matched to a login by its issuer (as a site or a site
  name) and account: a matching login with no code yet gets it; a code
  with no login makes a **new login** (with the code, no password); when
  more than one login fits, or the one that fits already has a code, the
  code is listed for you to place (pick a login, or a new one). Codes are
  saved in one batch and sync like any other edit.
- **Not imported** lists codes Vulti keeps out: counter-based (**HOTP**)
  codes, Steam and other kinds, and any whose secret could not be read.
  Only time-based codes import.

## Settings (from the list; a gear)

Mac and iPhone: a sheet with **Done** at the top right.

- **AutoFill**: **Safari and apps** (turn on Vulti in AutoFill & Passwords;
  its title in gold; a click or tap opens those system settings,
  `ASSettingsHelper`).
  Android: **Browsers and apps**, also gold: "On", or "Tap to choose Vulti
  as the autofill service."; a tap opens Android's picker, or once Vulti is
  chosen the system's passwords page. Then, once it is chosen, a row for
  each installed browser with its own switch for other services (Chrome,
  Brave, Vanadium): "On", or "Tap, then choose Autofill using another
  service."; a tap opens that switch in the browser.
  On the Mac also the browser extension, from inside the app with nothing to
  download (see "Browser extension (Mac)" below).
- Password health: **Check for breached passwords** (see "Password health").
- **Decoy**: a switch **Use retired logins as decoy** (see "Decoy vault").
- **Sharing**: one row, with "Off" or "<p> people · <n> shared" under it,
  that opens the Sharing pane (see "Sharing", **Settings, Sharing**).
- **Reminder**: a switch **Remind me about unsynced passwords**, on by
  default, a setting of the device (APP-PROTOCOL.md "Daily reminder").
- **On trial** (every app, in a build with iroh): a switch **Use iroh as well as tailcat**, on
  by default, a setting of the device read at launch, and under it one
  line each for iroh and tailcat with this device's counts ("iroh: first
  14, also connected 2, too slow 0, failed 0"; "failed" is a dial that
  failed while the other way connected, never one neither got through). Footer: "Between networks,
  Vulti tries both and uses the first to connect. Close and open Vulti
  after changing this." (APP-PROTOCOL.md "Over iroh".)
- This vault: its name, one row per device of the vault (its name, and
  "This device", "Synced <time>" or "Not synced yet"), and key storage:
  "Secure Enclave" or "Software" (Apple), "StrongBox", "TEE" or "Software"
  (Android), "TPM" or "Software (system keyring)" (Windows, Linux).
- **Activity** (every device, under This vault): a row "Activity" with the
  line "Unlocks, Gets and changes, on each device", opening a page titled
  "Activity". It lists what happened with the vault, newest first. Each row
  is one line of what happened, for example "Unlocked with Pixel A",
  "Get for bank.com", "Get found nothing", "Get refused (too many tries)",
  "Locked Add for shop.example", "AutoFill for bank.com", "Device added",
  "Shared with Sam", "Sam's saves taken in (2)", "Decoy now shows 3 logins",
  "Helper asked for 3 logins", "3 logins allowed for Helper for 1 h",
  "Declined Helper's ask", "Ended Helper's access", "Helper used bank.com",
  or "In the decoy vault: Unlocked with Pixel A". Under it is the device it
  happened on and when ("Pixel B · 28 Nov 2026, 14:05"). With nothing yet:
  "Nothing yet". Footer: "The last 100 events. Something you did not do here
  may mean someone else has one of your devices." The list is read only and
  is gone at lock. In the decoy vault the page looks the same and holds what
  the decoy may show (`docs/SPEC.md` 6.19): no site it does not hold, no
  locked Add, nothing about the real vault's settings.
- **Rename vault** (any device hosts, from the vault name's **Edit**; the
  other devices take part by scanning): a "New name" field, typed twice, the
  warning "Don't forget this name. It can't be recovered.", and the button
  "Rename", with the hint "Needs your other device"
  (two-device vault) or "Needs both other devices" (none in a one-device
  vault, which renames here alone: no QR, straight from biometrics to the
  tick). Then biometrics / device passcode, then the QR with "Scan with
  another device", then (three-device vault) "Now scan with the third
  device", then every device goes to its vault list, unlocked, under the
  new name (APP-PROTOCOL.md "Ending unlocked"). Each other device, after its
  scan and approval: "Renaming vault / New name: <new name>" with a spinner
  until every other device has scanned, then its vault list too. A device
  left locked (an older version on the other end, or a one-device vault)
  shows a tick instead: "Renamed / Unlock with <new name> from now on". Every device of the vault is
  needed; cancelling before the last one has scanned changes nothing
  anywhere.
- **Add device** (every device), with a (?) for "Replacing a device" and
  the line "Replaces a lost device. Needs your other device and the new
  one. The lost device can no longer unlock the vault." (in
  a two-device vault: "Adds a third device. Needs your other device and the
  new one. Your emergency key stops working."; in a one-device vault: "Adds
  a second device. Needs only the new one. Your code and key stop working.",
  which skips "Scan with your other device", as Add device after opening
  with the emergency key: the tick says "Your vault is on two devices
  now, and your keys no longer open it. Export an emergency key with both
  of them"). Then
  biometrics / device passcode, the QR with "Scan with your other device",
  then "Now scan with the new device", then "Adding the new device".
  This device locks as Add device starts (its key share is about to
  change; Apple before biometrics, Android right after them). The other
  device that has the vault scans as for an unlock (Scan on its locked
  home); after its approval it shows "Adding a device / Now scan <host>
  with the new device". The new device (with no vault) scans from its home
  screen (Scan on the locked home, or "Scan instead" under "No vault on
  this device"), is asked "Add this device to <name>?" and shows "Adding
  this device". Then all three go to their vault list, unlocked, the new
  device with every password (APP-PROTOCOL.md "Ending unlocked"). A device
  left locked (an older version on the other end) shows a tick instead:
  "Device added / Your lost device can no longer unlock the vault" on the
  host and the other device, "Device added / Unlock with one of your
  devices to bring your passwords over" on the new one. In the decoy vault
  the same screens end with "Could not add the device".
  - **A device a key change left out** comes back the same way, as the
    new device, from its locked home; it keeps everything it holds and
    ends as the new device does (its list, unlocked; left locked, the
    same tick). A device that already holds a vault and
    scans any other Add device code (another vault's, one that finds its
    decoy vault, or one shown by a device it does not know) gets a cross,
    "Already set up".
  - **The other device did not confirm** (its connection was lost, or
    it said nothing for 15 seconds): this device and the new one hold
    the new key, the other one may not. A cross on this device, "<device>
    did not confirm the key change. Bring it back with Add device", and
    the new device still ends as usual (its list, unlocked). The same on
    every platform.
  - **This device never answers**: the other device and the new one,
    once they have saved, wait 30 seconds for the last message, then
    show a cross, "No answer". Nothing they saved is undone; they unlock
    as usual afterwards.
- **Backup and export** (`docs/SPEC.md` 6.17): one row
  in Settings, "Encrypted backup, CSV, emergency key", opening a page of
  that name with the rows below and then **Export emergency key** (its own
  footer, below). On the vault
  that is open (the decoy vault: on what it holds, with the same screens).
  Footer: "A backup is encrypted. It opens only in this vault, unlocked with
  two of your devices. Restoring adds what is missing and never undoes a
  newer change." (one-device vault: "… unlocked with this device and a
  key, or on a new device with the code and the key. …", and above the rows "Last
  backup <date>" or "No backup yet").
  - **Back up automatically…** (one-device vault only; `docs/SPEC.md`
    6.17 "Automatic backup"): the folder picker; the first backup is
    written at once. On, the row is the line "Backs up to “<folder>” after
    every change, replacing the last backup.", then **Change backup
    folder…** and **Stop automatic backup** (the file stays), and "Last
    backup" shows the time too. A write that failed: "Automatic backup
    failed. Choose the folder again."
  - **Include files** (a switch, on; only while the vault holds a file on
    this device), "N files, 12.3 MB".
  - **Save encrypted backup…**: the save panel (Mac), the Files save dialog
    (iPhone) or the system "save as" (Android), named "Vulti backup
    <yyyy-mm-dd>.vultibackup". Then "Backup saved as <file>." and, if some
    files are not on this device, "N files are not on this device yet and
    not in the backup."
  - **Restore from backup…**: the file picker, then one line: "Backup of
    <date>: N items added." (or "nothing was missing."), "N files
    restored.", "This backup has no files." Refused: "This backup is from
    another vault, or it was changed." / "This file is not a Vulti backup."
    / "The backup's files are damaged or cut short. Its logins were
    restored."
  - **Export passwords as CSV…**: first "Export every password in plain
    text?" / "The CSV is not encrypted: anyone who gets the file can read
    every password in it. Delete it as soon as the other app has imported
    it." with **Export CSV** (red) and Cancel; then the save dialog
    ("Vulti passwords <yyyy-mm-dd>.csv": Title, URL, Username, Password,
    Notes, OTPAuth; logins only, no notes alone, no files); then "CSV
    saved" / "It holds every password in plain text. Delete it as soon as
    the other app has imported it." with **Move CSV to Trash** (Mac, Windows, Linux),
    **Delete CSV** (iPhone, Android) or Keep, as after a CSV import.
- **Export emergency key** (`docs/SPEC.md` 6.18),
  with the line "For when two of your devices are lost. Needs all three
  devices." (two-device vault: "For when one of your
  devices is lost. Needs both devices."). In a one-device vault the row is
  **Make a new code and key**, "For when the code or key is lost. Both are replaced.": no
  QR and no other device; the approval, "Making new keys", then the one-device
  setup's steps 1 to 3 (a new QR code and a new picture key, and their
  checks; Adding a vault). The vault locks first; nothing is saved until
  the new code and key are checked (Cancel keeps the old code and key), then the
  vault opens again and its list shows (if it does not open: "New code and key
  checked", "Your old code and key no longer open the vault", locked). The decoy vault
  shows keys of the same kind, saves nothing and opens again too.
  - **The form**: "Export emergency key" / "Replaces the current key.
    Needs both devices" (three devices: "… all three
    devices …"; Android: "… every device …"), then the choice and warnings
    of "Adding a vault": Picture, with **Export** always enabled; QR code,
    with **Export** (enabled at 8
    characters, both fields the same; the vault's name is refused with "Use
    something other than the vault's name").
  - **The run**: biometrics / device passcode, the QR with "Scan with your
    other device", then (three-device vault) "Now scan with your third
    device", then "Making the emergency key". The device locks as the
    export starts (its key share is about to change; Apple before
    biometrics, Android right after them). Each other device, after its
    scan and approval: "Making an emergency key" with a spinner, then the
    same key on the same screen as the host's (below), with **Done**: every
    device that took part shows the key, with the vault open behind it
    (APP-PROTOCOL.md "Ending unlocked"), and Done goes to the vault list (a
    device left locked: to its locked home); for a picture, every device shows
    the picture choice, so the user can pick the picture on any of them
    (start on the Mac, choose from the phone's photos). The first device to
    make a picture sends it to the others: they show "Picture key made on
    <device>" / "Receiving the picture" with no **Done** or **Check key**
    (they come only with the picture, or once nothing more can come), then the same picture on the key
    screen with "Made on <device>", **Save image**, **Save to Files** (and
    Print where the share sheet has it) and **Done** (**Check key** where
    the run ends with the check), without **Choose another picture**. If
    the maker chooses another picture, the others show the new one. On
    every device the picture's key screen shows "Waiting for every device
    to get this picture" in place of **Done** or **Check key** until every
    device has that picture, or the connections closed (APP-PROTOCOL.md
    "The picture on every device"). On
    every device that took part, the key screen's picture has a second
    warning under the first: "Do not proceed unless all devices have the
    same key displayed here" (not on a one-device vault). The picture key lives only while the devices are connected: a
    device whose connection to the host closes before any picture was made
    shows "No picture was made here" / "Make it on <host>, or export the
    emergency key again". A host from before this does not hand it over:
    then a tick "Emergency key made". Cancelling before the commit changes
    nothing anywhere.
  - **A device that did not confirm**: the key is the vault's all the
    same and is shown as usual. The host's key screen (not the other
    devices') adds one line under its title: "<device> did not confirm the
    new code. Bring it back with Add device" (QR), or "<device> did not
    confirm the new key. Bring it back with Add device" (picture, on the
    picture choice and on the picture). It stays while the key screens do.
    When neither of the other devices confirmed it names both and says
    "them": "<a> and <b> did not confirm the new code. Bring them back
    with Add device" ("the new key" for a picture). A device counts as
    not having confirmed when its connection was lost or it said nothing
    for 15 seconds after the key was made. A device that saved and then
    hears nothing from the host for 30 seconds shows a cross, "No
    answer", and keeps the new key. The same on every platform.
  - **The emergency key screen** (QR): "Your emergency code", the QR,
    its warning (as in "Adding a vault"), **Save image** (Apple: the share sheet, with Save Image and
    Print; Android: straight into the gallery's Pictures, "Saved to your
    gallery"), **Save to Files** (the system "save as" dialog with a PNG,
    Emergency code.png on Apple and emergency-code.png elsewhere, to a
    folder the user picks) and **Done**.
  - On Mac and iPad the key's QR or picture can also be **dragged** out of
    the app (to the desktop, a folder or another app): it drops as the same
    PNG Save to Files writes, with the same name.
  - **The emergency key picture screen** (Picture), on every device that
    took part:
    "Your emergency key", "Choose a picture to hide it in", then
    **Upload a picture** (Photos or Files; a drop on the Mac) and, under
    "Or pick one", a grid of the gallery's pictures. A choice shows "Hiding
    the key in your picture" for a few seconds; a picture that can't carry
    the key through a print says "This picture can't hold the key. Try
    another, or pick one below" and the choice stays. Then the picture
    with the key hidden in it, the warning of the form, **Choose another
    picture** (a button on the picture: the same key, in another picture),
    **Save image** (Apple: the share sheet with a PNG named Picture.png:
    Save Image, Save to Files; Android: picture.png straight into the
    gallery's Pictures, no folder of Vulti's), **Save to Files** (the "save as" dialog with the
    same PNG) and **Done**. The same screen serves setup's picture key and
    a one-device vault's picture key.
  - Done returns to the locked home. In a two-device vault Done is
    **Check key** instead on the host, and on the other device if the
    picture was made there; those runs end with the check of "Adding a
    vault", and a check passed on one device clears the host's "not saved"
    line too (the tick "Checked on <device>" on the host, if still on these
    screens). On Windows and
    Linux the key screen has **Save to Files**, **Choose another picture** for a picture,
    and Done (Check key on a two-device vault's host): there is no share
    sheet or printing there.
  - Nothing in Settings says whether a key exists, and the decoy vault
    shows the same item and the same screens, ending with a key of the same
    look (a QR, or a picture in a random style).
- **Delete vault** (red; a dialog, "Delete vault", confirmed by typing
  DELETE in its field, with Delete vault and Cancel): removes this
  vault from this device only (its slot; and, if it is the main vault, the
  quick store), together with its decoy vault, and returns to the locked
  home. The device's identity key and quick key stay: other vaults use
  them. Line under it and in the confirmation: "Your other two devices keep
  the vault." (two-device vault: "Your other device keeps the vault.";
  one-device vault: "This is the vault's only device. Only a backup and
  the code and the key bring it back."). When logins others shared with
  this device are kept beside the vault, they are removed with it and a
  second line says so: "Logins shared with this device are removed too."
- **About** (the last section, every device): rows **Docs**, **Privacy**
  and **Terms**, each with a chevron, and **Version** with the app's version
  and build ("1.0 (1)"), not tappable. The three pages are the site's own
  (site/docs.html, privacy.html, terms.html), downloaded when one is opened
  from https://vulti.org/help.json (made by `scripts/build-help.py`) and
  drawn by the app in its own style, not in a web view:
  - **Docs**: a list of the topics under their group names ("Getting
    started", "Every day", ...), with the line under the title. A topic opens
    its own page: its title, the line that says what it is, **How to use**
    (steps, lists, the platform table as one card per row), the iPhone
    screenshot from the site (light or dark to match), and **How it works**
    folded shut under its heading (a tap opens it). A link to another topic
    opens that topic; Privacy and Terms open those pages; any other link
    opens the browser.
  - **Privacy**, **Terms**: the title, the opening lines, "Last updated
    <date>", the site's note while there is one, then the text with its
    headings and lists.
  - The last copy is kept on the device, so a page opens at once (and
    offline) after the first time; a newer copy replaces it in the
    background. With no copy and no network: "Couldn't load. Check the
    connection." with **Try again** and **Open in browser**. Nothing is sent
    but the requests for the file and the screenshots (privacy.html "What
    leaves your device").
  - Windows and Linux: Docs, Privacy and Terms are also in the Help menu,
    under the help sheets. Mac: Help > Vulti Help opens Docs.

## Co-signers

Built for an Apple Watch and its iPhone, and a Wear OS watch and its
Android phone: adding it, Unlock and 2FA codes
(SPEC.md 6.35). Not built: a phone as a co-signer (scanning, its card), a
Mac asking one, bringing a lost phone's vault back with the
watch, and handing a co-signer its new share after a key change (its row
says **Add again**). A co-signer is a device that helps your devices unlock
and show 2FA codes, with nothing to do on it, and never gets the vault. The
apps call it by what it is, "your watch"; "co-signer" is only on its own
screen.

- **Where it is.** Never on a page of its own. It is added at **Add vault**
  ("Adding a vault", phone + watch + code) or with **Add device**, and is
  listed in Settings with the vault's devices, a watch beside its name,
  "Helped <time>" (or "Not used yet", or "Left out by a key change"
  with **Add again**) under it, and **Remove**.
- **Add device**, on a phone with a watch paired that does not help this
  vault yet: **Apple Watch** (Android: **Watch**) or **Phone or computer**. The watch:
  biometrics / device passcode, then "Answer on your watch" ("Open Vulti on
  your watch" until it is open there, "Install Vulti on your watch" until
  it is installed; Android cannot tell the two apart, so there one line
  says both). Android asks for Nearby devices first; without it, with
  Bluetooth off or with no watch paired, it says so. Nothing is scanned or pressed on the other device while
  the two are linked, as they are after an unlock. With no link:
  "Scan with your other device" first; that device then shows "Adding a
  co-signer / Now answer on the co-signer". A one-device vault opened with
  its watch: "Scan your code / Adding your watch needs it", then it goes on by
  itself. Nothing locks:
  no key changes.
- **The co-signer** scans from its locked home (Scan), or, a watch,
  gets the code from its phone. It is asked "Be a co-signer for <host
  device name>?" with the line "You'll help them unlock when you're near
  them, with Vulti open. You won't see their passwords." and a field
  **Name** ("Anna's phone", prefilled with the device's name), then
  **Be a co-signer** and **Cancel**. Then a tick on every device, "<name>
  is a co-signer". A watch asks as below.
- **On the co-signer, while Vulti is open**: a card at the top of the
  locked home (a watch: as below), "Co-signer for <host device
  name>", with "Ready" under it, or why not ("Not near <device>" only
  while a device is asking). Each answer adds one quiet line under it for
  a minute, "Helped <device> unlock" or "Helped <device> with a 2FA code",
  with a short haptic on a watch. No buttons, nothing to approve.
  **Stop being a co-signer** (the card's ⋯, confirmed) deletes its
  share; the owner then removes it.
- **A watch's screen** is one sign and one line, in the middle of the
  screen at every size, with the version and build tiny under them. Nothing scrolls, nothing is said twice, and a long
  phone name gets smaller (Wear OS: is cut after three lines). Joining:
  "Help <phone> unlock?" over two round buttons side by side, ✕ (Cancel)
  and ✓ (Be a co-signer; it takes the watch's own name), then a spinner,
  then "Added", or a red cross and "Try again on <phone>" for a few
  seconds. After that: a gold tick and **Ready**; for ten seconds after
  an answer "Unlocked" or "Code sent" in its place; or a grey shield and
  what to do: "Open Vulti on <phone>", "Too far from <phone>", "Add again
  on <phone>" (left out by a key change), "Set a passcode" (Wear OS: "Set a
  screen lock", "Put it on your wrist", "Allow Bluetooth"). On no vault:
  "Add on your iPhone" (Wear OS: "your phone"). A small ⋯ at the bottom:
  "Stop helping <phone>?", ✕ and a red stop. While the iPhone waits for the
  watch it says "Keep Wrist Detection on, so your watch locks when you take
  it off"; a Wear OS watch checks that itself.
- **Remove**, on any of the vault's devices, confirmed: "Remove <name>?"
  with "Your emergency key stops working too. You make a new one now, with
  all three devices" ("both devices"). Then **Remove <name>** / "Makes a new
  emergency key. Needs all three devices": Export emergency key from there
  on, Picture or QR code and the scans. A one-device vault: "Your code and
  spare key stop working too. You make new ones now", then Make a new code
  and key; opened with its watch, it asks for the code first ("Scan your
  code / Removing your watch needs it") and goes on by itself. The watch
  leaves the list when the new keys are saved; cancelled before that,
  nothing has changed. One that a key change already left out goes at once
  ("It already can't help unlock"). The decoy vault looks the same and
  changes nothing.

**Unlock with a co-signer.** Unlock, the vault name, biometrics /
passcode, then, while a co-signer answers (at most 3 s), "Asking <name>"
in place of the QR; then the vault list, with a tick for a second,
"Unlocked with <name> (UWB)" or "(Bluetooth)". The link line stays "Not
linked": a co-signer does not sync. With no answer the QR shows as
before, with nothing said.

**A 2FA code with a co-signer.** On the locked home a login's code row
reads "Asking <name>…" for up to 3 s, then shows the code live with its
seconds left and **Copy**, and "from <name>" under it. With no answer it
reads, as before, "On your other device: open Vulti there". The browser
extension fills the code the same way, with nothing more to press.

## Opening with the emergency key

When two devices of a three-device vault are lost, or one of a two-device
vault. (In a one-device vault this is the normal unlock: the same screens,
then the list as after any unlock, with no "Opened with your emergency
key" bar, and the key is not used up; see below.) On the locked home of the
one that is left,
**Scan** the emergency key's QR (a printout, or the picture shown on another
screen), or Scan's **Choose image** (the gallery icon left of Cancel on a
phone; a button on the Mac) for the picture (Apple: a menu, Photos or
Files; Android: the system photo picker). A picture that holds
no key: a cross, "This picture doesn't open a vault". The camera does not
read a picture key: after four seconds with no code, Scan shows
"An emergency key picture can't be scanned. Choose the image instead."
Then one screen,
"Emergency key": **Passphrase** (QR only), **Vault name** (both typed like
a vault name), the button **Open**, Cancel. Then
biometrics / device passcode ("Open <vault>?"), then the vault list,
unlocked, with no link: the footer says "Opened with your key" and **Add
device**, in place of "Not linked" (see the vault list's link status).

- Wrong passphrase: a cross, "Wrong passphrase" (asked before biometrics).
- A key that was replaced, or another vault's: a cross, "This key no longer
  opens the vault". As always, a name that is not the vault's opens the
  decoy vault, here too.
- **Add device** (the line's button, or Settings) skips "Scan with your
  other device": the QR with "Scan with the new device" at once, then
  "Adding the new device", then both go to their vault list, unlocked, as
  in Add device (left locked: the tick "Device added / Add your third
  device the same way, then export a new emergency key"). The new device sees exactly what it sees in Add device. The key is
  used up by this: the vault now has two devices, and Add device (with the
  two) brings in the third. In a one-device vault the tick is skipped:
  the vault is a two-device vault now, with a new emergency key, and both
  this device and the new one go to **Save your emergency key**, as at the
  end of a two-device setup, each with the vault open behind it. Leaving it
  leaves the "key not saved" line, as there.

**Restore on a new device** (a one-device vault whose device is lost;
SPEC.md 6.27). On a device with no vault for the name typed
on the "Emergency key" screen, instead of "No vault on this device":
"No vault here / Restore it from a backup and your other key" with
**Choose backup** and Cancel. Then the file picker, then the other key:
after the QR, **Your picture key**, "Choose its image" (Mac: "Choose or
drop its image"; the camera does not read a picture key); after the
picture, **Your QR code**, "Scan the QR you saved, or choose its image",
then its passphrase; Cancel on each. The same kind of key again: "That's
the same key. Use your picture key" (or QR code). Then the approval
("Restore <vault>?"), then "Restoring", then the one-device setup's key
screens from **Your QR code**; nothing is saved until the new code and key are
checked, then the vault opens, the backup's files are restored, and the
list shows (the old code and key stop working). A refusal shows on the other
key's screen. Refused: "These keys weren't made together" (two
keys of different epochs), "This backup isn't from this vault" (the keys
don't open it), "This file is not a Vulti backup", "This backup is from a version
of Vulti this one can't read" (any version but 2).

## One-time-code setup links (otpauth://)

Vulti opens `otpauth://` links, so it can be picked under "Set Up Codes In"
(Apple: AutoFill & Passwords > Verification Codes; Android: opening such a
link offers Vulti). A site's "set up two-factor" link or QR then opens
**Add code to**: the code's issuer and account, Suggested logins (same site
name as the issuer, or the same account), "New login with this code" (the
+ form, prefilled), and All logins with a search. Picking a login puts the
code on it; one that has a code says "Replaces its code". While locked the
code waits in memory and the home says "Unlock to finish adding the code".

A login's form, once it has a code, shows the live code, a switch **Code on
one device** and **Remove code**. With the switch off (default), a
locked device needs another device to show the code. With it on, any
device with that quick login can show the code after approval. A full
session can show it locally in either mode (SPEC 6.23).

A verification-code field (Apple AutoFill, iOS 18 / macOS 15) offers the
logins with a code: the system lists them ("x.com · jo") from what the
app registered at its last unlock (site and name only), and picking one
opens Vulti's sheet for that site. One suggestion is registered per
site, since the system names a single login above the keyboard: a site's
only login with a code by its username; with several, the one whose
password Vulti's sheet last filled there (set at that fill, and kept by
later unlocks), else the site itself ("x.com"), never a guess. The sheet
lists all of the site's logins either way. One kept on one device fills. One whose code is split
(this device has only its piece) is offered too: picking it sends the
piece to the vault's other devices with the ask to send the code back
(above: Share there, and it is filled here). iPhone: "Asking your
other devices…", then "Send the code from your other device" with "On
your other device, press Share." / "The code is filled in here." /
"Waiting for the code…" and **Cancel**. Then the code is filled and the
sheet closes; or "No code" / "Declined on your other device."; or, after
two minutes, "No code came" / "No code came. Open Vulti on your other
device, press Show code there and type it in."; or, if no device took
the piece, "Your other devices didn't answer" / "Open Vulti on this
iPhone for a moment to ask again. Then press Show code on your other
device and type the code here." Those three end with **OK**. Mac: the
sheet described above. Android's fill on a code field, where the logins
found have only this phone's piece: a dialog "Send the code from your
other device" with "<site> · <username>", "On your other device, press
Share." / "The code is filled in here." / "Waiting for the code…"
and **Cancel**; then the code is filled; or "Declined on your other
device." or "No code came. Open Vulti on your other device, press Show
code there and type it in." with **OK**. Several such logins: first
"2FA code for <site>" and the usernames, to pick one.

## Vault name entry, and the Get limit

A vault name is typed like a password: dots, with an eye button to show
it. Where a slip would name a vault something nobody knows, it is typed
twice: Add vault, Rename vault, and "No vault on this device" (which does
not show the name, and asks for it again before Create vault).

Locked lookups (Get on the home screen, AutoFill, the browser, the share
sheet) are rate-limited per device: 5 that find nothing, then one more
every 10 minutes; 30 that find a login, then one more every 2 minutes. A
refused lookup says "Too many tries. Wait N minutes." and does not ask for
biometrics. An unlock does not reset it (`docs/SPEC.md` 6.7).

## Help sheets (?)

A (?) opens a sheet of two or three simple pictures, one line each, then
"Got it". Got it hides that (?) for good on this device; a swipe down (Mac, Windows
and Linux: Esc or a click outside) only closes the sheet and keeps it. Every sheet stays in the
Help menu on Windows and Linux. Pictures are drawn
in code in the app's gold, with the same words on every platform.

| Sheet | Where the (?) is |
|---|---|
| How Vulti works | Beside the line under the logo ("A private vault for passwords, files and 2FA codes"). Opens by itself the first time. Got it hides the line too. |
| Unlocking | Beside the hint under Unlock. |
| While locked | Beside Get. |
| Filling in browsers | Settings, AutoFill. Opens by itself after the first unlock on each device. |
| Vulti in Chrome, Edge, Brave, Arc and Firefox | Settings, AutoFill, beside the browser extension row (Mac). Its first panel: "In Settings, AutoFill, click your browser for its steps: nothing to download." |
| Bringing passwords in | + menu, "How to import" (where import exists: not Android). |
| Your vault | Beside the `name` / `shared` / `decoy` pill, while the name is chosen. |
| The decoy vault | The same (?), while `decoy` is chosen. |
| Sharing | The same (?), while `shared` or `with me` is chosen. |
| Replacing a device | Settings, beside Add device. |

## Wording

Screens never name a kind of device ("Mac", "iPhone", "phone"): the others
are "other device", this one "this device". Device names the user gave
(from the devices themselves) are still shown.

## Languages

An app shows its interface in the device's language (the extension: the
browser's), with no setting of its own; a language it does not have shows
English. Beside English: German, Spanish, French, Italian, Japanese, Korean,
Dutch, Polish, Brazilian Portuguese and Simplified Chinese. Every app has
them: the browser extension, Android with its watch, Windows, Linux, Mac,
iPhone and Apple Watch.

- The first language in the device's list that Vulti has is the one shown.
  Any Portuguese gives Brazilian Portuguese; Traditional Chinese is not
  there, so it gives English. Android's own per-app language setting
  (Settings, Apps, Vulti, Language) and Apple's (iPhone: Settings, Apps,
  Vulti, Language; Mac: System Settings, General, Language & Region) list
  them too.

- The words are in `i18n/`, one file per language keyed by the English text,
  so a sentence reads the same in every app. `python3 scripts/i18n.py` writes
  each platform's own files; `scripts/i18n.py check` (CI, and every extension
  build) fails when a text has no translation.
- The picture is the "key" and the QR the "code" in every language.
- What devices, the extension and the app send each other, and what the vault
  stores, stays the same in every language (`"error":"locked"`): text is
  translated where it is shown. So devices of one vault can each have their
  own language. Names and labels a person typed are never translated.
- **DELETE**, typed to delete a vault, is the same word in every language.
- An AI agent reads English, whatever the device's language.
- The long help, privacy and terms pages are in English.
- The translations are machine-made and not yet checked by native speakers.

## Scanning

**A Vulti code as shown** (setup, unlock, sharing, Wi-Fi, the emergency
key's QR screen): slightly rounded squares that touch (round dots with gaps
read badly on a laptop webcam) and rounded corner squares, dark on a white
card with a thin gold edge, and the Vulti shield in the middle. It uses
error correction Q, so the shield's gap still scans; a saved image of the
code stays plain.

Over the camera (iPhone and Android), Choose image is a gallery icon left
of Cancel (see "Opening with the emergency key"): a picture of an
emergency key or a saved Vulti QR. The one-time-code camera has the same
icon: the system photo picker (no library access), then the QR in the
picked picture. None in it: "No code in that image".

**From the phone's own Camera app.** A Vulti code (`VULTI1:`) is drawn
as the link `https://vulti.org/c#VULTI1:…` (the core's `qr_link`; an
emergency key and a Wi-Fi code are drawn as they are). On iPhone (a
universal link) and Android (an App Link) the Camera app opens Vulti
with it, and Vulti takes it as if its own camera had read it. The code is
the link's fragment, so a browser never sends it: without Vulti the link
opens vulti.org/c, which says the code is for Vulti and takes the code out
of the browser's history. Vulti's own scanners read either form.

**A passkey sign-in code** (a browser's "FIDO:/…" QR, to sign in with a
passkey from a phone) is answered only by the phone's system, over
Bluetooth, so Vulti's camera hands it straight there, once, as the
Camera app does: iPhone opens it as a link (iOS then offers the passkey,
Vulti's among them); Android sends it to the system (Google Play
services), and when nothing takes it opens the camera app to scan it
there, with a toast "That's a passkey sign-in code: scan it here, in the
camera app." iPhone, when iOS does not take it: over the camera, "That's
a passkey sign-in code. Scan it with the Camera app, then choose Vulti."
(an app cannot open the Camera app); a picked picture of one is handed
over the same way, else that as an alert. Mac: over the camera, "That's a
passkey sign-in code. Scan it with your iPhone's Camera app, then choose
Vulti." Windows and Linux: a cross, "That's a passkey sign-in code",
"Scan it with your phone's Camera app, then choose Vulti."

A vault's code (setup, unlock, Add device) scanned while a vault is open:
Apple ignores it and shows the list again; Android, Windows and Linux
answer an Add device code with a cross, "Already set up".

**The camera opens by itself** when another of the vault's devices shows a
code for it: Unlock, Rename vault, Add device (the other device's code) and
Export emergency key (APP-PROTOCOL.md "Opening the camera on the other
devices"). Only on a device with Vulti open and at rest: the locked home
screen with nothing open or typed, or the vault list with nothing open,
which locks first as Lock does; it is the usual camera, and the
scan is approved as usual. When the code goes away there (done or
cancelled), a camera opened this way with nothing scanned closes.

## Unlock

1. Host: Unlock, the vault name, biometrics / passcode, then the QR.
2. Guest scans: biometrics / passcode ("Unlock <vault>?"), then "Finding
   <device>" and "Unlocking with <name>". No second question.
3. Both devices open the vault list and show "Linked to <name>".
   Each has its own full session. Losing the link leaves the vault
   open on each device until that device locks.
4. Denied or failed: a cross with one line saying why, and "Done". An
   unrecognized valid name on both devices selects their decoy vault.
   Two devices whose key shares are a key change apart, with neither
   still holding the one from before: "<the other device> and this device
   are out of step: one missed the last key change. Unlock with another of
   your devices, then bring the one left out back with Add device", on
   both.

## Screen stays on (phones)

From start to finish of anything where the user may be at another device,
the iPhone and Android phone do not dim or lock by themselves (iOS: the
idle timer is off; Android: keep screen on). Never on the locked home, the
list, Settings, a detail or any other screen: there they sleep as the
phone is set. Kept on:

- Unlock and setup, from the vault name (or Add vault's form) through the
  unlock or setup code, the camera, "Unlock with <name>?" and every
  working step, to the result.
- Add device and Add a second device: the code and the steps after it.
- Sharing: the share code, "Share with <name>?", and a share being taken
  in on the other phone.
- The emergency key: Make an emergency key (setup and Export), its code
  and picture, "Picture key made on <device>", Check your emergency key
  (camera and passphrase).
- Another device waiting on this one: a two-device code ask, a member's
  ask for a code.
- A sync moving data, on any screen of an unlocked vault: records or files
  going over a link either way, such as a new device's first download
  ("Getting your vault from <name>") and the phone serving it. It counts
  as moving until 5 s pass with no delta, file piece or file request, a
  first download is still counting, or a file is part way. A link that
  only pings does not count. Auto-lock waits too: the idle time counts
  from when the sync went quiet. This matters because a phone locks when
  it goes to the background (the screen going off too), and locking ends
  the link, so a sync cut off there finishes only at the next link.

## Browser extension (Mac)

Vulti.app carries the browser extension (`extension/`): wrapped for Safari
as an extension in the app, and as a folder the app writes at each launch
for the other browsers, `~/Library/Application Support/Vulti/Vulti
Extension` (Firefox: `Vulti Extension (Firefox)`, its own manifest). The
folder is written again when the app's copy changed.

Settings, AutoFill has two rows:
- **Safari extension**: "Get, Search and Save from Safari's toolbar.
  Nothing to download." (once on: "On. Click Vulti in Safari's toolbar on a
  login page.") with **Add** (**Settings** once on).
- **Chrome, Edge, Brave, Arc and Firefox**: "Add the Vulti extension from
  this Mac, nothing to download. Each fill asks for Touch ID." with one
  word per browser installed on the Mac (Chrome, Brave, Edge, Arc, Vivaldi,
  Chromium, Firefox) and the (?).

Each opens a sheet, **Add Vulti to <browser>**, with numbered steps:
- Safari: 1. Open Safari's settings, Extensions (**Open Safari Settings**);
  2. Tick Vulti; 3. Allow it on every website; 4. optionally place it with
  Customize Toolbar.
- Chrome and the others: 1. Open the extensions page (**Open Extensions**);
  2. Turn on Developer mode; 3. Drag the Vulti Extension folder onto the
  page, or Load unpacked (**Show Folder** selects it in Finder); 4. Pin
  Vulti.
- Firefox: 1. Open This Firefox (**Open in Firefox**); 2. Load Temporary
  Add-on, choosing manifest.json in the Firefox folder (**Show File**); 3.
  Firefox removes it when it quits: load it again after a restart.

Under the steps, **Using it**: on a login page click Vulti or press ⌘⇧L,
then Touch ID; Search finds any login; a new sign-in offers Save. When the
app's copy changed since the sheet last showed, it first says to click the
extension's reload arrow (or restart the browser). **Done** closes it.

## Open in app (browser to Vulti)

The browser hands Vulti a site, and for saves a username and password.
Both always use the main vault; without one, Fill finds nothing and Save
answers "No vault".

- **Search** (the browser extension's popup, above Get and Add): an empty
  field, "Search any site or app". Enter (or the **Get** word that shows
  once something is typed) asks Vulti for it: the locked home's Get for
  what was typed (biometrics; "github" finds every github site). One login
  opens its page in the popup (Site, **Username** with **Copy**,
  **Password** hidden with **Show** and **Copy**); several are listed by
  username with the site under each, and one picked opens. Nothing found:
  "None found for github". What it finds is never filled into the page:
  it may be another site's. The login's page has **Edit** at the top
  right (not on a shared login): the popup's Edit form with that login's
  own site, saved under it; its Generate only shows the password, and
  nothing is filled into the page. Its **Save 2FA code** reads this page's
  QR and saves the code on that login. The field works on any page, https or not.
- **Fill** = the Get flow for that site: biometrics, then the login is
  returned to the browser. No login: nothing is filled, and the user sees
  "None found". A login whose one-time code is kept on one device, or any
  code while the vault is unlocked on this device, also sends its current
  code (never the secret); locked, a code that needs two devices is not
  filled (SPEC.md 6.23). The browser extension's **Get** fills what the page
  has (username, password, and the code in a one-time-code field), sends
  the form as Enter would (below), and then always opens the login's page in the popup (back arrow, its username as
  the title): what was filled ("Filled username and password", or "Nothing
  to fill on this page"), the **Username** with **Copy**, the **Password**
  hidden with **Show** and **Copy**, and the 2FA code ("287 082") with the
  seconds it has left and **Copy**; once it runs out the next code takes
  its place (it came with the first, so nothing is asked), and after that
  one a new code from the app (which checks the user again, as for a
  Get); only if none comes is it struck out ("Expired.").
  A sign-in in steps (a username page, then a password page, then a code
  page) needs the one Get: for half a minute the extension fills each
  later step as the page shows it, on the same site, once each. While
  the popup holds the login it just got, the button under it is
  **Fill**: what the page shows now is filled from it, with no new
  check; a popup opened again later has Get there instead.
  The popup's **Add** and its offer to save a login typed into a page
  save at their one **Save**: the app asks its user check ("Save
  github.com") and saves, with no form of its own and without coming
  to the front, as for the popup's Edit.
  **Save 2FA code**, saved while Vulti is unlocked, shows the new code
  on the login's page in the popup at once (with its seconds, as after
  a Get) and puts it in the page's code box when the setup asks for
  one, without sending it.
  The popup's Edit fills what it changed into the page at Save: a new
  password into a change-password or sign-up form, and a new username
  into the box that holds the old one (or an empty username box). The popup's Get names what it gets: **Get: github.com**
  on the first page; on a login's page **Get: github.com:samrivera**, which
  gets that login only (a new approval, a fresh code, filled again).
  **Edit** at the top right of a login's page opens a form (Site, Username,
  Password with **Generate** and Show) and **Save**: the app asks its user check ("Save
  github.com") and saves, with no form of its own; the login's notes and
  code stay. Unlocked, the login changes ("Saved."). Locked, it is a locked
  Edit ("Saved. Approve it at next unlock."), and Get here has the change
  at once. **Generate** (also on the popup's Add) asks the app for a new
  password, the forms' Generate with its kept options, shows it, and fills
  it into the page's new-password fields at once ("Filled on this page.
  Save to keep it."), and Add's username into a sign-up form's empty
  username box (one marked or named as the username; an email address
  also into the email box; never a name, address or phone box); a page submitted before Save still raises the offer
  to save. Once Generate is used its options show under the
  password: the number of words (− and +, 2 to 5), **Numbers**, **Special
  character** (the forms' kept options, changed for them too) and
  **Longest**, a number of characters (8 to 64, empty for any) for a site
  that limits the length. Each change makes a new password and fills it
  again. With a longest length the password is made in the same style
  when one fits, else with fewer words, else as that many random
  characters; it stays set while the popup is open and is not kept. Once
  Vulti has saved a new password, the extension also fills it into the
  page's new-password fields (new and confirm) and the old one into a
  current-password field, and adds "New password filled on this page.";
  it never presses the page's button there. A login got through the extension counts as used for Recent.
  **Sent once filled**: after Get's fill, and after a code that came from
  another device is filled, the extension sends the sign-in itself, so
  nothing is pressed on the page: the form's submit button, else the one
  button beside the boxes (or the one named like Sign in, Next, Continue,
  Verify), else the form's own submit, else Enter in the last box filled.
  Each step of a sign-in in turn (username, Next; password, Sign in; code,
  Verify). Not when something is left for the user: an empty box in the
  form (a CAPTCHA, a code Vulti does not have), a CAPTCHA widget not
  solved yet (reCAPTCHA, hCaptcha, Turnstile and the like, seen by their
  marks on the page; one that solves itself within a few seconds is
  waited for, one that shows only a badge does not count), a button that
  stays disabled, or no control it can tell. Never a form for a new password
  (sign-up, change, reset: two password boxes, or one marked new), never a
  card, never an agent's fill.
  **Site** in the Edit form can be changed: Save then moves the login to
  that site (unlocked only; locked: "Unlock Vulti to change a login's
  site."; an app too old for it: "Saved, but the site is still github.
  Update the Vulti app to change a site.").
  Several logins: those in Recent first under "Recent", then "All", once
  the app marks them.
  The code shows only for a login whose code is kept on one device, or
  while the vault is unlocked on this device (SPEC.md 6.23); shared logins never have one. A code that needs two devices shows
  as "XXX XXX" with no Copy, and under it "Code ready on your other
  device": the Get sent the app's piece on, and the 2FA ask is waiting
  there. When the other device sends the code, the popup shows it
  (open at the time or opened after, for as long as the code lasts,
  also when the filled code has signed in and the site moved on); a
  code that came this way is struck out when it runs out, with no new
  Get. When Vulti unlocks on this device while the popup shows that
  line (open at the time, or opened after), the popup gets the code
  from this device instead (the app's user check, as for a Get), shows
  it and fills the page's code box.
  Where the form is: the page itself; else a frame of the same host;
  else, on `apple.com` only, a frame the page shows from another of its
  hosts (Apple's sign-in, `idmsa.apple.com` inside
  `appstoreconnect.apple.com`). Never any other host's frame, one of the
  same site included: the login's page then says "Nothing to fill on this
  page", and the shortcut opens the popup to say it. Several logins: first a page listing them ("2 logins",
  back arrow); picking one fills it and opens its page. Back returns to the
  list to pick another, for a minute with no new approval.
- **Save** = the Add flow prefilled with site, username and password. If
  the device is unlocked it is saved as a normal (authenticated) entry;
  if locked, as a locked save. Where the full address of the page is given
  (the browser extension's captured login on the Mac, iOS AutoFill Save for
  a URL), the form's Site is prefilled with it.

- **The login's 2FA** (the popup's page for the login it got, which it
  also opens on while the tab stays on that site; not on the first page).
  The login has a code and none is showing (not got yet, or **Expired.**):
  **Get 2FA code**, under **Edit**, a Get of that login (a fresh check, a
  fresh code); not until a Get says it has one. A member's shared login
  whose code the owner keeps: **Ask owner for code** (SPEC.md 6.30), then
  "Asking the owner's devices…" until the code comes, which the popup
  fills into the page's code field and shows with its seconds left and
  Copy; or "Declined." / "No answer." with Ask again. **Save 2FA code** is
  on the login's **Edit** page, under Save, onto that login.
- **Save 2FA code** = a site's "set up an authenticator app" page, saved
  onto the login without a phone, like an Edit. The extension takes a
  picture of the visible tab. The app can receive likely QR crops or a
  reduced image of the visible tab for local scanning. Then the app asks its user check ("Save
  x.com") and puts the code on the login. Passkeys and retired logins
  never get one. Asked for no login (an older popup) with several on the
  site: "Which login is this 2FA code for?", a row per username. Unlocked: Vulti comes forward on the
  login's page with its code, and the vault's other devices on hand show
  "x.com · samrivera · 2FA" with **Show code** at once; the popup says
  "2FA code saved to samrivera. It's open in Vulti and ready on your other
  device." Locked: a locked Edit ("2FA code saved to samrivera. Approve it at
  next unlock."); the code shows after that unlock. No login on the site:
  "No login for x.com in Vulti. Add it first, then save its 2FA code." No
  QR found: the popup opens **Save 2FA code** (back arrow) with "No QR
  code on this page that Vulti can read. Paste the setup key the site
  shows under "Can't scan the QR code?"", a **Setup key** field and
  **Save**; a key that isn't one says "That isn't a setup key." The
  secret never comes back to the browser. Most sites then ask for a code
  to finish: use the one Vulti shows.

## SSH agent

`ssh` and `git` sign through Vulti with the vault's SSH keys
(docs/SPEC.md 6.31). Built on the Mac (the agent) and the iPhone and Mac
(answering an ask).

- **Settings, SSH agent** (Mac): a switch, off by default, "ssh and git
  sign with your SSH keys through Vulti. Vulti stays in the menu bar and
  opens at login." On, it shows the two lines to add to `~/.ssh/config`
  (`Host *` and `IdentityAgent "<socket>"`) with **Copy**; Vulti does not
  edit that file. Vulti then has a menu-bar item (a key): "SSH agent is
  on", **Open Vulti**, **Quit Vulti**. Closing the window still locks the
  vault; the agent goes on answering.
- **A key in this Mac**: each signature shows the system's Touch ID
  prompt, "Vulti is trying to sign in as git with the SSH key “name”, for
  ssh (git)." (or "sign a git commit", "sign a file"). Cancel fails the
  command.
- **A key two devices sign with**: the same prompt on the Mac, then the
  ask goes to the vault's other devices. Each shows a sheet over whatever
  is on screen, locked or not: the use ("Sign in as git", "Sign a git
  commit"), "SSH key “name”", "Asked by ssh (git) on <device>", the
  server's key fingerprint when ssh sent it, and **Sign once**, **Allow
  for 15 minutes**, **Decline**. The first two take one user check there.
  Closing the sheet declines. The command waits 60 seconds; with no
  answer it fails, as it does on Decline. A phone must have Vulti in
  front to be asked.
- **Allow for 15 minutes** shows a banner at the bottom of every screen
  on the device that allowed it: "<device> may sign with “name” until
  <time>." and **End**. Until then that device's asks for that key are
  answered with no tap; the phone's screen stays on. It ends at the time,
  on End, and when the app locks or leaves the screen.

## Agent access (Mac, Windows, Linux)

An AI agent with a browser changes passwords for logins the user picks
(docs/SPEC.md 6.22). The agent connects through the `vulti-mcp` helper
(Mac) or `vulti-relay mcp` (Windows, Linux); the user sees two things in
the app, the same on each.

- **The access sheet**, when the agent asks and the vault is unlocked. Vulti
  comes to the front. Title: "Let an agent work on your logins?"; the
  agent's reason in quotes; one short caption ("It can sign in, change passwords, and edit labels, notes and 2FA on the logins you tick. It never gets a password, but it can see one filled on a page."). A **Filter** field and
  **At risk**, **All**, **None**; then every login with a site and a
  password, each with a checkbox, its site, username and what is wrong
  ("weak", "reused", "400 days old"). Weak, reused and old logins start
  ticked. **For**: 1 hour, 1 day, 1 week, starting on the one picked last
  time (1 hour the first time); "3 of 120"
  picked. **Allow** (off with nothing picked) and **Cancel**.
  Locked: the agent is told to ask the user to unlock; no sheet.
- **The banner** over the list while access lasts: "An agent may change
  4 passwords until 14:30." with **End**. Lock ends it too.

Each new password shows in the list's pending saves from the moment the
agent starts on that login, and leaves them when the agent confirms or
drops it. One the agent left open is settled there like any pending save
(Update keeps it, Reject drops it). The extension fills the site's sign-in
and change-password forms with no popup and no approval: the user approved
in the sheet.

## Share sheet (iPhone and Android)

Sharing a web address to Vulti (Safari's share button, a browser's Share)
shows the page's site and two choices. Not on the Mac.

- **Site** (iPhone): the page's site, in a field: tap it to change it
  ("Tap the site to change it."). Get and New login are for the site as
  it stands; a changed one may be a bare name ("northbank") and is searched
  as AutoFill's typed Get is. A login Get found shows its site with a
  pencil: tapping it goes back to the Get field with the keyboard up
  ("Not the right site? Tap it to change it, then Get again."); nothing
  is looked up until **Get**.

- **Get**: the user check, then the login saved for that site, with
  **Copy** for the username, the password and the current one-time code.
  Nothing is filled. A copy leaves the clipboard after a minute and stays
  on the device. No login: "None found" (the iPhone lists logins saved for
  similar sites, as AutoFill does, with the same warning). Too many tries:
  the Get limit's line.
- **New login**: the Add form with Site filled in with the shared
  address; the user types or generates the password. iPhone: saved
  from the share sheet as a locked save, then shown once with Copy
  ("Saved. Joins the vault at next unlock."). Android: the app opens on
  its Add form, as for a browser's Save.
- Without a vault on the phone: "No vault on this device". Shared text with
  no web address: "Vulti works with a web page's address."

### Filling in apps (Android)

An app's sign-in form offers **Vulti: Get <app name>**. (SPEC.md "Android
autofill in apps".)

- **First time:** the user check, then "Choose a login for <app name>", with
  the search for the app's name already done; pick one, or type another site.
  "Asking <site> if this is its app…" shows while the site is asked. If it
  says yes, the login is filled with no question. If not, one question with
  **Fill anyway** and **Cancel**, and the package name under it:
  - not listed, "Fill in <app name>?": "<site> doesn't say this is its app.
    Many real apps are missing from their site's list. Fill only if you trust
    where you got the app."
  - signed by someone else, "This may be a fake app": "<site> has an app with
    this name, but this copy was signed by someone else. It could be made to
    steal your password."
  - no answer, "Fill in <app name>?": "<site> couldn't be reached to check
    that this is its app. Fill only if you trust where you got the app."
- **After that:** as in a browser, with **Another login…** as the last row.
- **Saving:** Add opens with the app's site, or a guess at it, to check.

### Files from other apps

Vulti takes a file of any type from outside the app and keeps it in the
vault: the share sheet and Open with on Android, the share sheet and Files
on the iPhone, Open With and a drop on the Dock icon on the Mac, and a drop
on the window on the Mac, Windows and Linux. Vulti is never the default app
for a type. On the Mac it is listed under Open With for common files
(images, video and audio, text, PDFs, archives, documents, spreadsheets,
presentations, fonts, disk images, contacts, events), and every other file
through Open With > Other…, because macOS leaves an app that claims only
"any file" out of the list. Each file is read into memory; a copy the system made inside
Vulti's own folders (the iPhone's Inbox) is deleted at once.

- **A folder** brings the files in it and in its subfolders (hidden files,
  and packages such as an .app, left out), each in a vault folder of the
  same path under the folder's name: Taxes/2025/return.pdf goes to the
  folder Taxes/2025. At most 200 files from one drop; past that, "<n> more
  left out: 200 at most at a time". Each file is read when it is saved, so
  a big folder is never all in memory.
- Unlocked: one file on its own opens the file form, as "+", File does;
  several, or a folder, are each saved as their own file, a folder's under
  the folder the explorer shows. "12 files added."
- Locked, on a device with a vault of its own (Mac, iPhone, Windows,
  Linux; Android's share sheet and Open with, below): while files hover over the locked home the window shows a drop
  target, "Drop to save in your vault" / "Joins the vault at next unlock".
  One file on its own opens the file form (Label, prefilled from the file
  name, and Notes, with "Joins the vault at next unlock" under them); Save
  asks the user check ("Add Tax return.pdf"), Cancel saves nothing. Several
  files, or a folder, are saved straight away under one user check for all
  of it ("Add 12 files"). Either way each file is encrypted at once into this device's files
  and queued as a locked save: an unsynced change (the Inbox tray
  counts it), "File added" in its list. It joins the vault at the next
  unlock or automatic sync, and reaches the other devices like any file.
  "Saved. Joins the vault at next unlock." (or "12 files saved. They join
  the vault at next unlock."). Cancelled: nothing is saved.
- Android's share sheet and Open with, locked, with a vault of its own:
  no drop target and no form; the files (at most 20) are saved straight
  away under one user check ("Add 3 files"), each a locked save as above.
  Cancelled: nothing is saved and nothing waits.
- Locked, with no vault of its own (shared logins only): the files wait,
  in memory only, and the home screen says "Unlock to add the file." (or
  "the files."). The next unlock goes on as above.
- Over 16 MB: "Too large. 16 MB at most", as for a picked file.
