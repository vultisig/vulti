# Remaining end-to-end gaps

As of 2026-12-24, highest risk first. The live count is
`python3 flows/vflows.py status`; this page says what each gap needs. A
pair is an action on one platform. Delete a line once its pair is covered.

## 1. Needs a new check: agents, sharing and vaults

| Action | Platforms | What is missing |
|---|---|---|
| `agent_need_logins_other_device` | all five apps | Approval on a second owner device while the sharing one is offline. `RemoteAgentTest` checks that the tickets reach the member, not the approval. The live check (`VULTI_AGENT_LIVE=1`) needs a paired agent and two devices. |
| `agent_list_large_vault` | Mac, Windows, Linux | A list of 1,000 or more logins. `RemoteAgentTest` checks paging with 60. |
| `share_wrong_code` | Android | A wrong share code is refused and nothing is shared. |
| `add_second_vault` | Android, Windows, Linux | Two vaults, one of them main. |

## 2. Has a check, needs a Mac

No new code: `python3 flows/vflows.py daily --platform mac --platform iphone --runs 30 --pairs 200`
on a Mac with `VultiHarness` built (`--allow-net` for `join_unreachable`).

- `key_change_interrupted`, `replace_lost_device`: the riskiest of these.
- `locked_get`, `locked_get_none`, `locked_sync_other_device`,
  `locked_drop_file` (iPhone), `edit_login`.
- `add_otp`, `add_bad_otp`, `import_codes`, `add_file`, `add_file_too_big`.
- `join_unreachable`.
- `agent_need_logins_concurrent`: the live check, with `VULTI_AGENT_LIVE=1`.
  `RemoteAgentTest` passes on macOS in CI but is not mapped to the Mac app.

## 3. Needs a real device or a person

| Where | Actions | Why not here |
|---|---|---|
| Windows 11 with Windows Hello | `unlock_cancel_auth`, `create_cancel_auth`, `install` | Server VMs have no Hello, and `VULTI_DEV=1` answers yes. |
| Linux desktop with logind and polkit | `unlock_cancel_auth`, `create_cancel_auth`, `install_no_biometrics` | No polkit dialog in a VM or container. |
| Android phone, or an emulator with `/dev/kvm` | `unlock_cancel_auth`, `create_cancel_auth`, `install_no_biometrics`, `auto_lock`, `install`, `add_id_scan`, `add_wifi` | No `/dev/kvm` in the cloud containers. |
| Chrome on Android, same device | `ext_fill_one`, `ext_fill_2fa` (automated: `android-sites.mjs`), `ext_install`, `ext_fill_choose`, `ext_fill_none`, `ext_save_new`, `ext_save_dismiss`, `ext_fill_card` | Same. |
| Safari on a Mac, signed build | `ext_code_from_device`, `ext_code_declined`, `ext_reset_password`, `ext_add_code` | Safari does not list an unsigned extension; it needs an Apple team. |
| iPhone or Simulator | `install`, `install_no_biometrics`, `copy_password` | Needs a Mac. |
| Mac | `restore_retired`, `install_no_biometrics` (a Mac with no login password) | Needs a Mac. |

`safari-ext-iphone` (19 pairs) is not built and is not counted above.

## Limits of the count

Windows and Linux share the Kotlin engine with Android, so an engine check
run on Linux counts for all three. It says nothing about their screens.
Only 6 of 28 pairs with a device-level check have been walked on a device.

## Still open from the daily passes (issues 6 and 14)

- Locked home and login detail differ between Apple and desktop in layout,
  subtitle, footer and card tint. The search placeholder now matches
  docs/APP-UI.md ("Site, App or File").
- `vflows.py parity` compares screenshots only when given folders; nothing
  runs it daily.
- The Safari signing path and a real Android emulator run, as above.
