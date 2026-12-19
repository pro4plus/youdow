# LocalDrop

Native Android video downloader: Kotlin, Jetpack Compose, Android 8.0+ (min SDK 26), compile/target SDK 35. All extraction, downloads, merging and MP3 conversion happen on the phone. There is no application backend, account system or cloud storage. AdMob interstitial ads (v2.0) and Firebase Analytics + Crashlytics (v2.1) are included; see below.

**Supported platforms (v2.0):** YouTube, TikTok, Instagram, Facebook, X, Snapchat, Reddit, Pinterest, Twitch, Vimeo, Dailymotion, SoundCloud, Threads, Telegram, LinkedIn, Bilibili, Rumble, CNN, Al Jazeera, BBC and 1000+ more sites through yt-dlp's generic extractor, plus direct media links (mp4 / webm / mp3 / ...). Short links (youtu.be, vm.tiktok.com, fb.watch, pin.it, dai.ly, ...) and bare pasted domains work, tracking parameters are stripped, and several links can be pasted at once for batch download. Private, login-required, age-restricted, DRM-protected and live streams are not supported — no DRM decryption or login is attempted. Download only media you own or have permission to download.

**Ads (v2.0):** an AdMob interstitial shows after tapping download (at most once every 90 seconds; the download always proceeds). Package is now **com.kbox.localdrop** — a new app identity, so it installs fresh rather than updating the 1.9 (app.localdrop) install.

**Analytics (v2.1):** Firebase Analytics + Crashlytics. Anonymous usage stats only (platform, quality, format — never link URLs or video titles). Crash reports include non-fatal download failures.

**TikTok photo posts + on-device conversion (v2.3, fixed in v2.3.1):** TikTok photo posts (منشور صور) download as an MP4 slideshow — yt-dlp returns only the sound for them, so the app reads the image list from the post page, downloads images + sound, and assembles the video with the bundled FFmpeg (each image shown for an equal share of the sound, 3s each when there is none). Works from /photo/ links, /video/ links and short links (vm./vt.tiktok.com, tiktok.com/t/…): v2.3.1 resolves the short link's redirect to the canonical /photo/ URL itself and falls back to the sound-only preview when the page cannot be read, instead of surfacing yt-dlp's raw "Unsupported URL" error. «تحويل فيديو من الجهاز إلى صوت» lives in its own «تحويل» bottom tab: pick a video already on the phone and its audio is extracted to MP3 in Downloads, through the same queue/history. Home platform chips and Downloads filter pills scroll horizontally instead of clipping on narrow screens.

**UI redesign + arm64-only (v2.2):** new dark/mint design — 4 bottom tabs (Home, Browser, Downloads, Settings), platform chips on Home, radio-list quality sheet with video/MP3 switch and "recommended" mark, download detail screen (progress ring, speed, ETA, stage pills, pause/cancel, next in queue), search + audio filter in Downloads. Release APK is arm64-v8a only (~65 MB instead of ~207 MB); 32-bit and x86 devices are no longer supported.

**Release signing:** release APKs are signed with a permanent key (alias `localdrop`, RSA 2048, valid to 2051). Only the encrypted `android/release.keystore.enc` is in the repo; CI decrypts it with the `KEYSTORE_PASSPHRASE` secret and signs with `KEYSTORE_PASSWORD` / `KEY_ALIAS` / `KEY_PASSWORD`. The plaintext keystore is never committed — keep the backup outside the repo.

**Validation status:** Source implementation supplied. Unit tests (`LinkRules`, `BrowserRules`, `MergeRecovery`, `UpdatePolicy`, `FormatRules`, `MediaRules`) run in CI on every push (`.github/workflows/build-apk.yml` runs `:app:testDebugUnitTest` before building the debug APK) — 42 tests, all passing locally with Kotlin 2.1.20 + JUnit. The Android app has not been compiled or exercised on a device in the authoring environment, which has Java 8 and no Android SDK. See `VALIDATION.md` for checks and remaining device tests. Do not treat this as a tested release APK.

