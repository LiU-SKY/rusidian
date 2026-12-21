# 갤럭시 워치 메모 (Rusidian 메모)

워치의 **측면 버튼을 두 번 누르고 말하면**, 말한 내용에서 일정과 할 일을 찾아 Rusidian에 넣는 작은 워치 앱입니다.

```
버튼 두 번 → 녹음(화면에 빨간 점·시간, 화면이 꺼져도 계속) → 버튼 두 번이나 "끝내기"로 끝
→ 글로 바꾸기(워치의 음성 인식) → 일정·할 일·키워드 찾기 → 확인하고 [등록]
→ 폰의 Rusidian → vault의 `일정/받은 일정.md`에 할일 줄로
```

예: “내일 오후 3시에 치과 예약 있어 그리고 금요일까지 보고서 제출해야 돼” →

```markdown
- [ ] 15:00 치과 예약 📅 2026-12-16 ⏰ 2026-12-16 14:30 #일정/자동 🆔 w20261215…-1
    - 키워드: 치과, 예약 · rusidian-watch
- [ ] 보고서 제출하기 📅 2026-12-18 #할일/자동 🆔 w20261215…-2
    - 키워드: 보고서 · rusidian-watch
```

그 뒤로는 손으로 쓴 일정과 같습니다: 캘린더·할일 화면·알림(⏰, 시각이 있는 일정은 30분 전)에 나옵니다.

## 설치

워치 앱은 Play 스토어에 없어서 한 번 직접 설치합니다(폰 앱처럼 업데이트도 같은 방법).

