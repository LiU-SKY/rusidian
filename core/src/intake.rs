//! Schedules and to-dos other apps hand to Rusidian (docs/SCHEDULE_API.md).
//!
//! An item is JSON (one object, an array, or JSON Lines). Each becomes one
//! Obsidian Tasks line in a note, tagged `🆔 <id>` so sending it again
//! changes nothing, `op: "update"` rewrites it and `op: "cancel"` marks it
//! `[-]`. From then on it is an ordinary task: calendar, to-dos, reminders.
//!
//! The watch app (`gen/android/wear`) is the first sender: a spoken memo,
//! transcribed and cut into schedules (`kind: "event"`) and to-dos
//! (`kind: "task"`, which may have no date).

use crate::date::Date;
use regex::Regex;
use serde::Deserialize;
use std::sync::LazyLock;

/// The note received items go to unless the caller picks another.
pub const DEFAULT_NOTE: &str = "일정/받은 일정.md";
/// The folder, inside the vault, other apps drop item files into.
pub const INBOX_DIR: &str = ".rusidian/inbox";
/// Below this the line gets `#확인필요`, so a person looks at it.
const SURE: f64 = 0.6;

#[derive(Deserialize, Debug, Clone, PartialEq)]
#[serde(deny_unknown_fields)]
pub struct Item {
    pub v: u32,
    pub id: String,
    #[serde(default)]
    pub op: Op,
    #[serde(default)]
    pub kind: Kind,
    pub title: String,
    /// Required for an event; a to-do may have none.
    pub date: Option<String>,
    pub start: Option<String>,
    pub end: Option<String>,
    pub remind: Option<String>,
    pub location: Option<String>,
    pub notes: Option<String>,
    #[serde(default)]
    pub keywords: Vec<String>,
    #[serde(default)]
    pub tags: Vec<String>,
    pub repeat: Option<String>,
    pub confidence: Option<f64>,
    pub source: Option<Source>,
}

#[derive(Deserialize, Debug, Clone, Copy, PartialEq, Eq, Default)]
#[serde(rename_all = "lowercase")]
pub enum Op {
    #[default]
    Add,
    Update,
    Cancel,
}

#[derive(Deserialize, Debug, Clone, Copy, PartialEq, Eq, Default)]
#[serde(rename_all = "lowercase")]
pub enum Kind {
    /// A schedule: has a date, maybe a time.
    #[default]
    Event,
    /// Something to do: a date is its due date, if any.
    Task,
}

#[derive(Deserialize, Debug, Clone, PartialEq, Default)]
#[serde(deny_unknown_fields)]
pub struct Source {
    pub app: Option<String>,
    pub device: Option<String>,
    pub created: Option<String>,
    #[serde(rename = "ref")]
    pub reference: Option<String>,
}

/// What happened to one item.
#[derive(serde::Serialize, Debug, Clone, PartialEq)]
pub struct Outcome {
    pub id: String,
    /// `added`, `updated`, `cancelled`, `duplicate` or `invalid`.
    pub status: &'static str,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
    /// The item's title, for the message the user sees.
    pub title: String,
}

fn re(s: &str) -> Regex {
    Regex::new(s).unwrap()
}

static ID: LazyLock<Regex> = LazyLock::new(|| re(r"^[A-Za-z0-9_-]{1,64}$"));
static DATE: LazyLock<Regex> = LazyLock::new(|| re(r"^\d{4}-\d{2}-\d{2}$"));
static TIME: LazyLock<Regex> = LazyLock::new(|| re(r"^([01]\d|2[0-3]):[0-5]\d$"));
static REMIND: LazyLock<Regex> = LazyLock::new(|| re(r"^(\d{4}-\d{2}-\d{2})T(([01]\d|2[0-3]):[0-5]\d)$"));
static TAG: LazyLock<Regex> = LazyLock::new(|| re(r"^[\p{L}\p{N}_/-]+$"));
static REPEAT: LazyLock<Regex> = LazyLock::new(|| re(r"^[a-zA-Z0-9, ]+$"));
/// Task fields a free-text field must not carry, or the line would read wrong.
static MARKERS: LazyLock<Regex> = LazyLock::new(|| re(r"[📅⏳🛫➕✅❌🔁🆔⛔🏁⏰🔺⏫🔼🔽⏬]|\[\w+::|\^[a-zA-Z0-9-]+\s*$"));
static TASK_LINE: LazyLock<Regex> = LazyLock::new(|| re(r"^(\s*[-*+] \[)(.)(\] .*)$"));

