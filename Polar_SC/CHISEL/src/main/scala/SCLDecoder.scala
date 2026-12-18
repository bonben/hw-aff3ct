package PolarSC

import chisel3._
import chisel3.util._
import scala.io.Source

/** Paramètres du décodeur à liste.
  *
  * @param l   taille de la liste (puissance de 2, au moins 2)
  * @param qp  bits de la métrique de chemin (saturée, normalisée à chaque tri)
  * @param crc matrice de contrôle du CRC : une ligne par bit de CRC, K colonnes (vide : pas de CRC)
  * @param fast 0 : bit à bit ; k >= 1 : noeuds rapides (taux 1, SPC, répétition), 2^k candidats par chemin au plus
  */
case class ListCfg(l: Int, qp: Int, crc: Seq[Seq[Boolean]], fast: Int = 0) {
  require(isPow2(l) && l >= 2 && qp >= 2 && fast >= 0 && fast <= 3)
}

object ListCfg {
  def read(l: Int, qp: Int, path: String, fast: Int = 0): ListCfg = {
    val src = Source.fromFile(path)
    try ListCfg(l, qp, src.getLines().map(_.trim).filter(_.nonEmpty).map(_.map(_ == '1')).toSeq, fast)
    finally src.close()
  }
}

/** Décodeur SC à liste déroulé (voir bench/src/Decoder_polar_SCL_hw.hpp pour la spécification exacte).
  *
  * Les LLR d'un noeud sont gardés par chemin ; à la sortie du fils gauche, chaque chemin reprend ceux de son
  * ancêtre (multiplexeur piloté par la table des ancêtres, composée au fil des tris). Tant qu'aucun bit
  * d'information n'a été rencontré, les LLR sont communs à tous les chemins et ne sont calculés qu'une fois.
  */
class ListBuilder(cfg: Cfg, lc: ListCfg, dry: Boolean, clock: Clock) extends Builder(cfg, dry, clock) {
  private val L     = lc.l
  private val lb    = log2Ceil(L)
  private val qp    = lc.qp
  private val pmMax = (1 << qp) - 1
  private val nc    = 2 * L
  private val cb    = log2Ceil(nc)

  private def satAdd(a: UInt, b: UInt): UInt = {
    val s = a +& b
    Mux(s > pmMax.U, pmMax.U, s)(qp - 1, 0)
  }
  private def cmpCostW(w: Int): Int = if (2 * w <= 6) 1 else if (2 * w <= 12) 2 else 3
  private def muxCost: Int          = if (L <= 4) 1 else if (L <= 16) 2 else 3

  /** Pénalité d'un noeud de taux 0 : somme saturée des modules des LLR négatifs. Rend (valeur, largeur). */
  private def penalty(l: Llr, neg: Boolean = true): (Raw, Int) = {
    var vals = op(Seq(l.raw), 0, l.n * l.mb) { case Seq(b) =>
      VecInit((0 until l.n).map(i => Mux(b(i * l.q + l.mb) === neg.B, field(b, i, l.q)(l.mb - 1, 0), 0.U(l.mb.W)))).asUInt
    }
    var w     = l.mb
    var cnt   = l.n
    var bound = l.bound
    while (cnt > 1) {
      val (pw, pc, pb) = (w, cnt, bound)
      val nb           = math.min(2 * pb, pmMax)
      val nw           = log2Ceil(nb + 1)
      vals = op(Seq(vals), 1, (pc / 2) * nw) { case Seq(b) =>
        VecInit((0 until pc / 2).map { i =>
          val s = field(b, 2 * i, pw) +& field(b, 2 * i + 1, pw)
          (if (2 * pb > pmMax) Mux(s > pmMax.U, pmMax.U, s) else s)(nw - 1, 0)
        }).asUInt
      }
      w = nw; cnt = pc / 2; bound = nb
    }
    if (w > qp) { // une seule valeur plus large que la métrique : la saturer
      val pw = w
      vals = op(Seq(vals), 0, qp) { case Seq(b) => Mux(b > pmMax.U, pmMax.U, b)(qp - 1, 0) }
      w = qp
    }
    (vals, w)
  }

