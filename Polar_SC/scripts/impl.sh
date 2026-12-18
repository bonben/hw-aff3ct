#!/bin/bash
# Bitstream de la carte complète :
#   impl.sh <nom> <N> <K> <qc> <qi> <budget> <bram> <mult> <div> <outdiv> [directive] [Eb/N0 de la ROM]
# f rapide = 100 * mult / (div * outdiv) MHz. Sortie : VERILOG/<nom>/top.bit et results/impl_<nom>.txt
set -e
. "$(dirname "$0")/env.sh"
name=$1; N=$2; K=$3; qc=$4; qi=$5; budget=$6; bram=$7; mult=$8; div=$9; outdiv=${10}; pdir=${11:-Default}; ebn0=${12:-2.0}
w=$ROOT/VERILOG/$name; rm -rf "$w"; mkdir -p "$w"
(cd "$ROOT/CHISEL" && sbt -batch "runMain PolarSC.TopMain --frozen $ROOT/data/frozen_N${N}_K${K}.txt --qc $qc --qi $qi --budget $budget --bram $bram --ffmax ${FFMAX:-2} --g ${GMODE:-0} $GARGS --mult $mult --div $div --outdiv $outdiv --out $w" > "$w/gen.log" 2>&1) || { tail -30 "$w/gen.log"; exit 1; }
grep -o 'LATENCY=[0-9]*' "$w/gen.log" | cut -d= -f2 > "$w/LATENCY"
grep -o 'FAST_MHZ=[0-9,.]*' "$w/gen.log" | cut -d= -f2 | tr , . > "$w/FAST_MHZ"
"$ROOT/bench/build/${BENCH:-polar_sc_bench}" $BARGS --N $N --K $K --qc $qc --qi $qi --scale ${SCALE:-2.5} --dump-vectors "$w/rom" --n-vectors 64 --vectors-ebn0 $ebn0
r=$POLAR_SC_RDIR/impl_$name
$SSH "rm -rf $r; mkdir -p $r"
tar cf - -C "$w" $(cd "$w"; ls *.sv rom_*.hex) -C "$ROOT/VIVADO" impl.tcl nexys_a7.xdc | $SSH "tar xf - -C $r"
t0=$(date +%s)
out=$ROOT/results/impl_$name.txt
$SSH "$RENV; cd $r && nice vivado -mode batch -nojournal -source impl.tcl -tclargs $pdir > run.log 2>&1; \
  grep -E '^ERROR|^RESULTAT|CRITICAL WARNING' run.log | sort | uniq -c | head -8; \
  grep -E '^\| (Slice LUTs|  LUT as Logic|  LUT as Memory|Slice Registers|Block RAM Tile)' util_impl.rpt | cut -c1-70; \
  grep -A3 'Total On-Chip Power' power.rpt | head -2; grep -B2 -A12 'Pulse Width' timing.rpt | grep -E 'WPWS|^ +-?[0-9]' | head -4" > "$out" 2>&1
echo "f=$(cat "$w/FAST_MHZ") MHz, latence $(cat "$w/LATENCY"), durée $(( $(date +%s) - t0 )) s" >> "$out"
$SSH "cd $r && tar cf - top.bit util_impl.rpt util_hier.rpt timing.rpt paths.rpt power.rpt 2>/dev/null" | tar xf - -C "$w" 2>/dev/null
[ -s "$w/top.bit" ] || echo "pas de bitstream" >> "$out"
echo "== $name"; cat "$out"
