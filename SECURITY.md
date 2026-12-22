# Security & Privacy Policy

## Privacy by Design

Silvr processes every photo, RAW burst, and RAW video clip **100% locally on your device**:

- **No network access:** `AndroidManifest.xml` does not request `android.permission.INTERNET` or
  `ACCESS_NETWORK_STATE`.
- **No telemetry or analytics:** Silvr contains no analytics SDKs, crash-reporting uploaders, or
  remote endpoints.
- **Explicit hardware permissions only:** `CAMERA`, `RECORD_AUDIO` (for video mode), `VIBRATE`,
  `POST_NOTIFICATIONS` / `FOREGROUND_SERVICE` / `WAKE_LOCK` (for background RAW video development).

## Reporting a Vulnerability

If you discover a security vulnerability (for example, an issue in DNG/RAW parsing, IPC handling
between the app and `libnegs.so`, or unsafe file/MediaStore access):

1. **Please do not open a public GitHub issue** with exploit details.
2. Report it privately using **GitHub Security Advisories** ("Report a vulnerability" in the
   repository's **Security** tab).
3. Include a description of the issue, reproduction steps or proof-of-concept inputs, and the
   affected app/engine version.

For vulnerabilities inside upstream dependencies (`negs` or `rawler`), we will coordinate disclosure
with the upstream maintainers as well.
