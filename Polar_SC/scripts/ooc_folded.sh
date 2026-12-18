#!/bin/bash
# Synthèse (et placement-routage) hors contexte du décodeur replié VERILOG/<nom> (Vivado local ou distant, voir env.sh) :
# ooc_folded.sh <nom> <période ns> <synth|impl> [directive de placement] [directive de synthèse] ; PART=<composant> (défaut : Artix-7 de la Nexys) ; attend 20 Go de mémoire disponible avant de lancer
# Résultat : results/oocf_<nom>_<période>.txt
. "$(dirname "$0")/env.sh"
name=$1; period=$2; stage=$3; pdir=${4:-Default}
w=$ROOT/VERILOG/$name; r=$POLAR_SC_RDIR/oocf_${name}_$period
$SSH "rm -rf $r; mkdir -p $r"
tar cf - -C "$w" $(cd "$w"; ls *.sv) -C "$ROOT/VIVADO" ooc_folded.tcl | $SSH "tar xf - -C $r"
while [ "$(free -g | awk '/^Mem/ {print $7}')" -lt 20 ]; do sleep 60; done
t0=$(date +%s)
$SSH "$RENV; cd $r && nice vivado -mode batch -nojournal -source ooc_folded.tcl -tclargs $period $stage $pdir ${PART:-xc7a100tcsg324-1} ${5:-Default} > run.log 2>&1; \
  grep -E '^ERROR|^RESULTAT' run.log | head -5; f=util_impl.rpt; [ -f \$f ] || f=util_synth.rpt; \
  grep -E '^\| (Slice LUTs|CLB LUTs|  LUT as Logic|  LUT as Memory|Slice Registers|CLB Registers|Block RAM Tile|URAM|F7 Muxes)' \$f | cut -c1-70" \
  > "$ROOT/results/oocf_${name}_$period.txt" 2>&1
echo "composant ${PART:-xc7a100tcsg324-1}, placement $pdir, synthèse ${5:-Default}, durée $(( $(date +%s) - t0 )) s, microprogramme $(cat "$w/PROGRAM") cycles" >> "$ROOT/results/oocf_${name}_$period.txt"
echo "== $name $period $stage"; cat "$ROOT/results/oocf_${name}_$period.txt"
