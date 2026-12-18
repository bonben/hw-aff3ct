package PolarSC

import scala.io.Source

object Args {
  def parse(args: Array[String]): Map[String, String] =
    args.grouped(2).map { case Array(k, v) => k.stripPrefix("--") -> v }.toMap
  /** Décodeur à liste si `--list L` est donné (L >= 2) : `--qp` bits de métrique, `--crc` fichier de la matrice du CRC. */
  def list(a: Map[String, String]): Option[ListCfg] =
    a.get("list").map(_.toInt).filter(_ >= 2).map { l =>
      val qp   = a.getOrElse("qp", "6").toInt
      val fast = a.getOrElse("fast", "0").toInt
      a.get("crc").map(ListCfg.read(l, qp, _, fast)).getOrElse(ListCfg(l, qp, Seq(), fast))
    }
  def frozen(path: String): Seq[Boolean] = {
    val src = Source.fromFile(path)
    try src.mkString.trim.map(_ == '1') finally src.close()
  }
}

/** Compte étages, retards et opérations sans rien construire : `--frozen f --qc 3 --qi 4 [--budgets 1,2,3] [--bram n]`. */
object StatsMain extends App {
  val a   = Args.parse(args)
  val fz  = Args.frozen(a("frozen"))
  val qc  = a.getOrElse("qc", "3").toInt
  val qi  = a.getOrElse("qi", "4").toInt
  val max = a.getOrElse("bram", "0").toInt
  println(f"N=${fz.length} K=${fz.count(!_)} qc=$qc qi=$qi, mémoires bloc admises : $max")
  println("budget latence  f_val  g_val spc_val   xor     FF_retard SRL_LUT  BRAM  seuil  bits_retard")
  for (bud <- a.getOrElse("budgets", "1,2,3,4").split(",").map(_.toInt)) {
    val c0     = Cfg(fz, qc, qi, bud, ffMax = a.getOrElse("ffmax", "2").toInt, gMode = a.getOrElse("g", "0").toInt, ii = a.getOrElse("ii", "1").toInt, hier = a.getOrElse("hier", "0").toInt)
    val th     = Builder.bramThreshold(c0, max, Args.list(a))
    val (l, s) = Builder.dryRun(c0.copy(bramMin = th), Args.list(a))
    println(f"$bud%6d $l%7d ${s.fVals}%6d ${s.gVals}%6d ${s.spcVals}%7d ${s.xorBits}%5d ${s.ffs}%13d ${s.srls}%7d ${s.brams}%5d ${if (th == Int.MaxValue) -1 else th}%6d ${s.delayBits}%12d")
    if (bud == a.getOrElse("budgets", "1,2,3,4").split(",").head.toInt)
    {
      println("  noeuds SPC (taille -> nombre) : " + s.spcSizes.toSeq.sorted.map { case (n, c) => s"$n -> $c" }.mkString(", "))
      println("  noeuds rapides à liste (taille -> nombre) : " + s.fastSizes.toSeq.sorted.map { case (n, c) => s"$n -> $c" }.mkString(", "))
    }
  }
}

/** Génère le SystemVerilog : `--frozen f --qc 3 --qi 4 --budget 2 [--bram n] --out dossier`. */
object GenMain extends App {
  val a   = Args.parse(args)
  val c0  = Cfg(Args.frozen(a("frozen")), a.getOrElse("qc", "3").toInt, a.getOrElse("qi", "4").toInt, a.getOrElse("budget", "2").toInt, ffMax = a.getOrElse("ffmax", "2").toInt, gMode = a.getOrElse("g", "0").toInt, ii = a.getOrElse("ii", "1").toInt, hier = a.getOrElse("hier", "0").toInt, short = a.getOrElse("short", "0").toInt)
  val cfg = c0.copy(bramMin = Builder.bramThreshold(c0, a.getOrElse("bram", "0").toInt, Args.list(a)))
  var latency = 0
  _root_.circt.stage.ChiselStage.emitSystemVerilog(
    { val m = new SCDecoderReg(cfg, Args.list(a)); latency = m.latency; m },
    firtoolOpts = Array("--disable-all-randomization", "--strip-debug-info", "--split-verilog", "-o", a("out"))
  )
  println(s"LATENCY=$latency")
}

/** Décodeur à liste replié : `--frozen f --qc 4 --qi 6 --qp 8 --list 8 --p 16 --fmax 16 [--crc fichier] [--out dossier]`.
  * Sans `--out`, affiche seulement la taille du microprogramme. */
object GenFolded extends App {
  val a   = Args.parse(args)
  val crc = a.get("crc").map(ListCfg.read(2, 8, _).crc).getOrElse(Seq())
  val cfg = FoldedCfg(Args.frozen(a("frozen")), a.getOrElse("qc", "4").toInt, a.getOrElse("qi", "6").toInt, a.getOrElse("qp", "8").toInt,
    a.getOrElse("list", "8").toInt, a.getOrElse("p", "16").toInt, a.getOrElse("fmax", "16").toInt, crc)
  val (prog, cnt) = FoldedProg.build(cfg)
  println(s"N=${cfg.n} K=${cfg.frozen.count(!_)} L=${cfg.l} P=${cfg.p} F=${cfg.f} : microprogramme de ${prog.length} cycles, mots LLR ${cfg.depthL}, mots X ${cfg.depthX}")
  println("  " + cnt.toSeq.sorted.map { case (k, v) => s"$k = $v" }.mkString(", "))
  if (a.contains("dump")) prog.zipWithIndex.foreach { case (i, k) => println(s"$k $i") }
  println(s"PROGRAM=${prog.length}")
  a.get("out").foreach { out =>
    _root_.circt.stage.ChiselStage.emitSystemVerilog(new SCLFolded(cfg),
      firtoolOpts = Array("--disable-all-randomization", "--strip-debug-info", "--split-verilog", "-o", out))
  }
}
