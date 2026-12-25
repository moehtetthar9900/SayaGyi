# SayaGyi — မြန်မာအသံ စတူဒီယို (Android, လုံးဝ Offline)

API မလို၊ အကောင့်မလို၊ အင်တာနက်မလိုဘဲ ဖုန်းပေါ်မှာတင် အလုပ်လုပ်တဲ့ အသံအက်ပ်။
မော်ဒယ်များကို တစ်ခါသာ ဒေါင်းလုဒ်လုပ်ပြီး ကျန်တာအားလုံး device CPU ပေါ်မှာ run သည်။

---

**English quick start** — Android 10+ (arm64-v8a), fully offline, no API keys.
Build: `./build.sh` (JDK 17 + Android SDK build-tools 36 + platform android-36; no Gradle).
Prebuilt APK: https://github.com/moehtetthar9900/SayaGyi/releases
Repo map, architecture, JS bridge methods and **AI-assistant handoff notes**: [`AGENTS.md`](AGENTS.md).

---

## လုပ်ဆောင်နိုင်ချက် ၃ မျိုး

| Tab | လုပ်ဆောင်ချက် | Engine |
|---|---|---|
| **စာသားဖတ်ပြ** (TTS) | မြန်မာ/အင်္ဂလိပ် စာသား → အသံ | Nara Mini v1 (Kokoro-82M) ONNX · onnxruntime-android |
| **အသံမှတ်သား** (STT) | မိုက်က ပြောတာ → စာသား | Whisper (whisper.cpp) · JNI |
| **ငါ့အသံ** (Voice Clone) | ကိုယ်ပိုင်အသံနမူနာနဲ့ အသံပုံစံ ဖန်တီးပြီး TTS ကို ထိုအသံဖြင့် ဖတ်ပြ | VoiceClone.java (pure DSP) |

## အသံများ (TTS)

Nara Mini v1 အသံ ၄ မျိုး — Shoon, Thazin (အမျိုးသမီး), Ko Banyar, Htet Myat (အမျိုးသား)။
တစ်သံလျှင် ≈ 181 MB (encoder.onnx + decoder.onnx + voice.json)။
မြန်မာ G2P (ဂဏန်းဖတ်ပုံ၊ အမည်ဖတ်ပုံ၊ syllable/toneme စည်းမျဉ်း) ကို SagaPyaw front-end
(`app/assets/www/tts/dist/sagapyaw.mjs`) က WebView ထဲမှာ run ပြီး token ids များကို native engine သို့ ပို့သည်။

## အသံမှတ်သား (STT)

Whisper Small q5_1 (190 MB) — မြန်မာအသံအတွက် အကြံပြု။ Base (60 MB) / Tiny (32 MB) လည်း ရသည်။
Whisper `large` မဟုတ်သလို မြန်မာစာ တိကျမှုက device/model ပေါ်မူတည်သည်။

## ငါ့အသံ (Voice Clone) — ဘယ်လိုလုပ်သလဲ

1. စာကြောင်းတစ်ကြောင်းကို ကိုယ်ပိုင်အသံနဲ့ ၈–၁၅ စက္ကန့် ဖတ်ပြီး မိုက်နဲ့ ဖမ်းသည်။
2. အက်ပ်က နမူနာအသံကို တိုင်းသည် — **F0 (အသံအနိမ့်အမြင့်)** နှင့် **spectral centroid (အသံအရောင်)**။
3. ရွေးထားတဲ့ Nara အသံနဲ့ စမ်းသပ်စာကြောင်း တစ်ကြောင်း ဖတ်ပြီး ထိုအသံရဲ့ F0/centroid ကို တိုင်းသည်။
4. ကွာခြားချက်ကို semitone (pitch) နှင့် dB (brightness) အဖြစ် တွက်ပြီး အသံပုံစံ (profile) အဖြစ် သိမ်းသည်။
5. ဖတ်ပြချိန်တွင် TTS output ကို profile အတိုင်း ပြန်ပြင်သည် —
   resample (pitch + formant shift) → WSOLA time-stretch (အရှည်ပြန်ညှိ) → high-shelf EQ (brightness)။

