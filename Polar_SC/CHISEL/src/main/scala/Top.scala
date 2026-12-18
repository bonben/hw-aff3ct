package PolarSC

import chisel3._
import chisel3.util._
import chisel3.experimental.{DoubleParam, IntParam, StringParam}
import UART._

/** Horloge rapide : MMCM alimenté en 100 MHz, f = 100 * mult / (div * outDiv) MHz. */
class MMCME2_BASE(mult: Double, div: Int, outDiv: Double)
    extends BlackBox(
      Map(
        "CLKIN1_PERIOD"    -> DoubleParam(10.0),
        "CLKFBOUT_MULT_F"  -> DoubleParam(mult),
        "DIVCLK_DIVIDE"    -> IntParam(div),
        "CLKOUT0_DIVIDE_F" -> DoubleParam(outDiv)
      )
    ) {
  val io = IO(new Bundle {
    val CLKIN1   = Input(Clock())
    val CLKFBIN  = Input(Clock())
    val RST      = Input(Bool())
    val PWRDWN   = Input(Bool())
    val CLKFBOUT = Output(Clock())
    val CLKOUT0  = Output(Clock())
    val LOCKED   = Output(Bool())
  })
}

class BUFG extends BlackBox {
  val io = IO(new Bundle {
    val I = Input(Clock())
    val O = Output(Clock())
  })
}

/** ROM synchrone initialisée par un fichier hexadécimal (un mot par ligne) ; sortie 2 cycles après l'adresse. */
class FrameRom(w: Int, aw: Int, file: String, style: String)
    extends BlackBox(Map("W" -> w, "AW" -> aw, "FILE" -> StringParam(file), "STYLE" -> StringParam(style)))
    with HasBlackBoxInline {
  val io = IO(new Bundle {
    val clk  = Input(Clock())
    val addr = Input(UInt(aw.W))
    val q    = Output(UInt(w.W))
  })
  setInline(
    "FrameRom.sv",
    """module FrameRom #(parameter W = 1, parameter AW = 6, parameter FILE = "", parameter STYLE = "distributed") (
      |  input  wire          clk,
      |  input  wire [AW-1:0] addr,
      |  output reg  [W-1:0]  q
      |);
      |  (* rom_style = STYLE *) reg [W-1:0] mem [0:(1<<AW)-1];
      |  (* max_fanout = 64 *) reg [AW-1:0] addr_r;
      |  initial $readmemh(FILE, mem);
      |  always @(posedge clk) begin
      |    addr_r <= addr;
      |    q      <= mem[addr_r];
      |  end
      |endmodule
      |""".stripMargin
  )
}

/** Paramètres de la carte : horloge rapide, UART, ROM du test à pleine cadence. */
case class TopCfg(
    mult: Double,
    div: Int,
    outDiv: Double,
    baud: Int = 1000000,
    romAw: Int = 6,
    romLlr: String = "rom_llr.hex",
    romCw: String = "rom_cw.hex",
    romStyle: String = "distributed"
) {
  val fastMHz: Double = 100.0 * mult / (div * outDiv)
}

/** Décodeur SC sur Nexys A7 : pilotage par UART (domaine 100 MHz), décodeur et test à pleine cadence (domaine rapide).
  *
  * Commandes (un octet) :
  *   0x01 + N octets (bit 7 = signe, bits faibles = module) -> N/8 octets, mot de code décodé
  *   0x02 -> 16 octets d'état : trames testées (6), trames en écart (4), latence (2), log2 N, qc|qi, drapeaux, 0xA5
  *   0x03 -> lance le test à pleine cadence (remet les compteurs à zéro) ; 0x04 -> l'arrête
  */
class PolarSCTop(cfg: Cfg, top: TopCfg, lc: Option[ListCfg] = None) extends RawModule {
  val clock     = IO(Input(Clock()))
  val reset     = IO(Input(Bool()))
  val io_i_data = IO(Input(Bool()))
  val io_o_data = IO(Output(Bool()))
  val led       = IO(Output(UInt(4.W)))

