#!/bin/bash
# Refait le code polaire (400,320) raccourci, décodeur SC entièrement déroulé, sur xcvu13p-figd2104-2-e :
#   repro_400_320.sh [courbe|circuit|tout]   (défaut : tout)
# courbe  : taux d'erreur du modèle exact du matériel, results/sc_N512_M400_K320_q4_6.dat (quelques minutes)
# circuit : génération Chisel, simulation xsim contre le modèle (2000 trames), placement-routage hors contexte à 2,0 ns
# Demande le banc compilé (voir README, section Banc), Java 17 et sbt, et Vivado 2024.1 (scripts/env.sh).
set -e
cd "$(dirname "$0")/.."
quoi=${1:-tout}
B=bench/build/polar_sc_bench
C="--N 512 --M 400 --K 320 --design-ebn0 5"
if [ "$quoi" = courbe ] || [ "$quoi" = tout ]; then
  $B $C --qc 4 --qi 6 --scale 4 --ebn0 3:0.5:7 --max-fe 100 --max-frames 100000000 --out results/sc_N512_M400_K320_q4_6.dat
fi
if [ "$quoi" = circuit ] || [ "$quoi" = tout ]; then
  $B $C --dump-frozen data/frozen_N512_M400_K320.txt
  export FFMAX=4 GMODE=2
  FROZEN=$PWD/data/frozen_N512_M400_K320.txt GARGS="--short 112" scripts/gen.sh s400_b1 512 320 4 6 1 900
  BARGS="--M 400 --design-ebn0 5 --scale 4" scripts/sim.sh s400_b1 512 320 4 6 2000 5.0
  PART=xcvu13p-figd2104-2-e scripts/ooc.sh s400_b1 2.0 impl
fi
