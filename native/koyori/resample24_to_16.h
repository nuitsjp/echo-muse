#pragma once

/*
 * Streaming 24 to 16 kHz (2:3) polyphase FIR resampler for the wake-word tap:
 * 191-tap (3.96 ms) two-phase Hann-windowed sinc low-pass at 7.68 kHz.
 * Preserves high-frequency speech sibilants (/h/, /s/, /z/) across the full
 * 125-7,500 Hz microfrontend filterbank (~86% amplitude at 7.5 kHz vs ~26%
 * with a 63-tap 7.2 kHz filter) while suppressing >= 8.0 kHz aliasing below
 * -44 dB. Both polyphase branches center their window symmetrically on the
 * fractional sample offset, and output is independent of input chunk boundaries.
 */

#include <math.h>
#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

#define WW_RESAMPLE24_TAPS 191

typedef struct muse_ww_resampler24 {
    double taps[2][WW_RESAMPLE24_TAPS];
    int16_t history[WW_RESAMPLE24_TAPS]; /* newest at history[head] */
    int head;
    long long input_index;
    long long output_index;
} muse_ww_resampler24_t;

static inline void muse_ww_resampler24_reset(muse_ww_resampler24_t *r) {
    if (r == NULL) return;
    memset(r->history, 0, sizeof(r->history));
    r->head = 0;
    r->input_index = -1;
    r->output_index = 0;
}

static inline muse_ww_resampler24_t *muse_ww_resampler24_create(void) {
    muse_ww_resampler24_t *r = (muse_ww_resampler24_t *)calloc(1, sizeof(*r));
    if (r == NULL) return NULL;
    const int center = (WW_RESAMPLE24_TAPS - 1) / 2;
    const double span = (double)(WW_RESAMPLE24_TAPS - 1);
    const double fc_norm = 7680.0 / 12000.0; /* 0.64 of 12 kHz Nyquist */
    for (int phase = 0; phase < 2; phase++) {
        double total = 0.0;
        for (int k = 0; k < WW_RESAMPLE24_TAPS; k++) {
            const double u = (double)k + 0.5 * (double)phase;
            if (u > span) {
                r->taps[phase][k] = 0.0;
                continue;
            }
            const double offset = u - (double)center;
            const double sinc = offset == 0.0
                ? fc_norm
                : sin(M_PI * fc_norm * offset) / (M_PI * offset);
            const double win = 0.5 - 0.5 * cos(2.0 * M_PI * u / span);
            r->taps[phase][k] = sinc * win;
            total += r->taps[phase][k];
        }
        for (int k = 0; k < WW_RESAMPLE24_TAPS; k++) {
            r->taps[phase][k] /= total;
        }
    }
    muse_ww_resampler24_reset(r);
    return r;
}

static inline void muse_ww_resampler24_destroy(muse_ww_resampler24_t *r) {
    free(r);
}

/* Writes at most n * 2 / 3 + 1 samples to out; returns how many. */
static inline size_t muse_ww_resampler24_feed(
    muse_ww_resampler24_t *r,
    const int16_t *in,
    size_t n,
    int16_t *out
) {
    size_t written = 0;
    for (size_t i = 0; i < n; i++) {
        r->input_index++;
        r->head = (r->head + WW_RESAMPLE24_TAPS - 1) % WW_RESAMPLE24_TAPS;
        r->history[r->head] = in[i];
        if (r->input_index != r->output_index * 3 / 2) {
            continue;
        }
        const double *taps = r->taps[r->output_index % 2];
        double acc = 0.0;
        for (int k = 0, j = r->head; k < WW_RESAMPLE24_TAPS; k++, j = j + 1 == WW_RESAMPLE24_TAPS ? 0 : j + 1) {
            acc += (double)r->history[j] * taps[k];
        }
        const double v = nearbyint(acc);
        out[written++] = (int16_t)(v > 32767.0 ? 32767 : v < -32768.0 ? -32768 : (int)v);
        r->output_index++;
    }
    return written;
}
