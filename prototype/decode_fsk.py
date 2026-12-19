"""FSK decoder: turns a 2-tone near-ultrasonic transmission back into text.

Works blind: it finds the two tones, measures the symbol rate from the
preamble, syncs on it, and reads 8-bit ASCII. Built for Sonar Lab's test
pattern (2-FSK, 1010... preamble, MSB-first bytes); real-world beacons use
their own proprietary encodings and won't decode with this.

  python decode_fsk.py --wav capture.wav        # decode a 48 kHz recording
  python decode_fsk.py --listen 8               # record 8 s from the mic, then decode
  python decode_fsk.py --wav capture.wav --save capture  # (live mode) also keep the WAV
"""
import argparse

import numpy as np
from scipy import signal
from scipy.io import wavfile

from common import BAND, FS, bandpass, get_sd

PREAMBLE = [1, 0] * 8


def find_tones(x):
    """Two strongest, well-separated peaks in 17-23 kHz."""
    f, p = signal.welch(x, FS, nperseg=8192)
    m = (f >= BAND[0]) & (f <= BAND[1])
    f, p = f[m], p[m]
    i1 = int(np.argmax(p))
    far = np.abs(f - f[i1]) > 300
    if not far.any():
        return None
    i2 = int(np.argmax(np.where(far, p, 0)))
    floor = np.median(p)
    if p[i1] < 30 * floor or p[i2] < 30 * floor or p[i2] < p[i1] * 0.05:
        return None                       # no tones standing clearly above the noise
    return tuple(sorted((float(f[i1]), float(f[i2]))))


def tone_track(x, f0, f1, win=96):
    """Per-sample +1 when f1 dominates, -1 when f0 does (2 ms sliding windows)."""
    t = np.arange(len(x)) / FS
    k = np.ones(win) / win
    def power(f):
        i = signal.lfilter(k, 1, x * np.cos(2 * np.pi * f * t))
        q = signal.lfilter(k, 1, x * np.sin(2 * np.pi * f * t))
        return i * i + q * q
    p0, p1 = power(f0), power(f1)
    tot = p0 + p1
    # quiet parts set the noise level; if there are none, compare to the loudest part
    active = tot > min(10 * np.percentile(tot, 10), 0.05 * np.percentile(tot, 99)) + 1e-12
    return np.sign(p1 - p0), active


def symbol_len(track, active):
    """Shortest common run length between tone switches = one symbol."""
    s = track[active]
    edges = np.flatnonzero(np.diff(s) != 0)
    runs = np.diff(edges)
    runs = runs[runs > 48]                 # ignore flicker (< 1 ms)
    if len(runs) < 8:
        return None
    short = np.sort(runs)[: max(4, len(runs) // 3)]
    n = float(np.median(short))
    # refine with every run: each run is a whole number of symbols
    k = np.maximum(1, np.round(runs / n))
    return float(runs.sum() / k.sum())


def decode(x):
    x = bandpass(np.asarray(x, dtype=np.float64))
    tones = find_tones(x)
    if tones is None:
        return {"ok": False, "why": "no two-tone FSK signal found in 17-23 kHz"}
    f0, f1 = tones
    track, active = tone_track(x, f0, f1)
    n = symbol_len(track, active)
    if n is None:
        return {"ok": False, "why": "tones found but no clear symbol timing", "tones": tones}
    baud = FS / n
    start = int(np.flatnonzero(active)[0]) if active.any() else 0

    best = None
    step = max(1, int(n) // 8)
    for off in range(0, int(n), step):              # try sub-symbol phase offsets
        centers = (start + off + n / 2 + n * np.arange(int((len(x) - start) / n))).astype(int)
        centers = centers[centers < len(x)]
        bits = [1 if track[c] > 0 else 0 for c in centers if active[c]]
        for i in range(len(bits) - len(PREAMBLE)):  # sync on the preamble
            if bits[i:i + len(PREAMBLE)] == PREAMBLE:
                body = bits[i + len(PREAMBLE):]
                chars = []
                for b in range(0, len(body) - 7, 8):
                    v = int("".join(map(str, body[b:b + 8])), 2)
                    if v == 0b10101010:            # next repetition's preamble
                        break
                    chars.append(chr(v) if 32 <= v < 127 else "?")
                text = "".join(chars)
                score = sum(c != "?" for c in text)
                if best is None or score > best[0]:
                    best = (score, text)
                break
    if best is None:
        return {"ok": False, "why": "no preamble found (not this protocol?)", "tones": tones, "baud": baud}
    return {"ok": True, "text": best[1], "tones": tones, "baud": round(baud, 1)}


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--wav", help="48 kHz WAV to decode")
    ap.add_argument("--listen", type=float, metavar="SECS", help="record from the mic, then decode")
    ap.add_argument("--save", help="(with --listen) also save the recording as NAME.wav")
    args = ap.parse_args()
    if args.wav:
        rate, x = wavfile.read(args.wav)
        if rate != FS:
            raise SystemExit(f"{args.wav} is {rate} Hz; need {FS} Hz")
        if x.ndim > 1:
            x = x[:, 0]
        if x.dtype.kind == "i":
            x = x / np.iinfo(x.dtype).max
    elif args.listen:
        sd = get_sd()
        print(f"Recording {args.listen:.0f} s... start the transmission now")
        x = sd.rec(int(FS * args.listen), samplerate=FS, channels=1, dtype="float32", blocking=True)[:, 0]
        if args.save:
            wavfile.write(args.save + ".wav", FS, (x * 32767).astype(np.int16))
    else:
        raise SystemExit("use --wav FILE or --listen SECS")
    r = decode(x)
    if r["ok"]:
        print(f"Tones: {r['tones'][0]:.0f} / {r['tones'][1]:.0f} Hz   Speed: {r['baud']} baud")
        print(f"Decoded: {r['text']}")
    else:
        print("Could not decode:", r["why"])


if __name__ == "__main__":
    main()
