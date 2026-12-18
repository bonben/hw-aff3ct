package PolarSC

import chisel3._
import chisel3.util._
import scala.collection.mutable

/** Paramètres du décodeur SC déroulé.
  *
  * @param frozen  bits gelés (true = gelé), longueur N
  * @param qc      bits des LLR du canal, signe compris
  * @param qi      bits des LLR internes, signe compris (saturation)
  * @param budget  niveaux de logique admis entre deux registres
  * @param bramMin retard à partir duquel une ligne à retard passe en mémoire bloc
  * @param ffMax   retard jusqu'auquel une ligne à retard reste en bascules (au-delà : SRL)
  * @param gMode   forme de g : 0 = précalcul dès l'arrivée des LLR puis sélection (un étage après u, 2q+1 bits retardés
  *                par paire), 1 = même précalcul fait au dernier cycle (2q bits retardés), 2 = calcul direct après u
  *                (s = e xor u, puis multiplexeur : le moins de LUT, deux niveaux de logique)
  * @param ii      intervalle entre deux trames, en cycles (1 : entièrement pipeliné). Au-delà de 1, le décodeur est
  *                semi-déroulé : une ligne à retard de d cycles devient ceil(d / ii) registres validés un cycle sur ii
  * @param hier    taille des sous-arbres enfermés chacun dans un module (0 : un seul module à plat). Ne change ni la
  *                logique ni les étages : sert à ce que la synthèse traite le décodeur par morceaux
  */
case class Cfg(frozen: Seq[Boolean], qc: Int, qi: Int, budget: Int, bramMin: Int = Int.MaxValue, ffMax: Int = 2, spcPairsMax: Int = 32, gMode: Int = 0, ii: Int = 1, hier: Int = 0, short: Int = 0) {
  val n: Int  = frozen.length
  val k: Int  = frozen.count(!_)
  val mc: Int = (1 << (qc - 1)) - 1
  val mi: Int = (1 << (qi - 1)) - 1
  require(isPow2(n) && qc >= 2 && qi >= qc && ii >= 1)
}

/** Signal daté : `t` = étage de pipeline, `lv` = niveaux de logique depuis le dernier registre,
  * `xf` = nombre de signaux combinés par ou exclusif sans niveau compté (absorbés par la LUT suivante). */
class Raw(val bits: UInt, val w: Int, val t: Int, val lv: Int, val xf: Int = 1)

/** Vecteur de n LLR en signe + module, modules sur mb bits bornés par `bound`. Valeur i dans les bits [i*(mb+1) +: mb+1]. */
class Llr(val raw: Raw, val n: Int, val mb: Int, val bound: Int) { val q: Int = mb + 1 }

class Stats(ffMax: Int) {
  val delays  = mutable.ArrayBuffer[(Int, Int, Boolean)]() // largeur, retard, mémoire bloc
  var fVals   = 0
  var gVals   = 0
  var spcVals = 0
  var xorBits = 0
  val spcSizes = mutable.Map[Int, Int]()
  val fastSizes = mutable.Map[Int, Int]()
  def ffs: Long  = delays.map { case (w, d, b) => if (b) 3L * w else if (d <= ffMax) w.toLong * d else w.toLong }.sum
  def srls: Long = delays.map { case (w, d, b) => if (b || d <= ffMax) 0L else w.toLong * ((d - 1 + 31) / 32) }.sum
  def brams: Int = delays.map { case (w, _, b) => if (b) (w + 71) / 72 else 0 }.sum
  def delayBits: Long = delays.map { case (w, d, _) => w.toLong * d }.sum
}

/** Construit le décodeur en insérant les registres automatiquement.
  *
  * Chaque opération a un coût en niveaux de logique. Quand le cumul dépasserait `budget`, ses entrées sont
  * d'abord enregistrées. Les entrées qui arrivent plus tôt que les autres passent par une ligne à retard.
  * En mode `dry`, rien n'est construit : seuls les étages et les retards sont comptés.
  */
class Builder(val cfg: Cfg, protected val dry: Boolean, protected val clock: Clock) {
  val stats = new Stats(cfg.ffMax)

