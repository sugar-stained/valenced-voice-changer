# Jaxmans Voicechanger

A real-time voice changer for Discord calls on [Valenced](https://valenced.app), the modded Discord client for Android.

**Install:** in Valenced, go to Settings → Valenced → Plugins → repository icon, and add:

```
https://sugar-stained.github.io/valenced-voice-changer/index.json
```

## Features

- **Voice dial** in calls: Off, Deep, Robot, Baby, High pitched, Annoying.
- **More dial** (tap the middle of the knob): Cave, Underwater, Walkie talkie, Demon, Alien, Glitch, Megaphone.
- **Fine-tune**: pitch, voice size (formant shifting), distortion, volume, and add robot on top of any voice.
- **My presets**: save your own voices, and share them with friends as short `VC1.` codes.
- **Hear yourself**: listen to your changed voice through headphones.
- **Play into call**: play a song or audio file from your phone into the call, mixed with your voice.
- A voice button docked above Discord's call controls. It only appears while the call controls are on screen.

## How it works

Discord's Android app records the microphone in native code through OpenSL ES. The plugin's
native library (`plugins/voice-changer/native/`) patches the OpenSL ES function tables in Discord's
process so that, for audio **recorders only**, each buffer of microphone audio passes through the
voice effects right before Discord reads it. Nothing else in Discord is changed.

- `native/voicechanger.c`: the OpenSL ES hook, JNI bridge, and the buffers for Hear yourself and Play into call.
- `native/dsp.h`, `native/fx.h`: pitch shifting, filters, compressor and all voice effects.
- `native/formant.h`: the formant shifter (voice size), an FFT-based spectral envelope warp.
- `src/main/kotlin/app/jaxman/voicechanger/`: loads the library, the call button, the dial and panel, presets, share codes, Hear yourself and Play into call.
- `js/index.ts`: minimal JavaScript entry point.

The native library is compiled from this source by GitHub Actions (`.github/workflows/release.yml`,
"Build native libraries" step) with the Android NDK on every release, so the published `.so` files
always match the code in this repository.

## Privacy

- Audio is processed **on your phone only**. The plugin makes no network requests and sends no data anywhere.
- Settings and saved presets are stored locally in Discord's app storage.
- The plugin uses the microphone permission Discord already has. It asks for no new permissions.
- **Play into call** opens Android's file picker; the plugin only reads the file you choose.

## Building

This repository is based on the Valenced plugin template. Pushing to `main` with a new version in
`plugins/voice-changer/manifest.json` builds the plugin (Kotlin, JS and native) in GitHub Actions and
publishes it to GitHub Pages.

## License

GPL-3.0. See [LICENSE](LICENSE).
