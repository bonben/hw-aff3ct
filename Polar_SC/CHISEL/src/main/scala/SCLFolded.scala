package PolarSC

import chisel3._
import chisel3.util._
import scala.collection.mutable

/** Décodeur SC à liste replié : un chemin de données réutilisé, piloté par un microprogramme tiré des bits gelés.
  * Spécification exacte : bench/src/Decoder_polar_SCL_folded_hw.hpp.
  *
  * @param l   taille de la liste (puissance de 2)
  * @param p   LLR traités par chemin et par cycle (puissance de 2) ; les L chemins sont traités en parallèle
  * @param f   taille maximale d'une feuille rapide (taux 1, SPC, répétition), 4 <= f <= p
  * @param crc matrice de contrôle du CRC : une ligne par bit de CRC, K colonnes (vide : pas de CRC)
  *
  * Rangement : un noeud de l'étage t (2^t valeurs) tient en mots {haut, bas} de deux demi-mots de p valeurs.
  * t = 0 : une valeur dans le demi-mot bas. 1 <= t <= log2 p : un mot, première moitié du noeud en bas, seconde
  * en haut. Au-delà : mot c = (tranche c de la première moitié, tranche c de la seconde). Un mot de l'étage
  * t + 1 donne donc directement les opérandes a (bas) et b (haut) de la tranche c de f et de g vers l'étage t.
  * Chaque mémoire a un emplacement par chemin ; un pointeur par étage et par chemin dit dans quel emplacement
  * lire, il est recomposé à chaque tri et remis à l'identité quand l'étage est réécrit.
  */
case class FoldedCfg(frozen: Seq[Boolean], qc: Int, qi: Int, qp: Int, l: Int, p: Int, f: Int, crc: Seq[Seq[Boolean]]) {
  val n: Int  = frozen.length
  val ln: Int = log2Ceil(n)
  val lp: Int = log2Ceil(p)
  val lb: Int = log2Ceil(l)
  val lf: Int = log2Ceil(f)
  require(isPow2(n) && isPow2(p) && isPow2(l) && isPow2(f) && l >= 2 && f >= 4 && f <= p && n >= 2 * p && qi >= qc && qc >= 2)
  def w(s: Int): Int = math.min(1 << s, p)
  def c(s: Int): Int = (1 << s) / w(s)
  /** Premier mot de l'étage t. */
  def base(t: Int): Int = if (t == 0) 0 else 1 + (1 until t).map(u => c(u - 1)).sum
  val depthL: Int = base(ln)     // LLR : étages 0 à ln - 1 (l'étage ln est le canal)
  val depthX: Int = base(ln + 1) // sommes partielles : étages 0 à ln
  val modeLo: Int = lp + 1
  val modeHi: Int = lp + 2
  /** Adresse et mode d'accès de la tranche `ch` (w(s) valeurs) d'un noeud de l'étage s. */
  def chunk(s: Int, ch: Int): (Int, Int) = if (s <= lp) (base(s), s) else (base(s) + ch % c(s - 1), modeLo + ch / c(s - 1))
}

object FOp {
  val NOP = 0; val F = 1; val G = 2; val R0 = 3; val LRD = 4; val LC = 5; val SORT = 6; val LWR = 7; val COMB = 8; val END = 9; val LCB = 10
  val R1 = 0; val SPC = 1; val REP = 2
}

/** Micro-instruction : une par cycle. a1/m1/s1 : lecture des LLR (adresse, mode, étage du pointeur ; ch : canal).
  * a2/m2/s2 : lecture du résultat du fils gauche (z2 : nul). a3/m3 : résultat du fils droit (z3 : nul).
  * aw/mw/sw : écriture (LLR pour F et G, sommes partielles pour LWR et COMB ; dxl : mémoire des fils gauches). */
case class Ins(op: Int, a1: Int = 0, m1: Int = 0, s1: Int = 0, ch: Boolean = false, a2: Int = 0, m2: Int = 0, s2: Int = 0, z2: Boolean = false,
               a3: Int = 0, m3: Int = 0, z3: Boolean = false, aw: Int = 0, mw: Int = 0, sw: Int = 0, dxl: Boolean = false,
               first: Boolean = false, ty: Int = 0, t: Int = 0, pi: Int = 0)

