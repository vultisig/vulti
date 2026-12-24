"""Ten users, the platforms each one has, and the path each one usually takes.

`platforms`: the surfaces this person uses; the explorer offers them only
the actions those surfaces have. `devices`: how many app devices they own
(it bounds which setups they can make). `journey`: their usual run through
the graph, happy and bad steps in the order they happen; check_journeys()
proves every step is possible at that point. `explore_depth`: how far the
tree of every other thing they could do is grown from their start.
"""

PERSONAS = [
    {
        "id": "P01", "name": "Maya", "segment": "brand new",
        "summary": "First password manager. One iPhone, no other device. Nervous about losing access.",
        "platforms": ["iphone", "safari-ext-iphone"], "devices": 1,
        "journey": [
            "install", "create_bad_name", "create_one_device",
            "unlock_wrong_passphrase", "unlock_qr", "add_login", "copy_password", "export_backup",
            "lock", "locked_get", "unlock_cancel_auth", "unlock_picture_key", "auto_lock",
            "lose_only_device", "restore_one_device_without_device",
        ],
    },
    {
        "id": "P02", "name": "Tom", "segment": "brand new",
        "summary": "Moving from browser-saved passwords. A Windows laptop and an Android phone, Chrome on both.",
        "platforms": ["windows", "android", "chrome-ext", "android-browser"], "devices": 2,
        "journey": [
            "install_no_biometrics", "install", "create_peer_drops", "create_two_device",
            "unlock_peer_offline", "unlock_pair", "import_bad_file", "import_passwords",
            "lock", "ext_install", "ext_http_page", "ext_fill_one", "ext_save_new",
        ],
    },
    {
        "id": "P03", "name": "Priya", "segment": "regular",
        "summary": "Uses Vulti daily on a Mac and an iPhone; Safari on the Mac; 2FA codes for work.",
        "platforms": ["mac", "iphone", "safari-ext-mac"], "devices": 2,
        "journey": [
            "install", "create_two_device", "unlock_pair", "add_login", "add_otp", "add_bad_otp",
            "lock", "ext_install", "ext_fill_choose", "ext_choice_slow", "ext_fill_one",
            "ext_save_new", "unlock_merges_pending", "edit_login", "lock",
        ],
    },
    {
        "id": "P04", "name": "Diego", "segment": "regular",
        "summary": "Android phone and a Linux desktop. Saves logins on the phone while locked; pays online with cards.",
        "platforms": ["android", "linux", "chrome-ext", "android-browser"], "devices": 2,
        "journey": [
            "install", "create_two_device", "locked_add", "locked_drop_file", "unlock_merges_pending",
            "add_card_scan", "lock", "locked_sync_other_device", "ext_install", "ext_fill_card_locked",
            "unlock_pair", "ext_fill_card", "add_wifi", "lock",
        ],
    },
    {
        "id": "P05", "name": "Sam", "segment": "power",
        "summary": "Developer. Mac, iPhone and a Windows box. SSH via Vulti, lets an AI agent rotate passwords, two vaults.",
        "platforms": ["mac", "iphone", "windows", "chrome-ext"], "devices": 3,
        "journey": [
            "install", "create_three_device", "unlock_pair", "import_passwords", "add_second_vault",
            "switch_main_vault", "ext_install", "agent_allow", "agent_rotate", "agent_rotation_refused",
            "agent_list_large_vault", "agent_need_logins_concurrent", "agent_need_logins_other_device",
            "ssh_sign", "ssh_sign_denied", "health_review", "lock", "ssh_sign",
        ],
    },
    {
        "id": "P06", "name": "Lena", "segment": "power",
        "summary": "Privacy-minded admin. Linux, Mac, Android. Files, notes, SSH keys, imports codes, keeps backups.",
        "platforms": ["linux", "mac", "android", "chrome-ext"], "devices": 3,
        "journey": [
            "install", "create_two_device", "unlock_pair", "add_device", "import_codes", "add_note",
            "add_file", "add_file_too_big", "add_id_scan", "export_backup", "restore_bad_backup",
            "rename_vault", "rename_peer_offline", "search_list", "lock",
        ],
    },
    {
        "id": "P07", "name": "Ruth", "segment": "recovering",
        "summary": "Two-device vault (Mac + iPhone). Her iPhone is stolen; she recovers with the emergency key.",
        "platforms": ["mac", "iphone"], "devices": 2,
        "journey": [
            "install", "create_two_device", "unlock_pair", "add_login", "lock", "lose_device",
            "unlock_peer_offline", "unlock_wrong_emergency", "unlock_emergency", "replace_lost_device",
            "key_change_interrupted", "lock", "unlock_pair",
        ],
    },
    {
        "id": "P08", "name": "The Okafors", "segment": "family",
        "summary": "A parent shares streaming and bank logins with a teenager's vault; the teen asks for 2FA codes.",
        "platforms": ["android", "iphone", "windows", "chrome-ext"], "devices": 2,
        "journey": [
            "install", "create_two_device", "unlock_pair", "add_login", "share_wrong_code",
            "share_with_member", "member_asks_code", "lock", "ext_install", "ext_fill_one",
            "unlock_pair", "share_revoke", "lock",
        ],
    },
    {
        "id": "P09", "name": "Nadia", "segment": "at risk",
        "summary": "Journalist crossing borders. iPhone + Android. Keeps a decoy vault for coerced unlocks.",
        "platforms": ["iphone", "android"], "devices": 2,
        "journey": [
            "install", "create_two_device", "unlock_pair", "add_login", "retire_login",
            "decoy_from_retired", "lock", "unlock_typo_name", "unlock_decoy", "decoy_browse",
            "lock", "unlock_peer_denies", "unlock_pair", "auto_lock",
        ],
    },
    {
        "id": "P10", "name": "Jun", "segment": "error-prone",
        "summary": "Clicks first, reads later. Mac + Chrome. Finds every rough edge: wrong pages, slow picks, the app not running.",
        "platforms": ["mac", "chrome-ext"], "devices": 1,
        "journey": [
            "install", "create_cancel_auth", "create_one_device", "unlock_wrong_picture",
            "unlock_picture_key", "add_login", "lock", "ext_install", "ext_app_missing",
            "ext_hostile_page", "ext_tab_moved", "ext_fill_none", "ext_save_dismiss", "ext_search",
            "ext_generate", "unlock_picture_key", "ext_change_password", "lose_device",
        ],
    },
]

PERSONA_BY_ID = {p["id"]: p for p in PERSONAS}
for _p in PERSONAS:
    _p.setdefault("explore_depth", 4)
