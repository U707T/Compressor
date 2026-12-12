# Privacy Policy for Compressor

**Last updated:** December 12, 2026

**Compressor** ("the App") is designed with privacy as its core principle.

## 1. Data Collection
The App **does not** collect, store, transmit, or share any personal information, usage data, or metadata. 

## 2. Permissions
The App has **no network access** and uses storage permissions only to read, compress and save the videos on your device:
*   **No Internet Access:** The App does not request the `INTERNET` permission. It is technically impossible for the App to send data to a remote server.
*   **Optional all-files access:** The built-in file browser asks for `MANAGE_EXTERNAL_STORAGE` (Android 11+) — `READ_EXTERNAL_STORAGE` on Android 12 and older — so you can pick videos from any folder instead of being limited to the system picker. This permission is optional: if you deny it, the App falls back to the Android System Photo Picker (or a third-party file picker) and can only read the specific video files you explicitly select.
*   **Media access:** `READ_MEDIA_VIDEO` / `READ_MEDIA_VISUAL_USER_SELECTED` are used to read the videos you picked and to offer the optional "delete the original video" action after a successful save.
*   **No background scanning:** The App never walks your storage or reads files on its own. It only touches the video you selected, the output file it is about to write, and the recovery folder inside its own app-private directory.

## 3. Third-Party Services
The App contains **no** third-party tracking, analytics, or advertising SDKs (such as Google Analytics, Firebase, or AdMob).

## 4. Local Processing
All video compression is performed locally on your device using the Android hardware acceleration capabilities. Your videos never leave your device.

## 5. Contact
If you have questions about this policy, please open an issue on the [GitHub Repository](https://github.com/JoshAtticus/Compressor) or send an email to compressor@joshattic.us.