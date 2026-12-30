#pragma once

#include "mfcc.h"

namespace mcu {

class StreamMFCC {
    MfccWindow windows;
    bool fast=false;
public:
    void fastMean(bool on){fast=on;}
private:
    uint32_t count = 0;
    int pending_samples = 0;
    float statics[5][static_features];
    float normalized[5][static_features - 1];
    float mean[static_features - 1];

    template <class Emit>
    void output(uint32_t index, Emit &emit) const {
        const uint32_t before = index ? index - 1 : 0;
        const uint32_t earlier = index >= 2 ? index - 2 : 0;
        const uint32_t after = std::min(count - 1, index + 1);
        const uint32_t later = std::min(count - 1, index + 2);
        int8_t vector[mfcc_features];
        for (int i = 0; i < mfcc_features; ++i) {
            float value;
            if (i < static_features - 1) {
                value = normalized[index % 5][i];
            } else {
                const int c = i - (static_features - 1);
                const float delta = 0.1f * (statics[after % 5][c] - statics[before % 5][c] +
                                            2 * (statics[later % 5][c] - statics[earlier % 5][c]));
                value = delta - input_center[i];
            }
            vector[i] = static_cast<int8_t>(std::nearbyint(std::clamp(value * input_scale[i], -6.0f, 6.0f) * 21.0f));
        }
        emit(vector);
    }

public:
    void reset() {
        windows.reset();
        count = 0;
        pending_samples = 0;
        std::copy_n(input_center, static_features - 1, mean);
    }

    template <class Emit>
    void add(const int16_t *pcm, int size, Emit &emit) {
        if (!count) pending_samples = size >= window - pending_samples ? window : pending_samples + size;
        windows.add(pcm, size, [&](const float *frame) {
            const uint32_t slot = count % 5;
            std::copy_n(frame, static_features, statics[slot]);
            for (int i = 0; i < static_features - 1; ++i) {
                if(fast)mean[i]+=(frame[i]-mean[i])*(1.f/32);
                else mean[i] = frame[i] * (1.0f / 128) + mean[i] * (127.0f / 128);
                normalized[slot][i] = frame[i] - mean[i];
            }
            ++count;
            if (count >= 3 && count % 2) output(count - 3, emit);
            return true;
        });
    }

    template <class Emit>
    void finish(Emit &emit) {
        if (!count && pending_samples) {
            constexpr int16_t silence[window]{};
            add(silence, window - pending_samples, emit);
        }
        if (count) output((count - 1) & ~uint32_t{1}, emit);
    }
};

template <int Bins>
class StreamLogMel {
    AcousticWindow<Bins, false> windows;
    uint32_t count = 0;
    int pending_samples = 0;
    float mean[Bins];

public:
    void reset() {
        windows.reset();
        count = 0;
        pending_samples = 0;
        std::copy_n(input_center, Bins, mean);
    }

    template <class Emit>
    void add(const int16_t *pcm, int size, Emit &emit) {
        if (!count) pending_samples = size >= window - pending_samples ? window : pending_samples + size;
        windows.add(pcm, size, [&](const float *frame) {
            int8_t vector[Bins];
            for (int i = 0; i < Bins; ++i) {
                mean[i] = frame[i] * (1.0f / 128) + mean[i] * (127.0f / 128);
                vector[i] = static_cast<int8_t>(std::nearbyint(
                    std::clamp((frame[i] - mean[i]) * input_scale[i], -6.0f, 6.0f) * 21.0f));
            }
            if ((count++ & 1) == 0) emit(vector);
            return true;
        });
    }

    template <class Emit>
    void finish(Emit &emit) {
        if (!count && pending_samples) {
            constexpr int16_t silence[window]{};
            add(silence, window - pending_samples, emit);
        }
    }
};

#ifdef KOYORI_STREAM_MEL_BINS
using StreamingFrontend = StreamLogMel<KOYORI_STREAM_MEL_BINS>;
#else
using StreamingFrontend = StreamMFCC;
#endif

}  // namespace mcu