/// Parse a payload: one item, an array of items, or one item per line.
/// Items that do not parse come back as errors with their position, so
/// the rest still goes in.
pub fn parse_payload(text: &str) -> Vec<Result<Item, String>> {
    let text = text.trim_start_matches('\u{feff}').trim();
    if text.is_empty() {
        return Vec::new();
    }
    if text.starts_with('[') {
        return match serde_json::from_str::<Vec<serde_json::Value>>(text) {
            Ok(values) => values
                .into_iter()
                .enumerate()
                .map(|(i, v)| serde_json::from_value::<Item>(v).map_err(|e| format!("{}번째 항목: {e}", i + 1)))
                .collect(),
            Err(e) => vec![Err(format!("JSON을 읽을 수 없습니다: {e}"))],
        };
    }
    if let Ok(item) = serde_json::from_str::<Item>(text) {
        return vec![Ok(item)];
    }
    text.lines()
        .enumerate()
        .filter(|(_, l)| !l.trim().is_empty())
        .map(|(i, l)| serde_json::from_str::<Item>(l).map_err(|e| format!("{}번째 줄: {e}", i + 1)))
        .collect()
}

/// Free text for one line: no newlines, no task fields, trimmed, at most `max` characters.
fn clean(s: &str, max: usize) -> String {
    let no_fields = MARKERS.replace_all(s, " ");
    let one = no_fields.split_whitespace().collect::<Vec<_>>().join(" ");
    one.chars().take(max).collect()
}

/// Why the item can't be written, if it can't.
pub fn validate(item: &Item) -> Result<(), String> {
    if item.v != 1 {
        return Err(format!("모르는 형식 버전입니다: {}", item.v));
    }
    if !ID.is_match(&item.id) {
        return Err("id는 영문·숫자·_·- 1~64자여야 합니다.".into());
    }
    if item.op == Op::Cancel {
        return Ok(());
    }
    if item.title.contains(['\r', '\n']) || item.title.chars().count() > 200 || clean(&item.title, 200).is_empty() {
        return Err("제목이 비었거나 너무 깁니다(한 줄, 200자까지).".into());
    }
    match &item.date {
        Some(d) if !DATE.is_match(d) || Date::parse(d).is_none() => return Err(format!("날짜가 올바르지 않습니다: {d}")),
        None if item.kind == Kind::Event => return Err("일정에는 날짜가 있어야 합니다.".into()),
        _ => {}
    }
    for t in [&item.start, &item.end].into_iter().flatten() {
        if !TIME.is_match(t) {
            return Err(format!("시각이 올바르지 않습니다: {t}"));
        }
    }
    if let Some(r) = &item.remind {
        let ok = REMIND.captures(r).is_some_and(|c| Date::parse(&c[1]).is_some());
        if !ok {
            return Err(format!("알림 시각이 올바르지 않습니다: {r}"));
        }
    }
    if item.start.is_some() && item.date.is_none() {
        return Err("시각이 있으면 날짜도 있어야 합니다.".into());
    }
    if let Some(t) = item.tags.iter().find(|t| !TAG.is_match(t)) {
        return Err(format!("태그가 올바르지 않습니다: {t}"));
    }
    if let Some(r) = item.repeat.as_deref().filter(|r| !r.is_empty() && !REPEAT.is_match(r)) {
        return Err(format!("반복 규칙이 올바르지 않습니다: {r}"));
    }
    if item.confidence.is_some_and(|c| !(0.0..=1.0).contains(&c)) {
        return Err("confidence는 0~1이어야 합니다.".into());
    }
    Ok(())
}

