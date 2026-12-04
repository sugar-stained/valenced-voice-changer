// Voice effects for the Voice Changer plugin: pitch, robot, distortion, volume.
#pragma once
#include <math.h>
#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif
#include <string.h>
#include "formant.h"
#include "fx.h"
#include "psola.h"

#define PS_MAX 4096

typedef struct {
    float pitch;      // semitones, -12..+12
    float distortion; // 0..1
    float volume;     // 0..2
    int robot;        // 0/1
    int flavor;       // see FLAVOR_* (1 Orange, 2 monotone, 5..11 in fx.h, 12 Mommy)
    float formant;    // final resonance scale vs your real voice (1.18 = smaller throat). 0 = follow pitch
    float breath;     // 0..1 airy breath layer
} Params;

#define FLAVOR_ORANGE 1
#define FLAVOR_TRANSLATE 2
#define FLAVOR_PRINCESS 3
#define FLAVOR_AI 4
#define FLAVOR_MOMMY 12   // natural female voice (see voice_analyze)
#define FLAVOR_LAST FLAVOR_MOMMY
#define MOMMY_TARGET_HZ 255.0f // average speaking pitch the voice is moved to
#define MOMMY_LIVELY 1.25f     // >1 widens your ups and downs, like a more expressive female voice
#define HIST 2048

// ------------------------------------------------------------------ biquad (RBJ cookbook)

typedef struct { float b0, b1, b2, a1, a2, x1, x2, y1, y2; int on; } Biquad;

static void bq_set(Biquad *f, double b0, double b1, double b2, double a0, double a1, double a2) {
    f->b0 = (float)(b0 / a0); f->b1 = (float)(b1 / a0); f->b2 = (float)(b2 / a0);
    f->a1 = (float)(a1 / a0); f->a2 = (float)(a2 / a0); f->on = 1;
}

