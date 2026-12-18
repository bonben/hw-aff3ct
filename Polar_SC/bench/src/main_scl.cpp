// Banc de test du décodeur polaire SC à liste (SCL, aidé par CRC) d'AFF3CT, avec le FPGA dans la boucle.
// --K est la dimension du code polaire, CRC compris : K = bits d'information + bits de CRC.
//
//   source -> CRC -> codeur systématique -> BPSK -> AWGN -+-> SC AFF3CT (flottant)             -> moniteur
//                                                         +-> SCL AFF3CT (flottant)            -> moniteur
//                                                         +-> quantification signe + module
//                                                              +-> SCL AFF3CT (LLR quantifiés) -> moniteur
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
#include "Decoder_polar_SCL_hw.hpp"
#include "Quantizer_sm.hpp"
#include "Shortening.hpp"

using namespace aff3ct;

struct Params
{
    int N = 256, K = 136, L = 2, qp = 8, fast = 0;
    std::string crc = "8-DVB-S2", dump_crc;
    int crc_size = 0;
    float design_ebn0 = 2.5f;
    float ebn0_min = 1.0f, ebn0_max = 4.0f, ebn0_step = 0.5f;
    int qc = 3, qi = 4;              // bits du canal et bits internes, signe compris
    float scale = 2.5f, offset = 0.5f; // module = floor(|y| * scale + offset), y = +-1 + bruit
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
      "polar_scl_bench : banc du décodeur polaire SC à liste (AFF3CT, modèle du matériel, FPGA)\n"
      "  --L <int> --qp <bits>        taille de la liste (2), bits de la métrique de chemin (8)\n"
      "  --fast <k>                   modèle : noeuds rapides à liste (taux 1, SPC, répétition), 2^k candidats par chemin (0 : bit à bit)\n"
      "  --crc <nom|0x..> --crc-size <n>  CRC d'AFF3CT (8-DVB-S2)\n"
      "  --dump-crc <fichier>         écrit la matrice de contrôle du CRC (une ligne par bit, K colonnes) et s'arrête\n"
      "  --N <int> --K <int>          code polaire (256, 136), K = information + CRC\n"
      "  --M <int>                    bits transmis : code raccourci (M, K) depuis le code mère N (défaut : N)\n"
      "  --design-ebn0 <dB>           Eb/N0 de construction des bits gelés, approx. gaussienne (2.5)\n"
      "  --ebn0 <min:pas:max>         points simulés (1:0.5:4)\n"
      "  --qc <bits> --qi <bits>      quantification du canal et interne, signe compris (3, 4)\n"
      "  --scale <x> --offset <x>     module = floor(|y| * scale + offset) (2.5, 0.5)\n"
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
    geti("N", p.N); geti("K", p.K); geti("M", p.M); geti("L", p.L); geti("qp", p.qp); geti("fast", p.fast); gets("crc", p.crc); geti("crc-size", p.crc_size); gets("dump-crc", p.dump_crc); getf("design-ebn0", p.design_ebn0);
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
    if (p.crc == "none") p.crc.clear(); // sans CRC : liste simple, le chemin de meilleure métrique est rendu
    return p;
}

static float sigma_of(const float ebn0_db, const float rate)
{
    return std::sqrt(1.f / (2.f * rate * std::pow(10.f, ebn0_db / 10.f)));
}

static std::unique_ptr<module::CRC<int>> make_crc(const Params& p, const int k_info)
{
    if (p.crc.empty()) return std::make_unique<module::CRC_NO<int>>(k_info);
    return std::make_unique<module::CRC_polynomial<int>>(k_info, p.crc, p.crc_size);
}

// Matrice de contrôle du CRC sur les K bits (information puis CRC) : c lignes, un mot est juste si H v = 0.
// Le calcul passe par un CRC à part : build(vecteurs) lie les sockets du module à ces vecteurs.
static std::vector<std::vector<int>> crc_rows(const Params& p, const int k_info, const int K)
{
    auto own = make_crc(p, k_info);
    auto& crc = *own;
    const int c = K - k_info;
    std::vector<std::vector<int>> h(c, std::vector<int>(K, 0));
    std::vector<int> u(k_info, 0), v(K);
    for (int i = 0; i < k_info; i++)
    {
        u[i] = 1;
        crc.build(u, v);
        for (int j = 0; j < c; j++) h[j][i] = v[k_info + j] & 1;
        u[i] = 0;
    }
    for (int j = 0; j < c; j++) h[j][k_info + j] = 1;
    return h;
}

