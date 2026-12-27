# echo-muse

[Echo Muse](https://echo-muse.dev/en/) · [Dev Notes & AI Prompts](https://echo-muse.dev/en/notes) · [RSS](https://echo-muse.dev/en/rss.xml) · [Updates (JSON, without prompts)](https://echo-muse.dev/en/updates.json)

Echo Muse is an Android smart display app that runs Meta's [muse-gadget-sdk](https://github.com/meta/muse-gadget-sdk) protocol and the "Hey Muse" wake-word engine natively on the Amazon Echo Show 5 (2nd generation / `C76N8S` / codename `cronos`, LineageOS 18.1). It provides Alexa-style hands-free voice conversations with live captions and the official avatar.

This project is about the joy of building something yourself and making it your own, so no prebuilt APKs are distributed. Once you have built the app from source on your own computer and installed it, you can use the prompts in the [Dev Notes](https://echo-muse.dev/en/notes) or your own customizations to add features by installing over the existing app with the same signing key, without losing your pairing data.

## Repository layout

This repository is for developing the Android app. The website (echo-muse.dev) and the Dev Notes articles are managed in a separate repository.

The Muse Gadget protocol (BLE Community Pairing v5, the `Noise_XX_25519_AESGCM_SHA256` multiplexed transport, Device API, real-time voice/video calls, official avatar sync, `sound.play` MP3 playback, and the MediaCodec H.264 decoder) and the "Hey Muse" wake-word engine (`libmuse_opus.so` / `libmuse_wakeword.so`, bundled for both the `arm64-v8a` and `armeabi-v7a` ABIs) come from the `media-rtc` and `wakeword` modules of [`muse-gadget-android`](https://github.com/nuitsjp/muse-gadget-android), consumed via JitPack.

| Path | Role |
| --- | --- |
| `app/src/main/java/jp/nuits/echomuse/audio/` | Synthesized 24 kHz PCM chimes (`EarconPlayer`: wake detected, connected, ended) |
| `app/src/main/java/jp/nuits/echomuse/service/` | Resident ForegroundService (`EchoMuseService`), continuous 24 kHz input via the SDK’s `AndroidMic24kCapture` in `AudioCaptureLoop`, voice and video events in `CallCoordinator`, end-of-call retries in `PendingEndCalls`, cached targets and prewarmed sessions in `LinkCoordinator`, chat settings in `ChatController`, and `DeviceCommandHandler` for command integration for volume, brightness, media playback, display cards, device status (`echomuse.health`), chat destinations (`chat.*`), and `sound.play`; `CommandPermissions`; `MediaControls`; and `AdminCommandReceiver` for control over ADB (protected by `android.permission.DUMP`) |
| `app/src/main/java/jp/nuits/echomuse/ui/` | UI for the Echo Show 5's 960×480 landscape touchscreen (signal frame around all four edges plus a two-column layout, burn-in prevention motion, and night dimming mode) |
| `scripts/set-sdk-token.ps1` | Helper script that registers an SDK token (`mgst_...`) and opens BLE pairing from a PC over ADB |
| `scripts/gpio-privacy-button.kl` | Key layout definition (`/system/usr/keylayout/gpio-privacy-button.kl`) that maps the microphone mute button on top of the device (`gpio-privacy-button` / `key 116`) to `WAKEUP`, preventing `Generic.kl` from assigning it to `POWER` (screen off and lock) |

The app UI follows the Android device language. English is the default, and Japanese is provided in `res/values-ja/strings.xml`. This document uses the English on-screen labels.

## First-time setup

### 0. Prepare the Echo Show 5 and your computer

[Getting Started with Echo Muse](https://echo-muse.dev/en/notes/getting-started) covers the equipment you need and the overall setup process. If you are starting with an Echo Show 5 (2nd generation / model `C76N8S`) in its out-of-the-box state, follow these articles in order:

1. [Unlocking the Echo Show 5 (2nd generation)](https://echo-muse.dev/en/notes/echo-show-startup) (unlocking the bootloader, installing TWRP, and making initial backups)
2. [Installing LineageOS 18.1 on the Echo Show 5 (2nd generation)](https://echo-muse.dev/en/notes/echo-show-lineageos) (flashing LineageOS 18.1, setting the Wi-Fi country code to `JP`, configuring the mute button, and enabling USB debugging)
3. [Installing Echo Muse on the Echo Show 5 (2nd generation)](https://echo-muse.dev/en/notes/echo-muse-install) (detailed steps from preparing a build environment on a Windows PC through installation and pairing, plus a Markdown version for AI tools)

Install the following tools on your computer. The Android NDK and Python are not required, because `app/build.gradle.kts` references an SDK on JitPack that includes prebuilt native libraries.

- **Git** and **JDK 17 or later** (for example, Eclipse Temurin 17)
- **Android SDK** (`platforms;android-35` and `build-tools;35.0.0`). Use the SDK bundled with Android Studio or install it with the Command Line Tools, then specify its path in the `ANDROID_HOME` environment variable or in `sdk.dir` in `local.properties` at the repository root.
- **Android SDK Platform-Tools (`adb`)**. You can use the copy already extracted to `C:\echo-unlock\platform-tools\adb.exe` in the steps above.

### 1. Get the source code (fork recommended; no account required)

- **If you have a GitHub account (recommended)**: **Fork** this repository, then `git clone` your own URL. This lets you keep your customization history in your own GitHub account.
- **If you do not have a GitHub account**: You can simply `git clone` the official repository and get started without creating an account. If you create one later, you can make a private repository or a fork and move your full history to it with `git remote set-url origin <your-repository-url>` followed by `git push -u origin main`.

```powershell
git clone https://github.com/nuitsjp/echo-muse.git C:\echo-muse
cd C:\echo-muse
```

If the `ANDROID_HOME` environment variable is not set, specify the Android SDK location in `local.properties` (this example assumes `C:\android-sdk`).

```powershell
Set-Content -LiteralPath C:\echo-muse\local.properties -Value 'sdk.dir=C:\\android-sdk' -Encoding ascii
```

### 2. Test, build, and install on the device

Run the unit tests and lint, and build the APK.

```powershell
cd C:\echo-muse
.\gradlew.bat :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
```

With the Echo Show 5 connected via USB debugging, install the debug APK with microphone and location permissions granted (`-g`). Then allow `SYSTEM_ALERT_WINDOW`, which the app needs to come to the foreground automatically after a reboot or when it hears the wake word, and launch the app. This example uses `C:\echo-unlock\platform-tools\adb.exe`.

```powershell
C:\echo-unlock\platform-tools\adb.exe install -r -g C:\echo-muse\app\build\outputs\apk\debug\app-debug.apk
C:\echo-unlock\platform-tools\adb.exe shell appops set jp.nuits.echomuse SYSTEM_ALERT_WINDOW allow
C:\echo-unlock\platform-tools\adb.exe shell am start -n jp.nuits.echomuse/.ui.MainActivity
```

To use the published version on a device, use a debug APK signed with your computer's debug signing key (`%USERPROFILE%\.android\debug.keystore`). An APK with a different signature, such as one built on another computer, cannot be installed over the existing app, and uninstalling the app also deletes its pairing data. Back up this signing key if you want to keep updating in place.

### 3. Initial setup (pair with the Muse app)

1. Create an SDK token (`mgst_...`, 48 characters) at [gadgets.muse.ai/settings/sdk-tokens](https://gadgets.muse.ai/settings/sdk-tokens).
2. Connect the Echo Show 5 over USB (or wireless ADB on the same LAN), then run the following to register the token and open BLE pairing for 10 minutes. You can also enter the token directly on the device. The script looks for `adb.exe` in `PATH`, then `C:\echo-unlock\platform-tools`, then the Android SDK.

```powershell
cd C:\echo-muse
powershell.exe -ExecutionPolicy Bypass -File .\scripts\set-sdk-token.ps1 mgst_xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx -OpenPairing
```

3. Open the **Muse** app on your phone and enable **Allow community devices** under **Settings > Devices > Developer mode**.
4. Go to **Settings > Devices > + (Add Device)**, select the **`MuseGadgetXXXXXX`** name shown on the Echo Show 5 screen, and choose your current Wi-Fi connection when prompted to finish.

After pairing, the device switches to the standby clock screen. Just say **"Hey Muse"** or tap **"Tap to talk"** on the screen to start a real-time voice conversation. We also recommend completing **STEP 3 (register for update notifications)** below once, so that Muse can notify you of important communication updates.

## Updating an existing installation (adding or updating the communication SDK)

Updates to the protocol implementation and native libraries (`libmuse_wakeword.so` / `libmuse_opus.so`), along with interoperability tests, are handled in the [`nuitsjp/muse-gadget-android`](https://github.com/nuitsjp/muse-gadget-android) repository. The developer verifies each version on a physical Echo Show 5 before its official release.

Use the following steps to migrate from an older setup that predates the communication component (the Muse Gadget SDK, hereafter "the SDK"), or to register for important update notifications. You will back up your current project, build the latest official version in a separate folder, and install it over the existing app on the Echo Show. **Customizations are not carried over automatically.** After confirming that the official version works, restore your own features from the backup in STEP 2.

| Step | For | What it does | Ask |
| --- | --- | --- | --- |
| [STEP 1](https://echo-muse.dev/en/notes/muse-gadget-android#step-1) | Anyone using the SDK for the first time | Back up and switch to the official version | A coding AI |
| [STEP 2](https://echo-muse.dev/en/notes/muse-gadget-android#step-2) | Anyone with customizations | Restore your own features | The same coding AI as in STEP 1 |
| [STEP 3](https://echo-muse.dev/en/notes/muse-gadget-android#step-3) | Anyone who wants notifications | Register for update notifications | [Muse](https://muse.ai/) |

You can copy the prompt for each step from its linked page. If you already have the SDK and only want to register for notifications, go straight to STEP 3.

**If the signatures differ in STEP 1, do not uninstall the app. Build it with the same signing key as before.** Uninstalling deletes the pairing data, which cannot be restored from a code backup.

Once you have confirmed that connection, calls, "Hey Muse", and sound effects work in the official version, continue to STEP 2 if you have customizations. Keep the backup until you have verified the restored features on the device. If you have no customizations, installation is complete after STEP 1.

To update an SDK you have already installed, check the [SDK releases](https://github.com/nuitsjp/muse-gadget-android/releases) and review the update instructions for every version newer than yours, from oldest to newest. Then set `museGadgetSdkVersion` in `app/build.gradle.kts` to the target tag (the latest official version is at [`releases/latest`](https://github.com/nuitsjp/muse-gadget-android/releases/latest)) and rebuild.

If "Saved pairing data cannot be read" appears after an update, tap "Start re-pairing (10 min)" on the screen and register again using step 4 of the pairing instructions above. The previous registration is kept until the new one is complete. If no Wi-Fi networks are listed, check the Echo Show's connection and any on-screen errors, wait a moment, and search for your current connection again.

## Standby background

Put pictures in the device's **Pictures** folder and choose one in **Settings → Display → Standby background**. The built-in scenery stays available as **Default**. Calls show the same background, and it does not change during a call.

- Choose a picture to keep it on screen.
- Open a folder and choose **Rotate all** to show its pictures in name order, changing every 5 minutes. Pictures you add or remove are picked up at the next change. Subfolders are not included.

Pictures fill the screen, so the edges of a picture with a different shape are cut off. The app asks for storage access the first time you open the list. For example, copy a folder over USB debugging:

```powershell
C:\echo-unlock\platform-tools\adb.exe push C:\photos\family /sdcard/Pictures/
```

## Calling in a specific side chat

Conversations initially take place in the main chat. When you want to keep a topic separate, say something like "Create a side chat called Living Room, and let's talk there from next time" during a call. You do not need to find or enter an ID.

1. Tell Muse the name you want and that you want to switch. When you approve sending the first message, "This chat will be used for Echo Muse conversations." is sent to the new chat. If creation cannot be confirmed, the selection stays unchanged and the message is not resent automatically.
2. The current call continues as is. End it, then start the next call with "Hey Muse" or by tapping the screen to connect to the selected chat destination. This applies to both voice and video calls. Earlier conversations are not copied.
3. You can ask "Which chat are we using now, and which is next?", "List the chat destinations", or "Go back to Main from the next call". You can also switch from **Chat destination** in Settings. To create a chat on the screen, tap **+ New**, enter a local name, and tap **Create & Switch**.

The local name is used only on this device and is separate from the title in Muse. Choose a unique name of 1–32 characters. The list shows "Main" and the chat destinations created on this device during the current pairing. Your selection is kept when the app restarts, but is not carried over to a different pairing.

### If you cannot change the chat destination by voice

"Hey Muse" and tapping the screen use the same silence timer. To pick up quiet speech after the wake word as well, the app does not use the SDK's separate 5-second false-wake check. If there is no speech or response, the call ends about 7 seconds after connecting.

In **Settings → Hey Muse**, open the sensitivity screen and start a three-second test. Say “Hey Muse” once. The device keeps the audio local and pauses wake calls while this screen is open. The score is the highest eligible five-inference average. It must exceed the threshold to trigger a call. The raw peak alone cannot predict detection. Lowering the threshold makes detection easier and may cause accidental calls. Retest after adjusting, then save to keep the setting across restarts or go back to discard it.

You can view the 48 most recent diagnostic entries from a PC connected over USB. They are held in the app's memory and disappear when the process ends. Times are in UTC.

```powershell
adb shell dumpsys activity service jp.nuits.echomuse/.service.EchoMuseService
```

To watch entries as you use the device, run `adb logcat -T 1 -s EchoMuseChat:I` and press Ctrl+C to stop.

- `call wake` means a call started by the wake word, and `call manual` means one started by a tap or an admin command. `call idle_timeout` indicates the silence timer, and `call remote_stop` indicates a stop instruction from Muse.
- `control registered` means that control connection registration is complete. For chat destination and volume operations, `received` means the request was received, `started` means execution began after argument validation, and `ok` means processing succeeded on the device. If `invalid_params` appears before `started`, the SDK rejected the arguments. `chat.create confirmation_required` means creation was not attempted because approval to send the first message was not specified.
- These diagnostics do not record conversation content, local names, IDs, credentials, or operation arguments. Chat destination changes made from the Settings screen are not included in the voice operation entries.

### Specifying a chat for a single call (admin use)

To start a call by directly specifying an existing chat's ID, replace `SIDE_CHAT_ID` below. Whether the call uses voice or video follows the app settings.

```powershell
adb shell am broadcast -n jp.nuits.echomuse/.service.AdminCommandReceiver -a jp.nuits.echomuse.ACTION_START_CALL --es thread_id SIDE_CHAT_ID
```

- The ID applies to one call only and is not carried over to the next. If you specify an empty string, no call is made. Admin operations require the existing `android.permission.DUMP` permission.
- Once the start request has been sent, the call is not retried even if there is no ready response. If the end of the call cannot be confirmed, wake-word listening is paused and only the end notification is resent, using the same pairing and VM. If the end still cannot be confirmed and listening does not resume, make sure the call has ended and then re-enable the wake word.
- To test this, ask a question in the target chat, start the call, and ask a follow-up question in the same chat afterward. Also check that nothing has leaked into the main chat or other chats. A successful call command only means that the start request was accepted. Confirm the connection and chat destination on the device.

## Controlling volume, brightness, and music apps

Make these requests while Echo Muse is displayed on the screen. If Android settings open the first time you use a feature, review the required permission, allow it for Echo Muse, and use Back to return to the app **within 2 minutes**. The pending action runs once and its result appears on the screen. If you return without granting permission, the action is canceled.

| Example request | Required setting |
| --- | --- |
| "Set the volume to 30%" | No additional permission is required. |
| "Set the screen brightness to 40%" | Allow "Modify system settings". Brightness for the entire device switches to manual. |
| "Stop the music", "Next song", "What song is this?" | Allow "Notification access". A music app with a playback session is required. Echo Muse does not read or send notification content. |

After you return from settings, the result is shown on the device. For details, see [Permissions and Gadget SDK findings](docs/muse-protocol-scope.md#permissions-required-for-actions-and-responses-to-muse).

## When Muse is suspended

If "Muse is suspended" appears, open [muse.ai](https://muse.ai/) on your phone or PC and sign in with the account you used for pairing. Echo Muse reconnects automatically once the VM resumes.

After reconnecting, the message disappears and the device returns to the standby screen. The inability of a gadget to resume the VM on its own has also been reported in [Muse Gadget SDK issue #701](https://github.com/meta/muse-gadget-sdk/issues/701).

## Radio regulations and operational notes

- When LineageOS is installed, `ro.boot.wificountrycode=JP` is set in `/system/vendor/build.prop` so that the device operates with `Wifi Country Code = JP`.
- Do not use the device's Wi-Fi tethering (SoftAP) feature, to avoid violating restrictions on outdoor and access point use in the 5 GHz band.

## License

The code in this repository is released under the [MIT License](LICENSE). For copyright notices and license terms covering the native libraries included via [`muse-gadget-android`](https://github.com/nuitsjp/muse-gadget-android) and other dependencies, see [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