  /** Phase du décodeur semi-déroulé : anneau à un bit chaud, `ring(p)` vaut 1 aux cycles congrus à p modulo ii.
    * Un signal de l'étage t est valide aux cycles congrus à t ; l'entrée (étage 0) est prise quand ring(0) vaut 1. */
  def ring: Vec[Bool] = {
    if (ctxRing == null) {
      val r = RegInit(VecInit((0 until cfg.ii).map(i => (i == 0).B)))
      for (i <- 0 until cfg.ii) r(i) := r((i + cfg.ii - 1) % cfg.ii)
      ctxRing = r
    }
    ctxRing
  }
  // un anneau par module : tous partent de la même remise à zéro, ils restent donc en phase
  private var ctxRing: Vec[Bool] = null
  private var boxCount            = 0
  protected var boxDepth          = 0

  /** Construit `body` dans un module à part (si cfg.hier > 0) : mêmes signaux, mêmes dates, hiérarchie en plus. */
  protected def boxed(ins: Seq[Raw])(body: Seq[Raw] => Seq[Raw]): Seq[Raw] =
    if (dry || cfg.hier == 0 || boxDepth > 0) body(ins)
    else {
      var meta: Seq[Raw] = null
      val saved = ctxRing
      ctxRing = null
      boxDepth += 1
      boxCount += 1
      val m = Module(new Box(s"Sub$boxCount", ins.map(_.w), is => {
        meta = body(is.zip(ins).map { case (b, r) => new Raw(b, r.w, r.t, r.lv, r.xf) })
        meta.map(_.bits)
      }))
      boxDepth -= 1
      ctxRing = saved
      m.in.zip(ins).foreach { case (p, r) => p := r.bits }
      meta.zip(m.out).map { case (r, p) => new Raw(p, r.w, r.t, r.lv, r.xf) }
    }

  protected def delay(r: Raw, d: Int): UInt =
    if (d == 0) r.bits
    else {
      // semi-déroulé : chaque registre validé à la phase de l'entrée tient sa valeur ii cycles
      val gated = cfg.ii > 1 && d >= 2
      val steps = if (gated) (d + cfg.ii - 1) / cfg.ii else d
      val bram  = !gated && d >= cfg.bramMin && d >= 6 && r.w >= 36
      stats.delays += ((r.w, steps, bram))
      if (dry) null
      else {
        val m = Module(new DelayLine(r.w, steps, bram, cfg.ffMax))
        m.io.clk := Module.clock
        m.io.en  := (if (gated) ring(r.t % cfg.ii) else true.B)
        m.io.d   := r.bits
        m.io.q
      }
    }

  protected def op(ins: Seq[Raw], cost: Int, wOut: Int)(f: Seq[UInt] => UInt): Raw = {
    val t    = ins.map(_.t).max
    val lvIn = ins.map(r => if (r.t < t) 0 else r.lv).max
    val reg  = cost > 0 && lvIn > 0 && lvIn + cost > cfg.budget
    val tt   = if (reg) t + 1 else t
    val al   = ins.map(r => delay(r, tt - r.t))
    new Raw(if (dry) null else f(al), wOut, tt, if (reg) cost else lvIn + cost)
  }

  // Coûts en niveaux de LUT à 6 entrées
  protected def cmpCost(mb: Int): Int = if (2 * mb <= 6) 1 else 2
  protected def xorCost(n: Int): Int = if (n <= 6) 1 else if (n <= 36) 2 else if (n <= 216) 3 else 4

  protected def field(b: UInt, i: Int, w: Int): UInt = b((i + 1) * w - 1, i * w)

  protected def signs(l: Llr): Raw =
    op(Seq(l.raw), 0, l.n) { case Seq(b) => VecInit((0 until l.n).map(i => b(i * l.q + l.mb))).asUInt }

  /** f(a, b) : signe = sa xor sb, module = min. a = première moitié, b = seconde. */
  protected def fOp(l: Llr): Llr = {
    val h = l.n / 2
    stats.fVals += h
    val r = op(Seq(l.raw), cmpCost(l.mb), h * l.q) { case Seq(b) =>
      VecInit((0 until h).map { i =>
        val a  = field(b, i, l.q)
        val c  = field(b, i + h, l.q)
        val ma = a(l.mb - 1, 0)
        val mc = c(l.mb - 1, 0)
        Cat(a(l.mb) ^ c(l.mb), Mux(ma < mc, ma, mc))
      }).asUInt
    }
    new Llr(r, h, l.mb, l.bound)
  }

