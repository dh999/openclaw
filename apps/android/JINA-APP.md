# 지나 Android 앱

`jina`는 OpenClaw Android의 별도 앱 변형이다. 패키지는 `world.jina.agent`, 표시 이름은 지나,
런처는 `JinaActivity`다. 일반 OpenClaw 앱과 설치·권한·기기 등록이 별도이며, 같은 지나 패키지의
업데이트는 기존 설정을 유지한다. 이 소스는 게이트웨이 프로토콜 4를 사용한다.

## 화면과 연결

앱의 얼굴·음성·카드는 `https://192.168.1.36:19150`의 kiosk 화면을 사용한다.
`JINA_UI_ORIGIN`은 이 HTTPS origin으로 고정하며, 다른 origin의 미디어 요청은 거절한다.
마이크·카메라는 사용자가 Android 권한을 허용한 뒤 사용할 수 있다.
앱의 공개 인증서와 공개키 핀은 해당 호스트에만 적용하며 SSL 오류는 취소한다.
기기 전역 인증서 저장소를 바꾸지 않는다. 단말 접속 열쇠는 사용자가 입력하며 APK에 포함하지 않는다.

공개 인증서 SHA-256:
`9AA9DBE12347C69C1F76BC83A821D0E080497E561BB837D3F2F960C1B1010702`

공개키 SHA-256 핀:
`3qqLZNYkV9RuSbeRpBSUIeBrDJifjcHnQr3P1OzOHGU=`

이 값들은 공개된 앱 신뢰 데이터이며 개인키·게이트웨이 토큰과 별개다.
인증서는 2029-03-28 만료다. 단말 주소·인증서 교체 시 검증 후 앱을 다시 빌드한다.

얼굴 서버 연결과 폰 조작용 게이트웨이 연결은 별도다. 후자는 설정의 기기 연결 관리에서 등록한다.
이 클라이언트는 non-loopback 게이트웨이에 TLS를 요구하므로 운영 담당자가 WSS 주소와
인증서 지문을 제공해야 한다. 기기 승인과 접근성 허용 이후에 폰 조작을 확인한다.

## 화면 전환과 음성

다른 앱으로 최상위 상태가 넘어가면 WebView를 제거해 캡처를 해제한다. 앱 안 선택창은 유지한다.
돌아오면 새 WebView를 열고 저장한 장소·접속 설정을 사용한다.
`NodeUiOwnership`은 시작된 Activity와 가장 최근의 사용 가능한 권한 소유자를 추적한다.
소유자가 준비된 뒤 전경 전용 노드 명령을 허용하며, 겹친 화면이 닫히면 남은 소유자로 복귀한다.

현재 음성은 kiosk가 담당한다. native Voice/Talk 제어와 native 음소거 타일은 지나 변형에서
비활성화한다. native speech를 제공하지 않는 지나는 Talk/PTT 명령도 광고하지 않는다.
Whisper 모델과 JNI는 `src/nativeSpeech`에 둬 play/thirdParty만 포함한다. 구형 main 경로에
로컬 음성 바이너리가 남아 있으면 지나 빌드는 이동 방법을 안내하며 중단한다.

## 빌드와 검증

JDK 21과 Android SDK를 설정한 뒤 Android 프로젝트에서 실행한다.

```
./gradlew :app:assembleJinaDebug
./gradlew :app:testJinaDebugUnitTest --tests 'ai.openclaw.app.Jina*'
```

APK: `app/build/outputs/apk/jina/debug/openclaw-0.1.2-v4-jina-debug.apk`

검증 범위는 origin/미디어 권한·화면 해제·Activity 소유권·인증서 일치·게이트웨이 연결 및
노드 호출 계약이다. 일반 play 변형 컴파일과 음성 모델/JNI 보존도 검사한다.
`JinaTlsInstrumentation`은 테스트 APK에만 있으며 HTTPS 응답·WSS 미인증 거절과 호스트별
신뢰 범위를 검사한다. 실제 접속 열쇠나 집 제어는 사용하지 않는다.

이 검사는 실제 폰의 모든 앱 조작이 완성됐다는 뜻은 아니다. 페어링·접근성·서버 도구 연결의
실기기 확인은 별도로 필요하다. 빌드 provenance는 소스 커밋과 APK SHA-256을 함께 기록한다.
