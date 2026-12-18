#!/usr/bin/env python3
"""Pilote le test à pleine cadence du décodeur SC sur la carte.

  fpga_test.py etat               lit l'état
  fpga_test.py test <secondes>    lance le test, attend, l'arrête, affiche trames, écarts et débit mesuré

Le FPGA rejoue en boucle 64 trames bruitées stockées en ROM, une par cycle d'horloge rapide, et compare
chaque mot décodé à celui du modèle logiciel. Le débit est mesuré avec l'horloge de l'ordinateur.
"""
import argparse, glob, struct, sys, time
import serial


def port_default():
    p = glob.glob("/dev/serial/by-id/*Digilent*if01*")
    return p[0] if p else "/dev/ttyUSB1"


def status(s):
    s.reset_input_buffer()
    s.write(b"\x02")
    r = s.read(16)
    if len(r) != 16 or r[15] != 0xA5:
        sys.exit(f"réponse d'état invalide : {r.hex()}")
    frames = int.from_bytes(r[0:6], "little")
    errs, lat = struct.unpack("<IH", r[6:12])
    return dict(frames=frames, errs=errs, latency=lat, n=1 << r[12], qc=r[13] >> 4, qi=r[13] & 15,
                running=bool(r[14] & 1), sticky=bool(r[14] & 2))


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("cmd", choices=["etat", "test"])
    ap.add_argument("seconds", nargs="?", type=float, default=10.0)
    ap.add_argument("--port", default=port_default())
    ap.add_argument("--baud", type=int, default=1000000)
    ap.add_argument("--k", type=int, default=None, help="bits d'information (défaut N/2)")
    a = ap.parse_args()
    s = serial.Serial(a.port, a.baud, timeout=2)
    try:
        s.set_low_latency_mode(True)
    except Exception:
        pass
    if a.cmd == "etat":
        print(status(s))
        return
    s.write(b"\x04")
    time.sleep(0.05)
    s.write(b"\x03")
    s.flush()
    t0 = time.monotonic()
    time.sleep(a.seconds)
    a1 = status(s)                      # instantané pendant que le test tourne
    t1 = time.monotonic()
    s.write(b"\x04")
    time.sleep(0.1)
    st = status(s)
    n, k = st["n"], a.k or st["n"] // 2
    rate = a1["frames"] / (t1 - t0)     # trames par seconde, à quelques ms près sur la durée
    print(f"N={n} qc={st['qc']} qi={st['qi']} latence={st['latency']} cycles")
    print(f"trames testées : {st['frames']}  ({st['frames'] * n:.3e} bits codés)")
    print(f"trames en écart avec le modèle : {st['errs']}")
    print(f"cadence mesurée : {rate / 1e6:.2f} M trames/s, soit {rate * n / 1e9:.1f} Gb/s codés, {rate * k / 1e9:.1f} Gb/s d'information")
    sys.exit(1 if st["errs"] or st["frames"] == 0 else 0)


if __name__ == "__main__":
    main()