## Build step by step

1. Install Android Studio with support for Android Gradle Plugin 8.9.2. In SDK Manager install **Android SDK Platform 35**, **Build Tools 35.0.0**, and **Platform Tools**. Install an emulator image if you do not have a device.
2. Open this `LocalDrop` directory (the one containing `settings.gradle.kts`). Set **Settings → Build, Execution, Deployment → Build Tools → Gradle → Gradle JDK** to **JDK 17**. A newer compatible bundled JDK can also run Gradle, but 17 is the documented baseline.
3. Allow Gradle sync to download dependencies from Google Maven, Maven Central, JitPack, and the Gradle distribution service. No API keys or server configuration are required. The included official Gradle wrapper pins 8.11.1 and verifies the distribution SHA-256.
4. Android Studio normally writes `local.properties` with `sdk.dir`. For command-line builds, configure `ANDROID_HOME` or add your local SDK path there. Do not commit this machine-specific file.
5. On Windows, in this directory:

   ```powershell
   .\gradlew.bat :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
   ```

   On macOS/Linux:

   ```sh
   chmod +x gradlew
   ./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
   ```

6. The debug APK is `app/build/outputs/apk/debug/app-debug.apk`. Enable USB debugging, connect the phone, and run `adb install -r app/build/outputs/apk/debug/app-debug.apk`, or use Android Studio's Run button.
7. Open LocalDrop, choose **Settings → Update extractor**, then share a public, downloadable video from a browser or another app. Test with media you own or have permission to download. Some sources block automated access regardless of extractor version.
8. For release distribution, configure your own signing key using Android Studio's Generate Signed Bundle / APK flow. Do not ship the debug key. Review dependency licensing and complete the device tests before distributing.

## Project layout

```text
LocalDrop/
├── settings.gradle.kts                 Repositories and app module
├── build.gradle.kts                    AGP and Kotlin/Compose plugin versions
├── gradle.properties
├── gradlew / gradlew.bat
├── gradle/wrapper/                     Official wrapper and pinned distribution
├── README.md / VALIDATION.md / NOTICE.md / LICENSE
└── app/
    ├── build.gradle.kts                SDK levels and all dependencies
    └── src/
        ├── main/
        │   ├── AndroidManifest.xml     Share target, permissions, dataSync service
        │   ├── res/drawable/ic_download.xml
        │   └── java/app/localdrop/
        │       ├── MainActivity.kt     Share/clipboard intake, Compose sheets/screens/player
        │       ├── Extractor.kt        yt-dlp, NewPipe adapter, update/merge/MP3 commands
        │       ├── DownloadService.kt  Serial queue, notification controls, recovery
        │       ├── MediaPublisher.kt   MediaStore publication and legacy media scan
        │       ├── Store.kt            Atomic local history/queue and preferences
        │       └── LinkRules.kt        URL handling and user-facing errors
        └── test/java/app/localdrop/LinkRulesTest.kt
```

## Behavior

