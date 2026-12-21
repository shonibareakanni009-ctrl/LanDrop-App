# LanDrop

LanDrop is a native Android file-sharing app built with Kotlin and XML. It shares selected phone files with a browser on the same local Wi-Fi network and supports sending files back to the phone.

## Current transfer flow

1. Select files on the Android phone and start sharing.
2. Open the displayed address or scan the QR code on a device connected to the same Wi-Fi.
3. The browser asks to connect. **The phone owner must approve the connection request** from the LanDrop notification before any file list, download, or upload is available.
4. After connection approval, the browser can download selected phone files and send files to the phone.

## Incoming file modes

Open **Receiving: Manual / Automatic** on the LanDrop home screen:

- **Manual (default):** each incoming file creates a notification with Accept and Reject actions.
- **Automatic:** files are saved after the peer's connection has been approved. Connection approval is still required in both modes.

Received files are saved to the public `Download/LanDrop/Received` folder on Android 10 and newer, so they can be found in the phone's Files app. On older Android versions, the app uses its app-specific Downloads folder.

Connection approvals expire after two minutes. Approved browser sessions expire after 30 minutes or when sharing is stopped. Manual file approvals time out after 90 seconds.

## Build

The project uses Gradle 8.7, Android Gradle Plugin 8.5.2, Kotlin 1.9.24, and JDK 17.

The **Build Signed APK** GitHub Actions workflow runs on pushes to `main`/`master`, pull requests targeting those branches, or a manual workflow run. When the repository signing secrets are configured, it runs `assembleRelease` and uploads the signed release APK as the `landrop-apk` artifact. If the keystore secrets are absent, it falls back to a debug APK. Download the artifact from **Actions → the workflow run → Artifacts**. A successful compile alone is not a signed build; confirm the workflow's signing step and release artifact.

### Optional release signing secrets

| Secret | Purpose |
|--------|---------|
| `KEYSTORE_BASE64` | Base64-encoded JKS keystore |
| `KEY_ALIAS` | Signing key alias |
| `KEY_PASSWORD` | Signing key password |
| `STORE_PASSWORD` | Keystore password |

## Media experience

- The Videos category displays video thumbnails and duration labels in a poster-style grid.
- Opening a video launches the built-in player with play/pause, seek, and playback controls. The screen stays awake while a video is playing.

## Notes

- The phone and browser device must be able to reach each other over the same local network. Guest Wi-Fi isolation or some hotspot configurations may prevent connections.
- Android notifications must be allowed for connection and manual transfer approval prompts.
- The receive folder is app-specific external storage. Android may remove it when the app is uninstalled.
- **Transport limitation:** the current local HTTP transfer channel is not end-to-end encrypted. Session access is limited to the approving device's LAN IP, but a network observer may still inspect traffic. Use only a trusted, private Wi-Fi network; do not use guest/public Wi-Fi for sensitive files or expose port 8080 to the internet. HTTPS with a trusted local certificate is a separate security upgrade.
