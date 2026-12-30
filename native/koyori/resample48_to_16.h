#pragma once

/*
 * Streaming 48 to 16 kHz (3:1) FIR decimator for the wake-word tap:
 * 381-tap (3.96 ms) Hann-windowed sinc low-pass at 7.68 kHz, matching
 * resample24_to_16.h so sibilants up to the 7.5 kHz microfrontend band edge
 * pass cleanly while >= 8.0 kHz energy is attenuated below -44 dB.
 * Chunk-boundary independent.
 */

#include <math.h>
#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

#define WW_RESAMPLE48_TAPS 381

typedef struct muse_ww_resampler48 {
    double taps[WW_RESAMPLE48_TAPS];
    int16_t history[WW_RESAMPLE48_TAPS]; /* newest at history[head] */
    int head;
    int phase;
} muse_ww_resampler48_t;

static inline void muse_ww_resampler48_reset(muse_ww_resampler48_t *r) {
    if (r == NULL) return;
    memset(r->history, 0, sizeof(r->history));
    r->head = 0;
    r->phase = 0;
}

static inline muse_ww_resampler48_t *muse_ww_resampler48_create(void) {
    muse_ww_resampler48_t *r = (muse_ww_resampler48_t *)calloc(1, sizeof(*r));
    if (r == NULL) return NULL;
    const int center = (WW_RESAMPLE48_TAPS - 1) / 2;
    const double fc_norm = 7680.0 / 24000.0; /* 0.32 of 24 kHz Nyquist */
    double total = 0.0;
    for (int k = 0; k < WW_RESAMPLE48_TAPS; k++) {
        const double offset = (double)(k - center);
        const double sinc = offset == 0.0 ? fc_norm : sin(M_PI * fc_norm * offset) / (M_PI * offset);
        const double win = 0.5 - 0.5 * cos(2.0 * M_PI * (double)k / (double)(WW_RESAMPLE48_TAPS - 1));
        r->taps[k] = sinc * win;
        total += r->taps[k];
    }
    for (int k = 0; k < WW_RESAMPLE48_TAPS; k++) {
        r->taps[k] /= total;
    }
    muse_ww_resampler48_reset(r);
    return r;
}

static inline void muse_ww_resampler48_destroy(muse_ww_resampler48_t *r) {
    free(r);
}

/* Writes at most (n + 2) / 3 samples to out; returns how many. */
static inline size_t muse_ww_resampler48_feed(
    muse_ww_resampler48_t *r,
    const int16_t *in,
    size_t n,
    int16_t *out
) {
    size_t written = 0;
    for (size_t i = 0; i < n; i++) {
        r->head = (r->head + WW_RESAMPLE48_TAPS - 1) % WW_RESAMPLE48_TAPS;
        r->history[r->head] = in[i];
        const int emit = (r->phase == 0);
        r->phase = (r->phase + 1) % 3;
        if (!emit) continue;
        double acc = 0.0;
        for (int k = 0, j = r->head; k < WW_RESAMPLE48_TAPS; k++, j = j + 1 == WW_RESAMPLE48_TAPS ? 0 : j + 1) {
            acc += (double)r->history[j] * r->taps[k];
        }
        const double v = nearbyint(acc);
        out[written++] = (int16_t)(v > 32767.0 ? 32767 : v < -32768.0 ? -32768 : (int)v);
    }
    return written;
}
