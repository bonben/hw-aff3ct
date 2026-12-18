// Décodeur SC sur FPGA, piloté par le port série : même interface que le modèle logiciel.
//
// Protocole : octet de commande, puis données.
//   0x01 + N octets (un LLR par octet, bit 7 = signe, bits faibles = module) -> N/8 octets (mot de code, LSB d'abord)
//   0x02 -> état du test à pleine cadence (voir read_status)
//   0x03 -> lance le test à pleine cadence ; 0x04 -> l'arrête
#ifndef DECODER_POLAR_SC_FPGA_HPP
#define DECODER_POLAR_SC_FPGA_HPP

#include <cerrno>
#include <cstdint>
#include <cstring>
#include <fcntl.h>
#include <linux/serial.h>
#include <stdexcept>
#include <string>
#include <sys/ioctl.h>
#include <termios.h>
#include <unistd.h>
#include <vector>

#include "Decoder_polar_SC_hw.hpp"

class Serial_port
{
    int fd = -1;

  public:
    Serial_port(const std::string& path, const int baud)
    {
        fd = ::open(path.c_str(), O_RDWR | O_NOCTTY);
        if (fd < 0) throw std::runtime_error("ouverture de " + path + " : " + std::strerror(errno));
        termios tio{};
        if (tcgetattr(fd, &tio)) throw std::runtime_error("tcgetattr");
        cfmakeraw(&tio);
        tio.c_cflag |= CLOCAL | CREAD;
        tio.c_cflag &= ~(CRTSCTS | CSTOPB | PARENB);
        tio.c_cc[VMIN]  = 0;
        tio.c_cc[VTIME] = 20; // 2 s sans octet : abandon
        speed_t s;
        switch (baud)
        {
            case 115200: s = B115200; break;
            case 230400: s = B230400; break;
            case 460800: s = B460800; break;
            case 921600: s = B921600; break;
            case 1000000: s = B1000000; break;
            case 2000000: s = B2000000; break;
            case 3000000: s = B3000000; break;
            default: throw std::runtime_error("débit série non géré");
        }
        cfsetispeed(&tio, s);
        cfsetospeed(&tio, s);
        if (tcsetattr(fd, TCSANOW, &tio)) throw std::runtime_error("tcsetattr");
        serial_struct ss{};
        if (!ioctl(fd, TIOCGSERIAL, &ss)) // latence USB minimale (1 ms au lieu de 16)
        {
            ss.flags |= ASYNC_LOW_LATENCY;
            ioctl(fd, TIOCSSERIAL, &ss);
        }
        tcflush(fd, TCIOFLUSH);
    }
    Serial_port(const Serial_port&) = delete;
    ~Serial_port()
    {
        if (fd >= 0) ::close(fd);
    }

    void write_all(const uint8_t* buf, size_t n)
    {
        while (n)
        {
            const ssize_t w = ::write(fd, buf, n);
            if (w < 0) throw std::runtime_error(std::string("écriture série : ") + std::strerror(errno));
            buf += w;
            n -= w;
        }
    }
    void read_all(uint8_t* buf, size_t n)
    {
        while (n)
        {
            const ssize_t r = ::read(fd, buf, n);
            if (r < 0) throw std::runtime_error(std::string("lecture série : ") + std::strerror(errno));
            if (r == 0) throw std::runtime_error("lecture série : pas de réponse du FPGA");
            buf += r;
            n -= r;
        }
    }
};

class Decoder_polar_SC_fpga : public Decoder_polar_SC_hw
{
    Serial_port port;
    std::vector<uint8_t> tx, rx;

  public:
    Decoder_polar_SC_fpga(const int K, const int N, const std::vector<bool>& frozen_bits, const std::string& path,
                          const int baud)
      : Decoder_polar_SC_hw(K, N, frozen_bits, 8), port(path, baud), tx(N + 1), rx(N / 8)
    {
        this->set_name("Decoder_polar_SC_fpga");
    }

    Decoder_polar_SC_fpga* clone() const override { throw std::runtime_error("le FPGA ne se clone pas"); }

    void decode(const int* y, int* v_k, int* v_n) override
    {
        tx[0] = 0x01;
        for (int i = 0; i < N; i++) tx[i + 1] = (uint8_t)y[i];
        port.write_all(tx.data(), tx.size());
        port.read_all(rx.data(), rx.size());
        for (int i = 0; i < N; i++) v_n[i] = (rx[i / 8] >> (i % 8)) & 1;
        for (int j = 0; j < K; j++) v_k[j] = v_n[info_pos[j]];
    }
};

#endif
