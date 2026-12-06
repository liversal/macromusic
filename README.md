# MacroMusic

Headless Android audio stream extractor designed for **MacroDroid** (`com.liversal.macromusic`).

MacroMusic has no visible user interface and does not appear in the app launcher. It receives an audio title or URL via Intent, resolves a playable stream URL with NewPipeExtractor, then either opens the stream directly in the requested player or broadcasts the result back to MacroDroid.

## Compatibility

- **Package / Application ID**: `com.liversal.macromusic`
- **Minimum SDK**: Android 8.0 (API 26)
- **Target / Compile SDK**: Android 14 (API 34)
- **JDK**: 17

## Incoming Intents

Invoke either as a **Broadcast** (`AudioExtractionReceiver`) or an **Activity** (`AudioExtractionActivity` with `Theme.NoDisplay` — recommended on Android 12–14 if background foreground-service restrictions apply).

### Extract Audio

- **Action**: `EXTRACT_AUDIO` or `com.liversal.macromusic.EXTRACT_AUDIO`
- **Extras (String)**:
  - `title` *(required)*: Song title to search, or a direct `http://` / `https://` URL.
  - `service` *(optional, default youtube)*: `youtube`, `soundcloud`, `bandcamp`, `peertube`, or `media.ccc.de`. For a direct URL, the service is detected automatically.
  - `player` *(optional)*: Package name of the target audio player (e.g. `org.videolan.vlc`).

## Outgoing Behavior

- If extraction succeeds and `player` is installed, MacroMusic launches the requested player directly and does not send a result broadcast.
- Otherwise (no player, player unavailable, or extraction failed), MacroMusic sends a broadcast with `FLAG_INCLUDE_STOPPED_PACKAGES`:
  - **Action**: `AUDIO_EXTRACTION_RESULT`
  - **Extras**:
    - `result`: `"success"` or `"fail"`
    - `link`: Direct HTTP audio URL on success, `""` on failure
    - `error`: `""` on success, the extraction or validation error on failure

## NewPipeExtractor version

The default NewPipeExtractor version is `v0.27.1`. It can be overridden for a manual GitHub Actions run using the optional `newpipe_version` input, or from Gradle using `-PnewpipeExtractorVersion=...`.

## GitHub Actions Release Signing

`.github/workflows/build.yml` compiles and signs `app-release.apk` automatically using the repository secrets:

- `SIGNING_KEY` (Base64-encoded `.jks` keystore)
- `ALIAS`
- `KEY_STORE_PASSWORD`
- `KEY_PASSWORD`
