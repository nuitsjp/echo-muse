#pragma once

#include <array>
#include <tuple>
#include <utility>
#include "stream_generated.h"
#include "stream_front.h"

namespace mcu {

template <size_t N>
inline int32_t stream_dot(const int8_t *values, const int8_t *weights) {
    int32_t total = 0;
    for (size_t i = 0; i < N; ++i) total += values[i] * weights[i];
    return total;
}

inline int8_t stream_activation(float value) {
    return static_cast<int8_t>(std::nearbyint(std::clamp(value, 0.0f, 6.0f) * 21.0f));
}

#ifdef KOYORI_TEMPORAL_LAYOUT
template <size_t I> constexpr int stage_stride = stream_strides[I];
#else
template <size_t I> constexpr int stage_stride = 1;
constexpr int stream_phases = 1;
#endif

template <size_t I>
struct StreamStage {
    static constexpr auto shape = model_layers[I];
    static constexpr int span = 1 + (shape.kernel - 1) * shape.dilation;
    int8_t ring[span][shape.inputs];
    int8_t output[shape.outputs];
    uint32_t used = 0;

    const int8_t *center() const { return ring[(used - 1 - shape.right) % span]; }

    bool accept(const int8_t *input, const int8_t *shortcut, int8_t *scratch) {
        const uint32_t pos = used++;
        auto *write = ring[pos % span];
        if (input) std::copy_n(input, shape.inputs, write);
        else std::fill_n(write, shape.inputs, 0);
        if (pos < shape.right) return false;
        const auto t = pos - shape.right;
        if constexpr (stage_stride<I> > 1) {
            if (t % stage_stride<I>) return false;
        }
        if constexpr (!shape.depthwise && shape.kernel > 1) {
            for (int k = 0; k < shape.kernel; ++k) {
                const auto lag = static_cast<uint32_t>((shape.kernel - 1 - k) * shape.dilation);
                auto *tap = scratch + k * shape.inputs;
                if (pos < lag) std::fill_n(tap, shape.inputs, 0);
                else std::copy_n(ring[(pos - lag) % span], shape.inputs, tap);
            }
        }
        for (int c = 0; c < shape.outputs; ++c) {
            int32_t sum = 0;
            if constexpr (shape.depthwise) {
                for (int k = 0; k < shape.kernel; ++k) {
                    const auto lag = static_cast<uint32_t>((shape.kernel - 1 - k) * shape.dilation);
                    if (pos >= lag) sum += ring[(pos - lag) % span][c] * shape.weights[c * shape.kernel + k];
                }
            } else if constexpr (shape.kernel == 1) {
                sum = stream_dot<shape.inputs>(write, shape.weights + c * shape.inputs);
            } else {
                constexpr int stride = shape.inputs * shape.kernel;
                sum = stream_dot<stride>(scratch, shape.weights + c * stride);
            }
            float value = sum * shape.scales[c] + shape.bias[c];
            if constexpr (shape.residual) {
                if constexpr (I > 0 && model_layers[I - 1].depthwise)
                    value += shortcut[c] * (1.0f / 21.0f);
#ifdef KOYORI_STREAM_GRU
                else if constexpr (I == stream_gru_index + 1)
                    value += shortcut[c] * (1.0f / 21.0f);
#endif
                else value += ring[t % span][c] * (1.0f / 21.0f);
            }
            output[c] = stream_activation(value);
        }
        return true;
    }
};

#ifdef KOYORI_STREAM_GRU
template <size_t I>
struct StreamGruStage {
    static constexpr auto layout = model_layers[I];
    int8_t state[layout.outputs];
    int8_t output[layout.outputs];
    uint32_t used = 0;

    const int8_t *center() const { return output; }

