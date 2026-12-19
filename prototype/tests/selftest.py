"""Hardware-free checks. Run: python tests/selftest.py"""
import os
import sys

import numpy as np

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
os.chdir(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

import detector  # noqa: E402
import emitter   # noqa: E402
import sonar     # noqa: E402
from common import FS  # noqa: E402

rng = np.random.default_rng(1)
ok = True


def check(name, cond, detail=""):
    global ok
    ok &= bool(cond)
    print(f"{'PASS' if cond else 'FAIL'}  {name}  {detail}")


class A:  # minimal args stand-in
    def __init__(self, keyed):
        self.keyed, self.volume = keyed, 0.5


def sim_reading(dist, spoof, keyed):
    base = sonar.run_pings(A(keyed), sonar.Sim(None, False), 16)
    prof = sonar.run_pings(A(keyed), sonar.Sim(dist, spoof, seed=7), 4)
    return sonar.find_target(prof, base)


# --- sonar ---
for true_d in (0.4, 0.8, 1.5):
    d, _ = sim_reading(true_d, False, False)
    check(f"sonar plain   target {true_d} m", d is not None and abs(d - true_d) < 0.03,
          f"-> {d:.3f} m" if d else "-> none")
d, _ = sim_reading(0.8, False, True)
check("sonar keyed   target 0.8 m", d is not None and abs(d - 0.8) < 0.03,
      f"-> {d:.3f} m" if d else "-> none")
d, _ = sim_reading(0.8, True, False)
check("spoof vs PLAIN fools it (expected)", d is not None and abs(d - 0.35) < 0.05,
      f"-> {d:.3f} m (fake object)" if d else "-> none")
d, _ = sim_reading(0.8, True, True)
check("spoof vs KEYED rejected", d is not None and abs(d - 0.8) < 0.03,
      f"-> {d:.3f} m (real object)" if d else "-> none")


# --- detector ---
def room(secs):
    """Background: broadband hiss + loud low-frequency 'speech/music' energy."""
    n = int(FS * secs)
    t = np.arange(n) / FS
    low = 0.3 * np.sin(2 * np.pi * 220 * t) * (1 + np.sin(2 * np.pi * 3 * t))
    return low + rng.normal(0, 0.003, n)


def detect(sig):
    blocks = ((i / FS, sig[i:i + detector.BLOCK])
              for i in range(0, len(sig) - detector.BLOCK + 1, detector.BLOCK))
    return {e["type"] for e in detector.run(blocks, quiet=True)}


def with_signal(s, lead=1.5):
    x = room(lead + len(s) / FS)
    x[int(lead * FS):] += s
    return x


for k in range(5):
    got = detect(room(8))
    check(f"detector quiet room #{k + 1} -> no alerts", got == set(), str(got))
for name, sig, want in [
    ("beacon", emitter.tone(19_500, 4) * 0.05, "tone_beacon"),
    ("fsk", emitter.fsk(5, baud=10) * 0.05, "fsk_data_like"),
    ("sonar", emitter.sonar(4) * 0.2, "active_sonar"),
]:
    got = detect(with_signal(sig))
    check(f"detector {name:<7}-> {want}", got == {want}, str(got))

print("\nALL PASS" if ok else "\nSOME FAILED")
sys.exit(0 if ok else 1)
