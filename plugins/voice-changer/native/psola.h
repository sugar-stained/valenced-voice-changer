// PSOLA pitch shifter (pitch-synchronous overlap-add) for natural-sounding voice pitch changes.
//
// Speech is a train of glottal pulses, each followed by the ringing of the throat (the formants).
// PSOLA cuts the voice into two-period grains centred on those pulses and lays them back down closer
// together (higher pitch) or further apart (lower pitch). Each grain keeps its own ringing, so the
// pitch changes while the throat stays the same size. That avoids the "alien" sound of shifters
// that stretch the whole spectrum and then try to warp it back.
//
// Streaming, one sample in and one out, with a fixed latency of PSOLA_LATENCY samples. Plain C so it
// builds for Android and iOS alike.
#pragma once
#include <math.h>
#include <string.h>
#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

#define PSOLA_RING 8192            // power of two, > latency + 2 * longest period
#define PSOLA_MASK (PSOLA_RING - 1)
#define PSOLA_MARKS 32
#define PSOLA_MIN_HZ 70.0f
#define PSOLA_UNVOICED_MS 5.0f     // grain half-size used for breath and consonants
#define PSOLA_LOOKAHEAD_MS 22.0f   // the pitch detector looks ahead this much, so word starts get shifted too

typedef struct {
    float in[PSOLA_RING];
    float acc[PSOLA_RING];       // overlap-added output
    float wsum[PSOLA_RING];      // sum of windows laid on each output sample
    long n;                      // samples written so far
    long latency;
    long look;                   // lookahead in samples
    long nextMark;               // next analysis mark to place (input time)
    long marks[PSOLA_MARKS];     // committed analysis marks (pulse positions)
    float markT[PSOLA_MARKS];    // period at each mark
    int markCount, markHead;
    double synth;                // next synthesis mark (output time, same clock as input)
    float period;                // current input period in samples (voiced) or unvoiced grain size
    float ratio;                 // pitch ratio for voiced audio
    int voiced;
    int rate;
} Psola;

static void psola_reset(Psola *p, int rate) {
    memset(p, 0, sizeof(*p));
    p->rate = rate;
    float maxT = rate / PSOLA_MIN_HZ;
    p->look = (long)(rate * PSOLA_LOOKAHEAD_MS / 1000.0f);
    p->latency = (long)(2.4f * maxT) + 16 + p->look;
    p->period = rate * PSOLA_UNVOICED_MS / 1000.0f;
    p->ratio = 1.0f;
    p->nextMark = p->latency / 2;
    p->synth = (double)p->latency / 2;
}

/** Called once per block with the detector's verdict. periodSamples = rate / f0. */
static void psola_set(Psola *p, int voiced, float periodSamples, float ratio) {
    float maxT = p->rate / PSOLA_MIN_HZ;
    if (voiced && periodSamples > 8 && periodSamples < maxT) {
        p->voiced = 1;
        p->period = periodSamples;
        p->ratio = ratio;
    } else {
        p->voiced = 0;
        p->period = p->rate * PSOLA_UNVOICED_MS / 1000.0f;
        p->ratio = 1.0f;
    }
}

static inline float psola_in(const Psola *p, long i) { return p->in[i & PSOLA_MASK]; }

/**
 * Lays one Hann grain of half-width T onto output position s. The grain is a blend of the grains
 * around analysis marks a and b (weight wb for b), so consecutive output pulses change smoothly
 * instead of repeating one input pulse and then jumping to the next. That jump, repeated at your
 * real pitch, is what leaves a low "alien" buzz under a raised voice.
 */