- **Share sheet:** exported `ACTION_SEND`, `text/plain` activity accepts links embedded in captions. The system/source app determines whether its share action supplies a URL; sharing a file or an internal app-only identifier is not supported. An incoming link opens a Compose modal bottom sheet.
- **Platforms:** `LinkRules` recognises YouTube, TikTok, Instagram, Facebook, X, Snapchat, Reddit, Pinterest, Twitch, Vimeo, Dailymotion, SoundCloud, Threads, Telegram and more, normalises short links and strips tracking parameters. Any other https URL is still tried through yt-dlp's generic extractor. Error messages name the actual platform.
- **No formats?** If inspection finds no downloadable formats, the app now updates the extractor on the spot and retries once automatically, instead of asking you to update and inspect the link again. HLS/DASH-only formats (manifest or fragments, no direct URL — common on news sites such as CNN) are accepted as downloadable. If the preview still fails, the error sheet offers **تحميل مباشر بأفضل جودة**, which downloads with `-f best` without a preview.
- **Batch:** pasting several links (one per line) inspects each and queues it with the default quality. Direct media links (mp4/webm/mp3/...) skip extraction and download as a single file. Playlist links inspect the first video only; the whole list is never pulled silently.
- **Formats:** yt-dlp supplies title, thumbnail, duration and available streams. Separate video/audio streams are merged with the bundled FFmpeg; original audio and MP3 are offered where an audio stream exists. Settings' quality cap determines the recommended/default choice, and every extracted choice remains selectable, including 1440p and 2160p where the source offers them. Merged outputs use MKV to accommodate differing codecs without transcoding video.
- **On-device extraction:** `youtubedl-android:0.18.1` bundles its own Python/yt-dlp/QuickJS runtime. **It does not use Chaquopy.** Adding Chaquopy would duplicate Python rather than integrate this library. The included FFmpeg companion supplies the native processor.
- **YouTube fallback:** if normal extraction fails for a genuine YouTube host, NewPipeExtractor supplies progressive HTTPS stream metadata. It is converted to a yt-dlp info JSON file; yt-dlp's generic transfer/FFmpeg pipeline then downloads and merges it without rerunning its YouTube extractor. Signed stream URLs refresh on each attempt. Known DRM/private/login failures do not trigger a bypass attempt. NewPipe needs an app dependency upgrade when its own extractor changes; the update button updates **yt-dlp only**.
- **Queue/history:** a serial foreground-service queue, atomic JSON persistence, and app-private partial files. Interrupted RUNNING/SAVING/QUEUED entries reopen as PAUSED. User-initiated Resume restarts the service. There is no boot receiver or hidden automatic restart. Finished, failed or cancelled entries can be deleted from history (their staging files are removed too), finished entries can be cleared in bulk, and completed files can be shared to other apps.
- **Pause/resume/cancel:** pause stops the extractor process and preserves partial files; resume repeats the same format selection with `--continue`. Cancel deletes that job's private staging files after process termination. Resumption depends on range/fragment support at the source and may restart a transfer. Publication is a short, non-interruptible Saving phase; its controls are disabled. The paused notification provides Resume/Cancel; all queue items also have controls inside the app.
- **MediaStore:** first finish and merge in private storage; then publish with `IS_PENDING` on API 29+. Movies uses `MediaStore.Video`; Downloads uses `MediaStore.Downloads`. A journal allows retry to remove a stranded publication. API 26–28 writes a public file under runtime storage permission and invokes MediaScanner. Audio always uses Downloads. Video files in Movies are discoverable by Gallery; Downloads visibility and codec playback vary by Gallery app.
- **Clipboard:** checks plain text only while the app has foreground focus and offers a Check link button. It does not monitor the clipboard in the background or automatically download. Arbitrary HTTP(S) candidates must be checked by the extractor before support can be known.
- **Player:** Media3 plays saved local URIs, pauses when backgrounded and releases resources when closed. Device codec support determines playback; the download is not re-encoded for compatibility.
- **Wi-Fi only:** checks the active network before starting and during transfers, and binds yt-dlp to the Wi-Fi IPv4 address to avoid transfer fallback to mobile data. Loss pauses the job; reconnect and tap Resume. IPv6-only Wi-Fi is currently unsupported with this setting. Preview thumbnails, metadata inspection, NewPipe metadata and manual extractor updates can still use the active connection; this setting governs media transfers.
- **TikTok photo posts:** yt-dlp has no image-carousel support — a `/photo/` link fails as unsupported and the `/video/` form returns only the sound. The app detects all three entry points (direct `/photo/` link, audio-only TikTok result, short link whose redirect target yt-dlp prints in its error), reads `imagePost.images[]` and the music track from the post page's rehydration JSON, downloads them (bound to the Wi-Fi network when Wi-Fi-only is on), and assembles an MP4 slideshow with the bundled FFmpeg binary run directly (the ffmpeg wrapper module exposes no execute API; the binary and `LD_LIBRARY_PATH` are the same ones yt-dlp already uses for merging). Each image shows for an equal share of the sound's duration (3s each with no sound; a silent track keeps the MP4 compatible). If the page cannot be read (captcha, layout change), inspection falls back to the sound-only preview so MP3 still works. The MP3 choice in the quality sheet downloads the sound through yt-dlp as usual.
- **Convert on-device video:** Home card opens the system picker (`video/*`); the picked file is copied to private staging and its audio extracted to MP3 with the bundled FFmpeg, through the same serial queue, detail screen and history as downloads. The MP3 publishes to Downloads/LocalDrop. Read access is persisted so a queued/paused conversion can resume; a video with no audio track fails with a clear message. Wi-Fi-only does not gate conversion (no network involved).
- **Update:** downloads the extractor from upstream over HTTPS, on-device. Updates are serialized with extraction and downloads. An update or preview requested during a download waits for it to finish. There is no application backend, but source sites/CDNs and upstream update hosting still require internet access.

