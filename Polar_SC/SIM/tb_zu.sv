// Banc xsim du coeur TySOM (MMCM compris) : lance le test à pleine cadence, prend un instantané, affiche les registres.
`timescale 1ns/1ps
module tb_zu;
  parameter RUN_NS = 40000;
  reg clk100 = 0;
  reg [31:0] ctrl = 32'h4;
  wire [31:0] s0, s1, s2, s3, s4, s5;
  PolarZuCore dut (.clk100(clk100), .ctrl(ctrl), .stat0(s0), .stat1(s1), .stat2(s2), .stat3(s3), .stat4(s4), .stat5(s5));
  always #5 clk100 = ~clk100;
  initial begin
    #200 ctrl = 0;
    wait (s1[29]);
    #120000 ctrl = 32'h1;          // le pipeline doit être rempli (compteur d'échauffement) avant le départ
    #(RUN_NS) ctrl = 32'h3;
    #500;
    $display("ETAT trames=%0d ecarts=%0d collant=%0d accuse=%0d latence=%0d ii=%0d log2n=%0d id=%h khz=%0d",
             {s1[15:0], s0}, s2, s1[30], s1[31], s3[31:16], s3[15:4], s3[3:0], s4, s5);
    $finish;
  end
endmodule
