package PolarSC

import chisel3._
import chisel3.util.HasBlackBoxInline

/** Ligne à retard de W bits sur D pas (D >= 1), sans remise à zéro. Un pas est un cycle où `en` vaut 1
  * (décodeur semi-déroulé : un pas tous les I cycles) ; la mémoire bloc ignore `en` et ne sert qu'avec en = 1.
  *
  * BRAM = 0 : registres (D <= FFMAX) ou registres à décalage SRL suivis d'un registre.
  * BRAM = 1 : mémoire bloc en tampon circulaire, registre en entrée et deux registres en sortie (D >= 6).
  */
class DelayLine(w: Int, d: Int, bram: Boolean, ffMax: Int = 2)
    extends BlackBox(Map("W" -> w, "D" -> d, "BRAM" -> (if (bram) 1 else 0), "FFMAX" -> ffMax))
    with HasBlackBoxInline {
  require(d >= 1 && (!bram || d >= 6))
  val io = IO(new Bundle {
    val clk = Input(Clock())
    val en  = Input(Bool())
    val d   = Input(UInt(w.W))
    val q   = Output(UInt(w.W))
  })
  setInline(
    "DelayLine.sv",
    """module DelayLine #(parameter W = 1, parameter D = 1, parameter BRAM = 0, parameter FFMAX = 2) (
      |  input  wire         clk,
      |  input  wire         en,
      |  input  wire [W-1:0] d,
      |  output wire [W-1:0] q
      |);
      |  generate
      |    if (BRAM == 0 && D == 1) begin : g_ff
      |      reg [W-1:0] r;
      |      always @(posedge clk) if (en) r <= d;
      |      assign q = r;
      |    end else if (BRAM == 0 && D <= FFMAX) begin : g_ffs
      |      (* shreg_extract = "no" *) reg [W-1:0] sr [0:D-1];
      |      integer i;
      |      always @(posedge clk) if (en) begin
      |        sr[0] <= d;
      |        for (i = 1; i < D; i = i + 1) sr[i] <= sr[i-1];
      |      end
      |      assign q = sr[D-1];
      |    end else if (BRAM == 0) begin : g_srl
      |      (* srl_style = "srl_reg" *) reg [W-1:0] sr [0:D-1];
      |      integer i;
      |      always @(posedge clk) if (en) begin
      |        sr[0] <= d;
      |        for (i = 1; i < D; i = i + 1) sr[i] <= sr[i-1];
      |      end
      |      assign q = sr[D-1];
      |    end else begin : g_ram
      |      // d -> r_in (1) -> mémoire (DEPTH) -> rd (1, compté dans DEPTH) -> q1 (1) -> q2 (1)
      |      localparam DEPTH = D - 3;
      |      localparam AW    = (DEPTH <= 2) ? 1 : $clog2(DEPTH);
      |      (* ram_style = "block" *) reg [W-1:0] mem [0:DEPTH-1];
      |      reg [AW-1:0] wptr = 0;
      |      reg [AW-1:0] rptr = 1;
      |      reg [W-1:0]  r_in, rd, q1, q2;
      |      always @(posedge clk) begin
      |        r_in <= d;
      |        mem[wptr] <= r_in;
      |        rd   <= mem[rptr];
      |        q1   <= rd;
      |        q2   <= q1;
      |        wptr <= (wptr == DEPTH - 1) ? {AW{1'b0}} : wptr + 1'b1;
      |        rptr <= (rptr == DEPTH - 1) ? {AW{1'b0}} : rptr + 1'b1;
      |      end
      |      assign q = q2;
      |    end
      |  endgenerate
      |endmodule
      |""".stripMargin
  )
}
