// Sommet TySOM-3A-ZU19EG : schéma-bloc (processeur, 4 AXI GPIO) et coeur du décodeur.
module zu_top;
  wire        clk100;
  wire [31:0] ctrl, s0, s1, s2, s3, s4, s5;
  zu_wrapper bd (.clk100(clk100), .ctrl(ctrl), .stat0(s0), .stat1(s1), .stat2(s2), .stat3(s3), .stat4(s4), .stat5(s5),
                 .stat6(32'h0));
  PolarZuCore core (.clk100(clk100), .ctrl(ctrl), .stat0(s0), .stat1(s1), .stat2(s2), .stat3(s3), .stat4(s4), .stat5(s5));
endmodule
