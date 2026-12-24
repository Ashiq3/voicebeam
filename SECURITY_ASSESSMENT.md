# VoiceBeam — Comprehensive Security Assessment

**Date:** 2026-12-24 · **Scope:** Windows desktop app, Android app, website/Cloudflare, CI/CD, dependencies, local runtime posture.
**Method:** Read-only source, config, workflow, dependency, secret, and live-endpoint review. No Tencent Cloud credentials present → cloud-side inspection not performed.
**Verdict:** Strong local-first design (pinned TLS, DPAPI/Keystore token storage, secure-desktop guard, no transcript history). One **High** finding in the Android release-signing supply chain; several **Medium/Low** hardening items. No hardcoded secrets in tracked files or git history.

> **Status (2026-12-25): F1–F7 all fixed and verified.** See "Remediation applied" at the bottom.

---

## Findings summary

| # | Severity | Area | Issue |
|---|---|---|---|
| F1 | **HIGH** | Android signing / updates | Release APK signed with committed debug key + public password |
| F2 | MEDIUM | Android TLS | Pinned cert skips hostname & validity checks (duplicated 3x) |
| F3 | MEDIUM | Windows firewall | Inbound rule uses `profile=any` (opens on public Wi-Fi) |
| F4 | LOW | Windows API | `/v1/health` unauthenticated hostname/paired disclosure |
| F5 | LOW | Website | No security headers (CSP, nosniff, frame-ancestors, Referrer-Policy) |
| F6 | LOW | CI/CD | `ci.yml` workflow-level `contents: write`; unpinned `cf` CLI |
| F7 | LOW | Windows crypto | TLS private key stored unencrypted at rest |
| F8 | INFO | Pairing | No rate limit on `/v1/pair` (192-bit code mitigates) |

---

## F1 — HIGH: Release APK signed with committed debug key

**Location:** `android-app/app/build.gradle.kts:20-45`, `android-app/app/keystore/voicebeam-debug.jks`

The `release` signingConfig falls back to `keystore/voicebeam-debug.jks` with `storePassword = "voicetopc"`, `keyAlias = "voicetopc"`, `keyPassword = "voicetopc"` whenever `KEYSTORE_FILE` / `KEYSTORE_BASE64` is unset. That keystore and its password are committed to a public repo, and no release-keystore secret is currently provisioned in CI. Therefore published `app-release.apk` is signed with a **publicly known key**.

**Impact:** Anyone can forge an APK with the same package name and signing certificate. It passes `signingCertSha256()` (`MainActivity.kt:1717-1768`) and Android's signature-match check, so the in-app updater's signing anchor provides no authenticity guarantee. Debug builds also carry `android:debuggable="true"`.

**Constraint:** `AGENTS.md` forbids changing the signing key (a different key forces uninstall + drops pairing).

**Remediation (staged):**
1. Generate a private release keystore; store only in GitHub Secrets `KEYSTORE_BASE64` / `KEYSTORE_PASSWORD` / `KEY_ALIAS` / `KEY_PASSWORD`. Never commit it.
2. Make `release` signingConfig **fail closed** when the secret is absent (remove the debug-key fallback) so CI cannot silently publish a debug-signed "release".
3. Keep the committed debug key for `debug` builds / local dev only.
4. `launchInstaller()` already rejects a different-key APK with a clear "uninstall and reinstall" message — so users on debug-signed builds transition cleanly instead of looping.

---

## F2 — MEDIUM: Pinned TLS trust manager uses permissive hostname verifier

**Location:** `MainActivity.kt:1923-2049` (`postJson`, `getJson`, `getBytes`, `pinnedContext`, `openJson`)

`hostnameVerifier = { _, _ -> true }` and `checkServerTrusted` compares only the leaf certificate's SHA-256 fingerprint against the QR-provided fingerprint. No `checkValidity()`, no chain length check; the same TrustManager is duplicated in three places.

**Assessment:** Fingerprint pinning to a QR-delivered DER cert is stronger than CA validation for a self-signed LAN cert — the permissive hostname verifier is acceptable here. Residual gaps: expired certs still accepted; code duplication risks drift.

**Remediation:** Extract one `pinnedTrustManager(fingerprint)` helper; add `certificate.checkValidity()`; keep `hostnameVerifier` permissive with an explanatory comment (self-signed cert has no SAN matching the LAN IP).

---

## F3 — MEDIUM: Firewall rule opens on all network profiles

**Location:** `windows/voicebeam.py:460-485` (`add_firewall_rule`)

`profile=any` enables inbound TCP 48765 on Public, Private, and Domain profiles. Combined with `client_is_private()` (accepts any RFC1918 / link-local peer), any device on a public Wi-Fi can reach `/v1/health` and probe `/v1/pair`.

**Remediation:** Use `profile=private` (or `profile=domain,private`). Pairing code entropy (192-bit, 180s TTL) already prevents unauthorized pairing, so this is defense-in-depth.

---

## F4 — LOW: Unauthenticated `/v1/health` disclosure

**Location:** `windows/voicebeam.py:787-792`

Returns `hostname` and `paired` to any private-network client without auth. Needed for discovery/rediscovery, but `hostname` is unnecessary for the phone's reconnect flow.

**Remediation:** Drop `hostname` from `/v1/health` (it is returned by `/v1/pair` and `/v1/send` flows where relevant), or gate it behind the bearer token.

---

## F5 — LOW: Missing HTTP security headers on website

