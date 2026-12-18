# Nexys A7-100T : horloge 100 MHz, bouton central, UART du pont USB, 4 LED
set_property -dict { PACKAGE_PIN E3  IOSTANDARD LVCMOS33 } [get_ports clock]
set_property -dict { PACKAGE_PIN N17 IOSTANDARD LVCMOS33 } [get_ports reset]
set_property -dict { PACKAGE_PIN C4  IOSTANDARD LVCMOS33 } [get_ports io_i_data]
set_property -dict { PACKAGE_PIN D4  IOSTANDARD LVCMOS33 } [get_ports io_o_data]
set_property -dict { PACKAGE_PIN H17 IOSTANDARD LVCMOS33 } [get_ports {led[0]}]
set_property -dict { PACKAGE_PIN K15 IOSTANDARD LVCMOS33 } [get_ports {led[1]}]
set_property -dict { PACKAGE_PIN J13 IOSTANDARD LVCMOS33 } [get_ports {led[2]}]
set_property -dict { PACKAGE_PIN N14 IOSTANDARD LVCMOS33 } [get_ports {led[3]}]
set_property CFGBVS VCCO [current_design]
set_property CONFIG_VOLTAGE 3.3 [current_design]

create_clock -name clk100 -period 10.000 [get_ports clock]
# L'horloge rapide sort du MMCM : Vivado la dérive seul. Les deux domaines ne se parlent que par des
# bascules resynchronisées et des bus stables, on les déclare donc asynchrones.
set_clock_groups -asynchronous -group [get_clocks clk100] -group [get_clocks -of_objects [get_pins mmcm/CLKOUT0]]
set_property ASYNC_REG TRUE [get_cells -hier -filter {NAME =~ *cdc_sync_*}]
set_false_path -from [get_ports {reset io_i_data}]
set_false_path -to [get_ports {io_o_data led[*]}]
