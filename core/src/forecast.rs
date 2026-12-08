//! Money still to come: the fixed incomes and expenses that no record has
//! met yet, and the card bills that will be taken from the bank.
//!
//! A card bill is the card's spending in one usage period (이용기간), paid on
//! the card's payment day (결제일). Only the payment day and the day the
//! period starts are asked for; which period a payment covers follows the
//! Korean card companies' rule that a period closes about two weeks before it
//! is paid (결제일 14일 → 전월 1일~말일, 25일 → 전월 12일~당월 11일).
//!
//! The cards live in `.obsidian/rusidian.json` under "cards", next to the
//! fixed expenses, so they travel with the vault.

use crate::date::Date;
use crate::finance::{EntryKind, FinanceItem};
use crate::fixed::{self, FixedExpense};
use serde::{Deserialize, Serialize};
use std::collections::HashSet;
use std::path::Path;

const FILE: &str = "rusidian.json";
const KEY: &str = "cards";
/// A usage period closes at least this many days before it is paid.
const MIN_GAP_DAYS: i64 = 10;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct Card {
    pub name: String,
    /// Text in a record's memo that marks a use of the card, such as the
    /// `[KB국민카드]` the phone notifications add (case-insensitive).
    pub keyword: String,
    /// Day of the month the bill is paid (1–31; short months use their last day).
    pub pay_day: u32,
    /// Day of the month a usage period starts (1: the whole previous month).
    pub start_day: u32,
}

pub fn load_cards(root: &Path) -> Vec<Card> {
    crate::obsidian_config::read_key(root, FILE, KEY)
}

/// Save the cards, cleaned: blank names and bad days are dropped; a blank
/// keyword falls back to the name.
pub fn save_cards(root: &Path, list: &[Card]) -> Result<Vec<Card>, String> {
    let mut clean: Vec<Card> = list
        .iter()
        .filter(|c| !c.name.trim().is_empty() && (1..=31).contains(&c.pay_day) && (1..=31).contains(&c.start_day))
        .map(|c| Card {
            name: c.name.trim().to_string(),
            keyword: Some(c.keyword.trim()).filter(|k| !k.is_empty()).unwrap_or(c.name.trim()).to_string(),
            pay_day: c.pay_day,
            start_day: c.start_day,
        })
        .collect();
    clean.sort_by(|a, b| a.pay_day.cmp(&b.pay_day).then_with(|| a.name.cmp(&b.name)));
    if clean.is_empty() {
        crate::obsidian_config::remove_key(root, FILE, KEY)?;
    } else {
        crate::obsidian_config::write_key(root, FILE, KEY, &clean)?;
    }
    Ok(clean)
}

fn month_of(d: Date) -> String {
    format!("{:04}-{:02}", d.year, d.month)
}

/// The usage period (first and last day) that the payment on `pay` covers.
pub fn period_for(pay: Date, start_day: u32) -> Option<(Date, Date)> {
    let start_in = |d: Date| fixed::due_date(&month_of(d), start_day);
    for back in 0..4 {
        let start = start_in(pay.add_months(-back))?;
        let end = start.add_days(-1);
        if end.days_until(pay) >= MIN_GAP_DAYS {
            return Some((start_in(pay.add_months(-back - 1))?, end));
        }
    }
    None
}

#[derive(Debug, Clone, Copy, Serialize, PartialEq, Eq)]
#[serde(rename_all = "lowercase")]
pub enum Source {
    Fixed,
    Card,
}

#[derive(Debug, Clone, Serialize, PartialEq)]
pub struct Upcoming {
    pub date: String,
    /// Days from today: 0 today, negative when it is late.
    pub days: i64,
    pub name: String,
    /// × 100, always positive; `income` says which way it goes.
    pub amount: i64,
    pub income: bool,
    pub source: Source,
    /// For a card: the usage period is still open, so the bill can grow.
    pub partial: bool,
    /// For a card: the usage period, `YYYY-MM-DD~YYYY-MM-DD`.
    pub period: Option<String>,
    /// For a card: how many records make up the bill.
    pub uses: usize,
}

#[derive(Debug, Clone, Serialize, PartialEq, Default)]
pub struct Forecast {
    /// Oldest first.
    pub items: Vec<Upcoming>,
    pub income: i64,
    pub expense: i64,
}