class FoldedFmt(cfg: FoldedCfg) {
  private val aL = log2Ceil(math.max(cfg.depthL, cfg.c(cfg.ln - 1)) + 1)
  private val aX = log2Ceil(cfg.depthX + 1)
  private val mW = log2Ceil(cfg.lp + 3)
  private val sW = log2Ceil(cfg.ln)
  val fields: Seq[(String, Int)] = Seq(
    "op" -> 4, "a1" -> aL, "m1" -> mW, "s1" -> sW, "ch" -> 1, "a2" -> aX, "m2" -> mW, "s2" -> sW, "z2" -> 1, "a3" -> aX, "m3" -> mW, "z3" -> 1,
    "aw" -> math.max(aL, aX), "mw" -> mW, "sw" -> sW, "dxl" -> 1, "first" -> 1, "ty" -> 2, "t" -> log2Ceil(cfg.lf + 1), "pi" -> cfg.lb)
  val off: Map[String, Int] = fields.scanLeft(0)(_ + _._2).zip(fields.map(_._1)).map(_.swap).toMap
  val wd: Map[String, Int]  = fields.toMap
  val width: Int            = fields.map(_._2).sum
  def pack(i: Ins): BigInt = {
    def b(x: Boolean) = if (x) 1 else 0
    val v = Map("op" -> i.op, "a1" -> i.a1, "m1" -> i.m1, "s1" -> i.s1, "ch" -> b(i.ch), "a2" -> i.a2, "m2" -> i.m2, "s2" -> i.s2, "z2" -> b(i.z2),
      "a3" -> i.a3, "m3" -> i.m3, "z3" -> b(i.z3), "aw" -> i.aw, "mw" -> i.mw, "sw" -> i.sw, "dxl" -> b(i.dxl), "first" -> b(i.first),
      "ty" -> i.ty, "t" -> i.t, "pi" -> i.pi)
    fields.map { case (k, w) => require(v(k) >= 0 && v(k) < (1 << w), s"champ $k"); BigInt(v(k)) << off(k) }.sum
  }
  def get(u: UInt, k: String): UInt = u(off(k) + wd(k) - 1, off(k))
}

object FoldedProg {
  /** Microprogramme (avec les cycles d'attente entre une écriture et la lecture du même mot) et comptes par type. */
  def build(cfg: FoldedCfg): (Seq[Ins], Map[String, Int]) = {
    import FOp._
    val raw = mutable.ArrayBuffer[Ins]()
    val cnt = mutable.Map[String, Int]().withDefaultValue(0)
    // rend true si le résultat du noeud est nul (taux 0). dxl : le résultat va dans la mémoire des fils gauches.
    def node(s: Int, off: Int, dxl: Boolean): Boolean = {
      val nn = 1 << s
      val fz = cfg.frozen.slice(off, off + nn)
      val nf = fz.count(identity)
      if (nf == nn) {
        require(s < cfg.ln, "code sans bit d'information")
        for (ch <- 0 until cfg.c(s)) { val (a, m) = cfg.chunk(s, ch); raw += Ins(R0, a1 = a, m1 = m, s1 = s) }
        cnt("R0") += 1
        return true
      }
      val r1  = nf == 0
      val spc = nn >= 4 && nf == 1 && fz.head
      val rep = nn >= 2 && nf == nn - 1 && !fz.last
      if (nn <= cfg.f && (r1 || spc || rep)) {
        val ty = if (r1) R1 else if (spc) SPC else REP
        val (a, m) = cfg.chunk(s, 0)
        raw += Ins(LRD, a1 = a, m1 = m, s1 = s)
        raw += Ins(LC, ty = ty, t = s)
        raw += Ins(LCB, ty = ty, t = s)
        for (i <- 0 until cfg.l) raw += Ins(SORT, ty = ty, t = s, pi = i, first = i == 0)
        raw += Ins(LWR, ty = ty, t = s, aw = a, mw = m, sw = s, dxl = dxl)
        cnt(Seq("R1", "SPC", "REP")(ty)) += 1
        return false
      }
      val t = s - 1
      for (ch <- 0 until cfg.c(t)) {
        val (aw, mw) = cfg.chunk(t, ch)
        raw += (if (s == cfg.ln) Ins(F, a1 = ch, ch = true, aw = aw, mw = mw, sw = t) else Ins(F, a1 = cfg.base(s) + ch, s1 = s, aw = aw, mw = mw, sw = t))
      }
      val lz = node(t, off, true)
      for (ch <- 0 until cfg.c(t)) {
        val (aw, mw) = cfg.chunk(t, ch)
        val (a2, m2) = cfg.chunk(t, ch)
        val g = Ins(G, a2 = a2, m2 = m2, s2 = t, z2 = lz, aw = aw, mw = mw, sw = t)
        raw += (if (s == cfg.ln) g.copy(a1 = ch, ch = true) else g.copy(a1 = cfg.base(s) + ch, s1 = s))
      }
      val rz = node(t, off + nn / 2, false)
      for (ch <- 0 until cfg.c(t)) {
        val (a, m) = cfg.chunk(t, ch)
        raw += Ins(COMB, a2 = a, m2 = m, s2 = t, z2 = lz, a3 = a, m3 = m, z3 = rz, aw = cfg.base(s) + ch, sw = math.min(s, cfg.ln - 1), dxl = dxl)
      }
      cnt("noeuds développés") += 1
      false
    }
    node(cfg.ln, 0, false)
    // mémoires : 0 LLR, 1 fils gauches, 2 fils droits
    def reads(i: Ins): Set[(Int, Int)] = i.op match {
      case F          => if (i.ch) Set() else Set((0, i.a1))
      case G          => (if (i.ch) Set() else Set((0, i.a1))) ++ (if (i.z2) Set() else Set((1, i.a2)))
      case R0 | LRD   => Set((0, i.a1))
      case COMB       => (if (i.z2) Set() else Set((1, i.a2))) ++ (if (i.z3) Set() else Set((2, i.a3)))
      case _          => Set()
    }
    def writes(i: Ins): Set[(Int, Int)] = i.op match {
      case F | G      => Set((0, i.aw))
      case LWR | COMB => Set((if (i.dxl) 1 else 2, i.aw))
      case _          => Set()
    }
    val out = mutable.ArrayBuffer[Ins]()
    for (i <- raw) {
      if (out.nonEmpty && (writes(out.last) & reads(i)).nonEmpty) { out += Ins(NOP); cnt("attentes") += 1 }
      out += i
    }
    out ++= Seq(Ins(END), Ins(NOP), Ins(NOP), Ins(NOP))
    for (i <- raw) cnt("cycles " + Seq("NOP", "F", "G", "R0", "LRD", "LC", "SORT", "LWR", "COMB", "END", "LCB")(i.op)) += 1
    (out.toSeq, cnt.toMap)
  }
}

