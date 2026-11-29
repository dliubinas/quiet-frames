# Releasing QuietFrames

## Create the signing key once

Use `keytool` from your JDK. Keep the keystore outside every repository and enter the
passwords at the prompts.

```sh
keytool -genkeypair -keystore "$HOME/.quietframes-release.jks" -storetype JKS \
  -alias quietframes -keyalg RSA -keysize 4096 -validity 10000 \
  -dname "CN=QuietFrames Release"
```

**Back up the keystore securely and keep its passwords in your password manager. Never
commit the keystore or its passwords.** Losing the key prevents future versions from
updating this sideloaded app in place.

Add these properties to your user-level `~/.gradle/gradle.properties`. Use the absolute
path to your keystore and replace the password placeholders. Keep this file private.

```properties
QUIETFRAMES_RELEASE_STORE_FILE=/absolute/path/to/.quietframes-release.jks
QUIETFRAMES_RELEASE_STORE_PASSWORD=<keystore password>
QUIETFRAMES_RELEASE_KEY_ALIAS=quietframes
QUIETFRAMES_RELEASE_KEY_PASSWORD=<key password>
```

## Build and publish v0.1.0

From the reviewed public checkout, build the companion APK. Code minification is disabled
for v0.1.0 to avoid R8 reflection compatibility issues. Gradle signs the release only when
all four properties are present. CI and contributor builds can assemble the unsigned APK.

```sh
./gradlew :app:assembleRelease
```

Use `apksigner` from the Android SDK Build Tools to verify the signature.

```sh
cd app/build/outputs/apk/release
apksigner verify --print-certs app-release.apk
```

Once verification succeeds and the printed signer fingerprint matches your release
certificate, write the checksum.

```sh
sha256sum app-release.apk > app-release.apk.sha256
```

Create and push the `v0.1.0` tag on the reviewed public commit. Save the notes below to a
Markdown file and set `RELEASE_NOTES` to its absolute path. From the APK output directory,
publish the APK and checksum to the tagged GitHub release.

```sh
gh release create v0.1.0 app-release.apk app-release.apk.sha256 \
  --notes-file "$RELEASE_NOTES" --verify-tag
```

## Release notes template

```markdown
QuietFrames v0.1.0 is an early, unofficial Android companion for CY01 / HeyCyan smart glasses.
Hardware and firmware coverage is limited.

- Full-resolution Wi-Fi import may clear the glasses' entire album. A failed or interrupted
  transfer can leave the glasses in transfer mode and require a power cycle. Back up your
  media and read the device safety guide before trying the feature.
  [SAFETY.md](https://github.com/dliubinas/quiet-frames/blob/v0.1.0/SAFETY.md)
- Voice recognition requires a separate speech-model download and import. Setup covers the
  default Parakeet model with Silero VAD and the Vosk alternative.
  [Speech model instructions](https://github.com/dliubinas/quiet-frames/blob/v0.1.0/README.md#speech-models)
- The release APK uses a different signing key from debug builds. To switch from a debug
  build, save any app data you need before uninstalling it and installing this APK.
```
