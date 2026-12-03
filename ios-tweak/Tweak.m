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
#import "fishhook.h"

static atomic_long g_renderAny = 0, g_renderMic = 0, g_inputCallbacks = 0, g_unitStarts = 0, g_engineStarts = 0;
static atomic_long g_robotBuffers = 0;
static atomic_bool g_robot = false;
static NSString *g_unitType = @"none";
static NSString *g_micFormat = @"none";
static double g_phase = 0;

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
        @"AVAudioEngine starts: %ld\nunit type: %@\nmic format: %@\nrobot test: %@ (%ld buffers changed)",
        atomic_load(&g_renderMic), atomic_load(&g_renderAny), atomic_load(&g_inputCallbacks), atomic_load(&g_unitStarts),
        atomic_load(&g_engineStarts), g_unitType, g_micFormat, atomic_load(&g_robot) ? @"on" : @"off",
        atomic_load(&g_robotBuffers)];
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
