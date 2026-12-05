# Find My Phone Using Voice

An Android (Java) app that finds your phone by voice, fully offline.

## Features
- Offline voice detection using [Vosk](https://alphacephei.com/vosk/) (no internet needed)
- Say **"Find my phone"**: Jarvis-style confirmation, then a max-volume looping alarm,
  vibration, and a lock-screen alert with an "I FOUND IT / STOP ALARM" button
- Say **"Jarvis, play the music"**: plays a music file you picked from your phone
  (**"Jarvis, stop the music"** stops it)
- Pick your own alarm sound and music from the phone
- Battery-aware: auto-pauses on low battery (<20%), during calls, or while other media plays
- Foreground service, dark UI

## Setup
See [SETUP.md](SETUP.md) (Gradle dependencies and downloading the Vosk model).

## Notes
- The Vosk model is not included in this repo. Download it as described in SETUP.md.
- Tested manually on a real device is recommended; emulators have unreliable microphone input.
