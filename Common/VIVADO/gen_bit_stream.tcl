# vivado -mode batch -source gen_bit_stream.tcl my_project

# Définir les variables du projet

set top_module "Top_FPGA"
set project_name [lindex $argv 0]
set verilog_path [lindex $argv 1]
set xdc_path  [lindex $argv 2]

set part_name "xc7a100tcsg324-1"
set_part $part_name

# Ajouter des fichiers Verilog au projet
# (Chisel 6 génère du SystemVerilog .sv, les versions précédentes du .v)
set v_files  [glob -nocomplain $verilog_path/*.v]
set sv_files [glob -nocomplain $verilog_path/*.sv]
if { [llength $v_files]  > 0 } { read_verilog $v_files }
if { [llength $sv_files] > 0 } { read_verilog -sv $sv_files }

read_xdc $xdc_path/nexysA7.xdc

# Spécifier le module top
set_property top $top_module [current_fileset]

# Lancer la synthèse
synth_design -top $top_module

# Lancer l'implémentation (placement et routage)
opt_design
place_design
route_design

# Générer le bitstream
write_bitstream -force ./$project_name.bit