class SCLFolded(cfg: FoldedCfg) extends Module {
  import FOp._
  private val (n, ln, l, p, f, lp, lb) = (cfg.n, cfg.ln, cfg.l, cfg.p, cfg.f, cfg.lp, cfg.lb)
  private val q     = cfg.qi
  private val mb    = q - 1
  private val mi    = (1 << mb) - 1
  private val qp    = cfg.qp
  private val pmMax = (1 << qp) - 1
  private val lfb   = math.max(1, cfg.lf)

  val io = IO(new Bundle {
    val in_valid  = Input(Bool())
    val in_ready  = Output(Bool())
    val llr       = Input(UInt((n * cfg.qc).W))
    val out_valid = Output(Bool())
    val x         = Output(UInt(n.W))
  })

  private val fmt       = new FoldedFmt(cfg)
  private val (prog, _) = FoldedProg.build(cfg)
  val programLength: Int = prog.length
  // Vivado refuse une constante de plus d'un million de bits : le microprogramme est découpé en tranches de champs
  private val romN  = (BigInt(prog.length) * fmt.width / 900000).toInt + 1
  private val romW  = (fmt.width + romN - 1) / romN
  private val words = prog.map(fmt.pack)
  private val roms  = (0 until romN).map { k =>
    val (lo, wk) = (k * romW, math.min(romW, fmt.width - k * romW))
    VecInit(words.map(v => ((v >> lo) & ((BigInt(1) << wk) - 1)).U(wk.W)))
  }

  private val sIdle :: sRun :: sChk :: sChkW :: sDec :: Nil = Enum(5)
  private val state  = RegInit(sIdle)
  private val pc     = Reg(UInt(log2Ceil(prog.length + 1).W))
  private val llrReg = Reg(UInt((n * cfg.qc).W))
  private val start  = io.in_valid && state === sIdle
  io.in_ready := state === sIdle

