// Banc xsim du décodeur replié : une trame à la fois, comparaison au modèle, cycles par trame.
`timescale 1ns/1ps
module tb_folded;
  parameter N = 1024, QC = 3, NV = 1000;
  reg clock = 0, reset = 1, in_valid = 0;
  reg  [N*QC-1:0] llr = 0;
  wire            out_valid, in_ready;
  wire [N-1:0]    x;
  reg  [N*QC-1:0] llr_mem [0:NV-1];
  reg  [N-1:0]    cw_mem  [0:NV-1];
  integer i, n_out = 0, n_err = 0, t = 0, t_in = 0, cyc_min = 1000000000, cyc_max = 0;
  longint cyc_sum = 0;

  SCLFolded dut (.clock(clock), .reset(reset), .io_in_valid(in_valid), .io_in_ready(in_ready), .io_llr(llr),
                 .io_out_valid(out_valid), .io_x(x));
  always #5 clock = ~clock;

  always @(posedge clock) begin
    t <= t + 1;
    if (in_valid && in_ready) t_in <= t;
    if (out_valid) begin
      if (x !== cw_mem[n_out]) begin
        n_err <= n_err + 1;
        if (n_err < 3) $display("ecart trame %0d", n_out);
      end
      if (t - t_in < cyc_min) cyc_min <= t - t_in;
      if (t - t_in > cyc_max) cyc_max <= t - t_in;
      cyc_sum <= cyc_sum + (t - t_in);
      n_out <= n_out + 1;
    end
  end

  initial begin #2000000000; $display("RESULTAT delai depasse, sorties=%0d t=%0d", n_out, t); $finish; end
  initial begin
    $readmemh("vec_llr.hex", llr_mem);
    $readmemh("vec_cw.hex", cw_mem);
    repeat (4) @(negedge clock);
    reset = 0;
    repeat (4) @(negedge clock);
    for (i = 0; i < NV; i = i + 1) begin
      wait (in_ready);
      @(negedge clock);
      in_valid = 1; llr = llr_mem[i];
      @(negedge clock);
      in_valid = 0;
      wait (n_out == i + 1 || t - t_in > 200000);
      if (n_out != i + 1) begin $display("RESULTAT blocage trame %0d", i); $finish; end
    end
    @(negedge clock);
    $display("RESULTAT trames=%0d ecarts=%0d cycles_min=%0d cycles_max=%0d cycles_moy=%0d", n_out, n_err, cyc_min, cyc_max, cyc_sum / n_out);
    $finish;
  end
endmodule
