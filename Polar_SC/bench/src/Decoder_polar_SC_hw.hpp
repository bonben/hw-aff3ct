// Modèle logiciel, exact au bit près, du décodeur SC déroulé du FPGA.
//
// Arithmétique en signe + module avec zéro signé :
//   f(a, b)    : signe = sa xor sb, module = min(|a|, |b|)
//   g(a, b, u) : b + (1 - 2u) a, saturé à max_mag ; si le résultat est nul, il garde le signe de b
// Élagage de l'arbre :
//   taux 0 : bits à 0 ; taux 1 : décision dure ; SPC (taille >= 4, seul le premier bit gelé) :
//   décision dure, puis inversion du bit le moins fiable si la parité est fausse (premier minimum).
//   Fils gauche de taux 0 : g avec u = 0, ce qui couvre les noeuds à répétition.
// La sortie est le mot de code estimé (code systématique : les bits d'information s'y lisent).
#ifndef DECODER_POLAR_SC_HW_HPP
#define DECODER_POLAR_SC_HW_HPP

#include <streampu.hpp>
#include <vector>

class Decoder_polar_SC_hw : public spu::module::Stateful
{
  protected:
    const int K, N, max_mag;
    std::vector<bool> frozen;
    std::vector<int> info_pos;
    std::vector<std::vector<int>> sgn, mag; // un tampon par profondeur
    std::vector<int> x;

  public:
    Decoder_polar_SC_hw(const int K, const int N, const std::vector<bool>& frozen_bits, const int n_bits_internal)
      : K(K), N(N), max_mag((1 << (n_bits_internal - 1)) - 1), frozen(frozen_bits), x(N)
    {
        this->set_name("Decoder_polar_SC_hw");
        for (int i = 0; i < N; i++)
            if (!frozen[i]) info_pos.push_back(i);
        for (int n = N; n >= 1; n >>= 1)
        {
            sgn.emplace_back(n);
            mag.emplace_back(n);
        }
        auto& t  = this->create_task("decode");
        auto s_y = this->create_socket_in<int>(t, "Y_N", N);
        auto s_k = this->create_socket_out<int>(t, "V_K", K);
        auto s_n = this->create_socket_out<int>(t, "V_N", N);
        this->create_codelet(t, [s_y, s_k, s_n](spu::module::Module& m, spu::runtime::Task& t, const size_t) -> int {
            auto& d = static_cast<Decoder_polar_SC_hw&>(m);
            d.decode(t[s_y].get_dataptr<const int>(), t[s_k].get_dataptr<int>(), t[s_n].get_dataptr<int>());
            return spu::runtime::status_t::SUCCESS;
        });
    }

    Decoder_polar_SC_hw* clone() const override
    {
        auto m = new Decoder_polar_SC_hw(*this);
        m->deep_copy(*this);
        return m;
    }

    virtual void decode(const int* y, int* v_k, int* v_n)
    {
        for (int i = 0; i < N; i++)
        {
            sgn[0][i] = (y[i] >> 7) & 1;
            mag[0][i] = y[i] & 0x7f;
        }
        rec(0, N, 0, x.data());
        for (int i = 0; i < N; i++) v_n[i] = x[i];
        for (int j = 0; j < K; j++) v_k[j] = x[info_pos[j]];
    }

  protected:
    bool all_frozen(const int off, const int n) const
    {
        for (int i = 0; i < n; i++)
            if (!frozen[off + i]) return false;
        return true;
    }
    bool none_frozen(const int off, const int n) const
    {
        for (int i = 0; i < n; i++)
            if (frozen[off + i]) return false;
        return true;
    }

    // d : profondeur (tampons sgn[d], mag[d] de taille n) ; off : premier indice du noeud ; out : n bits
    void rec(const int d, const int n, const int off, int* out)
    {
        const int* s = sgn[d].data();
        const int* m = mag[d].data();
        if (all_frozen(off, n))
        {
            for (int i = 0; i < n; i++) out[i] = 0;
            return;
        }
        if (none_frozen(off, n))
        {
            for (int i = 0; i < n; i++) out[i] = s[i];
            return;
        }
        if (n >= 4 && frozen[off] && none_frozen(off + 1, n - 1))
        {
            int parity = 0, i_min = 0;
            for (int i = 0; i < n; i++)
            {
                out[i] = s[i];
                parity ^= s[i];
                if (m[i] < m[i_min]) i_min = i;
            }
            out[i_min] ^= parity;
            return;
        }
        const int h = n / 2;
        int* cs = sgn[d + 1].data();
        int* cm = mag[d + 1].data();
        const bool left_r0 = all_frozen(off, h);
        if (!left_r0)
        {
            for (int i = 0; i < h; i++)
            {
                cs[i] = s[i] ^ s[i + h];
                cm[i] = m[i] < m[i + h] ? m[i] : m[i + h];
            }
            rec(d + 1, h, off, out);
        }
        else
            for (int i = 0; i < h; i++) out[i] = 0;
        if (all_frozen(off + h, h))
        {
            for (int i = 0; i < h; i++) out[i + h] = 0;
            return;
        }
        for (int i = 0; i < h; i++)
        {
            const int sa = s[i] ^ out[i], sb = s[i + h];
            const int ma = m[i], mb = m[i + h];
            if (sa == sb)
            {
                cs[i] = sb;
                cm[i] = ma + mb > max_mag ? max_mag : ma + mb;
            }
            else if (mb >= ma)
            {
                cs[i] = sb;
                cm[i] = mb - ma;
            }
            else
            {
                cs[i] = sa;
                cm[i] = ma - mb;
            }
        }
        rec(d + 1, h, off + h, out + h);
        for (int i = 0; i < h; i++) out[i] ^= out[i + h];
    }
};

#endif