  /** Précalcul de g(a, b, u) = b + (1 - 2u) a, saturé à mi, avant que u soit connu.
    *
    * Par paire : somme saturée (signes effectifs égaux), |b| - |a| en valeur absolue (signes opposés),
    * cmpN = (|b| < |a|), signe de b, e = sa xor sb. Champ : {somme, diff, cmpN, sb, e}.
    */
  private class GPre(val raw: Raw, val h: Int, val mb: Int, val mbo: Int, val nb: Int) { val w: Int = mbo + mb + 3 }

  private def gPre(l: Llr): GPre = {
    val h   = l.n / 2
    val nb  = math.min(2 * l.bound, cfg.mi)
    val mbo = log2Ceil(nb + 1)
    val sat = 2 * l.bound > cfg.mi
    val pw  = mbo + l.mb + 3
    val r = op(Seq(l.raw), cmpCost(l.mb), h * pw) { case Seq(b) =>
      VecInit((0 until h).map { i =>
        val a    = field(b, i, l.q)
        val c    = field(b, i + h, l.q)
        val ma   = a(l.mb - 1, 0)
        val mc   = c(l.mb - 1, 0)
        val sum  = ma +& mc
        val sumS = (if (sat) Mux(sum > cfg.mi.U, cfg.mi.U, sum) else sum)(mbo - 1, 0)
        val cLt  = mc < ma
        val diff = Mux(cLt, ma - mc, mc - ma)
        Cat(sumS, diff, cLt, c(l.mb), a(l.mb) ^ c(l.mb))
      }).asUInt
    }
    new GPre(r, h, l.mb, mbo, nb)
  }

  /** Sélection de g une fois u connu : un seul niveau de logique. Un résultat nul garde le signe de b. */
  private def gSel(p: GPre, u: Option[Raw]): Llr = {
    stats.gVals += p.h
    val r = op(Seq(p.raw) ++ u, 1, p.h * (p.mbo + 1)) { bs =>
      VecInit((0 until p.h).map { i =>
        val x    = field(bs.head, i, p.w)
        val e    = x(0)
        val sb   = x(1)
        val cLt  = x(2)
        val diff = x(p.mb + 2, 3).pad(p.mbo)
        val sum  = x(p.w - 1, p.mb + 3)
        val same = if (u.isDefined) !(e ^ bs(1)(i)) else !e
        Cat(sb ^ (!same && cLt), Mux(same, sum, diff))
      }).asUInt
    }
    new Llr(r, p.h, p.mbo, p.nb)
  }

  /** g calculé directement une fois u connu : s = sa xor sb xor u, puis module = s ? |b| - |a| en valeur absolue
    * : somme saturée, signe = sb xor (s et |b| < |a|). Les LLR attendent u tels quels (2q bits par paire).
    */
  protected def gDirect(l: Llr, u: Option[Raw]): Llr = {
    val h   = l.n / 2
    val mb  = l.mb
    val nb  = math.min(2 * l.bound, cfg.mi)
    val mbo = log2Ceil(nb + 1)
    val sat = 2 * l.bound > cfg.mi
    stats.gVals += h
    val e = op(Seq(l.raw), if (u.isEmpty) 1 else 0, h) { case Seq(b) =>
      VecInit((0 until h).map(i => b(i * l.q + mb) ^ b((i + h) * l.q + mb))).asUInt
    }
    val s = u match {
      case Some(x) => op(Seq(e, x), 1, h) { case Seq(a, b) => a ^ b(h - 1, 0) }
      case None    => e
    }
    val pw = 2 * mb + 1
    val ms = op(Seq(l.raw), 0, h * pw) { case Seq(b) => // {sb, |b|, |a|} : le signe de a ne sert plus
      VecInit((0 until h).map(i => Cat(field(b, i + h, l.q), field(b, i, l.q)(mb - 1, 0)))).asUInt
    }
    val cost = if (mb <= 3) 1 else if (mb <= 5) 2 else 3
    val r = op(Seq(ms, s), cost, h * (mbo + 1)) { case Seq(m, sv) =>
      VecInit((0 until h).map { i =>
        val x    = field(m, i, pw)
        val ma   = x(mb - 1, 0)
        val mc   = x(2 * mb - 1, mb)
        val sum  = ma +& mc
        val sumS = (if (sat) Mux(sum > cfg.mi.U, cfg.mi.U, sum) else sum)(mbo - 1, 0)
        val cLt  = mc < ma
        val diff = Mux(cLt, ma - mc, mc - ma).pad(mbo)
        Cat(x(2 * mb) ^ (sv(i) && cLt), Mux(sv(i), diff, sumS))
      }).asUInt
    }
    new Llr(r, h, mbo, nb)
  }

