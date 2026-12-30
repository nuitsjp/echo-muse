#pragma once

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>

namespace mcu {

constexpr int window = 400;
constexpr int hop = 160;
constexpr int fft_size = 512;
constexpr int static_features = 13;
constexpr int mfcc_features = 25;
constexpr int max_frames = 1500;
constexpr int max_samples = window + (max_frames - 1) * hop;

template <int MelBins = 24, bool Cepstral = true>
class AcousticWindow {
    int filled = 0;
    int16_t pcm[window];
    float real[fft_size];
    float imag[fft_size];

    void fft() {
        for (int a = 1, b = 0; a < fft_size; ++a) {
            int bit = fft_size >> 1;
            while (b & bit) {
                b ^= bit;
                bit >>= 1;
            }
            b ^= bit;
            if (a < b) std::swap(real[a], real[b]);
        }
        for (int size = 2; size <= fft_size; size *= 2) {
            const int half = size / 2;
            const int stride = fft_size / size;
            for (int start = 0; start < fft_size; start += size) {
                for (int x = 0; x < half; ++x) {
                    const int a = start + x;
                    const int b = a + half;
                    const float wr = fft_cos[x * stride];
                    const float wi = fft_sin[x * stride];
                    const float tr = wr * real[b] - wi * imag[b];
                    const float ti = wr * imag[b] + wi * real[b];
                    real[b] = real[a] - tr;
                    imag[b] = imag[a] - ti;
                    real[a] += tr;
                    imag[a] += ti;
                }
            }
        }
    }

    void frame(float *output) {
        int sum = 0;
        for (int i = 0; i < window; ++i) sum += pcm[i];
        const float mean = static_cast<float>(sum) / window;
        float previous = 0.0f;
        float energy = 0.0f;
        for (int i = 0; i < window; ++i) {
            const float sample = pcm[i] - mean;
            const float shaped = (i == 0 ? sample * 0.03f : sample - 0.97f * previous) * hamming[i];
            previous = sample;
            real[i] = shaped;
            energy += shaped * shaped;
        }
        std::fill(real + window, real + fft_size, 0.0f);
        std::fill(imag, imag + fft_size, 0.0f);
        fft();
        float bank[MelBins]{};
        for (int i = 1; i < fft_size / 2; ++i) {
            const float magnitude = std::sqrt(real[i] * real[i] + imag[i] * imag[i]);
            const unsigned bin = mel_bin[i - 1];
            const float rising = mel_rising[i - 1] * magnitude;
            if (bin) bank[bin - 1] += magnitude - rising;
            if (bin < MelBins) bank[bin] += rising;
        }
        for (float &value : bank) value = std::log(std::max(1.0f, value));
        if constexpr (Cepstral) {
            for (int c = 0; c < static_features - 1; ++c) {
                float cepstrum = 0;
                for (int i = 0; i < MelBins; ++i) cepstrum += dct[c * MelBins + i] * bank[i];
                output[c] = cepstrum;
            }
            output[static_features - 1] = std::log(std::max(1.0f, energy));
        } else {
            std::copy_n(bank, MelBins, output);
        }
    }

public:
    void reset() { filled = 0; }

    template <class Emit>
    void add(const int16_t *source, int samples, Emit emit) {
        while (samples > 0) {
            const int length = std::min(samples, window - filled);
            std::memcpy(pcm + filled, source, length * sizeof(*source));
            filled += length;
            source += length;
            samples -= length;
            if (filled == window) {
                float output[Cepstral ? static_features : MelBins];
                frame(output);
                filled -= hop;
                std::memmove(pcm, pcm + hop, filled * sizeof(*pcm));
                if (!emit(output)) return;
            }
        }
    }
};

using MfccWindow = AcousticWindow<>;

}
