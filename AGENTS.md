# AGENTS.md — SayaGyi developer & AI-assistant handoff notes

Read this first if you are an AI assistant (or a new developer) asked to change SayaGyi.
`README.md` is the user-facing doc (mostly Myanmar); this file is the working map.

## What this app is

SayaGyi ("Myanmar voice studio") — a **fully offline** Android app, package `app.sayagyi.voice`, minSdk 29, targetSdk 34, arm64-v8a only.
No Gradle: the APK is assembled by hand with `aapt2 → javac → d8 → zip → zipalign → apksigner` (see `build.sh`).

Three tabs, all on-device CPU, no API keys:

| Tab | Engine | Notes |
|---|---|---|
| TTS (`စာသားဖတ်ပြ`) | Nara Mini v1 (Kokoro-82M) ONNX via onnxruntime-android | 4 voices: `shoon`, `thazin`, `ko-banyar`, `htet-myat` (≈181 MB each, downloaded at runtime) |
| STT (`အသံမှတ်သား`) | whisper.cpp via JNI `libsayagyiwhisper.so` | GGUF `ggml-small-q5_1.bin` recommended (≈190 MB) |
| Clone (`ငါ့အသံ`) | `VoiceClone.java` — pure DSP (F0 + spectral centroid → pitch/brightness/speed) | **not** a neural speaker clone; see README for the honest limits |
| VIP voices (24) | `VipEngine.java` — Nara base + OpenVoice V2 converter ONNX (bundled, 32 MB) | picker section "VIP အသံများ"; needs the base Nara voice (`shoon` or `ko-banyar`) installed |

## Repo layout

```
app/
  AndroidManifest.xml
  res/                          icons, theme, strings
  src/app/sayagyi/voice/
    MainActivity.java           WebView host + @JavascriptInterface bridge + model downloader + audio IO (1458 lines)
    TtsEngine.java              ONNX session, chunked token → PCM (Nara Mini v1)
    VipEngine.java              OpenVoice V2 tone-colour converter (VIP voices, v1.3): STFT + ref_encoder + converter
    NativeEngine.java           JNI declarations (native whisper + PCM helpers)
    VoiceClone.java             recording analysis, profile, resample/WSOLA/shelf DSP
    LocalServer.java            loopback HTTP server (serves assets/www + models to the WebView)
  jni/sayagyi_whisper.cpp       whisper.cpp bridge (symbols renamed to Java_app_sayagyi_voice_NativeEngine_)
  jniLibs/arm64-v8a/*.so        prebuilt libs (onnxruntime, onnxruntime4j_jni, c++_shared, libsayagyiwhisper)
  assets/vip/                   bundled VIP engine: converter.onnx (31 MB), ref_encoder.onnx (0.8 MB), profiles.json (24 voices)
  assets/www/
    index.html  style.css  app.js   ← the whole UI (Saya Soft theme, vanilla JS, no framework)
    tts/dist/sagapyaw.mjs           SagaPyaw Myanmar G2P front-end (runs inside the WebView)
    tts/web/engine.html             G2P worker page
libs/ort-classes.jar            onnxruntime Java API (packaged into dex)
design/                         UI concept mockups (a–d *.html + ui-*.png, gallery index.html) — concept 3 is applied
tools/                          icon generator (make_icon.py, icon_master.png)
build.sh                        APK build (DEBUGGABLE=1 → SayaGyi-1.0.0-test.apk with run-as access)
build-native.sh                 rebuilds libsayagyiwhisper.so (needs whisper.cpp static libs; set WORK=…)
sayagyi.keystore                test signing key (pass `sayagyi2026`, alias `sayagyi`) — keep it so updates install over old builds
screenshot-*.png                device screenshots referenced by README
```

Models are **not** in the repo. They are downloaded on demand from Hugging Face (base URL in `MainActivity.java`, ~line 358) into the app's files dir and served through `LocalServer`.

