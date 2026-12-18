#!/bin/bash
# Génère le SystemVerilog du décodeur : gen.sh <nom> <N> <K> <qc> <qi> <budget> [bram]
# FROZEN=<fichier> remplace data/frozen_N<N>_K<K>.txt (code raccourci, par exemple).
# Sortie : VERILOG/<nom>/ et VERILOG/<nom>/LATENCY
set -e
. "$(dirname "$0")/env.sh"
name=$1; N=$2; K=$3; qc=$4; qi=$5; budget=$6; bram=${7:-0}
out=$ROOT/VERILOG/$name
rm -rf "$out"; mkdir -p "$out"
cd "$ROOT/CHISEL"
sbt -batch "runMain PolarSC.GenMain --frozen ${FROZEN:-$ROOT/data/frozen_N${N}_K${K}.txt} --qc $qc --qi $qi --budget $budget --bram $bram --ffmax ${FFMAX:-2} --g ${GMODE:-0} $GARGS --out $out" > "$out/gen.log" 2>&1 || { tail -30 "$out/gen.log"; exit 1; }
grep -o 'LATENCY=[0-9]*' "$out/gen.log" | cut -d= -f2 > "$out/LATENCY"
echo "$name : latence $(cat "$out/LATENCY") cycles, $(cat "$out"/*.sv | wc -l) lignes"
