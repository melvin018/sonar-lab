# Sonar Lab

**Acoustic sensing and counter-surveillance with nothing but a phone's speaker and microphone.**

Sound is a channel almost nobody monitors. Phones, laptops and smart devices can all emit and hear near-ultrasound (17–23 kHz): inaudible to most adults, but enough to track people, sense movement in a room, or leak data out of an air-gapped machine. Sonar Lab builds both sides of that threat on a stock Nothing Phone (1): the sensing attack, and the detector that catches it.

| Component | What it does |
|---|---|
| **Active sonar** | Measures distance to objects (~0.15–2 m) from echoes of inaudible chirps. |
| **Keyed pulses (anti-spoof)** | Every pulse is derived from `HMAC-SHA256(key, counter)`, so an attacker without the key can't inject fake echoes. |
| **Radar room map** | Rotate the phone; the rotation sensor and sonar build a rough top-down sketch of the room. |
| **Acoustic IDS** | Live 17–23 kHz waterfall that flags tracking beacons, FSK data transmission (air-gap exfiltration style), other active sonar, and constant tones from electronics. Alerts are tagged with MITRE ATT&CK where one applies. |
| **FSK decoder** | Recovers the hidden message from a detected two-tone transmission. |
| **Adversary emulation** | A test emitter that fires beacons, FSK data and sonar pulses at your own detector, so evasion attempts become new detection rules. |
| **Glyph integration** | The Phone (1)'s rear lights show distance and flash on alerts. |

```
prototype/   Python reference implementation (laptop): sonar, detector, emitter, FSK decoder, self-test
android/     Kotlin app for the Nothing Phone (1): Sonar · Radar · Detect · Emit
```

## How it works

**Sonar.** The phone plays a short 18–22 kHz pulse and records at 48 kHz. Each recording is deconvolved by the pulse that was sent (band-limited Wiener deconvolution), giving the room's impulse response regardless of which pulse was used. The response is normalised to the direct speaker→mic path, and an empty-room calibration is subtracted *coherently* (complex), which cancels the phone's own ringing and static furniture. Each ping is first aligned to a fraction of a sample, and calibration records how much every range normally wobbles, so only real changes are reported. What's left is what changed; its delay × 343 m/s ÷ 2 is the distance.

**Keyed pulses.** Each 32 ms pulse is 32 × 1 ms chirp segments. HMAC bits pick each segment's 1 kHz sub-band, sweep direction and polarity, with a fresh counter every ping. In simulation, an attacker injecting a louder fake echo fools plain chirps (reports the fake object) but is rejected by keyed pulses (reports the real one).

**Detector.** 85 ms FFT frames of 17–23 kHz are compared against a learned noise floor that is robust to tones already playing at startup. A steady narrowband peak is a beacon; two alternating peaks are FSK data; at least four broadband bursts at a regular rhythm are active sonar (single taps and set-downs don't count); a tone that stays on 10 s+ is flagged as likely electronics (coil whine).

## Threat model

| Signal | Who uses it | Detector label | ATT&CK |
|---|---|---|---|
| Inaudible beacon tones | Ad-tech / retail cross-device tracking | Ultrasonic tone (possible beacon) | n/a (privacy) |
| Two-tone FSK | Malware bridging air-gapped machines (e.g. academic "MOSQUITO"-style research) | FSK data (possible exfil) | T1011 (closest fit) |
| Repeating chirps | Covert presence / motion sensing | Active sonar | Reconnaissance |

## Status

Early-stage research prototype. Built and tested against simulation first, now being validated on real hardware.

- **Simulation:** 16 Android unit tests and the Python self-test cover ranging, spoofing, empty rooms, beacons, FSK, sonar, taps, coil whine and decoding, including a resonant-speaker model.
- **Real hardware (Nothing Phone (1), raw `UNPROCESSED` mic):** sonar echoes detected at SNR ≈ 14 in plain mode. v0.2 testing showed a fixed false reading ~0.15–0.2 m from the phone, caused by sub-sample speaker/mic timing wobble; v0.3 added sub-sample alignment and per-range noise calibration (clean graph on hardware); v0.4 adds a calibration countdown, median-based calibration, slow background adaptation and a 0.25 m ignore zone after a person near the phone during calibration caused a false close reading. Radar sweeps run on the phone (rough sketch). Hardware confirmation of v0.4 is in progress.
- **Limits:** about 0.25–2 m range; the phone must stay still; it detects *that* something changed, not *what*; the radar map is a rough sketch (about ±10–20°).

## Run it

**Laptop prototype** (Python 3.10+):
```
cd prototype
pip install -r requirements.txt
python tests/selftest.py                 # simulation, no hardware needed
python sonar.py calibrate && python sonar.py ping --live
python detector.py                       # listen for beacons / FSK / sonar
python emitter.py fsk --baud 25 --secs 8 # on a second device you own
python decode_fsk.py --listen 10
```

**Android app:** see [`android/README.md`](android/README.md). Root is not required.

## Privacy and ethics

- The detector analyses band power only. Saved clips are band-limited to 17–23 kHz first, so speech is never stored.
- Only test emitters and sonar against devices and spaces you own or are authorised to test. Don't jam or emit in shared spaces.
- Pets, and some people, can hear 17–23 kHz.

## Roadmap

- [ ] Hardware validation write-up with measured accuracy
- [ ] Detection map: geotag where beacons are heard
- [ ] Encrypted messages over sound (ML-KEM + AES-GCM), NFC key pairing
- [ ] Acoustic distance-bounding against car-key relay attacks
- [ ] Always-on background service (root / Magisk module)

## About

Built by **Melvin Raju** ([GitHub](https://github.com/melvin018)), security operations moving into threat and risk analysis.
Built on a Nothing Phone (1). Not affiliated with or endorsed by Nothing Technology. MIT licensed.
