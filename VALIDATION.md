# Validation record

## Completed in the authoring environment

- Inspected the pinned youtubedl-android execution/update/request APIs and the NewPipe request/response and stream APIs against official upstream sources.
- Confirmed HTTP 200 for the pinned youtubedl-android 0.18.1 and NewPipeExtractor v0.26.5 Maven POMs.
- Retrieved the official Gradle 8.11.1 wrapper; pinned the Gradle distribution SHA-256 published by Gradle.
- Compiled `LinkRules.kt` and `LinkRulesTest.kt` using Kotlin 2.1.20 outside Gradle and ran JUnit 4.13.2: **4 tests passed** (share-text parsing, rejecting non-web/credential-bearing URLs, exact YouTube host matching, and access-error classification). This does not compile the Android app.
- Reviewed the manifest, permission gates, scoped storage publication and foreground-service timeout handling against Android documentation.

## v2.3.1 changes (2026-12-20)

- Bug fix (user phone report): a vt.tiktok.com short link to a photo post showed yt-dlp's raw "Unsupported URL" error. Root cause: the v2.3 short-link rescue recovered the canonical /photo/ URL from the extractor error, but when reading the post page then failed, the raw error was rethrown — that branch had no sound-only fallback, unlike the direct /photo/ branch. Verified the exact link form: vt.tiktok.com/ZSGgJtCNU/ 301-redirects to www.tiktok.com/@user/photo/<id>?_r=1&_t=…. Fix: any TikTok-host link whose inspection fails with "Unsupported URL" (or returns audio-only) now resolves redirects with OkHttp to the canonical URL, searches the page for imagePost regardless of /photo/, and falls back to the sound-only preview via the canonical /video/ form; worst case is a clear Arabic message. The MP3 choice and slideshow audio fallback also use the canonical /video/ URL, never the short link. Blind "تحميل مباشر" on any TikTok link routes to slideshow assembly, falling back to a normal download when the canonical URL is not a photo post.
- UI: conversion moved from the Home card to a fifth bottom tab «تحويل» (الرئيسية/المتصفح/التحميلات/تحويل/الإعدادات) with its own screen listing conversion jobs; picker, progress, history and ad-then-enqueue behaviour unchanged.
- Unit tests: 42 total (was 38), all passing locally — new tests cover the exact vt.tiktok.com short-link form, its canonical /photo/ redirect target with share parameters, rescue triggering, and canonical candidate ordering.
- Not device-verified here: the user's phone test with his exact link is decisive.

## v2.3 changes (2026-12-20)

