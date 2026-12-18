// Modèle logiciel, exact au bit près, du décodeur SC à liste replié (SCLFolded.scala).
//
// Mêmes conventions que Decoder_polar_SCL_hw.hpp : LLR en signe + module avec zéro signé, f = (xor des signes, min),
// g saturé à max_mag, métrique de chemin (PM) entière saturée à pm_max, chemin 0 à 0 et les autres à pm_max au départ.
// Arbre : un noeud entièrement gelé est une feuille de taux 0 quelle que soit sa taille ; un noeud de taille <= F
// de type taux 1, SPC (n >= 4, premier bit seul gelé) ou répétition (n >= 2, dernier bit seul libre) est une
// feuille rapide ; tout autre noeud est développé (f, fils gauche, g, fils droit, recombinaison).
//   taux 0 : PM += somme des modules des LLR négatifs (saturée) ; mot nul ; pas de tri.
//   feuille rapide : au plus 8 candidats par chemin, c = 8 l + v ; les L plus petits (PM, c) sont gardés, puis la
//     plus petite PM est retranchée. i1..i4 : indices des plus petits modules dans l'ordre (module, indice).
//       taux 1, n = 1 : v0 décision dure ; v1 inversion de i1
//       taux 1, n >= 2 : inversions {}, {i1}, {i2}, {i1,i2}
//       SPC, parité des signes juste : {}, {12}, {13}, {14}, {23}, {24}, {34}, {1234} ; fausse : {1}, {2}, {3}, {4},
//         {123}, {124}, {134}, {234}
//       répétition : v0 mot nul (somme des modules négatifs), v1 mot à un (somme des modules positifs)
//     coût d'un candidat = somme des modules inversés, saturée à pm_max ; PM candidate = min(PM + coût, pm_max).
// Sélection finale : premier chemin, dans l'ordre du dernier tri, dont le CRC est juste ; sinon le chemin 0.
#ifndef DECODER_POLAR_SCL_FOLDED_HW_HPP
#define DECODER_POLAR_SCL_FOLDED_HW_HPP

#include <algorithm>
#include <streampu.hpp>
#include <vector>

class Decoder_polar_SCL_folded_hw : public spu::module::Stateful
{
  protected:
    const int K, N, L, max_mag, pm_max, F;
    std::vector<bool> frozen;
    std::vector<int> info_pos;
    std::vector<std::vector<int>> syn;
    std::vector<int> pm;

    struct Node
    {
        std::vector<std::vector<int>> x;
        std::vector<int> anc;
    };
    typedef std::vector<std::vector<int>> Vecs;

  public:
    Decoder_polar_SCL_folded_hw(const int K, const int N, const int L, const std::vector<bool>& frozen_bits,
                                const int n_bits_internal, const int n_bits_pm,
                                const std::vector<std::vector<int>>& crc_rows, const int fmax)
      : K(K), N(N), L(L), max_mag((1 << (n_bits_internal - 1)) - 1), pm_max((1 << n_bits_pm) - 1), F(fmax),
        frozen(frozen_bits), pm(L)
    {
        this->set_name("Decoder_polar_SCL_folded_hw");
        for (int i = 0; i < N; i++)
            if (!frozen[i]) info_pos.push_back(i);
        for (auto& r : crc_rows)
        {
            syn.emplace_back();
            for (int i = 0; i < K; i++)
                if (r[i]) syn.back().push_back(i);
        }
        auto& t  = this->create_task("decode");
        auto s_y = this->create_socket_in<int>(t, "Y_N", N);
        auto s_k = this->create_socket_out<int>(t, "V_K", K);
        auto s_n = this->create_socket_out<int>(t, "V_N", N);
        this->create_codelet(t, [s_y, s_k, s_n](spu::module::Module& m, spu::runtime::Task& t, const size_t) -> int {
            auto& d = static_cast<Decoder_polar_SCL_folded_hw&>(m);
            d.decode(t[s_y].get_dataptr<const int>(), t[s_k].get_dataptr<int>(), t[s_n].get_dataptr<int>());
            return spu::runtime::status_t::SUCCESS;
        });
    }

    Decoder_polar_SCL_folded_hw* clone() const override
    {
        auto m = new Decoder_polar_SCL_folded_hw(*this);
        m->deep_copy(*this);
        return m;
    }

    virtual void decode(const int* y, int* v_k, int* v_n)
    {
        Vecs s(L, std::vector<int>(N)), m(L, std::vector<int>(N));
        for (int l = 0; l < L; l++)
            for (int i = 0; i < N; i++)
            {
                s[l][i] = (y[i] >> 7) & 1;
                m[l][i] = y[i] & 0x7f;
            }
        for (int l = 0; l < L; l++) pm[l] = l == 0 ? 0 : pm_max;
        const Node r = rec(N, 0, s, m);
        int best = 0;
        for (int l = 0; l < L && !syn.empty(); l++)
        {
            bool ok = true;
            for (auto& row : syn)
            {
                int p = 0;
                for (int i : row) p ^= r.x[l][info_pos[i]];
                if (p) { ok = false; break; }
            }
            if (ok) { best = l; break; }
        }
        for (int i = 0; i < N; i++) v_n[i] = r.x[best][i];
        for (int j = 0; j < K; j++) v_k[j] = r.x[best][info_pos[j]];
    }

