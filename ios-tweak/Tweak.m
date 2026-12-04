// Voice Changer for iOS: TEST TWEAK.
//
// Goal: find out how Discord's iPhone app reads the microphone, before writing the real voice hook.
// - Hooks AudioUnitRender (how apps pull mic audio from an audio unit), AudioUnitSetProperty
//   (to see mic input callbacks being installed) and AudioOutputUnitStart, using fishhook.
// - Watches AVAudioEngine starting, in case Discord uses that instead.
// - Optionally applies a robot effect to mic audio (off by default) to prove changes reach the call.
// - Reports everything to the Valenced plugin's TypeScript through Valenced's bridge.

#import <Foundation/Foundation.h>
#import <AudioToolbox/AudioToolbox.h>
#import <objc/runtime.h>
#import <dlfcn.h>
#import <math.h>
#import <stdatomic.h>
#import <os/lock.h>
#import "fishhook.h"
#include "dsp.h" // the same voice code the Android plugin uses (plugins/voice-changer/native)

static atomic_long g_renderAny = 0, g_renderMic = 0, g_inputCallbacks = 0, g_unitStarts = 0, g_engineStarts = 0;
static atomic_long g_robotBuffers = 0;
static atomic_bool g_robot = false;
static NSString *g_unitType = @"none";
static NSString *g_micFormat = @"none";
static double g_phase = 0;

// Full voice engine (shared with Android). Settings arrive from JS through the bridge, the audio
// thread picks them up by version number, like the Android hook does.
static Voice g_voice;
static Params g_params = {0, 0, 1, 0, 0, 0, 0};
static atomic_int g_paramsVersion = 0;
static int g_voiceVersion = -1;
static atomic_long g_voiceBuffers = 0;
static os_unfair_lock g_paramsLock = OS_UNFAIR_LOCK_INIT;

static OSStatus (*orig_AudioUnitRender)(AudioUnit, AudioUnitRenderActionFlags *, const AudioTimeStamp *, UInt32, UInt32, AudioBufferList *);
static OSStatus (*orig_AudioUnitSetProperty)(AudioUnit, AudioUnitPropertyID, AudioUnitScope, AudioUnitElement, const void *, UInt32);
static OSStatus (*orig_AudioOutputUnitStart)(AudioUnit);

static NSString *unitTypeName(AudioUnit unit) {
    AudioComponentDescription d = {0};
    AudioComponent comp = AudioComponentInstanceGetComponent(unit);
    if (!comp || AudioComponentGetDescription(comp, &d) != noErr) return @"unknown";
    switch (d.componentSubType) {
        case kAudioUnitSubType_VoiceProcessingIO: return @"VoiceProcessingIO";
        case kAudioUnitSubType_RemoteIO: return @"RemoteIO";
        default: {
            char s[5] = {0};
            UInt32 v = CFSwapInt32HostToBig(d.componentSubType);
            memcpy(s, &v, 4);
            return [NSString stringWithFormat:@"'%s'", s];
        }
    }
}

static void describeFormat(AudioUnit unit) {
    AudioStreamBasicDescription f = {0};
    UInt32 size = sizeof(f);
    if (AudioUnitGetProperty(unit, kAudioUnitProperty_StreamFormat, kAudioUnitScope_Output, 1, &f, &size) != noErr) return;
    BOOL isFloat = (f.mFormatFlags & kAudioFormatFlagIsFloat) != 0;
    BOOL nonInterleaved = (f.mFormatFlags & kAudioFormatFlagIsNonInterleaved) != 0;
    g_micFormat = [NSString stringWithFormat:@"%.0fHz x%u %ubit %@ %@", f.mSampleRate, (unsigned)f.mChannelsPerFrame,
                   (unsigned)f.mBitsPerChannel, isFloat ? @"float" : @"int", nonInterleaved ? @"planar" : @"interleaved"];
}

/** The same 70 Hz ring modulation that proved the Android hook worked. */
static void robot(AudioUnit unit, AudioBufferList *list, UInt32 frames) {
    AudioStreamBasicDescription f = {0};
    UInt32 size = sizeof(f);
    if (AudioUnitGetProperty(unit, kAudioUnitProperty_StreamFormat, kAudioUnitScope_Output, 1, &f, &size) != noErr) return;
    double rate = f.mSampleRate > 0 ? f.mSampleRate : 48000;
    double step = 2.0 * M_PI * 70.0 / rate;
    BOOL isFloat = (f.mFormatFlags & kAudioFormatFlagIsFloat) != 0;
    for (UInt32 b = 0; b < list->mNumberBuffers; b++) {
        AudioBuffer *buf = &list->mBuffers[b];
        if (!buf->mData) continue;
        UInt32 ch = buf->mNumberChannels ? buf->mNumberChannels : 1;
        double phase = g_phase;
        if (isFloat && f.mBitsPerChannel == 32) {
            float *s = (float *)buf->mData;
            UInt32 n = buf->mDataByteSize / 4;
            for (UInt32 i = 0; i < n; i++) {
                float v = s[i] * (float)sin(phase) * 1.4f;
                s[i] = v > 1 ? 1 : (v < -1 ? -1 : v);
                if (i % ch == ch - 1) phase += step;
            }
        } else if (f.mBitsPerChannel == 16) {
            int16_t *s = (int16_t *)buf->mData;
            UInt32 n = buf->mDataByteSize / 2;
            for (UInt32 i = 0; i < n; i++) {
                float v = (s[i] / 32768.f) * (float)sin(phase) * 1.4f;
                v = v > 1 ? 1 : (v < -1 ? -1 : v);
                s[i] = (int16_t)(v * 32767.f);
                if (i % ch == ch - 1) phase += step;
            }
        }
        if (b == list->mNumberBuffers - 1) g_phase = fmod(phase, 2 * M_PI);
    }
    (void)frames;
    atomic_fetch_add(&g_robotBuffers, 1);
}