ချိန်ညှိနိုင်တာ — pitch ±7 semitones, brightness ±6 dB, speed 0.8–1.3×။

**ရိုးသားစွာ ပြောရရင်** — ဒါက neural speaker-embedding clone (အသံတူ အတိအကျ ပုံတူပွား) မဟုတ်ပါ။
DSP-based voice adaptation ဖြစ်ပြီး အသံအနိမ့်အမြင့်၊ အရောင်၊ အမြန်နှုန်းကို ချိန်ညှိပေးတာပါ။
Nara Mini v1 မှာ speaker encoder မပါ၊ အသံ ၄ ခုသာ ပါလာလို့ အတိအကျ clone လုပ်ဖို့
zero-shot cloning model (ဥပမာ ZipVoice/OpenVoice စတဲ့ ONNX export) ကို သီးသန့် ထည့်ရမည်။
လက်ရှိနည်းက အမျိုးသမီးအသံ preset ကို အမျိုးသားအသံနမူနာနဲ့ ချိန်ညှိရာမှာ ±7 semitone အထိသာ
ရွှေ့နိုင်သည် (ကျော်လွန်ရင် WSOLA artifact များလာသည်)။

## မော်ဒယ်များ (ဒေါင်းလုဒ်)

အက်ပ်ထဲက **⬇** ခလုတ် → မော်ဒယ်များ စာရင်း → တစ်ခုချင်း ဒေါင်းလုဒ် (Hugging Face မှ တိုက်ရိုက်၊
ပြတ်သွားလျှင် Range resume ဖြင့် ဆက်ဆွဲသည်)။ ဒေါင်းလုဒ်ပြီးနောက် အင်တာနက် မလိုတော့ပါ။

## Build

```bash
./build-native.sh   # librpay2whisper.so → libsayagyiwhisper.so (NDK 27, arm64-v8a)
./build.sh          # aapt2 → javac → d8 → zipalign → apksigner → SayaGyi-1.0.0.apk
DEBUGGABLE=1 ./build.sh   # test build (run-as ဖြင့် models ထည့်ရန်)
```

လိုအပ်ချက် — JDK 17 (`~/.mhtjdk`), Android SDK build-tools 36, platform android-36, NDK 27.1.12297006,
`work/whisper.cpp` + `work/build-whisper` static libs (build-native.sh အတွက်)။

## ဖိုင်တည်ဆောက်ပုံ

```
app/src/app/sayagyi/voice/
  MainActivity.java   WebView UI + TTS/STT/clone flow + model downloads + JS bridge (SayaBridge)
  TtsEngine.java      Nara Mini ONNX encoder/decoder runner (onnxruntime-android)
  VoiceClone.java     F0/centroid analysis + resample/WSOLA/shelf transform
  NativeEngine.java   whisper.cpp JNI (libsayagyiwhisper.so)
  LocalServer.java    loopback HTTP server for UI assets + models
app/assets/www/       index.html, style.css, app.js, tts/ (SagaPyaw front-end)
app/jni/              sayagyi_whisper.cpp (JNI bridge)
```

## စမ်းသပ်ပြီး (emulator, Android 16 / API 36, arm64)

- UI render + tab switching ✓
- TTS (shoon) — chunk synthesis 388–784 ms per chunk ✓
- STT (whisper small, en) — "Hello this is a test of the speech recognizer on the device." ✓
- Voice profile build — user F0 114.3 Hz vs preset 242.4 Hz → semitones −7.0, brightness +5.0 dB ✓
- speakClone (profile applied) — no errors, chunks rendered ✓
- Model download (asr-tiny 32 MB from HF) ✓
- VoiceClone DSP unit check (host) — F0 110.3/219.2 Hz detected, length preserved, peak 0.92 ✓

