# QuietFrames

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="branding/logo-lockup-dark.svg">
  <img src="branding/logo-lockup.svg" width="360" height="88" alt="QuietFrames Twin Viewfinder logo">
</picture>

Unofficial, local-first Android companion for CY01/HeyCyan smart glasses: photos, voice and opt-in AI over direct Bluetooth and Wi-Fi, testable offline.

Unofficial, works with CY01 / HeyCyan; not affiliated with or endorsed by the seller.

## A baseline for owner-controlled access

QuietFrames gives you direct access to the glasses' core capabilities.

- Use BLE for allow-listed controls, status queries and camera thumbnails.
- Import one full-resolution photo over Wi-Fi (**early feature**). Import may clear the
  entire glasses album, and live evidence comes from one CY01 unit. [Known risks](SAFETY.md#known-risks)
- Work with the microphone, speaker, and button and touch events over Bluetooth.

The app stores imports and history on your phone. Cloud features start off, and you decide
whether to enable a provider for each feature. Device commands use a safety-reviewed allow-list
for the confirmed CY01 service and characteristics.

## Hardware and verification

Hardware results come from one CY01 unit. Firmware revisions and other glasses need separate verification.

| Evidence | What was observed |
| --- | --- |
| Live | Direct BLE connection and battery, device information, media count and volume queries. The app retrieved and displayed a 384 × 288 thumbnail with cloud features off. |
| Live | A2DP playback and SCO microphone input. A physical camera button press increased the photo count. |
| Live | A Wi-Fi Direct session fetched one 3280 × 2464 original over HTTP. The glasses then reported an empty album that had held one photo. |
| Offline | Replay covers packet decoding, thumbnail assembly and BLE Opus decoding. BLE Opus has no demonstrated usable speech capture. Route changes during capture are covered by offline tests. |
| Inference | A full-resolution fetch may clear the glasses' album. The one-photo result establishes the count reported by the glasses, while physical removal and multi-photo behavior remain unverified. |

See [device safety](SAFETY.md) before connecting glasses or trying photo import.

## Build and test

Use JDK 21, Android SDK Platform 36 and Android SDK Build-Tools 36.0.0. Set `JAVA_HOME` to your JDK
and `ANDROID_HOME` to your SDK, or put `sdk.dir` in the git-ignored root `local.properties`. The
wrapper supplies Gradle 9.1.0. The first run needs network access for the build dependencies.

Clone `https://github.com/dliubinas/quiet-frames.git` and run the build from the checkout.

On Linux or macOS:

```sh
./gradlew test lintDebug :app:assembleDebug
```

On Windows PowerShell, run from the repository root.

```powershell
.\gradlew.bat test lintDebug :app:assembleDebug
```

This runs the default modules' JVM and Robolectric unit tests, Android debug lint and debug APK
assembly. It needs no emulator, glasses, model weights or cloud credentials. The companion APK is
under `app/build/outputs/apk/debug/` and packages native libraries for `arm64-v8a`.

## Reference integrations

On-device speech recognition, the voice assistant, scene narration and optional cloud providers
are reference integrations built on this baseline. Separate live sessions exercised the voice
assistant and scene narration, with spoken output through the glasses. Offline tests cover
cloud consent and disconnect during scene narration.

### Speech models

Voice mode uses a local English recognizer. Select an engine on the Voice screen and import its
ZIP. Model weights are downloaded separately under their own terms.

- **Parakeet TDT-CTC 110M INT8** is the default. Get `model.int8.onnx` and `tokens.txt` from
  sherpa-onnx's converted NVIDIA model archive. Put those files and the separately downloaded
  `silero_vad.onnx` in one ZIP, at the root or under one top-level directory.
  [Parakeet archive][parakeet-archive] · [Silero VAD][silero]
- **Vosk** is available as an alternative. Import the publisher's English small model ZIP
  (`vosk-model-small-en-us-0.15`). It contains `am/final.mdl` and `conf/model.conf`.
  [Vosk model downloads][vosk]

Parakeet 110M was selected as the default following offline evaluation and a limited live
comparison with Vosk. On the public FLEURS English (US) test subset, Parakeet 110M had 7.3%
word error rate and Vosk small had 20.5% under simulated SCO. Those are offline benchmark results.
[Benchmark results](#offline-speech-benchmark) · [Model credits and licences](THIRD_PARTY_NOTICES.md)

## Architecture

| Source | Responsibility |
| --- | --- |
| `core/protocol` | Pure Java framing, notification reassembly, event decoding and typed commands. |
| `core/link`, `core/model`, `intelligence/api` | JVM transport, capability and provider interfaces, plus shared values for audio, images and provenance. |
| `core/fixtures` | Session format, recorder and replay link. |
| `device/link`, `device/audio` | Android BLE, Wi-Fi Direct and audio routing behind the core interfaces. |
| `intelligence/*` | Provider interfaces and reference implementations for local recognition, text to speech, and opt-in cloud text and vision. |
| `data/*` | Settings and Room persistence, including encrypted storage paths. |
| `app` | Compose UI, feature orchestration and wiring of implementations to interfaces. |
| `prototype-cy01-probe/app` | The `:probe` diagnostic app for replay and controlled checks. |

Bluetooth GATT, Wi-Fi Direct and microphone routing sit behind the `device/*` boundary.
Device implementations depend on core interfaces. Features and providers use those interfaces
and remain testable on the JVM. The app binds the implementations.

## Build on top

Use the baseline to add QR scanning, language translation, or your own recognition and
assistant features.

- Implement or compose the `intelligence/api` interfaces for speech recognition, speech
  synthesis, image understanding or text generation.
- Collect decoded `Cy01DomainEvent`s from `Cy01Session.events` and use `GestureRouter` for
  mapped button or touch inputs. Both interfaces live in `core/link`.
- Use `core/fixtures` and `FixtureGattLink` to develop without glasses. Replay preserves
  notification order and boundaries, uses the live decoder and checks that outgoing writes match
  the fixture. Generated stand-ins provide synthetic photo, audio and device data.

For a different glasses model, start by identifying services and characteristics and recording
consented, redacted evidence. Add a model-specific capability and transport adapter behind the
core interfaces, then add a decode or replay test. New commands need captured-traffic evidence,
offline coverage and a safety review before they enter the allow-list.
[Contributor guide](CONTRIBUTING.md) · [Device safety](SAFETY.md)

## Offline speech benchmark

These word error rates use a subset of Google Research's FLEURS `en_us` test split. The benchmark
kept one take per sentence and removed references containing digits. It simulated a Bluetooth
SCO channel with band-limiting, 16-bit quantization and mSBC encode/decode, then computed word-level
edit distance after lowercasing and tokenization. [Google FLEURS][fleurs] · [CC BY 4.0][cc-by]

| Model | FLEURS WER (%) |
| --- | ---: |
| Parakeet TDT 0.6B v2 INT8 | 4.6 |
| Nemotron Streaming 0.6B 560 ms INT8 | 6.6 |
| Whisper.cpp small.en Q5_1 | 5.3 |
| Whisper small.en INT8 | 5.2 |
| Parakeet TDT-CTC 110M INT8 | 7.3 |
| Distil-Whisper small.en INT8 | 7.4 |
| Moonshine v2 Medium Streaming | 7.6 |
| Kroko Streaming English 2025-08-06 | 7.8 |
| Whisper base.en INT8 | 7.5 |
| FastConformer Streaming 480 ms INT8 | 11.8 |
| Whisper.cpp base.en Q5_1 | 7.8 |
| Moonshine Base English quantized | 11.0 |
| Moonshine v2 Small Streaming | 9.5 |
| Zipformer Streaming English 2023-06-26 | 17.7 |
| Whisper.cpp tiny.en Q5_1 | 11.4 |
| Whisper tiny.en INT8 | 10.7 |
| Moonshine Tiny English quantized | 16.9 |
| Vosk English US 0.22-lgraph | 15.3 |
| Moonshine v2 Tiny Streaming | 15.3 |
| Canary 180M Flash INT8 | 6.2 |
| Vosk Small English US 0.15 | 20.5 |

## Licence

QuietFrames project code is available under [Apache-2.0](LICENSE). See [NOTICE](NOTICE) and
[third-party notices](THIRD_PARTY_NOTICES.md) for separately licensed material.

[parakeet-archive]: https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-nemo-parakeet_tdt_ctc_110m-en-36000-int8.tar.bz2
[silero]: https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx
[vosk]: https://alphacephei.com/vosk/models
[fleurs]: https://huggingface.co/datasets/google/fleurs
[cc-by]: https://creativecommons.org/licenses/by/4.0/
