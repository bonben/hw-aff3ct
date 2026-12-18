// Banc de test du décodeur polaire SC d'AFF3CT, avec le décodeur FPGA dans la boucle.
//
//   source -> codeur systématique -> BPSK -> canal AWGN -+-> SC AFF3CT (flottant)            -> moniteur
//                                                        +-> Fast-SSC AFF3CT (flottant)      -> moniteur
//                                                        +-> quantification signe + module
//                                                              +-> SC AFF3CT (LLR quantifiés) -> moniteur
//                                                              +-> modèle exact du matériel   -> moniteur
//                                                              +-> FPGA (port série)          -> moniteur
//
// Voir --help pour les options. Sans --fpga, la simulation est répartie sur plusieurs fils.
#include <aff3ct.hpp>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <fstream>
#include <iomanip>
#include <iostream>
#include <map>
#include <memory>
#include <sstream>
#include <string>
#include <thread>
#include <vector>

#include "Decoder_polar_SC_fpga.hpp"
#include "Decoder_polar_SC_hw.hpp"
#include "Quantizer_sm.hpp"
#include "Shortening.hpp"

using namespace aff3ct;

struct Params
{
    int N = 1024, K = 512;
    float design_ebn0 = 2.5f;
    float ebn0_min = 1.0f, ebn0_max = 4.0f, ebn0_step = 0.5f;
    int qc = 4, qi = 4;              // bits du canal et bits internes, signe compris
    float scale = 2.0f, offset = 0.5f; // module = floor(|y| * scale + offset), y = +-1 + bruit
    unsigned long long max_fe = 100, max_frames = 10000000ULL;
    int threads = (int)std::thread::hardware_concurrency();
    int seed = 1;
    int M = 0; // bits transmis (0 : N, pas de raccourcissement)
    std::string fpga, out, dump_frozen, dump_vectors;
    int baud = 921600;
    int n_vectors = 64;
    float vectors_ebn0 = 2.5f;
};

static void usage()
{
    std::cout <<
      "polar_sc_bench : banc du décodeur polaire SC (AFF3CT, modèle du matériel, FPGA)\n"
      "  --N <int> --K <int>          code (1024, 512)\n"
      "  --M <int>                    bits transmis : code raccourci (M, K) depuis le code mère N (défaut : N)\n"
      "  --design-ebn0 <dB>           Eb/N0 de construction des bits gelés, approx. gaussienne (2.5)\n"
      "  --ebn0 <min:pas:max>         points simulés (1:0.5:4)\n"
      "  --qc <bits> --qi <bits>      quantification du canal et interne, signe compris (4, 4)\n"
      "  --scale <x> --offset <x>     module = floor(|y| * scale + offset) (2.0, 0.5)\n"
      "  --max-fe <n> --max-frames <n> arrêt d'un point (100 trames fausses, 1e7 trames)\n"
      "  --threads <n> --seed <n>\n"
      "  --fpga <port> --baud <n>     ajoute le FPGA dans la boucle (un seul fil)\n"
      "  --out <fichier>              résultats en colonnes (pgfplots)\n"
      "  --dump-frozen <fichier>      écrit les bits gelés (un caractère par bit, 1 = gelé) et s'arrête\n"
      "  --dump-vectors <préfixe> --n-vectors <n> --vectors-ebn0 <dB>\n"
      "                               écrit <préfixe>_llr.hex et <préfixe>_cw.hex (modèle) et s'arrête\n";
}