မစမ်းရသေးတာ — တကယ့်ဖုန်းပေါ်မှာ မိုက်နဲ့ တိုက်ရိုက်ဖမ်းတဲ့ clone flow နှင့် အသံအရည်အသွေး (emulator မိုက်က
အသံမရလို့ file-based test hook ဖြင့်သာ စမ်းထားသည်)။

## UI design concepts (`design/`)

လက်ရှိ UI အတွက် အသွင်အပြင် 4 မျိုး — screen 3 ခု (TTS / STT / My Voice) စီ ပြထားသည်။

| # | Concept | Look | Files |
|---|---------|------|-------|
| 1 | Aurora Glass | dark glass, gradient orb, floating nav | `design/ui-1-aurora.png` · `design/a-aurora.html` |
| 2 | Paper & Ink | light cream, serif Myanmar, vermilion accent | `design/ui-2-paper.png` · `design/b-paper.html` |
| 3 | Saya Soft | pastel lavender, pill nav, voice-picker sheet | `design/ui-3-soft.png` · `design/c-soft.html` — **app ထဲ ထည့်ပြီးသား** |
| 4 | Mandalay Lacquer | dark lacquer, gold hairlines, ornaments | `design/ui-4-lacquer.png` · `design/d-lacquer.html` |

Gallery: `design/index.html`. Mockup HTML များကို Chrome headless ဖြင့် PNG ရိုက်ထားသည်
(`--headless=new --disable-gpu --force-device-scale-factor=1.5 --window-size=1298,960`).
Concept တစ်ခုကို ရွေးပြီး `app/assets/www/index.html` + `style.css` ကို အစားထိုး၊ `app.js` ရဲ့ element id များကို ချိတ်ရုံသာ။

## v1.1 — Saya Soft UI + အသံရွေးသည့် sheet (applied)

`app/assets/www/` ကို concept 3 (Saya Soft) နဲ့ အစားထိုးပြီးပါပြီ — engine/JNI/Java ဘက် ဘာမှ မပြောင်းဘူး။

- **Theme** — lavender gradient background + blobs, white radius-26 cards, violet gradient pill tabs/buttons, gradient orb mic (recording = pink pulse), custom violet sliders, light bottom sheets (models/settings restyled).
- **အသံရွေးချယ်မှု အသစ်** — TTS tab က အသံ chip များအစား voice selector row တစ်ခု။ နှိပ်လိုက်ရင် `#sheetVoice` တက်လာတယ်:
  - `#voiceList` က scroll လုပ်ရတဲ့ စာရင်း (4 presets + saved clone profiles + “ငါ့အသံအသစ် ဖန်တီးမည်”) — scrollbar မြင်ရသည်။
  - row တစ်ခုနှိပ်လိုက်ရင် radio/check ရွှေ့ပြီး “အတည်ပြုမည်” ခလုတ် enable ဖြစ်တယ် (မရွှေ့ရင် “လက်ရှိအသံ ဖြစ်နေသည်” disabled)။
  - “ပယ်ဖျက်” / backdrop / ✕ → မပြောင်းဘဲ ပိတ်။ “အတည်ပြုမည်” → `ttsVoice` ကို saveConfig, clone ရွေးရင် `setActiveClone`; base voice ရွေးရင် active clone ကို ဖယ်တယ်။
  - မော်ဒယ် မထည့်ရသေးတဲ့ အသံကို နှိပ်ရင် toast + models sheet ဖွင့်ပြီး ဒေါင်းလုဒ်လုပ်ဖို့ လမ်းညွှန်တယ်။
- **Device test (emulator API 36, 412×842)** — picker ဖွင့်/scroll/ရွေး/အတည်ပြု ✓ · Shoon ပြန်ရွေး ✓ · TestVoice clone ပြန်ရွေး ✓ · TTS chunk 403–430 ms ✓ · speakClone chunk 404–416 ms ✓ · STT/Clone tab render ✓ · horizontal overflow မရှိ။

## အသံရှာဖွေမှု — VoxCPM နှင့် MHT Movie Recap (2026-12-24)

