package PolarSC

import chisel3._
import chisel3.util._
import chisel3.experimental.{DoubleParam, IntParam}

/** Horloge rapide sur UltraScale+ : MMCM alimenté en 100 MHz, f = 100 * mult / (div * outDiv) MHz. */
class MMCME4_BASE(mult: Double, div: Int, outDiv: Double)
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

/** Décodeur et test à pleine cadence pour un Zynq UltraScale+ (TySOM-3A-ZU19EG), piloté par le processeur au
  * travers de registres (AXI GPIO du schéma-bloc, voir VIVADO/zu_bd.tcl). Aucune logique dans le domaine 100 MHz :
  * `ctrl` est resynchronisé à l'arrivée, les sorties `stat*` sont stables quand le logiciel les lit.
  *
  * ctrl  : bit 0 = test en marche (un front montant remet les compteurs à zéro), bit 1 = demande d'instantané
  *         (à chaque changement), bit 2 = remise à zéro du MMCM
  * stat0 : trames testées, 32 bits bas (instantané)
  * stat1 : bit 31 = accusé de l'instantané (change à chaque instantané), bit 30 = au moins un écart depuis le départ,
  *         bit 29 = MMCM verrouillé, bits 15..0 = trames testées, 16 bits hauts
  * stat2 : trames en écart (instantané)
  * stat3 : latence (16 bits hauts), intervalle entre trames (12 bits), log2 N (4 bits)
  * stat4 : 0x5C, taille de liste (8 bits, 1 = SC), candidats par chemin k (4 bits), qc (4), qi (4), 0 (4)
  * stat5 : fréquence rapide en kHz
  */
class PolarZuCore(cfg: Cfg, top: TopCfg, lc: Option[ListCfg] = None) extends RawModule {
  val clk100 = IO(Input(Clock()))
  val ctrl   = IO(Input(UInt(32.W)))
  val stat0  = IO(Output(UInt(32.W)))
  val stat1  = IO(Output(UInt(32.W)))
  val stat2  = IO(Output(UInt(32.W)))
  val stat3  = IO(Output(UInt(32.W)))
  val stat4  = IO(Output(UInt(32.W)))
  val stat5  = IO(Output(UInt(32.W)))

  val n  = cfg.n
  val aw = top.romAw

  val mmcm = Module(new MMCME4_BASE(top.mult, top.div, top.outDiv))
  mmcm.io.CLKIN1  := clk100
  mmcm.io.CLKFBIN := mmcm.io.CLKFBOUT
  mmcm.io.RST     := ctrl(2)
  mmcm.io.PWRDWN  := false.B
  val bufFast = Module(new BUFG)
  bufFast.io.I := mmcm.io.CLKOUT0
  val fastClk = bufFast.io.O

  private def sync(x: Bool, stages: Int, name: String): Bool = {
    val regs = Seq.fill(stages)(RegInit(false.B))
    regs.zipWithIndex.foreach { case (r, i) => r.suggestName(s"cdc_sync_${name}_$i") }
    regs.head := x
    regs.zip(regs.tail).foreach { case (a, b) => b := a }
    regs.last
  }