// Une chaîne complète ; chaque fil de simulation a la sienne.
static std::unique_ptr<module::Decoder_SIHO<int, float>> make_scl(const Params& p, const std::vector<bool>& frozen,
                                                                                 module::CRC<int>& crc)
{
    if (p.crc.empty()) return std::make_unique<module::Decoder_polar_SCL_naive_sys<int, float>>(p.K, p.N, p.L, frozen);
    return std::make_unique<module::Decoder_polar_SCL_naive_CA_sys<int, float>>(p.K, p.N, p.L, frozen, crc);
}

struct Chain
{
    enum { FLOAT, FAST, QUANT, MODEL, FPGA, N_DEC };
    static const char* name(int d)
    {
        static const char* n[] = { "sc_float", "scl_float", "scl_quant", "hw_model", "fpga" };
        return n[d];
    }

    const Params& p;
    std::vector<float> sigma;
    const int k_info;
    spu::module::Source_random<int> src;
    std::unique_ptr<module::CRC<int>> crc;
    module::Encoder_polar_sys<int> enc;
    module::Modem_BPSK<int, float, float> mdm;
    module::Channel_AWGN_LLR<float> chn;
    Shortener sht;
    Quantizer_sm qnt;
    module::Decoder_polar_SC_naive_sys<int, float> dec_float;
    std::unique_ptr<module::Decoder_SIHO<int, float>> dec_fast_p, dec_quant_p;
    module::Decoder_SIHO<int, float> &dec_fast, &dec_quant;
    Decoder_polar_SCL_hw dec_model;
    std::unique_ptr<Decoder_polar_SC_fpga> dec_fpga;
    std::vector<std::unique_ptr<module::Monitor_BFER<int>>> mnt;
    std::unique_ptr<spu::runtime::Sequence> seq;
    unsigned long long fpga_diff = 0; // trames où FPGA et modèle donnent des mots de code différents

    Chain(const Params& p, const std::vector<bool>& frozen, const int k_info, const int seed)
      : p(p), sigma(1, 1.f), k_info(k_info), src(k_info, seed), crc(make_crc(p, k_info)), enc(p.K, p.N, frozen), mdm(p.N, true),
        chn(p.N, tools::Gaussian_noise_generator_implem::FAST, seed),
        sht(p.N, p.M), qnt(p.N, p.qc, p.scale, p.offset), dec_float(p.K, p.N, frozen), dec_fast_p(make_scl(p, frozen, *crc)),
        dec_quant_p(make_scl(p, frozen, *crc)), dec_fast(*dec_fast_p), dec_quant(*dec_quant_p),
        dec_model(p.K, p.N, p.L, frozen, p.qi, p.qp, crc_rows(p, k_info, p.K), p.fast)
    {
        if (!p.fpga.empty()) dec_fpga = std::make_unique<Decoder_polar_SC_fpga>(p.K, p.N, frozen, p.fpga, p.baud);

        (*crc)["build::U_K1"] = src["generate::out_data"];
        enc["encode::U_K"]    = (*crc)["build::U_K2"];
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
            (*mnt[d])["check_errors::U"] = (*crc)["build::U_K2"];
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
        sigma[0] = sigma_of(ebn0, (float)k_info / p.M);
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
    const int k_info = p.K - (p.crc.empty() ? 0 : make_crc(p, p.K)->get_size());
    const float rate = (float)k_info / p.M;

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

    if (!p.dump_crc.empty())
    {
        std::ofstream f(p.dump_crc);
            for (auto& r : crc_rows(p, k_info, p.K))
            {
                for (int v : r) f << (v ? '1' : '0');
                f << "\n";
            }
        return 0;
    }

    if (!p.dump_vectors.empty())
    {
        Chain c(p, frozen, k_info, p.seed);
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
    for (int t = 0; t < p.threads; t++) chains.push_back(std::make_unique<Chain>(p, frozen, k_info, p.seed + 1000 * t));
    const bool has_fpga = !p.fpga.empty();
    const int n_dec = has_fpga ? Chain::N_DEC : Chain::N_DEC - 1;
    const int ref = has_fpga ? Chain::FPGA : Chain::MODEL; // décodeur qui fixe l'arrêt

    std::ostringstream head;
    head << "# N=" << p.N << " M=" << p.M << " K=" << p.K << " K_info=" << k_info << " L=" << p.L << " crc=" << (p.crc.empty() ? "none" : p.crc) << " qp=" << p.qp << " design_ebn0=" << p.design_ebn0 << " qc=" << p.qc << " qi=" << p.qi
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
