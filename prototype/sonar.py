"""Active sonar: ping, listen, measure distance.

Speaker sends a near-ultrasonic pulse, mic records, a matched filter finds
the echoes. Distance is measured from the direct speaker->mic leak (the
first, biggest peak), so unknown audio latency doesn't matter.

Usage
  python sonar.py calibrate                 # room empty in front of device
  python sonar.py ping                      # one reading
  python sonar.py ping --live               # continuous readout
  python sonar.py ping --keyed              # spoof-resistant pulses
  python sonar.py ping --simulate 0.8       # no hardware: fake target at 0.8 m
  python sonar.py ping --simulate 0.8 --spoof            # attacker injects fake echo
  python sonar.py ping --simulate 0.8 --spoof --keyed    # ...and gets rejected
"""
import argparse
import os
import sys
import time

import numpy as np

from common import (C, FS, bandpass, get_sd, keyed_chirp, load_or_create_key,
                    matched_filter, plain_chirp)

LISTEN_S = 0.05        # listen window after the pulse (~8 m round trip)
MAX_RANGE = 3.0        # metres we bother analysing
BLANK_M = 0.12         # ignore echoes closer than this (direct-path ringing)
BASELINE = "baseline.npy"
KEYFILE = "sonar.key"


def build_tx(ref):
    return np.concatenate([ref, np.zeros(int(FS * LISTEN_S), np.float32)])


# ---------- I/O: real hardware or simulation ----------
def ping_hw(tx, volume):
    sd = get_sd()
    rec = sd.playrec((tx * volume).reshape(-1, 1), samplerate=FS, channels=1,
                     dtype="float32", blocking=True)
    return rec[:, 0].astype(np.float64)


class Sim:
    """Fake room: speaker leak + static clutter + optional target + optional attacker."""

    def __init__(self, dist, spoof, seed=0):
        self.dist, self.spoof = dist, spoof
        self.rng = np.random.default_rng(seed)

    def __call__(self, tx, volume):
        lat = 300                                   # pretend audio latency
        rec = np.zeros(len(tx) + lat + 4000)

        def add(sig, delay_s, amp):
            d = lat + int(round(delay_s * FS))
            rec[d:d + len(sig)] += amp * sig

        add(tx, 0.0, 1.0)                           # direct speaker->mic leak
        add(tx, 2 * 1.9 / C, 0.03)                  # wall 1.9 m away (clutter)
        add(tx, 2 * 2.6 / C, 0.02)                  # shelf 2.6 m away (clutter)
        if self.dist is not None:
            add(tx, 2 * self.dist / C, 0.08)        # the target
        if self.spoof:
            # Attacker doesn't know the key, so injects a standard chirp timed
            # to look like an object at 0.35 m, louder than the real echo.
            add(plain_chirp(), 2 * 0.35 / C, 0.25)
        rec += self.rng.normal(0, 0.01, len(rec))
        return rec


# ---------- Analysis ----------
def cancel_direct(rec, ref, d, taps=3):
    """Least-squares fit the direct speaker->mic leak (a few taps around d) and
    subtract it, so its sidelobes don't drown out weak echoes."""
    lo, hi = max(0, d - taps), min(len(rec), d + len(ref) + taps)
    seg = rec[lo:hi]
    X = np.zeros((len(seg), 2 * taps + 1))
    for j in range(2 * taps + 1):
        s = d - taps + j - lo
        if 0 <= s and s + len(ref) <= len(seg):
            X[s:s + len(ref), j] = ref
    coef, *_ = np.linalg.lstsq(X, seg, rcond=None)
    out = rec.copy()
    out[lo:hi] -= X @ coef
    return out


def echo_profile(rec, ref):
    """Echo strength vs distance, normalised to the direct-path peak."""
    rec = bandpass(rec)
    env = matched_filter(rec, ref)
    direct = int(np.argmax(env))
    env_clean = matched_filter(cancel_direct(rec, ref, direct), ref)
    n = int(2 * MAX_RANGE / C * FS)
    prof = env_clean[direct:direct + n]
    prof = np.pad(prof, (0, n - len(prof)))
    return prof / (env[direct] + 1e-12)


def find_target(prof, baseline=None, min_snr=6.0):
    """Strongest echo not explained by the empty-room baseline."""
    diff = prof - baseline if baseline is not None else prof.copy()
    diff = np.clip(diff, 0, None)
    blank = int(2 * BLANK_M / C * FS)
    diff[:blank] = 0
    noise = np.median(diff[blank:]) + 1e-9
    i = int(np.argmax(diff))
    snr = diff[i] / noise
    if snr < min_snr:
        return None, snr
    return i / FS * C / 2, snr


def make_ref(args, key, counter):
    return keyed_chirp(key, counter) if args.keyed else plain_chirp()


def run_pings(args, io, n):
    key = load_or_create_key(KEYFILE) if args.keyed else None
    counter = int(time.time() * 1000)   # never reuse a counter with the same key
    profs = []
    for k in range(n):
        ref = make_ref(args, key, counter + k)
        rec = io(build_tx(ref), args.volume)
        profs.append(echo_profile(rec, ref))
    return np.mean(profs, axis=0)


def main():
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("mode", choices=["calibrate", "ping"])
    ap.add_argument("--live", action="store_true", help="keep pinging")
    ap.add_argument("--keyed", action="store_true", help="use HMAC-keyed chirps")
    ap.add_argument("--pings", type=int, default=4, help="pings averaged per reading")
    ap.add_argument("--volume", type=float, default=0.5, help="0-1, start low")
    ap.add_argument("--simulate", type=float, metavar="DIST",
                    help="no hardware; fake target at DIST metres (use -1 for none)")
    ap.add_argument("--spoof", action="store_true", help="(simulate) inject attacker echo")
    args = ap.parse_args()

    if args.simulate is not None:
        dist = None if args.simulate < 0 or args.mode == "calibrate" else args.simulate
        io = Sim(dist, args.spoof)
        base_path = "baseline_sim.npy"
    else:
        io = ping_hw
        base_path = BASELINE

    if args.mode == "calibrate":
        print("Calibrating: keep the space in front of the device empty...")
        prof = run_pings(args, io, 16)
        np.save(base_path, prof)
        print(f"Saved empty-room baseline to {base_path}")
        return

    baseline = np.load(base_path) if os.path.exists(base_path) else None
    if baseline is None:
        print("(no baseline yet: run 'calibrate' first for better results)")

    while True:
        prof = run_pings(args, io, args.pings)
        dist, snr = find_target(prof, baseline)
        mode = "keyed" if args.keyed else "plain"
        if dist is None:
            print(f"[{mode}] no target (best SNR {snr:.1f})")
        else:
            print(f"[{mode}] target at {dist:.2f} m  (SNR {snr:.1f})")
        sys.stdout.flush()
        if not args.live:
            break
        time.sleep(0.2)


if __name__ == "__main__":
    main()
