# Scope of the Gadget SDK used by Echo Muse

Tracking specification changes in Meta's `muse-gadget-sdk`, verifying interoperability with the official test vectors and Python implementation, and building `libmuse_opus.so` / `libmuse_wakeword.so` are all handled in the [`nuitsjp/muse-gadget-android`](https://github.com/nuitsjp/muse-gadget-android) repository.
In `settings.gradle.kts`, `echo-muse` declares a JitPack repository restricted to the `com.github.nuitsjp.muse-gadget-android` group. It pulls in `media-rtc` (which transitively includes `core`) and `wakeword` at the versions specified in `app/build.gradle.kts`.

## Scope

- Echo Muse uses the public API of `muse-gadget-android` for communication and authentication (Noise XX, Protobuf, BLE Community Pairing v5, VM selection, Device API, Link, and crash report submission), voice and video calls (24 kHz PCM, Opus, ICE-lite STUN, SRTP/SRTCP, and MediaCodec H.264 decoding), avatar sync, sound effect playback (`sound.play`), and wake-word inference.
- Extracting chat message text, general-purpose remote device control, Wi-Fi configuration, and firmware for other models are out of scope. Echo Muse exposes `echomuse.health` (including `sdk_version`, which returns the `muse-gadget-android` tag in use), `display.card`, `sound.play`, `device.guide`, and the device control commands below. `device.health` was renamed to `echomuse.health` because `device.*` is a prefix reserved by the SDK.
- `SavedPairing` requires the `pairing_id` field. Old-format `pairing.json` files without `pairing_id` are not loaded, so re-pairing is required after updating.

## Playing sound effects and notification sounds (`sound.play`)

The `sound.play` command is exposed through `AndroidSoundPlayer` and `LinkSession.soundPlayCommand` in `muse-gadget-android`.

- It fetches an MP3 file from the Muse VM via `/fs/raw/` and plays it (up to 512 KiB and 30 seconds).
- Only one sound can play at a time; overlapping requests during playback return `busy`. Sounds invoked during an active call mute the call microphone and pause the silence countdown for playback plus a short echo tail. When a call starts, ends, or barges in, the control connection ends, the device is unpaired, media volume is set to 0, or the service stops, `AndroidSoundPlayer.close()` stops playback and releases resources.

## Media playback

When Echo Muse is allowed under "Notification access" in LineageOS, it can control the active MediaSession that Android gives the highest priority. Notification content is not used.

- `media.play`, `media.pause`, `media.next`, and `media.previous` ask the player to play, pause, skip to the next track, and return to the previous track. `sent` indicates that the action was sent.
- `media.now_playing` returns the playback state and the track title and artist name provided by the player.

None of these commands take arguments. If there is no active session, they return an error without launching an app.

## Volume and screen brightness

Both commands take an integer from 0 to 100 in `percent`.

- `audio.set_volume` rounds the media volume to the nearest available step and returns the resulting volume. 0 mutes the audio.
- `display.set_brightness` switches brightness for the entire device to manual. 0 represents the minimum brightness. While night dimming is active, the dimmed display takes precedence except during calls.

## Permissions required for actions and responses to Muse

