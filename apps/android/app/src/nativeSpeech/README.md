# Native speech assets

Local Whisper model under `assets/whisper/` and JNI libraries under `jniLibs/`.
Both play and thirdParty include these directories. The current Jina kiosk flavor does not use native transcription and excludes them. Runtime asset name stays `whisper/ggml-small.bin`. Binaries are local build inputs, not committed.