static void bq_highpass(Biquad *f, double rate, double hz, double q) {
    double w = 2 * M_PI * hz / rate, c = cos(w), a = sin(w) / (2 * q);
    bq_set(f, (1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + a, -2 * c, 1 - a);
}

static void bq_lowpass(Biquad *f, double rate, double hz, double q) {
    double w = 2 * M_PI * hz / rate, c = cos(w), a = sin(w) / (2 * q);
    bq_set(f, (1 - c) / 2, 1 - c, (1 - c) / 2, 1 + a, -2 * c, 1 - a);
}

static void bq_peak(Biquad *f, double rate, double hz, double q, double db) {
    double A = pow(10, db / 40), w = 2 * M_PI * hz / rate, c = cos(w), a = sin(w) / (2 * q);
    bq_set(f, 1 + a * A, -2 * c, 1 - a * A, 1 + a / A, -2 * c, 1 - a / A);
}

static void bq_shelf(Biquad *f, double rate, double hz, double db, int high) {
    double A = pow(10, db / 40), w = 2 * M_PI * hz / rate, c = cos(w), s = sin(w);
    double a = s / 2 * sqrt(2), sa = 2 * sqrt(A) * a;
    if (high)
        bq_set(f, A * ((A + 1) + (A - 1) * c + sa), -2 * A * ((A - 1) + (A + 1) * c), A * ((A + 1) + (A - 1) * c - sa),
               (A + 1) - (A - 1) * c + sa, 2 * ((A - 1) - (A + 1) * c), (A + 1) - (A - 1) * c - sa);
    else
        bq_set(f, A * ((A + 1) - (A - 1) * c + sa), 2 * A * ((A - 1) - (A + 1) * c), A * ((A + 1) - (A - 1) * c - sa),
               (A + 1) + (A - 1) * c + sa, -2 * ((A - 1) + (A + 1) * c), (A + 1) + (A - 1) * c - sa);
}

static inline float bq_run(Biquad *f, float x) {
    if (!f->on) return x;
    float y = f->b0 * x + f->b1 * f->x1 + f->b2 * f->x2 - f->a1 * f->y1 - f->a2 * f->y2;
    f->x2 = f->x1; f->x1 = x; f->y2 = f->y1; f->y1 = y;
    return y;
}

// ------------------------------------------------------------------ pitch shifter
// Two read heads sweep through a short delay line, crossfaded so their sum stays constant.

typedef struct { float buf[PS_MAX]; int w; float d; float size; } Pitch;

static inline float ps_read(Pitch *p, float delay) {
    float pos = (float)p->w - delay;
    while (pos < 0) pos += PS_MAX;
    int i0 = (int)pos;
    float frac = pos - (float)i0;
    int i1 = (i0 + 1) & (PS_MAX - 1);
    i0 &= (PS_MAX - 1);
    return p->buf[i0] + (p->buf[i1] - p->buf[i0]) * frac;
}

static inline float ps_run(Pitch *p, float x, float ratio) {
    p->buf[p->w] = x;
    float n = p->size;
    p->d += 1.0f - ratio;
    while (p->d < 0) p->d += n;
    while (p->d >= n) p->d -= n;
    float d2 = p->d + n * 0.5f;
    if (d2 >= n) d2 -= n;
    float s = sinf((float)M_PI * p->d / n);
    float g1 = s * s, g2 = 1.0f - g1;
    float y = ps_read(p, p->d + 1) * g1 + ps_read(p, d2 + 1) * g2;
    p->w = (p->w + 1) & (PS_MAX - 1);
    return y;
}

// ------------------------------------------------------------------ voice chain

typedef struct {
    Pitch pitch;
    Biquad f[3];
    Biquad tone[4];   // flavor EQ
    float env;
    double phase;
    float held;       // sample-and-hold for the digital tone
    int holdCount;
    Formant fm;
    Cave cave;
    Underwater uw;
    Walkie wt;
    Alien alien;
    Glitch glitch;
    Biquad breathHp;
    float breathEnv;
    Psola psola;      // Mommy's pitch shifter (keeps the throat shape)
    unsigned int seed;
} Chan;

typedef struct {
    Params p;
    int rate;
    int ready;
    float ratio;
    float comp;
    float gain;
    float drive;
    float target;     // monotone target pitch in Hz
    float hist[HIST]; // recent mono input for pitch detection
    int histPos;
    float detected;   // last detected pitch in Hz (0 = none)
    float avgLog;     // Mommy: long-run average of log2(pitch) of the real voice (0 = not yet known)
    int avgCount;     // Mommy: how many pitch readings went into avgLog
    float lastGood;   // Mommy: last accepted pitch in Hz
    int unvoicedRun;  // Mommy: blocks in a row without a clear pitch
    Chan ch[2];
} Voice;

/** Applies new settings. Keeps the pitch buffers so changes mid-call don't click. */
static void voice_configure(Voice *v, Params p, int rate) {
    rate = rate > 0 ? rate : 48000;
    if (!v->ready || v->rate != rate) {
        memset(v, 0, sizeof(*v));
        v->rate = rate;
        v->ready = 1;
        for (int c = 0; c < 2; c++) {
            float win = (float)(rate * 0.030);
            v->ch[c].pitch.size = win > PS_MAX - 4 ? PS_MAX - 4 : win;
            fm_reset(&v->ch[c].fm);
            cave_setup(&v->ch[c].cave, rate);
            uw_setup(&v->ch[c].uw);
            wt_setup(&v->ch[c].wt);
            v->ch[c].seed = 12345u + (unsigned)c * 777u;
            psola_reset(&v->ch[c].psola, rate);
        }
    }
    v->p = p;
    {
        float win = (float)(rate * 0.030);
        for (int c = 0; c < 2; c++) {
            Pitch *ps = &v->ch[c].pitch;
            ps->size = win > PS_MAX - 4 ? PS_MAX - 4 : win;
            if (ps->d >= ps->size) ps->d = fmodf(ps->d, ps->size);
        }
    }
    v->ratio = powf(2.0f, p.pitch / 12.0f);
    v->target = 175.0f * powf(2.0f, p.pitch / 12.0f);
    if (p.flavor == FLAVOR_TRANSLATE) v->ratio = 1.0f; // set per block by the pitch detector
    if (p.flavor == FLAVOR_MOMMY) {
        // Start from about +9 semitones until the detector has heard the real voice.
        float base = v->avgLog > 0 ? MOMMY_TARGET_HZ / exp2f(v->avgLog) : 1.7f;
        if (base < 1.0f) base = 1.0f; else if (base > 2.0f) base = 2.0f;
        v->ratio = base * powf(2.0f, p.pitch / 12.0f);
    }
    v->drive = 1.0f + p.distortion * 24.0f;
    float shift = fabsf(p.pitch);
    v->comp = shift > 0.25f ? 0.35f : 0.0f;
    v->gain = shift > 0.25f ? 1.2f : 1.0f;

    double r = rate;
    for (int c = 0; c < 2; c++) {
        Biquad *f = v->ch[c].f;
        for (int i = 0; i < 3; i++) f[i].on = 0;
        if (p.pitch < -0.25f) {
            // Lower voice: fuller bass, slightly darker top.
            bq_shelf(&f[0], r, 160, fminf(4.5f, -p.pitch * 0.8f), 0);
            bq_lowpass(&f[1], r, 7000, 0.7);
        } else if (p.pitch > 0.25f) {
            // Higher voice: trim the boom, add a little brightness.
            bq_highpass(&f[0], r, 110 + p.pitch * 15, 0.7);
            bq_shelf(&f[1], r, 3000, fminf(3.0f, p.pitch * 0.3f), 1);
        }
        if (p.distortion > 0.01f) bq_lowpass(&f[2], r, 9000 - p.distortion * 4000, 0.7);

        bq_highpass(&v->ch[c].breathHp, r, 2500, 0.7);

        Biquad *t = v->ch[c].tone;
        for (int i = 0; i < 4; i++) t[i].on = 0;
        if (p.flavor == FLAVOR_ORANGE) {
            // Shape measured from an Annoying Orange clip: no bass, nasal honk ~1 kHz,
            // dip ~1.6 kHz, squeak ~2.5 kHz, dull above ~5 kHz.
            bq_highpass(&t[0], r, 300, 0.7);
            bq_peak(&t[1], r, 1000, 1.2, 6.0);
            bq_peak(&t[2], r, 1650, 1.5, -6.0);
            bq_peak(&t[3], r, 2500, 1.5, 4.0);
            bq_lowpass(&v->ch[c].f[2], r, 5500, 0.7);
        } else if (p.flavor == FLAVOR_DEMON) {
            bq_shelf(&t[0], r, 140, 6.0, 0);       // huge low end
            bq_peak(&t[1], r, 2500, 1.0, -3.0);
            bq_peak(&t[2], r, 600, 1.0, 2.0);       // grit
            bq_lowpass(&t[3], r, 6500, 0.7);
        } else if (p.flavor == FLAVOR_ALIEN) {
            bq_highpass(&t[0], r, 200, 0.7);
            bq_peak(&t[1], r, 3000, 1.2, 3.0);
        } else if (p.flavor == FLAVOR_GLITCH) {
            bq_highpass(&t[0], r, 90, 0.7);
        } else if (p.flavor == FLAVOR_MEGAPHONE) {
            bq_highpass(&t[0], r, 550, 0.9);
            bq_highpass(&t[1], r, 550, 0.9);
            bq_lowpass(&t[2], r, 3500, 0.9);
            bq_peak(&t[3], r, 1200, 1.2, 6.0);
        } else if (p.flavor == FLAVOR_UNDERWATER) {
            bq_lowpass(&t[0], r, 650, 1.1);
            bq_lowpass(&t[1], r, 900, 0.7);
            bq_peak(&t[2], r, 220, 0.8, 4.0);
        } else if (p.flavor == FLAVOR_WALKIE) {
            bq_highpass(&t[0], r, 450, 0.8);
            bq_highpass(&t[1], r, 450, 0.8);
            bq_lowpass(&t[2], r, 2800, 0.9);
            bq_peak(&t[3], r, 1600, 1.0, 5.0);
        } else if (p.flavor == FLAVOR_CAVE) {
            bq_highpass(&t[0], r, 90, 0.7);
            bq_lowpass(&t[1], r, 6000, 0.7);
        } else if (p.flavor == FLAVOR_PRINCESS) {
            // Sweet and airy: no boom, soft mids, gentle presence, sparkly top.
            bq_highpass(&t[0], r, 220, 0.7);
            bq_peak(&t[1], r, 700, 1.0, -2.0);
            bq_peak(&t[2], r, 3200, 1.0, 2.5);
            bq_shelf(&t[3], r, 8000, 5.0, 1);
        } else if (p.flavor == FLAVOR_MOMMY) {
            // Soft, warm female tone (matched to the reference clip): no chest boom, a little less
            // boxiness, gentle clarity, and a softened top end so it isn't harsh or tinny.
            bq_highpass(&t[0], r, 150, 0.7);
            bq_peak(&t[1], r, 320, 1.0, -1.5);
            bq_peak(&t[2], r, 2000, 0.9, 2.0);
            bq_shelf(&t[3], r, 6500, -3.0, 1);
        } else if (p.flavor == FLAVOR_TRANSLATE) {
            // Thin, clean "text to speech" tone.
            bq_highpass(&t[0], r, 180, 0.7);
            bq_peak(&t[1], r, 2600, 1.0, 3.0);
            bq_peak(&t[2], r, 500, 1.0, -2.0);
            bq_lowpass(&t[3], r, 6500, 0.7);
        }
    }
    if (p.flavor) { v->comp = 0.45f; v->gain = 1.35f; }
    if (p.flavor == FLAVOR_CAVE) { v->comp = 0.3f; v->gain = 1.0f; }
    if (p.flavor == FLAVOR_UNDERWATER) { v->comp = 0.3f; v->gain = 1.6f; }
    if (p.flavor == FLAVOR_WALKIE) { v->comp = 0.5f; v->gain = 1.3f; }
    if (p.flavor == FLAVOR_DEMON) { v->comp = 0.5f; v->gain = 1.3f; }
    if (p.flavor == FLAVOR_ALIEN) { v->comp = 0.4f; v->gain = 1.3f; }
    if (p.flavor == FLAVOR_GLITCH) { v->comp = 0.3f; v->gain = 1.1f; }
    if (p.flavor == FLAVOR_MEGAPHONE) { v->comp = 0.6f; v->gain = 1.2f; }
    if (p.flavor == FLAVOR_MOMMY) { v->comp = 0.5f; v->gain = 1.35f; } // even, close-up level
}

/** Whether this voice needs the pitch detector fed (voice_listen per sample, voice_analyze per buffer). */
static inline int voice_tracks_pitch(const Voice *v) {
    return v->p.flavor == FLAVOR_TRANSLATE || v->p.flavor == FLAVOR_MOMMY;
}

static inline float soft_clip(float x) {
    if (x > 1.5f) return 1.0f;
    if (x < -1.5f) return -1.0f;
    return x - (x * x * x) / 6.75f;
}

/**
 * Monotone: find the pitch of the latest audio and set the shift ratio so the voice lands on
 * one fixed note. Runs once per buffer. Uses autocorrelation on a 4x decimated copy.
 */
static void voice_analyze(Voice *v) {
    if (!voice_tracks_pitch(v)) return;
    enum { N = 512, DEC = 4 };
    static float d[N];
    float energy = 0;
    for (int i = 0; i < N; i++) {
        int idx = (v->histPos - (N - i) * DEC) & (HIST - 1);
        d[i] = v->hist[idx];
        energy += d[i] * d[i];
    }
    float rate = (float)v->rate / DEC;
    int lo = (int)(rate / 500), hi = (int)(rate / 70);
    if (hi > N / 2) hi = N / 2;
    if (energy / N < 1e-9f) { // silence: keep the last ratio
        if (v->p.flavor == FLAVOR_MOMMY && ++v->unvoicedRun >= 4)
            for (int c = 0; c < 2; c++) psola_set(&v->ch[c].psola, 0, 0, 1);
        return;
    }
    float best = 0; int bestLag = 0;
    for (int lag = lo; lag <= hi; lag++) {
        float sum = 0;
        for (int i = 0; i + lag < N; i++) sum += d[i] * d[i + lag];
        if (sum > best) { best = sum; bestLag = lag; }
    }
    // Mommy is less strict while you're mid-word, so voiced bits don't slip through at your real
    // pitch (a deep fragment between high ones is what makes it sound alien).
    float need = v->p.flavor == FLAVOR_MOMMY ? 0.3f : 0.45f;
    if (bestLag == 0 || best / energy < need) { // not clearly voiced
        if (v->p.flavor == FLAVOR_MOMMY) {
            // Keep shifting with the last pitch through short unclear bits (soft vowels, word edges);
            // only fall back to unshifted after about 80 ms without a clear pitch.
            if (++v->unvoicedRun >= 4) for (int c = 0; c < 2; c++) psola_set(&v->ch[c].psola, 0, 0, 1);
        }
        return;
    }
    // Parabolic interpolation around the best lag for a sub-sample period (matters after the 4x decimation).
    float lagF = (float)bestLag;
    if (bestLag > lo && bestLag < hi) {
        float a = 0, b = best, c = 0;
        for (int i = 0; i + bestLag - 1 < N; i++) a += d[i] * d[i + bestLag - 1];
        for (int i = 0; i + bestLag + 1 < N; i++) c += d[i] * d[i + bestLag + 1];
        float den = a - 2 * b + c;
        if (den < 0) lagF += 0.5f * (a - c) / den;
    }
    float f0 = rate / lagF;
    v->detected = f0;
    if (v->p.flavor == FLAVOR_MOMMY) {
        // Learn the speaker's own average pitch (slowly), then map it so that average lands on a
        // typical female pitch, with the ups and downs widened a little (MOMMY_LIVELY).
        float lg = log2f(f0);
        // Ignore octave mistakes (a reading almost an octave away from your usual pitch):
        // keep the last good settings for this block.
        // Only once the average is settled, so one bad first reading can't lock it in.
        if (v->avgCount >= 40 && fabsf(lg - v->avgLog) > 0.85f) return;
        // ...and sudden octave jumps from the last reading.
        if (v->avgCount && v->unvoicedRun < 3 && v->detected > 0 && fabsf(lg - log2f(v->lastGood)) > 0.75f) return;
        v->lastGood = f0;
        v->unvoicedRun = 0;
        v->avgLog = v->avgCount ? v->avgLog + (lg - v->avgLog) * (v->avgCount < 40 ? 0.15f : 0.03f) : lg;
        v->avgCount++;
        float outLog = log2f(MOMMY_TARGET_HZ) + (lg - v->avgLog) * MOMMY_LIVELY + v->p.pitch / 12.0f;
        float want = exp2f(outLog) / f0;
        if (want < 0.9f) want = 0.9f; else if (want > 2.3f) want = 2.3f;
        v->ratio += (want - v->ratio) * 0.35f;
        for (int c = 0; c < 2; c++) psola_set(&v->ch[c].psola, 1, (float)v->rate / f0, v->ratio);
        return;
    }
    float want = v->target / f0;
    if (want < 0.5f) want = 0.5f; else if (want > 2.0f) want = 2.0f;
    v->ratio += (want - v->ratio) * 0.6f;
}

static inline void voice_listen(Voice *v, float x) {
    v->hist[v->histPos] = x;
    v->histPos = (v->histPos + 1) & (HIST - 1);
}

static inline int voice_active(const Params *p) {
    return p->flavor != 0 || p->formant > 0.01f || p->breath > 0.005f || fabsf(p->pitch) > 0.05f || p->robot || p->distortion > 0.005f || fabsf(p->volume - 1.0f) > 0.01f;
}

static inline float voice_run(Voice *v, int c, float x) {
    Chan *ch = &v->ch[c & 1];
    float y = x;

    int mommy = v->p.flavor == FLAVOR_MOMMY;
    if (mommy) y = psola_run(&ch->psola, y);
    else if (fabsf(v->p.pitch) > 0.05f || voice_tracks_pitch(v)) y = ps_run(&ch->pitch, y, v->ratio);
    if (v->p.formant > 0.01f) {
        // The classic shifter scales the resonances by `ratio` too, so correct to the target.
        // PSOLA keeps them, so Mommy's warp is the target itself.
        float warp = mommy ? v->p.formant : v->p.formant / v->ratio;
        if (warp < 0.5f) warp = 0.5f; else if (warp > 2.0f) warp = 2.0f;
        y = fm_run(&ch->fm, y, warp);
    }
    for (int i = 0; i < 4; i++) y = bq_run(&ch->tone[i], y);
    if (v->p.flavor == FLAVOR_CAVE) y = cave_run(&ch->cave, y);
    else if (v->p.flavor == FLAVOR_UNDERWATER) y = uw_run(&ch->uw, y, v->rate);
    else if (v->p.flavor == FLAVOR_WALKIE) y = wt_run(&ch->wt, y, v->rate);
    else if (v->p.flavor == FLAVOR_DEMON) y = tanhf(y * 2.2f) * 0.7f;
    else if (v->p.flavor == FLAVOR_ALIEN) y = alien_run(&ch->alien, y, v->rate);
    else if (v->p.flavor == FLAVOR_GLITCH) y = glitch_run(&ch->glitch, y, v->rate);
    else if (v->p.flavor == FLAVOR_MEGAPHONE) y = tanhf(y * 7.0f) * 0.55f;
    if (v->p.breath > 0.005f) {
        // Airy noise that follows the loudness of the voice.
        float a = fabsf(y);
        ch->breathEnv += (a > ch->breathEnv ? 0.02f : 0.002f) * (a - ch->breathEnv);
        ch->seed = ch->seed * 1664525u + 1013904223u;
        float noise = ((float)(ch->seed >> 9) / 4194304.0f) - 1.0f;
        y += bq_run(&ch->breathHp, noise) * ch->breathEnv * v->p.breath * 0.9f;
    }
    if (v->p.flavor == FLAVOR_TRANSLATE) {
        // Hold each sample for 3 samples (48 kHz -> 16 kHz) for a slightly digital edge.
        if (ch->holdCount-- <= 0) { ch->held = y; ch->holdCount = 2; }
        y = ch->held * 0.6f + y * 0.4f;
    }
    y = bq_run(&ch->f[0], y);
    y = bq_run(&ch->f[1], y);

    if (v->comp > 0) {
        float a = fabsf(y);
        ch->env += (a > ch->env ? 0.01f : 0.0005f) * (a - ch->env);
        float over = ch->env - 0.25f;
        if (over > 0) y *= 1.0f / (1.0f + over * v->comp * 4.0f);
    }

    if (v->p.robot) {
        // Ring modulation at 70 Hz: the original robot test effect.
        y = y * (float)sin(ch->phase) * 1.4f;
        ch->phase += 2.0 * M_PI * 70.0 / v->rate;
        if (ch->phase > 2 * M_PI) ch->phase -= 2 * M_PI;
    }

    if (v->p.distortion > 0.005f) {
        y = tanhf(y * v->drive) / (1.0f + v->p.distortion * 0.8f);
        y = bq_run(&ch->f[2], y);
    }

    return soft_clip(y * v->gain * v->p.volume);
}