  /** Tri de `nk` candidats `v` (métriques sur qp bits, candidat c = chemin * 2^vb + variante). Rend (indices des L
    * retenus, métriques normalisées, ancêtres). `ordered` (vb = 1) : la variante 0 ne coûte jamais plus que la 1. */
  private def sortCands(v: Raw, nk: Int, vb: Int, ordered: Boolean): (Raw, Raw, Raw) = {
    val kb = log2Ceil(nk)
    def pidx(d: Int, c: Int): Int = d * nk - d * (d + 1) / 2 + (c - d - 1) // d < c
    val cmp = op(Seq(v), cmpCostW(qp), nk * (nk - 1) / 2) { case Seq(b) =>
      VecInit(for (d <- 0 until nk; c <- d + 1 until nk) yield if (ordered && (d >> vb) == (c >> vb)) true.B else field(b, d, qp) <= field(b, c, qp)).asUInt
    }
    // indice du candidat de rang j, pour j < L (ordre total : valeur, puis indice)
    val sel = op(Seq(cmp), if (nk <= 4) 1 else if (nk <= 8) 3 else 2 + (kb + 1) / 2, L * kb) { case Seq(b) =>
      val rank = (0 until nk).map { c =>
        PopCount((0 until nk).filter(_ != c).map(d => if (d < c) b(pidx(d, c)) else !b(pidx(c, d))))
      }
      VecInit((0 until L).map(j => Mux1H((0 until nk).map(c => (rank(c) === j.U) -> c.U(kb.W))))).asUInt
    }
    val picked = op(Seq(v, sel), if (nk <= 4) 1 else if (nk <= 16) 2 else 3, L * qp) { case Seq(b, s) =>
      VecInit((0 until L).map(j => VecInit((0 until nk).map(c => field(b, c, qp)))(field(s, j, kb)))).asUInt
    }
    val pmN = op(Seq(picked), 1, L * qp) { case Seq(b) => // normalisation : le meilleur chemin repart de 0
      VecInit((0 until L).map(j => if (j == 0) 0.U(qp.W) else field(b, j, qp) - field(b, 0, qp))).asUInt
    }
    val anc = op(Seq(sel), 0, L * lb) { case Seq(s) => VecInit((0 until L).map(j => field(s, j, kb)(kb - 1, vb))).asUInt }
    (sel, pmN, anc)
  }

  /** Les `k` plus petits modules d'un noeud, ordre (module, indice). Rend (valeur, largeur d'indice, nombre c) ;
    * champs, du poids faible au fort : m_0 .. m_(c-1), puis i_0 .. i_(c-1). Tournoi binaire : à chaque tour, deux
    * listes triées sont fusionnées par le rang de chaque élément (comparaisons croisées), puis tronquées à k. */
  private def smallest(l: Llr, k: Int): (Raw, Int, Int) = {
    val mb = l.mb
    var cand = op(Seq(l.raw), 0, l.n * mb) { case Seq(b) => VecInit((0 until l.n).map(i => field(b, i, l.q)(mb - 1, 0))).asUInt }
    var cnt = l.n // nombre de listes
    var c   = 1   // éléments par liste
    var iw  = 0
    while (cnt > 1) {
      val (pc, piw, pcnt) = (c, iw, cnt)
      val ew   = pc * (mb + piw)
      val half = cnt / 2
      val nc2  = math.min(k, 2 * pc)
      def m(e: UInt, r: Int): UInt  = e((r + 1) * mb - 1, r * mb)
      def ix(e: UInt, r: Int): UInt = if (piw == 0) 0.U(0.W) else e(pc * mb + (r + 1) * piw - 1, pc * mb + r * piw)
      val cmp = op(Seq(cand), cmpCost(mb), cnt * ew + half * pc * pc) { case Seq(b) =>
        Cat(VecInit((0 until half).flatMap { j =>
          val (a, d) = (field(b, 2 * j, ew), field(b, 2 * j + 1, ew))
          for (x <- 0 until pc; y <- 0 until pc) yield m(a, x) <= m(d, y)
        }).asUInt, b)
      }
      cand = op(Seq(cmp), if (pc == 1) 1 else 2, half * nc2 * (mb + piw + 1)) { case Seq(b) =>
        VecInit((0 until half).map { j =>
          val (a, d) = (field(b, 2 * j, ew), field(b, 2 * j + 1, ew))
          def le(x: Int, y: Int): Bool = b(pcnt * ew + j * pc * pc + x * pc + y)
          // rang de a_x : x + nombre de d_y strictement plus petits ; rang de d_y : y + nombre de a_x inférieurs ou égaux
          val ra = (0 until pc).map(x => x.U +& PopCount((0 until pc).map(y => !le(x, y))))
          val rd = (0 until pc).map(y => y.U +& PopCount((0 until pc).map(x => le(x, y))))
          val out = (0 until nc2).map { r =>
            val hits = (0 until pc).map(x => (ra(x) === r.U) -> Cat(false.B, ix(a, x), m(a, x))) ++
              (0 until pc).map(y => (rd(y) === r.U) -> Cat(true.B, ix(d, y), m(d, y)))
            Mux1H(hits)
          }
          Cat(VecInit(out.map(_(mb + piw, mb))).asUInt, VecInit(out.map(_(mb - 1, 0))).asUInt)
        }).asUInt
      }
      cnt = half; c = nc2; iw += 1
    }
    (cand, iw, c)
  }

