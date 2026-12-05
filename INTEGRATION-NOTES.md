# YTXTube → YMusicV4 integration notes

This update integrates the requested playback protections and SponsorBlock behavior into the existing YMusicV4 architecture rather than copying Android-only classes verbatim.

## 1. Project structure findings

- `ytx-main-v2` is an Android application. Its PO Token implementation is based on Android `WebView` + `CookieManager` + NewPipe's `PoTokenProvider` (`app/src/main/java/com/tensei/ytxtube/potoken/`, `YtxPoTokenProvider.kt`, and `app/src/main/assets/po_token.html`). Its SponsorBlock client calls `sponsor.ajay.app` directly using OkHttp and stores preferences in Android `SharedPreferences` (`SponsorBlock.kt`).
- YMusicV4 is Kotlin Multiplatform. YouTube player/stream logic lives in the JS engine (`engine-js`), shared playback preferences and player config live in `settings`/`player`, and the common Compose settings/player UI lives in `commonUi`.
- YMusicV4 already had a BotGuard WAA/content-PO minter (`engine-js/src/logic/player/pot.ts`), a player bootstrap that installs the token bridge (`boot.ts`), and an SABR stream hook (`engine-js/src/logic/yt/sabr_abr.ts`). It also already had SponsorBlock service/cache/whitelist/player-coordinator plumbing. The YTXTube NewPipe `PoTokenProvider` cannot be dropped into that engine without adding a second extractor/player stack, so the existing YMusic BotGuard pipeline is retained and given a real setting gate.

## 2. PO Token / BotGuard

- Added `playback.poToken` (default: on) to `AppSettings`.
- The preference is pushed through `PlaybackConfig` and `MsePlayer` emits the existing `settings_changed` event when it changes.
- The JS player loads the preference before player setup and listens for changes while running.
- When disabled, shared Owl PO minting, caption/player mint access, SABR remint-token reuse, and the public mint/remint helper paths return no token / a disabled result. BotGuard's existing session/minter setup remains in place so the current YMusic engine lifecycle is not replaced by an incompatible NewPipe WebView stack.

## 3. SponsorBlock

- Added `DirectSponsorBlockApi`, porting the YTXTube API pattern: SHA-256 video-id prefix lookup at `https://sponsor.ajay.app/api/skipSegments/<prefix>` with `categories` and `actionType=skip` query parameters.
- The direct client is injected from Android, desktop, and iOS composition roots using each shell's existing shared `KmpHttpClient`.
- YMusic's existing `SponsorBlockService`, six-minute cache, database-backed cache, per-video whitelist and player coordinator are preserved.
- Added persisted category selection. Supported categories: `sponsor`, `selfpromo`, `interaction`, `intro`, `outro`, `preview`, `music_offtopic`, and `filler`. The initial selection is `sponsor`, matching the conservative automatic-skip default in YTXTube; the user can turn on additional categories in Settings. Selected categories are filtered before being armed in the player.
- The YMusic player currently exposes automatic skip segments, not the full YTXTube per-category `Button`/`Mark` presentation model. This integration maps selected categories to YMusic's existing auto-skip model; it does not introduce a separate overlay/marking UI.

## 4. Changed files

- `.github/workflows/build.yml` — Android CI/release workflow; builds FFmpeg packs for all four Android ABIs, then builds and uploads split release APKs.
- `settings/src/commonMain/kotlin/io/ymusic/settings/AppSettings.kt` — PO Token setting, SponsorBlock category setting, and default handling for string-set settings.
- `player/src/commonMain/kotlin/io/ymusic/player/PlaybackStatus.kt` — `PlaybackConfig.poTokenEnabled`.
- `player/src/commonMain/kotlin/io/ymusic/player/Player.kt` — PO Token setting setter.
- `player/src/commonMain/kotlin/io/ymusic/player/PlayerImpl.kt` — applies PO Token preference to playback config.
- `player/src/commonMain/kotlin/io/ymusic/player/mse/MsePlayer.kt` — notifies the JS player about live setting changes.
- `engine-js/src/logic/player/po_token_setting.ts` — reads and observes the PO Token setting.
- `engine-js/src/logic/player/pot.ts` — enables/disables reminted PO token access.
- `engine-js/src/logic/player/boot.ts` — gates Shared Owl, content token minting and download mint helpers.
- `commonUi/build.gradle.kts` — adds the common Okio dependency used for video-id SHA-256 hashing.
- `commonUi/src/commonMain/kotlin/io/ymusic/ui/AppGraph.kt` — binds PO Token preference to the player.
- `commonUi/src/commonMain/kotlin/io/ymusic/ui/SettingsScreen.kt` — PO Token switch and SponsorBlock category switches.
- `commonUi/src/commonMain/kotlin/io/ymusic/ui/sponsorblock/SponsorBlockApi.kt` — direct SponsorBlock API implementation.
- `commonUi/src/commonMain/kotlin/io/ymusic/ui/sponsorblock/SponsorBlockCoordinator.kt` — filters active categories before player skip registration.
- `commonUi/src/commonMain/composeResources/values/strings.xml` and `values-in/strings.xml` — English and Indonesian setting/category labels.
- `androidApp/src/main/kotlin/io/ymusic/android/YMusicApplication.kt` — injects the direct SponsorBlock API.
- `desktopApp/src/jvmMain/kotlin/io/ymusic/desktop/Main.kt` — injects the direct SponsorBlock API.
- `iosAppKotlin/src/iosMain/kotlin/io/ymusic/ios/MainViewController.kt` — injects the direct SponsorBlock API.

## 5. Build workflow details

The workflow uses the versions already declared by the repository:

- Gradle wrapper: 9.4.1 (`gradle/wrapper/gradle-wrapper.properties`)
- JDK: Temurin 21
- Node.js: 22 (the JS engine's TypeScript/esbuild/Closure pipeline)
- Android compile SDK: 36
- Android NDK: 28.2.13676358
- FFmpeg build source: `ymusic-io/ffmpeg-build` pinned to the same commit used by the repository's existing release workflow

It runs:

```bash
./gradlew --no-daemon -Pproduction=true \
  :androidApp:assembleRelease \
  :engine-js:closureJs \
  :engine-js:closurePlayerJs
```

The release APKs are uploaded as a workflow artifact. Tags beginning `release-` or `prerelease-` also publish the APKs to a GitHub Release. Without repository signing secrets, the project falls back to its configured debug signing for the release variant, as described in the existing Gradle configuration.

## 6. Validation status

- TypeScript type-check: passed (`tsc --noEmit -p .` from `engine-js`).
- English and Indonesian string XML: parsed successfully; added resource keys are unique.
- `build.yml`: YAML parser validation passed.
- Full Gradle/Kotlin/Android compilation could not be run in this environment: the Gradle wrapper distribution was not cached and the runner could not resolve `services.gradle.org` (network unavailable). Run the workflow on GitHub Actions to perform the full build against the project's required FFmpeg/Android toolchains.