/// What is still to come between `today` and `until` (both included), and
/// fixed items up to a few days late that no record has met yet.
pub fn forecast(fixed_list: &[FixedExpense], cards: &[Card], items: &[FinanceItem], today: Date, until: Date) -> Forecast {
    let mut out = Vec::new();
    let months = {
        let mut m = Vec::new();
        let mut d = today.add_months(-1);
        while month_of(d) <= month_of(until) {
            m.push(month_of(d));
            d = d.add_months(1);
        }
        m
    };

    // A record meets at most one due date.
    let mut used: HashSet<(&str, usize)> = HashSet::new();
    for f in fixed_list {
        let keyword = f.keyword.to_lowercase();
        for month in &months {
            let Some(due) = fixed::due_date(month, f.day) else { continue };
            let days = today.days_until(due);
            if days < -fixed::LATE_DAYS || due > until {
                continue;
            }
            let from = due.add_days(-fixed::EARLY_DAYS);
            let to = if today > due { today } else { due };
            let met = items
                .iter()
                .filter(|e| !keyword.is_empty() && fixed::is_record_of(e, f.income))
                .filter(|e| !used.contains(&(e.path.as_str(), e.line)))
                .filter(|e| e.memo.to_lowercase().contains(&keyword))
                .find(|e| e.date.as_deref().and_then(Date::parse).is_some_and(|d| d >= from && d <= to));
            if let Some(e) = met {
                used.insert((e.path.as_str(), e.line));
                continue;
            }
            out.push(Upcoming {
                date: due.to_string(),
                days,
                name: f.name.clone(),
                amount: f.amount,
                income: f.income,
                source: Source::Fixed,
                partial: false,
                period: None,
                uses: 0,
            });
        }
    }

    for c in cards {
        let keyword = c.keyword.to_lowercase();
        for month in &months {
            let Some(pay) = fixed::due_date(month, c.pay_day) else { continue };
            if pay < today || pay > until {
                continue;
            }
            let Some((start, end)) = period_for(pay, c.start_day) else { continue };
            let uses: Vec<&FinanceItem> = items
                .iter()
                .filter(|e| e.kind == EntryKind::Expense && e.parent_line.is_none() && !keyword.is_empty())
                .filter(|e| e.memo.to_lowercase().contains(&keyword))
                .filter(|e| e.date.as_deref().and_then(Date::parse).is_some_and(|d| d >= start && d <= end))
                .collect();
            let amount: i64 = uses.iter().map(|e| e.amount).sum();
            let partial = end >= today;
            if amount <= 0 && !partial {
                continue;
            }
            out.push(Upcoming {
                date: pay.to_string(),
                days: today.days_until(pay),
                name: c.name.clone(),
                amount: amount.max(0),
                income: false,
                source: Source::Card,
                partial,
                period: Some(format!("{start}~{end}")),
                uses: uses.len(),
            });
        }
    }

    out.sort_by(|a, b| a.date.cmp(&b.date).then_with(|| b.income.cmp(&a.income)).then_with(|| a.name.cmp(&b.name)));
    let income = out.iter().filter(|u| u.income).map(|u| u.amount).sum();
    let expense = out.iter().filter(|u| !u.income).map(|u| u.amount).sum();
    Forecast { items: out, income, expense }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn d(s: &str) -> Date {
        Date::parse(s).unwrap()
    }

    fn rec(line: usize, date: &str, kind: EntryKind, amount: i64, memo: &str) -> FinanceItem {
        FinanceItem {
            path: "가계부.md".into(),
            title: "가계부".into(),
            line,
            raw: String::new(),
            kind,
            amount: amount * 100,
            memo: memo.into(),
            category: None,
            date: Some(date.into()),
            explicit_date: true,
            parent_line: None,
        }
    }

    fn fixed(name: &str, amount: i64, day: u32, income: bool) -> FixedExpense {
        FixedExpense {
            name: name.into(),
            amount: amount * 100,
            day,
            keyword: name.into(),
            category: None,
            account: None,
            income,
        }
    }

    fn card(pay_day: u32, start_day: u32) -> Card {
        Card { name: "국민카드".into(), keyword: "[국민카드]".into(), pay_day, start_day }
    }

    #[test]
    fn usage_periods_follow_the_card_companies() {
        let p = |pay: &str, start| period_for(d(pay), start).map(|(a, b)| format!("{a}~{b}"));
        assert_eq!(p("2026-12-14", 1).as_deref(), Some("2026-11-01~2026-11-30"));
        assert_eq!(p("2026-12-25", 12).as_deref(), Some("2026-11-12~2026-12-11"));
        assert_eq!(p("2026-12-01", 18).as_deref(), Some("2026-10-18~2026-11-17"));
        assert_eq!(p("2026-12-05", 23).as_deref(), Some("2026-10-23~2026-11-22"));
        // Short months: the 31st is the month's last day.
        assert_eq!(p("2027-03-14", 1).as_deref(), Some("2027-02-01~2027-02-28"));
    }

    #[test]
    fn unmet_fixed_items_are_still_to_come() {
        let list = [fixed("월급", 2_500_000, 25, true), fixed("월세", 400_000, 5, false), fixed("통신", 50_000, 10, false)];
        let items = [
            rec(1, "2026-12-04", EntryKind::Expense, 400_000, "월세 [농협]"),
            // Salary as an expense never meets the income.
            rec(2, "2026-11-30", EntryKind::Expense, 10, "월급 통장 수수료"),
        ];
        let f = forecast(&list, &[], &items, d("2026-12-08"), d("2026-12-31"));
        let got: Vec<_> = f.items.iter().map(|u| (u.date.as_str(), u.name.as_str(), u.days)).collect();
        assert_eq!(got, [("2026-12-10", "통신", 2), ("2026-12-25", "월급", 17)]);
        assert_eq!((f.income, f.expense), (250_000_000, 5_000_000));
    }

    #[test]
    fn a_late_payment_is_shown_until_it_is_met() {
        let list = [fixed("가스", 30_000, 6, false)];
        let f = forecast(&list, &[], &[], d("2026-12-08"), d("2026-12-31"));
        assert_eq!(f.items.len(), 1);
        assert_eq!(f.items[0].days, -2);
        let paid = [rec(1, "2026-12-08", EntryKind::Expense, 31_000, "가스요금")];
        assert!(forecast(&list, &[], &paid, d("2026-12-08"), d("2026-12-31")).items.is_empty());
    }

    #[test]
    fn one_record_meets_one_month() {
        let list = [fixed("구독", 10_000, 1, false)];
        // Paid on Dec 1; the Jan 1 one is still to come.
        let items = [rec(1, "2026-12-01", EntryKind::Expense, 10_000, "구독")];
        let f = forecast(&list, &[], &items, d("2026-12-08"), d("2027-01-31"));
        let got: Vec<_> = f.items.iter().map(|u| u.date.as_str()).collect();
        assert_eq!(got, ["2027-01-01"]);
    }

    #[test]
    fn card_bills_add_up_the_period() {
        let items = [
            rec(1, "2026-10-31", EntryKind::Expense, 9_000, "편의점 [국민카드]"),
            rec(2, "2026-11-01", EntryKind::Expense, 12_000, "점심 [국민카드]"),
            rec(3, "2026-11-20", EntryKind::Expense, 30_000, "마트 [국민카드]"),
            rec(4, "2026-11-21", EntryKind::Expense, -5_000, "마트 환불 [국민카드]"),
            rec(5, "2026-11-22", EntryKind::Expense, 7_000, "카페 [토스]"),
            rec(6, "2026-12-02", EntryKind::Expense, 4_000, "버스 [국민카드]"),
        ];
        let f = forecast(&[], &[card(14, 1)], &items, d("2026-12-08"), d("2027-01-31"));
        let got: Vec<_> = f.items.iter().map(|u| (u.date.as_str(), u.amount / 100, u.partial, u.uses)).collect();
        // Dec 14: November, closed. Jan 14: December so far.
        assert_eq!(got, [("2026-12-14", 37_000, false, 3), ("2027-01-14", 4_000, true, 1)]);
        assert_eq!(f.items[0].period.as_deref(), Some("2026-11-01~2026-11-30"));
        assert_eq!(f.expense, 4_100_000);
    }

    #[test]
    fn a_bill_already_paid_is_not_shown() {
        let items = [rec(1, "2026-11-20", EntryKind::Expense, 30_000, "마트 [국민카드]")];
        let f = forecast(&[], &[card(5, 23)], &items, d("2026-12-08"), d("2026-12-31"));
        assert!(f.items.is_empty());
    }
}