## Android permissions and lifecycle

| Android version | Handling |
| --- | --- |
| 8–9 (26–28) | Runtime `WRITE_EXTERNAL_STORAGE` for public folder writes; media scanner registers output. |
| 10–12 (29–32) | Scoped MediaStore writes, no broad storage permission. |
| 13+ (33+) | Requests `POST_NOTIFICATIONS`; denial does not prevent an otherwise valid foreground download. Use in-app controls if the notification drawer hides it. |
| 14+ (34+) | Manifest declares `dataSync` service type and `FOREGROUND_SERVICE_DATA_SYNC`; service starts from visible UI or notification action. |
| 15 (35) | Implements the foreground-service timeout callback and leaves interrupted work resumable; no boot-started service. |

No `MANAGE_EXTERNAL_STORAGE`, `READ_MEDIA_VIDEO`, accessibility service, VPN, cookie import or account credentials are required. App-owned output URIs remain readable without requesting permission to the entire media library. A bounded partial wake lock covers an active transfer.

## Limits and maintenance

- Extractor site support changes. No guarantee is made for every URL on YouTube, TikTok, Facebook, Instagram, Snapchat, X, Reddit, Pinterest, Twitch, Vimeo or any other service. Private, authenticated, DRM-protected and live streams are rejected or fail with a clear message; no DRM decryption is attempted. NewPipe fallback deliberately supports only progressive streams.
- Native FFmpeg/Python make the APK large. Four ABIs are configured for development; production can use ABI splits. Verify native-library 16 KB page-size compatibility on applicable devices before release.
- Transfers plus merged output plus the public copy can require several times the final file size. Cancel removes private partial data. Failed and paused jobs retain it for retry. Uninstall removes private history/partials, but published files remain.
- Source resolution/format IDs can change between inspection and download. If the selected format disappears, inspect the link again and choose an available format.
- History is local only and does not import existing Gallery items. Removing or moving a file externally leaves a history entry; the player reports that it cannot open the file.
- The queue's small atomic JSON store is suitable for this project. A larger production library would benefit from Room, pagination and more extensive migration/error recovery.

## Official references

- [youtubedl-android documentation and dependencies](https://github.com/yausername/youtubedl-android)
- [Pinned extractor wrapper API](https://github.com/yausername/youtubedl-android/blob/0.18.1/library/src/main/java/com/yausername/youtubedl_android/YoutubeDL.kt)
- [NewPipeExtractor](https://github.com/TeamNewPipe/NewPipeExtractor)
- [Android foreground service types](https://developer.android.com/develop/background-work/services/fgs/service-types)
- [Android shared media storage](https://developer.android.com/training/data-storage/shared/media)
- [Android clipboard restrictions](https://developer.android.com/about/versions/10/privacy/changes#clipboard-data)
