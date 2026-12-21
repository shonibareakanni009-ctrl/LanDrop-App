# LanDrop Two-Way Transfer Upgrade Roadmap

## Goal

Evolve LanDrop from a one-way Android-to-browser downloader into a secure, two-way local-network transfer app. Preserve the existing Kotlin/XML Android app, file browsing, media viewer, APK selection, QR sharing flow, and NanoHTTPD foundation.

## Current baseline (verified)

- Native Android implementation: Kotlin + XML; Gradle Android application project (not a Flutter build).
- `MainActivity` supports browsing Photos, Videos, Music, Apps, and Files; selecting items; starting/stopping sharing; displaying a local URL and QR code.
- `ShareService` runs NanoHTTPD on port 8080 and currently exposes an index and `/download/{filename}` only.
- The current browser page is download-only. There is no upload endpoint, pairing flow, connection approval, receive-mode setting, or incoming-transfer workflow.
- Existing GitHub Actions workflow builds a debug APK when signing secrets are absent and a signed release APK when configured.

## Implementation status in the current feature branch

Implemented in the current pull request:
- Browser connection requests with actionable phone notifications and in-app approval dialogs while LanDrop is foregrounded.
- Explicit approval is required before the browser can list, download, or upload files.
- Connection requests expire after two minutes; approved sessions expire after thirty minutes or when sharing stops.
- Session tokens are bound to the IP address that requested approval.
- Manual receiving is the default and prompts for each incoming file; Automatic mode saves after connection approval.
- A receive-only entry point can start a session without selecting phone files.
- The browser client can upload one or more files with progress feedback and download the selected phone files.
- Accepted uploads use app-specific storage and collision-safe filenames.

Not yet included:
- Dedicated native Android-to-Android peer-to-peer clients; a second phone can currently use its browser as the browser client.
- End-to-end encryption for the local HTTP link. Session/IP checks do not protect traffic from a network observer. Use trusted private Wi-Fi only.
- A full transfer-history screen, background resumable transfers, download progress, or automated device-discovery pairing.

## Product behaviour and security rules

### Connection request approval

1. A device opening the LanDrop page must first request a connection; merely loading the page must not grant upload access.
2. Android displays a notification identifying the requesting device (best available name/IP) and offers **Approve** and **Reject** actions.
3. The browser shows a waiting state until the owner responds.
4. Only an explicitly approved, short-lived session may list/download shared files or upload files.
5. Rejecting, timing out, stopping sharing, or ending the session invalidates the request/session.
6. Use an unguessable session token and CSRF protection for state-changing endpoints. Do not treat the local network or IP address alone as authorization.
7. Request and session state must be synchronized safely between the HTTP server, service, and Android UI. Handle duplicate requests and expired approvals.

### Switchable receiving modes

Expose a persistent setting in LanDrop:

- **Automatic:** after the device connection is approved, accepted uploads are saved directly into a dedicated LanDrop receive folder. Show transfer progress and completion/failure.
- **Manual approval:** after connection approval, each incoming transfer generates a separate notification with sender, filenames/count, and total size; the owner can accept or reject before writing files.
- The owner can switch modes at any time. A mode change applies to new transfers; transfers already accepted continue under the policy in force when accepted.

Important distinction: approving a device connection does not automatically mean approving every file in manual mode.

## Delivery phases

### Phase 0 — Stabilize and document the baseline

- Keep the Kotlin/XML Android implementation as the source of truth; identify and label any unused Flutter scaffold rather than migrating frameworks.
- Add a build/test checklist and record current behaviour before changing the server.
- Verify current Gradle wrapper, manifest permissions, target SDK, notification permission flow, and Actions artifact output.
- Add regression checks for browsing, selection, QR generation, download, and start/stop lifecycle.

**Exit criteria:** clean baseline build and documented existing behaviour.

### Phase 1 — Connection lifecycle and trust boundary

- Define request states: pending, approved, rejected, expired, revoked.
- Add a connection-request API and browser waiting/approved/rejected/expired states.
- Add Android notification channel and actionable Approve/Reject notification actions, plus an in-app pending-requests view.
- Request Android 13+ notification permission at an appropriate point; provide an in-app fallback if notifications are denied.
- Generate secure, short-lived session credentials only after approval; revoke them on stop/disconnect/timeout.
- Ensure no file listing, download, or upload is accessible to an unapproved client.

**Exit criteria:** a new browser/device cannot access transfer endpoints until the owner approves its connection from the notification or app.

### Phase 2 — Receive-mode settings and safe storage

- Add persistent Automatic / Manual receiving preference, defaulting to Manual for first-time installs.
- Add a dedicated app-owned LanDrop receive directory and collision-safe filenames.
- Implement storage through Android-supported APIs (MediaStore/SAF or app-specific storage as appropriate); avoid trusting arbitrary paths or client-supplied paths.
- Validate filenames, reject path traversal and invalid names, enforce configurable file/count/size limits, and clean up incomplete temporary files.
- Define what happens when storage is full or permission is unavailable.

