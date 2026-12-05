# MacroMusic

Headless Android audio stream extractor designed for **MacroDroid** (`com.liversal.macromusic`).

MacroMusic has no visible user interface and does not appear in the app launcher. It receives an audio title or URL via Intent, resolves the direct HTTP audio stream URL using `youtubedl-android` inside a `dataSync` foreground service, and either opens the stream directly in the requested player or broadcasts the result back to MacroDroid.

## Compatibility

- **Package / Application ID**: `com.liversal.macromusic`
- **Minimum SDK**: Android 8.0 (API 26)
- **Target / Compile SDK**: Android 14 (API 34)
- **ABIs**: `armeabi-v7a`, `arm64-v8a`

## Incoming Intents

Invoke either as a **Broadcast** (`AudioExtractionReceiver`) or an **Activity** (`AudioExtractionActivity` with `Theme.NoDisplay` — recommended on Android 12–14 if background foreground-service restrictions apply):

### 1. Extract Audio
- **Action**: `EXTRACT_AUDIO` (or `com.liversal.macromusic.EXTRACT_AUDIO`)
- **Extras (`String`)**:
  - `title` *(required)*: Song title to search, or a direct `http://` / `https://` URL.
  - `service` *(optional, default `youtube`)*: `youtube`, `soundcloud`, `bilibili`, `nicovideo`, or a valid `yt-dlp` `*search` prefix.
  - `player` *(optional)*: Package name of the target audio player (e.g. `org.videolan.vlc`).

### 2. Update yt-dlp
- **Action**: `com.liversal.macromusic.UPDATE_YTDLP`
- Runs `YoutubeDL.getInstance().updateYoutubeDL(context, YoutubeDL.UpdateChannel.STABLE)` inside the foreground service and broadcasts `com.liversal.macromusic.UPDATE_YTDLP_RESULT` with `result`, `status`, and `error`.

## Outgoing Behavior

- If extraction succeeds **and** `player` is installed and can handle `ACTION_VIEW` with MIME `audio/*`, MacroMusic launches the player directly with `FLAG_ACTIVITY_NEW_TASK` and does **not** send a broadcast.
- Otherwise (no `player`, player unavailable, or extraction failed), MacroMusic sends a broadcast with `FLAG_INCLUDE_STOPPED_PACKAGES`:
  - **Action**: `AUDIO_EXTRACTION_RESULT`
  - **Extras**:
    - `result`: `"success"` or `"fail"`
    - `link`: Direct HTTP audio URL on success, `""` on failure
    - `error`: `""` on success, exact error message on failure

## GitHub Actions Release Signing

`.github/workflows/build.yml` compiles and signs `app-release.apk` automatically using the repository secrets:

- `SIGNING_KEY` (Base64-encoded `.jks` keystore)
- `ALIAS`
- `KEY_STORE_PASSWORD`
- `KEY_PASSWORD`