- **OpenBMB/VoxCPM (VoxCPM2)** — Apache-2.0, 2B params, ဘာသာစကား 30 (Burmese ပါ), Voice Design (စာသားဖြင့် အသံဖန်တီး) + reference audio ဖြင့် cloning, 48 kHz။ ဒါပေမယ့် **နာမည်ပေးထားတဲ့ preset အသံ မရှိဘူး**; inference က VRAM ~8 GB လိုတယ်။ On-device အတွက် llama.cpp-omni GGUF (CPU/Metal/CUDA) ရှိပေမယ့် Android build မရှိသေးဘူး။
- **HF ပေါ်က unofficial Burmese VoxCPM2 ports** (`zinooko/VoxCPM2-Burmese-TTS-ONNX` 7.6 GB, `...-FP16-Mobile` 5.1 GB, `...-mobile` 2.7 GB) — license မဖော်ပြထား၊ ဖုန်းအတွက် အရမ်းကြီးလွန်း → SayaGyi အတွက် မသင့်တော်။
- **itsmeminsithu/MyanVoice** — VoxCPM2 ကို Burmese narration အတွက် fine-tune လုပ်နေတဲ့ project; README အရ **trained weights မထွက်သေးဘူး** (text pipeline/configs ပဲ ရှိတယ်)။
- **MHT Movie Recap** — GitHub မှာ repo/code search (name, description, README, code) လုပ်ကြည့်တော့ **ဘာမှ မတွေ့ဘူး** (0 results); user `moehtetthar9900` ရဲ့ repo 14 ခုထဲမှာလည်း မပါ။ ဒါကြောင့် အဲဒီကနေ ရယူလို့ရမယ့် အသံဖိုင်/model မရှိပါ။ (နောက်မှ `gh repo list` နဲ့ ထပ်စစ်ရှာတော့ **private** repo `MHT-Movie-Recap-Studio` တစ်ခု ရှိကြောင်း တွေ့ရသည် — public search မှာ မပေါ်တာပါ။ လိုအပ်ရင် ထိုဟာထဲက အသံဖိုင်များကို စစ်ကြည့်နိုင်သည်။)
- **အခုသုံးလို့ရတာ** — Nara Mini v1 အသံ ၄ မျိုး (shoon/thazin/ko-banyar/htet-myat) + ကိုယ်ဖမ်းထားတဲ့ clone profiles (DSP-based)။ အသစ်ထပ်လိုချင်ရင် ဖုန်းပေါ်မှာ မလုပ်နိုင်ဘဲ PC/GPU ပေါ်မှာ VoxCPM2 နဲ့ reference wav ထုတ်ပြီး လုပ်ရမယ့် လမ်းကြောင်းပဲ ရှိတယ် — Nara က zero-shot cloning မလုပ်လို့ အဲဒီ wav ကို တိုက်ရိုက်ထည့်လို့ မရဘူး။

## v1.2 — row တစ်ခုစီအတွက် “နားထောင်ကြည့်” preview

- voice picker ရဲ့ row တစ်ခုစီ (installed base voices + clone profiles) မှာ **▶ နားထောင်ကြည့်** pill ရှိသည်။ နှိပ်ရင် `PREVIEW_TEXT = "ဒီအသံကို နားထောင်ကြည့်ပါ။"` ကို အဲဒီအသံနဲ့ ဖတ်ပြသည် — base voice ဆိုရင် `speakWithVoice(text, id)`, clone ဆိုရင် `speakClone(text, base, profile)` (active clone မဟုတ်လည်း အဲဒီ profile နဲ့ပဲ ဖတ်ပြသည်)။
- ဖတ်နေစဉ် pill က **■ ရပ်မည်** (violet fill + pulse) ဖြစ်လာပြီး ထပ်နှိပ်ရင် ရပ်သည်; ဖတ်ပြီးရင် TTS `done`/`idle` event နဲ့ အလိုအလျောက် ပြန်ပြောင်းသည်။
- preview နှိပ်ရုံနဲ့ row ရွေးမှု (radio) မပြောင်းဘူး; အခြား row ကို ရွေးလိုက်ရင် / sheet ပိတ်ရင် / အတည်ပြုရင် preview ရပ်သွားတယ်။ မော်ဒယ် မထည့်ရသေးတဲ့ row မှာ pill မပြဘူး။
- Device test (emulator API 36): Shoon preview ✓ (chunk 1 ခု) · TestVoice clone preview ✓ (chunk 2 ခု) · ထပ်နှိပ်၍ ရပ် ✓ (status cleared) · row ရွေးလျှင် preview ရပ် ✓ · label auto-reset ✓။ Screenshot: `screenshot-voice-picker-preview.png`.

