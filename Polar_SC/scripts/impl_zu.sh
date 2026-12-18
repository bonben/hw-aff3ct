#!/bin/bash
# Bitstream pour la TySOM-3A-ZU19EG (bitstream et .hwh pour PYNQ) :
#   impl_zu.sh <nom> <N> <K> <qc> <qi> <budget> <bram> <ii> <mult> <outdiv> [directive] [Eb/N0 de la ROM]
# f rapide = 100 * mult / outdiv MHz (VCO = 100 * mult, entre 800 et 1600 MHz). Sortie : VERILOG/<nom>/top.bit, top.hwh
# et results/zu_<nom>.txt
set -e
. "$(dirname "$0")/env.sh"
name=$1; N=$2; K=$3; qc=$4; qi=$5; budget=$6; bram=$7; ii=$8; mult=$9; outdiv=${10}; pdir=${11:-Default}; ebn0=${12:-4.0}
w=$ROOT/VERILOG/$name; rm -rf "$w"; mkdir -p "$w"
(cd "$ROOT/CHISEL" && sbt -batch "runMain PolarSC.ZuMain --frozen $ROOT/data/frozen_N${N}_K${K}.txt --qc $qc --qi $qi --budget $budget --bram $bram --ii $ii --ffmax ${FFMAX:-2} --g ${GMODE:-0} $GARGS --mult $mult --div 1 --outdiv $outdiv --out $w" > "$w/gen.log" 2>&1) || { tail -30 "$w/gen.log"; exit 1; }
grep -o 'LATENCY=[0-9]*' "$w/gen.log" | cut -d= -f2 > "$w/LATENCY"
grep -o 'FAST_MHZ=[0-9,.]*' "$w/gen.log" | cut -d= -f2 | tr , . > "$w/FAST_MHZ"
"$ROOT/bench/build/${BENCH:-polar_sc_bench}" $BARGS --N $N --K $K --qc $qc --qi $qi --scale ${SCALE:-2.5} --dump-vectors "$w/rom" --n-vectors 64 --vectors-ebn0 $ebn0
r=$POLAR_SC_RDIR/zu_$name
$SSH "rm -rf $r; mkdir -p $r"
tar cf - -C "$w" $(cd "$w"; ls *.sv rom_*.hex) -C "$ROOT/VIVADO" zu_impl.tcl zu_top.sv zu.xdc | $SSH "tar xf - -C $r"
t0=$(date +%s)
out=$ROOT/results/zu_$name.txt
$SSH "$RENV; cd $r && nice vivado -mode batch -nojournal -source zu_impl.tcl -tclargs $pdir > run.log 2>&1; \
  grep -E '^ERROR|^RESULTAT' run.log | sort | uniq -c | head -8; \
  grep -E '^\| (CLB LUTs|  LUT as Logic|  LUT as Memory|CLB Registers|Block RAM Tile)' util_impl.rpt | cut -c1-70; \
  grep -A3 'Total On-Chip Power' power.rpt | head -2" > "$out" 2>&1
echo "f=$(cat "$w/FAST_MHZ") MHz, intervalle $ii, latence $(cat "$w/LATENCY"), durée $(( $(date +%s) - t0 )) s" >> "$out"
$SSH "cd $r && tar cf - top.bit top.hwh util_impl.rpt util_hier.rpt timing.rpt paths.rpt power.rpt 2>/dev/null" | tar xf - -C "$w" 2>/dev/null
[ -s "$w/top.bit" ] || echo "pas de bitstream" >> "$out"
echo "== $name"; cat "$out"
