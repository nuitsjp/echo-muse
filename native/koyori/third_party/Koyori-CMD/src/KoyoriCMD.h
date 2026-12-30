#pragma once
#include <cstddef>
#include <cstdint>

// A phrase may have up to 48 kana. Different phrases may share an ID.
namespace koyoricmd {
struct Result {
    uint16_t id;             // candidate ID even on rejection
    uint16_t index;          // registration order, zero-based
    float confidence;        // normalized similarity, not a posterior
    bool accepted;
    bool truncated;
    uint64_t samples;        // decision time since reset, at 16 kHz
    const char *kana;        // borrowed until the callback returns
};
using Callback = void (*)(const Result&, void*);
struct Phrase { uint16_t id; uint8_t text[49]; };

class Engine {
public:
    Engine(const Engine&) = delete;
    Engine& operator=(const Engine&) = delete;
    bool add(uint16_t id, const char* reading);
    void clear();
    void reset();
    size_t count() const {return used_;}
    bool threshold(float t);
    void fastMean(bool on);
    void quickExact(bool on){quick_=on;}
    bool inSpeech() const;
    bool endpointSteps(unsigned steps) {
        if(steps<1 || steps>40)return false;
        endpoint_=steps;
        return true;
    }
    void weighted(bool on) {weighted_ = on;}
    void onResult(Callback fn, void* data=nullptr) {fn_=fn; data_=data;}
    bool feed(const int16_t* mono, size_t samples);
    bool finish(); // append 800ms silence, then reset stream state
protected:
    Engine(Phrase* storage, size_t capacity);
    ~Engine();
private:
    struct State;
    alignas(16) uint8_t storage_[16384];
    State* state_;
    Phrase* dict_;
    const size_t capacity_;
    size_t used_=0;
    float threshold_=0.60f;
    unsigned endpoint_=18;
    bool quick_=false;
    bool unambiguous() const;
    bool weighted_=true;
    Callback fn_=nullptr;
    void* data_=nullptr;
    void decide(bool truncated);
};
}
template<size_t Capacity=32>
class KoyoriCMD final:public koyoricmd::Engine {
    static_assert(Capacity>0 && Capacity<=65535,"Invalid capacity");
    koyoricmd::Phrase phrases_[Capacity];
public:
    KoyoriCMD():Engine(phrases_,Capacity){}
};