  /** g selon `gMode`, u connu (None : u = 0). */
  private def gOf(l: Llr, u: Option[Raw], early: GPre): Llr = cfg.gMode match {
    case 2 => gDirect(l, u)
    case 1 =>
      val tPre = u.map(_.t - 1).getOrElse(l.raw.t)
      val lD =
        if (tPre > l.raw.t) new Llr(new Raw(delay(l.raw, tPre - l.raw.t), l.raw.w, tPre, 0), l.n, l.mb, l.bound) else l
      gSel(gPre(lD), u)
    case _ => gSel(if (early != null) early else gPre(l), u)
  }

  /** Noeud SPC : décision dure, puis inversion du moins fiable (premier minimum) si la parité est fausse.
    *
    * Le minimum se cherche par comparaison de toutes les paires (un niveau de logique), puis par un ET par
    * élément : l'élément i est le premier minimum s'il est strictement inférieur aux précédents et inférieur
    * ou égal aux suivants.
    */
  private def spc(l: Llr): Raw = {
    val n = l.n
    stats.spcVals += n
    stats.spcSizes(n) = stats.spcSizes.getOrElse(n, 0) + 1
    val sg  = signs(l)
    val par = op(Seq(sg), xorCost(n), 1) { case Seq(s) => s.xorR }
    if (n > cfg.spcPairsMax) return spcTournament(l, sg, par)
    def pair(i: Int, j: Int): Int = i * n - i * (i + 1) / 2 + (j - i - 1) // i < j
    val le = op(Seq(l.raw), cmpCost(l.mb), n * (n - 1) / 2) { case Seq(b) =>
      VecInit((for (i <- 0 until n; j <- i + 1 until n) yield field(b, i, l.q)(l.mb - 1, 0) <= field(b, j, l.q)(l.mb - 1, 0))).asUInt
    }
    // termes de l'élément i : n - 1 bits qui doivent tous valoir 1
    var k = n - 1
    var terms = op(Seq(le), 0, n * k) { case Seq(b) =>
      VecInit((0 until n).flatMap(i => (0 until n).filter(_ != i).map(j => if (j > i) b(pair(i, j)) else !b(pair(j, i))))).asUInt
    }
    while (k > 4) { // réduction par ET à 6 entrées, tant que le dernier niveau ne tient pas dans une LUT avec s_i et la parité
      val k0 = k
      val k1 = (k + 5) / 6
      terms = op(Seq(terms), 1, n * k1) { case Seq(b) =>
        VecInit((0 until n).flatMap(i => (0 until k0 by 6).map(g => b(i * k0 + math.min(g + 6, k0) - 1, i * k0 + g).andR))).asUInt
      }
      k = k1
    }
    val kf = k
    op(Seq(sg, par, terms), 1, n) { case Seq(s, p, tm) =>
      VecInit((0 until n).map(i => s(i) ^ (p(0) && tm((i + 1) * kf - 1, i * kf).andR))).asUInt
    }
  }