  private def isRate1(fz: Seq[Boolean]): Boolean = !fz.exists(identity)
  private def isSpc(fz: Seq[Boolean]): Boolean   = fz.length >= 4 && fz.head && !fz.tail.exists(identity)
  private def isRep(fz: Seq[Boolean]): Boolean   = fz.length >= 2 && !fz.last && fz.init.forall(identity)

  /** Noeud rapide : par chemin, 2^k mots candidats du noeud, puis tri (spécification : Decoder_polar_SCL_hw.hpp).
    * Taux 1 : le bit b de la variante inverse le (b+1)-ième moins fiable. SPC : il inverse le (b+2)-ième, et le
    * moins fiable rétablit la parité. Répétition : mot nul, mot à un. */
  private def fastNode(ls: Seq[Llr], fz: Seq[Boolean], pm: Raw): (Raw, Raw, Raw) = {
    val n   = fz.length
    val mb  = ls.head.mb
    val r1  = isRate1(fz)
    val rep = !r1 && isRep(fz)
    val spc = isSpc(fz)
    val k   = if (rep) 1 else math.min(lc.fast, if (r1) math.max(log2Ceil(n), 1) else 3)
    val cv  = 1 << k
    val nk  = cv * L
    val kb  = log2Ceil(nk)
    val o   = if (spc) 1 else 0
    def src(l: Int): Int = if (ls.size == 1) 0 else l
    def padq(u: UInt): UInt = u.pad(qp)(qp - 1, 0)
    require(mb <= qp)
    var iwN = 0
    // par chemin source : coûts des 2^k variantes, et contexte {parité, indices, signes} (sauf répétition)
    val per: Seq[(Raw, Option[Raw])] = ls.map { l =>
      if (rep) {
        val (p0, _) = penalty(l, true)
        val (p1, _) = penalty(l, false)
        (op(Seq(p0, p1), 0, 2 * qp) { case Seq(a, b) => Cat(padq(b), padq(a)) }, None)
      } else {
        val sg           = signs(l)
        val (mn, iw, cn) = smallest(l, k + o)
        require(cn == k + o)
        iwN = iw
        val par  = if (spc) op(Seq(sg), xorCost(n), 1) { case Seq(s) => s.xorR } else op(Seq(sg), 0, 1) { case Seq(s) => 0.U(1.W) }
        val cost = op(Seq(mn, par), if (k == 1 && !spc) 0 else if (k == 1) 2 else 3, cv * qp) { case Seq(c, p) =>
          VecInit((0 until cv).map { v =>
            val terms = (0 until k).filter(b => ((v >> b) & 1) == 1).map(b => c((b + o + 1) * mb - 1, (b + o) * mb).pad(qp + 3))
            val fix   = if (spc) Seq(Mux(p(0) ^ (Integer.bitCount(v) % 2 == 1).B, c(mb - 1, 0), 0.U(mb.W)).pad(qp + 3)) else Seq()
            val sum   = (terms ++ fix).foldLeft(0.U((qp + 3).W))(_ + _)
            Mux(sum > pmMax.U, pmMax.U(qp.W), sum(qp - 1, 0))
          }).asUInt
        }
        val ctx = op(Seq(sg, mn, par), 0, n + cn * iw + 1) { case Seq(s, c, p) =>
          if (iw == 0) Cat(p, s) else Cat(p, c(cn * mb + cn * iw - 1, cn * mb), s)
        }
        (cost, Some(ctx))
      }
    }
    val v = op(pm +: per.map(_._1), 1, nk * qp) { bs =>
      VecInit((0 until L).flatMap { l =>
        val pl = field(bs.head, l, qp)
        (0 until cv).map(x => satAdd(pl, field(bs(1 + src(l)), x, qp)))
      }).asUInt
    }
    val (sel, pmN, anc) = sortCands(v, nk, k, k == 1 && !rep)
    val bits =
      if (rep) op(Seq(sel), 0, L * n) { case Seq(s) => VecInit((0 until L).map(j => Fill(n, field(s, j, kb)(0)))).asUInt }
      else {
        val iw  = iwN
        val cn  = k + o
        val cw  = n + cn * iw + 1
        val pkd = op(per.map(_._2.get) :+ sel, if (per.size == 1) 0 else muxCost, L * (cw + k)) { bs =>
          VecInit((0 until L).map { j =>
            val c = field(bs.last, j, kb)
            Cat(c(k - 1, 0), if (per.size == 1) bs.head else VecInit(bs.init)(c(kb - 1, k)))
          }).asUInt
        }
        op(Seq(pkd), if (iw <= 3) 1 else 2, L * n) { case Seq(b) =>
          VecInit((0 until L).map { j =>
            val w  = field(b, j, cw + k)
            val vv = w(cw + k - 1, cw)
            def hit(r: Int): UInt = if (iw == 0) 1.U(1.W) else UIntToOH(w(n + (r + 1) * iw - 1, n + r * iw), n)
            val flips = (0 until k).map(x => Fill(n, vv(x)) & hit(x + o)) ++
              (if (spc) Seq(Fill(n, w(cw - 1) ^ vv.xorR) & hit(0)) else Seq())
            w(n - 1, 0) ^ flips.reduce(_ | _)
          }).asUInt
        }
      }
    (bits, pmN, anc)
  }