  // lecture du microprogramme (registre), lecture des mémoires (registre), exécution
  private val irR = RegNext(if (romN == 1) roms.head(pc) else Cat(roms.reverse.map(_(pc))))
  private val vR  = RegNext(state === sRun, false.B)
  private val irE = RegNext(irR)
  private val vE  = RegNext(vR && state === sRun, false.B)
  private def fR(k: String): UInt = fmt.get(irR, k)
  private def fE(k: String): UInt = fmt.get(irE, k)
  private val op = Mux(vE, fE("op"), NOP.U)

  private def satq(x: UInt): UInt = if (x.getWidth <= qp) x.pad(qp) else Mux(x > pmMax.U, pmMax.U, x)(qp - 1, 0)
  private def satAdd(a: UInt, b: UInt): UInt = satq(a +& b)
  private def elems(u: UInt, e: Int, cnt: Int): Seq[UInt] = (0 until cnt).map(i => u((i + 1) * e - 1, i * e))
  private def cat(s: Seq[UInt]): UInt = Cat(s.reverse)

  /** Tranche de p valeurs d'un noeud, lue dans un mot (bas, haut) selon le mode. */
  private def ext(lo: Seq[UInt], hi: Seq[UInt], mode: UInt): Seq[UInt] = {
    val z = 0.U(lo.head.getWidth.W)
    (0 until p).map { i =>
      val opts = (0 to lp).map { m =>
        val v = if (m == 0) (if (i == 0) lo(0) else z) else { val h = 1 << (m - 1); if (i < h) lo(i) else if (i < 2 * h) hi(i - h) else z }
        m.U -> v
      } ++ Seq(cfg.modeLo.U -> lo(i), cfg.modeHi.U -> hi(i))
      MuxLookup(mode, z)(opts)
    }
  }
  /** Inverse : (bas, haut) du mot à écrire pour une tranche `d`. */
  private def ins(d: Seq[UInt], mode: UInt): (Seq[UInt], Seq[UInt]) = {
    val z = 0.U(d.head.getWidth.W)
    val lo = (0 until p).map { i =>
      MuxLookup(mode, d(i))((0 to lp).map { m => m.U -> (if (m == 0) (if (i == 0) d(0) else z) else if (i < (1 << (m - 1))) d(i) else z) })
    }
    val hi = (0 until p).map { i =>
      MuxLookup(mode, d(i))((0 to lp).map { m => m.U -> (if (m >= 1 && i < (1 << (m - 1))) d((1 << (m - 1)) + i) else z) })
    }
    (lo, hi)
  }

  // ---- mémoires : un mot = les L emplacements côte à côte
  private val llrLo = SyncReadMem(cfg.depthL, UInt((l * p * q).W))
  private val llrHi = SyncReadMem(cfg.depthL, UInt((l * p * q).W))
  private val xlMem = SyncReadMem(cfg.depthX, UInt((l * 2 * p).W))
  private val xrMem = SyncReadMem(cfg.depthX, UInt((l * 2 * p).W))
  private val chkAddr = Wire(UInt(log2Ceil(cfg.depthX + 1).W))
  private val llrLoQ  = llrLo.read(fR("a1"))
  private val llrHiQ  = llrHi.read(fR("a1"))
  private val xlQ     = xlMem.read(fR("a2"))
  private val xrQ     = xrMem.read(Mux(state === sChk, chkAddr, fR("a3")))

  private val pm  = Reg(Vec(l, UInt(qp.W)))
  private val ptr = Reg(Vec(ln, Vec(l, UInt(lb.W)))) // LLR
  private val pxl = Reg(Vec(ln, Vec(l, UInt(lb.W)))) // résultats des fils gauches

  // ---- opérandes de l'étage d'exécution
  private val chWords = (0 until cfg.c(ln - 1)).map { c =>
    def e(i: Int): UInt = { val v = llrReg((i + 1) * cfg.qc - 1, i * cfg.qc); Cat(v(cfg.qc - 1), v(cfg.qc - 2, 0).pad(mb)) }
    (cat((0 until p).map(i => e(c * p + i))), cat((0 until p).map(i => e(n / 2 + c * p + i))))
  }
  private val chLo = VecInit(chWords.map(_._1))(fE("a1"))
  private val chHi = VecInit(chWords.map(_._2))(fE("a1"))
  private val ptrR = ptr(fE("s1"))
  private val pxlR = pxl(fE("s2"))
  private val isCh = fE("ch")(0)
  private val pLo = (0 until l).map(j => elems(Mux(isCh, chLo, VecInit(elems(llrLoQ, p * q, l))(ptrR(j))), q, p))
  private val pHi = (0 until l).map(j => elems(Mux(isCh, chHi, VecInit(elems(llrHiQ, p * q, l))(ptrR(j))), q, p))
  private val xlW = (0 until l).map(j => VecInit(elems(xlQ, 2 * p, l))(pxlR(j)))
  private val xrW = elems(xrQ, 2 * p, l)
  private val xlc = (0 until l).map(j => Mux(fE("z2")(0), 0.U(p.W), cat(ext(elems(xlW(j), 1, p), elems(xlW(j)(2 * p - 1, p), 1, p), fE("m2")))))
  private val xrc = (0 until l).map(j => Mux(fE("z3")(0), 0.U(p.W), cat(ext(elems(xrW(j), 1, p), elems(xrW(j)(2 * p - 1, p), 1, p), fE("m3")))))

