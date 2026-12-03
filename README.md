# Syncora — Android file backup app

## GitHub Actions APK build

1. Extract this ZIP.
2. Open the extracted `TelegramBackup` folder.
3. Create or open a GitHub repository.
4. Upload **the contents of this folder** to the repository root (the files `settings.gradle.kts`, `build.gradle.kts`, `app/`, and `.github/` must be at the repository root).
5. Commit to the `main` branch, or open **Actions → Build APK → Run workflow**.
6. When the workflow finishes, open the run's **Artifacts** section and download `Syncora-debug-apk`.

The workflow installs Gradle 8.5, Java 17, and Android SDK 34. A Gradle wrapper is not required for this GitHub workflow.

## First launch

1. Connect to the internet and enter a valid activation code.
2. Create/unlock the app PIN.
3. Enter your Telegram Bot Token and Chat ID in the app and save them.
4. Grant the required media, all-files, and notification permissions.
5. Start Backup.

## License and offline behaviour

- The app calls the existing Cloudflare Worker endpoints `/redeem`, `/license/check`, and `/renew/request`.
- Offline grace period is zero. The app must receive a fresh successful `/license/check` response before uploading.
- While offline, the running service can still make local holding copies in the app's private `files/pending_uploads` directory.
- When internet returns, the service checks the license again before sending pending files.
- Expired, revoked, suspended, or server-blocked licenses cannot upload.
- Renewal requests do not immediately restore upload permission. After the admin approves renewal, use **License / Renewal → Check License**.

The app does not embed the Telegram bot token in source code. Enter it in the app instead. If a bot token was previously committed or shared, revoke it with BotFather and create a new one.

## Important notes

- `PrefsManager.kt` remains the source of the app's backup settings, PIN/Notepad data, upload count, media tracking, and duplicate-upload records.
- The `backup_license` preferences remain separate from `telegram_backup_prefs`.
- The Android service is kept running independently of license status so local holding copies and heartbeat recovery can continue; upload permission is checked separately.
- The Telegram Bot API upload size limit used by this project is 50 MB per file.
- Android/OEM battery and autostart restrictions may still affect background execution.
