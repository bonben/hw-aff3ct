#!/bin/bash
# Simule le coeur TySOM (MMCM, ROM, compteurs) : sim_zu.sh <nom> <N> <K> <qc> <qi> <budget> <bram> <ii> [Eb/N0 de la ROM] [ns de test]
# CORROMPT=1 : fausse un mot attendu de la ROM, le test doit alors compter des écarts.
set -e
. "$(dirname "$0")/env.sh"
name=$1; N=$2; K=$3; qc=$4; qi=$5; budget=$6; bram=$7; ii=$8; ebn0=${9:-4.0}; ns=${10:-40000}
w=$ROOT/VERILOG/$name; rm -rf "$w"; mkdir -p "$w"
(cd "$ROOT/CHISEL" && sbt -batch "runMain PolarSC.ZuMain --frozen $ROOT/data/frozen_N${N}_K${K}.txt --qc $qc --qi $qi --budget $budget --bram $bram --ii $ii --ffmax ${FFMAX:-2} --g ${GMODE:-0} $GARGS --mult ${MULT:-12} --div 1 --outdiv ${OUTDIV:-4} --out $w" > "$w/gen.log" 2>&1) || { tail -30 "$w/gen.log"; exit 1; }
"$ROOT/bench/build/${BENCH:-polar_sc_bench}" $BARGS --N $N --K $K --qc $qc --qi $qi --scale ${SCALE:-2.5} --dump-vectors "$w/rom" --n-vectors 64 --vectors-ebn0 $ebn0
[ -n "$CORROMPT" ] && sed -i '7s/^\(.\)/f/;7s/^f\(.\)\(.*\)$/0\1\2/' "$w/rom_cw.hex" && sed -i '9s/.$/5/;10s/.$/a/' "$w/rom_cw.hex"
r=$POLAR_SC_RDIR/simzu_$name
$SSH "rm -rf $r; mkdir -p $r"
tar cf - -C "$w" $(cd "$w"; ls *.sv rom_*.hex) -C "$ROOT/SIM" tb_zu.sv | $SSH "tar xf - -C $r"
$SSH "$RENV; cd $r && xvlog -sv *.sv \$XILINX_VIVADO/data/verilog/src/glbl.v > xvlog.log 2>&1 && xelab tb_zu glbl -L unisims_ver -timescale 1ns/1ps -generic_top RUN_NS=$ns -s sim > xelab.log 2>&1 && xsim sim -R > xsim.log 2>&1; grep -h -E 'RESULTAT|ETAT|ERROR' xvlog.log xelab.log xsim.log | head -20"
