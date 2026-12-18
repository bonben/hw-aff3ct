#!/usr/bin/env python3
"""Mesure à pleine cadence sur la TySOM (à lancer sur la carte, en root, dans l'environnement PYNQ).
   tysom_test.py <bitstream.bit> [secondes] : charge le bitstream (le .hwh de même nom doit être à côté), lance le
   test, puis lit les compteurs deux fois à `secondes` d'écart pour mesurer la cadence réelle."""
import sys, time
from pynq import Overlay, MMIO
from pynq.ps import Clocks

bit = sys.argv[1]
dur = float(sys.argv[2]) if len(sys.argv) > 2 else 10.0
ol = Overlay(bit)
Clocks.fclk0_mhz = 100
g = [MMIO(ol.ip_dict[f"axi_gpio_{i}"]["phys_addr"], 0x1000) for i in range(4)]
CTRL = (g[0], 0x0)
STAT = [(g[0], 0x8), (g[1], 0x0), (g[1], 0x8), (g[2], 0x0), (g[2], 0x8), (g[3], 0x0)]
rd = lambda i: STAT[i][0].read(STAT[i][1])
wr = lambda v: CTRL[0].write(CTRL[1], v)

def snap(ctrl):
    """Bascule la demande d'instantané et attend l'accusé ; rend (trames, écarts, heure)."""
    before = rd(1) >> 31
    ctrl ^= 2
    wr(ctrl)
    t = time.monotonic()
    for _ in range(1000):
        if (rd(1) >> 31) != before:
            break
    else:
        raise RuntimeError("pas d'accusé de l'instantané")
    s1 = rd(1)
    return ctrl, ((s1 & 0xFFFF) << 32) | rd(0), rd(2), t

wr(4); time.sleep(0.05); wr(0)          # remise à zéro du MMCM
for _ in range(200):
    if rd(1) >> 29 & 1: break
    time.sleep(0.01)
s3, s4, s5 = rd(3), rd(4), rd(5)
assert s4 >> 24 == 0x5C, f"identifiant inattendu : {s4:08x}"
n, ii, lat = 1 << (s3 & 15), (s3 >> 4) & 0xFFF, s3 >> 16
L, k, qc, qi = (s4 >> 16) & 255, (s4 >> 12) & 15, (s4 >> 8) & 15, (s4 >> 4) & 15
print(f"fclk0={Clocks.fclk0_mhz:.3f} MHz verrou={rd(1) >> 29 & 1} N={n} L={L} k={k} qc={qc} qi={qi} intervalle={ii} latence={lat} f_prevue={s5 / 1000:.3f} MHz")
time.sleep(0.2)                         # remplissage du pipeline avant le départ
ctrl = 1
wr(ctrl)
time.sleep(0.5)
ctrl, f0, e0, t0 = snap(ctrl)
time.sleep(dur)
ctrl, f1, e1, t1 = snap(ctrl)
wr(0)
fps = (f1 - f0) / (t1 - t0)
print(f"RESULTAT trames={f1} ecarts={e1} collant={rd(1) >> 30 & 1} duree={t1 - t0:.3f} s trames_par_s={fps:.4e} "
      f"f_mesuree={fps * ii / 1e6:.2f} MHz debit_code={fps * n / 1e9:.3f} Gb/s")
