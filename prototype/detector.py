"""Acoustic IDS: watches 17-23 kHz and flags what's using it.

Detects
  tone_beacon     steady narrowband tone(s)    -> tracking beacons
  fsk_data_like   2+ tones switching           -> data over sound / exfil
  active_sonar    repeating broadband pulses   -> someone else's sonar

Privacy: only frequency-band power is analysed. No audio is ever saved,
and everything below 17 kHz (speech) is thrown away before analysis.

Usage
  python detector.py                      # live from the default mic
  python detector.py --wav capture.wav    # analyse a 48 kHz WAV file
  python detector.py --log detections.jsonl
"""
import argparse
import json
import queue
import time
from collections import deque
from datetime import datetime, timezone

import numpy as np
from scipy import ndimage, signal
from scipy.io import wavfile

from common import BAND, FS, get_sd

BLOCK = 4096                 # ~85 ms per frame
WINDOW = 24                  # ~2 s of history
LEARN_FRAMES = 12            # first ~1 s learns the room's noise floor
MIN_FRAMES = 8               # need ~0.7 s of history before classifying
FLOOR_MIN = 1e-5             # stops digital silence giving absurd SNR

MITRE = {
    "fsk_data_like": "T1011 Exfiltration Over Other Network Medium (closest fit)",
    "active_sonar": "Reconnaissance / sensing (no direct ATT&CK technique)",
    "tone_beacon": "Cross-device tracking (privacy threat, outside ATT&CK)",
}


class Detector:
    def __init__(self, snr_db=15.0, cooldown_s=5.0):
        self.snr_db = snr_db
        self.cooldown_s = cooldown_s
        f = np.fft.rfftfreq(BLOCK, 1 / FS)
        self.mask = (f >= BAND[0]) & (f <= BAND[1])
        self.f = f[self.mask]
        self.win = signal.get_window("hann", BLOCK)
        self.floor = None
        self._learn = []
        self.frames = 0
        self.peaks = deque(maxlen=WINDOW)     # per-frame list of peak freqs
        self.bursts = deque(maxlen=WINDOW)    # per-frame broadband flag
        self.last = {}

    def process(self, block, t):
        spec = np.abs(np.fft.rfft(block * self.win)) ** 2
        band = spec[self.mask] + 1e-20
        self.frames += 1
        if self.frames <= LEARN_FRAMES:
            # Median across ~1 kHz of neighbouring bins removes narrow tones,
            # and the minimum over frames removes pulses, so a beacon that is
            # already on when we start can't hide inside the "room noise".
            self._learn.append(ndimage.median_filter(band, size=91, mode="nearest"))
            if self.frames == LEARN_FRAMES:
                # median over frames ignores pulses that come and go
                self.floor = np.maximum(np.median(self._learn, axis=0), FLOOR_MIN)
            return []

        snr = 10 * np.log10(band / self.floor)
        hot = snr > self.snr_db
        # Broadband = energy spread across the band (a chirp), not piled up
        # around a few tones. Tone switches splatter energy sideways, so we
        # also require that the top peaks DON'T hold most of the excess energy.
        excess = np.clip(band - self.floor, 0, None)
        top = np.argsort(excess)[::-1][:3]
        near = np.zeros_like(excess, dtype=bool)
        for i in top:
            near[max(0, i - 10):i + 11] = True
        concentration = excess[near].sum() / (excess.sum() + 1e-20)
        broadband = (np.mean(snr > self.snr_db / 2) > 0.3) and concentration < 0.5

        if broadband:
            freqs = []
        else:
            idx, _ = signal.find_peaks(snr, height=self.snr_db,
                                       distance=max(1, int(200 / (FS / BLOCK))))
            idx = idx[np.argsort(snr[idx])[::-1][:3]]
            freqs = [round(self.f[i] / 50) * 50 for i in idx]
        self.peaks.append(freqs)
        self.bursts.append(broadband)

        # learn slowly, and only from bins that aren't currently "signal"
        upd = ~hot & ~broadband
        self.floor[upd] = np.maximum(0.98 * self.floor[upd] + 0.02 * band[upd], FLOOR_MIN)
        if len(self.peaks) < MIN_FRAMES:
            return []

        return self._classify(t, float(snr.max()))

    def _clusters(self):
        counts = {}
        for fr in self.peaks:
            for f in set(fr):
                key = next((k for k in counts if abs(k - f) <= 100), f)
                counts[key] = counts.get(key, 0) + 1
        return {k: v for k, v in counts.items() if v >= 3}

    def _classify(self, t, peak_snr):
        events = []
        bursts = list(self.bursts)
        n_burst = sum(bursts)
        # pulsed = bursts that come and go, not one long broadband noise
        edges = sum(1 for a, b in zip(bursts, bursts[1:]) if b and not a)
        if n_burst >= 3 and edges >= 2:
            events.append(("active_sonar", [], peak_snr))
        else:
            cl = self._clusters()
            if len(cl) >= 2:
                events.append(("fsk_data_like", sorted(cl), peak_snr))
            elif len(cl) == 1:
                recent = list(self.peaks)[-3:]
                f0 = next(iter(cl))
                if len(recent) == 3 and all(any(abs(f - f0) <= 100 for f in fr)
                                            for fr in recent):
                    events.append(("tone_beacon", [f0], peak_snr))

        out = []
        for kind, freqs, s in events:
            if t - self.last.get(kind, -1e9) >= self.cooldown_s:
                self.last[kind] = t
                out.append({
                    "ts": datetime.now(timezone.utc).isoformat(timespec="seconds"),
                    "t_s": round(t, 2),
                    "type": kind,
                    "freqs_hz": [int(f) for f in freqs],
                    "snr_db": round(s, 1),
                    "mitre": MITRE[kind],
                })
        return out


