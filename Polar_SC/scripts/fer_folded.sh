#!/bin/bash
# Courbe de taux d'erreur du décodeur à liste replié (modèle exact) contre le SCL d'AFF3CT flottant et quantifié,
# code (2048,1723) avec CRC-32 : fer_folded.sh <L> <fmax> <fils> "<Eb/N0>:<trames fausses>:<trames max> ..."
# Un point par appel du banc (arrêt à tant de trames fausses du modèle ou tant de trames) ; résultat trié par Eb/N0
# dans results/sclf_N2048_L<L>_q4_6_f<fmax>.dat
. "$(dirname "$0")/env.sh"
L=$1; F=$2; T=$3; pts=$4
out=$ROOT/results/sclf_N2048_L${L}_q4_6_f$F.dat
tmp=$(mktemp)
for pt in $pts; do
  IFS=: read e fe fr <<< "$pt"
  "$ROOT/bench/build/polar_scl_folded_bench" --N 2048 --K 1755 --crc 32-GZIP --design-ebn0 4.5 --qc 4 --qi 6 --scale 4 --qp 8 \
    --L $L --fmax $F --threads $T --ebn0 $e --max-fe $fe --max-frames $fr > $tmp.pt
  head -2 $tmp.pt > $tmp.head; tail -n +3 $tmp.pt >> $tmp
  { cat $tmp.head; sort -n $tmp; } > "$out"
done
rm -f $tmp $tmp.pt $tmp.head
cat "$out"
