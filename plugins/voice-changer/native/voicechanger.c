// Voice Changer native part.
//
// Discord records the mic through OpenSL ES. OpenSL objects are reached through tables of
// function pointers (vtables) that libOpenSLES shares between every object of a kind.
// We patch those tables so that, for audio *recorders* only, we see each filled mic buffer
// right before Discord's own callback reads it, and change the audio in place.
//
// Chain: Engine.CreateAudioRecorder -> remember recorder + its PCM format
//        Object.GetInterface(recorder, ANDROIDSIMPLEBUFFERQUEUE) -> patch the buffer queue vtable
//        BufferQueue.Enqueue -> remember which buffers are queued (FIFO)
//        BufferQueue.RegisterCallback -> wrap Discord's callback with ours
//        our callback -> pop oldest buffer (now full of mic audio), process it, call Discord's

#include <jni.h>
#include <SLES/OpenSLES.h>
#include <SLES/OpenSLES_Android.h>
#include <android/log.h>
#include <math.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdio.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>

#include "dsp.h"

#define TAG "VoiceChangerNative"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)

#define MAX_RECORDERS 8
#define MAX_QUEUED 16

typedef struct {
    SLObjectItf object;
    SLAndroidSimpleBufferQueueItf queue;
    int channels;
    int rate;
    int bits;
    int isFloat;
    slAndroidSimpleBufferQueueCallback appCallback;
    void *appContext;
    const void *buffers[MAX_QUEUED];
    SLuint32 sizes[MAX_QUEUED];
    int head, count;
    Voice voice;
    int version;
    int used;
} Recorder;

static Recorder g_rec[MAX_RECORDERS];
static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;

static atomic_int g_created = 0;
static atomic_int g_queues = 0;
static atomic_long g_buffers = 0;
static Params g_params = {0.f, 0.f, 1.f, 0, 0, 0.f, 0.f};
static atomic_int g_version = 1;
static char g_format[96] = "none";
static char g_installError[160] = "";
static int g_installed = 0;

// Original function pointers.
static SLresult (*orig_CreateAudioRecorder)(SLEngineItf, SLObjectItf *, SLDataSource *, SLDataSink *,
                                            SLuint32, const SLInterfaceID *, const SLboolean *);
static SLresult (*orig_GetInterface)(SLObjectItf, const SLInterfaceID, void *);
static void (*orig_Destroy)(SLObjectItf);
static SLresult (*orig_Enqueue)(SLAndroidSimpleBufferQueueItf, const void *, SLuint32);
static SLresult (*orig_Clear)(SLAndroidSimpleBufferQueueItf);
static SLresult (*orig_RegisterCallback)(SLAndroidSimpleBufferQueueItf, slAndroidSimpleBufferQueueCallback, void *);
static struct SLAndroidSimpleBufferQueueItf_ *g_bqVtable = NULL;

static int make_writable(void *addr, size_t len) {
    long page = sysconf(_SC_PAGESIZE);
    uintptr_t start = (uintptr_t)addr & ~(uintptr_t)(page - 1);
    uintptr_t end = ((uintptr_t)addr + len + page - 1) & ~(uintptr_t)(page - 1);
    return mprotect((void *)start, end - start, PROT_READ | PROT_WRITE);
}

static Recorder *find_by_object(SLObjectItf obj) {
    for (int i = 0; i < MAX_RECORDERS; i++)
        if (g_rec[i].used && g_rec[i].object == obj) return &g_rec[i];
    return NULL;
}

static Recorder *find_by_queue(SLAndroidSimpleBufferQueueItf q) {
    for (int i = 0; i < MAX_RECORDERS; i++)
        if (g_rec[i].used && g_rec[i].queue == q) return &g_rec[i];
    return NULL;
}

// ---------------------------------------------------------------- effect

// ---------------------------------------------------------------- AI voice: capture + replace
// In AI mode the real mic is captured for Kotlin (speech -> text -> AI voice) and the call hears
// only audio that Kotlin injects. Both rings are single-producer, single-consumer.