/** Runs the shared voice chain over a mic buffer (float32 or int16, interleaved or planar). */
static void runVoice(AudioUnit unit, AudioBufferList *list) {
    AudioStreamBasicDescription f = {0};
    UInt32 size = sizeof(f);
    if (AudioUnitGetProperty(unit, kAudioUnitProperty_StreamFormat, kAudioUnitScope_Output, 1, &f, &size) != noErr) return;
    int rate = f.mSampleRate > 0 ? (int)f.mSampleRate : 48000;
    int ver = atomic_load(&g_paramsVersion);
    if (ver != g_voiceVersion || !g_voice.ready || g_voice.rate != rate) {
        os_unfair_lock_lock(&g_paramsLock);
        Params p = g_params;
        os_unfair_lock_unlock(&g_paramsLock);
        voice_configure(&g_voice, p, rate);
        g_voiceVersion = ver;
    }
    if (!voice_active(&g_voice.p)) return;
    BOOL isFloat = (f.mFormatFlags & kAudioFormatFlagIsFloat) != 0;
    BOOL planar = (f.mFormatFlags & kAudioFormatFlagIsNonInterleaved) != 0;
    int track = voice_tracks_pitch(&g_voice);
    for (UInt32 pass = 0; pass < (track ? 2u : 1u); pass++) {
        // With pitch tracking: first feed channel 0 to the detector, then process.
        int listen = track && pass == 0;
        for (UInt32 b = 0; b < list->mNumberBuffers; b++) {
            AudioBuffer *buf = &list->mBuffers[b];
            if (!buf->mData) continue;
            if (listen && b > 0) break;
            UInt32 ch = buf->mNumberChannels ? buf->mNumberChannels : 1;
            if (isFloat && f.mBitsPerChannel == 32) {
                float *s = (float *)buf->mData;
                UInt32 n = buf->mDataByteSize / 4;
                for (UInt32 i = 0; i < n; i++) {
                    int c = planar ? (int)b : (int)(i % ch);
                    if (listen) { if (c == 0) voice_listen(&g_voice, s[i]); }
                    else s[i] = voice_run(&g_voice, c, s[i]);
                }
            } else if (f.mBitsPerChannel == 16) {
                int16_t *s = (int16_t *)buf->mData;
                UInt32 n = buf->mDataByteSize / 2;
                for (UInt32 i = 0; i < n; i++) {
                    int c = planar ? (int)b : (int)(i % ch);
                    if (listen) { if (c == 0) voice_listen(&g_voice, s[i] / 32768.f); }
                    else {
                        float v = voice_run(&g_voice, c, s[i] / 32768.f);
                        s[i] = (int16_t)(v * 32767.f);
                    }
                }
            }
        }
        if (listen) voice_analyze(&g_voice);
    }
    atomic_fetch_add(&g_voiceBuffers, 1);
}

static OSStatus hook_AudioUnitRender(AudioUnit unit, AudioUnitRenderActionFlags *flags, const AudioTimeStamp *ts,
                                     UInt32 bus, UInt32 frames, AudioBufferList *list) {
    OSStatus r = orig_AudioUnitRender(unit, flags, ts, bus, frames, list);
    atomic_fetch_add(&g_renderAny, 1);
    // Bus 1 of an I/O unit is the microphone side.
    if (bus == 1 && r == noErr && list) {
        if (atomic_fetch_add(&g_renderMic, 1) == 0) {
            g_unitType = unitTypeName(unit);
            describeFormat(unit);
        }
        if (atomic_load(&g_robot)) robot(unit, list, frames);
        else runVoice(unit, list);
    }
    return r;
}

static OSStatus hook_AudioUnitSetProperty(AudioUnit unit, AudioUnitPropertyID prop, AudioUnitScope scope,
                                          AudioUnitElement el, const void *data, UInt32 size) {
    if (prop == kAudioOutputUnitProperty_SetInputCallback) {
        atomic_fetch_add(&g_inputCallbacks, 1);
        g_unitType = unitTypeName(unit);
    }
    return orig_AudioUnitSetProperty(unit, prop, scope, el, data, size);
}

