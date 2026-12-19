"""Red-team test emitter: fires known signals at YOUR OWN detector.

Adversary emulation for the purple-team loop: emit -> does detector.py
catch it? -> lower --volume / change --baud until it doesn't -> write a
better rule. The FSK payload is a fixed test pattern.

  python emitter.py beacon --freq 19500 --secs 5
  python emitter.py fsk --baud 10 --secs 6
  python emitter.py sonar --secs 5
  python emitter.py fsk --out fsk_test.wav      # write a file instead of playing

Only point this at your own devices. Pets (and some people) can hear 17-23 kHz.
"""
import argparse

import numpy as np
from scipy.io import wavfile

from common import FS, _fade, get_sd, plain_chirp

TEST_PATTERN = "SONARLAB-TEST-0000"


def tone(freq, secs):
    t = np.arange(int(FS * secs)) / FS
    return _fade(np.sin(2 * np.pi * freq * t), 20)


def fsk(secs, f0=18_500, f1=20_500, baud=10):
    bits = [1, 0] * 8                                     # preamble
    for ch in TEST_PATTERN.encode():
        bits += [int(b) for b in f"{ch:08b}"]
    n = int(FS / baud)
    phase, out = 0.0, []
    while sum(len(x) for x in out) < FS * secs:
        for b in bits:
            f = f1 if b else f0
            t = np.arange(n) / FS
            out.append(np.sin(phase + 2 * np.pi * f * t))  # phase-continuous
            phase += 2 * np.pi * f * n / FS
    return _fade(np.concatenate(out)[:int(FS * secs)], 20)


def sonar(secs, interval=0.25):
    sig = np.zeros(int(FS * secs))
    c = plain_chirp()
    for i in range(0, len(sig) - len(c), int(FS * interval)):
        sig[i:i + len(c)] += c
    return sig


def main():
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("kind", choices=["beacon", "fsk", "sonar"])
    ap.add_argument("--secs", type=float, default=5)
    ap.add_argument("--freq", type=float, default=19_500, help="beacon frequency")
    ap.add_argument("--baud", type=float, default=10, help="fsk symbol rate")
    ap.add_argument("--volume", type=float, default=0.3)
    ap.add_argument("--out", help="write WAV instead of playing")
    args = ap.parse_args()

    if args.kind == "beacon":
        sig = tone(args.freq, args.secs)
    elif args.kind == "fsk":
        sig = fsk(args.secs, baud=args.baud)
    else:
        sig = sonar(args.secs)
    sig = (sig * args.volume).astype(np.float32)

    if args.out:
        wavfile.write(args.out, FS, (sig * 32767).astype(np.int16))
        print(f"wrote {args.out}")
    else:
        sd = get_sd()
        print(f"emitting {args.kind} for {args.secs}s at volume {args.volume}...")
        sd.play(sig, FS, blocking=True)


if __name__ == "__main__":
    main()
