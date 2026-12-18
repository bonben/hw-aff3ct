// Modèle logiciel, exact au bit près, du décodeur SC à liste (SCL) déroulé du FPGA.
//
// LLR en signe + module avec zéro signé, mêmes f et g que le décodeur SC (voir Decoder_polar_SC_hw.hpp).
// Métrique de chemin (PM) entière, saturée à pm_max ; le chemin 0 part de 0, les autres de pm_max.
//   noeud de taux 0 : PM += somme des modules des LLR négatifs du noeud (saturée) ; mot nul
//   bit d'information : 2L candidats (chemin l, bit) ; c = 2l garde la décision dure (PM inchangée),
//     c = 2l + 1 l'inverse (PM + |LLR|). Les L plus petits sont gardés, triés par (PM, c) croissants,
//     puis la plus petite PM est retranchée de toutes (normalisation).
//   noeuds rapides (fast = k >= 1) : par chemin, C = 2^k mots candidats du noeud, c = C l + v, puis le même tri.
//     Les positions sont rangées par (module, indice) croissants : i1, i2, ... ; le coût d'un mot est la somme des
//     modules des positions où il s'écarte de la décision dure (saturée).
//       taux 1 : le bit b de v inverse i(b+1) ; k est borné par log2 n (au moins 1)
//       SPC (premier bit gelé seul, n >= 4) : le bit b de v inverse i(b+2), et i1 est inversé si la parité du mot
//         est fausse ; k est borné par 3
//       répétition (dernier bit seul libre, n >= 2) : v = 0 mot nul, v = 1 mot à un
//     Avec k = 1 et L = 2, chaque noeud garde exactement ses deux meilleurs mots par chemin.
//   tout autre noeud est développé : f, fils gauche, g sur les LLR du chemin ancêtre, fils droit, recombinaison.
// Sélection finale : premier chemin, dans l'ordre du dernier tri, dont le CRC est juste ; sinon le chemin 0.
// La sortie est le mot de code estimé (code systématique).
#ifndef DECODER_POLAR_SCL_HW_HPP
#define DECODER_POLAR_SCL_HW_HPP

#include <algorithm>
#include <stdexcept>
#include <streampu.hpp>
#include <vector>

class Decoder_polar_SCL_hw : public spu::module::Stateful
{
  protected:
    const int K, N, L, max_mag, pm_max;
    const int fast; // 0 : bit à bit ; k >= 1 : noeuds rapides, 2^k candidats par chemin au plus
    std::vector<bool> frozen;
    std::vector<int> info_pos;
    std::vector<std::vector<int>> syn; // une ligne par bit de CRC : positions (parmi les K bits) à sommer
    std::vector<int> pm;

    struct Node // résultat d'un noeud : mots de n bits par chemin, et chemin ancêtre de chaque chemin
    {
        std::vector<std::vector<int>> x;
        std::vector<int> anc;
    };
    typedef std::vector<std::vector<int>> Vecs;