static Params parse(int argc, char** argv)
{
    Params p;
    std::map<std::string, std::string> a;
    for (int i = 1; i < argc; i++)
    {
        const std::string k = argv[i];
        if (k == "--help" || k == "-h") { usage(); std::exit(0); }
        if (k.rfind("--", 0) != 0 || i + 1 >= argc) { std::cerr << "argument inattendu : " << k << "\n"; std::exit(1); }
        a[k.substr(2)] = argv[++i];
    }
    auto geti = [&](const char* k, int& v) { if (a.count(k)) { v = std::stoi(a[k]); a.erase(k); } };
    auto getf = [&](const char* k, float& v) { if (a.count(k)) { v = std::stof(a[k]); a.erase(k); } };
    auto getu = [&](const char* k, unsigned long long& v) { if (a.count(k)) { v = (unsigned long long)std::stod(a[k]); a.erase(k); } };
    auto gets = [&](const char* k, std::string& v) { if (a.count(k)) { v = a[k]; a.erase(k); } };
    geti("N", p.N); geti("K", p.K); geti("M", p.M); getf("design-ebn0", p.design_ebn0);
    geti("qc", p.qc); geti("qi", p.qi); getf("scale", p.scale); getf("offset", p.offset);
    getu("max-fe", p.max_fe); getu("max-frames", p.max_frames); geti("threads", p.threads); geti("seed", p.seed);
    gets("fpga", p.fpga); geti("baud", p.baud); gets("out", p.out);
    gets("dump-frozen", p.dump_frozen); gets("dump-vectors", p.dump_vectors);
    geti("n-vectors", p.n_vectors); getf("vectors-ebn0", p.vectors_ebn0);
    if (a.count("ebn0"))
    {
        float v[3]; char c;
        std::stringstream ss(a["ebn0"]);
        if (ss >> v[0] >> c >> v[1] >> c >> v[2]) { p.ebn0_min = v[0]; p.ebn0_step = v[1]; p.ebn0_max = v[2]; }
        else { p.ebn0_min = p.ebn0_max = std::stof(a["ebn0"]); p.ebn0_step = 1; }
        a.erase("ebn0");
    }
    if (!a.empty()) { std::cerr << "option inconnue : --" << a.begin()->first << "\n"; std::exit(1); }
    if (p.M <= 0 || p.M > p.N) p.M = p.N;
    if (!p.fpga.empty()) p.threads = 1;
    return p;
}

static float sigma_of(const float ebn0_db, const float rate)
{
    return std::sqrt(1.f / (2.f * rate * std::pow(10.f, ebn0_db / 10.f)));
}

// Une chaîne complète ; chaque fil de simulation a la sienne.
struct Chain
{
    enum { FLOAT, FAST, QUANT, MODEL, FPGA, N_DEC };
    static const char* name(int d)
    {
        static const char* n[] = { "sc_float", "fastssc_float", "sc_quant", "hw_model", "fpga" };
        return n[d];
    }

    const Params& p;
    std::vector<float> sigma;
    spu::module::Source_random<int> src;
    module::Encoder_polar_sys<int> enc;
    module::Modem_BPSK<int, float, float> mdm;
    module::Channel_AWGN_LLR<float> chn;
    Shortener sht;
    Quantizer_sm qnt;
    module::Decoder_polar_SC_naive_sys<int, float> dec_float;
    module::Decoder_polar_SC_fast_sys<int, float> dec_fast;
    module::Decoder_polar_SC_naive_sys<int, float> dec_quant;
    Decoder_polar_SC_hw dec_model;
    std::unique_ptr<Decoder_polar_SC_fpga> dec_fpga;
    std::vector<std::unique_ptr<module::Monitor_BFER<int>>> mnt;
    std::unique_ptr<spu::runtime::Sequence> seq;
    unsigned long long fpga_diff = 0; // trames où FPGA et modèle donnent des mots de code différents