#define CAP_SIZE (1 << 18)
#define INJ_SIZE (1 << 20)
static float g_cap[CAP_SIZE];
static atomic_uint g_capW = 0, g_capR = 0;
static float g_inj[INJ_SIZE];
static atomic_uint g_injW = 0, g_injR = 0;
static atomic_int g_aiRate = 48000;

static void ai_process(Recorder *r, void *buf, SLuint32 size) {
    int ch = r->channels > 0 ? r->channels : 1;
    int isF = r->isFloat && r->bits == 32;
    SLuint32 n = isF ? size / 4 : size / 2;
    atomic_store(&g_aiRate, r->rate > 0 ? r->rate : 48000);
    unsigned cw = atomic_load(&g_capW), ir = atomic_load(&g_injR), iw = atomic_load(&g_injW);
    for (SLuint32 i = 0; i < n; i += ch) {
        float x = isF ? ((float *)buf)[i] : ((int16_t *)buf)[i] / 32768.f;
        g_cap[cw & (CAP_SIZE - 1)] = x;
        cw++;
        float y = 0.f;
        if (ir != iw) { y = g_inj[ir & (INJ_SIZE - 1)]; ir++; }
        for (int c = 0; c < ch && i + c < n; c++) {
            if (isF) ((float *)buf)[i + c] = y;
            else ((int16_t *)buf)[i + c] = (int16_t)(y * 32767.f);
        }
    }
    atomic_store(&g_capW, cw);
    // If Kotlin stopped reading, keep only the newest audio.
    if (cw - atomic_load(&g_capR) > CAP_SIZE) atomic_store(&g_capR, cw - CAP_SIZE);
    atomic_store(&g_injR, ir);
}

// ---------------------------------------------------------------- Hear yourself: processed audio for Kotlin to play
#define MON_SIZE (1 << 16)
static float g_mon[MON_SIZE];
static atomic_uint g_monW = 0, g_monR = 0;
static atomic_int g_monOn = 0;

static void monitor_push(Recorder *r, void *buf, SLuint32 size) {
    if (!atomic_load(&g_monOn)) return;
    atomic_store(&g_aiRate, r->rate > 0 ? r->rate : 48000);
    int ch = r->channels > 0 ? r->channels : 1;
    int isF = r->isFloat && r->bits == 32;
    SLuint32 n = isF ? size / 4 : size / 2;
    unsigned w = atomic_load(&g_monW);
    for (SLuint32 i = 0; i < n; i += ch) {
        g_mon[w & (MON_SIZE - 1)] = isF ? ((float *)buf)[i] : ((int16_t *)buf)[i] / 32768.f;
        w++;
    }
    atomic_store(&g_monW, w);
}

// ---------------------------------------------------------------- Play into call: music mixed into the mic
#define MUS_SIZE (1 << 18)
static float g_mus[MUS_SIZE];
static atomic_uint g_musW = 0, g_musR = 0;
static atomic_int g_musVol = 600; // per mille

static void music_mix(Recorder *r, void *buf, SLuint32 size) {
    atomic_store(&g_aiRate, r->rate > 0 ? r->rate : 48000);
    unsigned rd = atomic_load(&g_musR), w = atomic_load(&g_musW);
    if (rd == w) return;
    float vol = atomic_load(&g_musVol) / 1000.f;
    int ch = r->channels > 0 ? r->channels : 1;
    int isF = r->isFloat && r->bits == 32;
    SLuint32 n = isF ? size / 4 : size / 2;
    for (SLuint32 i = 0; i < n && rd != w; i += ch) {
        float m = g_mus[rd & (MUS_SIZE - 1)] * vol;
        rd++;
        for (int c = 0; c < ch && i + c < n; c++) {
            if (isF) {
                float v = ((float *)buf)[i + c] + m;
                ((float *)buf)[i + c] = v > 1.f ? 1.f : (v < -1.f ? -1.f : v);
            } else {
                float v = ((int16_t *)buf)[i + c] / 32768.f + m;
                if (v > 1.f) v = 1.f; else if (v < -1.f) v = -1.f;
                ((int16_t *)buf)[i + c] = (int16_t)(v * 32767.f);
            }
        }
    }
    atomic_store(&g_musR, rd);
}