## Build

```bash
./build.sh                 # → SayaGyi-1.0.0.apk (release, signed with sayagyi.keystore)
DEBUGGABLE=1 ./build.sh    # → SayaGyi-1.0.0-test.apk (android:debuggable=true, adb run-as works)
```

Requirements (paths can be overridden by env vars in `build.sh`):
JDK 17 at `~/.mhtjdk/jdk-17.0.21.1+2/Contents/Home` (`JAVA_HOME`), Android SDK build-tools 36.0.0 (`BUILD_TOOLS`),
`platforms/android-36/android.jar` (`ANDROID_JAR`). `build-native.sh` additionally needs NDK 27.1.12297006 and a built whisper.cpp tree (`WORK`).

Version bumps: `VERSION_NAME` / `VERSION_CODE` in `build.sh` and `versionName` / `versionCode` in `app/AndroidManifest.xml`.

## Run & test

```bash
emulator -avd a365 -no-window -no-audio -no-snapshot -gpu swiftshader_indirect &
adb install -r SayaGyi-1.0.0.apk
adb shell am start -n app.sayagyi.voice/.MainActivity
adb exec-out screencap -p > shot.png
```

- UI can be previewed in desktop Chrome without a device: copy `app/assets/www` somewhere, stub `window.SayaBridge` (`getConfig`, `listModels`, `listClones`, `getActiveClone`, `speakWithVoice`, `speakClone`, `stopSpeak`, `saveConfig`, …) and dispatch `window.Saya.onEvent({type:'tts', state:'done'})` to finish playback states. This is how the screenshots/mockups were checked.
- On-device debugging: `DEBUGGABLE=1 ./build.sh`, then `adb forward tcp:9222 localabstract:webview_devtools_remote_<pid>` and drive the page over CDP. Debug builds also expose `clonePcm(path)`, `asrPcm(path)`, `ttsRenderToFile(text, path)` test hooks.
- TTS runs in chunks of ~30 tokens; on a slow emulator one chunk can take several seconds — that is CPU speed, not a hang.

## Architecture (UI ↔ native)

```
WebView (assets/www/app.js)
   │  window.SayaBridge.<method>(...)      @JavascriptInterface in MainActivity
   ▼
MainActivity  ── LocalServer (http://127.0.0.1:<port>/…) serves www + models
   ├─ TtsEngine (ONNX)      speakWithVoice / speakClone / stopSpeak / unloadTts
   ├─ NativeEngine (JNI)    whisper ASR, resample, clone PCM
   └─ VoiceClone (DSP)      cloneStart/cloneStop/cloneBuild → profiles in files dir
   ▲
   └─ events pushed back:  window.Saya.onEvent({type:'tts'|'asr'|'clone'|'download', ...})
```

Bridge methods (see `MainActivity.java`, all `@JavascriptInterface`):
`ping, deviceInfo, getConfig, saveConfig, listModels, downloadModel, cancelDownload, deleteModel, startListening, stopListening, cancelListening, cloneStart, cloneStop, cloneCancel, cloneBuild, listClones, saveClone, deleteClone, setActiveClone, getActiveClone, listVipVoices, speakClone, speak, speakWithVoice, previewSpeak, warmPreview, warmupTts, exportSpeech, stopSpeak, unloadTts, g2pResult, ttsEvent, clonePcm, asrPcm, ttsRenderToFile`.

`ttsVoice` config value is either a Nara id (`shoon|thazin|ko-banyar|htet-myat`) or a VIP id (`vip-…`). `ttsSpeak()` / `ttsRenderToFile()` detect `vip-`, extract `assets/vip/*` to `filesDir/vip` once (`ensureVipAssets`), load `VipEngine`, speak with the profile's `baseVoice`, then run every chunk through `VipEngine.convert()` (24 kHz → 22.05 kHz) before writing to AudioTrack at 22050 Hz. `listVipVoices()` returns `[{id, baseVoice, refSeconds}]` from `assets/vip/profiles.json`.