def blocks_from_wav(path):
    rate, data = wavfile.read(path)
    if rate != FS:
        raise SystemExit(f"{path} is {rate} Hz; need {FS} Hz.")
    if data.ndim > 1:
        data = data[:, 0]
    if data.dtype.kind == "i":
        data = data / np.iinfo(data.dtype).max
    data = data.astype(np.float64)
    for i in range(0, len(data) - BLOCK + 1, BLOCK):
        yield i / FS, data[i:i + BLOCK]


def blocks_live():
    sd = get_sd()
    q = queue.Queue()

    def cb(indata, frames, tinfo, status):
        q.put(indata[:, 0].copy())

    t0 = time.time()
    with sd.InputStream(samplerate=FS, channels=1, blocksize=BLOCK,
                        dtype="float32", callback=cb):
        print("Listening on 17-23 kHz... Ctrl+C to stop (first second learns the room)")
        while True:
            yield time.time() - t0, q.get().astype(np.float64)


def run(blocks, log_path=None, quiet=False, snr_db=15.0):
    det = Detector(snr_db=snr_db)
    found = []
    log = open(log_path, "a") if log_path else None
    try:
        for t, block in blocks:
            for ev in det.process(block, t):
                found.append(ev)
                if not quiet:
                    print(f"[ALERT] {ev['type']:<14} t={ev['t_s']:>6}s  "
                          f"freqs={ev['freqs_hz']}  snr={ev['snr_db']} dB")
                if log:
                    log.write(json.dumps(ev) + "\n")
                    log.flush()
    except KeyboardInterrupt:
        pass
    finally:
        if log:
            log.close()
    return found


def main():
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--wav", help="analyse a 48 kHz WAV instead of the mic")
    ap.add_argument("--log", default="detections.jsonl", help="JSON-lines alert log")
    ap.add_argument("--snr", type=float, default=15.0, help="alert threshold (dB)")
    args = ap.parse_args()
    src = blocks_from_wav(args.wav) if args.wav else blocks_live()
    found = run(src, args.log, snr_db=args.snr)
    if args.wav:
        print(f"{len(found)} alert(s). Log: {args.log}")


if __name__ == "__main__":
    main()