static void process_inner(Recorder *r, void *buf, SLuint32 size);

static void process(Recorder *r, void *buf, SLuint32 size) {
    process_inner(r, buf, size);
    if (buf && size) {
        music_mix(r, buf, size);
        monitor_push(r, buf, size);
    }
}

static void process_inner(Recorder *r, void *buf, SLuint32 size) {
    if (buf == NULL || size == 0) return;
    int ver = atomic_load(&g_version);
    if (ver != r->version || !r->voice.ready) {
        pthread_mutex_lock(&g_lock);
        Params p = g_params;
        pthread_mutex_unlock(&g_lock);
        voice_configure(&r->voice, p, r->rate);
        r->version = ver;
    }
    if (r->voice.p.flavor == FLAVOR_AI) { ai_process(r, buf, size); return; }
    if (!voice_active(&r->voice.p)) return;
    int ch = r->channels > 0 ? r->channels : 1;

    if (r->voice.p.flavor == FLAVOR_TRANSLATE) {
        // Feed channel 0 to the pitch detector, then pick this buffer's shift ratio.
        if (r->isFloat && r->bits == 32) {
            float *s = (float *)buf;
            for (SLuint32 i = 0; i < size / 4; i += ch) voice_listen(&r->voice, s[i]);
        } else if (r->bits == 16) {
            int16_t *s = (int16_t *)buf;
            for (SLuint32 i = 0; i < size / 2; i += ch) voice_listen(&r->voice, s[i] / 32768.f);
        }
        voice_analyze(&r->voice);
    }

    if (r->isFloat && r->bits == 32) {
        float *s = (float *)buf;
        SLuint32 n = size / 4;
        for (SLuint32 i = 0; i < n; i++) s[i] = voice_run(&r->voice, (int)(i % ch), s[i]);
    } else if (r->bits == 16) {
        int16_t *s = (int16_t *)buf;
        SLuint32 n = size / 2;
        for (SLuint32 i = 0; i < n; i++) {
            float v = voice_run(&r->voice, (int)(i % ch), s[i] / 32768.f);
            if (v > 1.f) v = 1.f; else if (v < -1.f) v = -1.f;
            s[i] = (int16_t)(v * 32767.f);
        }
    }
}

// ---------------------------------------------------------------- buffer queue hooks

static void our_callback(SLAndroidSimpleBufferQueueItf q, void *ctx) {
    Recorder *r = (Recorder *)ctx;
    const void *buf = NULL;
    SLuint32 size = 0;
    pthread_mutex_lock(&g_lock);
    if (r->count > 0) {
        buf = r->buffers[r->head];
        size = r->sizes[r->head];
        r->head = (r->head + 1) % MAX_QUEUED;
        r->count--;
    }
    slAndroidSimpleBufferQueueCallback cb = r->appCallback;
    void *appCtx = r->appContext;
    pthread_mutex_unlock(&g_lock);

    if (buf) {
        process(r, (void *)buf, size);
        atomic_fetch_add(&g_buffers, 1);
    }
    if (cb) cb(q, appCtx);
}

static SLresult hook_Enqueue(SLAndroidSimpleBufferQueueItf self, const void *buf, SLuint32 size) {
    pthread_mutex_lock(&g_lock);
    Recorder *r = find_by_queue(self);
    if (r && r->count < MAX_QUEUED) {
        int tail = (r->head + r->count) % MAX_QUEUED;
        r->buffers[tail] = buf;
        r->sizes[tail] = size;
        r->count++;
    }
    pthread_mutex_unlock(&g_lock);
    SLresult res = orig_Enqueue(self, buf, size);
    if (res != SL_RESULT_SUCCESS && r) {
        // Undo the bookkeeping if OpenSL rejected the buffer.
        pthread_mutex_lock(&g_lock);
        if (r->count > 0) r->count--;
        pthread_mutex_unlock(&g_lock);
    }
    return res;
}

