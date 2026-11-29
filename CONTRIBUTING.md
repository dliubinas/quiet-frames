# Contributing

QuietFrames is a baseline for direct, owner-controlled access to the glasses. It covers BLE
status queries and controls, camera thumbnails and guarded full-resolution import, the
microphone and speaker, and button and touch events. Keep data in the user's own phone storage,
leave cloud features off by default with separate opt-in, and keep device commands behind the
safety-reviewed allow-list.

Use an issue to describe the behavior or hardware support you want to change. For a pull request,
explain how you verified it and include the relevant test or fixture.

## Source and dependencies

- `core/protocol` is dependency-free Java. `core/link`, `core/model` and `intelligence/api` are JVM
  interfaces and values with no Android dependency.
- Keep `BluetoothGatt`, `WifiP2pManager`, `AudioRecord` and `AudioManager` inside `device/*`.
  Device modules may use `core/*`. Keep device modules independent of features and
  `intelligence/*`.
- `core/fixtures` records and replays transport sessions. `data/*` stores settings and history.
  `intelligence/*` implements provider interfaces. `app` wires these implementations and hosts
  the Compose UI. The separate diagnostic module is `:probe`.

## Extension points

QR scanning, language translation, and new recognition or assistant features can be built on
the baseline. Use `intelligence/api` to add a provider or compose existing ones. Use
`Cy01DomainEvent` and `GestureRouter` in `core/link` to respond to device events and gestures.
Develop without glasses through generated fixtures and `FixtureGattLink` replay.

On-device speech recognition, the voice assistant, scene narration and optional cloud providers
are reference integrations. The voice assistant and scene narration ran on the tested unit.
Offline tests cover consent and disconnect behavior. [Reference integrations](README.md#reference-integrations)

New commands need redacted captured-traffic evidence, offline replay and a safety review before
they enter the allow-list. See [device safety](SAFETY.md).

## Verification

All modules target JVM 17. CI runs Gradle on JDK 21.
Run `./gradlew test lintDebug :app:assembleDebug` or the equivalent Windows wrapper command.
See [build prerequisites](README.md#build-and-test). Label evidence in changes and reports.

- **Live** means observed on physical hardware. Give the model, relevant firmware scope and
  the observation while keeping identifiers private.
- **Offline** means reproduced with a unit test, generated fixture, replay or fake. Keep the
  notification boundaries needed for decoding and the expected writes needed for replay.
- **Inference** means a conclusion drawn from available evidence. State the evidence and the
  assumption.

For conduct concerns, use GitHub's reporting tools for content or accounts and keep personal
details out of public threads. See the [Contributor Covenant](CODE_OF_CONDUCT.md).
