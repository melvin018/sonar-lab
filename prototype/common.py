"""Shared signal tools for Sonar Lab.

All audio runs at 48 kHz. The working band is 17-23 kHz: above most adult
hearing, below the 24 kHz Nyquist limit of a 48 kHz phone/laptop codec.
"""
import hashlib
import hmac
import os

import numpy as np
from scipy import signal

FS = 48_000          # sample rate (Hz)
C = 343.0            # speed of sound in air at ~20 C (m/s)
BAND = (17_000, 23_000)

_SOS = signal.butter(6, BAND, btype="bandpass", fs=FS, output="sos")


def _fade(x, ms=0.5):
    """Raised-cosine fade in/out so the speaker doesn't click (clicks are audible)."""
    n = max(1, min(len(x) // 2, int(FS * ms / 1000)))
    ramp = 0.5 - 0.5 * np.cos(np.linspace(0, np.pi, n))
    w = np.ones(len(x))
    w[:n] = ramp
    w[-n:] = ramp[::-1]
    return x * w


def _sweep(f0, f1, dur):
    t = np.arange(int(FS * dur)) / FS
    return signal.chirp(t, f0, t[-1], f1, method="linear")


def plain_chirp(f0=18_000, f1=22_000, dur=0.010):
    """Standard 10 ms up-chirp. Anyone can copy it, so it can be spoofed."""
    return _fade(_sweep(f0, f1, dur)).astype(np.float32)


def keyed_chirp(key: bytes, counter: int, n_seg=32, seg_dur=0.001, f0=18_000):
    """Spoof-resistant pulse (32 ms).

    HMAC-SHA256(key, counter) gives 4 bits per 1 ms segment:
      2 bits -> which 1 kHz sub-band (18-19, 19-20, 20-21, 21-22 kHz)
      1 bit  -> sweep up or down
      1 bit  -> polarity (+/-)
    A new counter every ping means a new waveform every ping, so a listener
    without the key can't predict or forge it, and the matched filter
    suppresses anything that isn't the exact expected pulse.
    """
    digest = hmac.new(key, counter.to_bytes(8, "big"), hashlib.sha256).digest()
    bits = np.unpackbits(np.frombuffer(digest, np.uint8))
    segs = []
    for i in range(n_seg):
        b = bits[4 * i:4 * i + 4]
        lo = f0 + (int(b[0]) * 2 + int(b[1])) * 1000
        s = _sweep(lo, lo + 1000, seg_dur) if b[2] else _sweep(lo + 1000, lo, seg_dur)
        segs.append(_fade(s if b[3] else -s, 0.1))
    return np.concatenate(segs).astype(np.float32)


def bandpass(x):
    return signal.sosfiltfilt(_SOS, x)


def matched_filter(rec, ref):
    """Envelope of the cross-correlation. Index i = ref starting at sample i."""
    c = signal.correlate(bandpass(rec), ref, mode="valid", method="fft")
    return np.abs(signal.hilbert(c))


def load_or_create_key(path):
    """32-byte secret shared by the devices that should trust each other."""
    if os.path.exists(path):
        with open(path, "rb") as f:
            key = f.read()
        if len(key) < 16:
            raise SystemExit(f"{path} is too short to be a key.")
        return key
    key = os.urandom(32)
    with open(path, "wb") as f:
        f.write(key)
    try:
        os.chmod(path, 0o600)
    except OSError:
        pass
    print(f"[key] created new key at {path} (keep it private)")
    return key


def get_sd():
    try:
        import sounddevice as sd
        return sd
    except Exception as e:  # PortAudio missing, no device, etc.
        raise SystemExit(f"Audio not available ({e}).\n"
                         "Install with: pip install sounddevice  "
                         "(Linux also needs: sudo apt install libportaudio2)")