  var latency = 0
  val fastRst = withClockAndReset(fastClk, (!mmcm.io.LOCKED).asAsyncReset) {
    val por = RegInit(0.U(5.W))
    when(!por.andR) { por := por + 1.U }
    RegNext(!por.andR, true.B)
  }
  withClockAndReset(fastClk, fastRst) {
    val run   = sync(ctrl(0), 3, "run")
    val runP  = run && !RegNext(run, false.B)
    val snapS = sync(ctrl(1), 3, "snap")
    val snapP = snapS =/= RegNext(snapS, false.B)

    val dec = Module(new SCDecoder(cfg, lc))
    latency = dec.latency
    // semi-déroulé : une trame tous les ii cycles ; `take` vaut 1 au cycle où le décodeur prend son entrée
    val take = RegNext(dec.io.ready, false.B)

    val addr = RegInit(0.U(aw.W))
    when(run && dec.io.ready) { addr := addr + 1.U }
    val romL = Module(new FrameRom(n * cfg.qc, aw, top.romLlr, top.romStyle))
    romL.io.clk  := fastClk
    romL.io.addr := addr
    // étiquette alignée sur la sortie de la ROM (2 cycles), puis sur le registre d'entrée du décodeur (1 cycle)
    val romTag = ShiftRegister(Cat(run, addr), 2)
    val inReg  = Reg(UInt((n * cfg.qc).W))
    inReg := romL.io.q
    dec.io.llr := inReg
    val tagR  = RegNext(romTag)
    val tagIn = Cat(tagR(aw) && take, tagR(aw - 1, 0)) // {trame prise par le décodeur, adresse}

    val tagD = Module(new DelayLine(aw + 1, dec.latency, false))
    tagD.io.clk := fastClk
    tagD.io.en  := true.B
    tagD.io.d   := tagIn
    val warm   = RegInit(0.U(13.W)) // les étiquettes ne valent rien tant que le pipeline n'est pas rempli
    val warmOk = warm.andR
    when(!warmOk) { warm := warm + 1.U }
    val tagOut  = Mux(warmOk, tagD.io.q, 0.U)
    val outRom  = tagOut(aw)
    val outAddr = tagOut(aw - 1, 0)

    // comparaison à la ROM des mots attendus : 2 cycles de ROM, puis réduction en 3 étages
    val romC = Module(new FrameRom(n, aw, top.romCw, top.romStyle))
    romC.io.clk  := fastClk
    romC.io.addr := outAddr
    val xD   = ShiftRegister(dec.io.x, 2)
    val diff = xD ^ romC.io.q
    def orGroups(x: UInt, w: Int, g: Int): UInt = {
      val r = Reg(UInt(((w + g - 1) / g).W))
      r := VecInit((0 until w by g).map(i => x(math.min(i + g, w) - 1, i).orR)).asUInt
      r
    }
    val red1 = orGroups(diff, n, 3)
    val red2 = orGroups(red1, (n + 2) / 3, 36)
    val bad  = RegNext(red2.orR)
    val chk  = ShiftRegister(outRom, 5, false.B, true.B)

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

    // instantané cohérent : bits bas au cycle s, bits hauts et erreurs au cycle s + 1
    val sLo    = Reg(UInt(16.W))
    val sHi    = Reg(UInt(32.W))
    val sErr   = Reg(UInt(32.W))
    val snapP1 = RegNext(snapP, false.B)
    val ackR   = RegInit(false.B)
    when(snapP) { sLo := lo }
    when(snapP1) { sHi := hi; sErr := errs; ackR := !ackR }

    stat0 := Cat(sHi(15, 0), sLo)
    stat1 := Cat(ackR, stick, mmcm.io.LOCKED, 0.U(13.W), sHi(31, 16))
    stat2 := sErr
  }
  stat3 := Cat(latency.U(16.W), cfg.ii.U(12.W), log2Ceil(n).U(4.W))
  stat4 := Cat(0x5c.U(8.W), lc.map(_.l).getOrElse(1).U(8.W), lc.map(_.fast).getOrElse(0).U(4.W), cfg.qc.U(4.W), cfg.qi.U(4.W), 0.U(4.W))
  stat5 := math.round(top.fastMHz * 1000).U(32.W)
}

/** Génère le coeur pour la TySOM : mêmes options que TopMain, plus `--ii`. */
object ZuMain extends App {
  val a   = Args.parse(args)
  val c0  = Cfg(Args.frozen(a("frozen")), a.getOrElse("qc", "3").toInt, a.getOrElse("qi", "4").toInt, a.getOrElse("budget", "2").toInt,
                ffMax = a.getOrElse("ffmax", "2").toInt, gMode = a.getOrElse("g", "0").toInt, ii = a.getOrElse("ii", "1").toInt, hier = a.getOrElse("hier", "0").toInt)
  val cfg = c0.copy(bramMin = Builder.bramThreshold(c0, a.getOrElse("bram", "0").toInt, Args.list(a)))
  val top = TopCfg(a.getOrElse("mult", "12").toDouble, a.getOrElse("div", "1").toInt, a.getOrElse("outdiv", "4").toDouble,
                   romAw = a.getOrElse("romaw", "6").toInt, romStyle = a.getOrElse("romstyle", "distributed"))
  var latency = 0
  _root_.circt.stage.ChiselStage.emitSystemVerilog(
    { val m = new PolarZuCore(cfg, top, Args.list(a)); latency = m.latency; m },
    firtoolOpts = Array("--disable-all-randomization", "--strip-debug-info", "--split-verilog", "-o", a("out"))
  )
  println(s"LATENCY=$latency")
  println(f"FAST_MHZ=${top.fastMHz}%.3f")
}