  /** Bit d'information : tri des 2L candidats. Rend (bits par chemin, métriques, ancêtres). */
  private def leaf(ls: Seq[Llr], pm: Raw): (Raw, Raw, Raw) = {
    val mb                = ls.head.mb
    def src(l: Int): Int  = if (ls.size == 1) 0 else l
    val v = op(pm +: ls.map(_.raw), 1, nc * qp) { bs =>
      VecInit((0 until L).flatMap { l =>
        val pl = field(bs.head, l, qp)
        Seq(pl, satAdd(pl, bs(1 + src(l))(mb - 1, 0)))
      }).asUInt
    }
    val (sel, pmN, anc) = sortCands(v, nc, 1, true)
    val sg = op(ls.map(_.raw), 0, L) { bs => VecInit((0 until L).map(l => bs(src(l))(mb))).asUInt }
    val bits = op(Seq(sg, sel), 1, L) { case Seq(g, s) =>
      VecInit((0 until L).map { j =>
        val c = field(s, j, cb)
        g(c(cb - 1, 1)) ^ c(0)
      }).asUInt
    }
    (bits, pmN, anc)
  }

  private def pickAnc[T](vals: Seq[UInt], anc: UInt, l: Int): UInt = VecInit(vals)(field(anc, l, lb))

  /** Rend (mots par chemin : L * n bits, ou None si nuls ; métriques ; ancêtres, ou None si identité). */
  private def decL(ls: Seq[Llr], fz: Seq[Boolean], pm: Raw): (Option[Raw], Raw, Option[Raw]) = {
    val n        = fz.length
    val terminal = lc.fast > 0 && (isRate1(fz) || isSpc(fz) || isRep(fz))
    if (cfg.hier > 0 && !fz.forall(identity) && (n == cfg.hier || (terminal && n > cfg.hier))) {
      var shape = (false, false)
      val o = boxed(ls.map(_.raw) :+ pm) { is =>
        val (x, p, a) = decL0(is.init.zip(ls).map { case (r, l) => new Llr(r, l.n, l.mb, l.bound) }, fz, is.last)
        shape = (x.isDefined, a.isDefined)
        x.toSeq ++ Seq(p) ++ a.toSeq
      }
      val nx = if (shape._1) 1 else 0
      (o.headOption.filter(_ => shape._1), o(nx), if (shape._2) Some(o(nx + 1)) else None)
    } else decL0(ls, fz, pm)
  }

