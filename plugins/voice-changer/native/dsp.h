// Voice effects for the Voice Changer plugin: pitch, robot, distortion, volume.
#pragma once
#include <math.h>
#include <string.h>

#define PS_MAX 4096

typedef struct {
    float pitch;      // semitones, -12..+12
    float distortion; // 0..1
    float volume;     // 0..2
    int robot;        // 0/1
} Params;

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
    float env;
    double phase;
} Chan;

typedef struct {
    Params p;
    int rate;
    int ready;
    float ratio;
    float comp;
    float gain;
    float drive;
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
        }
    }
    v->p = p;
    v->ratio = powf(2.0f, p.pitch / 12.0f);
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
    }
}

static inline float soft_clip(float x) {
    if (x > 1.5f) return 1.0f;
    if (x < -1.5f) return -1.0f;
    return x - (x * x * x) / 6.75f;
}

static inline int voice_active(const Params *p) {
    return fabsf(p->pitch) > 0.05f || p->robot || p->distortion > 0.005f || fabsf(p->volume - 1.0f) > 0.01f;
}

static inline float voice_run(Voice *v, int c, float x) {
    Chan *ch = &v->ch[c & 1];
    float y = x;

    if (fabsf(v->p.pitch) > 0.05f) y = ps_run(&ch->pitch, y, v->ratio);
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
