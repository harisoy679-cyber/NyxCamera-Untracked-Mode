# NyxCamera Untracked Mode

Standalone Android astrophotography camera for short untracked deep-sky sessions.

## Design direction
- DeepSky Camera Pro is a functional reference for astrophotography workflows, not a visual template.
- Preserve the original NyxCamera identity: compact dark interface, warm yellow accent, restrained controls and the existing camera-icon language.
- Untracked Mode gets its own capture panel while remaining visually recognisable as NyxCamera.

## First prototype
- Separate application ID: `com.nyxcamera.untracked`.
- Camera2 RAW/DNG capture where supported.
- Dedicated Untracked Mode screen, independent of the ordinary NyxFrame camera UI.
- Capture session capped at 10 seconds, split into short subframes on RAW manual-sensor devices.
- Current alignment inherited from the NyxFrame controller is translational star tracking only. Field rotation correction and robust multi-star registration are not implemented yet.
- Output is saved under `Pictures/NyxCamera Untracked`.

This is an early engineering baseline. Camera hardware behavior, alignment accuracy, DNG metadata integrity and build output must be tested on-device before claiming production quality.


## Sky art attribution

Gambar rasi oleh Johan Meuris, Free Art License. Ilustrasi diunduh saat GitHub Actions berjalan dan dimuat hanya ketika Sky Guide serta Ilustrasi Rasi aktif.
