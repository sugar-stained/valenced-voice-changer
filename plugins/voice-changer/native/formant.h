// Formant shifter: moves a voice's resonances (how big the throat sounds) without changing pitch.
//
// Short-time FFT, 1024 points, hop 256 (75% overlap, Hann windows). For each frame:
//   1. spectral envelope = cepstrally smoothed log magnitude
//   2. warp the envelope along frequency by `factor` (>1 = smaller, brighter vocal tract)
//   3. multiply each bin by exp(warped - original), keeping phase
// Latency is one frame (about 21 ms at 48 kHz).
#pragma once
#include <math.h>
#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif
#include <string.h>

#define FM_N 1024
#define FM_HOP 256
#define FM_LIFTER 30

typedef struct { float re, im; } Cpx;

static float g_fmWin[FM_N];
static Cpx g_fmTw[FM_N / 2];
static int g_fmReady = 0;

static void fm_init_tables(void) {
    if (g_fmReady) return;
    for (int i = 0; i < FM_N; i++) g_fmWin[i] = 0.5f - 0.5f * cosf(2.0f * (float)M_PI * i / FM_N);
    for (int i = 0; i < FM_N / 2; i++) {
        g_fmTw[i].re = cosf(-2.0f * (float)M_PI * i / FM_N);
        g_fmTw[i].im = sinf(-2.0f * (float)M_PI * i / FM_N);
    }
    g_fmReady = 1;
}

/** In-place radix-2 FFT. inverse = 1 for the inverse transform (unscaled). */
static void fm_fft(Cpx *x, int inverse) {
    const int n = FM_N;
    for (int i = 1, j = 0; i < n; i++) {
        int bit = n >> 1;
        for (; j & bit; bit >>= 1) j ^= bit;
        j ^= bit;
        if (i < j) { Cpx t = x[i]; x[i] = x[j]; x[j] = t; }
    }
    for (int len = 2; len <= n; len <<= 1) {
        int step = n / len;
        for (int i = 0; i < n; i += len) {
            for (int k = 0; k < len / 2; k++) {
                Cpx w = g_fmTw[k * step];
                if (inverse) w.im = -w.im;
                Cpx a = x[i + k], b = x[i + k + len / 2];
                Cpx t = { b.re * w.re - b.im * w.im, b.re * w.im + b.im * w.re };
                x[i + k].re = a.re + t.re; x[i + k].im = a.im + t.im;
                x[i + k + len / 2].re = a.re - t.re; x[i + k + len / 2].im = a.im - t.im;
            }
        }
    }
}

typedef struct {
    float inFifo[FM_N];
    float outFifo[FM_N];
    float accum[2 * FM_N];
    int rover;
    Cpx spec[FM_N];
    Cpx tmp[FM_N];
    float env[FM_N / 2 + 1];
} Formant;

static void fm_reset(Formant *f) {
    memset(f, 0, sizeof(*f));
    f->rover = FM_N - FM_HOP;
    fm_init_tables();
}

static void fm_frame(Formant *f, float factor) {
    const int n = FM_N, half = FM_N / 2;
    for (int i = 0; i < n; i++) { f->spec[i].re = f->inFifo[i] * g_fmWin[i]; f->spec[i].im = 0; }
    fm_fft(f->spec, 0);

    // Cepstrum of the log magnitude, keep only the slow part = spectral envelope.
    for (int i = 0; i < n; i++) {
        float m = sqrtf(f->spec[i].re * f->spec[i].re + f->spec[i].im * f->spec[i].im);
        f->tmp[i].re = logf(m + 1e-6f);
        f->tmp[i].im = 0;
    }
    fm_fft(f->tmp, 1);
    for (int i = 0; i < n; i++) {
        int q = i <= half ? i : n - i;
        if (q > FM_LIFTER) { f->tmp[i].re = 0; f->tmp[i].im = 0; }
        else { f->tmp[i].re /= n; f->tmp[i].im /= n; }
    }
    fm_fft(f->tmp, 0);
    for (int k = 0; k <= half; k++) f->env[k] = f->tmp[k].re;

    // Move the envelope: new[k] = old[k / factor].
    for (int k = 0; k <= half; k++) {
        float src = (float)k / factor;
        float warped;
        if (src >= half) warped = f->env[half];
        else {
            int i0 = (int)src;
            float fr = src - (float)i0;
            warped = f->env[i0] + (f->env[i0 + 1] - f->env[i0]) * fr;
        }
        float g = expf(warped - f->env[k]);
        if (g > 16.f) g = 16.f; else if (g < 0.06f) g = 0.06f;
        f->spec[k].re *= g; f->spec[k].im *= g;
        if (k > 0 && k < half) { f->spec[n - k].re *= g; f->spec[n - k].im *= g; }
    }

    fm_fft(f->spec, 1);
    // Hann analysis + synthesis at 75% overlap sums to 1.5.
    const float norm = 1.0f / ((float)n * 1.5f);
    for (int i = 0; i < n; i++) f->accum[i] += g_fmWin[i] * f->spec[i].re * norm;
    memcpy(f->outFifo, f->accum, FM_HOP * sizeof(float));
    memmove(f->accum, f->accum + FM_HOP, (2 * FM_N - FM_HOP) * sizeof(float));
    memset(f->accum + 2 * FM_N - FM_HOP, 0, FM_HOP * sizeof(float));
    memmove(f->inFifo, f->inFifo + FM_HOP, (FM_N - FM_HOP) * sizeof(float));
}

static inline float fm_run(Formant *f, float x, float factor) {
    const int latency = FM_N - FM_HOP;
    f->inFifo[f->rover] = x;
    float y = f->outFifo[f->rover - latency];
    if (++f->rover >= FM_N) {
        f->rover = latency;
        fm_frame(f, factor);
    }
    return y;
}