  public:
    // crc_rows : c lignes de K valeurs 0/1 (peut être vide : pas de CRC)
    Decoder_polar_SCL_hw(const int K, const int N, const int L, const std::vector<bool>& frozen_bits,
                         const int n_bits_internal, const int n_bits_pm, const std::vector<std::vector<int>>& crc_rows,
                         const int fast = 0)
      : K(K), N(N), L(L), max_mag((1 << (n_bits_internal - 1)) - 1), pm_max((1 << n_bits_pm) - 1), fast(fast), frozen(frozen_bits), pm(L)
    {

        this->set_name("Decoder_polar_SCL_hw");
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
            auto& d = static_cast<Decoder_polar_SCL_hw&>(m);
            d.decode(t[s_y].get_dataptr<const int>(), t[s_k].get_dataptr<int>(), t[s_n].get_dataptr<int>());
            return spu::runtime::status_t::SUCCESS;
        });
    }

    Decoder_polar_SCL_hw* clone() const override
    {
        auto m = new Decoder_polar_SCL_hw(*this);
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
    static int ilog2(int n) { int r = 0; while (n > 1) { n >>= 1; r++; } return r; }

    bool all_frozen(const int off, const int n) const
    {
        for (int i = 0; i < n; i++)
            if (!frozen[off + i]) return false;
        return true;
    }

    Node rec(const int n, const int off, const Vecs& s, const Vecs& m)
    {
        Node r;
        r.x.assign(L, std::vector<int>(n, 0));
        r.anc.resize(L);
        for (int l = 0; l < L; l++) r.anc[l] = l;
        if (all_frozen(off, n))
        {
            for (int l = 0; l < L; l++)
            {
                int pen = 0;
                for (int i = 0; i < n; i++)
                    if (s[l][i]) pen += m[l][i];
                pm[l] = std::min(pm[l] + pen, pm_max);
            }
            return r;
        }
        if (fast)
        {
            int nf = 0;
            for (int i = 0; i < n; i++) nf += frozen[off + i];
            const bool r1 = nf == 0, spc = n >= 4 && nf == 1 && frozen[off], rep = n >= 2 && nf == n - 1 && !frozen[off + n - 1];
            if (r1 || spc || rep)
            {
                // k bits de variante : taux 1, inversions parmi les k moins fiables ; SPC, parmi les k suivants, le moins
                // fiable rétablissant la parité ; répétition, un bit (mot nul ou à un)
                const int k = rep ? 1 : std::min(fast, r1 ? ilog2(n) + (n == 1) : 3), C = 1 << k;
                Vecs xv(C * L, std::vector<int>(n));
                std::vector<std::pair<int, int>> cand; // (PM, c), c = C * chemin + variante
                std::vector<int> ord(n);
                for (int l = 0; l < L; l++)
                {
                    int par = 0;
                    for (int i = 0; i < n; i++) { ord[i] = i; par ^= s[l][i]; }
                    if (!rep) std::stable_sort(ord.begin(), ord.end(), [&](int a, int b) { return m[l][a] < m[l][b]; });
                    for (int v = 0; v < C; v++)
                    {
                        auto& x = xv[C * l + v];
                        int c = 0;
                        if (rep)
                        {
                            for (int i = 0; i < n; i++)
                                if (s[l][i] != v) c += m[l][i];
                            std::fill(x.begin(), x.end(), v);
                        }
                        else
                        {
                            x = s[l];
                            int w = 0;
                            for (int b = 0; b < k; b++)
                                if ((v >> b) & 1) { const int i = ord[b + spc]; x[i] ^= 1; c += m[l][i]; w ^= 1; }
                            if (spc && (par ^ w)) { x[ord[0]] ^= 1; c += m[l][ord[0]]; }
                        }
                        cand.emplace_back(std::min(pm[l] + std::min(c, pm_max), pm_max), C * l + v);
                    }
                }
                std::sort(cand.begin(), cand.end());
                for (int j = 0; j < L; j++)
                {
                    const int c = cand[j].second;
                    pm[j]    = cand[j].first - cand[0].first;
                    r.anc[j] = c / C;
                    r.x[j]   = xv[c];
                }
                return r;
            }
        }
        if (n == 1)
        {
            std::vector<std::pair<int, int>> cand; // (PM, c)
            for (int l = 0; l < L; l++)
            {
                cand.emplace_back(pm[l], 2 * l);
                cand.emplace_back(std::min(pm[l] + m[l][0], pm_max), 2 * l + 1);
            }
            std::sort(cand.begin(), cand.end());
            for (int j = 0; j < L; j++)
            {
                const int c = cand[j].second;
                pm[j]     = cand[j].first - cand[0].first; // normalisation : le meilleur chemin repart de 0
                r.anc[j]  = c / 2;
                r.x[j][0] = s[c / 2][0] ^ (c & 1);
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