static SLresult hook_Clear(SLAndroidSimpleBufferQueueItf self) {
    pthread_mutex_lock(&g_lock);
    Recorder *r = find_by_queue(self);
    if (r) { r->head = 0; r->count = 0; }
    pthread_mutex_unlock(&g_lock);
    return orig_Clear(self);
}

static SLresult hook_RegisterCallback(SLAndroidSimpleBufferQueueItf self, slAndroidSimpleBufferQueueCallback cb, void *ctx) {
    pthread_mutex_lock(&g_lock);
    Recorder *r = find_by_queue(self);
    if (r) { r->appCallback = cb; r->appContext = ctx; }
    pthread_mutex_unlock(&g_lock);
    if (r && cb) return orig_RegisterCallback(self, our_callback, r);
    return orig_RegisterCallback(self, cb, ctx);
}

static void patch_queue_vtable(SLAndroidSimpleBufferQueueItf q) {
    struct SLAndroidSimpleBufferQueueItf_ *vt = (struct SLAndroidSimpleBufferQueueItf_ *)*q;
    if (vt == g_bqVtable) return;
    if (g_bqVtable != NULL) { LOGI("second buffer queue vtable seen, not patched"); return; }
    if (make_writable(vt, sizeof(*vt)) != 0) { LOGI("mprotect bq vtable failed"); return; }
    orig_Enqueue = vt->Enqueue;
    orig_Clear = vt->Clear;
    orig_RegisterCallback = vt->RegisterCallback;
    vt->Enqueue = hook_Enqueue;
    vt->Clear = hook_Clear;
    vt->RegisterCallback = hook_RegisterCallback;
    g_bqVtable = vt;
    LOGI("buffer queue vtable patched");
}

// ---------------------------------------------------------------- object / engine hooks

static SLresult hook_GetInterface(SLObjectItf self, const SLInterfaceID iid, void *pInterface) {
    SLresult res = orig_GetInterface(self, iid, pInterface);
    if (res != SL_RESULT_SUCCESS || pInterface == NULL) return res;
    if (iid == NULL) return res;
    if (iid != SL_IID_ANDROIDSIMPLEBUFFERQUEUE &&
        memcmp(iid, SL_IID_ANDROIDSIMPLEBUFFERQUEUE, sizeof(struct SLInterfaceID_)) != 0) return res;

    pthread_mutex_lock(&g_lock);
    Recorder *r = find_by_object(self);
    if (r) {
        SLAndroidSimpleBufferQueueItf q = *(SLAndroidSimpleBufferQueueItf *)pInterface;
        r->queue = q;
        patch_queue_vtable(q);
        atomic_fetch_add(&g_queues, 1);
    }
    pthread_mutex_unlock(&g_lock);
    return res;
}

static void hook_Destroy(SLObjectItf self) {
    pthread_mutex_lock(&g_lock);
    Recorder *r = find_by_object(self);
    if (r) memset(r, 0, sizeof(*r));
    pthread_mutex_unlock(&g_lock);
    orig_Destroy(self);
}

