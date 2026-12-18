// Banc xsim : rejoue les vecteurs du banc C++ (un mot chaque fois que le décodeur est prêt) et compare au modèle.
`timescale 1ns/1ps
module tb;
  parameter N = 1024, QC = 3, NV = 1000;
  reg clock = 0, reset = 1, in_valid = 0;
  reg  [N*QC-1:0] llr = 0;
  wire            out_valid, in_ready;
  wire [N-1:0]    x;
  reg  [N*QC-1:0] llr_mem [0:NV-1];
  reg  [N-1:0]    cw_mem  [0:NV-1];
  integer i, n_out = 0, n_err = 0, t = 0, t_in = -1, t_out = -1;

  SCDecoderReg dut (.clock(clock), .reset(reset), .io_in_valid(in_valid), .io_in_ready(in_ready), .io_llr(llr),
                    .io_out_valid(out_valid), .io_x(x));
  always #5 clock = ~clock;

  always @(posedge clock) begin
    t <= t + 1;
    if (in_valid && t_in < 0) t_in <= t;
    if (out_valid) begin
      if (t_out < 0) t_out <= t;
      if (x !== cw_mem[n_out]) begin
        n_err <= n_err + 1;
        if (n_err < 3) $display("ecart trame %0d", n_out);
      end
      n_out <= n_out + 1;
    end
  end

  initial begin
    $readmemh("vec_llr.hex", llr_mem);
    $readmemh("vec_cw.hex", cw_mem);
    repeat (4) @(negedge clock);
    reset = 0;
    repeat (20) @(negedge clock);
    for (i = 0; i < NV; i = i + 1) begin
      in_valid = 0;
      while (!in_ready) @(negedge clock);
      in_valid = 1; llr = llr_mem[i];
      @(negedge clock);
    end
    in_valid = 0;
    wait (n_out == NV);
    @(negedge clock);
    $display("RESULTAT trames=%0d ecarts=%0d latence=%0d", n_out, n_err, t_out - t_in);
    $finish;
  end
  initial begin #2000000000; $display("RESULTAT delai depasse, sorties=%0d", n_out); $finish; end
endmodule
