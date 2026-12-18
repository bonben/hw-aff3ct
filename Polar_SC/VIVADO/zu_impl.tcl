# TySOM-3A-ZU19EG : schéma-bloc, synthèse, placement-routage, bitstream et fichier .hwh pour PYNQ.
# vivado -mode batch -source zu_impl.tcl -tclargs [directive de placement]
set pdir [expr {[llength $argv] > 0 ? [lindex $argv 0] : "Default"}]
set_param general.maxThreads 8
create_project zu ./proj -part xczu19eg-ffvb1517-2-i -force
create_bd_design zu
# Processeur : mêmes choix que l'image PYNQ de la carte (bus maître LPD, PLL à 1500 MHz depuis 33,333 MHz), bus en 32 bits
set ps [create_bd_cell -type ip -vlnv xilinx.com:ip:zynq_ultra_ps_e zynq_ultra_ps_e_0]
set_property -dict [list CONFIG.PSU__USE__M_AXI_GP0 0 CONFIG.PSU__USE__M_AXI_GP1 0 CONFIG.PSU__USE__M_AXI_GP2 1 \
  CONFIG.PSU__MAXIGP2__DATA_WIDTH 32 CONFIG.PSU__FPGA_PL0_ENABLE 1 CONFIG.PSU__CRL_APB__PL0_REF_CTRL__SRCSEL IOPLL \
  CONFIG.PSU__CRL_APB__PL0_REF_CTRL__FREQMHZ 100 CONFIG.PSU__USE__IRQ0 0] $ps
set rst [create_bd_cell -type ip -vlnv xilinx.com:ip:proc_sys_reset proc_sys_reset_0]
set ic  [create_bd_cell -type ip -vlnv xilinx.com:ip:smartconnect smartconnect_0]
set_property -dict [list CONFIG.NUM_SI 1 CONFIG.NUM_MI 4] $ic
connect_bd_net [get_bd_pins $ps/pl_clk0] [get_bd_pins $ps/maxihpm0_lpd_aclk] [get_bd_pins $rst/slowest_sync_clk] [get_bd_pins $ic/aclk]
connect_bd_net [get_bd_pins $ps/pl_resetn0] [get_bd_pins $rst/ext_reset_in]
connect_bd_net [get_bd_pins $rst/interconnect_aresetn] [get_bd_pins $ic/aresetn]
connect_bd_intf_net [get_bd_intf_pins $ps/M_AXI_HPM0_LPD] [get_bd_intf_pins $ic/S00_AXI]
# gpio0 : ctrl (sortie) et stat0 ; gpio1 : stat1, stat2 ; gpio2 : stat3, stat4 ; gpio3 : stat5, stat6
set names {{ctrl stat0} {stat1 stat2} {stat3 stat4} {stat5 stat6}}
for {set i 0} {$i < 4} {incr i} {
  set g [create_bd_cell -type ip -vlnv xilinx.com:ip:axi_gpio axi_gpio_$i]
  set out1 [expr {$i == 0}]
  set_property -dict [list CONFIG.C_IS_DUAL 1 CONFIG.C_GPIO_WIDTH 32 CONFIG.C_GPIO2_WIDTH 32 \
    CONFIG.C_ALL_OUTPUTS $out1 CONFIG.C_ALL_INPUTS [expr {!$out1}] CONFIG.C_ALL_INPUTS_2 1] $g
  connect_bd_net [get_bd_pins $ps/pl_clk0] [get_bd_pins $g/s_axi_aclk]
  connect_bd_net [get_bd_pins $rst/peripheral_aresetn] [get_bd_pins $g/s_axi_aresetn]
  connect_bd_intf_net [get_bd_intf_pins $ic/M0${i}_AXI] [get_bd_intf_pins $g/S_AXI]
  lassign [lindex $names $i] n1 n2
  if {$out1} {
    create_bd_port -dir O -from 31 -to 0 $n1
    connect_bd_net [get_bd_pins $g/gpio_io_o] [get_bd_ports $n1]
  } else {
    create_bd_port -dir I -from 31 -to 0 $n1
    connect_bd_net [get_bd_pins $g/gpio_io_i] [get_bd_ports $n1]
  }
  create_bd_port -dir I -from 31 -to 0 $n2
  connect_bd_net [get_bd_pins $g/gpio2_io_i] [get_bd_ports $n2]
}
create_bd_port -dir O -type clk clk100
connect_bd_net [get_bd_pins $ps/pl_clk0] [get_bd_ports clk100]
assign_bd_address
validate_bd_design
save_bd_design
set bd [get_files zu.bd]
set_property synth_checkpoint_mode None $bd
generate_target all $bd
add_files -norecurse [make_wrapper -files $bd -top]
add_files -norecurse [concat [glob *.sv] [glob *.hex]]
add_files -fileset constrs_1 -norecurse zu.xdc
set_property top zu_top [current_fileset]
update_compile_order -fileset sources_1
set_property STEPS.PLACE_DESIGN.ARGS.DIRECTIVE $pdir [get_runs impl_1]
set_property STEPS.PHYS_OPT_DESIGN.IS_ENABLED true [get_runs impl_1]
set_property STEPS.POST_ROUTE_PHYS_OPT_DESIGN.IS_ENABLED true [get_runs impl_1]
launch_runs synth_1 -jobs 8
wait_on_run synth_1
if {[get_property PROGRESS [get_runs synth_1]] ne "100%"} { puts "ERROR: synthèse échouée"; exit 1 }
launch_runs impl_1 -to_step write_bitstream -jobs 8
wait_on_run impl_1
if {[get_property PROGRESS [get_runs impl_1]] ne "100%"} { puts "ERROR: implantation échouée"; exit 1 }
open_run impl_1
report_utilization -file util_impl.rpt
report_utilization -hierarchical -hierarchical_depth 3 -file util_hier.rpt
report_timing_summary -file timing.rpt
report_timing -max_paths 5 -file paths.rpt
report_clocks -file clocks.rpt
report_power -file power.rpt
file copy -force proj/zu.runs/impl_1/zu_top.bit top.bit
file copy -force [lindex [glob -nocomplain proj/zu.gen/sources_1/bd/zu/hw_handoff/zu.hwh proj/zu.srcs/sources_1/bd/zu/hw_handoff/zu.hwh] 0] top.hwh
set wns [get_property SLACK [get_timing_paths -max_paths 1 -setup]]
set whs [get_property SLACK [get_timing_paths -max_paths 1 -hold]]
puts "RESULTAT wns=$wns whs=$whs"
