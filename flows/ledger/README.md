# Per-platform ledgers

Daily E2E runs on macOS, Ubuntu and Windows write here, not to the shared
`flows/ledger.json`, so parallel daily PRs do not collide.

| File | Written by |
|---|---|
| `macos.json` | a daily run on macOS (`sys.platform == darwin`) |
| `ubuntu.json` | a daily run on Linux |
| `windows.json` | a daily run on Windows |

`python3 flows/vflows.py status`, `daily`, `record` and `coverage` merge
every `*.json` in this folder with any leftover `flows/ledger.json`. Later
`last` wins per check or manual pair; histories are unioned. Existing
coverage in `flows/ledger.json` stays in the merge and is not deleted.

`--ledger PATH` still reads and writes one file, for a replay or a test.
`python3 flows/vflows.py merge-ledger` writes the union to
`flows/out/ledger-merged.json`.
