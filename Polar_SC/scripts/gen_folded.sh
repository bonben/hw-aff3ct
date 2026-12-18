#!/bin/bash
# Génère le SystemVerilog du décodeur à liste replié : gen_folded.sh <nom> <N> <K> <qc> <qi> <qp> <L> <P> <F> [fichier CRC]
# Sortie : VERILOG/<nom>/ et VERILOG/<nom>/PROGRAM (cycles du microprogramme)
set -e
. "$(dirname "$0")/env.sh"
name=$1; N=$2; K=$3; qc=$4; qi=$5; qp=$6; L=$7; P=$8; F=$9; crc=${10}
out=$ROOT/VERILOG/$name
rm -rf "$out"; mkdir -p "$out"
cd "$ROOT/CHISEL"
sbt -batch "runMain PolarSC.GenFolded --frozen $ROOT/data/frozen_N${N}_K${K}.txt --qc $qc --qi $qi --qp $qp --list $L --p $P --fmax $F ${crc:+--crc $crc} --out $out" > "$out/gen.log" 2>&1 || { tail -30 "$out/gen.log"; exit 1; }
grep -o 'PROGRAM=[0-9]*' "$out/gen.log" | cut -d= -f2 > "$out/PROGRAM"
grep -A1 'microprogramme' "$out/gen.log"