1. [릴리스](https://github.com/LiU-SKY/rusidian/releases/latest)에서 `Rusidian_<버전>_galaxy-watch.apk`를 PC에 받습니다
   (또는 Actions 실행 결과의 `rusidian-wear`). **폰 앱도 같은 릴리스(같은 서명 키)여야** 둘이 서로를 찾습니다.
2. 워치: 설정 → 애플리케이션 정보 → 소프트웨어 정보 → **소프트웨어 버전**을 7번 눌러 개발자 옵션을 켜고,
   설정 → 개발자 옵션 → **ADB 디버깅**, **무선 디버깅**을 켭니다. 무선 디버깅 → **새 기기 등록**에 나오는 IP·포트·코드로:

   ```powershell
   adb pair 192.168.0.12:41234
   ```
   ```powershell
   adb connect 192.168.0.12:5555
   ```
   ```powershell
   adb install Rusidian_0.6.3_galaxy-watch.apk
   ```
   (파일 이름은 받은 것으로. PC와 워치가 같은 Wi‑Fi여야 하고, `adb`는 Android SDK Platform-Tools에 들어 있습니다.)
3. 워치: 설정 → 고급 기능 → **버튼(키) 사용자 지정** → **두 번 누르기** → **앱 열기** → **Rusidian 메모** (One UI Watch 버전마다 이름이 조금 다릅니다).
4. 처음 한 번 마이크 권한을 허용합니다.

## 쓰기

- **버튼 두 번**: 녹음 시작(짧게 진동). 끝낼 때까지 계속 녹음합니다. 손목을 내려 화면이 꺼지거나 다른 앱으로
  가도 이어지고, 알림에 "녹음 중"과 시간이 보입니다.
- 끝내기: 다시 **버튼 두 번**, 화면의 **끝내기**, 또는 알림의 **끝내기**. 끝낸 뒤에야 글로 바꿉니다.
  잊고 두면 2시간에서 저절로 멈추고 "녹음이 끝났어요" 알림을 남깁니다(탭하면 변환).
- 글로 바꾸는 동안에는 화면이 켜져 있습니다(꺼지면 워치가 절전에 들어가 인식이 멈춥니다). 5분 녹음에 1분쯤 걸립니다.
- 찾은 일정·할 일이 카드로 나옵니다. **카드를 탭하면 뺍니다**(취소선). 베젤/크라운으로 스크롤.
  **등록**을 누르면 폰으로 보냅니다. 아무것도 못 찾으면 **할 일로 등록**으로 말한 내용을 통째로 할 일 하나로 넣을 수 있습니다(`#확인필요`).
- 폰이 멀리 있어도 됩니다: 워치가 갖고 있다가 연결되면 보냅니다. 폰이 받으면 워치에 “폰에 도착했어요”가 뜹니다.
- 폰의 Rusidian은 앱을 열 때와 열려 있는 동안 30초마다 받은 일정을 노트에 적습니다(“워치에서 일정·할 일 N건을 받았습니다”).
  PC와 블루투스로 동기화하면 `일정/받은 일정.md`가 PC로도 갑니다(동기화 폴더에 `일정`이 들어 있어야 함).

## 무엇을 알아듣나

규칙으로 찾습니다(모델·서버 없음, `Extractor.kt`). 확실하지 않으면 `#확인필요`가 붙습니다.

| 종류 | 예 |
|------|----|
| 날짜 | 오늘, 내일, 모레, 글피, 금요일, 이번 주/다음 주 수요일, 주말, 12월 24일, 2027년 1월 5일, 12/24, 25일, 3일 뒤, 2주 후, 다음 달 3일, 다음 주까지 |
| 시각 | 3시, 오후 3시 반, 저녁 7시부터 9시까지, 15:30, 두 시 삼십 분, 정오, 한 시간 뒤, 30분 후 (오전/오후 없이 1~6시는 오후로 봄) |
| 할 일 | “…해야 돼/해/함”, “잊지 말고 …”, “…까지”(마감), “…하자”, 챙기기 → 제목은 “보고서 제출하기”, “우유 사기”처럼 |
| 일정 | 약속·회의·미팅·예약·수업·시험·면접·병원·치과·생일·모임 …, “…있어”, “…하기로 했어”, 또는 시각이 있는 말 |
| 장소 | “강남역에서 …” → `@강남역` |
| 나누기 | “그리고”, “그 다음에”, “…있고”, 문장 끝 — 한 번에 여러 개를 말해도 됩니다 |

날짜·시각이나 약속·할 일 말이 없는 문장(“오늘 날씨 좋네”)은 건너뜁니다.

## 음성 인식(STT)과 개인정보

- **Wear OS 4 이상**(갤럭시 워치4 업데이트 이후, 워치5·6·7…): 녹음 파일을 워치의 음성 인식기가 읽습니다.
  워치의 Google 인식기는 8초가 넘는 파일을 한 번에 받지 않아서(“서버에 닿지 못했어요”로 바로 거절),
  녹음을 7.5초 이하 조각으로 나눠(조용한 순간에서 자름) 차례로 읽고 이어 붙입니다.
  **기기 안 인식기**(인터넷 없이)를 먼저 쓰고, 한국어 모델이 없으면 내려받기를 요청한 뒤 **기본 인식기**(보통 Google, 인터넷을 쓸 수 있음)로 넘어갑니다.
- 그래도 안 되면 “직접 말하기”로 시스템 음성 입력 화면을 씁니다(Wear OS 3 워치는 처음부터 이 방법).
- 녹음 파일은 워치의 앱 캐시에 마지막 하나만 남고 다음 녹음이 덮어씁니다. **녹음과 말한 원문은 폰·vault로 보내지 않습니다**:
  보내는 것은 찾은 일정(제목·날짜·시각·장소·키워드)뿐입니다(SCHEDULE_API.md 원칙).
- 워치 → 폰은 Wear OS Data Layer(블루투스/Wi‑Fi, Google Play 서비스)로, 같은 패키지 이름·같은 서명 키의 앱끼리만 주고받습니다.

## 구조

| 위치 | 하는 일 |
|------|---------|
| `src-tauri/gen/android/wear/` | 워치 앱 모듈(`com.rusidian.app`, 폰 앱과 같은 패키지·키) |
| `wear/…/MainActivity.kt` | 화면 하나: 녹음 → 변환 → 확인 → 보냄 |
| `wear/…/Recorder.kt` | 16 kHz 모노 PCM 녹음, 소리 크기 |
| `wear/…/RecordingService.kt` | 녹음을 붙잡는 포그라운드 서비스(마이크): 화면이 꺼져도 계속, "녹음 중" 알림 |
| `wear/…/Transcriber.kt` | 파일 → 글(SpeechRecognizer, `EXTRA_AUDIO_SOURCE`, 긴 메모는 segmented session) |
| `wear/…/Extractor.kt` | 글 → 일정·할 일·키워드 (JVM 테스트: `wear/src/test`) |
| `wear/…/ScheduleJson.kt`, `Phone.kt` | [일정 등록 API](SCHEDULE_API.md) JSON, Data Layer로 보내기 |
| `app/…/WatchScheduleService.kt` | 폰: 받은 JSON을 vault의 `.rusidian/inbox/`에 저장, 워치에 도착 알림 |
| `src-tauri/src/schedule_intake.rs`, `core/src/intake.rs` | PC·폰: `.rusidian/inbox/`를 읽어 `일정/받은 일정.md`에 적고 `done/`(실패는 `error/`)으로 옮김 |

빌드: GitHub Actions **Android**가 폰 APK 다음에 `./gradlew :wear:testDebugUnitTest :wear:assembleRelease`로 만듭니다.
직접 하려면 폰 앱을 한 번 `npx tauri android build` 한 뒤(생성 파일이 있어야 gradle 설정이 됨) `src-tauri/gen/android`에서 같은 명령을 실행합니다.

### 에뮬레이터로 시험하기

폰 앱을 빌드하지 않고 워치 앱만 확인하려면, `src-tauri/gen/android`에 빈 `tauri.settings.gradle`과
`app/tauri.build.gradle.kts`를 잠시 만들고(`local.properties`에는 `sdk.dir`) `./gradlew :wear:assembleDebug`를 실행합니다.
시험이 끝나면 두 빈 파일은 지웁니다.

Wear OS 에뮬레이터(`system-images;android-34;android-wear;x86_64`, `wearos_large_round`)에는 녹음 파일을 읽는
음성 인식기가 없어서, 앱이 바로 시스템 음성 입력으로 넘어갑니다. PC 마이크로 한국어를 말하기 어려우니
**디버그 빌드에서만** 다음 테스트 입력을 받습니다(릴리스 빌드는 무시):

```
adb shell "am start -n com.rusidian.app/com.rusidian.wear.MainActivity --es debug_text '내일 오후 3시 치과 예약 있어'"
adb shell am start -n com.rusidian.app/com.rusidian.wear.MainActivity --ez debug_record true
adb shell am start -n com.rusidian.app/com.rusidian.wear.MainActivity --ez debug_transcribe true
```

첫 줄은 인식 단계를 건너뛰고 그 글을 확인 화면에 띄웁니다. 둘째 줄은 인식기가 없어도 녹음 화면을 띄웁니다.
셋째 줄은 `cache/memo.pcm`(16 kHz 모노 16비트, `run-as`로 넣을 수 있음)을 다시 글로 바꿉니다. 조각마다의 결과는 `adb logcat -s RusidianStt`.
녹음 중에 같은 `am start`(추가 값 없이)를 한 번 더 보내면, 버튼을 두 번 누른 것처럼 녹음이 끝납니다.
`adb shell input keyevent KEYCODE_SLEEP`으로 화면을 끄고 `adb shell run-as com.rusidian.app ls -l cache/memo.pcm`을
두 번 보면 파일이 초당 약 32KB씩 커지는 것(녹음이 이어지는 것)을 볼 수 있습니다.
