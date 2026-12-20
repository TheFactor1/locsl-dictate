# Local Dictate

A dictation keyboard for Android that works in any app and runs fully offline.

```
mic ──► trim silence ──► Whisper (whisper.cpp) ──► cleanup LLM (llama.cpp) ──► types into the field
                              ▲                          ▲
                    your word list + text      your word list, fillers, "no wait…",
                    before the cursor          lists, punctuation, guardrail
```

## Build

You need Android Studio (or the command-line SDK) with **NDK** and **CMake 3.22.1** installed
(SDK Manager → SDK Tools → check "NDK (Side by side)" and "CMake").

```bash
./scripts/fetch-deps.sh            # clones whisper.cpp + llama.cpp at pinned commits into third_party/
./gradlew :app:assembleRelease     # or open the folder in Android Studio and hit Run
adb install -r app/build/outputs/apk/release/app-release.apk
```

The first build compiles both engines from source and takes several minutes. Native code is always
built optimized (a debug ggml build is too slow to use). Only `arm64-v8a` is built; that's every
phone from the last ~7 years. The `-march=armv8.2-a+dotprod+fp16` flag needs a 2019-or-newer chip
(Snapdragon 855+, Tensor, Dimensity, Exynos 9820+). On older phones, drop it from both
`native-*/build.gradle.kts`.

## First run

1. Open **Local Dictate** from the app drawer.
2. Allow the microphone, tap **Enable the keyboard**, then **Choose** it.
3. Download a speech model (**Whisper Small (English)** is the sweet spot) and a cleanup model
   (**Qwen 2.5 1.5B**). Downloads run in the background with a notification. After that, no
   internet is needed. You can also **Import** any model file you already have.
4. Add your own names and terms under **Your words**.
5. Try it in the box at the bottom.

## Using it

- **Tap mic** to start, tap again to stop. **Hold mic** to talk while held.
- While cleanup is running, the strip shows the text forming live. **Tap the strip** to skip
  cleanup and insert right away.
- **Undo** removes the last dictation. **🌐** goes back to your normal keyboard (long-press for
  the picker).
- Say "new line", "new paragraph", "scratch that", or just correct yourself ("at three, no wait,
  four").

## What makes it good (and where to tune it)

| Piece | File | What it does |
|---|---|---|
| Silence trim | `AudioRecorder.kt` | Cuts dead air, so it's faster and avoids Whisper's "Thank you." hallucination on silence |
| Whisper prompt | `Engine.transcribe` | Glossary of your words + the text before the cursor, so names and style stay consistent |
| Cleanup prompt | `Cleanup.systemPrompt` | The rules and examples the small model follows. **Edit this first if you want different behaviour.** |
| Guardrail | `Cleanup.looksSafe` | Rejects output that answers your question, adds content or drops too much, then falls back to rules |
| Rules fallback | `Cleanup.rules` | Fillers, repeats, "scratch that", spoken punctuation; used when there's no LLM |
| Context fit | `Cleanup.fitToContext` | Adds a leading space and lowercases when you continue mid-sentence |

Logcat tags `Engine`, `WhisperJNI`, `LlamaJNI` show load times, transcription and cleanup
speed, and any guardrail rejections (with the raw and cleaned text, so you can tune the prompt).

## Speed expectations

On a recent flagship, 10 s of speech with Small + Qwen 1.5B takes roughly 1–2 s to transcribe and
1–3 s to clean up. Want it faster? Use **Base** and **Qwen 0.5B**. Want it more accurate? Use
**Large v3 Turbo**, **Qwen 3B** and beam search.

## Layout

```
native-whisper/   whisper.cpp JNI bridge (+ Kotlin wrapper `Whisper`)
native-llama/     llama.cpp JNI bridge   (+ Kotlin wrapper `Llama`)
app/              keyboard service, settings screen, recorder, cleanup, model manager
scripts/          fetch-deps.sh (pins both engines to tested commits)
```

Each engine is its own module with its own statically linked, symbol-hidden copy of ggml, so the
two never clash in one process.

## Ideas for v2

- Stream Whisper while you talk (chunked decoding), so text appears before you stop.
- Learn from your edits: when you fix a word right after dictating, offer to add it to Your words.
- Per-app styles (casual in Messages, formal in Gmail) using `EditorInfo.packageName`.
- GPU/NPU offload (ggml Vulkan or OpenCL backends) for big models.