  val n   = cfg.n
  val qc  = cfg.qc
  val nb  = n / 8
  val aw  = top.romAw

  val bufSlow = Module(new BUFG)
  bufSlow.io.I := clock
  val slowClk = bufSlow.io.O
  val mmcm    = Module(new MMCME2_BASE(top.mult, top.div, top.outDiv))
  mmcm.io.CLKIN1  := slowClk
  mmcm.io.CLKFBIN := mmcm.io.CLKFBOUT
  mmcm.io.RST     := reset
  mmcm.io.PWRDWN  := false.B
  val bufFast = Module(new BUFG)
  bufFast.io.I := mmcm.io.CLKOUT0
  val fastClk = bufFast.io.O

  private def sync(x: Bool, stages: Int, name: String, init: Boolean = false): Bool = {
    val regs = Seq.fill(stages)(RegInit(init.B))
    regs.zipWithIndex.foreach { case (r, i) => r.suggestName(s"cdc_sync_${name}_$i") }
    regs.head := x
    regs.zip(regs.tail).foreach { case (a, b) => b := a }
    regs.last
  }

  // Signaux qui traversent les domaines (stables ou resynchronisés à l'arrivée)
  val frameBus  = Wire(UInt((n * qc).W)) // lent -> rapide, stable quand `go` bascule
  val goToggle  = Wire(Bool())
  val runLevel  = Wire(Bool())
  val snapReq   = Wire(Bool())
  val resBus    = Wire(UInt(n.W))        // rapide -> lent, stable quand `done` bascule
  val doneTog   = Wire(Bool())
  val snapBus   = Wire(UInt(80.W))
  val snapAck   = Wire(Bool())
  val errSticky = Wire(Bool())
  var latency   = 0