  protected:
    Node rec(const int n, const int off, const Vecs& s, const Vecs& m)
    {
        Node r;
        r.x.assign(L, std::vector<int>(n, 0));
        r.anc.resize(L);
        for (int l = 0; l < L; l++) r.anc[l] = l;
        int nf = 0;
        for (int i = 0; i < n; i++) nf += frozen[off + i];
        if (nf == n)
        {
            for (int l = 0; l < L; l++)
            {
                int pen = 0;
                for (int i = 0; i < n; i++)
                    if (s[l][i]) pen += m[l][i];
                pm[l] = std::min(pm[l] + std::min(pen, pm_max), pm_max);
            }
            return r;
        }
        const bool r1 = nf == 0, spc = n >= 4 && nf == 1 && frozen[off], rep = n >= 2 && nf == n - 1 && !frozen[off + n - 1];
        if (n <= F && (r1 || spc || rep))
        {
            static const int t_r1a[] = { 0, 1 }, t_r1[] = { 0, 1, 2, 3 };
            static const int t_spc0[] = { 0, 3, 5, 9, 6, 10, 12, 15 }, t_spc1[] = { 1, 2, 4, 8, 7, 11, 13, 14 };
            std::vector<std::pair<int, int>> cand; // (PM, c)
            std::vector<std::vector<int>> idx(L);
            std::vector<const int*> tab(L, nullptr);
            for (int l = 0; l < L; l++)
            {
                if (rep)
                {
                    int c0 = 0, c1 = 0;
                    for (int i = 0; i < n; i++) (s[l][i] ? c0 : c1) += m[l][i];
                    cand.emplace_back(std::min(pm[l] + std::min(c0, pm_max), pm_max), 8 * l);
                    cand.emplace_back(std::min(pm[l] + std::min(c1, pm_max), pm_max), 8 * l + 1);
                    continue;
                }
                std::vector<int> o(n);
                for (int i = 0; i < n; i++) o[i] = i;
                std::stable_sort(o.begin(), o.end(), [&](int a, int b) { return m[l][a] < m[l][b]; });
                o.resize(std::min(n, 4));
                idx[l] = o;
                int par = 0;
                for (int i = 0; i < n; i++) par ^= s[l][i];
                int nv;
                if (r1) { tab[l] = n == 1 ? t_r1a : t_r1; nv = n == 1 ? 2 : 4; }
                else { tab[l] = par ? t_spc1 : t_spc0; nv = 8; }
                for (int v = 0; v < nv; v++)
                {
                    int cost = 0;
                    for (int k = 0; k < 4; k++)
                        if ((tab[l][v] >> k) & 1) cost += m[l][o[k]];
                    cand.emplace_back(std::min(pm[l] + std::min(cost, pm_max), pm_max), 8 * l + v);
                }
            }
            std::sort(cand.begin(), cand.end());
            for (int j = 0; j < L; j++)
            {
                const int c = cand[j].second, a = c / 8, v = c % 8;
                pm[j]    = cand[j].first - cand[0].first;
                r.anc[j] = a;
                if (rep) std::fill(r.x[j].begin(), r.x[j].end(), v);
                else
                {
                    r.x[j] = s[a];
                    for (int k = 0; k < 4; k++)
                        if ((tab[a][v] >> k) & 1) r.x[j][idx[a][k]] ^= 1;
                }
            }
            return r;
        }
        const int h = n / 2;
        Vecs cs(L, std::vector<int>(h)), cm(L, std::vector<int>(h));
        for (int l = 0; l < L; l++)
            for (int i = 0; i < h; i++)
            {
                cs[l][i] = s[l][i] ^ s[l][i + h];
                cm[l][i] = std::min(m[l][i], m[l][i + h]);
            }
        const Node a = rec(h, off, cs, cm);
        for (int l = 0; l < L; l++)
        {
            const int p = a.anc[l];
            for (int i = 0; i < h; i++)
            {
                const int sa = s[p][i] ^ a.x[l][i], sb = s[p][i + h];
                const int ma = m[p][i], mb = m[p][i + h];
                if (sa == sb) { cs[l][i] = sb; cm[l][i] = std::min(ma + mb, max_mag); }
                else if (mb >= ma) { cs[l][i] = sb; cm[l][i] = mb - ma; }
                else { cs[l][i] = sa; cm[l][i] = ma - mb; }
            }
        }
        const Node b = rec(h, off + h, cs, cm);
        for (int l = 0; l < L; l++)
        {
            const int p = b.anc[l];
            for (int i = 0; i < h; i++)
            {
                r.x[l][i]     = a.x[p][i] ^ b.x[l][i];
                r.x[l][i + h] = b.x[l][i];
            }
            r.anc[l] = a.anc[p];
        }
        return r;
    }
};

#endif
