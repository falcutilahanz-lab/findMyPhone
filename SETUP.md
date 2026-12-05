# Setup: Find My Phone Using Voice (Vosk version)

## 1. Gradle (app/build.gradle) - dependencies
```
implementation 'androidx.appcompat:appcompat:1.6.1'
implementation 'com.alphacephei:vosk-android:0.3.47'
implementation 'net.java.dev.jna:jna:5.13.0@aar'
```
(Versions are from memory. If Gradle can't resolve them, check the latest at
https://alphacephei.com/vosk/install and use those numbers.)
Make sure `mavenCentral()` is in your repositories. Use minSdk 24+, compileSdk 34+.

## 2. Vosk model (about 40 MB, one time)
1. Download `vosk-model-small-en-us-0.15` from https://alphacephei.com/vosk/models
2. Unzip it.
3. Copy the CONTENTS of the unzipped folder (the `am`, `conf`, `graph`, `ivector` folders
   and files) directly into:
   `app/src/main/assets/model-en-us/`
   (so `app/src/main/assets/model-en-us/am/...` exists, not `model-en-us/vosk-model.../am`).

## 3. Jarvis voice clips (already included)
- `res/raw/jarvis_confirmation_alarm.mp3`  -> plays after "find my phone", before the alarm
- `res/raw/jarvis_playing_the_music.mp3`   -> plays after "Jarvis, play the music", before your music
File names must stay lowercase with underscores.

## 4. Package name
Files use `com.example.findmyphonevoice`. If your package differs, change the `package`
line in each .java file and the `PKG` constant in VoiceFinderService.java.

## 5. On the phone
- Allow Microphone and Notifications.
- Tap "KEEP APP ALIVE" and allow it. Set battery to Unrestricted. On Xiaomi / Oppo / Vivo /
  Realme / Samsung also enable Autostart / background activity.
- Choose your alarm sound and your music with the two CHOOSE buttons (long-press resets).
