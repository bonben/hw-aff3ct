# Polar_SC : décodeur polaire SC déroulé sur Nexys A7, et son banc AFF3CT

Décodeur à annulation successive (SC) entièrement déroulé et pipeliné : un mot de code entre et un mot de code
sort à chaque cycle d'horloge. Le débit codé vaut donc N fois la fréquence d'horloge.

## Contenu

| Dossier | Rôle |
|---|---|
| `bench/` | Banc C++ : chaîne AFF3CT (source, codeur systématique, BPSK, AWGN), décodeurs SC d'AFF3CT, modèle exact du matériel, FPGA par port série |
| `CHISEL/` | Générateur Chisel 6.6 du décodeur (`SCDecoder.scala`), carte complète (`Top.scala`) |
| `SIM/` | Bancs xsim : décodeur seul contre le modèle, carte complète avec dialogue UART |
| `VIVADO/` | Scripts Tcl (hors contexte, carte complète) et contraintes Nexys A7 |
| `scripts/` | Enchaînements : génération, simulation, synthèse, test sur carte |
| `data/` | Bits gelés exportés par le banc |
| `results/` | Résultats de simulation et de synthèse |
| `report/` | Rapport (LaTeX) |
| `bitstreams/` | Bitstreams mesurés sur la Nexys A7-100T |

## Banc

```bash
cmake -S ~/Projects/aff3ct -B bench/build-aff3ct -DCMAKE_BUILD_TYPE=Release -DAFF3CT_COMPILE_EXE=OFF \
      -DAFF3CT_COMPILE_STATIC_LIB=ON -DSPU_STACKTRACE=OFF -DCMAKE_CXX_FLAGS="-funroll-loops -march=native"
cmake --build bench/build-aff3ct -j
cmake -S bench -B bench/build && cmake --build bench/build
bench/build/polar_sc_bench --help
```

Sans `--fpga`, la simulation est répartie sur tous les coeurs. Avec `--fpga <port>`, la carte est dans la boucle
et chaque mot décodé est comparé à celui du modèle.

## Décodeur

- LLR en signe + module, zéro signé. Canal sur `qc` bits, calculs internes sur `qi` bits avec saturation.
- Élagage : taux 0, taux 1, SPC ; un fils gauche de taux 0 réduit g à une addition (noeuds à répétition).
- Registres insérés automatiquement : chaque opération a un coût en niveaux de logique, et un registre est posé
  quand le cumul dépasserait `budget`. Les signaux en avance passent par des lignes à retard (registres, SRL ou
  mémoires bloc pour les plus longues).

```bash
scripts/gen.sh essai 1024 512 3 4 2 120     # nom, N, K, qc, qi, budget, mémoires bloc admises
scripts/sim.sh essai 1024 512 3 4           # xsim contre le modèle
scripts/ooc.sh essai 3.3 impl               # surface et fréquence, hors contexte
scripts/impl.sh carte 1024 512 3 4 2 120 6 1 2.5   # bitstream : f = 100 * 6 / (1 * 2.5) = 240 MHz
```

Vivado tourne sur une machine distante par ssh (`scripts/env.sh`).

## Carte

Protocole UART, 1 Mbaud, un octet de commande :

| Commande | Effet |
|---|---|
| `0x01` + N octets | décode une trame (bit 7 = signe, bits faibles = module) ; réponse : N/8 octets, mot de code |
| `0x02` | état, 16 octets : trames testées, trames en écart, latence, log2 N, qc et qi, drapeaux, `0xA5` |
| `0x03`, `0x04` | lance, arrête le test à pleine cadence |

```bash
openFPGALoader -b nexys_a7_100 VERILOG/carte/top.bit
scripts/fpga_test.py test 10
bench/build/polar_sc_bench --fpga /dev/ttyUSB1 --baud 1000000 --qc 3 --qi 4 --scale 2.5 --ebn0 2:0.5:3
```

## Résultats sur la Nexys A7-100T

Circuit retenu : code (512, 256), canal 3 bits, interne 4 bits, budget 2, sans mémoire bloc, 200 MHz, soit
102,4 Gb/s codés, 0 écart sur 6,0e10 trames, tension du coeur 0,954 V (`bitstreams/p512_q4_b2_200MHz.bit`).