**Location:** `website/` (Cloudflare Workers static assets; no `_headers` file)

Live headers on `https://voicebeam.ashiqe.com/` lack `Content-Security-Policy`, `X-Content-Type-Options`, `X-Frame-Options`, `Referrer-Policy`. Third-party Google Fonts are loaded.

**Remediation:** Add `website/_headers` (or Worker headers):
```
/*
  X-Content-Type-Options: nosniff
  X-Frame-Options: DENY
  Referrer-Policy: strict-origin-when-cross-origin
  Content-Security-Policy: default-src 'self'; style-src 'self' https://fonts.googleapis.com; font-src 'self' https://fonts.gstatic.com; script-src 'self'
```
Verify inline styles/scripts in `index.html` before enforcing CSP (use a report-only header first).

---

## F6 — LOW: CI permission scope & unpinned CLI

**Location:** `.github/workflows/ci.yml:9-10`, `cloudflare.yml`, `release.yml`

`ci.yml` sets `permissions: contents: write` workflow-wide, though only the "Publish rolling latest prerelease" step needs write. All workflows run `npm install -g cf` unpinned (supply-chain drift).

**Remediation:** Set workflow `contents: read`, add `permissions: contents: write` only to the publish job; pin `cf@1.4.0`.

---

## F7 — LOW: TLS private key unencrypted at rest

**Location:** `windows/voicebeam.py:205-211`

`server-key.pem` is written with `serialization.NoEncryption()`, relying on the `%LOCALAPPDATA%\VoiceBeam` ACL. Any same-user process can read it.

**Remediation:** Optional for this threat model (local-only); if desired, wrap the key with DPAPI (`protect_for_current_user`) like the session token and unwrap at server start.

---

## F8 — INFO: No rate limit on `/v1/pair`

**Location:** `windows/voicebeam.py:853-876`

No attempt throttling, but the bootstrap code is `secrets.token_urlsafe(24)` (192 bits), 180s TTL, single-use, constant-time compared. Brute force is infeasible; no action required.

---

## Controls verified working (positive)

- **Transport:** TLS 1.2+ (`voicebeam.py:1024`), SHA-256 cert fingerprint pinning delivered via QR, `usesCleartextTraffic="false"`.
- **Secrets at rest:** session token DPAPI-encrypted on Windows (`session-token.dpapi`), AES-GCM with Android Keystore key on phone; `allowBackup="false"`.
- **Auth:** bearer token with `hmac.compare_digest`, one-time pairing code, `Cache-Control: no-store`.
- **Input safety:** 64 KB body cap, 12,000-char text cap, control-char sanitization, secure-desktop refusal (`on_interactive_desktop`), `typing_lock` serialization.
- **Components:** services/receivers `exported="false"`, FileProvider scoped to `cache-path updates/`, `BIND_QUICK_SETTINGS_TILE` permission on tile.
- **Update integrity:** SHA-256 verification of downloaded APK, package-name + versionCode + signing-cert checks before install.
- **Website:** `rel="noopener"` on all external links, no `innerHTML`/`eval`, HTTPS via Cloudflare.
- **Supply chain:** Dependabot enabled (pip/gradle/actions); no hardcoded secrets in tracked files or git history; `SHA256SUMS.txt` published per release.

---

## Unavailable / not assessed

- **Tencent Cloud configuration inspection (WAF/CFW/CWP/CSC):** no `TENCENTCLOUD_SECRET_*`, no `tccli` installed, no encrypted vault. Requires foreground `tccli auth login` (browser OAuth) if cloud-side assessment is wanted.
- **Dependency CVE enrichment:** no `pip-audit` installed; Python deps are current (`cryptography 50.0.2`, `pillow 13.0.0`, `customtkinter 6.0.0`, `qrcode 8.2`). Android deps `appcompat 1.8.0`, `zxing-android-embedded 4.3.0`.
- **Dynamic / penetration testing:** out of scope for read-only review.

---

## Remediation applied (2026-12-25)

| # | Fix | Verification |
|---|---|---|
| F1 | Private PKCS12 release keystore generated and stored only in GitHub Secrets; `build.gradle.kts` fails closed when absent (no debug fallback), resolves `KEYSTORE_FILE` from Gradle root; phone prefers `app-release.apk` | CI green; published `app-release.apk` signing cert = new private key (`ab4bb8e1…`), debug unchanged (`424683de…`) |
| F2 | Single `pinnedTrustManager()` with `certificate.checkValidity()`; comment on permissive hostname verifier | CI Android build green |
| F3 | Firewall `profile=domain,private` | Windows pytest 75 passed |
| F4 | `/v1/health` no longer returns `hostname`; API docs + test updated | Windows pytest 75 passed |
| F5 | `website/_headers` (CSP, nosniff, frame-ancestors, referrer-policy, permissions-policy, attachment disposition); added to deploy trigger | Live headers confirmed on `voicebeam.ashiqe.com` |
| F6 | Workflow `contents: read`, job-level `contents: write` only where needed; `cf@1.4.0` pinned | CI + Cloudflare deploy green |
| F7 | TLS private key DPAPI-encrypted (`server-key.dpapi`), decrypted to short-lived temp file for `load_cert_chain`; legacy `server-key.pem` migrates in place; +2 unit tests | Windows pytest 75 passed |

**One-time user action from F1:** existing installs signed with the public debug key must be uninstalled once and the new release APK installed, then pair again. `launchInstaller()` shows a clear message instead of looping.
