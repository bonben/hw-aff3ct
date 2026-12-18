#!/bin/bash
# Soumet VIVADO/ooc.tcl sur un cluster Slurm, par la commande `minos` (sbatch, sans GPU), pour VERILOG/<nom> :
#   ooc_minos.sh <nom> <période ns> <synth|impl|reimpl|reimplw> [directive de placement] [directive de routage]
# TAG=<suffixe> distingue deux essais du même décodeur (autre composant, par exemple). PART=<composant> ; MEM (défaut 64G), CPUS (défaut 16), NOEUD, DUREE (défaut 24:00:00).
# Réglages dans scripts/local.sh : MINOS_BASE (dossier partagé du cluster, qui contient Vivado2024.1/Vivado/2024.1 et
# reçoit le dossier de travail polar_sc), NOEUD (noeud à grande mémoire), POLAR_SC_LICENSE (serveur de licences).
# Le résultat se relève ensuite avec : ooc_minos.sh --releve <nom> <période>  (écrit results/ooc_<nom>_<période>.txt)
set -e
ROOT=$(cd "$(dirname "$0")/.." && pwd)
[ -f "$ROOT/scripts/local.sh" ] && . "$ROOT/scripts/local.sh"
B=${MINOS_BASE:?MINOS_BASE : dossier partagé du cluster}; W=$B/polar_sc; V=$B/Vivado2024.1/Vivado/2024.1
if [ "$1" = --releve ]; then
  name=$2; period=$3; r=$W/ooc_${name}_$period$TAG
  ssh -o BatchMode=yes minos "cd $r && { grep -E '^ERROR|^RESULTAT' run.log | grep -v 'Key has expired' | head -5; grep -E '^\| (CLB Registers|Slice Registers)' util_synth.rpt | cut -c1-70; f=util_impl.rpt; [ -f \$f ] || f=util_synth.rpt; \
    grep -E '^\| (Slice LUTs|CLB LUTs|  LUT as Logic|  LUT as Memory|    LUT as Shift Register|Slice Registers|CLB Registers|Block RAM Tile|F7 Muxes)' \$f | cut -c1-70; }" \
    2>&1 | grep -vE '^Could not chdir|bashrc' | awk '!v[$0]++' > "$ROOT/results/ooc_${name}_$period$TAG.txt"
  echo "MINOS, latence $(cat "$ROOT/VERILOG/$name/LATENCY")" >> "$ROOT/results/ooc_${name}_$period$TAG.txt"
  echo "== $name $period"; cat "$ROOT/results/ooc_${name}_$period$TAG.txt"; exit 0
fi
name=$1; period=$2; stage=$3; pdir=${4:-Default}; rdir=${5:-Default}
w=$ROOT/VERILOG/$name; r=$W/ooc_${name}_$period$TAG
case "$stage" in reimpl*) ;; *) ssh -o BatchMode=yes minos "rm -rf $r" ;; esac
ssh -o BatchMode=yes minos "mkdir -p $r $W/lib $W/home"
tar cf - -C "$w" $(cd "$w"; ls *.sv) -C "$ROOT/VIVADO" ooc.tcl | ssh -o BatchMode=yes minos "tar xf - -C $r"
~/.local/bin/minos submit -g none -c ${CPUS:-16} -m ${MEM:-64G} -t ${DUREE:-24:00:00} --node ${NOEUD:?NOEUD : noeud du cluster} -n ooc_${name}_$period$TAG -- \
  "ln -sf /lib/x86_64-linux-gnu/libtinfo.so.6 $W/lib/libtinfo.so.5; locale -a | grep -qi 'en_US.utf' || { [ -d $W/locale/en_US.UTF-8 ] || { mkdir -p $W/locale; localedef -i en_US -f UTF-8 $W/locale/en_US.UTF-8; }; export LOCPATH=$W/locale; }; \
   export HOME=$W/home LD_LIBRARY_PATH=$W/lib XILINXD_LICENSE_FILE=$POLAR_SC_LICENSE XILINX_VIVADO=$V PATH=$V/bin:\$PATH; \
   cd $r && vivado -mode batch -nojournal -source ooc.tcl -tclargs $period $stage $pdir ${PART:-xc7a100tcsg324-1} $rdir > run.log 2>&1; tail -3 run.log"
