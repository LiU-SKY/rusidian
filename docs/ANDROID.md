# 안드로이드 앱

데스크톱과 같은 앱(Tauri 2, 같은 Svelte 화면과 Rust core)을 안드로이드로 빌드합니다.
안드로이드에서만 되는 부분은 `src-tauri/gen/android/app/src/main/java/com/rusidian/app/`의 Kotlin 코드입니다.

| 파일 | 하는 일 |
|------|---------|
| `FinanceNotificationListener.kt` | 고른 은행·카드·페이 앱의 알림만 읽어 `PhoneInbox`에 덧붙임 (앱이 꺼져 있어도 동작) |
| `PhoneInbox.kt` | 앱 전용 저장소의 `phone-inbox/inbox.txt`에 `@@` 형식으로 기록(PC와 짝지었으면 동기화 때 PC로 보냄), 읽을 앱 목록 |
| `PhonePlugin.kt` | 화면(휴대폰 알림 대화상자)에서 쓰는 명령: 알림 접근 상태, 앱 목록, 고르기, 설정 열기 |
| `BtSync.kt` 외 `Bt*.kt` | PC와 블루투스 동기화 — [BLUETOOTH_SYNC.md](BLUETOOTH_SYNC.md) |
| `WatchScheduleService.kt` | 갤럭시 워치 메모 앱이 보낸 일정을 vault의 `.rusidian/inbox/`에 저장 — [WATCH.md](WATCH.md) |

Rust 쪽 `src-tauri/src/phone_local.rs`가 이 플러그인과 이어 주고, 기록은 데스크톱과 같은 `phone_inbox.rs`·`core/src/phone.rs`가 만듭니다.

## 데이터

- 알림 내용은 **폰 안에만** 있습니다: 앱 전용 저장소(다른 앱이 못 읽음)의 알림 파일 → 같은 폰의 vault에 `#자동` 기록.
  인터넷으로 보내지 않습니다. 고르지 않은 앱의 알림은 읽지도 저장하지도 않습니다.
- 처음 켜면 앱 전용 저장소에 vault(`vault/`)를 만들어 엽니다. PC와의 블루투스 동기화가 이 vault를 채웁니다.
  **앱을 지우면 이 vault도 지워지므로**, 업데이트는 지우지 말고 새 APK를 덮어 설치하세요(아래 서명 키가 같아야 됨).
- 안드로이드에는 휴지통이 없어 지운 노트는 vault의 `.trash/`로 옮깁니다(Obsidian 모바일과 같음).

## 빌드

GitHub Actions의 **Android**(`.github/workflows/android.yml`)가 main에 올릴 때마다, 또는 Actions 화면에서 직접 실행하면
arm64 APK를 만들어 실행 결과의 **Artifacts**(`rusidian-android`)에 올립니다.

직접 빌드하려면 Android Studio(SDK·NDK)를 깔고:

```bash
# 데스크톱 빌드는 cdylib를 빼 두었으므로(Windows GNU 링커 한도), 안드로이드 빌드 때만 더합니다.
# src-tauri/Cargo.toml: crate-type = ["staticlib", "cdylib", "rlib"]
npm install
npx tauri android build --apk --target aarch64
```

### 서명 키 (한 번만)

폰은 다른 키로 서명된 APK를 업데이트로 받지 않습니다. 키를 한 번 만들고 저장소 Secrets에 넣어 두세요.

```bash
keytool -genkeypair -v -keystore rusidian.jks -alias rusidian -keyalg RSA -keysize 2048 -validity 10000
base64 -w0 rusidian.jks   # PowerShell: [Convert]::ToBase64String([IO.File]::ReadAllBytes("rusidian.jks"))
```

저장소 Settings → Secrets and variables → Actions에:

- `ANDROID_KEYSTORE_BASE64` — 위 base64
- `ANDROID_KEYSTORE_PASSWORD` — 키 저장소 비밀번호(키 비밀번호도 같게)
- `ANDROID_KEY_ALIAS` — `rusidian`

`rusidian.jks`는 저장소에 올리지 말고 따로 백업합니다. 잃어버리면 앱을 지우고 다시 깔아야 합니다(폰의 vault도 지워짐).

## 설치와 알림 켜기

1. [최신 릴리스](https://github.com/LiU-SKY/rusidian/releases/latest)의 `Rusidian_<버전>_android-arm64.apk`를 폰에 받아 설치합니다(“출처를 알 수 없는 앱” 허용).
2. 재무 → **휴대폰 알림** → **알림 접근 설정 열기** → *Rusidian 가계부 알림 기록* 켜기.
   - 안드로이드 13 이상에서 “제한된 설정”이라 켜지지 않으면: 설정 → 애플리케이션 → Rusidian → 오른쪽 위 ⋮ → **제한된 설정 허용** 후 다시.
3. **알림을 읽을 앱**에서 은행·카드·페이 앱을 고릅니다(이름에 은행·카드·페이가 들어간 앱은 “금융 앱?”으로 표시).
   카드 결제가 문자로 오면 문자 앱도 고르세요. 광고·인증 문자는 기록하지 않고 건너뜁니다.
4. **저장**. 그 뒤로 온 알림은 앱을 열 때와 앱이 열려 있는 동안 30초마다 가계부에 적힙니다.

## 자동 업데이트

앱을 켜면 GitHub의 최신 릴리스를 확인하고, 더 새 APK가 있으면 내려받아 안드로이드 설치 프로그램에 넘깁니다
(`AppUpdate.kt`, 설정 → 업데이트에서도 확인). 처음 한 번은 설정 화면에서 **Rusidian이 앱을 설치하도록 허용**해야 합니다.

- 첫 업데이트(브라우저나 케이블로 깐 앱을 Rusidian이 처음 바꿀 때)와 안드로이드 11 이하에서는 안드로이드가 “업데이트할까요?”를 한 번 묻습니다.
- 그 뒤로는 안드로이드 12 이상에서 묻지 않고 설치됩니다. 설치되면 앱이 닫히고, 다시 열면 새 버전입니다.
- 안드로이드는 지금 깔린 앱과 같은 키로 서명된 APK만 업데이트로 받아들입니다. 릴리스 APK는 저장소 Secrets의 고정 키로 서명됩니다.
- 내려받기는 이 저장소 릴리스의 `…_android-arm64.apk` 주소만 받습니다. 노트는 설치 전에 저장합니다.