    Chain(const Params& p, const std::vector<bool>& frozen, const int seed)
      : p(p), sigma(1, 1.f), src(p.K, seed), enc(p.K, p.N, frozen), mdm(p.N, true),
        chn(p.N, tools::Gaussian_noise_generator_implem::FAST, seed),
        sht(p.N, p.M), qnt(p.N, p.qc, p.scale, p.offset), dec_float(p.K, p.N, frozen), dec_fast(p.K, p.N, frozen),
        dec_quant(p.K, p.N, frozen), dec_model(p.K, p.N, frozen, p.qi)
    {
        if (!p.fpga.empty()) dec_fpga = std::make_unique<Decoder_polar_SC_fpga>(p.K, p.N, frozen, p.fpga, p.baud);

        enc["encode::U_K"]    = src["generate::out_data"];
        mdm["modulate::X_N1"] = enc["encode::X_N"];
        chn["add_noise::CP"]  = sigma;
        chn["add_noise::X_N"] = mdm["modulate::X_N2"];
        sht["shorten::Y_N1"]  = chn["add_noise::Y_N"];
        qnt["quantize::Y_N"]  = sht["shorten::Y_N2"];
        dec_float["decode_siho::Y_N"] = sht["shorten::Y_N2"];
        dec_fast ["decode_siho::Y_N"] = sht["shorten::Y_N2"];
        dec_quant["decode_siho::Y_N"] = qnt["quantize::F_N"];
        dec_model["decode::Y_N"]      = qnt["quantize::Q_N"];
        if (dec_fpga) (*dec_fpga)["decode::Y_N"] = qnt["quantize::Q_N"];

        for (int d = 0; d < N_DEC; d++)
        {
            mnt.push_back(std::make_unique<module::Monitor_BFER<int>>(p.K, (unsigned)-1));
            if (d == FPGA && !dec_fpga) continue;
            (*mnt[d])["check_errors::U"] = src["generate::out_data"];
        }
        (*mnt[FLOAT])["check_errors::V"] = dec_float["decode_siho::V_K"];
        (*mnt[FAST ])["check_errors::V"] = dec_fast ["decode_siho::V_K"];
        (*mnt[QUANT])["check_errors::V"] = dec_quant["decode_siho::V_K"];
        (*mnt[MODEL])["check_errors::V"] = dec_model["decode::V_K"];
        if (dec_fpga) (*mnt[FPGA])["check_errors::V"] = (*dec_fpga)["decode::V_K"];

        // séquence « en place » : elle exécute ces modules-ci, sans les cloner
        std::vector<spu::runtime::Task*> first = { &src("generate") };
        seq = std::make_unique<spu::runtime::Sequence>(first);
    }

    void set_ebn0(const float ebn0)
    {
        sigma[0] = sigma_of(ebn0, (float)p.K / p.M);
        for (auto& m : mnt) m->reset();
        fpga_diff = 0;
    }

    void step()
    {
        seq->exec_seq();
        if (dec_fpga)
        {
            const int* a = dec_model["decode::V_N"].get_dataptr<const int>();
            const int* b = (*dec_fpga)["decode::V_N"].get_dataptr<const int>();
            for (int i = 0; i < p.N; i++)
                if (a[i] != b[i]) { fpga_diff++; break; }
        }
    }
};

static std::string hex_line(const std::vector<int>& bits) // bits[0] = bit de poids faible
{
    static const char* h = "0123456789abcdef";
    const int n = ((int)bits.size() + 3) / 4;
    std::string s(n, '0');
    for (int d = 0; d < n; d++)
    {
        int v = 0;
        for (int b = 0; b < 4; b++)
            if (4 * d + b < (int)bits.size() && bits[4 * d + b]) v |= 1 << b;
        s[n - 1 - d] = h[v];
    }
    return s;
}