  /** Grand noeud SPC : minimum par tournoi binaire (comparaison, puis sélection du module et de l'indice). */
  private def spcTournament(l: Llr, sg: Raw, par: Raw): Raw = {
    val n = l.n
    var cand = op(Seq(l.raw), 0, n * l.mb) { case Seq(b) =>
      VecInit((0 until n).map(i => field(b, i, l.q)(l.mb - 1, 0))).asUInt
    }
    var cnt = n
    var iw  = 0
    while (cnt > 1) {
      val ew   = l.mb + iw
      val half = cnt / 2
      val pcnt = cnt
      val cmp = op(Seq(cand), cmpCost(l.mb), cnt * ew + half) { case Seq(b) =>
        Cat(VecInit((0 until half).map(j => field(b, 2 * j, ew)(l.mb - 1, 0) <= field(b, 2 * j + 1, ew)(l.mb - 1, 0))).asUInt, b)
      }
      cand = op(Seq(cmp), 1, half * (ew + 1)) { case Seq(b) =>
        VecInit((0 until half).map { j =>
          val takeLo = b(pcnt * ew + j)
          Cat(!takeLo, Mux(takeLo, field(b, 2 * j, ew), field(b, 2 * j + 1, ew))) // {choix, indice précédent, module}
        }).asUInt
      }
      cnt = half
      iw += 1
    }
    // l'indice sur iw bits se compare en deux niveaux au plus
    val hit = op(Seq(cand), if (iw <= 6) 1 else 2, n) { case Seq(c) =>
      val idx = c(l.mb + iw - 1, l.mb)
      VecInit((0 until n).map(i => idx === i.U)).asUInt
    }
    op(Seq(sg, par, hit), 1, n) { case Seq(s, p, h) => s ^ (Fill(n, p(0)) & h) }
  }

  /** Recombinaison (xl xor xr, xr). Le ou exclusif n'est pas compté comme un niveau : la LUT qui suit (sélection
    * de g, ou exclusif du parent) l'absorbe, tant qu'elle ne combine pas plus de 3 signaux.
    */
  private def combine(xl: Raw, xr: Raw): Raw = {
    val t   = math.max(xl.t, xr.t)
    def eff(r: Raw): (Int, Int) = if (r.t < t) (0, 1) else (r.lv, r.xf)
    val (ll, lx) = eff(xl)
    val (rl, rx) = eff(xr)
    val reg = lx + rx > 3
    val tt  = if (reg) t + 1 else t
    val a   = delay(xl, tt - xl.t)
    val b   = delay(xr, tt - xr.t)
    new Raw(if (dry) null else Cat(b, a ^ b), xl.w + xr.w, tt, if (reg) 0 else math.max(ll, rl), if (reg) 2 else lx + rx)
  }

  /** Décode un noeud. Rend les n bits du mot de code partiel, ou None s'ils sont tous nuls (taux 0). */
  private def dec(l: Llr, fz: Seq[Boolean]): Option[Raw] =
    if (l.n == cfg.hier && !fz.forall(identity))
      boxed(Seq(l.raw))(is => dec0(new Llr(is.head, l.n, l.mb, l.bound), fz).toSeq).headOption
    else dec0(l, fz)

  private def dec0(l: Llr, fz: Seq[Boolean]): Option[Raw] = {
    val n = l.n
    if (fz.forall(identity)) None
    else if (!fz.exists(identity)) Some(signs(l))
    else if (n >= 4 && fz.head && !fz.tail.exists(identity)) Some(spc(l))
    else {
      val h        = n / 2
      val (fl, fr) = fz.splitAt(h)
      if (fl.forall(identity)) {
        val xr = dec(gOf(l, None, null), fr).get
        Some(new Raw(if (dry) null else Cat(xr.bits, xr.bits), n, xr.t, xr.lv, xr.xf))
      } else {
        val rightR0 = fr.forall(identity)
        val pre     = if (rightR0 || cfg.gMode != 0) null else gPre(l) // calculé dès l'arrivée des LLR, pendant le décodage du fils gauche
        val xl      = dec(fOp(l), fl).get
        if (rightR0) Some(new Raw(if (dry) null else Cat(0.U(h.W), xl.bits), n, xl.t, xl.lv, xl.xf))
        else {
          val xr = dec(gOf(l, Some(xl), pre), fr).get
          stats.xorBits += h
          Some(combine(xl, xr))
        }
      }
    }
  }

