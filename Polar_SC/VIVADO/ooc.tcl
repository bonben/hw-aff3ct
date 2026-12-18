# Synthèse et placement-routage hors contexte du décodeur seul, pour explorer surface et fréquence.
# vivado -mode batch -source ooc.tcl -tclargs <période ns> <synth|impl|reimpl> [directive de placement] [composant] [directive de routage]
# reimpl : repart du point de reprise synth.dcp laissé par un passage précédent (évite de resynthétiser).
set period [lindex $argv 0]
set stage  [lindex $argv 1]
set pdir   [expr {[llength $argv] > 2 ? [lindex $argv 2] : "Default"}]
set part   [expr {[llength $argv] > 3 ? [lindex $argv 3] : "xc7a100tcsg324-1"}]
set rdir   [expr {[llength $argv] > 4 ? [lindex $argv 4] : "Default"}]
set_param general.maxThreads 8
set f [open clk.xdc w]
puts $f "create_clock -name clk -period $period \[get_ports clock\]"
close $f
if {$stage eq "reimpl"} {
    open_checkpoint synth.dcp
    create_clock -name clk -period $period [get_ports clock]
    set stage impl
} else {
    read_verilog -sv [glob *.sv]
    read_xdc -mode out_of_context clk.xdc
    synth_design -top SCDecoderReg -part $part -mode out_of_context
    write_checkpoint -force synth.dcp
    report_utilization -file util_synth.rpt
}
if {$stage eq "impl"} {
    opt_design
    place_design -directive $pdir
    report_design_analysis -congestion -file congestion.rpt
    report_utilization -hierarchical -hierarchical_depth 2 -file util_hier.rpt
    phys_opt_design
    route_design -directive $rdir
    phys_opt_design
    report_utilization -file util_impl.rpt
    report_timing_summary -file timing.rpt
    report_timing -max_paths 5 -file paths.rpt
    set wns [get_property SLACK [get_timing_paths -max_paths 1 -setup]]
    puts "RESULTAT period=$period wns=$wns fmax=[format %.1f [expr {1000.0 / ($period - $wns)}]]"
}