static SLresult hook_CreateAudioRecorder(SLEngineItf self, SLObjectItf *pRecorder, SLDataSource *src, SLDataSink *sink,
                                         SLuint32 n, const SLInterfaceID *ids, const SLboolean *req) {
    SLresult res = orig_CreateAudioRecorder(self, pRecorder, src, sink, n, ids, req);
    if (res != SL_RESULT_SUCCESS || pRecorder == NULL || *pRecorder == NULL) return res;
    atomic_fetch_add(&g_created, 1);

    int channels = 1, rate = 48000, bits = 16, isFloat = 0;
    if (sink && sink->pFormat) {
        SLuint32 type = *(SLuint32 *)sink->pFormat;
        if (type == SL_DATAFORMAT_PCM) {
            SLDataFormat_PCM *f = (SLDataFormat_PCM *)sink->pFormat;
            channels = (int)f->numChannels; rate = (int)(f->samplesPerSec / 1000); bits = (int)f->bitsPerSample;
        } else if (type == SL_ANDROID_DATAFORMAT_PCM_EX) {
            SLAndroidDataFormat_PCM_EX *f = (SLAndroidDataFormat_PCM_EX *)sink->pFormat;
            channels = (int)f->numChannels; rate = (int)(f->sampleRate / 1000); bits = (int)f->bitsPerSample;
            isFloat = f->representation == SL_ANDROID_PCM_REPRESENTATION_FLOAT;
        }
    }

    pthread_mutex_lock(&g_lock);
    for (int i = 0; i < MAX_RECORDERS; i++) {
        if (!g_rec[i].used) {
            memset(&g_rec[i], 0, sizeof(Recorder));
            g_rec[i].used = 1;
            g_rec[i].object = *pRecorder;
            g_rec[i].channels = channels;
            g_rec[i].rate = rate;
            g_rec[i].bits = bits;
            g_rec[i].isFloat = isFloat;
            break;
        }
    }
    snprintf(g_format, sizeof(g_format), "%dHz x%d %dbit%s", rate, channels, bits, isFloat ? " float" : "");
    pthread_mutex_unlock(&g_lock);
    LOGI("recorder created: %s", g_format);
    return res;
}

static const char *install(void) {
    if (g_installed) return "already installed";
    SLObjectItf engineObj = NULL;
    SLresult res = slCreateEngine(&engineObj, 0, NULL, 0, NULL, NULL);
    if (res != SL_RESULT_SUCCESS) {
        snprintf(g_installError, sizeof(g_installError), "slCreateEngine failed (%u)", (unsigned)res);
        return g_installError;
    }
    (*engineObj)->Realize(engineObj, SL_BOOLEAN_FALSE);
    SLEngineItf engine = NULL;
    res = (*engineObj)->GetInterface(engineObj, SL_IID_ENGINE, &engine);
    if (res != SL_RESULT_SUCCESS || engine == NULL) {
        (*engineObj)->Destroy(engineObj);
        snprintf(g_installError, sizeof(g_installError), "GetInterface(ENGINE) failed (%u)", (unsigned)res);
        return g_installError;
    }

    struct SLObjectItf_ *objVt = (struct SLObjectItf_ *)*engineObj;
    struct SLEngineItf_ *engVt = (struct SLEngineItf_ *)*engine;
    void (*destroyOwn)(SLObjectItf) = objVt->Destroy;

    if (make_writable(objVt, sizeof(*objVt)) != 0 || make_writable(engVt, sizeof(*engVt)) != 0) {
        destroyOwn(engineObj);
        snprintf(g_installError, sizeof(g_installError), "mprotect failed");
        return g_installError;
    }
    orig_GetInterface = objVt->GetInterface;
    orig_Destroy = objVt->Destroy;
    orig_CreateAudioRecorder = engVt->CreateAudioRecorder;
    objVt->GetInterface = hook_GetInterface;
    objVt->Destroy = hook_Destroy;
    engVt->CreateAudioRecorder = hook_CreateAudioRecorder;

    // Our temporary engine is no longer needed; the patched tables stay.
    destroyOwn(engineObj);
    g_installed = 1;
    LOGI("OpenSL hooks installed");
    return "ok";
}

// ---------------------------------------------------------------- JNI

JNIEXPORT jstring JNICALL Java_app_jaxman_voicechanger_Native_install(JNIEnv *env, jclass cls) {
    (void)cls;
    return (*env)->NewStringUTF(env, install());
}

JNIEXPORT jstring JNICALL Java_app_jaxman_voicechanger_Native_status(JNIEnv *env, jclass cls) {
    (void)cls;
    char out[256];
    snprintf(out, sizeof(out), "installed %s, OpenSL recorders %d, queues %d, buffers changed %ld, format %s",
             g_installed ? "yes" : "no", atomic_load(&g_created), atomic_load(&g_queues),
             (long)atomic_load(&g_buffers), g_format);
    return (*env)->NewStringUTF(env, out);
}

