#!/bin/bash
# Charge VERILOG/<nom>/top.bit, lance le test à pleine cadence <durée> s et relève tension, température, écarts.
#   mesure.sh <nom> [durée en s, défaut 2]      Résultat ajouté à results/carte.txt
. "$(dirname "$0")/env.sh"
name=$1; dur=${2:-2}; w=$ROOT/VERILOG/$name
[ -s "$w/top.bit" ] && openFPGALoader -b nexys_a7_100 "$w/top.bit" > /dev/null 2>&1 || { echo "pas de bitstream ou échec du chargement"; exit 1; }
sleep 2
idle=$("$ROOT/scripts/xadc.sh")
"$ROOT/scripts/run_ctl.py" start
sleep "$dur"
run=$("$ROOT/scripts/xadc.sh")
st=$("$ROOT/scripts/fpga_test.py" etat)
"$ROOT/scripts/run_ctl.py" stop
{
  echo "== $name  f=$(cat "$w/FAST_MHZ") MHz  latence=$(cat "$w/LATENCY")  $(date +%H:%M)"
  echo "  repos : $idle"
  echo "  test  : $run"
  echo "  $st"
} | tee -a "$ROOT/results/carte.txt"
