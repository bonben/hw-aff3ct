#!/bin/bash
# Simule VERILOG/<nom> (décodeur replié) avec xsim (local ou distant, voir env.sh) :
# sim_folded.sh <nom> <N> <K> <qc> <qi> [nb vecteurs] [Eb/N0] ; BARGS : options du banc (--L, --qp, --fmax, --crc, ...)
set -e
. "$(dirname "$0")/env.sh"
name=$1; N=$2; K=$3; qc=$4; qi=$5; nv=${6:-200}; ebn0=${7:-4.0}
w=$ROOT/VERILOG/$name
"$ROOT/bench/build/polar_scl_folded_bench" $BARGS --N $N --K $K --qc $qc --qi $qi --dump-vectors "$w/vec" --n-vectors $nv --vectors-ebn0 $ebn0
r=$POLAR_SC_RDIR/sim_$name
$SSH "rm -rf $r; mkdir -p $r"
tar cf - -C "$w" $(cd "$w"; ls *.sv vec_*.hex) -C "$ROOT/SIM" tb_folded.sv | $SSH "tar xf - -C $r"
$SSH "$RENV; cd $r && xvlog -sv *.sv > xvlog.log 2>&1 && xelab tb_folded -timescale 1ns/1ps -generic_top N=$N -generic_top QC=$qc -generic_top NV=$nv -s sim > xelab.log 2>&1 && xsim sim -R > xsim.log 2>&1; grep -h -E 'RESULTAT|ecart|ERROR' xvlog.log xelab.log xsim.log | head -20"