  // ---- f et g
  private def fFn(a: UInt, b: UInt): UInt = {
    val (ma, mc) = (a(mb - 1, 0), b(mb - 1, 0))
    Cat(a(mb) ^ b(mb), Mux(ma < mc, ma, mc))
  }
  private def gFn(a: UInt, b: UInt, u: Bool): UInt = {
    val (ma, mc) = (a(mb - 1, 0), b(mb - 1, 0))
    val sa   = a(mb) ^ u
    val sb   = b(mb)
    val sum  = ma +& mc
    val sumS = Mux(sum > mi.U, mi.U, sum)(mb - 1, 0)
    Mux(sa === sb, Cat(sb, sumS), Mux(mc >= ma, Cat(sb, mc - ma), Cat(sa, ma - mc)))
  }
  private val isG = op === G.U
  private val fg = (0 until l).map(j => (0 until p).map(i => Mux(isG, gFn(pLo(j)(i), pHi(j)(i), xlc(j)(i)), fFn(pLo(j)(i), pHi(j)(i)))))
  private val fgW = fg.map(d => ins(d, fE("mw")))
  when(op === F.U || isG) {
    when(fE("mw") =/= cfg.modeHi.U) { llrLo.write(fE("aw"), cat(fgW.map(w => cat(w._1)))) }
    when(fE("mw") =/= cfg.modeLo.U) { llrHi.write(fE("aw"), cat(fgW.map(w => cat(w._2)))) }
    for (j <- 0 until l) ptr(fE("sw"))(j) := j.U
  }

  // ---- taux 0 et lecture d'une feuille
  private val nodeCh = (0 until l).map(j => ext(pLo(j), pHi(j), fE("m1")))
  // la pénalité d'une tranche est enregistrée puis ajoutée au cycle suivant (aucun tri ne suit de si près)
  private val penV = RegNext(op === R0.U, false.B)
  private val penR = Reg(Vec(l, UInt(qp.W)))
  for (j <- 0 until l) penR(j) := satq(nodeCh(j).map(e => Mux(e(mb), e(mb - 1, 0), 0.U)).reduce(_ +& _))
  when(penV) { for (j <- 0 until l) pm(j) := satAdd(pm(j), penR(j)) }
  private val nl = Reg(Vec(l, Vec(f, UInt(q.W))))
  when(op === LRD.U) { for (j <- 0 until l; i <- 0 until f) nl(j)(i) := nodeCh(j)(i) }

  // ---- candidats d'une feuille rapide
  private val tE    = fE("t")
  private val t0    = tE === 0.U
  private val ty    = fE("ty")
  private val nMask = VecInit((0 to cfg.lf).map(t => ((BigInt(1) << (1 << t)) - 1).U(f.W)))(tE)
  private val tR1a  = Seq(0, 1, 0, 0, 0, 0, 0, 0)
  private val tR1   = Seq(0, 1, 2, 3, 0, 0, 0, 0)
  private val tSpc0 = Seq(0, 3, 5, 9, 6, 10, 12, 15)
  private val tSpc1 = Seq(1, 2, 4, 8, 7, 11, 13, 14)
  private def fmOf(par: Bool, v: Int): UInt = Mux(ty === SPC.U, Mux(par, tSpc1(v).U(4.W), tSpc0(v).U(4.W)), Mux(t0, tR1a(v).U(4.W), tR1(v).U(4.W)))
  private val nv = Mux(ty === SPC.U, 8.U(4.W), Mux(ty === REP.U || t0, 2.U(4.W), 4.U(4.W)))