static OSStatus hook_AudioOutputUnitStart(AudioUnit unit) {
    atomic_fetch_add(&g_unitStarts, 1);
    return orig_AudioOutputUnitStart(unit);
}

// AVAudioEngine: count starts, in case Discord records through it instead of a raw audio unit.
static BOOL (*orig_engineStart)(id, SEL, NSError **);
static BOOL hook_engineStart(id self, SEL _cmd, NSError **err) {
    atomic_fetch_add(&g_engineStarts, 1);
    return orig_engineStart(self, _cmd, err);
}

static NSString *status(void) {
    return [NSString stringWithFormat:
        @"tweak loaded\nmic renders: %ld (all renders %ld)\ninput callbacks set: %ld\naudio unit starts: %ld\n"
        @"AVAudioEngine starts: %ld\nunit type: %@\nmic format: %@\nrobot test: %@ (%ld buffers changed)\nvoice: flavor %d (%ld buffers changed)",
        atomic_load(&g_renderMic), atomic_load(&g_renderAny), atomic_load(&g_inputCallbacks), atomic_load(&g_unitStarts),
        atomic_load(&g_engineStarts), g_unitType, g_micFormat, atomic_load(&g_robot) ? @"on" : @"off",
        atomic_load(&g_robotBuffers), g_params.flavor, atomic_load(&g_voiceBuffers)];
}

// ---- Valenced bridge: add our methods to Valenced's handler list so the plugin's TS can call them.
typedef NSDictionary *_Nonnull (^BridgeHandler)(NSArray *_Nonnull args);
typedef NSMutableDictionary<NSString *, BridgeHandler> *(*BridgeHandlersFn)(void);

static void registerBridge(int attempt) {
    BridgeHandlersFn fn = (BridgeHandlersFn)dlsym(RTLD_DEFAULT, "bridgeHandlers");
    if (!fn) {
        if (attempt < 120) {
            dispatch_after(dispatch_time(DISPATCH_TIME_NOW, NSEC_PER_SEC / 2), dispatch_get_main_queue(), ^{
                registerBridge(attempt + 1);
            });
        } else {
            NSLog(@"[VoiceChanger] Valenced bridge not found");
        }
        return;
    }
    NSMutableDictionary *handlers = fn();
    handlers[@"jaxman.voicechanger.iosStatus"] = ^NSDictionary *(NSArray *args) {
        return @{@"result": status()};
    };
    // Same 7 settings as Android's setParams: pitch, distortion, volume, robot, flavor, formant, breath.
    handlers[@"jaxman.voicechanger.iosSetVoice"] = ^NSDictionary *(NSArray *args) {
        Params p = {0, 0, 1, 0, 0, 0, 0};
        if (args.count >= 7) {
            p.pitch = [args[0] floatValue]; p.distortion = [args[1] floatValue]; p.volume = [args[2] floatValue];
            p.robot = [args[3] boolValue]; p.flavor = [args[4] intValue]; p.formant = [args[5] floatValue];
            p.breath = [args[6] floatValue];
            if (p.flavor < 0 || p.flavor > FLAVOR_LAST || p.flavor == FLAVOR_AI) p.flavor = 0;
        }
        os_unfair_lock_lock(&g_paramsLock);
        g_params = p;
        os_unfair_lock_unlock(&g_paramsLock);
        atomic_fetch_add(&g_paramsVersion, 1);
        return @{@"result": @(voice_active(&p))};
    };
    handlers[@"jaxman.voicechanger.iosRobot"] = ^NSDictionary *(NSArray *args) {
        atomic_store(&g_robot, [args.firstObject boolValue]);
        return @{@"result": @(atomic_load(&g_robot))};
    };
    NSLog(@"[VoiceChanger] bridge registered");
}

__attribute__((constructor)) static void VoiceChangerInit(void) {
    struct rebinding binds[] = {
        {"AudioUnitRender", (void *)hook_AudioUnitRender, (void **)&orig_AudioUnitRender},
        {"AudioUnitSetProperty", (void *)hook_AudioUnitSetProperty, (void **)&orig_AudioUnitSetProperty},
        {"AudioOutputUnitStart", (void *)hook_AudioOutputUnitStart, (void **)&orig_AudioOutputUnitStart},
    };
    rebind_symbols(binds, 3);

    Class engine = NSClassFromString(@"AVAudioEngine");
    Method m = engine ? class_getInstanceMethod(engine, @selector(startAndReturnError:)) : NULL;
    if (m) orig_engineStart = (BOOL (*)(id, SEL, NSError **))method_setImplementation(m, (IMP)hook_engineStart);

    registerBridge(0);
    NSLog(@"[VoiceChanger] iOS test tweak loaded");
}