  private def decL0(ls: Seq[Llr], fz: Seq[Boolean], pm: Raw): (Option[Raw], Raw, Option[Raw]) = {
    val n = fz.length
    if (fz.forall(identity)) {
      val pens = ls.map(penalty(_))
      val pm2 = op(pm +: pens.map(_._1), 1, L * qp) { bs =>
        VecInit((0 until L).map(l => satAdd(field(bs.head, l, qp), bs(1 + (if (pens.size == 1) 0 else l))))).asUInt
      }
      return (None, pm2, None)
    }
    if (lc.fast > 0 && (isRate1(fz) || isSpc(fz) || isRep(fz))) {
      stats.fastSizes(n) = stats.fastSizes.getOrElse(n, 0) + 1
      val (x, p, a) = fastNode(ls, fz, pm)
      return (Some(x), p, Some(a))
    }
    if (n == 1) {
      val (x, p, a) = leaf(ls, pm)
      return (Some(x), p, Some(a))
    }
    val h        = n / 2
    val (fl, fr) = fz.splitAt(h)
    val (xl, pm1, ancL) = decL(ls.map(fOp), fl, pm)
    val gs: Seq[Llr] =
      if (ls.size == 1 && xl.isEmpty) Seq(gDirect(ls.head, None))
      else
        (0 until L).map { l =>
          val src =
            if (ls.size == 1) ls.head
            else
              ancL match {
                case None => ls(l)
                case Some(a) =>
                  val r = op(ls.map(_.raw) :+ a, muxCost, ls.head.raw.w)(bs => pickAnc(bs.init, bs.last, l))
                  new Llr(r, ls.head.n, ls.head.mb, ls.head.bound)
              }
          gDirect(src, xl.map(x => op(Seq(x), 0, h) { case Seq(b) => field(b, l, h) }))
        }
    val (xr, pm2, ancR) = decL(gs, fr, pm1)
    val xlp = (xl, ancR) match {
      case (Some(x), Some(a)) =>
        Some(op(Seq(x, a), muxCost, L * h) { case Seq(b, m) =>
          VecInit((0 until L).map(l => pickAnc((0 until L).map(k => field(b, k, h)), m, l))).asUInt
        })
      case _ => xl
    }
    val x = (xlp, xr) match {
      case (Some(a), Some(b)) =>
        stats.xorBits += L * h
        Some(op(Seq(a, b), 1, L * n) { case Seq(u, v) =>
          VecInit((0 until L).map(l => Cat(field(v, l, h), field(u, l, h) ^ field(v, l, h)))).asUInt
        })
      case (Some(a), None) =>
        Some(op(Seq(a), 0, L * n) { case Seq(u) => VecInit((0 until L).map(l => Cat(0.U(h.W), field(u, l, h)))).asUInt })
      case (None, Some(b)) =>
        Some(op(Seq(b), 0, L * n) { case Seq(v) => VecInit((0 until L).map(l => Cat(field(v, l, h), field(v, l, h)))).asUInt })
      case (None, None) => None
    }
    val anc = (ancL, ancR) match {
      case (Some(a), Some(b)) =>
        Some(op(Seq(a, b), muxCost, L * lb) { case Seq(u, v) =>
          VecInit((0 until L).map(l => pickAnc((0 until L).map(k => field(u, k, lb)), v, l))).asUInt
        })
      case (a, None) => a
      case (None, b) => b
    }
    (x, pm2, anc)
  }

  /** `llr` doit sortir d'un registre. Rend le mot de code du chemin retenu, sorti d'un registre. */
  override def build(llr: UInt): Raw = {
    val n    = cfg.n
    val root = new Llr(new Raw(llr, n * cfg.qc, 0, 0), n, cfg.qc - 1, cfg.mc)
    val pm0  = new Raw(if (dry) null else Cat((0 until L).reverse.map(l => (if (l == 0) 0 else pmMax).U(qp.W))), L * qp, 0, 0)
    val x    = decL(Seq(root), cfg.frozen, pm0)._1.get
    val info = cfg.frozen.zipWithIndex.filter(!_._1).map(_._2)
    val out =
      if (lc.crc.isEmpty) op(Seq(x), 0, n) { case Seq(b) => b(n - 1, 0) }
      else {
        require(lc.crc.forall(_.length == info.length), "la matrice du CRC n'a pas K colonnes")
        val rows = lc.crc.map(r => info.zip(r).filter(_._2).map(_._1))
        // syndromes puis validité de chaque chemin : logique à plusieurs niveaux, faite en un étage
        val ok = op(Seq(x), xorCost(rows.map(_.size).max) + 1, L) { case Seq(b) =>
          VecInit((0 until L).map(l => !VecInit(rows.map(r => r.map(i => b(l * n + i)).reduce(_ ^ _))).asUInt.orR)).asUInt
        }
        // premier chemin au CRC juste, dans l'ordre du dernier tri ; sinon le chemin 0
        op(Seq(x, ok), muxCost, n) { case Seq(b, k) =>
          PriorityMux((1 until L).reverse.map(l => (k(l) && !k(l - 1, 0).orR) -> field(b, l, n)) :+ (true.B -> field(b, 0, n)))
        }
      }
    if (out.lv == 0) out else new Raw(delay(out, 1), out.w, out.t + 1, 0)
  }
}