  /** `llr` doit sortir d'un registre. Rend le mot de code estimé, sorti d'un registre. */
  def build(llr0: UInt): Raw = {
    require(cfg.n > 0)
    // Code raccourci : les `short` dernières positions ne sont pas transmises, leur LLR est la constante +max (bit 0 sûr).
    val keep = (cfg.n - cfg.short) * cfg.qc
    val llr  = if (cfg.short == 0 || dry) llr0 else Cat(Fill(cfg.short, cfg.mc.U(cfg.qc.W)), llr0(keep - 1, 0))
    val root = new Llr(new Raw(llr, cfg.n * cfg.qc, 0, 0), cfg.n, cfg.qc - 1, cfg.mc)
    val x    = dec(root, cfg.frozen).get
    if (x.lv == 0 && x.xf == 1) x else new Raw(delay(x, 1), x.w, x.t + 1, 0)
  }
}

/** Module enveloppe d'un morceau du décodeur : ports in_i et out_i, contenu construit par `body`. */
class Box(name: String, ws: Seq[Int], body: Seq[UInt] => Seq[UInt]) extends Module {
  override def desiredName: String = name
  val in: Seq[UInt]  = ws.zipWithIndex.map { case (w, i) => IO(Input(UInt(w.W))).suggestName(s"in_$i") }
  private val res    = body(in)
  val out: Seq[UInt] = res.zipWithIndex.map { case (r, i) => IO(Output(chiselTypeOf(r))).suggestName(s"out_$i") }
  out.zip(res).foreach { case (p, r) => p := r }
}

object Builder {
  def make(cfg: Cfg, lc: Option[ListCfg], dry: Boolean, clock: Clock): Builder =
    lc.map(l => new ListBuilder(cfg, l, dry, clock)).getOrElse(new Builder(cfg, dry, clock))

  def dryRun(cfg: Cfg, lc: Option[ListCfg] = None): (Int, Stats) = {
    val b = make(cfg, lc, true, null)
    val x = b.build(null)
    (x.t, b.stats)
  }

  /** Plus petit seuil de retard tel que les lignes en mémoire bloc tiennent dans `maxBram` RAMB36. */
  def bramThreshold(cfg: Cfg, maxBram: Int, lc: Option[ListCfg] = None): Int = {
    if (maxBram <= 0) return Int.MaxValue
    val (_, s) = dryRun(cfg.copy(bramMin = Int.MaxValue), lc)
    val depths = s.delays.filter { case (w, d, _) => d >= 6 && w >= 36 }.map(_._2).distinct.sorted.reverse
    var best = Int.MaxValue
    for (d <- depths) if (dryRun(cfg.copy(bramMin = d), lc)._2.brams <= maxBram) best = d
    best
  }
}

/** Décodeur seul : un mot de LLR par cycle en entrée, un mot de code par cycle en sortie, `latency` cycles plus tard. */
class SCDecoder(cfg: Cfg, lc: Option[ListCfg] = None) extends Module {
  val io = IO(new Bundle {
    val llr = Input(UInt((cfg.n * cfg.qc).W))
    val x   = Output(UInt(cfg.n.W))
    val ready = Output(Bool()) // llr sera pris au cycle suivant (toujours vrai si ii = 1)
  })
  private val b   = Builder.make(cfg, lc, false, clock)
  private val out = b.build(io.llr)
  io.x := out.bits
  io.ready := (if (cfg.ii > 1) b.ring(cfg.ii - 1) else true.B)
  val latency: Int = out.t
}

/** Décodeur entre registres, avec un bit de validité : pour la simulation et la synthèse hors contexte. */
class SCDecoderReg(cfg: Cfg, lc: Option[ListCfg] = None) extends Module {
  val io = IO(new Bundle {
    val in_valid  = Input(Bool())
    val in_ready  = Output(Bool()) // semi-déroulé : ne présenter une trame que lorsque in_ready vaut 1
    val llr       = Input(UInt((cfg.n * cfg.qc).W))
    val out_valid = Output(Bool())
    val x         = Output(UInt(cfg.n.W))
  })
  val dec = Module(new SCDecoder(cfg, lc))
  dec.io.llr := RegNext(io.llr)
  io.in_ready := dec.io.ready // l'entrée passe par un registre : la trame présentée quand in_ready vaut 1 est prise
  io.x       := RegNext(dec.io.x)
  val latency: Int = dec.latency + 2
  io.out_valid := ShiftRegister(io.in_valid, latency, false.B, true.B)
}
