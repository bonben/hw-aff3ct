// Quantification signe + module des LLR du canal, telle que la voit le FPGA.
//
// Chaque LLR devient un code sur un octet : bit 7 = signe (1 = négatif, donc bit décidé à 1),
// bits de poids faible = module, entre 0 et max_mag. Le zéro garde le signe de la valeur réelle.
#ifndef QUANTIZER_SM_HPP
#define QUANTIZER_SM_HPP

#include <algorithm>
#include <cmath>
#include <streampu.hpp>

class Quantizer_sm : public spu::module::Stateful
{
    const int   N;
    const int   max_mag;
    const float scale;
    const float offset;

  public:
    // module = min(max_mag, floor(|y| * scale + offset))
    Quantizer_sm(const int N, const int n_bits, const float scale, const float offset = 0.5f)
      : N(N), max_mag((1 << (n_bits - 1)) - 1), scale(scale), offset(offset)
    {
        this->set_name("Quantizer_sm");
        auto& t   = this->create_task("quantize");
        auto s_in = this->create_socket_in<float>(t, "Y_N", N);
        auto s_q  = this->create_socket_out<int>(t, "Q_N", N);   // codes signe + module
        auto s_f  = this->create_socket_out<float>(t, "F_N", N); // mêmes valeurs, en flottant
        this->create_codelet(t, [s_in, s_q, s_f](spu::module::Module& m, spu::runtime::Task& t, const size_t) -> int {
            auto& q = static_cast<Quantizer_sm&>(m);
            q.quantize(t[s_in].get_dataptr<const float>(), t[s_q].get_dataptr<int>(), t[s_f].get_dataptr<float>());
            return spu::runtime::status_t::SUCCESS;
        });
    }

    Quantizer_sm* clone() const override
    {
        auto m = new Quantizer_sm(*this);
        m->deep_copy(*this);
        return m;
    }

    void quantize(const float* y, int* q, float* f) const
    {
        for (int i = 0; i < N; i++)
        {
            const int neg = std::signbit(y[i]) ? 1 : 0;
            const int mag = std::min(max_mag, (int)std::floor(std::fabs(y[i]) * scale + offset));
            q[i] = (neg << 7) | mag;
            f[i] = neg ? -(float)mag : (float)mag;
        }
    }
};

#endif