  private val cost = Reg(Vec(l, Vec(8, UInt(qp.W)))) // métrique candidate : PM du chemin + coût
  private val mkR  = Reg(Vec(l, Vec(4, UInt(mb.W))))
  private val s0R  = Reg(Vec(l, UInt(qp.W)))
  private val s1R  = Reg(Vec(l, UInt(qp.W)))
  private val sgn  = Reg(Vec(l, UInt(f.W)))
  private val idx  = Reg(Vec(l, Vec(4, UInt(lfb.W))))
  private val parR = Reg(Vec(l, Bool()))
  when(op === LC.U) {
    for (j <- 0 until l) {
      val mags = (0 until f).map(i => nl(j)(i)(mb - 1, 0))
      val sg   = cat((0 until f).map(i => nl(j)(i)(mb))) & nMask
      val key  = (0 until f).map(i => Cat(!nMask(i), mags(i)))
      val rank = (0 until f).map(i => PopCount((0 until f).filter(_ != i).map(k => if (k < i) key(k) <= key(i) else key(k) < key(i))))
      val mk   = (0 until 4).map(k => Mux1H((0 until f).map(i => (rank(i) === k.U) -> mags(i))))
      val ik   = (0 until 4).map(k => Mux1H((0 until f).map(i => (rank(i) === k.U) -> i.U(lfb.W))))
      val par  = sg.xorR
      val s0   = (0 until f).map(i => Mux(sg(i), mags(i), 0.U)).reduce(_ +& _)
      val s1   = (0 until f).map(i => Mux(!sg(i) && nMask(i), mags(i), 0.U)).reduce(_ +& _)
      s0R(j)  := satq(s0)
      s1R(j)  := satq(s1)
      for (k <- 0 until 4) mkR(j)(k) := mk(k)
      sgn(j)  := sg
      parR(j) := par
      for (k <- 0 until 4) idx(j)(k) := ik(k)
    }
  }

  when(op === LCB.U) {
    for (j <- 0 until l; v <- 0 until 8) {
      val fm = fmOf(parR(j), v)
      val c  = satq((0 until 4).map(k => Mux(fm(k), mkR(j)(k), 0.U)).reduce(_ +& _))
      cost(j)(v) := satAdd(pm(j), if (v == 0) Mux(ty === REP.U, s0R(j), c) else if (v == 1) Mux(ty === REP.U, s1R(j), c) else c)
    }
  }

  // ---- tri : la liste triée reçoit les candidats d'un chemin par cycle
  private val eW = qp + lb + 3
  private val slV = Reg(Vec(l, Bool()))
  private val slE = Reg(Vec(l, UInt(eW.W))) // {pm, chemin, variante}
  private def ePm(e: UInt): UInt = e(eW - 1, lb + 3)
  when(op === SORT.U) {
    val pi   = fE("pi")
    val cs   = cost(pi)
    val vv   = (0 until 8).map(v => v.U < nv)
    val pmc  = (0 until 8).map(v => cs(v))
    val oldV = (0 until l).map(r => slV(r) && !fE("first")(0))
    val rkE  = (0 until l).map(r => r.U +& PopCount((0 until 8).map(v => vv(v) && pmc(v) < ePm(slE(r)))))
    val rkN = (0 until 8).map { v =>
      PopCount((0 until l).map(r => oldV(r) && ePm(slE(r)) <= pmc(v))) +&
        PopCount((0 until 8).filter(_ != v).map(u => vv(u) && (if (u < v) pmc(u) <= pmc(v) else pmc(u) < pmc(v))))
    }
    val newE = (0 until 8).map(v => Cat(pmc(v), pi, v.U(3.W)))
    for (r <- 0 until l) {
      val hits = (0 until l).map(k => oldV(k) && rkE(k) === r.U) ++ (0 until 8).map(v => vv(v) && rkN(v) === r.U)
      slV(r) := hits.reduce(_ || _)
      slE(r) := Mux1H(hits.zip((0 until l).map(slE(_)) ++ newE))
    }
  }

