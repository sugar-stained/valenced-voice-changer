// Space and radio effects: Cave, Underwater, Walkie-talkie.
#pragma once
#include <math.h>
#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif
#include <string.h>

#define FLAVOR_CAVE 5
#define FLAVOR_UNDERWATER 6
#define FLAVOR_WALKIE 7

// ------------------------------------------------------------------ Cave: Schroeder reverb + echo

#define CAVE_COMB 4
#define CAVE_COMB_MAX 4096
#define CAVE_AP 2
#define CAVE_AP_MAX 1024
#define CAVE_ECHO_MAX 16384

typedef struct {
    float comb[CAVE_COMB][CAVE_COMB_MAX];
    int combLen[CAVE_COMB], combPos[CAVE_COMB];
    float combLp[CAVE_COMB];
    float ap[CAVE_AP][CAVE_AP_MAX];
    int apLen[CAVE_AP], apPos[CAVE_AP];
    float echo[CAVE_ECHO_MAX];
    int echoLen, echoPos;
} Cave;

static void cave_setup(Cave *c, int rate) {
    memset(c, 0, sizeof(*c));
    const float combMs[CAVE_COMB] = { 29.7f, 37.1f, 41.1f, 43.7f };
    const float apMs[CAVE_AP] = { 5.0f, 1.7f };
    float scale = rate / 1000.0f;
    for (int i = 0; i < CAVE_COMB; i++) {
        int n = (int)(combMs[i] * scale * 1.6f); // stretched for a bigger room
        c->combLen[i] = n < CAVE_COMB_MAX ? n : CAVE_COMB_MAX - 1;
    }
    for (int i = 0; i < CAVE_AP; i++) {
        int n = (int)(apMs[i] * scale);
        c->apLen[i] = n < CAVE_AP_MAX ? n : CAVE_AP_MAX - 1;
    }
    int e = (int)(rate * 0.22f);
    c->echoLen = e < CAVE_ECHO_MAX ? e : CAVE_ECHO_MAX - 1;
}

static inline float cave_run(Cave *c, float x) {
    float wet = 0;
    for (int i = 0; i < CAVE_COMB; i++) {
        float *b = c->comb[i];
        float y = b[c->combPos[i]];
        c->combLp[i] = y * 0.6f + c->combLp[i] * 0.4f; // darker, rocky tail
        b[c->combPos[i]] = x + c->combLp[i] * 0.84f;
        if (++c->combPos[i] >= c->combLen[i]) c->combPos[i] = 0;
        wet += y;
    }
    wet *= 0.25f;
    for (int i = 0; i < CAVE_AP; i++) {
        float *b = c->ap[i];
        float d = b[c->apPos[i]];
        float y = -wet * 0.7f + d;
        b[c->apPos[i]] = wet + d * 0.7f;
        if (++c->apPos[i] >= c->apLen[i]) c->apPos[i] = 0;
        wet = y;
    }
    float e = c->echo[c->echoPos];
    c->echo[c->echoPos] = x + e * 0.38f;
    if (++c->echoPos >= c->echoLen) c->echoPos = 0;
    return x * 0.75f + wet * 0.65f + e * 0.45f;
}

// ------------------------------------------------------------------ Underwater: muffle, wobble, bubbles

#define UW_DELAY 2048

typedef struct {
    float delay[UW_DELAY];
    int pos;
    double lfo;
    float env;
    // bubble voice
    double bPhase;
    float bFreq, bAmp, bDecay;
    unsigned int seed;
} Underwater;

static void uw_setup(Underwater *u) { memset(u, 0, sizeof(*u)); u->seed = 98765u; }

static inline float uw_rand(Underwater *u) {
    u->seed = u->seed * 1664525u + 1013904223u;
    return (float)(u->seed >> 8) / 16777216.0f;
}

static inline float uw_run(Underwater *u, float x, int rate) {
    // Slow pitch wobble through a modulated delay (about 2.5 Hz, +-1.5 ms).
    u->delay[u->pos] = x;
    u->lfo += 2.0 * M_PI * 2.5 / rate;
    if (u->lfo > 2 * M_PI) u->lfo -= 2 * M_PI;
    float d = (0.004f + 0.0015f * (float)sin(u->lfo)) * rate;
    float rp = (float)u->pos - d;
    while (rp < 0) rp += UW_DELAY;
    int i0 = (int)rp; float fr = rp - (float)i0;
    float y = u->delay[i0 % UW_DELAY] * (1 - fr) + u->delay[(i0 + 1) % UW_DELAY] * fr;
    u->pos = (u->pos + 1) % UW_DELAY;

    // Bubbles: little rising blips, more of them while you're talking.
    float a = fabsf(x);
    u->env += (a > u->env ? 0.01f : 0.0005f) * (a - u->env);
    if (u->bAmp < 0.001f && uw_rand(u) < (0.4f + u->env * 30.0f) / rate) {
        u->bFreq = 350.0f + uw_rand(u) * 500.0f;
        u->bAmp = 0.05f + uw_rand(u) * 0.05f;
        u->bDecay = expf(-1.0f / (0.035f * rate));
    }
    float bubble = 0;
    if (u->bAmp > 0.001f) {
        u->bPhase += 2.0 * M_PI * u->bFreq / rate;
        u->bFreq *= 1.0f + 20.0f / rate; // rising chirp, about double over the blip
        bubble = (float)sin(u->bPhase) * u->bAmp;
        u->bAmp *= u->bDecay;
    }
    return y + bubble;
}

