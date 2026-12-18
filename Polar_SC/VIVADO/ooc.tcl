# Synthèse et placement-routage hors contexte du décodeur seul, pour explorer surface et fréquence.
# vivado -mode batch -source ooc.tcl -tclargs <période ns> <synth|impl|reimpl|reimplw> [directive de placement] [composant] [directive de routage]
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
if {$stage eq "reimplw"} {
    # Décodeur à trop de broches pour le placeur (N = 4096 : 20 000 ports) : le point de reprise synth.dcp est placé dans
    # une enveloppe qui charge les LLR par quarts et sort le mot par moitiés. Les ressources rapportées sont celles du décodeur seul.
    open_checkpoint synth.dcp
    set wl [llength [get_ports io_llr[*]]]
    set wx [llength [get_ports io_x[*]]]
    set decl {}; set conn {}
    foreach p [get_ports -filter {NAME !~ io_llr* && NAME !~ io_x*}] {
        lappend decl "[expr {[get_property DIRECTION $p] eq "IN" ? "input" : "output"}] $p"
        lappend conn ".${p}($p)"
    }
    reset_timing
    write_checkpoint -force synth_nc.dcp
    close_design
    set d [join $decl ", "]; set c [join $conn ", "]
    set f [open wrap.sv w]
    puts $f "(* black_box *) module SCDecoderReg($d, input \[[expr {$wl-1}]:0\] io_llr, output \[[expr {$wx-1}]:0\] io_x); endmodule"
    puts $f "module OocWrap($d, input \[[expr {$wl/4-1}]:0\] llr_q, input sel, output \[[expr {$wx/2-1}]:0\] x_h);"
    puts $f "  reg \[[expr {$wl-1}]:0\] sh; reg \[[expr {$wx-1}]:0\] xr; reg selr; wire \[[expr {$wx-1}]:0\] x;"
    puts $f "  SCDecoderReg dec($c, .io_llr(sh), .io_x(x));"
    puts $f "  always @(posedge clock) begin sh <= {sh\[[expr {$wl-$wl/4-1}]:0\], llr_q}; xr <= x; selr <= sel; end"
    puts $f "  assign x_h = selr ? xr\[[expr {$wx-1}]:[expr {$wx/2}]\] : xr\[[expr {$wx/2-1}]:0\];"
    puts $f "endmodule"
    close $f
    read_verilog -sv wrap.sv
    synth_design -top OocWrap -part $part -mode out_of_context
    write_checkpoint -force wrap.dcp
    close_design
    create_project -in_memory -part $part
    add_files wrap.dcp
    add_files synth_nc.dcp
    set_property SCOPED_TO_CELLS {dec} [get_files synth_nc.dcp]
    link_design -top OocWrap -part $part -mode out_of_context
    create_clock -name clk -period $period [get_ports clock]
    set stage impl
    set ucells [get_cells dec]
} elseif {$stage eq "reimpl"} {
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
    if {[info exists ucells]} { report_utilization -cells $ucells -file util_impl.rpt } else { report_utilization -file util_impl.rpt }
    report_timing_summary -file timing.rpt
    report_timing -max_paths 5 -file paths.rpt
    set wns [get_property SLACK [get_timing_paths -max_paths 1 -setup]]
    puts "RESULTAT period=$period wns=$wns fmax=[format %.1f [expr {1000.0 / ($period - $wns)}]]"
}