  // ---------------------------------------------------------------- domaine rapide
  // remise à zéro maintenue quelques cycles après le verrouillage du MMCM (bascules à remise à zéro asynchrone)
  val fastRst = withClockAndReset(fastClk, (!mmcm.io.LOCKED).asAsyncReset) {
    val por = RegInit(0.U(5.W))
    when(!por.andR) { por := por + 1.U }
    RegNext(!por.andR, true.B)
  }
  withClockAndReset(fastClk, fastRst) {
    val goS   = sync(goToggle, 3, "go")
    val goP   = goS =/= RegNext(goS, false.B)
    val run   = sync(runLevel, 3, "run")
    val runP  = run && !RegNext(run, false.B)
    val snapS = sync(snapReq, 3, "snap")
    val snapP = snapS =/= RegNext(snapS, false.B)

    val addr = RegInit(0.U(aw.W))
    when(run) { addr := addr + 1.U }
    val romL = Module(new FrameRom(n * qc, aw, top.romLlr, top.romStyle))
    romL.io.clk  := fastClk
    romL.io.addr := addr
    // étiquette alignée sur la sortie de la ROM (2 cycles), puis sur le registre d'entrée du décodeur (1 cycle)
    val romTag  = ShiftRegister(Cat(run, addr), 2)
    val selRom  = romTag(aw)
    val inReg   = Reg(UInt((n * qc).W))
    inReg := Mux(selRom, romL.io.q, frameBus)
    val tagIn = RegNext(Cat(RegNext(goP, false.B) && !selRom, romTag)) // {trame UART, trame ROM, adresse}

    val dec = Module(new SCDecoder(cfg, lc))
    dec.io.llr := inReg
    latency = dec.latency
    val tagD = Module(new DelayLine(aw + 2, dec.latency, false))
    tagD.io.clk := fastClk
    tagD.io.en  := true.B
    tagD.io.d   := tagIn
    val warm   = RegInit(0.U(12.W)) // les étiquettes ne valent rien tant que le pipeline n'est pas rempli
    val warmOk = warm.andR
    when(!warmOk) { warm := warm + 1.U }
    val tagOut  = Mux(warmOk, tagD.io.q, 0.U)
    val outUart = tagOut(aw + 1)
    val outRom  = tagOut(aw)
    val outAddr = tagOut(aw - 1, 0)

    val resReg = Reg(UInt(n.W))
    val doneR  = RegInit(false.B)
    when(outUart) { resReg := dec.io.x; doneR := !doneR }
    resBus  := resReg
    doneTog := doneR

    // comparaison à la ROM des mots attendus : 2 cycles de ROM, puis réduction en 3 étages
    val romC = Module(new FrameRom(n, aw, top.romCw, top.romStyle))
    romC.io.clk  := fastClk
    romC.io.addr := outAddr
    val xD    = ShiftRegister(dec.io.x, 2)
    val diff  = xD ^ romC.io.q
    def orGroups(x: UInt, w: Int, g: Int): UInt = {
      val r = Reg(UInt(((w + g - 1) / g).W))
      r := VecInit((0 until w by g).map(i => x(math.min(i + g, w) - 1, i).orR)).asUInt
      r
    }
    val red1 = orGroups(diff, n, 3)
    val red2 = orGroups(red1, (n + 2) / 3, 36)
    val bad  = RegNext(red2.orR)
    val chk   = ShiftRegister(outRom, 5, false.B, true.B)

    // compteurs : trames testées (16 bits bas + 32 bits hauts, retenue enregistrée) et trames en écart
    val lo    = RegInit(0.U(16.W))
    val carry = RegInit(false.B)
    val hi    = RegInit(0.U(32.W))
    val errs  = RegInit(0.U(32.W))
    val stick = RegInit(false.B)
    carry := chk && lo.andR
    when(chk) { lo := lo + 1.U }
    when(carry) { hi := hi + 1.U }
    when(chk && bad) { errs := errs + 1.U; stick := true.B }
    when(runP) { lo := 0.U; hi := 0.U; errs := 0.U; carry := false.B; stick := false.B }
    errSticky := stick

    // instantané cohérent : bits bas au cycle s, bits hauts et erreurs au cycle s + 1
    val sLo  = Reg(UInt(16.W))
    val sHi  = Reg(UInt(32.W))
    val sErr = Reg(UInt(32.W))
    val snapP1 = RegNext(snapP, false.B)
    val ackR   = RegInit(false.B)
    when(snapP) { sLo := lo }
    when(snapP1) { sHi := hi; sErr := errs; ackR := !ackR }
    snapBus := Cat(sErr, sHi, sLo)
    snapAck := ackR
  }