Le débit est borné par l'alimentation de la carte : la tension du coeur baisse avec le débit et passe sous 0,95 V
au-delà d'environ 110 Gb/s en 4 bits internes. `scripts/mesure.sh <nom> [durée]` charge un bitstream, lance le
test et relève tension et température par le capteur interne (`scripts/xadc.sh`). Ne pas laisser tourner le test
d'un circuit N=1024 : le FPGA chauffe vite. Détail dans `report/rapport.pdf`.

Code (1024, 512) sur la même carte (canal 3 bits, calcul direct de g, 2 secondes de test, alimentation USB puis
externe 5 V 4 A : la tension du coeur en test est la même à 2 mV près, c'est le régulateur de la carte qui la fixe) :

| Bits internes | Budget | MHz | Débit codé | Latence | LUT | Bascules | Mém. bloc | Marge (ns) | Coeur (V) | Écarts |
|---|---|---|---|---|---|---|---|---|---|---|
| 4 | 4 | 75 | 76,8 Gb/s | 123 | 45 738 | 62 138 | 104,5 | +1,17 | 0,950 | 0 |
| 4 | 4 | 87,5 | 89,6 Gb/s | 123 | 45 674 | 62 130 | 104,5 | +0,95 | 0,942 | 0 |
| 4 | 4 | 100 | 102,4 Gb/s | 123 | 45 676 | 62 130 | 104,5 | +0,63 | 0,934 | 0 |
| 3 | 4 | 100 | 102,4 Gb/s | 123 | 31 181 | 56 367 | 116 | +0,34 | 0,948 | 0 |
| 3 | 3 | 125 | 128,0 Gb/s | 161 | 33 562 | 55 026 | 116 | +0,24 | 0,934 | 0 |
| 4 | 3 | 150 | 153,6 Gb/s | 141 | 56 778 | | | +0,12 | 0,886 | toutes |

Options de génération (variables d'environnement de `gen.sh` et `impl.sh`) : `GMODE` (0 précalcul de g, 1 précalcul
tardif, 2 calcul direct), `FFMAX` (retard jusqu'auquel une ligne reste en bascules), `SCALE` (échelle des vecteurs).

## Décodeur SC à liste (SCL)

Même flot, avec une liste de chemins et un CRC. Rapport commun aux deux décodeurs : `report/rapport.pdf`.

- Banc : `bench/build/polar_scl_bench --N 256 --K 136 --L 2 --qi 5 --qp 6` (`--K` compte les 8 bits de CRC ;
  `--fpga /dev/ttyUSB1 --baud 1000000` met la carte dans la boucle ; `--dump-crc` écrit la matrice du CRC).
- Modèle exact : `bench/src/Decoder_polar_SCL_hw.hpp`. Générateur : `CHISEL/src/main/scala/SCLDecoder.scala`.
- Les scripts servent aux deux décodeurs ; pour la liste, poser avant de les appeler :

```bash
export FFMAX=4 GMODE=2 BENCH=polar_scl_bench BARGS="--L 2 --qp 6" GARGS="--list 2 --qp 6 --crc $PWD/data/crc8_N256_K136.txt"
scripts/gen.sh l2_256_b4 256 136 3 5 4 100
scripts/sim.sh l2_256_b4 256 136 3 5 1000 2.5
scripts/impl.sh s256_b4_112 256 136 3 5 4 100 9 1 8 Default 2.5
```

- Circuit retenu : `bitstreams/scl2_256_q5_b4_112MHz.bit` (N=256, L=2, 112,5 MHz, 28,8 Gb/s codés, 0 écart sur
  3,4e10 trames, coeur à 0,954 V en test).
- Liste L=4 du (2048,1723) avec CRC-32, semi-déroulée (une trame tous les 64 cycles, `--fast 1`), hors contexte sur
  xcvu13p-figd2104-2-e : 697 734 LUT (40 %), 290 250 bascules, aucune mémoire bloc, latence 145 cycles. Période de
  8,0 ns non tenue (marge -4,434 ns), 80,4 MHz estimés, soit 2,57 Gb/s codés et 2,16 Gb/s d'information. Chemin
  critique : 11 niveaux de LUT, 93 % de routage (`results/ooc_u4_2048_i64_8.0_vu13p.txt`). La synthèse demande 149 Go
  de mémoire.

## Décodeur SC à liste replié

- Générateur : `CHISEL/src/main/scala/SCLFolded.scala` (un chemin de données réutilisé, microprogramme tiré des bits
  gelés). Modèle exact : `bench/src/Decoder_polar_SCL_folded_hw.hpp`, banc `polar_scl_folded_bench`, banc xsim
  `SIM/tb_folded.sv`. Paramètres : L (liste), p (LLR traités par chemin et par cycle), f (taille maximale d'une
  feuille rapide, f <= p).
- Code (2048,1723) avec CRC-32 (K = 1755 positions non gelées), qc=4, qi=6, qp=8 :

```bash
export POLAR_SC_RDIR=$HOME/.cache/polar_sc_folded PART=xczu19eg-ffvb1517-2-i
scripts/gen_folded.sh fd_2048_l8 2048 1755 4 6 8 8 16 16 $PWD/data/crc32_N2048_K1755.txt   # L=8, p=16, f=16
BARGS="--L 8 --qp 8 --fmax 16 --crc 32-GZIP --design-ebn0 4.5 --scale 4" scripts/sim_folded.sh fd_2048_l8 2048 1755 4 6 300 3.75
scripts/ooc_folded.sh fd_2048_l8 5.2 impl          # results/oocf_<nom>_<période>.txt
scripts/fer_folded.sh 8 16 12 "4.0:100:1e7"         # results/sclf_N2048_L8_q4_6_f16.dat
```

- Placement-routage hors contexte sur xczu19eg-ffvb1517-2-i (Vivado 2024.1). Cycles : moyenne mesurée en xsim, entre
  l'entrée et la sortie d'une trame, vérification du CRC comprise. Fréquence tenue : 1/période d'un essai à marge
  positive ; estimée : 1/(période - WNS) d'un essai à marge négative. Tous ces circuits donnent 0 écart avec le modèle
  en xsim (300 trames à 3,75 dB en L=8 ; 300 trames à 3,5 dB pour L=32 p=16, 200 pour L=32 p=8).

| L | p | f | LUT | bascules | BRAM | MHz | cycles | débit codé | débit d'information |
|---|---|---|---|---|---|---|---|---|---|
| 8 | 8 | 8 | 19 697 | 16 701 | 65,5 | 200,0 tenue | 7 230 | 56,7 Mb/s | 47,7 Mb/s |
| 8 | 16 | 16 | 34 934 | 17 239 | 38 | 192,3 tenue | 4 042 | 97,4 Mb/s | 82,0 Mb/s |
| 8 | 32 | 16 | 45 661 | 17 342 | 65,5 | 126,5 estimée | 3 489 | 74,3 Mb/s | 62,5 Mb/s |
| 8 | 32 | 32 | 72 280 | 18 176 | 65,5 | 122,0 estimée | 2 639 | 94,7 Mb/s | 79,7 Mb/s |
| 32 | 8 | 8 | 133 531 | 25 229 | 128 | 90,9 tenue | 13 658 | 13,6 Mb/s | 11,5 Mb/s |
| 32 | 16 | 16 | 219 307 | 27 356 | 133 | 74,1 tenue | 7 985 | 19,0 Mb/s | 16,0 Mb/s |

- L=32 ne se route qu'avec `AltSpreadLogic_high` au placement et `AlternateRoutability` en synthèse (sans elles :
  congestion de niveau 6, `results/oocf_fd_2048_l32_6.0.txt`). Chemin critique de toutes les configurations : lecture
  des LLR, multiplexeur de pointeurs, somme des pénalités de taux 0 (`penR`).
- Taux d'erreur : `results/sclf_N2048_L<L>_q4_6_f<f>.dat`. En L=32 les feuilles rapides (au plus 8 candidats par
  chemin) coûtent : à 4,0 dB, 5,6e-4 pour f=16 contre 2,6e-4 pour le SCL quantifié d'AFF3CT ; f=4 ramène à 3,0e-4
  (`results/sclf_N2048_L32_diagnostic_4.0dB.txt`).