Echo Muse checks the Android permission state each time it runs a command. `MODIFY_AUDIO_SETTINGS`, used to change the volume, is a normal permission and requires no additional user action. Brightness access is checked with [Settings.System.canWrite](https://developer.android.com/reference/android/provider/Settings.System#canWrite(android.content.Context)), and music app control with [NotificationManager.isNotificationListenerAccessGranted](https://developer.android.com/reference/android/app/NotificationManager#isNotificationListenerAccessGranted(android.content.ComponentName)).

1. Muse requests an action with `link.invoke`. If permission has already been granted, Echo Muse returns the execution result.
2. If permission has not been granted and Echo Muse is in the foreground, it opens "Modify system settings" or "Notification access" for the target app. If the screen cannot be opened, or Echo Muse is in the background, the action is not held as pending and the reason is returned.
3. As soon as the settings screen opens, Echo Muse returns one `link.result` with the same ID as the original request. It uses `CommandFailure` to set `ok: false`, with `permission_required` in `error.code` and, in `error.message`, the required permission and a request to guide the user to grant it and return. `device.guide` also instructs Muse not to repeat the action. The device cannot guarantee whether or when Muse will speak this guidance.
4. [CommandPermissions.kt](../app/src/main/java/jp/nuits/echomuse/service/CommandPermissions.kt) holds a single pending action in memory: the action name, requested brightness value, pairing identifier, and start time. While an action is pending, the same command or another permission request returns `error.code = permission_pending` and does not overwrite the earlier request.
5. [MainActivity.onResume](../app/src/main/java/jp/nuits/echomuse/ui/MainActivity.kt) takes the pending action exactly once. It runs the action if no more than 2 minutes have passed, the same pairing is still active, and permission has been granted. If permission was not granted or the time limit has expired, the action is canceled. Pending actions also do not survive termination of the app process. The result is shown on the device for 5 seconds, and no second result is sent to Muse.

### SDK findings

Commit `31cc6f6c244970e3c8ab7bbda42af8a4b1375822` of Meta's `muse-gadget-sdk` was reviewed on December 20, 2026.

- Under the [device description specification](https://github.com/meta/muse-gadget-sdk/blob/31cc6f6c244970e3c8ab7bbda42af8a4b1375822/protocols/DEVICE.md#L138-L150), a device can register a description for each command and provide usage guidance common to multiple actions in `device.guide`. The Android permission state is determined on the device.
- [Command handling in the Linux version](https://github.com/meta/muse-gadget-sdk/blob/31cc6f6c244970e3c8ab7bbda42af8a4b1375822/linux/src/musegadget/link_client.py#L921-L982) returns a result corresponding to the request ID. The [official example that handles approval](https://github.com/meta/muse-gadget-sdk/blob/31cc6f6c244970e3c8ab7bbda42af8a4b1375822/linux/examples/command_guard/README.md#L157-L168) does not define a procedure for pausing a running command for user approval and then resuming it. Echo Muse therefore completes the protocol request when the settings screen opens and manages the action after the user returns on the device side. The 2-minute time limit is Echo Muse's own setting.
- [send_chat](https://github.com/meta/muse-gadget-sdk/blob/31cc6f6c244970e3c8ab7bbda42af8a4b1375822/linux/src/musegadget/link_client.py#L427-L451) starts a new conversation turn from the device as a user message. With `output_modality="voice"`, the spoken reply can be retrieved through [stream_tts](https://github.com/meta/muse-gadget-sdk/blob/31cc6f6c244970e3c8ab7bbda42af8a4b1375822/linux/src/musegadget/link_client.py#L722-L735). No public mechanism was found for inserting a permission result into an ongoing real-time call and instructing Muse to speak. Chat messages are not used for permission guidance.

### Scope of on-device verification

Command handling was invoked from a test Android Instrumentation on an Echo Show 5 (2nd generation) running LineageOS 18.1 (Android 11). For both brightness changes and skipping to the next track, the following were verified: navigation to the relevant settings screen, suppression of duplicate requests, execution after permission was granted, cancellation when returning without permission, and display of the result. Returning again from another screen did not repeat the track skip.

During verification, permission states were switched with ADB shell commands, and a silent test MediaSession was used for track skipping. Actual voice requests, speech from Muse, and combinations with specific music apps have not been verified.

## Recovery guidance when the VM is suspended

- Echo Muse prompts the user to sign in to [muse.ai](https://muse.ai/) only when the target VM returns `vm_state=SUSPENDED`. A timeout or HTTP 502 alone is not treated as suspension. Accessing the website is not guaranteed to resume the VM.
- If HTTP 502, 503, or 504 is returned while connecting, Echo Muse attempts `POST /vm/wake` with the device token. The [official SDK change history](https://github.com/meta/muse-gadget-sdk/commit/781785734a5991f3ce74875c4de51aef50c6d888) states that the server rejects this request. [Issue #701](https://github.com/meta/muse-gadget-sdk/issues/701) reports a case in which reconnection succeeded after opening the official website.
- When control connection registration with the same VM succeeds, the guidance is cleared and the device returns to standby. No chat message is sent and no audio is played on recovery. An earlier suspension notice is not carried over when the device is unpaired, the pairing is switched, or the target VM changes.

## Communication constraints

The following constraints are implemented in `MuseTrustManager`, `MuseApi`, and `GadgetStateStore` (`refresh` / `wake`) in `muse-gadget-android`.

- The certificates and public keys in the path validated by Android are checked by SHA-256, and compromised roots are rejected. A root is not additionally rejected solely because it has been retired from the official PEM.
- Token-bearing API and WebSocket (`/v1/noise`) requests follow only same-origin redirects, up to 5 times. Refresh POST requests follow only 307 and 308. Proxy-Authorization is removed when a request is redirected. Refreshes are serialized, and the saved token is checked again. If the refresh record cannot be saved, the request is not sent. If a failure occurs before transmission of the request headers begins, the request can be retried immediately. If, after transmission begins, no response arrives, the response cannot be parsed, saving after the refresh fails, or a 5xx other than 503 is returned, the same token is not resent within the process for 300 seconds. If the request was not sent or 503 is returned, only the refresh record created for that attempt is deleted. If the refresh API returns 401, only the pairing that was active when the refresh began is removed, and the user is prompted to pair again.
- VM wake requests are spaced at least 30 seconds apart across all paths for the same pairing. Re-pairing resets the minimum interval and the per-VM wait times. After 401, 403, or 404, wake requests are suppressed for 600 seconds per VM. For 429 and 503 with `Retry-After`, the header value is clamped to 30–3600 seconds; for 429 without `Retry-After`, the per-VM wait starts at 60 seconds and doubles up to 3600 seconds, while 503 without `Retry-After` uses only the 30-second minimum interval. Jitter of up to 25% is added to the wait time.