**Latency / warming (v1.4)** — everything audio-related runs on the single-thread `ttsExec`; a `volatile long userStamp` is bumped by every user audio action (`speak*`, `previewSpeak`, `exportSpeech`, `stopSpeak`, `unloadTts`), and queued tasks / background warmers capture it and bail out if it changed (so a tap always wins over background work). `ttsBusy` marks the executor as occupied.
- `warmupTts(voice)` (called from `warmCurrent()` at boot and after confirming a voice) loads the VIP engine + base Nara model and runs one short silent synthesis (`"မင်္ဂလာပါ။"`) so ONNX Runtime's first-run init is paid in the background.
- `previewSpeak(key, text, voice, profileJson)` plays `filesDir/preview/<key>.pcm` (+ `.sr`) instantly when cached; otherwise it synthesises like a normal speak and writes the cache. Cache keys: `base:<voiceId>` (Nara or VIP), `clone:<id>:<semi>:<bright>:<speed>` (see `clonePreviewKey()` in app.js). `warmPreview(...)` renders the same cache silently (no playback, no events); opening the picker warms installed base voices + clones, and `warmVipEngine()` loads the VIP engine once. `stopSpeak()` aborts cached playback too.
- `synthToCache(...)` is the shared synth path (base / VIP / clone); `newTrack()` uses a 6 s stream buffer so chunk N+1 is synthesised while chunk N is still playing.
- `engine.html` `splitFirstSentence()` keeps the first sentence of a text as its own chunk (faster first audio; `planSentenceChunks` otherwise merges a short first sentence into the next one).
- `exportSpeech(text, voice, profileJson, label)` renders the full text at the native rate (24 kHz base/clone, 22.05 kHz VIP, gaps between chunks) into a 16-bit mono WAV and inserts it into MediaStore `Download/SayaGyi/SayaGyi_<label>_<timestamp>.wav`. Events: `tts` `exporting` (`msg` = `0`, `loading`, `i/n`) → `exported` (`msg` = `Download/SayaGyi/…`), or `error`. No `idle` after `exported` (the UI keeps the saved path in the status line).

