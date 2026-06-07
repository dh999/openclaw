# jina-live → 업스트림 Talk 채택/기여 (마이그레이션)

> 작성: 2026-06-07 · 브랜치: `feat/jina-talk-migration` (origin/main 2026.6.2 기반)
> 보존: `feat/jina-live-android` `14cb0184b1` (bespoke WIP 스냅샷)

## TL;DR

우리 `jina.live.*` Android 클라이언트는 업스트림이 코어에 정식 출시한
**Gateway-owned realtime Talk (gateway-relay)** 의 평행 재구현이다. 우리는
업스트림이 이 기능을 머지하기 시작한 바로 그날(2026-04-24, Google realtime
voice provider 머지일) 분기해서 모르고 같은 걸 다시 만들었다.

방향: 오디오/세션/barge-in은 **업스트림 Talk로 폐기-대체**, 업스트림에 없는
**멀티모달 화면 프레임 입력은 업스트림에 기여**.

## RPC 매핑 (jina.live.* → talk.session.*)

| jina-live (ours, 폐기) | 업스트림 Talk |
|---|---|
| `jina.live.start` | `talk.session.create({mode:"realtime", transport:"gateway-relay", brain})` |
| `jina.live.input.audio` | `talk.session.appendAudio` |
| barge-in (자체) | `talk.session.cancelTurn/cancelOutput/steer` |
| `jina.live.input.text` | `talk.session.steer` / chat |
| `jina.live.invoke.reply` | `talk.session.submitToolResult` |
| `jina.live.stop` | `talk.session.close` |
| broadcast `plugin.jina.live.*` | `talk.event` 구독 |
| `jina.live.input.frame` (화면 JPEG) | **(없음 — 기여 대상)** |

## 실행 현황 (재구축 전략)

- ✅ WIP 보존 커밋: `feat/jina-live-android` `14cb0184b1` (소스 25파일. 465MB whisper 모델 / 13MB .so / `.bkit`은 untracked 유지).
- ✅ `main` → origin/main **2026.6.2** ff 동기화 (28,792커밋, 충돌 0).
- ✅ 마이그레이션 브랜치 `feat/jina-talk-migration` 생성.
- ✅ 업스트림 Android Talk 클라이언트 확인: `TalkModeManager.kt`(2,359줄)가 gateway-relay realtime 전체 구현 (24kHz AudioTrack, capture/append job, tool runs).

## 정밀 연결 좌표 (2026.6.2 기준)

업스트림 Android Talk RPC 호출 지점 (`apps/android/app/src/main/java/ai/openclaw/app/voice/TalkModeManager.kt`):
- `talk.session.create` — L645 (gateway-relay realtime 세션 생성)
- **`talk.session.appendAudio` — L705 (오디오 append 루프)** ← 비디오 프레임 append 추가 지점
- `talk.session.close` L1053 / `talk.client.toolCall` L1087 / `submitToolResult` L1189 / `steer` L1242 / `cancelOutput` L2036 / `talk.config` L2203 / `talk.speak` L1848
- `talk.event` 구독 — L426
- 상수: `realtimeSampleRateHz=24000`, `realtimeAudioFrameMs=100`, `realtimePlaybackBufferMs=240`
- `NodeRuntime.kt`: VoiceE2e 슬라이스가 talk.session.create/appendAudio/close 행사 (L577/591/599)

멀티모달 프레임 기여(appendVideo) 작업 지점:
- 게이트웨이: `src/gateway/server-methods/talk-session.ts` (appendAudio 핸들러 옆) + `src/gateway/talk-realtime-relay.ts` (audio frame 스트림 옆) + `extensions/google/realtime-voice-provider.ts` `sendRealtimeInput({media})` 연결 (provider는 이미 `supportsVideoFrames:true`, `audio-activity-and-all-video` turn coverage 보유).
- 클라이언트: `TalkModeManager` realtimeAppendJob 옆에 frame-append job 추가, 소스는 우리 `JinaLiveScreenSampler`.

## 재이식 태스크 (고유 자산만)