## v1.3 — VIP အသံ engine (OpenVoice V2) · အောက်ခြေ nav bar · hold-to-record STT

**VIP အသံ ၂၄ ခု** — `MHT-Movie-Recap-Studio` (private) ထဲက CPU VIP engine ကို SayaGyi ထဲ ထည့်ထားသည်။
- Model ဖိုင်များ APK assets ထဲ bundle ထားသည် (`app/assets/vip/`): `converter.onnx` 31.2 MB (OpenVoice V2 tone-colour converter, INT8), `ref_encoder.onnx` 0.8 MB, `profiles.json` 124 KB (24 profiles × 256-float embedding)။ ပထမဆုံးအသုံးပြုချိန် `filesDir/vip/` သို့ copy လုပ်သည် (32 MB)။
- Pipeline (`VipEngine.java`): Nara base (Shoon 13 · Ko Banyar 11) → 24 kHz → 22.05 kHz resample → magnitude STFT (n_fft 1024, hop 256, pad 384) → `ref_encoder` (spec → 256-float speaker embedding) → `converter` (spec + noise + src_se + tgt_se → wav) → 22.05 kHz AudioTrack။ `cpu-vip/dsp.mjs` ကို Java port (FFT, xorshift32 Box-Muller noise seed 297 ပါ တူသည်)။
- Voice picker ထဲ "VIP အသံများ — OpenVoice V2 (24 ခု)" section (VIP badge, ▶ နားထောင်ကြည့် preview, radio/confirm)။ VIP တစ်ခုကို သုံးရန် ၎င်း၏ base အသံ (Shoon သို့မဟုတ် Ko Banyar) မော်ဒယ် ထည့်ထားရသည်။
- Device test (emulator API 35, arm64): `vip-eaindra-lay` render 3.37 s vs Shoon base 3.38 s (စာသားတူ) — F0 median 254 → 202.5 Hz, spectral centroid 693 → 552 Hz (အသံအရောင် တကယ်ပြောင်း) ✓ · `speakWithVoice('vip-hla-gyi')` events `loading:vip → speaking → playing → done:2 → idle` ✓ · chunk 0.5 s + convert 1.2–1.8 s (emulator CPU) ✓ · picker ရွေး/အတည်ပြု → `ttsVoice=vip-hla-gyi` save ✓ · preview pill ✓။

**UI — အောက်ခြေ nav bar (concept 3 အတိုင်း)** — အပေါ်က tab pill များအစား အောက်မှာ မျောနေသော white pill bar (icon + label ၃ ခု: စာသားဖတ်ပြ / အသံမှတ်သား / ငါ့အသံ)။ Status/navigation bar ကို အလင်းရောင် (`#F6F5FF`) ပြောင်းထားသည်။

**STT — press & hold** — မိုက်ကို **ဖိထားစဉ်** အသံသွင်းပြီး **လွှတ်လိုက်ရင်** ရပ်ကာ စာသားထုတ်သည် (`pointerdown` → `startListening`, `pointerup/pointercancel` → `stopListening`)။ ဖိထားနေစဉ် silence auto-stop မလုပ်တော့ဘဲ ၂၈ စက္ကန့်အထိ ဖမ်းနိုင်သည် (မပြောရင် ၉ စက္ကန့်မှာ ရပ်)။
- Settings ထဲ ASR ဘာသာစကား ရွေးနိုင်သည် — `my` (default) / `en` / `auto`။

