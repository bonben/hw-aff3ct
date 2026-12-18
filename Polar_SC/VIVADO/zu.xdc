# Les deux domaines (100 MHz du processeur, horloge rapide du MMCM) n'échangent que des signaux quasi statiques,
# resynchronisés à l'arrivée ou stables à la lecture.
set_clock_groups -asynchronous -group [get_clocks clk_pl_0] -group [get_clocks -of_objects [get_pins core/mmcm/CLKOUT0]]
set_property ASYNC_REG TRUE [get_cells -hier -regexp {.*cdc_sync_.*}]