  // ---- fin de feuille : mots retenus, métriques normalisées, pointeurs recomposés
  private val leafW = (0 until l).map { j =>
    val e  = slE(j)
    val a  = e(lb + 2, 3)
    val v  = e(2, 0)
    val fm = VecInit((0 until 8).map(k => fmOf(parR(a), k)))(v)
    val fl = (0 until 4).map(k => Mux(fm(k), UIntToOH(idx(a)(k), f), 0.U(f.W))).reduce(_ | _)
    val x  = (Mux(ty === REP.U, Fill(f, v(0)), sgn(a) ^ fl) & nMask).pad(p)
    val (lo, hi) = ins(elems(x, 1, p), fE("mw"))
    Cat(cat(hi), cat(lo))
  }
  private val combW = (0 until l).map(j => Cat(xrc(j), xlc(j) ^ xrc(j)))
  private val xWr   = cat((0 until l).map(j => Mux(op === LWR.U, leafW(j), combW(j))))
  when(op === LWR.U) {
    for (j <- 0 until l) {
      val a = slE(j)(lb + 2, 3)
      pm(j) := ePm(slE(j)) - ePm(slE(0))
      for (s <- 0 until ln) {
        ptr(s)(j) := ptr(s)(a)
        pxl(s)(j) := pxl(s)(a)
      }
    }
  }
  when(op === LWR.U || op === COMB.U) {
    when(fE("dxl")(0)) {
      xlMem.write(fE("aw"), xWr)
      for (j <- 0 until l) pxl(fE("sw"))(j) := j.U
    }.otherwise { xrMem.write(fE("aw"), xWr) }
  }

  // ---- sélection finale : lecture du mot de chaque chemin, dans l'ordre, jusqu'au premier CRC juste
  private val nw   = cfg.c(ln - 1)
  private val info = cfg.frozen.zipWithIndex.filter(!_._1).map(_._2)
  require(cfg.crc.forall(_.length == info.length), "la matrice du CRC n'a pas K colonnes")
  private val rows = cfg.crc.map(r => info.zip(r).filter(_._2).map(_._1).toSet)
  private val ckC  = Reg(UInt(log2Ceil(nw + 1).W))
  private val ckP  = Reg(UInt(lb.W))
  private val ckV  = RegNext(state === sChk, false.B)
  private val ckCd = RegNext(ckC)
  private val cw   = Reg(Vec(2 * nw, UInt(p.W)))
  private val cw0  = Reg(Vec(2 * nw, UInt(p.W)))
  private val syn  = Reg(UInt(math.max(1, rows.size).W))
  private val outV = RegInit(false.B)
  private val outX = Reg(UInt(n.W))
  chkAddr := cfg.base(ln).U(chkAddr.getWidth.W) + ckC
  outV := false.B
  when(ckV) {
    val w  = VecInit(xrW)(ckP)
    val lo = w(p - 1, 0)
    val hi = w(2 * p - 1, p)
    for (c <- 0 until nw) when(ckCd === c.U) { cw(c) := lo; cw(nw + c) := hi }
    if (rows.nonEmpty) {
      val contrib = cat(rows.map { r =>
        val mLo = VecInit((0 until nw).map(c => (0 until p).map(i => if (r(c * p + i)) BigInt(1) << i else BigInt(0)).sum.U(p.W)))(ckCd)
        val mHi = VecInit((0 until nw).map(c => (0 until p).map(i => if (r(n / 2 + c * p + i)) BigInt(1) << i else BigInt(0)).sum.U(p.W)))(ckCd)
        (lo & mLo).xorR ^ (hi & mHi).xorR
      })
      syn := Mux(ckCd === 0.U, 0.U, syn) ^ contrib
    }
  }
  switch(state) {
    is(sIdle) {
      when(start) {
        llrReg := io.llr
        pc     := 0.U
        state  := sRun
        for (j <- 0 until l) pm(j) := (if (j == 0) 0 else pmMax).U
      }
    }
    is(sRun) {
      pc := pc + 1.U
      when(op === END.U) { state := sChk; ckC := 0.U; ckP := 0.U }
    }
    is(sChk) {
      ckC := ckC + 1.U
      when(ckC === (nw - 1).U) { state := sChkW }
    }
    is(sChkW) { state := sDec }
    is(sDec) {
      val ok = if (rows.isEmpty) true.B else syn === 0.U
      when(ckP === 0.U) { cw0 := cw }
      when(ok || ckP === (l - 1).U) {
        outV  := true.B
        outX  := Mux(ok, cat(cw), Mux(ckP === 0.U, cat(cw), cat(cw0)))
        state := sIdle
      }.otherwise { ckP := ckP + 1.U; ckC := 0.U; state := sChk }
    }
  }
  io.out_valid := outV
  io.x         := outX
}
