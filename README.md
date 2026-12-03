# Jaxmans Voicechanger

A real-time voice changer for Discord calls on [Valenced](https://valenced.app), the modded Discord client for Android.

**Install:** in Valenced, go to Settings → Valenced → Plugins → repository icon, and add:

```
https://sugar-stained.github.io/valenced-voice-changer/index.json
```

## Features

- **Voices**: Off, Deep, Robot, Baby, High pitched, Annoying.
- **More voices**: Cave, Underwater, Walkie talkie, Demon, Alien, Glitch, Megaphone.
- **Fine-tune**: pitch, voice size (formant shifting), distortion, volume, and add robot on top of any voice.
- **My presets**: save your own voices, and share them with friends as short `VC1.` codes.
- **Hear yourself**: listen to your changed voice through headphones.
- **Play into call**: play a song or audio file from your phone into the call, mixed with your voice.
- A voice button inside Discord's own call controls bar, next to Soundboard.
- **All UI uses Discord's own components** (action sheets, radio rows, switches, sliders, buttons,
  context menus, alerts and toasts), so it looks and behaves like the rest of Discord.

## How it works

Discord's Android app records the microphone in native code through OpenSL ES. The plugin's
native library (`plugins/voice-changer/native/`) patches the OpenSL ES function tables in Discord's
process so that, for audio **recorders only**, each buffer of microphone audio passes through the
voice effects right before Discord reads it. Nothing else in Discord is changed.

- `native/voicechanger.c`: the OpenSL ES hook, JNI bridge, and the buffers for Hear yourself and Play into call.
- `native/dsp.h`, `native/fx.h`: pitch shifting, filters, compressor and all voice effects.
- `native/formant.h`: the formant shifter (voice size), an FFT-based spectral envelope warp.
- `src/main/kotlin/app/jaxman/voicechanger/`: loads the library and keeps the settings, presets, share codes, Hear yourself and Play into call. `Bridge.kt` is what the UI calls.
- `js/index.ts`: all of the UI, built from Discord's design components, plus the call bar button
  (added through Discord's `useControlsButtons` hook, reusing the Soundboard button).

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
