# 일정 등록 API (명세, v1)

> 상태: [받은 일정 폴더](#2-받은-일정-폴더-어느-기기든)는 구현되어 있고(`core/src/intake.rs`, `src-tauri/src/schedule_intake.rs`),
> 첫 보내는 앱은 [갤럭시 워치 메모](WATCH.md)입니다(워치 → Data Layer → 폰 앱 → 이 폴더).
> 안드로이드 인텐트(경로 1)와 동기화 채널 메시지(경로 3)는 아직 명세만 있습니다.

## 목표

- **PC에서 만든 일정은 폰에 자동으로** 나타납니다. 일정은 vault 노트 안의 할일 줄이라, 동기화(현재 Git, 앞으로 블루투스)가
  노트를 옮기면 따로 할 일이 없습니다. 이 API는 그 밖의 **외부 앱**이 일정을 넣는 입구입니다.
- 원본은 언제나 vault의 마크다운입니다. 받은 일정은 아래 [vault에 적는 형식](#vault에-적는-형식)의 한 줄이 되고,
  그 뒤로는 손으로 쓴 일정과 똑같이 캘린더·할일·위젯·알림에 나옵니다.
- 같은 일정을 두 번 보내도 한 번만 적힙니다(`id`로 판별).
- 녹음 원문·대화 내용은 일정에 넣지 않습니다. 필요하면 보내는 앱이 자기 저장소에 두고 `source.ref`로 가리킵니다.

## 일정 항목 (JSON)

한 항목은 일정 하나입니다. JSON Schema: [`schedule-intake.schema.json`](schedule-intake.schema.json)

```json
{
  "v": 1,
  "id": "w-20261210-7f3a9c",
  "title": "치과 예약",
  "date": "2026-12-10",
  "start": "14:00",
  "end": "15:00",
  "remind": "2026-12-10T13:30",
  "location": "대전 ○○치과",
  "notes": "스케일링, 보험증 챙기기",
  "keywords": ["치과", "예약"],
  "tags": ["일정/건강"],
  "repeat": null,
  "confidence": 0.82,
  "source": { "app": "rusidian-watch", "device": "galaxy-watch", "created": "2026-12-08T16:20:31+09:00", "ref": "rec-0192" }
}
```

| 필드 | 필수 | 설명 |
|------|------|------|
| `v` | ✓ | 형식 버전. 지금은 `1`. 모르는 버전은 받지 않고 오류로 돌려줌 |
| `id` | ✓ | 보내는 쪽이 정하는 고유 값, `[A-Za-z0-9_-]` 1~64자. 같은 `id`가 이미 vault에 있으면 건너뜀(또는 `op: "update"`면 고침) |
| `kind` |  | `"event"`(기본, 일정) 또는 `"task"`(할 일). 할 일은 `#할일/자동`이 붙고 날짜(마감일)가 없어도 됨 |
| `title` | ✓ | 일정 이름. 줄바꿈 없음, 200자까지 |
| `date` | ✓ | `YYYY-MM-DD` (현지 날짜). `kind: "task"`면 없어도 됨 |
| `start`, `end` |  | `HH:MM` 24시간. `end`만 있으면 무시. 없으면 하루 종일 일정. 시각이 있으면 `date`도 있어야 함 |
| `remind` |  | `YYYY-MM-DDTHH:MM` 알림 시각. 없으면 `start`가 있을 때 그 시각을 `⏰`로 적음 |
| `location`, `notes` |  | 짧은 글. `notes`는 일정 줄 아래 들여쓴 줄로 들어감 |
| `keywords` |  | 추출한 핵심어. 검색용으로 `notes` 끝에 남김 (태그로 만들지 않음) |
| `tags` |  | 붙일 태그(`#` 없이). 받은 일정에는 늘 `#일정/자동`(할 일은 `#할일/자동`)이 붙음 |
| `repeat` |  | Tasks 플러그인 반복 규칙 문장: `"every week"`, `"every month on the 15th"` |
| `confidence` |  | 0~1. 추출이 확실하지 않으면(기본 0.6 미만) `#확인필요` 태그를 붙여 사람이 확인하게 함 |
| `op` |  | `"add"`(기본), `"update"`(같은 `id`의 줄을 고침), `"cancel"`(같은 `id`의 줄을 취소 표시 `[-]`로) |
| `source` |  | 보낸 앱·기기·만든 시각·원본 참조. vault에는 `app`만 남김 |

제목·장소·메모에 들어 있는 Tasks 필드 기호(`📅`, `🆔`, `⏰` …)는 지우고 적습니다. 그래야 받은 글이 날짜나 id를 바꾸지 못합니다.

여러 개를 한 번에 보낼 때는 배열(`[ {...}, {...} ]`)이나 줄마다 한 항목(JSON Lines, `.jsonl`)으로 보냅니다.

## vault에 적는 형식

받은 일정은 설정한 노트(기본 `일정/받은 일정.md`, 또는 그 날짜의 데일리 노트)에 Obsidian Tasks 형식 한 줄로 덧붙입니다.

```markdown
- [ ] 14:00 - 15:00 치과 예약 @대전 ○○치과 📅 2026-12-10 ⏰ 2026-12-10 13:30 #일정/자동 #일정/건강 🆔 w-20261210-7f3a9c
    - 스케일링, 보험증 챙기기 (키워드: 치과, 예약 · rusidian-watch)
```

- 시간은 줄 앞 `HH:MM - HH:MM`(Day Planner 형식), 날짜는 `📅`, 알림은 `⏰`(Reminder 형식) — 지금 Rusidian이 읽는 형식 그대로입니다.
- `🆔`는 Tasks 플러그인의 id 필드라 Obsidian에서도 깨지지 않고, 중복·고침·취소를 찾는 데 씁니다.
- `confidence`가 낮으면 `#확인필요`가 붙고, 할일 화면에서 따로 모아 볼 수 있게 합니다.

## 보내는 경로

### 1. 안드로이드 인텐트 (워치 앱의 폰 쪽 → Rusidian)

워치는 Wear OS Data Layer로 자기 폰 앱에 보내고, 그 폰 앱이 Rusidian에 인텐트를 보냅니다.

- 액션: `com.rusidian.app.action.ADD_SCHEDULE`
- 패키지: `com.rusidian.app` (명시적 인텐트만 받음)
- 엑스트라: `com.rusidian.app.extra.JSON` — 항목 하나나 배열의 JSON 문자열
- 결과: `startActivityForResult`/`registerForActivityResult`로 보내면 `RESULT_OK`와 엑스트라
  `com.rusidian.app.extra.RESULT`(아래 응답 JSON)를 돌려줌. 화면 없이 보내려면 같은 액션의 브로드캐스트(앱이 꺼져 있으면 받은 함에 쌓아 두고 다음에 켤 때 적음)
- 보안: 처음 보내는 앱은 Rusidian이 한 번 묻고(“○○ 앱이 일정을 넣으려 합니다”), 허용한 패키지 이름과 서명만 기억해 그 뒤로는 묻지 않음

### 2. 받은 일정 폴더 (어느 기기든)

vault 안 `.rusidian/inbox/` 폴더에 `*.json`/`*.jsonl` 파일을 두면, Rusidian(PC·폰)이 읽어서 적은 뒤 `.rusidian/inbox/done/`으로 옮깁니다.
동기화가 이 폴더도 옮기므로, 네트워크 API 없이 어떤 도구든 파일만 쓰면 됩니다. 읽지 못한 파일은 `.rusidian/inbox/error/`로 옮기고 이유를 `*.error.txt`로 남깁니다.

### 3. PC 동기화 채널 (블루투스 동기화 이후)

블루투스로 짝지은 PC와 폰은 노트 파일을 주고받으므로 일정도 따라갑니다. 앞으로 동기화 프로토콜에 `schedule` 메시지(위 항목 배열)를
더해, 폰에 들어온 일정을 PC에 바로(노트 파일보다 먼저) 알릴 수 있게 남겨 둡니다.

## 응답

```json
{ "v": 1, "results": [ { "id": "w-20261210-7f3a9c", "status": "added", "path": "일정/받은 일정.md", "line": 12 } ] }
```

`status`: `added` · `updated` · `cancelled` · `duplicate`(같은 `id`가 있어 건너뜀) · `invalid`(이유는 `error`) · `pending`(앱이 꺼져 있어 받은 함에 쌓음)
