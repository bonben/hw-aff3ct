#!/bin/bash
# Lance VIVADO/ooc.tcl sur la machine distante pour VERILOG/<nom> : ooc.sh <nom> <période ns> <synth|impl|reimpl|reimplw> [directive de placement] [directive de routage] ; PART=<composant> (défaut : Artix-7 de la Nexys)
# Résultat : results/ooc_<nom>_<période>.txt
. "$(dirname "$0")/env.sh"
name=$1; period=$2; stage=$3; pdir=${4:-Default}; rdir=${5:-Default}
w=$ROOT/VERILOG/$name; r=$POLAR_SC_RDIR/ooc_${name}_$period$TAG
case "$stage" in reimpl*) ;; *) $SSH "rm -rf $r" ;; esac
$SSH "mkdir -p $r"
tar cf - -C "$w" $(cd "$w"; ls *.sv) -C "$ROOT/VIVADO" ooc.tcl | $SSH "tar xf - -C $r"
t0=$(date +%s)
$SSH "$RENV; cd $r && nice vivado -mode batch -nojournal -source ooc.tcl -tclargs $period $stage $pdir ${PART:-xc7a100tcsg324-1} $rdir > run.log 2>&1; \
  grep -E '^ERROR|^RESULTAT' run.log | head -5; grep -E '^\\| (CLB Registers|Slice Registers)' util_synth.rpt | cut -c1-70; f=util_impl.rpt; [ -f \$f ] || f=util_synth.rpt; \
  grep -E '^\| (Slice LUTs|CLB LUTs|  LUT as Logic|  LUT as Memory|    LUT as Shift Register|Slice Registers|Block RAM Tile|F7 Muxes)' \$f | cut -c1-70" \
  > "$ROOT/results/ooc_${name}_$period$TAG.txt" 2>&1
echo "durée $(( $(date +%s) - t0 )) s, latence $(cat "$w/LATENCY")" >> "$ROOT/results/ooc_${name}_$period$TAG.txt"
echo "== $name $period $stage"; cat "$ROOT/results/ooc_${name}_$period$TAG.txt"