/// The item as note lines: the task line, then an indented line with its
/// notes and keywords when it has any. Call [`validate`] first.
pub fn render(item: &Item) -> Vec<String> {
    let mut parts: Vec<String> = Vec::new();
    match (&item.start, &item.end) {
        (Some(s), Some(e)) => parts.push(format!("{s} - {e}")),
        (Some(s), None) => parts.push(s.clone()),
        _ => {}
    }
    parts.push(clean(&item.title, 200));
    if let Some(l) = item.location.as_deref().map(|l| clean(l, 200)).filter(|l| !l.is_empty()) {
        parts.push(format!("@{l}"));
    }
    if let Some(r) = item.repeat.as_deref().filter(|r| !r.trim().is_empty()) {
        parts.push(format!("🔁 {}", r.trim()));
    }
    if let Some(d) = &item.date {
        parts.push(format!("📅 {d}"));
    }
    let remind = match (&item.remind, &item.date, &item.start) {
        (Some(r), _, _) => Some(r.replacen('T', " ", 1)),
        // The app reminds only of `⏰` times: a timed event gets one at its start.
        (None, Some(d), Some(s)) => Some(format!("{d} {s}")),
        _ => None,
    };
    if let Some(r) = remind {
        parts.push(format!("⏰ {r}"));
    }
    let auto = if item.kind == Kind::Task { "할일/자동" } else { "일정/자동" };
    let mut tags = vec![auto.to_string()];
    for t in &item.tags {
        if !tags.contains(t) {
            tags.push(t.clone());
        }
    }
    if item.confidence.is_some_and(|c| c < SURE) {
        tags.push("확인필요".into());
    }
    parts.extend(tags.iter().map(|t| format!("#{t}")));
    parts.push(format!("🆔 {}", item.id));
    let mut lines = vec![format!("- [ ] {}", parts.join(" "))];

    let notes = item.notes.as_deref().map(|n| clean(n, 2000)).unwrap_or_default();
    let keywords: Vec<String> = item.keywords.iter().map(|k| clean(k, 40)).filter(|k| !k.is_empty()).take(20).collect();
    let app = item.source.as_ref().and_then(|s| s.app.as_deref()).map(|a| clean(a, 60)).filter(|a| !a.is_empty());
    let mut tail: Vec<String> = Vec::new();
    if !keywords.is_empty() {
        tail.push(format!("키워드: {}", keywords.join(", ")));
    }
    tail.extend(app);
    let sub = match (notes.is_empty(), tail.is_empty()) {
        (true, true) => None,
        (false, true) => Some(notes),
        (true, false) => Some(tail.join(" · ")),
        (false, false) => Some(format!("{notes} ({})", tail.join(" · "))),
    };
    if let Some(s) = sub {
        lines.push(format!("    - {s}"));
    }
    lines
}

/// The line range (start, end exclusive) of the task with this id and its
/// indented lines below it.
fn find_block(lines: &[&str], id: &str) -> Option<(usize, usize)> {
    let needle = re(&format!(r"🆔\u{{fe0f}}?\s*{}(?:\s|$)", regex::escape(id)));
    let start = lines.iter().position(|l| TASK_LINE.is_match(l) && needle.is_match(l))?;
    let indent = |l: &str| l.len() - l.trim_start().len();
    let base = indent(lines[start]);
    let mut end = start + 1;
    while end < lines.len() && !lines[end].trim().is_empty() && indent(lines[end]) > base {
        end += 1;
    }
    Some((start, end))
}

fn join(lines: &[String], trailing_newline: bool) -> String {
    let mut out = lines.join("\n");
    if trailing_newline && !out.is_empty() {
        out.push('\n');
    }
    out
}