// ------------------------------------------------------------------ Walkie-talkie: radio band, hiss, roger beep + squelch

typedef struct {
    float env;
    int talking;     // were we talking
    int quietSamples;
    int tail;        // samples left in the end-of-transmission sound
    int tailLen;
    double beepPhase;
    unsigned int seed;
    float held; int hold;
} Walkie;

static void wt_setup(Walkie *w) { memset(w, 0, sizeof(*w)); w->seed = 4242u; }

static inline float wt_noise(Walkie *w) {
    w->seed = w->seed * 1664525u + 1013904223u;
    return ((float)(w->seed >> 9) / 4194304.0f) - 1.0f;
}

/** x has already been band-limited by the caller's filters. */
static inline float wt_run(Walkie *w, float x, int rate) {
    // Crunch: drive and a lower effective sample rate.
    float y = tanhf(x * 4.0f) * 0.5f;
    if (w->hold-- <= 0) { w->held = y; w->hold = rate / 8000 - 1; }
    y = w->held;

    float a = fabsf(x);
    w->env += (a > w->env ? 0.02f : 0.0008f) * (a - w->env);
    int loud = w->env > 0.02f;
    if (loud) { w->talking = 1; w->quietSamples = 0; w->tail = 0; }
    else if (w->talking && ++w->quietSamples > rate / 4) {
        // You stopped talking: roger beep (80 ms) then a squelch burst (160 ms).
        w->talking = 0;
        w->tailLen = (int)(rate * 0.24f);
        w->tail = w->tailLen;
    }
    if (w->talking) y += wt_noise(w) * 0.025f; // open-channel hiss
    if (w->tail > 0) {
        int t = w->tailLen - w->tail;
        int beep = (int)(rate * 0.08f);
        if (t < beep) {
            w->beepPhase += 2.0 * M_PI * 1400.0 / rate;
            y += (float)sin(w->beepPhase) * 0.18f;
        } else {
            float k = (float)w->tail / (float)(w->tailLen - beep);
            y += wt_noise(w) * 0.22f * k;
        }
        w->tail--;
    }
    return y;
}

// ------------------------------------------------------------------ Demon, Alien, Glitch, Megaphone

#define FLAVOR_DEMON 8
#define FLAVOR_ALIEN 9
#define FLAVOR_GLITCH 10
#define FLAVOR_MEGAPHONE 11

/** Alien: metallic ring mod at a high carrier, blended with a fast warble. */
typedef struct { double phase, lfo; float delay[1024]; int pos; } Alien;

static inline float alien_run(Alien *a, float x, int rate) {
    a->delay[a->pos] = x;
    a->lfo += 2.0 * M_PI * 7.0 / rate;
    if (a->lfo > 2 * M_PI) a->lfo -= 2 * M_PI;
    float d = (0.003f + 0.0012f * (float)sin(a->lfo)) * rate;
    float rp = (float)a->pos - d;
    while (rp < 0) rp += 1024;
    int i0 = (int)rp; float fr = rp - (float)i0;
    float w = a->delay[i0 & 1023] * (1 - fr) + a->delay[(i0 + 1) & 1023] * fr;
    a->pos = (a->pos + 1) & 1023;
    a->phase += 2.0 * M_PI * 430.0 / rate;
    if (a->phase > 2 * M_PI) a->phase -= 2 * M_PI;
    return w * 0.55f + w * (float)sin(a->phase) * 0.75f;
}

/** Glitch: every so often, repeat a short chunk a few times or crush it, like a lagging call. */
#define GL_BUF 32768
typedef struct {
    float buf[GL_BUF];
    int w;
    int mode;         // 0 = pass, 1 = stutter, 2 = crush
    int left;         // samples left in this glitch
    int loopStart, loopLen, loopPos;
    float held; int hold, holdLen;
    unsigned int seed;
} Glitch;

static inline float gl_rand(Glitch *g) {
    g->seed = g->seed * 1664525u + 1013904223u;
    return (float)(g->seed >> 8) / 16777216.0f;
}

static inline float glitch_run(Glitch *g, float x, int rate) {
    if (g->seed == 0) g->seed = 31337u;
    g->buf[g->w] = x;
    g->w = (g->w + 1) & (GL_BUF - 1);
    if (g->left <= 0) {
        g->mode = 0;
        // About 1.5 glitches per second.
        if (gl_rand(g) < 1.5f / rate) {
            if (gl_rand(g) < 0.6f) {
                g->mode = 1;
                g->loopLen = (int)(rate * (0.04f + gl_rand(g) * 0.08f));
                if (g->loopLen > GL_BUF / 2) g->loopLen = GL_BUF / 2;
                g->loopStart = (g->w - g->loopLen) & (GL_BUF - 1);
                g->loopPos = 0;
                g->left = g->loopLen * (2 + (int)(gl_rand(g) * 3));
            } else {
                g->mode = 2;
                g->holdLen = 4 + (int)(gl_rand(g) * 12);
                g->left = (int)(rate * (0.08f + gl_rand(g) * 0.15f));
            }
        }
    }
    if (g->mode == 0) return x;
    g->left--;
    if (g->mode == 1) {
        float y = g->buf[(g->loopStart + g->loopPos) & (GL_BUF - 1)];
        if (++g->loopPos >= g->loopLen) g->loopPos = 0;
        return y;
    }
    if (g->hold-- <= 0) { g->held = floorf(x * 12.0f) / 12.0f; g->hold = g->holdLen; }
    return g->held;
}
