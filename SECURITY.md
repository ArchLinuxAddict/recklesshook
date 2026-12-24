# Security policy

## Supported versions

| Version | Supported |
| ------- | --------- |
| 1.0.x   | Yes       |
| < 1.0   | No        |

## Reporting a vulnerability

Please do not report security issues in public issues or pull requests.

Use GitHub's private vulnerability reporting for this repository (Security tab, then "Report a vulnerability"). If that is unavailable, contact the maintainer through the GitHub profile of the repository owner.

Include:

- A description of the issue and its impact.
- Steps to reproduce, including the module version, the target app version, and the Android/framework version.
- Any proof-of-concept, with secrets removed.

You can expect an acknowledgment within 7 days. Fixes are released as patch versions, and credit is given in the changelog unless you prefer otherwise.

## Scope

In scope: the module code in this repository, its build configuration, and the bundled binary's integration (process spawning, input handling, preferences).

Out of scope: vulnerabilities in the Reckless engine itself (report upstream), in Chess.com or Checkmate, or in LSPosed, Vector, or YukiHookAPI.