/// Apply one item to a note's text. `note_text` is `None` for a note that
/// doesn't exist yet (then `title` heads the new note).
pub fn apply(note_text: &str, item: &Item) -> (String, Outcome) {
    let outcome = |status: &'static str, error: Option<String>| Outcome {
        id: item.id.clone(),
        status,
        error,
        title: item.title.clone(),
    };
    if let Err(e) = validate(item) {
        return (note_text.to_string(), outcome("invalid", Some(e)));
    }
    let lines: Vec<&str> = note_text.lines().collect();
    let trailing = note_text.ends_with('\n') || note_text.is_empty();
    let found = find_block(&lines, &item.id);
    let mut owned: Vec<String> = lines.iter().map(|s| s.to_string()).collect();
    match (item.op, found) {
        (Op::Add, Some(_)) => (note_text.to_string(), outcome("duplicate", None)),
        (Op::Add, None) | (Op::Update, None) => {
            let mut text = note_text.to_string();
            for l in render(item) {
                text = crate::daily::append_line(&text, &l);
            }
            (text, outcome("added", None))
        }
        (Op::Update, Some((s, e))) => {
            let mut new = render(item);
            // Keep whatever the user did with it (done, in progress…).
            if let (Some(old), Some(fresh)) = (TASK_LINE.captures(&owned[s]), TASK_LINE.captures(&new[0])) {
                new[0] = format!("{}{}{}", &fresh[1], &old[2], &fresh[3]);
                let prefix = &owned[s][..owned[s].len() - owned[s].trim_start().len()];
                new[0] = format!("{prefix}{}", new[0]);
            }
            owned.splice(s..e, new);
            (join(&owned, trailing), outcome("updated", None))
        }
        (Op::Cancel, Some((s, _))) => {
            owned[s] = TASK_LINE.replace(&owned[s], "${1}-${3}").into_owned();
            (join(&owned, trailing), outcome("cancelled", None))
        }
        (Op::Cancel, None) => (note_text.to_string(), outcome("invalid", Some("취소할 일정을 찾지 못했습니다.".into()))),
    }
}

