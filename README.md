# TransientFocusFix

LSPosed module for ColorOS / Android: pauses music when a short-video app opens, and resumes playback automatically after the short-video app goes to background.

## Files

- `TransientFocusFix.apk` - installable LSPosed module (`com.focusfix.transientfocus`)
- `source/com/focusfix/transientfocus/FocusHook.java` - module source
- `feedback-issue.md` - issue report draft for SaltPlayerSource

## How it works

- In short-video apps: hooks audio focus requests, detects when all activities go to background (including `onUserLeaveHint` for fast Home exit), notifies the app listener with `AUDIOFOCUS_LOSS`, abandons its focus and broadcasts `FOCUS_RELEASED`.
- In Salt Player (`com.salt.music`): captures the original `requestAudioFocus` call, replays it on `FOCUS_RELEASED`, delivers `AUDIOFOCUS_GAIN`, and dispatches `KEYCODE_MEDIA_PLAY` via its MediaSession.
- Auto-resume guard: the module records Salt Player's MediaSession playback state when `AUDIOFOCUS_LOSS` is delivered to its focus listener. Music is only resumed if it was actually playing at that moment. If the user manually paused/stopped playback before opening the short-video app, exiting the short-video app leaves music paused.

## Scope

`com.salt.music`, `com.ss.android.ugc.aweme` (and lite), `com.smile.gifmaker` (and nebula), `tv.danmaku.bili`, `com.example.piliplus`, `com.tencent.mm`, `com.tencent.qqlive`, `com.qiyi.video`, `com.youku.phone`.

Enable the module in LSPosed and select the music + short-video apps in its scope.

## Install note

The reconstructed APK is signed with a new key, so uninstall the previous module version before installing this one.