**Exit criteria:** setting survives app restarts; accepted files land in the expected folder without overwriting existing files.

### Phase 3 — Browser-to-phone uploads

- Extend NanoHTTPD with authenticated upload initiation, streamed multipart/body handling, upload status, and cancellation.
- Never buffer entire large files in memory; stream to temporary files and atomically move completed files into the receive folder.
- In Manual mode, show transfer details and request per-transfer approval before saving.
- In Automatic mode, begin receiving after approved connection and show progress.
- Return clear browser errors for rejected, expired, oversized, interrupted, or failed transfers.
- Escape all user-controlled values rendered in the browser page.

**Exit criteria:** PC browser can upload single and multiple files to Android in both modes; interrupted uploads do not leave corrupt final files.

### Phase 4 — Transfer engine and progress

- Introduce a shared transfer model for direction, peer, filename, size, bytes transferred, speed, ETA, status, and error.
- Track upload and download progress, cancellation, retry eligibility, and completion.
- Support large files and batches without loading full files into memory.
- Keep HTTP server work off the main thread and protect shared state against concurrent requests.
- Add transfer history with timestamps and outcomes.

**Exit criteria:** progress, speed, cancellation, completion, and failure states are accurate for both directions.

### Phase 5 — Phone-to-phone and sender/receiver clients

- Define a versioned local transfer protocol shared by Android and browser clients.
- Add Android peer discovery/connection entry flow (manual address first; discovery can follow).
- Implement Android sender and receiver roles using the same approved-session and receiving-mode rules.
- Support phone-to-phone transfers, multiple files, and clear peer identity.
- Keep browser access available without requiring a desktop app.

**Exit criteria:** two LanDrop Android devices can transfer in both directions, and the browser client remains compatible.

### Phase 6 — UX polish, resilience, and release

- Add a Connect screen with QR, address, active peers, pending requests, receive mode, and active transfers.
- Add a dedicated Transfers/History view and receive-folder shortcut.
- Handle Wi-Fi changes, hotspot networks, app backgrounding, service shutdown, and stale sessions.
- Add accessibility, empty/error/loading states, and clear permission explanations.
- Run security checks and regression tests; verify Android versions supported by minSdk 24 and current target SDK.
- Build debug and signed release artifacts through GitHub Actions.

**Exit criteria:** tested end-to-end release candidate with no regression to existing browsing and download features.

## Suggested architecture

- **MainActivity / settings UI:** user controls, pending requests, receive mode, and transfer history.
- **ShareService:** foreground lifecycle owner for the local server and active transfer session.
- **ConnectionManager:** request state, peer identity, approval, expiry, session tokens, and revocation.
- **TransferServer (NanoHTTPD):** routes for web UI, request/poll, approve/reject integration, file listing/download, upload, progress, and cancellation.
- **ReceiveRepository:** receive-mode preference, safe destination selection, filename collision handling, and transfer records.
- **Transfer model/repository:** observable state shared by service and UI.

Keep responsibilities separated; do not put all protocol, storage, and notification logic into MainActivity or one NanoHTTPD handler.

## Security and reliability checklist

- [ ] No unauthenticated upload, download, or file listing.
- [ ] Connection request requires explicit owner approval and actionable notification.
- [ ] Manual mode requires a second, per-transfer approval.
- [ ] Session tokens are random, scoped, short-lived, and revoked on stop.
- [ ] Validate names, sizes, counts, content handling, and request methods.
- [ ] Stream files; do not buffer entire uploads in memory.
- [ ] Temporary files are cleaned after failures and cancellation.
- [ ] Browser output safely escapes filenames and peer-provided text.
- [ ] Notification-denied fallback is available in the app UI.
- [ ] Existing download and file-browsing flows remain functional.

## Testing matrix

| Scenario | Expected result |
|---|---|
| New browser opens QR link | Sees connection request/waiting page; no files exposed |
| Owner approves from notification | Browser session becomes active |
| Owner rejects request | Browser sees rejection; no transfer endpoints available |
| Request expires or sharing stops | Session becomes invalid |
| Automatic mode + approved peer uploads | File saves to LanDrop receive folder |
| Manual mode + approved peer uploads | Transfer notification asks Accept/Reject before saving |
| Owner rejects incoming transfer | No final file is created |
| Duplicate filename | Safe renamed file; existing file remains intact |
| Large or interrupted upload | Streamed safely; incomplete temporary file cleaned |
| Notification permission denied | Pending request remains manageable in app |
| Existing Android-to-browser download | Continues to work |
| Two Android devices | Both directions work after approved pairing |

## Implementation order

Build and verify one phase at a time. Start with Phase 0 and Phase 1 before exposing upload routes. Do not ship an upload endpoint before connection authorization, session revocation, and destination validation are in place.