1. **멀티모달 프레임** (업스트림 기여 + 클라이언트): `talk.session.appendVideo`/`appendImage` RPC end-to-end. ScreenSampler 연결. behavior 변경이라 CODEOWNERS 사전 합의 필요.
2. **접근성 device.***: `JinaAccessibilityService` + `AccessibilityHandler` → 갱신된 `node/InvokeDispatcher.kt`·`InvokeCommandRegistry.kt`에 재배선.
3. **QuickTile**: `JinaQuickTileService` → Manifest + Talk 토글 연동.
4. **on-device Whisper KO STT**: `com/whispercpp/*`, jniLibs, 모델 → 업스트림 transcription 경로와 공존/대체 검토. 바이너리는 git 외 관리(다운로드 스크립트화 권장).
5. **폐기**: `JinaLiveAudioPlayer/MicCapture/BridgeClient/Controller/SessionService` → 업스트림 `TalkAudioPlayer/MicCaptureManager/TalkModeManager`로 대체 (보존 브랜치에 남음).

## 진행 결과 (2026-06-07)

**Task 1 — 고유 자산 재이식 (완료, Android 컴파일 그린):**
- 접근성 device.* 8종: `OpenClawDeviceCommand` enum 확장 + `AccessibilityHandler`/`JinaAccessibilityService` 이식 + InvokeDispatcher/Registry 배선 + `AccessibilityEnabled` 가용성 게이트 + Manifest 서비스/strings/config xml.
- QuickTile: `JinaLiveController`→업스트림 `TalkModeManager.setTalkModeEnabled` 토글로 재작성 + Manifest 등록.
- Whisper KO STT: 래퍼(`com/whispercpp/*`)+`whisper-jni-ko.c` 이식(JNI 브릿지는 prebuilt .so에 포함), `WhisperSttEngine`(AudioRecord 16kHz→batch 전사) 신규, TalkModeManager PTT 경로(begin/end/cancel/clear)에 통합. 모델 없으면 SpeechRecognizer 폴백.

**Task 2 — 멀티모달 프레임 기여 (완료, 검증 그린):**
- 게이트웨이 기여(업스트림 PR 대상): SDK `RealtimeVoiceBridge.sendVideo?` → Google provider `sendRealtimeInput({video})` → relay `sendTalkRealtimeRelayVideo` + `input.video.delta` 이벤트 → protocol `TalkSessionAppendVideoParamsSchema`(channels/types/index/registry) → gateway `talk.session.appendVideo` 핸들러 + scope descriptor + method list + 테스트 갱신.
- 검증: `pnpm tsgo:prod` 클린, 터치 테스트 통과, `format:check` 클린, `plugin-sdk:api` 베이스라인 재생성. 아키텍처 사이클 1건은 내 파일 0개 포함 = 2026.6.2 기존 사이클(무관).
- Android 소비자: `JinaLiveScreenSampler` 이식 + `TalkModeManager.sendVideoFrame`(`talk.session.appendVideo` 호출) + `NodeRuntime.startScreenShare/stopScreenShare`(ScreenSampler→sendVideoFrame) + MEDIA_PROJECTION 권한. Android 컴파일 그린.

**남은 device-side (실기기 검증 필요):**
- MediaProjection consent UI 트리거(MainActivity `registerForActivityResult`→`runtime.startScreenShare(projection)`).
- NodeForegroundService에 `mediaProjection` FGS 타입 동적 추가(Android 14+ 캡처 전 필수).
- on-device 검증: PTT Whisper 전사 품질/지연, 화면 프레임 Gemini Live 반영, barge-in.

## ⚠️ 검증 한계

- `pnpm check:changed`는 Blacksmith Testbox(원격)로 위임돼 crabbox sanity 실패 — 인프라 이슈(코드 무관). 로컬 우선 레인(tsgo/test/format/architecture)으로 대체 검증함.
- Android는 `:app:compilePlayDebugKotlin`까지만 검증(APK 패키징/런타임/실기기 미검증). 465MB whisper 모델은 git 미포함(디스크 untracked).

## 리스크 / 메모

- bespoke 음성 7파일은 업스트림 대응으로 대체되므로 새 브랜치에 가져오지 않음 (보존 브랜치 `14cb0184b1`에 있음).
- 2026.6.2에서 gateway protocol 위치 이동: 루트 AGENTS.md Map상 `packages/gateway-protocol/*` (구 `src/gateway/protocol/*`). 기여 작업 시 확인.
- 업스트림 신규 AGENTS.md 규칙: dependency-touching/Codex 작업은 직접 소스 확인 필수. `@google/genai` realtime 기여 시 적용.
- 465MB 모델 바이너리는 git 금지 — 다운로드 스크립트화.
- prompt-cache 규칙: 맵/레지스트리 결정적 순서.
