# Carte complète : synthèse, placement-routage, bitstream.
# vivado -mode batch -source impl.tcl -tclargs [directive de placement]
set pdir [expr {[llength $argv] > 0 ? [lindex $argv 0] : "Default"}]
set_param general.maxThreads 8
read_verilog -sv [glob *.sv]
read_xdc nexys_a7.xdc
synth_design -top PolarSCTop -part xc7a100tcsg324-1
report_utilization -file util_synth.rpt
opt_design
place_design -directive $pdir
phys_opt_design
route_design
phys_opt_design
report_utilization -file util_impl.rpt
report_utilization -hierarchical -hierarchical_depth 2 -file util_hier.rpt
report_timing_summary -file timing.rpt
report_timing -max_paths 5 -file paths.rpt
report_clocks -file clocks.rpt
report_power -file power.rpt
write_checkpoint -force top.dcp
write_bitstream -force top.bit
set wns  [get_property SLACK [get_timing_paths -max_paths 1 -setup]]
set whs  [get_property SLACK [get_timing_paths -max_paths 1 -hold]]
puts "RESULTAT wns=$wns whs=$whs"
