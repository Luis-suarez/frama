# Security Policy

## Supported Versions

| Version | Supported |
| :--- | :--- |
| `0.1.x` | Yes |

## Reporting a Vulnerability

Frama handles media server credentials (at-rest SQLite `XChaCha20-Poly1305` encryption), LAN pairing HTTP sessions, local loopback media relaying (`frama-proxy`), per-account HTTP proxies, and in-app SHA-256 OTA updates.

If you discover a security vulnerability, **please do not open a public GitHub Issue**.

Instead, please report it privately via **GitHub Private Vulnerability Reporting**:

1. Open the repository **Security** tab → **Advisories** → **Report a vulnerability**.
2. Include the affected version/commit, reproduction steps, impact assessment, and any suggested mitigation.

We will acknowledge receipt within **72 hours** and work with you on a coordinated fix and disclosure timeline.

## Public Issue Hygiene

When filing regular bug reports or sharing `logcat` / crash snippets:

- **Never** post Emby / Jellyfin / Plex / fnOS access tokens, passwords, `api_key=` query strings, `X-Emby-Token`, `X-Plex-Token`, `authx` headers, or private server credentials.
- Although Frama redacts sensitive headers and URL parameters in logs and errors, always double-check screenshots and terminal output before uploading.