**STT အရည်အသွေး — ရိုးသားစွာ** — `vip-eaindra-lay.flac` (မြန်မာအသံ ၇.၆ စက္ကန့်, ၁၆ kHz PCM) ကို `asrPcm()` ဖြင့် စမ်းသည် — Whisper small q5_1 က စာသား **ထုတ်သည်** (emulator ပေါ် ၁၅–၁၈ စက္ကန့်)၊ ဒါပေမယ့် မြန်မာစာလုံးအစား **ဒေဝနာဂရီ (हिन्दी) ဖြင့် အသံထွက်လိုက်ဖက်ရေးထားသည်** ("मिंक्लावाश्य, मोट्टा ता मुवी रिका...")။ မြန်မာစာလုံးဖြင့် ရေးရန် initial_prompt ("မြန်မာစာဖြင့်သာ ရေးပါ။") ထည့်စမ်းသော်လည်း မပြောင်းဘဲ နှေးသွားသည် (၃၉ စက္ကန့်) → ဖယ်ထားသည်။ `ggml-large-v3-turbo-q5_0.bin` (574 MB) ကို ဤ whisper.cpp build ပေါ် စမ်းကြည့်တော့ အဓိပ္ပာယ်မရသော စာသား (Balinese/Ethiopic/Korean ရောထွေး) ထွက်လာသည် → catalog ထဲ မထည့်ထားပါ။
**နိဂုံး** — STT pipeline (မိုက် → PCM → whisper → text → UI) အလုပ်လုပ်သည်။ မြန်မာစာလုံး တိကျမှုအတွက် Whisper large-v3 (full) သို့မဟုတ် မြန်မာ fine-tuned ASR model လိုအပ်သည် — နောက်ထပ် လုပ်ရမည့်အလုပ်။

**Hold-to-record UI test (emulator)** — simulated `pointerdown` → `recording` events (level) → `pointerup` → `empty:အသံ မကြားပါ` (emulator မိုက် အသံမရှိ)၊ state/hint/rec class များ မှန်ကန်စွာ ပြောင်း ✓။ Screenshot: `screenshot-stt-hold.png`, `screenshot-tts-vip.png`, `screenshot-voice-picker-vip.png`။


## v1.4 — အသံစောင့်ချိန် လျှော့ချခြင်း · အသံဖိုင် ဒေါင်းလုဒ် (WAV)

**၁။ နားထောင်ရင် စောင့်ရတဲ့ အချိန် လျှော့ချခြင်း**
- **Boot warm-up** — app စတင်တာနဲ့ `warmupTts()` က ရွေးထားတဲ့အသံရဲ့ Nara model (VIP ဆိုရင် VIP engine ပါ) ကို background မှာ တင်ပြီး `"မင်္ဂလာပါ။"` ကို တစ်ချက်တိတ်တဆိတ် ဖတ်စမ်းထားသည် — ONNX Runtime ရဲ့ ပထမဆုံး run အချိန်ကို ကြိုပေးဆပ်ထားသလို ဖြစ်လို့ နှိပ်လိုက်တာနဲ့ အသံ မြန်မြန်ထွက်သည်။
- **Preview cache** — `filesDir/preview/` မှာ အသံတစ်ခုစီရဲ့ နမူနာအသံကို cache လုပ်ထားသည် (`previewSpeak()`). ဒုတိယအကြိမ် ▶ နှိပ်ရင် model မတင်၊ G2P မလုပ်၊ ဖတ်စရာမလို — cache ဖိုင်ကို တိုက်ရိုက်ဖွင့်ပြီး ချက်ချင်းထွက်သည် (emulator ပေါ် 70–600 ms)။
- **နောက်ခံ warming** — voice picker ဖွင့်ရင် ထည့်ထားတဲ့ base အသံများ + clone များရဲ့ preview ကို background မှာ ကြိုဖန်တီးပြီး cache လုပ်သည်; VIP engine ကိုလည်း တစ်ခါ ကြိုတင်တင်ထားသည် (`warmVipEngine()`). User နှိပ်လိုက်ရင် `userStamp` ကြောင့် background အလုပ် ချက်ချင်းရပ်ပြီး user အလုပ်ကို ဦးစားပေးသည်။
- **First-sentence split** — `engine.html` က ပထမစာကြောင်းကို chunk သီးသန့်ခွဲဖတ်သည် (အရင် `planSentenceChunks` က "မင်္ဂလာပါ။" လို စာကြောင်းတိုကို နောက်စာကြောင်းနဲ့ ပေါင်းထားလို့ ပထမ chunk ကြီးနေရာမှ ယခု သေးသွား) → အသံစထွက်ချိန် ပိုမြန်။
- **6 s AudioTrack buffer** — chunk N အသံထွက်နေစဉ် chunk N+1 ကို တစ်ပြိုင်နက် ဖန်တီးနိုင်လို့ chunk ကြား ရပ်နားချိန် လျော့သည် (VIP မှာ အထူးသိသာ)။
- **Stale request guard** — အသံတစ်ခု ဖတ်နေစဉ်/နောက်ခံလုပ်နေစဉ် နောက်တစ်ခုကို နှိပ်ရင် ဟောင်းတဲ့အလုပ် ရပ်ပြီး အသစ်ကိုပဲ လုပ်သည် (အရင် queued task များ ဆက်ဖတ်နေတာ မရှိတော့)။

