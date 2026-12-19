# Sonar Lab

Acoustic sensing and counter-surveillance with an ordinary speaker and microphone.
Near-ultrasonic band (17–23 kHz). Python prototype → Android (Nothing Phone 1) port.

| Tool | What it does |
|---|---|
| `sonar.py` | Active sonar. Pings, listens, reports distance to the nearest object. `--keyed` uses HMAC-signed pulses that reject spoofed echoes. |
| `detector.py` | Acoustic IDS. Flags tracking beacons, FSK data transmission (air-gap exfil style) and other active sonar. JSON-lines alerts with ATT&CK mapping. Never stores audio. |
| `decode_fsk.py` | Blind FSK decoder: finds the two tones, measures the speed, syncs on the preamble and recovers the hidden text (`--wav FILE` or `--listen SECS`). |
| `emitter.py` | Red-team test emitter. Fires beacon / FSK test pattern / sonar pulses at **your own** detector to measure what it catches. |
| `tests/selftest.py` | Hardware-free checks (simulated room, spoofing, detector false alarms). |

## Setup
```bash
pip install numpy scipy sounddevice
# Linux only: sudo apt install libportaudio2
python tests/selftest.py        # should print ALL PASS
```

## Try it without hardware
```bash
python sonar.py calibrate --simulate -1
python sonar.py ping --simulate 0.8 --spoof            # plain pulses: fooled (reports 0.35 m)
python sonar.py calibrate --simulate -1 --keyed
python sonar.py ping --simulate 0.8 --spoof --keyed    # keyed pulses: real target 0.80 m
python emitter.py fsk --out fsk.wav && python detector.py --wav fsk.wav
```

## Run it for real (laptop)
1. Volume ~50%, speaker and mic pointing the same way, nothing in front.
2. `python sonar.py calibrate` (add `--keyed` if you'll ping keyed)
3. Put your hand / a book in front: `python sonar.py ping --live`
4. Detector + emitter on **two devices you own**: `python detector.py` on one, `python emitter.py beacon` on the other.
5. Purple-team loop: lower `--volume`, change `--baud`/`--freq` until the detector misses → write a better rule → repeat.

Expect ~0.15–2 m range. Some laptop mics/speakers roll off above 20 kHz — if nothing shows up, try `--snr 10` on the detector and raise the volume a little.

## How it works
- **Ranging:** matched filter (cross-correlation) of the recording against the sent pulse. The direct speaker→mic leak is fitted and subtracted, then distance = echo delay × 343 m/s ÷ 2. An empty-room baseline removes walls/furniture.
- **Keyed pulses:** `HMAC-SHA256(key, counter)` picks sub-band, sweep direction and polarity for 32 × 1 ms segments. New waveform every ping; without `sonar.key` an attacker's injected echo doesn't correlate. Shared key lives in `sonar.key` (git-ignored).
- **Detection:** 85 ms FFT frames in 17–23 kHz against a learned noise floor (tone- and pulse-robust). Steady tone → beacon; 2+ alternating tones → FSK; repeating broadband bursts → sonar.

## Rules
- Test only against devices you own. No inaudible-command or jamming tests on anyone else's equipment or in shared spaces.
- The detector analyses band power only and drops everything below 17 kHz (speech). Don't add audio recording.
- Pets and some people can hear 17–23 kHz.

## Roadmap
- [x] Python prototype: sonar, keyed pulses, detector, emitter, self-test
- [ ] Kotlin Android app (AudioTrack/AudioRecord, `UNPROCESSED` mic source, foreground service)
- [ ] Glyph Developer Kit alerts + flip-to-arm sentry mode
- [ ] Encrypted messages over sound (ML-KEM + AES-GCM), NFC key pairing
- [ ] Acoustic distance-bounding vs car-key relay attacks
- [ ] Root/Magisk module: boot-time system service

Built on a Nothing Phone (1). Not affiliated with or endorsed by Nothing Technology.