JNIEXPORT jint JNICALL Java_app_jaxman_voicechanger_Native_recorders(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    return atomic_load(&g_created);
}

JNIEXPORT void JNICALL Java_app_jaxman_voicechanger_Native_setParams(JNIEnv *env, jclass cls, jfloat pitch,
                                                                      jfloat distortion, jfloat volume, jboolean robot,
                                                                      jint flavor, jfloat formant, jfloat breath) {
    (void)env; (void)cls;
    Params p;
    p.pitch = pitch < -12 ? -12 : (pitch > 12 ? 12 : pitch);
    p.distortion = distortion < 0 ? 0 : (distortion > 1 ? 1 : distortion);
    p.volume = volume < 0 ? 0 : (volume > 2 ? 2 : volume);
    p.robot = robot ? 1 : 0;
    p.flavor = (flavor >= FLAVOR_ORANGE && flavor <= FLAVOR_MEGAPHONE) ? flavor : 0;
    p.formant = formant <= 0.01f ? 0.f : (formant < 0.5f ? 0.5f : (formant > 2.0f ? 2.0f : formant));
    p.breath = breath < 0 ? 0 : (breath > 1 ? 1 : breath);
    pthread_mutex_lock(&g_lock);
    g_params = p;
    pthread_mutex_unlock(&g_lock);
    atomic_fetch_add(&g_version, 1);
}

// ---------------------------------------------------------------- Java AudioRecord path
// Used if Discord records something (like voice messages) through Android's Java recorder.

static Voice g_javaVoice;
static int g_javaVersion = 0;
static pthread_mutex_t g_javaLock = PTHREAD_MUTEX_INITIALIZER;
static atomic_long g_javaBuffers = 0;

static int java_prepare(int rate);
static int java_prepare(int rate) {
    int ver = atomic_load(&g_version);
    if (ver != g_javaVersion || !g_javaVoice.ready || g_javaVoice.rate != rate) {
        pthread_mutex_lock(&g_lock);
        Params p = g_params;
        pthread_mutex_unlock(&g_lock);
        voice_configure(&g_javaVoice, p, rate);
        g_javaVersion = ver;
    }
    if (g_javaVoice.p.flavor == FLAVOR_AI) return 0; // AI voice is for calls only
    return voice_active(&g_javaVoice.p);
}

static void java_run_f(float *s, int n, int ch, int rate) {
    if (!java_prepare(rate)) return;
    if (g_javaVoice.p.flavor == FLAVOR_TRANSLATE) {
        for (int i = 0; i < n; i += ch) voice_listen(&g_javaVoice, s[i]);
        voice_analyze(&g_javaVoice);
    }
    for (int i = 0; i < n; i++) s[i] = voice_run(&g_javaVoice, i % ch, s[i]);
    atomic_fetch_add(&g_javaBuffers, 1);
}

static void java_run_16(int16_t *s, int n, int ch, int rate) {
    if (!java_prepare(rate)) return;
    if (g_javaVoice.p.flavor == FLAVOR_TRANSLATE) {
        for (int i = 0; i < n; i += ch) voice_listen(&g_javaVoice, s[i] / 32768.f);
        voice_analyze(&g_javaVoice);
    }
    for (int i = 0; i < n; i++) {
        float v = voice_run(&g_javaVoice, i % ch, s[i] / 32768.f);
        if (v > 1.f) v = 1.f; else if (v < -1.f) v = -1.f;
        s[i] = (int16_t)(v * 32767.f);
    }
    atomic_fetch_add(&g_javaBuffers, 1);
}

JNIEXPORT void JNICALL Java_app_jaxman_voicechanger_Native_processShorts(JNIEnv *env, jclass cls, jshortArray arr,
                                                                         jint off, jint n, jint ch, jint rate) {
    (void)cls;
    if (n <= 0 || ch <= 0) return;
    jshort *p = (*env)->GetShortArrayElements(env, arr, NULL);
    if (!p) return;
    pthread_mutex_lock(&g_javaLock);
    java_run_16((int16_t *)(p + off), n, ch, rate);
    pthread_mutex_unlock(&g_javaLock);
    (*env)->ReleaseShortArrayElements(env, arr, p, 0);
}

