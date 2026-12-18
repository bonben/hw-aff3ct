// Code polaire raccourci : N positions pour le code mère, M bits transmis (M <= N).
// Les S = N - M dernières positions du mot de code ne sont pas transmises. Avec G = F^(x)n sans permutation,
// elles ne dépendent que des S derniers bits u : on les gèle, ces positions valent 0 et le décodeur les reçoit
// comme des LLR saturés positifs (raccourcissement de Wang et Liu).
#ifndef SHORTENING_HPP
#define SHORTENING_HPP

#include <algorithm>
#include <cmath>
#include <numeric>
#include <streampu.hpp>
#include <vector>

namespace shortening
{
// Approximation gaussienne (Chung et al.) : phi et son inverse par dichotomie.
inline double phi(const double x)
{
    if (x <= 0) return 1.0;
    if (x < 10) return std::exp(-0.4527 * std::pow(x, 0.86) + 0.0218);
    return std::sqrt(M_PI / x) * std::exp(-x / 4) * (1 - 10.0 / (7 * x));
}
inline double phi_inv(const double y)
{
    if (y >= 1) return 0;
    double lo = 0, hi = 1e4;
    for (int i = 0; i < 80; i++) { const double m = 0.5 * (lo + hi); (phi(m) > y ? lo : hi) = m; }
    return 0.5 * (lo + hi);
}
const double INF = 1e30;
inline double f_mean(const double a, const double b)
{
    if (a >= INF) return b;
    if (b >= INF) return a;
    return phi_inv(1 - (1 - phi(a)) * (1 - phi(b)));
}
inline void ga(const std::vector<double>& m, std::vector<double>& out, const int off)
{
    const int n = (int)m.size();
    if (n == 1) { out[off] = m[0]; return; }
    std::vector<double> l(n / 2), r(n / 2);
    for (int i = 0; i < n / 2; i++)
    {
        l[i] = f_mean(m[i], m[i + n / 2]);
        r[i] = (m[i] >= INF || m[i + n / 2] >= INF) ? INF : m[i] + m[i + n / 2];
    }
    ga(l, out, off);
    ga(r, out, off + n / 2);
}
// Bits gelés d'un code (M, K) raccourci depuis N : les S derniers, puis les moins fiables parmi les autres.
inline std::vector<bool> frozen(const int K, const int N, const int M, const float sigma)
{
    std::vector<double> m(N, 2.0 / ((double)sigma * sigma)), z(N);
    for (int i = M; i < N; i++) m[i] = INF;
    ga(m, z, 0);
    std::vector<int> idx(M);
    std::iota(idx.begin(), idx.end(), 0);
    std::stable_sort(idx.begin(), idx.end(), [&](int a, int b) { return z[a] > z[b]; });
    std::vector<bool> fz(N, true);
    for (int i = 0; i < K; i++) fz[idx[i]] = false;
    return fz;
}
}

// Remplace les observations des positions raccourcies par une valeur sûre (bit 0).
class Shortener : public spu::module::Stateful
{
    const int N, M;

  public:
    Shortener(const int N, const int M) : N(N), M(M)
    {
        this->set_name("Shortener");
        auto& t    = this->create_task("shorten");
        auto s_in  = this->create_socket_in<float>(t, "Y_N1", N);
        auto s_out = this->create_socket_out<float>(t, "Y_N2", N);
        this->create_codelet(t, [s_in, s_out](spu::module::Module& m, spu::runtime::Task& t, const size_t) -> int {
            auto& s = static_cast<Shortener&>(m);
            const float* a = t[s_in].get_dataptr<const float>();
            float* b = t[s_out].get_dataptr<float>();
            std::copy(a, a + s.M, b);
            std::fill(b + s.M, b + s.N, 1e3f);
            return spu::runtime::status_t::SUCCESS;
        });
    }
    Shortener* clone() const override { auto m = new Shortener(*this); m->deep_copy(*this); return m; }
};

#endif
