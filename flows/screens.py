"""Canonical screenshot names shared by every platform.

Each platform still writes its own native names (desktop `02-home-light`,
Android DemoActivity `home`, Apple shots `locked`). This table maps those
onto one set so `parity.py` can line the pictures up 1:1, light and dark.
"""

# Canonical stem -> native stems that mean the same screen.
CANONICAL = {
    "locked-home": ("locked-home", "02-home", "home", "locked"),
    "vault-list": ("vault-list", "27-list", "list"),
    "login-detail": ("login-detail", "35-detail-login", "detail"),
    "settings": ("settings", "45-settings"),
}

CANONICAL_NAMES = tuple(CANONICAL)
MODES = ("light", "dark")

# Reverse: native stem -> canonical stem.
ALIAS = {}
for canon, natives in CANONICAL.items():
    for n in natives:
        ALIAS[n] = canon


def split_mode(stem):
    """('locked-home', 'light') from locked-home-light, 02-home-dark, list-light-win0."""
    s = stem
    if s.endswith("-win0"):
        s = s[:-5]
    for mode in MODES:
        suffix = "-" + mode
        if s.endswith(suffix):
            return s[: -len(suffix)], mode
    return s, None


def canonical_of(stem):
    """(canonical name, mode) or (None, mode) if the stem is not in the shared set."""
    name, mode = split_mode(stem)
    return ALIAS.get(name), mode


def filename(canon, mode):
    return f"{canon}-{mode}.png"