JNIEXPORT void JNICALL Java_app_jaxman_voicechanger_Native_processBytes(JNIEnv *env, jclass cls, jbyteArray arr,
                                                                        jint off, jint bytes, jint ch, jint rate) {
    (void)cls;
    if (bytes < 2 || ch <= 0) return;
    jbyte *p = (*env)->GetByteArrayElements(env, arr, NULL);
    if (!p) return;
    pthread_mutex_lock(&g_javaLock);
    java_run_16((int16_t *)(p + off), bytes / 2, ch, rate);
    pthread_mutex_unlock(&g_javaLock);
    (*env)->ReleaseByteArrayElements(env, arr, p, 0);
}

JNIEXPORT void JNICALL Java_app_jaxman_voicechanger_Native_processFloats(JNIEnv *env, jclass cls, jfloatArray arr,
                                                                         jint off, jint n, jint ch, jint rate) {
    (void)cls;
    if (n <= 0 || ch <= 0) return;
    jfloat *p = (*env)->GetFloatArrayElements(env, arr, NULL);
    if (!p) return;
    pthread_mutex_lock(&g_javaLock);
    java_run_f(p + off, n, ch, rate);
    pthread_mutex_unlock(&g_javaLock);
    (*env)->ReleaseFloatArrayElements(env, arr, p, 0);
}

JNIEXPORT void JNICALL Java_app_jaxman_voicechanger_Native_processDirect(JNIEnv *env, jclass cls, jobject buffer,
                                                                         jint pos, jint bytes, jboolean isFloat,
                                                                         jint ch, jint rate) {
    (void)cls;
    uint8_t *base = (uint8_t *)(*env)->GetDirectBufferAddress(env, buffer);
    if (!base || bytes <= 0 || ch <= 0) return;
    pthread_mutex_lock(&g_javaLock);
    if (isFloat) java_run_f((float *)(base + pos), bytes / 4, ch, rate);
    else java_run_16((int16_t *)(base + pos), bytes / 2, ch, rate);
    pthread_mutex_unlock(&g_javaLock);
}

JNIEXPORT jlong JNICALL Java_app_jaxman_voicechanger_Native_javaBuffers(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    return atomic_load(&g_javaBuffers);
}

JNIEXPORT jint JNICALL Java_app_jaxman_voicechanger_Native_aiRate(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    return atomic_load(&g_aiRate);
}

/** Copies captured mic samples (mono, at aiRate) into out; returns how many. */
JNIEXPORT jint JNICALL Java_app_jaxman_voicechanger_Native_readCapture(JNIEnv *env, jclass cls, jfloatArray out) {
    (void)cls;
    jsize max = (*env)->GetArrayLength(env, out);
    unsigned r = atomic_load(&g_capR), w = atomic_load(&g_capW);
    unsigned avail = w - r;
    if (avail > CAP_SIZE) { r = w - CAP_SIZE; avail = CAP_SIZE; }
    if ((jsize)avail > max) avail = (unsigned)max;
    if (avail == 0) return 0;
    jfloat *p = (*env)->GetFloatArrayElements(env, out, NULL);
    if (!p) return 0;
    for (unsigned i = 0; i < avail; i++) p[i] = g_cap[(r + i) & (CAP_SIZE - 1)];
    (*env)->ReleaseFloatArrayElements(env, out, p, 0);
    atomic_store(&g_capR, r + avail);
    return (jint)avail;
}

