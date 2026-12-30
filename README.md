# Stoic

An offline audio journal for Android. Record a thought, add to it days later, and listen back with the pauses skipped. Your journal stays encrypted on your phone.

**[Download the Android APK](https://github.com/xnileshtiwari/stoic/releases/download/v1.3.2-preview/Stoic-1.3.2-preview.apk)** · [Installation](#install-on-android) · [Release notes](https://github.com/xnileshtiwari/stoic/releases) · [Build from source](#build-from-source)

![Stoic interface tour showing the journal, live recording, speech playback, speed dial, entry controls, import, password and fingerprint settings in light and dark mode](docs/stoic.gif)

*The tour uses fictional entries and generated waveforms. Stoic opens with an empty journal.*

## Install on Android

You need **Android 9 or newer** and a microphone. The APK works without Android Studio, an account or an internet connection after installation.

1. On your phone, [download Stoic 1.3.2 preview](https://github.com/xnileshtiwari/stoic/releases/download/v1.3.2-preview/Stoic-1.3.2-preview.apk). If you use the Releases page, choose the **.apk** file under **Assets**.
2. Open the download. If Android asks, open **Settings**, allow installs from the browser or file manager you used, then return and tap **Install**. You can turn that permission off again afterward.
3. Open **Stoic** and choose a password of at least eight characters. Store it somewhere safe. There is no password reset or cloud recovery.
4. Tap the orange microphone and allow microphone access. Allow notifications to see the recording indicator when you leave the app. Tap **Save**, name the entry and play it back.

> **Keep your journal safe.** Install future releases over the existing app. Uninstalling Stoic or clearing its storage deletes your journal. If Android reports a signing conflict with a development build, stop and keep the installed app. This preview has no journal export or restore feature.

## Using Stoic

| What you want to do | How |
| --- | --- |
| Add to an earlier thought | Open the entry and tap **Extend recording**. Save to append a new clip. Tap the marker above the seek bar to jump to it. |
| Record with the screen off | Start recording in Stoic, then switch apps or turn the screen off. Return through the notification to pause or save. Save before restarting your phone. |
| Skip silence | Choose **Speech only**. Silero detects speech on the phone. Playback can begin while the rest is analyzed. Switch to **Original** at any time to hear the intact recording. |
| Find a moment | Drag the scrolling waveform for precision or tap the seek bar to jump across a long entry. |
| Change speed | Hold the speed value, slide up to slow down or down to speed up, then release. Tap it to choose a speed from **0.5×** to **2×**. |
| Organize entries | Search by title. Open an entry’s **⋮** menu to see dates, rename it or delete it. |
| Switch themes or enable fingerprint unlock | Open **Journal → ⋮**. Stoic follows the system theme until you choose one. |

**Import existing recordings** from **Journal → ⋮ → Import audio files**. Select one or more files, confirm the count and keep Stoic open. The originals stay in place. Stoic skips duplicate imports and uses filenames as titles. Format support depends on Android’s available codecs.

**Ask AI** is a preview of a future feature. It does not answer questions or send anything to a service.

## Privacy and limitations

- The app requests no internet permission. Audio and the journal index are encrypted locally with AES-GCM. Passwords use PBKDF2-HMAC-SHA256 with 600,000 iterations and a random salt. Android backup is disabled.
- Switching apps or turning the screen off leaves Stoic unlocked. Tap the lock in the journal header to lock immediately. Removing Stoic from Recents or starting a fresh process requires authentication. An active recording can continue after removal, so return through its notification to save it.
- Android handles biometric verification. Any eligible strong biometric enrolled on the device can unlock the journal once enabled. Keep your password in case enrollment changes.
- Speech detection can miss words. Check **Original** for anything important. Preparing speech for imported audio may use additional local storage.

## Build from source

Open the repository root in Android Studio with **JDK 17 or 21** and **Android SDK Platform 35**. Let Gradle sync, choose a device or emulator and run **app**. Use a separate test device or emulator if you already have a release journal.

For a command-line build, set `ANDROID_HOME` to your Android SDK directory and run the following from the repository root. The first build downloads dependencies.

```sh
./gradlew :app:assembleDebug :app:testDebugUnitTest
./gradlew -PscreenTest :app:testDebugUnitTest
```

The debug APK is at `app/build/outputs/apk/debug/app-debug.apk`. The second command includes the Robolectric interface tests with synthetic inputs. On Windows, use `gradlew.bat`.

For distribution, run `./gradlew :app:assembleRelease` and sign the resulting unsigned APK with your own Android release key. Keep the key outside the repository and use the same key for updates.

<details>
<summary>Native library and optional speech tests</summary>

Android Studio packages the included ARM64 password derivation library. Other architectures use Android’s provider. To rebuild the library on Linux, install Rust with the `aarch64-linux-android` target, Clang and llvm-ar, then run [native-unlock/build.sh](native-unlock/build.sh). Cargo.lock pins the dependencies.

For optional speech checks, set `STOIC_VAD_FIXTURE` to a local 16 kHz mono signed 16-bit little-endian PCM file with two separate utterances totaling two to four seconds. Keep that file outside the repository.

</details>

## License

Stoic is available under the [MIT License](LICENSE). Silero VAD, ONNX Runtime, the Noto fonts and native dependencies retain their [third-party licenses](app/src/main/assets).