int main(int argc, char** argv)
{
    const Params p = parse(argc, argv);
    const float rate = (float)p.K / p.M;

    std::vector<bool> frozen(p.N);
    tools::Frozenbits_generator_GA_Arikan fb(p.K, p.N);
    const tools::Sigma<> design_noise(sigma_of(p.design_ebn0, rate)); // le générateur garde un pointeur dessus
    fb.set_noise(design_noise);
    fb.generate(frozen);
    if (p.M < p.N) frozen = shortening::frozen(p.K, p.N, p.M, sigma_of(p.design_ebn0, rate));

    if (!p.dump_frozen.empty())
    {
        std::ofstream f(p.dump_frozen);
        for (int i = 0; i < p.N; i++) f << (frozen[i] ? '1' : '0');
        f << "\n";
        return 0;
    }

    if (!p.dump_vectors.empty())
    {
        Chain c(p, frozen, p.seed);
        c.set_ebn0(p.vectors_ebn0);
        std::ofstream fl(p.dump_vectors + "_llr.hex"), fc(p.dump_vectors + "_cw.hex");
        for (int v = 0; v < p.n_vectors; v++)
        {
            c.step();
            const int* q = c.qnt["quantize::Q_N"].get_dataptr<const int>();
            const int* x = c.dec_model["decode::V_N"].get_dataptr<const int>();
            std::vector<int> lb(p.N * p.qc), cb(x, x + p.N);
            for (int i = 0; i < p.N; i++)
            {
                for (int b = 0; b < p.qc - 1; b++) lb[i * p.qc + b] = (q[i] >> b) & 1;
                lb[i * p.qc + p.qc - 1] = (q[i] >> 7) & 1;
            }
            fl << hex_line(lb) << "\n";
            fc << hex_line(cb) << "\n";
        }
        std::cerr << p.n_vectors << " vecteurs à " << p.vectors_ebn0 << " dB, dont "
                  << c.mnt[Chain::MODEL]->get_n_fe() << " trames fausses pour le modèle\n";
        return 0;
    }

    std::vector<std::unique_ptr<Chain>> chains;
    for (int t = 0; t < p.threads; t++) chains.push_back(std::make_unique<Chain>(p, frozen, p.seed + 1000 * t));
    const bool has_fpga = !p.fpga.empty();
    const int n_dec = has_fpga ? Chain::N_DEC : Chain::N_DEC - 1;
    const int ref = has_fpga ? Chain::FPGA : Chain::MODEL; // décodeur qui fixe l'arrêt

    std::ostringstream head;
    head << "# N=" << p.N << " M=" << p.M << " K=" << p.K << " design_ebn0=" << p.design_ebn0 << " qc=" << p.qc << " qi=" << p.qi
         << " scale=" << p.scale << " offset=" << p.offset << "\n# ebn0 frames";
    for (int d = 0; d < n_dec; d++) head << " ber_" << Chain::name(d) << " fer_" << Chain::name(d);
    if (has_fpga) head << " fpga_ne_model";
    head << " seconds\n";
    std::cout << head.str() << std::flush;
    std::ofstream out;
    if (!p.out.empty()) { out.open(p.out); out << head.str(); }

    for (float ebn0 = p.ebn0_min; ebn0 <= p.ebn0_max + 1e-4f; ebn0 += p.ebn0_step)
    {
        for (auto& c : chains) c->set_ebn0(ebn0);
        std::atomic<unsigned long long> fe(0), fra(0);
        const auto t0 = std::chrono::steady_clock::now();
        std::vector<std::thread> th;
        for (auto& c : chains)
            th.emplace_back([&, cp = c.get()] {
                unsigned long long prev = 0;
                while (fe < p.max_fe && fra < p.max_frames)
                {
                    cp->step();
                    const auto cur = cp->mnt[ref]->get_n_fe();
                    fe += cur - prev;
                    prev = cur;
                    fra++;
                }
            });
        for (auto& t : th) t.join();
        const double sec = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();

        unsigned long long n = 0, diff = 0;
        std::vector<unsigned long long> be(n_dec, 0), fes(n_dec, 0);
        for (auto& c : chains)
        {
            n += c->mnt[Chain::MODEL]->get_n_analyzed_fra();
            diff += c->fpga_diff;
            for (int d = 0; d < n_dec; d++) { be[d] += c->mnt[d]->get_n_be(); fes[d] += c->mnt[d]->get_n_fe(); }
        }
        std::ostringstream line;
        line << std::fixed << std::setprecision(2) << ebn0 << " " << n << std::scientific << std::setprecision(3);
        for (int d = 0; d < n_dec; d++) line << " " << (double)be[d] / ((double)n * p.K) << " " << (double)fes[d] / n;
        if (has_fpga) line << " " << diff;
        line << std::fixed << std::setprecision(1) << " " << sec << "\n";
        std::cout << line.str() << std::flush;
        if (out.is_open()) { out << line.str(); out.flush(); }
    }
    return 0;
}