/** Queues AI voice samples (mono, at aiRate) to be heard in the call. Returns how many fit. */
JNIEXPORT jint JNICALL Java_app_jaxman_voicechanger_Native_inject(JNIEnv *env, jclass cls, jfloatArray in, jint n) {
    (void)cls;
    unsigned w = atomic_load(&g_injW), r = atomic_load(&g_injR);
    unsigned space = INJ_SIZE - (w - r);
    if ((unsigned)n > space) n = (jint)space;
    if (n <= 0) return 0;
    jfloat *p = (*env)->GetFloatArrayElements(env, in, NULL);
    if (!p) return 0;
    for (jint i = 0; i < n; i++) g_inj[(w + (unsigned)i) & (INJ_SIZE - 1)] = p[i];
    (*env)->ReleaseFloatArrayElements(env, in, p, JNI_ABORT);
    atomic_store(&g_injW, w + (unsigned)n);
    return n;
}

/** Samples still waiting to be played. */
JNIEXPORT jint JNICALL Java_app_jaxman_voicechanger_Native_injectPending(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    return (jint)(atomic_load(&g_injW) - atomic_load(&g_injR));
}

JNIEXPORT void JNICALL Java_app_jaxman_voicechanger_Native_injectClear(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    atomic_store(&g_injR, atomic_load(&g_injW));
}

JNIEXPORT void JNICALL Java_app_jaxman_voicechanger_Native_setMonitor(JNIEnv *env, jclass cls, jboolean on) {
    (void)env; (void)cls;
    atomic_store(&g_monR, atomic_load(&g_monW));
    atomic_store(&g_monOn, on ? 1 : 0);
}

/** Copies the newest processed mic audio (mono, at aiRate) into out. Drops old audio to stay live. */
JNIEXPORT jint JNICALL Java_app_jaxman_voicechanger_Native_readMonitor(JNIEnv *env, jclass cls, jfloatArray out,
                                                                       jint maxBacklog) {
    (void)cls;
    jsize max = (*env)->GetArrayLength(env, out);
    unsigned w = atomic_load(&g_monW), r = atomic_load(&g_monR);
    if (w - r > (unsigned)maxBacklog) r = w - (unsigned)maxBacklog; // keep latency low
    unsigned avail = w - r;
    if ((jsize)avail > max) avail = (unsigned)max;
    if (avail == 0) return 0;
    jfloat *p = (*env)->GetFloatArrayElements(env, out, NULL);
    if (!p) return 0;
    for (unsigned i = 0; i < avail; i++) p[i] = g_mon[(r + i) & (MON_SIZE - 1)];
    (*env)->ReleaseFloatArrayElements(env, out, p, 0);
    atomic_store(&g_monR, r + avail);
    return (jint)avail;
}

/** Queues music (mono, at aiRate) to be mixed into the call. Returns how many fit. */
JNIEXPORT jint JNICALL Java_app_jaxman_voicechanger_Native_musicPush(JNIEnv *env, jclass cls, jfloatArray in, jint n) {
    (void)cls;
    unsigned w = atomic_load(&g_musW), r = atomic_load(&g_musR);
    unsigned space = MUS_SIZE - (w - r);
    if ((unsigned)n > space) n = (jint)space;
    if (n <= 0) return 0;
    jfloat *p = (*env)->GetFloatArrayElements(env, in, NULL);
    if (!p) return 0;
    for (jint i = 0; i < n; i++) g_mus[(w + (unsigned)i) & (MUS_SIZE - 1)] = p[i];
    (*env)->ReleaseFloatArrayElements(env, in, p, JNI_ABORT);
    atomic_store(&g_musW, w + (unsigned)n);
    return n;
}

JNIEXPORT jint JNICALL Java_app_jaxman_voicechanger_Native_musicPending(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    return (jint)(atomic_load(&g_musW) - atomic_load(&g_musR));
}

JNIEXPORT void JNICALL Java_app_jaxman_voicechanger_Native_musicClear(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    atomic_store(&g_musR, atomic_load(&g_musW));
}

JNIEXPORT void JNICALL Java_app_jaxman_voicechanger_Native_musicVolume(JNIEnv *env, jclass cls, jfloat vol) {
    (void)env; (void)cls;
    int v = (int)(vol * 1000.f);
    atomic_store(&g_musVol, v < 0 ? 0 : (v > 2000 ? 2000 : v));
}