/// Apply every item of one payload, in order.
pub fn apply_all(note_text: &str, payload: &str) -> (String, Vec<Outcome>) {
    let mut text = note_text.to_string();
    let mut out = Vec::new();
    for (i, parsed) in parse_payload(payload).into_iter().enumerate() {
        match parsed {
            Ok(item) => {
                let (t, o) = apply(&text, &item);
                text = t;
                out.push(o);
            }
            Err(e) => out.push(Outcome {
                id: format!("#{}", i + 1),
                status: "invalid",
                error: Some(e),
                title: String::new(),
            }),
        }
    }
    (text, out)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::tasks::parse_tasks;

    const DENTIST: &str = r#"{
      "v": 1, "id": "w-20261210-7f3a9c", "title": "치과 예약", "date": "2026-12-10",
      "start": "14:00", "end": "15:00", "remind": "2026-12-10T13:30",
      "location": "대전 ○○치과", "notes": "스케일링, 보험증 챙기기",
      "keywords": ["치과", "예약"], "tags": ["일정/건강"], "repeat": null, "confidence": 0.82,
      "source": { "app": "rusidian-watch", "device": "galaxy-watch", "created": "2026-12-08T16:20:31+09:00", "ref": "rec-0192" }
    }"#;

    #[test]
    fn renders_the_spec_example() {
        let (text, out) = apply_all("# 받은 일정\n", DENTIST);
        assert_eq!(out[0].status, "added");
        assert_eq!(
            text,
            "# 받은 일정\n- [ ] 14:00 - 15:00 치과 예약 @대전 ○○치과 📅 2026-12-10 ⏰ 2026-12-10 13:30 #일정/자동 #일정/건강 🆔 w-20261210-7f3a9c\n    - 스케일링, 보험증 챙기기 (키워드: 치과, 예약 · rusidian-watch)\n"
        );
        // Rusidian reads it back as a timed, dated task with a reminder.
        let t = &parse_tasks(&text)[0];
        assert_eq!(t.time.as_deref(), Some("14:00"));
        assert_eq!(t.end_time.as_deref(), Some("15:00"));
        assert_eq!(t.due.as_deref(), Some("2026-12-10"));
        assert_eq!(t.reminder.as_deref(), Some("2026-12-10 13:30"));
    }

    #[test]
    fn same_id_twice_is_written_once() {
        let (text, _) = apply_all("", DENTIST);
        let (again, out) = apply_all(&text, DENTIST);
        assert_eq!(out[0].status, "duplicate");
        assert_eq!(again, text);
    }

    #[test]
    fn update_keeps_the_checkbox_and_cancel_marks_it() {
        let (text, _) = apply_all("", DENTIST);
        let done = text.replacen("- [ ]", "- [x]", 1);
        let upd = DENTIST.replacen("\"v\": 1,", "\"v\": 1, \"op\": \"update\",", 1).replace("14:00", "16:00");
        let (text, out) = apply_all(&done, &upd);
        assert_eq!(out[0].status, "updated");
        assert!(text.starts_with("- [x] 16:00 - 15:00 치과 예약"), "{text}");
        assert_eq!(text.lines().count(), 2, "{text}");
        let (text, out) = apply_all(&text, r#"{"v":1,"id":"w-20261210-7f3a9c","op":"cancel","title":"x"}"#);
        assert_eq!(out[0].status, "cancelled");
        assert!(text.starts_with("- [-] 16:00"), "{text}");
    }

    #[test]
    fn todo_without_a_date_and_unsure_items() {
        let payload = r#"
{"v":1,"id":"t1","kind":"task","title":"보고서 제출하기","confidence":0.4,"keywords":["보고서"]}
{"v":1,"id":"t2","title":"날짜 없는 일정"}
"#;
        let (text, out) = apply_all("", payload);
        assert_eq!(out[0].status, "added");
        assert_eq!(out[1].status, "invalid");
        assert_eq!(text, "- [ ] 보고서 제출하기 #할일/자동 #확인필요 🆔 t1\n    - 키워드: 보고서\n");
        assert!(parse_tasks(&text)[0].due.is_none());
    }

    #[test]
    fn arrays_and_bad_input() {
        let (_, out) = apply_all("", r#"[{"v":1,"id":"a","title":"A","date":"2026-01-01"}, {"v":2,"id":"b","title":"B","date":"2026-01-01"}, 3]"#);
        let st: Vec<_> = out.iter().map(|o| o.status).collect();
        assert_eq!(st, ["added", "invalid", "invalid"]);
        let (_, out) = apply_all("", r#"{"v":1,"id":"a b","title":"A","date":"2026-01-01"}"#);
        assert_eq!(out[0].status, "invalid");
        let (_, out) = apply_all("", r#"{"v":1,"id":"a","title":"A","date":"2026-02-30"}"#);
        assert_eq!(out[0].status, "invalid");
        let (_, out) = apply_all("", r#"{"v":1,"id":"a","title":"A","date":"2026-01-01","extra":1}"#);
        assert_eq!(out[0].status, "invalid");
    }

    /// Exactly what the watch app sends (wear/ScheduleJsonTest.eventAndTask).
    #[test]
    fn watch_payload() {
        let payload = r#"[{"v":1,"id":"w1-1","kind":"event","title":"치과 예약","date":"2026-12-16","start":"15:00","remind":"2026-12-16T14:30","keywords":["치과","예약"],"confidence":0.95,"source":{"app":"rusidian-watch","device":"galaxy-watch","created":"2026-12-15T10:00+09:00","ref":"w1"}},{"v":1,"id":"w1-2","kind":"task","title":"우유 사기","keywords":["우유"],"confidence":0.60,"source":{"app":"rusidian-watch","device":"galaxy-watch","created":"2026-12-15T10:00+09:00","ref":"w1"}}]"#;
        let (text, out) = apply_all("", payload);
        assert!(out.iter().all(|o| o.status == "added"), "{out:?}");
        assert_eq!(
            text,
            "- [ ] 15:00 치과 예약 📅 2026-12-16 ⏰ 2026-12-16 14:30 #일정/자동 🆔 w1-1\n    - 키워드: 치과, 예약 · rusidian-watch\n\
             - [ ] 우유 사기 #할일/자동 🆔 w1-2\n    - 키워드: 우유 · rusidian-watch\n"
        );
    }

    #[test]
    fn free_text_cannot_inject_task_fields() {
        let (text, _) = apply_all("", r#"{"v":1,"id":"a","title":"회의 📅 2030-01-01 🆔 zzz","date":"2026-01-01"}"#);
        assert_eq!(text, "- [ ] 회의 2030-01-01 zzz 📅 2026-01-01 #일정/자동 🆔 a\n");
        assert_eq!(parse_tasks(&text)[0].due.as_deref(), Some("2026-01-01"));
    }
}
