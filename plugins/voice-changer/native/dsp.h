// Voice effects for the Voice Changer plugin.
#pragma once
#include <math.h>
#include <string.h>

#define VC_OFF 0
#define VC_ROBOT 1
#define VC_GIRL 2
#define VC_DEEP 3
#define VC_BABY 4
#define VC_MOMMY 5
#define VC_BAD 6
#define VC_COUNT 7

#define PS_MAX 4096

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

// ------------------------------------------------------------------ per-channel chain

typedef struct {
    Pitch pitch;
    Biquad f[4];
    float env;      // compressor envelope
    double phase;   // robot carrier
} Chan;

typedef struct {
    int effect;
    int rate;
    float ratio;
    float comp;     // compressor amount (0 = off)
    float gain;     // output gain
    Chan ch[2];
} Voice;

static void voice_setup(Voice *v, int effect, int rate) {
    memset(v, 0, sizeof(*v));
    v->effect = effect;
    v->rate = rate > 0 ? rate : 48000;
    v->ratio = 1.0f;
    v->gain = 1.0f;
    double r = v->rate;
    for (int c = 0; c < 2; c++) {
        Chan *ch = &v->ch[c];
        float win = (float)(r * 0.030); // ~30 ms grains
        ch->pitch.size = win > PS_MAX - 4 ? PS_MAX - 4 : win;
        Biquad *f = ch->f;
        switch (effect) {
            case VC_GIRL:
                v->ratio = 1.36f;  // about +5 semitones
                bq_highpass(&f[0], r, 160, 0.7);
                bq_peak(&f[1], r, 250, 1.0, -2.5);      // less chest
                bq_shelf(&f[2], r, 3200, 3.0, 1);       // brighter
                v->comp = 0.3f; v->gain = 1.25f;
                break;
            case VC_DEEP:
                v->ratio = 0.74f;  // about -5 semitones
                bq_shelf(&f[0], r, 160, 4.0, 0);        // more bass
                bq_peak(&f[1], r, 2500, 1.0, -2.0);
                bq_lowpass(&f[2], r, 7000, 0.7);
                v->comp = 0.4f; v->gain = 1.25f;
                break;
            case VC_BABY:
                v->ratio = 1.75f;  // about +9.5 semitones
                bq_highpass(&f[0], r, 260, 0.7);
                bq_shelf(&f[1], r, 3000, 2.0, 1);
                v->comp = 0.3f; v->gain = 1.25f;
                break;
            case VC_MOMMY:
                v->ratio = 1.22f;  // about +3.5 semitones, warm and soft
                bq_highpass(&f[0], r, 120, 0.7);
                bq_peak(&f[1], r, 450, 0.9, 2.0);       // warmth
                bq_peak(&f[2], r, 3500, 1.2, -2.0);     // softer edges
                bq_lowpass(&f[3], r, 8000, 0.7);
                v->comp = 0.5f; v->gain = 1.3f;
                break;
            case VC_BAD:
                v->ratio = 1.12f;  // about +2 semitones, smooth and polished
                bq_highpass(&f[0], r, 110, 0.7);
                bq_peak(&f[1], r, 320, 1.0, -1.5);      // clear the mud
                bq_peak(&f[2], r, 4500, 1.0, 3.0);      // presence
                bq_shelf(&f[3], r, 10000, 4.0, 1);      // breathy air
                v->comp = 0.6f; v->gain = 1.35f;
                break;
            default:
                break;
        }
    }
}

static inline float soft_clip(float x) {
    if (x > 1.5f) return 1.0f;
    if (x < -1.5f) return -1.0f;
    return x - (x * x * x) / 6.75f;
}

static inline float voice_run(Voice *v, int c, float x) {
    Chan *ch = &v->ch[c & 1];
    switch (v->effect) {
        case VC_OFF:
            return x;
        case VC_ROBOT: {
            // Ring modulation at 70 Hz, the original test effect.
            float y = x * (float)sin(ch->phase) * 1.4f;
            ch->phase += 2.0 * M_PI * 70.0 / v->rate;
            if (ch->phase > 2 * M_PI) ch->phase -= 2 * M_PI;
            return y > 1.f ? 1.f : (y < -1.f ? -1.f : y);
        }
        default: {
            float y = ps_run(&ch->pitch, x, v->ratio);
            for (int i = 0; i < 4; i++) y = bq_run(&ch->f[i], y);
            if (v->comp > 0) {
                float a = fabsf(y);
                ch->env += (a > ch->env ? 0.01f : 0.0005f) * (a - ch->env);
                float over = ch->env - 0.25f;
                if (over > 0) y *= 1.0f / (1.0f + over * v->comp * 4.0f);
            }
            return soft_clip(y * v->gain);
        }
    }
}
