# NyxCamera Untracked Mode

Standalone Android astrophotography camera for short untracked deep-sky sessions.

## First prototype
- Separate application ID: `com.nyxcamera.untracked`.
- Camera2 RAW/DNG capture where supported.
- Dedicated Untracked Mode screen, independent of the ordinary NyxFrame camera UI.
- Capture session capped at 10 seconds, split into short subframes on RAW manual-sensor devices.
- Current alignment inherited from the NyxFrame controller is translational star tracking only. Field rotation correction and robust multi-star registration are not implemented yet.
- Output is saved under `Pictures/NyxCamera Untracked`.

This is an early engineering baseline. Camera hardware behavior, alignment accuracy, DNG metadata integrity and build output must be tested on-device before claiming production quality.
