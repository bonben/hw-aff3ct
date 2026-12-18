// Banc xsim de la carte complète : dialogue UART (décodage d'une trame, test à pleine cadence, état).
`timescale 1ns/1ps
module tb_top;
  parameter N = 256, QC = 3, NF = 2, BIT_NS = 200;
  reg clock = 0, reset = 1, rxd = 1;
  wire txd;
  wire [3:0] led;
  reg [N*QC-1:0] llr_mem [0:63];
  reg [N-1:0]    cw_mem  [0:63];
  reg [7:0]      st [0:15];
  reg [N-1:0]    got;
  integer i, j, f, n_bad = 0;
  reg [7:0] b;

  PolarSCTop dut (.clock(clock), .reset(reset), .io_i_data(rxd), .io_o_data(txd), .led(led));
  always #5 clock = ~clock;

  task send(input [7:0] v); integer k; begin
    rxd = 0; #BIT_NS;
    for (k = 0; k < 8; k = k + 1) begin rxd = v[k]; #BIT_NS; end
    rxd = 1; #BIT_NS;
  end endtask
  task recv(output [7:0] v); integer k; begin
    @(negedge txd); #(BIT_NS + BIT_NS / 2);
    for (k = 0; k < 8; k = k + 1) begin v[k] = txd; #BIT_NS; end
  end endtask
  task status; integer k; begin
    fork
      send(8'h02);
      for (k = 0; k < 16; k = k + 1) recv(st[k]);
    join
    $display("ETAT trames=%0d ecarts=%0d latence=%0d log2N=%0d q=%h drapeaux=%h magie=%h",
             {st[5], st[4], st[3], st[2], st[1], st[0]}, {st[9], st[8], st[7], st[6]}, {st[11], st[10]},
             st[12], st[13], st[14], st[15]);
  end endtask

  initial begin #(8000 * BIT_NS * N / 256 + 2000000); $display("RESULTAT delai depasse"); $finish; end
  initial begin
    $readmemh("rom_llr.hex", llr_mem);
    $readmemh("rom_cw.hex", cw_mem);
    #200 reset = 0;
    #60000; // attente du verrouillage du MMCM et du remplissage du pipeline
    for (f = 0; f < NF; f = f + 1) begin
      fork
        begin
          send(8'h01);
          for (i = 0; i < N; i = i + 1)
            send({llr_mem[f][i*QC+QC-1], {(8-QC){1'b0}}, llr_mem[f][i*QC +: QC-1]});
        end
        for (j = 0; j < N / 8; j = j + 1) begin recv(b); got[j*8 +: 8] = b; end
      join
      if (got !== cw_mem[f]) begin
        n_bad = n_bad + 1;
        $display("trame UART %0d en ecart : entree %s, resultat interne %s, %0d bits faux", f,
                 dut.inReg === llr_mem[f] ? "juste" : "fausse", dut.resReg === cw_mem[f] ? "juste" : "faux", $countones(got ^ cw_mem[f]));
        $display("  recu    %h", got[63:0]);
        $display("  attendu %h", cw_mem[f][63:0]);
        $display("  interne %h", dut.resReg[63:0]);
      end
    end
    $display("RESULTAT trames UART=%0d ecarts=%0d", NF, n_bad);
    status;
    send(8'h03); #100000; status; #50000;
    send(8'h04); #50000; status;
    send(8'h03); #50000; send(8'h04); #50000; status;
    $finish;
  end
endmodule
