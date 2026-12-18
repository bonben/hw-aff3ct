# Environnement commun aux scripts : Java et sbt en local, Vivado sur une machine distante par ssh.
# POLAR_SC_HOST : machine qui a Vivado ; POLAR_SC_VIVADO : son settings64.sh ; POLAR_SC_RDIR : dossier de travail distant.
# Réglages propres à la machine (serveur de licences, cluster) : scripts/local.sh, hors dépôt, lu s'il existe.
[ -f "$(dirname "${BASH_SOURCE[0]}")/local.sh" ] && . "$(dirname "${BASH_SOURCE[0]}")/local.sh"
export JAVA_HOME=${JAVA_HOME:-/usr/lib/jvm/java-17-openjdk-amd64}
export PATH=$JAVA_HOME/bin:$HOME/.local/opt/sbt-1.10.7/sbt/bin:$PATH
# Par défaut : le Vivado local s'il existe (~/Xilinx, toutes familles dont Zynq UltraScale+), sinon la machine de TP (Artix-7, Zynq-7000).
if [ -z "$POLAR_SC_HOST" ] && [ -f "$HOME/Xilinx/Vivado/2024.1/settings64.sh" ]; then
  POLAR_SC_HOST=local; POLAR_SC_VIVADO=${POLAR_SC_VIVADO:-$HOME/Xilinx/Vivado/2024.1/settings64.sh}; POLAR_SC_RDIR=${POLAR_SC_RDIR:-$HOME/.cache/polar_sc}
fi
POLAR_SC_HOST=${POLAR_SC_HOST:?POLAR_SC_HOST : machine qui a Vivado (ou installer Vivado 2024.1 dans ~/Xilinx)}
POLAR_SC_VIVADO=${POLAR_SC_VIVADO:-/opt/img/Vivado2024.1/Vivado/2024.1/settings64.sh}
POLAR_SC_RDIR=${POLAR_SC_RDIR:-/tmp/polar_sc_$USER}
# POLAR_SC_LICENSE : serveur de licences Xilinx (port@machine) ; sans lui, seule la licence gratuite sert.
POLAR_SC_LICENSE=${POLAR_SC_LICENSE:-}
# POLAR_SC_HOST=local : Vivado installé sur cette machine (POLAR_SC_VIVADO pointe alors vers son settings64.sh).
# En local, tout ce qui passe par $SSH (Vivado, xsim) tourne dans un groupe de contrôle plafonné en mémoire
# (POLAR_SC_MEM, défaut 28G) : au-delà, c'est ce travail que le noyau arrête, pas le reste de la machine.
# Les gros circuits (liste sur (2048,1723)) dépassent ce plafond : les envoyer sur MINOS (ooc_minos.sh).
if [ "$POLAR_SC_HOST" = local ]; then SSH="systemd-run --user --scope -q -p MemoryMax=${POLAR_SC_MEM:-28G} -p MemorySwapMax=1G bash -c"; else
SSH="ssh -o BatchMode=yes -o ControlMaster=auto -o ControlPath=$HOME/.ssh/cm-%r@%h:%p -o ControlPersist=20h $POLAR_SC_HOST"
fi
# Vivado 2024.1 demande libtinfo.so.5, absente des Ubuntu récentes : lien vers la version 6 dans le dossier de travail.
# HOME est déplacé pour ne pas dépendre du home réseau. Vivado exige la locale en_US.UTF-8 : créée dans le dossier de
# travail si le système ne l'a pas.
RENV="mkdir -p $POLAR_SC_RDIR/lib $POLAR_SC_RDIR/home $POLAR_SC_RDIR/locale; ln -sf /lib/x86_64-linux-gnu/libtinfo.so.6 $POLAR_SC_RDIR/lib/libtinfo.so.5; locale -a | grep -qi 'en_US.utf' || { [ -d $POLAR_SC_RDIR/locale/en_US.UTF-8 ] || localedef -i en_US -f UTF-8 $POLAR_SC_RDIR/locale/en_US.UTF-8; export LOCPATH=$POLAR_SC_RDIR/locale; }; export HOME=$POLAR_SC_RDIR/home LD_LIBRARY_PATH=$POLAR_SC_RDIR/lib XILINXD_LICENSE_FILE=$POLAR_SC_LICENSE; source $POLAR_SC_VIVADO"
ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