    bool accept(const int8_t *input, const int8_t *, int8_t *) {
        if (!input) return false;
        if (used++ == 0) std::fill_n(state, layout.outputs, 0);
        for (int c = 0; c < layout.outputs; ++c) {
            float x[3], h[3];
            for (int gate = 0; gate < 3; ++gate) {
                const int row = gate * layout.outputs + c;
                x[gate] = stream_dot<layout.inputs>(input, gru_in_weights + row * layout.inputs) *
                          gru_in_scales[row] + gru_in_bias[row];
                h[gate] = stream_dot<layout.outputs>(state, gru_hidden_weights + row * layout.outputs) *
                          gru_hidden_scales[row] + gru_hidden_bias[row];
            }
            const float reset = 1.0f / (1.0f + std::exp(-x[0] - h[0]));
            const float keep = 1.0f / (1.0f + std::exp(-x[1] - h[1]));
            const float proposal = std::tanh(x[2] + reset * h[2]);
            const float next = (1.0f - keep) * proposal + keep * (state[c] * (1.0f / 127.0f));
            output[c] = static_cast<int8_t>(std::nearbyint(std::clamp(next, -1.0f, 1.0f) * 127.0f));
        }
        std::copy_n(output, layout.outputs, state);
        return true;
    }
};

template <size_t I>
using StreamLayerState = std::conditional_t<I == stream_gru_index, StreamGruStage<I>, StreamStage<I>>;
#else
template <size_t I> using StreamLayerState = StreamStage<I>;
#endif

template <class Indices, bool Greedy = true> class StreamNetwork;

template <size_t... I, bool Greedy>
class StreamNetwork<std::index_sequence<I...>, Greedy> {
    std::tuple<StreamLayerState<I>...> stages;
    int8_t scratch[stream_scratch];
    uint8_t previous = 0;
#ifdef KOYORI_TEMPORAL_LAYOUT
    uint32_t frames_in = 0, groups_out = 0;
#endif

    template <size_t S, class Emit>
    void decode(const int8_t *input, Emit &emit) {
        constexpr auto head = model_layers[S];
        constexpr int symbols = head.outputs / stream_phases;
        int valid = 1;
#ifdef KOYORI_TEMPORAL_LAYOUT
        const uint32_t first = groups_out++ * stream_phases;
        valid = first < frames_in ? std::min<uint32_t>(stream_phases, frames_in - first) : 0;
#endif
        for (int phase = 0; phase < valid; ++phase) {
            const int begin = phase * symbols;
            auto score = [&](int i) {
                const int row = begin + i;
                return stream_dot<head.inputs>(input, head.weights + row * head.inputs) *
                       head.scales[row] + head.bias[row];
            };
            if constexpr (Greedy) {
                float best = -1e30f;
                uint8_t id = 0;
                for (int i = 0; i < symbols; ++i) {
                    const float value = score(i);
                    if (value > best) {
                        best = value;
                        id = static_cast<uint8_t>(i);
                    }
                }
                if (id && id != previous) emit(id);
                previous = id;
            } else {
                float logits[symbols];
                for (int i = 0; i < symbols; ++i) logits[i] = score(i);
                emit(static_cast<const float *>(logits));
            }
        }
    }

    template <size_t S, class Emit>
    void step(const int8_t *input, const int8_t *shortcut, Emit &emit) {
        if constexpr (S < sizeof...(I)) {
            auto &stage = std::get<S>(stages);
            if (!stage.accept(input, shortcut, scratch)) return;
#ifdef KOYORI_STREAM_GRU
            if constexpr (S == stream_gru_index) step<S + 1>(stage.output, input, emit);
            else
#endif
                step<S + 1>(stage.output, stage.center(), emit);
        } else decode<S>(input, emit);
    }

public:
    void reset() {
        ((std::get<I>(stages).used = 0), ...);
        previous = 0;
#ifdef KOYORI_TEMPORAL_LAYOUT
        frames_in = groups_out = 0;
#endif
    }

    template <class Emit>
    void add(const int8_t *features, Emit &emit) {
#ifdef KOYORI_TEMPORAL_LAYOUT
        ++frames_in;
#endif
        step<0>(features, nullptr, emit);
    }

    template <class Emit>
    void finish(Emit &emit) {
        auto flush = [&](auto index) {
            constexpr size_t S = decltype(index)::value;
            for (int j = 0; j < model_layers[S].right; ++j) step<S>(nullptr, nullptr, emit);
        };
        (flush(std::integral_constant<size_t, I>{}), ...);
    }
};

template <bool Greedy>
class StreamingRecognizer {
    StreamingFrontend frontend;
    StreamNetwork<std::make_index_sequence<model_layers.size() - 1>, Greedy> network;

public:
    void fastMean(bool on){frontend.fastMean(on);}
    void reset() {
        frontend.reset();
        network.reset();
    }

    template <class Emit>
    void add(const int16_t *pcm, int size, Emit &emit) {
        auto frame = [&](const int8_t *features) { network.add(features, emit); };
        frontend.add(pcm, size, frame);
    }

    template <class Emit>
    void finish(Emit &emit) {
        auto frame = [&](const int8_t *features) { network.add(features, emit); };
        frontend.finish(frame);
        network.finish(emit);
    }
};

using StreamRecognizer = StreamingRecognizer<true>;
using StreamLogitRecognizer = StreamingRecognizer<false>;

}  // namespace mcu
