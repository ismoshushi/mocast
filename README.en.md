# MoCast

[简体中文](README.md) | English

An Android podcast client that helps you actually understand what you're listening to — subscriptions, playback, transcripts and translation in one app.

Subscribe with a single link: RSS, Apple Podcasts, YouTube, Xiaoyuzhou. Shows and episodes are laid out in one pass — cover art, date, duration, transcript or not, all at a glance.

Playback is built for the commute you actually have: it keeps going when you switch apps, lock the screen or unplug headphones; speed steps, skip ±15 seconds, resume, auto-play next. Foreign-language episodes can be translated episode-wide, with original / translation / both switched on the fly — tap a line to jump back to that moment. Translations stay on the device.

The current version is 0.5.1.

## Screenshots

Taken on a Xiaomi 14 in dark theme, originals scaled to 720px width:

| Home: subscriptions and unplayed counts | Show: episodes and transcript badges | Player: bilingual transcript |
| --- | --- | --- |
| <img src="assets/screenshots/01-home.png" width="240"> | <img src="assets/screenshots/02-show.png" width="240"> | <img src="assets/screenshots/03-bilingual.png" width="240"> |

| Settings: listening / subscriptions / translation | Translation service: one-tap provider switch | Listening stats: time, streaks, words |
| --- | --- | --- |
| <img src="assets/screenshots/04-settings.png" width="240"> | <img src="assets/screenshots/05-provider.png" width="240"> | <img src="assets/screenshots/06-stats.png" width="240"> |

| On-device ASR: a transcript even without an official one, audio never leaves the device |
| --- |
| <img src="assets/screenshots/07-asr.png" width="240"> |

## Build

Requires JDK 17 and Android SDK 35.



```
$env:JAVA_HOME = "D:\Program Files\Android Studio\jbr"
.\gradlew.bat assembleDebug
```

Output: `app/build/outputs/apk/debug/app-debug.apk`.

The SDK path lives in `local.properties` (not committed):



```
sdk.dir=D:\\Android\\Sdk
```

## How it works

Single activity plus Jetpack Compose (Material 3); state flows top-down through Kotlin coroutines and StateFlow. Playback is owned by a Media3 MediaSessionService running in the foreground, while screens only hold a `MediaController` and send commands — which is why backgrounding, locking the screen or the process being killed doesn't stop the audio. Fetching and parsing use OkHttp with the platform's XmlPullParser / org.json; no third-party RSS library.

**Stack**



