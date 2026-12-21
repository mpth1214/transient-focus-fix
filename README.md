# TransientFocusFix

LSPosed module for ColorOS / Android: pauses music when a short-video app opens, and resumes playback automatically after the short-video app goes to background.

## Files

-  - installable LSPosed module ()
-  - issue report draft for SaltPlayerSource

## How it works

- In short-video apps: hooks audio focus requests, detects when all activities go to background (including  for fast Home exit), notifies the app listener with , abandons its focus and broadcasts .
- In Salt Player (): captures the original  call, replays it on , delivers , and dispatches  via its MediaSession.

## Scope

,  (and lite),  (and nebula), , , , , , .

Enable the module in LSPosed and select the music + short-video apps in its scope.