## Code raccourci (400,320) et (512,410) sur VU13P

Le code polaire (400,320) est un code mère de 512 raccourci : les 112 dernières positions du mot de code ne sont pas
transmises, les 112 derniers bits u sont gelés, et le décodeur reçoit ces positions comme des LLR saturés positifs
(`bench/src/Shortening.hpp`, option `--M 400` du banc, option `--short 112` du générateur). Bits gelés par approximation
gaussienne à Eb/N0 = 5 dB. Décodeur : SC seul, sans liste ni CRC, entièrement déroulé (un mot de code par cycle), LLR du
canal sur 4 bits, LLR internes sur 6 bits, module = floor(4 |y| + 0,5), canal BPSK sur AWGN.

Tout refaire (courbe, génération, simulation contre le modèle, placement-routage) :

```bash
scripts/repro_400_320.sh        # ou : courbe, circuit
```

Résultats (placement-routage hors contexte du décodeur seul, Vivado 2024.1, période demandée 2,0 ns, tenue partout) :

| Code | Étages | LUT | Bascules | BRAM (tuiles) | Latence | fmax estimée | Débit utile à 500 MHz |
|---|---|---|---|---|---|---|---|
| (400,320) | `s400_b1` | 22 388 | 33 459 | 138 | 203 cycles | 562 MHz | 160 Gb/s |
| (400,320) | `s400_b2` | 21 883 | 32 594 | 138 | 181 cycles | 521 MHz | 160 Gb/s |
| (512,410) | `s512_b2` | 22 646 | 36 745 | 148 | 211 cycles | 544 MHz | 205 Gb/s |