UI state lives in `app.js`:
- `VOICES` (id, name, tag, desc, grad, letter), `CLONE_GRAD`, `config` (`ttsVoice`, …), `clones[]`, `activeClone`
- `selectTab(name)` switches `tts|stt|clone` (bottom floating nav `#tabs`, styled as concept 3's `.nav`); `openVoicePicker()` / `renderVoiceList()` / `confirmVoicePick()` drive the voice sheet (sections: base Nara, VIP 24, clones, "add new")
- `VIP_NAMES` / `vipInfo()` / `voiceInfo()` resolve both Nara and VIP ids; VIP rows have a `VIP` badge and require the base voice model to be installed
- STT is **hold-to-record**: `pointerdown` on `#btnMic` → `startListening()`, `pointerup`/`pointercancel` → `stopListening()` (no silence auto-stop while holding; 9 s no-speech cap, 28 s max). Native resets `asrStop/asrCancel` synchronously in `startListening()`.
- Preview: `PREVIEW_TEXT = 'ဒီအသံကို နားထောင်ကြည့်ပါ။'`, `togglePreview(key, fn)` → `stopPreview()`, pills `.vprev` (`data-key="base:<id>"` / `"clone:<id>"`), auto-reset on `onTts` `done/error/unloaded` or `idle` after 900 ms. Preview must never change the row selection. Pills call `B.previewSpeak(cacheKey, PREVIEW_TEXT, voiceId, profileJson)`; cached playback emits `playing` → `done` → `idle` like a normal speak.
- Download: `#btnDownload` on the TTS page calls `B.exportSpeech(text, voice, profileJson, label)`; `exporting` / `exported` states are handled in `onTts`, and `setExporting()` disables the button while rendering.

## Where to change what

| Want to change | Edit |
|---|---|
| Layout / new screen element | `app/assets/www/index.html` (+ `style.css`, wire ids in `app.js`) |
| Theme colours, radii, shadows | `app/assets/www/style.css` (`:root` vars at top; Saya Soft = lavender pastel, violet `#6C5CE7 → #9B7BFF` accents) |
| Voice list labels / presets shown in UI | `VOICES` in `app.js` (must match model ids in `MainActivity.listModels`) |
| VIP voice names / engine | `VIP_NAMES` in `app.js`; `VipEngine.java`; `assets/vip/*` (profiles.json from MHT Movie Recap Studio `cpu-vip`) |
| ASR model list / language | `catalog()` in `MainActivity.java`; `#selLang` in `app.js` (`asrLang`: `my` default, `en`, `auto`) |
| Preview cache / warm-up behaviour | `previewSpeak` / `warmPreview` / `warmupTts` / `playPreviewCache` in `MainActivity.java`; `warmCurrent()` / `warmPickerPreviews()` / `warmVipEngine()` in `app.js`; `filesDir/preview/` (delete the dir to reset caches) |
| Audio export (WAV path, name, format) | `exportInternal()` / `saveToDownloads()` / `wavBytes()` in `MainActivity.java`; `#btnDownload` in `index.html` + `app.js` |
| Text chunking / first-sentence split | `engine.html` (`buildChunks`, `splitFirstSentence`), `planChunks` in `sagapyaw.mjs` |
| TTS chunking, sampling, speed | `TtsEngine.java` |
| Clone DSP (pitch, WSOLA, EQ) | `VoiceClone.java` |
| STT options / model URLs | `MainActivity.java` (model table), `sayagyi_whisper.cpp` |
| Android permissions, label, icon | `AndroidManifest.xml`, `res/`, `tools/make_icon.py` |
| Design concepts | `design/*.html`, re-render PNGs with headless Chrome, update `design/index.html` |

## Conventions

- UI text is **Myanmar** (with a few English labels); keep new strings short — buttons are 10–13 px and must not wrap (`white-space:nowrap` on `.btn`).
- No frameworks, no npm, no Gradle — keep `build.sh` self-contained and the UI plain HTML/CSS/JS.
- `app.js` uses a single `B = window.SayaBridge` handle and a tiny `$()` helper; DOM ids are camelCase.
- Keep minSdk 29; native code must stay arm64-v8a (32-bit devices are not supported).
- Never commit model weights or `build/` (see `.gitignore`). APKs go to GitHub Releases, not the repo tree.
- Update `README.md` (changelog sections at the bottom, newest last) and this file when behaviour changes.

## Known limitations / good next steps

- Voice clone is DSP-only (pitch/brightness/speed), not identity cloning. A real clone needs a zero-shot model with ONNX export (e.g. ZipVoice / OpenVoice) — Nara Mini v1 has no speaker encoder.
- VoxCPM2 (Apache-2.0, supports Burmese) is 2B params / ~8 GB VRAM and has no Android build → not usable on-device here. HF Burmese ports are 2.7–7.6 GB and unlicensed.
- Only 4 Nara TTS voices + 24 VIP profiles (OpenVoice V2 tone conversion, MIT — attribution in README; VIP voices are named after people, check consent before public distribution).
- STT: Whisper small q5_1 transcribes Burmese speech **into Devanagari script** (phonetic), not Myanmar script; an initial Myanmar prompt did not fix it and large-v3-turbo q5_0 produced garbage on this whisper.cpp build. A proper Myanmar ASR model / full large-v3 is the real fix. `asrPcm(path)` (raw PCM16 16 kHz) and `ttsRenderToFile(text, path)` are the test hooks.
- Models must be downloaded once (Hugging Face reachable); everything after that works offline.
