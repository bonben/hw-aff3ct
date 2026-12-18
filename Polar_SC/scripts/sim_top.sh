#!/bin/bash
# Simule la carte complète VERILOG/<nom> (avec MMCM et UART) : sim_top.sh <nom> <N> <K> <qc> <qi>
set -e
. "$(dirname "$0")/env.sh"
name=$1; N=$2; K=$3; qc=$4; qi=$5
w=$ROOT/VERILOG/$name
"$ROOT/bench/build/${BENCH:-polar_sc_bench}" $BARGS --N $N --K $K --qc $qc --qi $qi --dump-vectors "$w/rom" --n-vectors 64 --vectors-ebn0 ${6:-2.0}
r=$POLAR_SC_RDIR/simtop_$name
$SSH "rm -rf $r; mkdir -p $r"
tar cf - -C "$w" $(cd "$w"; ls *.sv rom_*.hex) -C "$ROOT/SIM" tb_top.sv | $SSH "tar xf - -C $r"
$SSH "$RENV; cd $r && xvlog -sv *.sv \$XILINX_VIVADO/data/verilog/src/glbl.v > xvlog.log 2>&1 && xelab tb_top glbl -L unisims_ver -timescale 1ns/1ps -generic_top N=$N -generic_top QC=$qc -generic_top NF=${NF:-2} -s sim > xelab.log 2>&1 && xsim sim -R > xsim.log 2>&1; grep -h -E 'RESULTAT|ETAT|ecart|recu|attendu|interne|ERROR' xvlog.log xelab.log xsim.log | head -20"