Une tuile BRAM vaut deux RAMB18 : 138 tuiles = 134 RAMB36 et 8 RAMB18. Débit utile = K × fréquence. Ces chiffres sont
ceux du décodeur seul : les interfaces qui amènent 400 LLR par cycle ne sont pas comptées.

Taux d'erreur du modèle exact du matériel (le circuit lui est identique au bit près : 2000 trames en xsim, 0 écart),
`results/sc_N512_M400_K320_q4_6.dat` et `results/sc_N512_K410_q4_6.dat` :

| Eb/N0 | FER (400,320) | BER (400,320) | FER (512,410) | BER (512,410) |
|---|---|---|---|---|
| 5,0 dB | 8,6e-4 | 2,4e-5 | 4,4e-4 | 1,0e-5 |
| 5,5 dB | 1,37e-4 | 2,8e-6 | 4,9e-5 | 9,5e-7 |
| 6,0 dB | 1,4e-5 | 2,2e-7 | 3,2e-6 | 5,7e-8 |
| 6,5 dB | 1,6e-6 | 1,7e-8 | 1,4e-7 | 2,3e-9 |

Avec un rendement de 0,8, Es/N0 vaut Eb/N0 moins 0,97 dB : 5,5 dB de Es/N0 correspondent à 6,47 dB de Eb/N0.

### Décodeurs à liste du (400,320)

Même code raccourci, toujours 320 bits d'information, décodé à liste avec un CRC court pris sur les positions non
gelées (K = 324 ou 326). Le CRC est dimensionné par simulation à Eb/N0 = 5 dB : trop long, il coûte plus de rendement
qu'il ne rapporte de sélection. Sans CRC (`--crc none` du banc), la liste n'apporte presque rien à fort rapport signal
sur bruit.

| FER à 5,0 dB | sans CRC | CRC 4 | CRC 5 | CRC 6 | CRC 8 | CRC 11 |
|---|---|---|---|---|---|---|
| L = 2 | 1,7e-4 | 9,8e-5 | 1,0e-4 | 1,5e-4 | 2,4e-4 | 3,1e-4 |
| L = 4 (`--fast 3`) | 1,4e-4 | 1,9e-5 | 1,7e-5 | 9,8e-6 | 2,7e-5 | 3,4e-5 |