**တိုင်းတာချက် (emulator API 36, 4 cores, arm64 — ဖုန်းအစစ်မှာ ပိုမြန်)**
- Base Shoon (warm): နှိပ် → အသံထွက် **~0.9 s** (အရင် model load ပါလို့ 3–5 s) · Clone TestVoice: **~0.6 s**
- VIP Hla Gyi (warm): **~2.6–4.0 s** — ထဲက convert တစ်ခုက 1.6–2.7 s (emulator INT8 CPU နှေး); ဖုန်းမှာ ~0.4–0.8 s ခန့် မျှော်လင့်နိုင်
- Cached preview ▶: **70–600 ms** · VIP ပထမဆုံး preview (cache မရှိ): **~3.5 s** emulator, ပြီးရင် cache hit
- Boot warm: base ~2.8 s + warm synth ~0.5–1.7 s · VIP ~3.2 s + ~2.0 s (background, UI ကို မပိတ်ဆို့)

**၂။ အသံဖိုင် ဒေါင်းလုဒ် (WAV)**
- TTS စာမျက်နှာမှာ **"အသံဖိုင် ဒေါင်းလုဒ်လုပ်မည် (WAV)"** ခလုတ် (`#btnDownload`) ထည့်ထားသည်။
- `exportSpeech()` က ရွေးထားတဲ့အသံ (Nara base / VIP / ငါ့အသံ clone) နဲ့ စာသားတစ်ခုလုံးကို native rate အတိုင်း (base/clone 24 kHz · VIP 22.05 kHz, chunk ကြား 0.2 s အနားပေးပြီး) 16-bit mono WAV ဖန်တီးပြီး **`Download/SayaGyi/SayaGyi_<အသံအမည်>_<ရက်စွဲ_အချိန်>.wav`** မှာ သိမ်းသည် (MediaStore — storage permission မလို)။
- UI မှာ progress `အသံဖိုင် ပြင်ဆင်နေသည်… (2/3)` → `သိမ်းပြီးပါပြီ — Download/SayaGyi/…` ပြပြီး toast ပေါ်သည်; ဖိုင်ကို Files app / music player တွေမှာ တွေ့နိုင်သည်။
- စမ်းသပ်ပြီး — Shoon WAV 200,444 B (24 kHz, 4.17 s, rms 2,000+), VIP Hla Gyi WAV 148,640 B (22.05 kHz, 3.37 s, rms 2,009), Clone TestVoice WAV (F0 245 → 161 Hz — clone ချိန်ညှိမှု ပါဝင်) ✓
- Screenshots: `screenshot-tts-download.png`, `screenshot-voice-picker-vip.png`