static void psola_grain(Psola *p, long a, long b, float wb, double s, float T) {
    int half = (int)T;
    if (half < 4) return;
    long s0 = (long)floor(s);
    float frac = (float)(s - (double)s0);
    for (int k = -half; k <= half; k++) {
        float w = 0.5f + 0.5f * cosf((float)M_PI * (float)k / (float)(half + 1));
        // Sub-sample placement: read the source at k - frac so the grain lands exactly on s.
        float pos = (float)k - frac;
        long i0 = a + (long)floorf(pos);
        float f = pos - floorf(pos);
        float x = psola_in(p, i0) + (psola_in(p, i0 + 1) - psola_in(p, i0)) * f;
        if (wb > 0.001f) {
            long j0 = b + (long)floorf(pos);
            float xb = psola_in(p, j0) + (psola_in(p, j0 + 1) - psola_in(p, j0)) * f;
            x += (xb - x) * wb;
        }
        long o = (s0 + k) & PSOLA_MASK;
        p->acc[o] += x * w;
        p->wsum[o] += w;
    }
}

static inline float psola_run(Psola *p, float x) {
    long n = p->n;
    p->in[n & PSOLA_MASK] = x;
    // Clear the output slot that will be reused one ring later.
    p->acc[(n + PSOLA_RING / 2) & PSOLA_MASK] = 0;
    p->wsum[(n + PSOLA_RING / 2) & PSOLA_MASK] = 0;

    // 1. Commit analysis marks once enough input is in to snap them to the nearest pulse.
    float T = p->period;
    while (p->nextMark + (long)(1.4f * T) + p->look <= n) {
        long a = p->nextMark;
        if (p->voiced && p->markCount) {
            // Line this pulse up with the previous one: pick the spot within a quarter period whose
            // waveform best matches the previous mark's. Consistent alignment is what keeps PSOLA
            // smooth instead of rough.
            long prev = p->marks[(p->markHead + PSOLA_MARKS - 1) % PSOLA_MARKS];
            long r = (long)(T / 4), half = (long)(T / 2), best = a;
            float bv = -1e30f;
            for (long cand = a - r; cand <= a + r; cand++) {
                if (cand - prev < (long)(0.5f * T)) continue;
                float sum = 0;
                for (long k = -half; k <= half; k += 2) sum += psola_in(p, prev + k) * psola_in(p, cand + k);
                if (sum > bv) { bv = sum; best = cand; }
            }
            a = best;
        }
        p->marks[p->markHead] = a;
        p->markT[p->markHead] = T;
        p->markHead = (p->markHead + 1) % PSOLA_MARKS;
        if (p->markCount < PSOLA_MARKS) p->markCount++;
        p->nextMark = a + (long)(T + 0.5f);
    }

    // 2. Place synthesis grains up to the newest committed mark.
    if (p->markCount) {
        long newest = p->marks[(p->markHead + PSOLA_MARKS - 1) % PSOLA_MARKS];
        while (p->synth <= (double)newest) {
            // The two analysis marks around this synthesis position (or the nearest if it's past the
            // newest), blended by how far between them it falls.
            int ia = -1, ib = -1;
            for (int j = 0; j < p->markCount; j++) {
                int idx = (p->markHead + PSOLA_MARKS - 1 - j) % PSOLA_MARKS;
                if ((double)p->marks[idx] <= p->synth) { ia = idx; break; }
                ib = idx;
            }
            if (ia < 0) { ia = ib; ib = -1; }
            float wb = 0;
            if (ib >= 0 && p->voiced) {
                double span = (double)(p->marks[ib] - p->marks[ia]);
                if (span > 0) wb = (float)((p->synth - (double)p->marks[ia]) / span);
                if (wb < 0) wb = 0; else if (wb > 1) wb = 1;
            }
            int bi = (wb > 0.5f && ib >= 0) ? ib : ia;
            float Ta = p->markT[bi];
            // Don't write into output that has already been played.
            if (p->synth - Ta > (double)(n - p->latency))
                psola_grain(p, p->marks[ia], ib >= 0 ? p->marks[ib] : p->marks[ia], wb, p->synth, Ta);
            float step = p->voiced ? Ta / p->ratio : Ta;
            if (step < 8) step = 8;
            p->synth += step;
        }
    }

    // 3. Output, normalised by how many windows overlapped there.
    long o = (n - p->latency) & PSOLA_MASK;
    float w = p->wsum[o];
    float y = w > 0.25f ? p->acc[o] / w : p->acc[o];
    p->n = n + 1;
    return y;
}