Pour L = 4, le nombre de candidats par noeud rapide compte : `--fast 1` perd un facteur 4 à 7 en FER, `--fast 2` est
un peu moins bon que `--fast 3`. Pour L = 2, il est sans effet. Retenus : L = 2 avec CRC 4-ITU (`--fast 1`), L = 4 avec
CRC 6-ITU (`--fast 3`). Courbes : `results/scl_N512_M400_K320_L*_c*_k*.dat`.

| Eb/N0 | SC | L = 2, CRC 4 | L = 4, CRC 6 |
|---|---|---|---|
| 4,0 dB | | 1,35e-2 | 4,9e-3 |
| 4,5 dB | | 1,36e-3 | 3,5e-4 |
| 5,0 dB | 8,6e-4 | 1,04e-4 | 1,2e-5 |
| 5,5 dB | 1,37e-4 | 9,0e-6 | 6,7e-7 |
| 6,0 dB | 1,4e-5 | 2,7e-7 | aucune erreur sur 1,5e7 trames |

Circuits entièrement déroulés, 4 niveaux de LUT par étage, LLR du canal sur 4 bits, internes sur 6, métriques de
chemin sur 8 ; 1000 trames en xsim contre le modèle, 0 écart. Placement-routage hors contexte sur VU13P, période de
3,0 ns tenue :

| Décodeur | LUT | Bascules | BRAM (tuiles) | Latence | fmax estimée | Débit utile à 333 MHz | Eb/N0 pour FER 1,36e-4 |
|---|---|---|---|---|---|---|---|
| SC (`s400_b1`, tenu à 500 MHz) | 22 388 | 33 459 | 138 | 203 cycles | 562 MHz | 160 Gb/s à 500 MHz | 5,5 dB |
| L = 2, CRC 4 (`l2c4_400`) | 50 050 | 69 222 | 212 | 178 cycles | 350 MHz | 107 Gb/s | 4,95 dB |
| L = 4, CRC 6 (`l4c6_400`) | 221 753 | 161 955 | 241 | 211 cycles | 335 MHz | 107 Gb/s | 4,65 dB |

## SC de longueur 4096 sur VU13P

Trois rendements, décodeur SC entièrement déroulé (un mot de code par cycle), LLR du canal sur 4 bits, internes sur 6,
2 niveaux de LUT par étage, lignes à retard en mémoires bloc. Bits gelés : `data/frozen_N4096_K{1024,2048,3072}.txt`
(approximation gaussienne à Eb/N0 = 1,5, 2,5 et 3,5 dB). 500 trames en xsim contre le modèle pour chacun, 0 écart.
Placement-routage hors contexte, période demandée 3,0 ns, tenue par aucun des trois : la fréquence est estimée à
partir de la marge.

| Code | LUT | Bascules | BRAM (tuiles) | Latence | fmax estimée | Débit codé | Débit utile |
|---|---|---|---|---|---|---|---|
| (4096,1024) | 280 197 | 352 677 | 1 626 (60 %) | 1 047 cycles | 298 MHz | 1,22 Tb/s | 305 Gb/s |
| (4096,2048) | 331 204 | 424 603 | 2 275,5 (85 %) | 1 410 cycles | 298 MHz | 1,22 Tb/s | 610 Gb/s |
| (4096,3072) | 294 909 | 411 502 | 2 135 (79 %) | 1 222 cycles | 212 MHz | 0,87 Tb/s | 650 Gb/s |

Les chemins critiques sont du routage, pas du calcul (plus de 93 % du délai) : pointeur de lecture des lignes à retard
en mémoire bloc pour les deux premiers, distribution des LLR d'entrée vers ces mémoires pour le troisième. Les mémoires
occupent 60 à 85 % du composant et sont donc éloignées les unes des autres ; un étage de registres de plus sur ces
signaux devrait rendre la fréquence.

Avec 20 483 ports, le décodeur seul dépasse ce que le placeur de Vivado accepte, même hors contexte. L'étape `reimplw`
de `VIVADO/ooc.tcl` reprend le point de reprise de la synthèse et le place dans une enveloppe qui charge les LLR par
quarts et sort le mot par moitiés ; les ressources rapportées restent celles du décodeur seul.
