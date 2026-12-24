# Security policy

Vulti is a password manager, so we treat every report about its
cryptography, protocol, storage or apps as important.

## Reporting a vulnerability

Please report it privately: open this repository's **Security** tab on
GitHub and choose **Report a vulnerability**. Do not open a public issue
or pull request for a suspected vulnerability.

A useful report says:

- which part is affected (the Rust core, an app and its platform, the
  browser extension, the relay) and the version or commit;
- what an attacker needs (a stolen device, a network position, a
  malicious share, another account on the same computer) and what they
  gain;
- steps or a proof of concept, if you have one.

We will confirm that we received the report, keep you informed while we
work on it, and credit you in the fix unless you ask us not to. Please
give us a reasonable time to ship a fix before you publish.

## Scope

In scope: anything in this repository. The design it is measured against
is in `docs/SPEC.md` (threat model and cryptography) and
`docs/APP-PROTOCOL.md` (what the devices send each other). A way to do
something those documents say is impossible is a vulnerability.

Out of scope: attacks that need an already unlocked device in the
attacker's hands, or malware running as the user on an unlocked device.

## Supported versions

Only the latest release receives security fixes.
