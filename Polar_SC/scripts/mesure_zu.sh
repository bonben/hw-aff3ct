#!/bin/bash
# Charge VERILOG/<nom>/top.bit sur la TySOM et mesure à pleine cadence : mesure_zu.sh <nom> [secondes]
# TYSOM : adresse ssh de la carte (tysom), sudo sans mot de passe requis.
set -e
. "$(dirname "$0")/env.sh"
name=$1; dur=${2:-10}; T=${TYSOM:-tysom}
w=$ROOT/VERILOG/$name
ssh -o BatchMode=yes $T "mkdir -p polar_sc"
scp -q -o BatchMode=yes "$w/top.bit" $T:polar_sc/$name.bit
scp -q -o BatchMode=yes "$w/top.hwh" $T:polar_sc/$name.hwh
scp -q -o BatchMode=yes "$ROOT/scripts/tysom_test.py" $T:polar_sc/
ssh -o BatchMode=yes $T "cd polar_sc && sudo -n bash -c '. /etc/profile.d/pynq_venv.sh; . /etc/profile.d/xrt_setup.sh 2>/dev/null; python3 tysom_test.py $name.bit $dur' 2>&1 | grep -v Warning" | tee "$ROOT/results/mesure_zu_$name.txt"
