// Banc StreamPU avec la carte FPGA dans la boucle, sans Verilator.
// Le FPGA doit contenir Top_FPGA (K = 30, Q_LLR = 4, polynômes 5 et 7).
//
//   source -> codeur -> canal (BPSK, bruit, quantification) -+-> décodeur logiciel ----+-> comparaison
//                                                            +-> packer -> port série -+
//
// Usage : tb_Viterbi_fpga <port série> [nombre de trames] [écart type du bruit]
#include <algorithm>
#include <cmath>
#include <cstdlib>
#include <iostream>
#include <random>
#include <string>

#include <streampu.hpp>

#include "Comparator.hpp"
#include "Conv_encoder.hpp"
#include "Packer.hpp"
#include "SerialPort.hpp"
#include "Viterbi_decoder.hpp"

using namespace spu;

int main(int argc, char** argv)
{
    if (argc < 2)
    {
        std::cerr << "Usage : " << argv[0] << " <port serie> [trames] [sigma]" << std::endl;
        return EXIT_FAILURE;
    }
    const std::string port = argv[1];
    const int   n_frames   = argc > 2 ? std::atoi(argv[2]) : 100;
    const float sigma      = argc > 3 ? std::atof(argv[3]) : 2.f;

    const int K = 30, CC_OUTPUT_NB = 2, Q_LLR = 4, AMPLITUDE = 4;
    const int N = CC_OUTPUT_NB * K;

    module::Source_random<int> src(K);
    module::Conv_encoder       conv_enc(K);
    module::Packer             pck(K, CC_OUTPUT_NB, Q_LLR);
    module::Viterbi_decoder    sw_dec(K);
    module::SerialPort         serial(port, 115200, K);
    module::Comparator         comp(K);

    // Bits de terminaison : le décodeur suppose un retour à l'état 0.
    module::Stateless tail;
    tail.set_name("Tail");
    auto& t_tail = tail.create_task("terminate");
    auto tail_in  = tail.create_socket_in<int>(t_tail, "in", K);
    auto tail_out = tail.create_socket_out<int>(t_tail, "out", K);
    tail.create_codelet(t_tail, [=](module::Module&, runtime::Task& t, const size_t) -> int {
        const int* in = static_cast<int*>(t[tail_in].get_dataptr());
        int* out      = static_cast<int*>(t[tail_out].get_dataptr());
        std::copy(in, in + K, out);
        out[K - 2] = out[K - 1] = 0;
        return 0;
    });

    // Canal : bit 0 -> +A, bit 1 -> -A, bruit gaussien, quantification sur Q_LLR bits.
    std::mt19937 gen(42);
    std::normal_distribution<float> noise(0.f, 1.f);
    module::Stateless channel;
    channel.set_name("Channel");
    auto& t_chn  = channel.create_task("transmit");
    auto chn_in  = channel.create_socket_in<int>(t_chn, "in", N);
    auto chn_out = channel.create_socket_out<int>(t_chn, "out", N);
    channel.create_codelet(t_chn, [&, chn_in, chn_out](module::Module&, runtime::Task& t, const size_t) -> int {
        const int* in = static_cast<int*>(t[chn_in].get_dataptr());
        int* out      = static_cast<int*>(t[chn_out].get_dataptr());
        const int lim = 1 << (Q_LLR - 1);
        for (int i = 0; i < N; i++)
        {
            const float y = AMPLITUDE * (1 - 2 * in[i]) + sigma * noise(gen);
            out[i] = std::min(lim - 1, std::max(-lim, static_cast<int>(std::lround(y))));
        }
        return 0;
    });

    // Compteurs : trames où FPGA et logiciel diffèrent, erreurs binaires de chacun.
    int frames = 0, diff_frames = 0, err_hw = 0, err_sw = 0;
    module::Stateless monitor;
    monitor.set_name("Monitor");
    auto& t_mnt   = monitor.create_task("count");
    auto mnt_ref  = monitor.create_socket_in<int>(t_mnt, "ref", K);
    auto mnt_hw   = monitor.create_socket_in<int>(t_mnt, "hw", K);
    auto mnt_sw   = monitor.create_socket_in<int>(t_mnt, "sw", K);
    auto mnt_diff = monitor.create_socket_in<int>(t_mnt, "diff", K);
    monitor.create_codelet(t_mnt, [&, mnt_ref, mnt_hw, mnt_sw, mnt_diff](module::Module&, runtime::Task& t, const size_t) -> int {
        const int* ref  = static_cast<int*>(t[mnt_ref].get_dataptr());
        const int* hw   = static_cast<int*>(t[mnt_hw].get_dataptr());
        const int* sw   = static_cast<int*>(t[mnt_sw].get_dataptr());
        const int* diff = static_cast<int*>(t[mnt_diff].get_dataptr());
        bool differs = false;
        for (int i = 0; i < K; i++)
        {
            err_hw += hw[i] != ref[i];
            err_sw += sw[i] != ref[i];
            differs |= diff[i] != 0;
        }
        diff_frames += differs;
        frames++;
        return 0;
    });

    tail    ["terminate::in"] = src     ["generate::out_data"];
    conv_enc["encode::input"] = tail    ["terminate::out"];
    channel ["transmit::in" ] = conv_enc["encode::output"];
    sw_dec  ["decode::input"] = channel ["transmit::out"];
    pck     ["pack::input"  ] = channel ["transmit::out"];
    serial  ["write::input" ] = pck     ["pack::output"];
    comp ["compare::input1" ] = sw_dec  ["decode::output"];
    comp ["compare::input2" ] = serial  ["write::output"];
    monitor ["count::ref"   ] = tail    ["terminate::out"];
    monitor ["count::hw"    ] = serial  ["write::output"];
    monitor ["count::sw"    ] = sw_dec  ["decode::output"];
    monitor ["count::diff"  ] = comp    ["compare::output"];

    runtime::Sequence seq(src("generate"));
    for (auto& type : seq.get_tasks_per_types())
        for (auto& t : type)
            t->set_stats(true);

    for (int i = 0; i < n_frames; i++)
        seq.exec_seq();

    tools::Stats::show(seq.get_tasks_per_types(), true, false);

    std::cout << "Trames : " << frames << ", sigma = " << sigma << std::endl;
    std::cout << "Trames ou FPGA et logiciel different : " << diff_frames << std::endl;
    std::cout << "Erreurs binaires : FPGA " << err_hw << ", logiciel " << err_sw << " sur " << frames * K << std::endl;

    // Sans bruit, tout doit être décodé. Avec bruit, FPGA (fenêtre de 25 symboles) et
    // logiciel (trame complète) peuvent différer sur les 5 premiers bits.
    return (sigma == 0.f && (err_hw || err_sw)) ? EXIT_FAILURE : EXIT_SUCCESS;
}