  // ---------------------------------------------------------------- domaine 100 MHz
  val slowRst = withClockAndReset(slowClk, reset.asAsyncReset) {
    val por = RegInit(0.U(5.W)) // vaut 0 à la configuration du FPGA, ou après un appui sur le bouton
    when(!por.andR) { por := por + 1.U }
    RegNext(!por.andR, true.B)
  }
  withClockAndReset(slowClk, slowRst) {
    val rx = Module(new UART_Rx(top.baud, 100000000))
    val tx = Module(new UART_Tx(top.baud, 100000000))
    rx.io.rx       := sync(io_i_data, 2, "rx", init = true)
    rx.io.out.ready := true.B
    io_o_data      := RegNext(tx.io.tx, true.B)

    val frame = Reg(Vec(n, UInt(qc.W)))
    frameBus := frame.asUInt
    val goR   = RegInit(false.B)
    val runR  = RegInit(false.B)
    val snapR = RegInit(false.B)
    goToggle := goR
    runLevel := runR
    snapReq  := snapR
    val doneS = sync(doneTog, 3, "done")
    val doneP = doneS =/= RegNext(doneS, false.B)
    val ackS  = sync(snapAck, 3, "ack")
    val ackP  = ackS =/= RegNext(ackS, false.B)

    val sIdle :: sRxFrame :: sWaitDec :: sWaitSnap :: sTx :: Nil = Enum(5)
    val state  = RegInit(sIdle)
    val cnt    = Reg(UInt(log2Ceil(n + 1).W))
    val txBuf  = Reg(UInt(math.max(n, 128).W))
    val txLeft = Reg(UInt(log2Ceil(math.max(nb, 16) + 1).W))

    tx.io.in.valid := state === sTx
    tx.io.in.bits  := txBuf(7, 0)

    switch(state) {
      is(sIdle) {
        when(rx.io.out.valid) {
          switch(rx.io.out.bits) {
            is(1.U) { state := sRxFrame; cnt := 0.U }
            is(2.U) { state := sWaitSnap; snapR := !snapR }
            is(3.U) { runR := true.B }
            is(4.U) { runR := false.B }
          }
        }
      }
      is(sRxFrame) {
        when(rx.io.out.valid) {
          for (i <- 0 until n - 1) frame(i) := frame(i + 1)
          frame(n - 1) := Cat(rx.io.out.bits(7), rx.io.out.bits(qc - 2, 0))
          cnt := cnt + 1.U
          when(cnt === (n - 1).U) { state := sWaitDec; goR := !goR }
        }
      }
      is(sWaitDec) {
        when(doneP) { txBuf := resBus; txLeft := nb.U; state := sTx }
      }
      is(sWaitSnap) {
        when(ackP) {
          val status = Cat(
            0xa5.U(8.W),
            Cat(0.U(6.W), errSticky, runR),
            Cat(cfg.qc.U(4.W), cfg.qi.U(4.W)),
            log2Ceil(n).U(8.W),
            latency.U(16.W),
            snapBus(79, 48),
            snapBus(47, 0)
          )
          txBuf := status
          txLeft := 16.U
          state := sTx
        }
      }
      is(sTx) {
        when(tx.io.in.ready) {
          txBuf  := txBuf >> 8
          txLeft := txLeft - 1.U
          when(txLeft === 1.U) { state := sIdle }
        }
      }
    }

    val beat = RegInit(0.U(27.W))
    beat := beat + 1.U
    led  := Cat(beat(26), errSticky, runR, mmcm.io.LOCKED)
  }
}

/** Génère la carte complète : `--frozen f --qc 3 --qi 4 --budget 2 --bram n --mult 10 --div 1 --outdiv 4 --out dossier`. */
object TopMain extends App {
  val a   = Args.parse(args)
  val c0  = Cfg(Args.frozen(a("frozen")), a.getOrElse("qc", "3").toInt, a.getOrElse("qi", "4").toInt, a.getOrElse("budget", "2").toInt, ffMax = a.getOrElse("ffmax", "2").toInt, gMode = a.getOrElse("g", "0").toInt)
  val cfg = c0.copy(bramMin = Builder.bramThreshold(c0, a.getOrElse("bram", "0").toInt, Args.list(a)))
  val top = TopCfg(
    a.getOrElse("mult", "10").toDouble,
    a.getOrElse("div", "1").toInt,
    a.getOrElse("outdiv", "4").toDouble,
    baud = a.getOrElse("baud", "1000000").toInt,
    romAw = a.getOrElse("romaw", "6").toInt,
    romStyle = a.getOrElse("romstyle", "distributed")
  )
  var latency = 0
  _root_.circt.stage.ChiselStage.emitSystemVerilog(
    { val m = new PolarSCTop(cfg, top, Args.list(a)); latency = m.latency; m },
    firtoolOpts = Array("--disable-all-randomization", "--strip-debug-info", "--split-verilog", "-o", a("out"))
  )
  println(s"LATENCY=$latency")
  println(f"FAST_MHZ=${top.fastMHz}%.3f")
}
