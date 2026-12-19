# Sonar Lab (Android) v0.4

Acoustic sensing & counter-surveillance for the Nothing Phone (1), using only its speaker and mic (17–23 kHz).

| Tab | What it does |
|---|---|
| SONAR | Distance to the nearest new object. Plain or HMAC-keyed (spoof-resistant) pulses. |
| RADAR | Turn the phone in a circle; the rotation sensor + sonar build a rough top-down room sketch. |
| DETECT | Live 17–23 kHz waterfall; alerts for beacons, FSK data (exfil), active sonar, constant coil-whine tones (ATT&CK-tagged). In-app FSK decoder. |
| EMIT | Test signals (beacon / FSK message / sonar pulses) for testing your own detector. |

**Saved clips:** every alert and every FSK capture is saved to `Download/SonarLab/` as WAV, band-limited to 17–23 kHz first, so no speech is ever stored.

**Glyph lights:** bottom strip = distance, all lights flash on alerts. Enable Nothing's debug mode (lasts 48 h):
`adb shell settings put global nt_glyph_interface_debug_enable 1`

## How the sonar works (v0.4)
- Channel estimation by band-limited Wiener deconvolution of each recording by the pulse that was sent, so the result is the room's response regardless of pulse code.
- Sub-sample alignment: the direct path's fractional arrival time is measured and shifted to zero, because Android's speaker and mic timing wobble between pings.
- Normalised to the direct speaker→mic path, then the empty-room response is subtracted **coherently** (complex), which removes the phone's own ringing and static furniture.
- Calibration waits 3 s for you to step away, then takes the per-range median of 16 pings (robust to someone still moving nearby). It also measures how much each range normally wobbles; a target is reported only where the change clearly exceeds that (per-range CFAR), so strong close reflectors can't cause false readings.
- During Live, the background slowly absorbs anything that stays still, so it reacts to movement like an intrusion sensor. Moving the phone clears the calibration.
- Everything closer than 0.25 m is ignored (table edges and the phone's own ringing dominate there).
- Keyed pulses: HMAC-SHA256(key, counter) chooses sub-band, sweep direction and polarity for 32 × 1 ms segments. An attacker without the key can't inject a matching echo.

## Build
Needs the Android SDK (API 34) and the Nothing Glyph SDK AAR in `app/libs/glyph-sdk.aar`
(from github.com/Nothing-Developer-Programme/Glyph-Developer-Kit, `sdk/`).
```
gradle :app:testDebugUnitTest :app:assembleDebug
```
16 unit tests simulate a room with a resonant speaker, a spoofing attacker, beacons, FSK, sonar pulses, taps, coil whine, speaker/mic timing wobble and someone still nearby during calibration.

Built on a Nothing Phone (1). Not affiliated with or endorsed by Nothing Technology.