- TikTok photo posts (منشور صور) download as an MP4 slideshow. yt-dlp's TikTok extractor has no image-carousel support (verified against current yt-dlp behaviour: `/photo/` links fail with "Unsupported URL", the `/video/` form returns only the sound, short links redirect to `/photo/` and fail the same way). `Extractor` detects all three entry points, reads `imagePost.images[]` + music from the post page's `__UNIVERSAL_DATA_FOR_REHYDRATION__` JSON (depth-bounded search, so scope renames do not break it), downloads images + sound (OkHttp bound to the Wi-Fi network when Wi-Fi-only is on), and assembles the MP4 with the bundled FFmpeg: concat demuxer, equal share of the sound per image (3s each with no sound, silent AAC track), canvas from the first image (even, capped 1920). The ffmpeg wrapper module exposes no execute API (verified in the shipped v2.2 APK's dex: `FFmpeg` has only `init`), so the app runs `nativeLibraryDir/libffmpeg.so` directly with the same `LD_LIBRARY_PATH` `YoutubeDL.init` computes — the same binary/env yt-dlp already uses for merging and MP3 extraction on the device. Pause/cancel destroys the FFmpeg process via a per-job registry. If the page cannot be read, inspection falls back to the sound-only preview.
- Convert an on-device video to MP3: Home card «تحويل فيديو من الجهاز إلى صوت» → SAF picker (`video/*`, persistable read permission) → same queue/detail/history; file copied to staging, audio extracted with `libmp3lame -q:a 2`, published to Downloads. No-audio videos fail with a clear Arabic message. Wi-Fi-only does not gate conversion.
- Home platform chips and Downloads filter pills scroll horizontally (they clipped their last item on narrow screens).
- `MediaRules` (new, unit-tested): photo-post URL detection, /photo/→/video/ swap, photo URL recovery from extractor errors, per-image timing, canvas sizing, local title, FFmpeg stats parsing.
- Unit tests: 38 total (was 31), all passing locally.
- Not device-verified here: TikTok page fetch/parse against the live site, slideshow assembly, and local conversion all need the phone test. TikTok may serve a captcha page to some clients; the sound-only fallback covers that case.

## v2.2 changes (2026-11-25)

- arm64-v8a only (`abiFilters`): the release APK drops from ~207 MB to ~65 MB. ffmpeg + Python/yt-dlp were bundled 4× (once per ABI, ~190 MB total); now only the arm64 copy ships. 32-bit and x86 devices are no longer supported.
- UI redesign from the user's mockup (dark #0B0F14, mint accent #3DDC97): 4 bottom tabs (Home, Browser, Downloads, Settings); Home has platform chips (YouTube/TikTok/Instagram/Facebook open the in-app browser), a clipboard card, and an active-download card; quality sheet is a radio list with a video/MP3 switch, "recommended" mark and estimated sizes; new download detail screen with progress ring, speed, ETA, stage pills (تحليل/تحميل/دمج/حفظ), pause/cancel and next-in-queue; Downloads has search and an audio filter. All meta/explanatory texts removed from the UI (no Firebase/ads/tool mentions, no footer).
- Unit tests: 31 total, all passing locally.

## v2.1 changes (2026-11-25)

- Firebase Analytics + Crashlytics (BOM 34.2.0: analytics 23.0.0, crashlytics 20.0.1). Auto events (users, sessions, retention, screens) plus custom events: download_started / download_completed / download_failed (platform, quality, format — never URLs or titles), link_inspected, browser_opened, extractor_updated, file_shared. Failed downloads are also recorded as non-fatal Crashlytics errors. Collection can be switched off in Settings (default on). BOM 35.2.0 was NOT usable: its analytics 24.0.0 needs Kotlin 2.4 metadata while the project is on Kotlin 2.1.20 (verified by compiling a probe with the local kotlinc 2.1.20).
- Unit tests: 31 total, all passing locally.

## v2.0 changes (2026-11-25)

- Package renamed to **com.kbox.localdrop** (applicationId). This is a new app identity: it does NOT update over the 1.9 install (app.localdrop) — uninstall the old app first. Same release keystore, so future 2.x updates install normally. Update the package name in the AdMob app settings too.
- AdMob interstitial after every download tap (AdMob SDK 25.5.0): App ID in the manifest, ad unit in `AdsManager`. The download always starts — if no ad is loaded or one was shown in the last 90 seconds, it proceeds immediately. Content safety is set in AdMob (max content rating G + sensitive categories blocked).
- Unit tests: 31 total, all passing locally.

## v1.9 changes (2026-11-24)

- Root cause of the CNN "No downloadable formats" report: the latest yt-dlp (2026.11.23) extracts the CNN Arabic article fine (one mp4 format), but the phone's bundled extractor was older and the app never retried with a fresh one — it only showed the error. `Extractor.inspect()` now updates the extractor and retries once automatically when no formats are found (`LinkRules.needsExtractorRefresh`).
- `FormatRules` (new, unit-tested): HLS/DASH-only formats with a `manifest_url` or `fragments` list count as downloadable; the old filter required a direct https `url` and dropped them.
- Error sheet offers a blind "تحميل مباشر بأفضل جودة" download (`-f best`, no preview) when inspection fails.
- In-app browser detection now covers news sites (CNN, Al Jazeera, BBC, France 24, Sky News Arabia, Al Arabiya, Al Hadath, Euronews, RT) in addition to the previous platforms.
- Release signing: permanent keystore (alias `localdrop`, RSA 2048, valid to 2051-11-18, SHA-256 `96:E2:B7:27:...:46:E7`); encrypted `android/release.keystore.enc` in the repo, decrypted in CI from the `KEYSTORE_PASSPHRASE` secret; `signingConfigs.release` in `app/build.gradle.kts` reads `KEYSTORE_FILE` / `KEYSTORE_PASSWORD` / `KEY_ALIAS` / `KEY_PASSWORD` from the environment. Plaintext keystore is git-ignored and kept only in the owner's backup.
- Unit tests: 31 total (was 26), all passing locally. `FormatRules` works on plain `FormatEntry` data — no org.json in tests, so no android.jar stub problem.
- CI lesson (2026-11-24): two runs failed at "Run unit tests" with Maven Central HTTP 429 (rate limit) while resolving the Gradle classpath — no test ever ran, no compile error. Fix: `actions/cache` for Gradle caches + retry loop (up to 3 attempts, 60s apart) around each Gradle invocation in `.github/workflows/build-apk.yml`; `--stacktrace` dropped (22k-line logs hid the real error).

## v1.8 changes (2026-11-24)

- `LinkRules` now recognises 30+ platforms, normalises short links, strips tracking parameters, detects playlists and direct media files, and names the platform in error messages. New unit tests cover platform names, suffix spoofing, normalisation, bare domains, batch extraction, playlist/direct detection and platform-aware errors.
- `Extractor` short-circuits direct media links, unwraps playlist JSON to its first video, synthesises a format for single-URL sources, and retries fragments up to 10 times.
- Quality sheet offers 2160p/1440p/1080p/720p/480p + MP3; settings offer a 1440p cap.
- Batch paste (one link per line) queues each link with the default quality.
- History: delete single finished/failed/cancelled entries, clear all finished entries, share a completed file.
- In-app browser video detection covers X, Reddit, Pinterest, Twitch, Dailymotion, SoundCloud, Threads, Telegram, Bilibili and Rumble in addition to the previous platforms.
- NewPipeExtractor upgraded v0.26.5 → v0.27.1 (JitPack POM verified 200). youtubedl-android stays at 0.18.1, the latest release; yt-dlp itself updates nightly on-device to the latest release.
- CI now runs `:app:testDebugUnitTest` before building the debug APK.

## Not yet verified

Android compilation, Android Lint, emulator/device execution, extractor site behavior, foreground process termination, stream merging, MediaStore visibility and actual downloads have not been run here. The machine has Java 8 and no Android SDK. A source review is not evidence that the app builds or works on a device.

## Build checks

Run with JDK 17 and SDK 35:

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
```

## Device acceptance checklist

Use your own media or authorized public samples. Cover API 26/28, 29, 33, 34 and 35; arm64 hardware and x86_64 emulator. Include a device using 16 KB memory pages if targeting it.

1. Share a URL with caption text from a browser; verify thumbnail/title/duration and actual format choices. Repeat with each desired source app because share payloads vary.
2. Download a progressive video; play locally after turning networking off. Confirm Movies/LocalDrop visibility in Gallery and Downloads/LocalDrop visibility in Files.
3. Download separate video/audio streams; confirm both tracks exist and play in the merged result. Test original audio and MP3 conversion.
4. Pause near startup, mid-transfer and while processing. Resume, verify preserved partial data when the source supports ranges, and confirm there is one completed public file.
5. Cancel the active job and a waiting job. Confirm canceled private staging files are removed and later queue entries progress. Repeat rapid Pause/Resume/Cancel taps.
6. Queue three items, background the app, turn the screen off, then inspect notification progress and controls. Deny notification permission and confirm in-app controls still work.
7. Kill the app process during download and during MediaStore publication; reopen and resume. Confirm interrupted rows are paused, incomplete public entries are cleaned on retry, and the final URI plays.
8. Deny/regrant legacy storage permission on API 26–28. Deny notification permission on API 33+. Verify actionable errors without broad media-read permission prompts.
9. Enable Wi-Fi only; start with cellular active, then with Wi-Fi active, then disconnect Wi-Fi mid-transfer. Confirm pause and no cellular media transfer. Reconnect and manually resume.
10. Update the extractor while idle, offline and while downloading; verify serial execution and visible failure/success states.
11. Exercise YouTube fallback with a test build that forces a non-access yt-dlp extraction failure. Verify fresh signed URLs on resume and actual audio/video merging.
12. Test private/login-required/unsupported/DRM/live links, low storage, expired formats and external deletion of a saved file.
13. Copy a link while LocalDrop is foregrounded; verify the offer. Background LocalDrop and verify it does not read the clipboard or start a download.
14. On API 35, use Android's foreground-service timeout testing controls and verify the app stops promptly and leaves work resumable.