| Area | Choice |
| ---- | ---- |
| Language | Kotlin 2.0.21 |
| Build | Gradle 8.11.1 (KTS) |
| Build plugin | Android Gradle Plugin 8.7.3 |
| Runtime | JDK 17 |
| SDK | compileSdk 35 / minSdk 26 |
| UI | Jetpack Compose BOM 2024.10.01 + Material 3 |
| Images | Coil 2.7.0 |
| Playback | Media3 ExoPlayer + MediaSessionService 1.4.1 |
| Networking | OkHttp 4.12.0 |
| Parsing | XmlPullParser + org.json (platform-built-in) |
| Storage | Room 2.6.1 (KSP 2.0.21-1.0.25, currently v4); one-time migration from SharedPreferences + JSON |
| Downloads | Foreground service (dataSync) + OkHttp range requests for resumable downloads; files in `filesDir/downloads/` |
| YouTube video | NewPipe Extractor v0.27.1 (JitPack), preferring merged streams up to 720p |
| On-device ASR | Sherpa-ONNX 1.13.8 (AAR placed manually in `app/libs/`, see that directory's README) + Whisper base/tiny/small downloaded on demand |
| Model extraction | commons-compress 1.26.2 (unpacking tar.bz2 model bundles) |
| Translation | OpenAI-compatible Chat Completions; 12 sentence lines or 10 vocabulary items per batch, 45-line segments that continue as playback advances |
| Episode summary | OpenAI-compatible API; long transcripts summarized in parallel chunks then merged, cached per episode |

> Note: the Sherpa-ONNX 1.13.8 AAR is not on Maven Central and must be downloaded manually into `app/libs/` (see `app/libs/README.md`; check the release asset name and SHA-256 first). The SHA-256 snapshots for the three ASR model tiers live in `app/src/main/java/app/mocast/asr/AsrModelManager.kt`; verify them against `https://github.com/k2-fsa/sherpa-onnx/releases/tag/asr-models` before the first successful run, since the values change as models are updated.

**Structure**



```
Compose UI (home / show / player / settings / vocabulary / stats / about)
        │  UiState (StateFlow)
AppViewModel ── MediaController ──► PlaybackService (MediaSessionService + ExoPlayer)
        │                                    └─ notification / lock screen / headset keys
        ▼
FeedRepository
   ├─ FeedResolver      link → feed URL (Apple / YouTube / Xiaoyuzhou / RSS)
   ├─ RssParser         RSS 2.0 / Atom → Show + Episode[]
   ├─ TranscriptParser  VTT / SRT / JSON → Cue[], results persisted to TranscriptCache
   ├─ SubtitleSplitter  long ASR segments → one sentence per line
   ├─ TranslationClient OpenAI-compatible API, batched translation + result merging
   ├─ SummaryClient     episode summary, parallel chunks + per-episode cache
   └─ RoomStore / TranslationCache / TranscriptCache   Room + files/*.json
```



| Package | Responsibility |
| ---- | ---- |
| `data` | models, FeedRepository, settings, Room storage, transcript and translation caches |
| `net` | link resolution, HTTP, RSS and transcript parsing, translation client |
| `play` | foreground playback service and playback control |
| `ui` | Compose screens, AppViewModel, theme and formatting |
| `update` | update.json parsing, check / download / verify / hand off to installer |
| `asr` | Sherpa-ONNX on-device recognition, model management, sentence splitting |
| `download` | offline episode downloads and file management |
| `speech` | vocabulary pronunciation (system TTS) |

A few rules run through the whole project: parsers are pure functions (string in, model out) so they're easy to test and easy to swap; playback state is only derived from the MediaController and the UI never holds a player; every local read and write is wrapped in `runCatching`, so corrupt data is discarded rather than freezing the home screen.

## Versions

**0.1.0**

Subscriptions (RSS / Apple Podcasts / YouTube / Xiaoyuzhou), show and episode lists, background playback, speed control and resume, official transcripts.

**0.2.0**

Bilingual transcripts, translation providers and caching, unsubscribe, auto-play next episode.

**0.3.0**

- Streaming segmented translation: starts at the current position, shows each finished segment at once, can be stopped anytime, continues at the segment end
- Keyword mode: highlights only words above a chosen tier (junior high / senior high / CET-4 / CET-6 / postgraduate / TEM-8), with part of speech and gloss
- Grouped settings and three themes: follow system / day / night
- About screen: privacy notes, copyable version info, source link
- Updates: point at an update.json, then check / download / verify / launch the installer

**0.4 series (0.4.0 → 0.4.9)**

- Room data layer: subscriptions, episodes, progress and translations in Room, with a one-time migration that never loses subscriptions
- YouTube video: channel and playlist episodes play the video stream directly
- Downloads: offline listening, Wi-Fi only by default, resumable
- On-device ASR: transcribes episodes that have no official transcript, audio never leaves the device, results split per sentence
- Vocabulary: tap a word to save it; search, filter, mark mastered, flashcard review, TTS, export for Anki
- Mini player and queue: a persistent bottom bar; "listen later" queues episodes, played first when the current one ends
- Played state and auto-refresh: marked at 95% or on completion, unplayed counts on show cards; refresh every 6 hours
- Sleep timer and speed memory: 15/30/45/60 minutes or end of episode; 7 steps from 0.75 to 2.5
- OPML import / export: already-subscribed feeds skipped, counts reported
- Recommendations: seven picks when home is empty, opt-in one by one
- Connection test and cost estimate: a one-line probe; token count and cost shown before translating
- Optional API key: Ollama, llama.cpp and the Bilibili Index work without authentication
- Translation cache that survives re-segmentation: realigns by source text instead of leaving the episode in English
- Local transcript cache: official transcripts persisted per episode, instant on return
- Episode summary: four focus modes, long transcripts in parallel chunks, cached per episode
- Listening stats: only time actually playing — total / this week / streak / last 7 days
- Share cards: a PNG quote card per episode
- Status and navigation bars follow the theme, fixing white-on-white icons in dark mode

## Known limitations

- YouTube episodes show a duration of 0, must be re-resolved when reopening the player, and cannot be downloaded yet
- Episodes with no official transcript and no desire to run on-device ASR can only be listened to as-is for now
- Translation and summary quality and cost depend on the model you configure; the built-in prices are a snapshot and may be out of date

## Acknowledgements

MoCast was inspired by [SubCast](https://github.com/joeseesun/subcast), which turned "podcast subscription → playback → bilingual transcripts → AI close reading" into a complete workflow and proved the chain can feel effortless on the desktop. What MoCast wants is simply to put that already-proven experience in your pocket, so an episode can be finished — and understood — during a commute, a run or a stint at the stove.

Thanks to SubCast's author for open-sourcing it and for sticking with the AGPL — which is the direct reason MoCast uses the same license: if we move forward standing on someone else's work, what we build should let others stand on it too.

Thanks also to the open-source projects used along the way, and to every producer who puts an honest transcript in their feed — without them, the bilingual layer wouldn't exist at all.

## Contact & support

- X: [@idsahm](https://x.com/idsahm)
- WeChat: `ismoshushi`
- Bugs and feature requests are welcome as an issue or PR; for anything else, find me on X or WeChat

If MoCast helped you actually follow an episode on the commute, you can tip with the code below — it keeps the next versions coming.

| WeChat (mention MoCast when adding me) | Tip |
| --- | --- |
| <img src="assets/contact/wechat-contact.jpg" width="200"> | <img src="assets/contact/wechat-reward.jpg" width="200"> |

## License

MoCast is released under the [GNU AGPL-3.0](LICENSE).

In short: you may read, modify and redistribute this code, including for commercial purposes; but if you modify it and offer it as a network service to others, you must publish the modified source under AGPL-3.0 as well, keeping the original copyright and warranty notices. The software is provided "as is", without any warranty or liability on the author's part — the full terms in [LICENSE](LICENSE) govern.

Copyright (c) MoCast contributors.
