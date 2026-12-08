<script lang="ts">
  // The finance view on a phone: one big number for the month, plain-language
  // summaries, big rounded cards, records grouped by day, and a bottom sheet
  // to write a record. The desktop keeps FinanceView.
  import {
    addFinance, balances as loadBalances, financeRange, getBudgets, getSavings,
    type BalanceItem, type Budgets, type EntryKind, type FinanceData, type FinanceItem,
  } from "./api";
  import { remainingAt, spendableSnapshot } from "./remaining";
  import PhoneDialog from "./PhoneDialog.svelte";
  import BudgetDialog from "./BudgetDialog.svelte";
  import { WEEKDAYS, addDays, localDate, localTime, parseYmd, ymd } from "./dates";
  import FinanceEditor from "./FinanceEditor.svelte";
  import FixedView from "./FixedView.svelte";
  import AssetsView from "./AssetsView.svelte";
  import ForecastView from "./ForecastView.svelte";
  import TxDetail from "./TxDetail.svelte";
  import { childrenByParent, groupRecords, parentOf, recordKey, splitMemo, type TxGroup } from "./txGroups";
  import Icon from "./Icon.svelte";

  interface Props {
    /** Bumped when vault files change; reloads. */
    version: number;
    onopen: (path: string) => void;
    /** Called before any file write so unsaved editor changes are flushed first. */
    beforewrite: () => Promise<void>;
  }

  let { version, onopen, beforewrite }: Props = $props();

  const UNCATEGORIZED = "미분류";
  const TABS = [
    { id: "book", label: "내역" },
    { id: "fixed", label: "고정지출" },
    { id: "forecast", label: "예정" },
    { id: "assets", label: "자산" },
  ] as const;
  type Tab = (typeof TABS)[number]["id"];

  let tab = $state<Tab>("book");
  let month = $state(localDate().slice(0, 7)); // "YYYY-MM"
  let data = $state<FinanceData | null>(null);
  let budgets = $state<Budgets>({ total: null, categories: {} });
  let savings = $state<string[]>(["저축", "투자"]);
  interface Remaining { amount: number; date: string; back: boolean; moved: boolean }
  let remaining = $state<Remaining | null>(null);
  let selectedCategory = $state<string | null>(null);
  let toast = $state<{ kind: "ok" | "error"; text: string } | null>(null);
  let toastTimer: ReturnType<typeof setTimeout> | undefined;
  let seq = 0;

  let detailKey = $state<string | null>(null);
  let editing = $state<FinanceItem | null>(null);
  let showBudgets = $state(false);
  let phoneSetup = $state(false);
  let adding = $state(false);

  function say(kind: "ok" | "error", text: string) {
    toast = { kind, text };
    clearTimeout(toastTimer);
    if (kind === "ok") toastTimer = setTimeout(() => (toast = null), 3500);
  }

  // ------------------------------------------------------------- months
  function shiftMonth(m: string, delta: number): string {
    const d = parseYmd(`${m}-01`);
    d.setMonth(d.getMonth() + delta);
    return ymd(d).slice(0, 7);
  }
  const lastDay = (m: string) => addDays(`${shiftMonth(m, 1)}-01`, -1);
  const thisMonth = () => localDate().slice(0, 7);
  const monthName = (m: string) => {
    const [y, mo] = m.split("-").map(Number);
    return y === Number(thisMonth().slice(0, 4)) ? `${mo}월` : `${y}년 ${mo}월`;
  };
  const prevMonth = $derived(shiftMonth(month, -1));

  async function load() {
    const s = ++seq;
    try {
      const [result, b, sv, bal] = await Promise.all([
        financeRange(`${prevMonth}-01`, lastDay(month)), getBudgets(), getSavings().catch(() => savings),
        loadBalances().catch(() => [] as BalanceItem[]),
      ]);
      const left = await remainingFor(month, bal, sv);
      if (s !== seq) return;
      data = result;
      budgets = b;
      savings = sv;
      remaining = left;
    } catch (e) {
      if (s === seq) say("error", String(e));
    }
  }

  /** Money left at the end of `m` (today, for this month), from the latest account balances. */
  async function remainingFor(m: string, bal: BalanceItem[], sv: string[]): Promise<Remaining | null> {
    const saving = (g: string | null) => !!g && sv.some((x) => g === x || g.startsWith(`${x}/`));
    const snap = spendableSnapshot(bal, saving);
    if (!snap) return null;
    const today = localDate();
    const end = m === today.slice(0, 7) ? today : lastDay(m);
    const [from, to] = end >= snap.date ? [snap.date, end] : [end, snap.date];
    const between = from === to ? [] : (await financeRange(addDays(from, 1), to)).entries;
    return { amount: remainingAt(snap, end, between), date: snap.date, back: end < snap.date, moved: between.length > 0 };
  }

  $effect(() => {
    version;
    month;
    load();
  });

  // --------------------------------------------------------- aggregates
  const isSaving = (c: string | null) => !!c && savings.some((s) => c === s || c.startsWith(`${s}/`));
  const sum = (items: FinanceItem[], k: EntryKind | "saving") =>
    items.reduce((n, e) => {
      if (k === "income") return e.kind === "income" ? n + e.amount : n;
      if (e.kind !== "expense") return n;
      return isSaving(e.category) === (k === "saving") ? n + e.amount : n;
    }, 0);
  const inMonth = (m: string) => (data?.entries ?? []).filter((e) => e.date?.startsWith(m));

  const monthItems = $derived(inMonth(month));
  const income = $derived(sum(monthItems, "income"));
  const expense = $derived(sum(monthItems, "expense"));
  const saved = $derived(sum(monthItems, "saving"));
  const isCurrent = $derived(month === thisMonth());
  /** Last month up to the same day this month has reached (the whole month for a past month). */
  const prevExpense = $derived.by(() => {
    const items = inMonth(prevMonth);
    if (!isCurrent) return sum(items, "expense");
    const day = Number(localDate().slice(8, 10));
    return sum(items.filter((e) => Number(e.date!.slice(8, 10)) <= day), "expense");
  });

  const categories = $derived.by(() => {
    const totals = new Map<string, number>();
    for (const e of monthItems) {
      if (e.kind !== "expense" || isSaving(e.category)) continue;
      const c = e.category ?? UNCATEGORIZED;
      totals.set(c, (totals.get(c) ?? 0) + e.amount);
    }
    return [...totals].filter(([, t]) => t > 0).map(([name, total]) => ({ name, total })).sort((a, b) => b.total - a.total);
  });
  /** The four biggest categories get a color; the rest are 기타. */
  const SHOWN_CATS = 4;
  const bars = $derived.by(() => {
    const top = categories.slice(0, SHOWN_CATS).map((c, i) => ({ ...c, color: i }));
    const rest = categories.slice(SHOWN_CATS).reduce((n, c) => n + c.total, 0);
    return rest > 0 ? [...top, { name: "기타", total: rest, color: SHOWN_CATS }] : top;
  });
  const catTotal = $derived(bars.reduce((n, c) => n + c.total, 0));

  /** Spending in a budget category, nested categories included. */
  const spentIn = (name: string) =>
    monthItems
      .filter((e) => e.kind === "expense" && e.category && (e.category === name || e.category.startsWith(`${name}/`))
        && (isSaving(name) || !isSaving(e.category)))
      .reduce((n, e) => n + e.amount, 0);
  const budgetRows = $derived([
    ...(budgets.total ? [{ name: "", label: "전체", spent: expense, budget: budgets.total }] : []),
    ...Object.entries(budgets.categories).map(([name, budget]) => ({ name, label: name, spent: spentIn(name), budget })),
  ]);
  const pace = $derived(isCurrent ? parseYmd(localDate()).getDate() / parseYmd(lastDay(month)).getDate() : null);

  const shownItems = $derived(
    selectedCategory === null
      ? monthItems
      : monthItems.filter((e) => e.kind === "expense" && !isSaving(e.category) && (
        selectedCategory === "기타"
          ? !categories.slice(0, SHOWN_CATS).some((c) => c.name === (e.category ?? UNCATEGORIZED))
          : (e.category ?? UNCATEGORIZED) === selectedCategory)),
  );
  /** Rows by day, newest first; payments carry their settlements. */
  const days = $derived.by(() => {
    const groups: TxGroup[] = groupRecords(shownItems, data?.entries ?? []);
    const out: { date: string; groups: TxGroup[]; spent: number; got: number }[] = [];
    for (const g of groups.slice().reverse()) {
      const d = g.item.date ?? "";
      let day = out.at(-1);
      if (!day || day.date !== d) {
        day = { date: d, groups: [], spent: 0, got: 0 };
        out.push(day);
      }
      day.groups.push(g);
      if (g.item.kind === "expense") day.spent += g.net;
      else day.got += g.net;
    }
    return out;
  });

  const detail = $derived.by((): { group: TxGroup; parent: FinanceItem | null } | null => {
    if (!detailKey || !data) return null;
    const all = [...data.entries, ...data.undated];
    const item = all.find((e) => recordKey(e) === detailKey);
    if (!item) return null;
    const children = childrenByParent(all).get(detailKey) ?? [];
    return {
      group: { item, children, net: item.amount + children.reduce((n, c) => n + c.amount, 0), orphan: item.parent_line !== null },
      parent: parentOf(item, all) ?? null,
    };
  });
  function openDetail(e: FinanceItem) {
    const parent = data ? parentOf(e, data.entries) : undefined;
    detailKey = recordKey(parent ?? e);
  }

  // ------------------------------------------------------------ formats
  const num = (cents: number) => Math.round(Math.abs(cents) / 100).toLocaleString("ko-KR");
  const won = (cents: number) => `${cents < 0 ? "-" : ""}${num(cents)}원`;
  const dayLabel = (d: string) => {
    if (!d) return "날짜 없음";
    const x = parseYmd(d);
    const rel = d === localDate() ? "오늘" : d === addDays(localDate(), -1) ? "어제" : `${WEEKDAYS[x.getDay()]}요일`;
    return `${x.getDate()}일 ${rel}`;
  };
  /** First letter of the category (or the memo) for the round badge. */
  const badge = (g: TxGroup, title: string) => {
    if (g.item.kind === "income") return "+";
    const c = g.item.category?.split("/").pop() || title || "?";
    return [...c][0];
  };

  // -------------------------------------------------------- add sheet
  let kind = $state<EntryKind>("expense");
  let amountText = $state("");
  let memo = $state("");
  let category = $state("");
  let date = $state(localDate());
  let saving = $state(false);
  let amountInput = $state<HTMLInputElement | null>(null);

  /** Digits only, shown with thousands separators. */
  function onAmount(e: Event) {
    const digits = (e.currentTarget as HTMLInputElement).value.replace(/\D/g, "").replace(/^0+(?=\d)/, "").slice(0, 12);
    amountText = digits ? Number(digits).toLocaleString("ko-KR") : "";
  }
  const recentCategories = $derived.by(() => {
    const seen = new Map<string, number>();
    for (const e of data?.entries ?? []) if (e.category && e.kind === kind) seen.set(e.category, (seen.get(e.category) ?? 0) + 1);
    const ordered = [...seen].sort((a, b) => b[1] - a[1]).map(([c]) => c);
    const extra = kind === "expense" ? ["식비", "카페", "교통", "쇼핑", "생활", "저축"] : ["월급", "용돈", "환급"];
    return [...new Set([...ordered, ...extra])].slice(0, 9);
  });

  function openAdd() {
    kind = "expense";
    amountText = "";
    memo = "";
    category = "";
    date = isCurrent ? localDate() : lastDay(month);
    adding = true;
    setTimeout(() => amountInput?.focus(), 250);
  }

  async function submit(e: SubmitEvent) {
    e.preventDefault();
    if (!amountText || saving) return;
    saving = true;
    try {
      await beforewrite();
      await addFinance(kind, amountText.replace(/,/g, ""), memo.trim(), category.replace(/^#/, "").trim(), date, localDate(), localTime());
      adding = false;
      say("ok", `${kind === "expense" ? "지출" : "수입"} ${amountText}원을 기록했어요`);
      if (date.slice(0, 7) !== month) month = date.slice(0, 7);
      await load();
    } catch (err) {
      say("error", String(err));
    } finally {
      saving = false;
    }
  }

  function sheetKey(e: KeyboardEvent) {
    if (e.key === "Escape") {
      e.preventDefault();
      adding = false;
    }
    e.stopPropagation();
  }
</script>

<section class="mf view-in" aria-label="재무">
  <div class="scroll">
    <div class="tabs" role="tablist" aria-label="재무 메뉴">
      {#each TABS as t (t.id)}
        <button role="tab" aria-selected={tab === t.id} class:on={tab === t.id} onclick={() => (tab = t.id)}>{t.label}</button>
      {/each}
    </div>

    {#if tab === "book"}
      <div class="month">
        <button class="round" onclick={() => { month = prevMonth; selectedCategory = null; }} aria-label="이전 달"><Icon name="chevron-left" size={22} /></button>
        <button class="month-name" onclick={() => { month = thisMonth(); selectedCategory = null; }} disabled={isCurrent}>{monthName(month)}</button>
        <button class="round" onclick={() => { month = shiftMonth(month, 1); selectedCategory = null; }} aria-label="다음 달"
          disabled={isCurrent}><Icon name="chevron-right" size={22} /></button>
      </div>

      <div class="hero">
        <p class="hero-label">{isCurrent ? "이번 달" : monthName(month)}에 쓴 돈</p>
        <p class="hero-amount">{num(expense)}<span>원</span></p>
        {#if inMonth(prevMonth).length > 0}
          {@const diff = expense - prevExpense}
          <p class="hero-sub">
            {isCurrent ? "지난달 이맘때" : "지난달"}보다
            {#if diff === 0}똑같이 썼어요{:else}<strong class:less={diff < 0}>{num(diff)}원 {diff < 0 ? "덜" : "더"}</strong> 썼어요{/if}
          </p>
        {/if}
      </div>

      <div class="card sums">
        <div class="sum-row">
          <span>들어온 돈</span><strong class="plus">+{num(income)}원</strong>
        </div>
        <div class="sum-row">
          <span>저축·투자</span><strong>{num(saved)}원</strong>
        </div>
        <div class="sum-row">
          <span>
            남은 돈
            <small>{remaining ? `${Number(remaining.date.slice(5, 7))}/${Number(remaining.date.slice(8))} 통장 잔액 기준` : "들어온 돈 − 쓴 돈 − 저축"}</small>
          </span>
          <strong>{won(remaining ? remaining.amount : income - expense - saved)}</strong>
        </div>
      </div>

      {#if toast}
        <p class={["toast", toast.kind]} role={toast.kind === "error" ? "alert" : "status"}>
          <span>{toast.text}</span>
          <button onclick={() => (toast = null)} aria-label="닫기"><Icon name="close" size={16} /></button>
        </p>
      {/if}

      <button class="card budget" onclick={() => (showBudgets = true)}>
        {#if budgetRows.length === 0}
          <span class="row-link">
            <span class="ico"><Icon name="flag" size={20} /></span>
            <span class="row-text"><strong>예산 정하기</strong><small>한 달에 얼마 쓸지 정하면 남은 돈을 알려드려요</small></span>
            <Icon name="chevron-right" size={20} />
          </span>
        {:else}
          {@const main = budgetRows[0]}
          {@const left = main.budget - main.spent}
          <span class="budget-head">
            <span class="budget-title">{main.name ? `${main.label} 예산` : "이번 달 예산"}</span>
            <Icon name="chevron-right" size={20} />
          </span>
          <span class="budget-big" class:over={left < 0}>
            {left >= 0 ? `${num(left)}원 남았어요` : `${num(left)}원 넘게 썼어요`}
          </span>
          <span class="bar">
            <span class="fill" class:over={left < 0} style:width="{Math.min(1, main.spent / main.budget) * 100}%"></span>
            {#if pace !== null}<span class="pace" style:left="{pace * 100}%"></span>{/if}
          </span>
          <span class="budget-foot">{num(main.spent)}원 / {num(main.budget)}원</span>
          {#each budgetRows.slice(1, 4) as b (b.name)}
            <span class="mini">
              <span>{b.label}</span>
              <span class="mini-bar"><span class="fill" class:over={b.spent > b.budget} style:width="{Math.min(1, b.spent / b.budget) * 100}%"></span></span>
              <span class="mini-left">{b.spent > b.budget ? `${num(b.spent - b.budget)}원 초과` : `${num(b.budget - b.spent)}원 남음`}</span>
            </span>
          {/each}
        {/if}
      </button>

      {#if bars.length > 0}
        <section class="card cats" aria-label="분류별 지출">
          <h2>어디에 많이 썼을까요</h2>
          <div class="stack" aria-hidden="true">
            {#each bars as c (c.name)}
              <span class={`c${c.color}`} style:flex-grow={c.total}></span>
            {/each}
          </div>
          <ul>
            {#each bars as c (c.name)}
              <li>
                <button class:on={selectedCategory === c.name} aria-pressed={selectedCategory === c.name}
                  onclick={() => (selectedCategory = selectedCategory === c.name ? null : c.name)}>
                  <span class={["dot", `c${c.color}`]}></span>
                  <span class="cat-name">{c.name}</span>
                  <span class="cat-pct">{Math.round((c.total / catTotal) * 100)}%</span>
                  <span class="cat-amount">{num(c.total)}원</span>
                </button>
              </li>
            {/each}
          </ul>
        </section>
      {/if}

      <section class="list" aria-label="거래 내역">
        <div class="list-head">
          <h2>{selectedCategory ? `${selectedCategory} 내역` : "내역"}</h2>
          {#if selectedCategory}
            <button class="clear" onclick={() => (selectedCategory = null)}>전체 보기</button>
          {/if}
        </div>
        {#if days.length === 0}
          <div class="empty">
            <p>{monthName(month)} 기록이 아직 없어요</p>
            <button class="primary" onclick={openAdd}>첫 기록 남기기</button>
          </div>
        {:else}
          {#each days as day (day.date)}
            <div class="day">
              <div class="day-head">
                <span>{dayLabel(day.date)}</span>
                <span>{day.spent ? `-${num(day.spent)}원` : ""}{day.spent && day.got ? " · " : ""}{day.got ? `+${num(day.got)}원` : ""}</span>
              </div>
              {#each day.groups as g (recordKey(g.item))}
                {@const m = splitMemo(g.item.memo)}
                {@const title = m.title || g.item.category?.split("/").pop() || (g.item.kind === "income" ? "수입" : "지출")}
                {@const minus = (g.item.kind === "expense") !== (g.net < 0)}
                <button class="tx" onclick={() => openDetail(g.item)}>
                  <span class={["badge", { income: !minus }]} aria-hidden="true">{badge(g, title)}</span>
                  <span class="tx-main">
                    <span class="tx-title">{title}</span>
                    <span class="tx-sub">
                      {[g.item.category, m.account, g.children.length ? `정산 ${g.children.length}건` : "",
                        g.item.parent_line !== null ? "정산" : ""].filter(Boolean).join(" · ")}
                    </span>
                  </span>
                  <span class={["tx-amount", { plus: !minus }]}>{minus ? "-" : "+"}{num(g.net)}원</span>
                </button>
              {/each}
            </div>
          {/each}
        {/if}
      </section>

      {#if data && data.undated.length > 0}
        <section class="card undated" aria-label="날짜 없는 기록">
          <h2>날짜를 모르는 기록 {data.undated.length}개</h2>
          <p class="muted">합계에서 빠져 있어요. 눌러서 날짜를 넣어 주세요.</p>
          {#each data.undated as e (`${e.path}:${e.line}`)}
            <button class="tx" onclick={() => (editing = e)}>
              <span class="badge" aria-hidden="true">?</span>
              <span class="tx-main"><span class="tx-title">{e.memo || e.title}</span><span class="tx-sub">{e.title}</span></span>
              <span class="tx-amount">{num(e.amount)}원</span>
            </button>
          {/each}
        </section>
      {/if}

      <button class="card row-link phone" onclick={() => (phoneSetup = true)}>
        <span class="ico"><Icon name="bell" size={20} /></span>
        <span class="row-text"><strong>휴대폰 알림으로 자동 기록</strong><small>은행·카드·페이 알림을 읽어 가계부에 적어요</small></span>
        <Icon name="chevron-right" size={20} />
      </button>
      <p class="note">기록은 그날 데일리 노트에 <code>- 💸 12,000 점심 #식비</code> 형식으로 적혀요.</p>
    {:else}
      <div class="sub-view">
        {#if tab === "fixed"}
          <FixedView {month} {version} categories={data?.categories ?? []} {onopen} />
        {:else if tab === "forecast"}
          <ForecastView {version} />
        {:else}
          <AssetsView {version} {onopen} {beforewrite} {savings} onsavings={(list) => (savings = list)} />
        {/if}
      </div>
    {/if}
  </div>

  {#if tab === "book"}
    <button class="fab" onclick={openAdd} aria-label="기록하기"><Icon name="plus" size={26} /></button>
  {/if}
</section>

{#if adding}
  <div class="backdrop sheet-backdrop" role="presentation" onpointerdown={(e) => e.target === e.currentTarget && (adding = false)}>
    <div class="dialog sheet" role="dialog" aria-modal="true" aria-labelledby="mf-add-title" tabindex="-1" onkeydown={sheetKey}>
      <span class="grab" aria-hidden="true"></span>
      <form onsubmit={submit}>
        <div class="kind" role="radiogroup" aria-label="종류">
          <button type="button" role="radio" aria-checked={kind === "expense"} class:on={kind === "expense"} onclick={() => (kind = "expense")}>지출</button>
          <button type="button" role="radio" aria-checked={kind === "income"} class:on={kind === "income"} onclick={() => (kind = "income")}>수입</button>
        </div>
        <h2 id="mf-add-title">{kind === "expense" ? "얼마를 썼나요?" : "얼마가 들어왔나요?"}</h2>
        <label class="big-amount">
          <input bind:this={amountInput} value={amountText} oninput={onAmount} inputmode="numeric" placeholder="0"
            autocomplete="off" aria-label="금액" />
          <span>원</span>
        </label>
        <input class="field" bind:value={memo} placeholder={kind === "expense" ? "어디에 썼나요? (예: 점심)" : "어디서 들어왔나요?"}
          aria-label="내용" autocomplete="off" />
        <div class="chips" role="group" aria-label="분류">
          {#each recentCategories as c (c)}
            <button type="button" class:on={category === c} aria-pressed={category === c}
              onclick={() => (category = category === c ? "" : c)}>{c}</button>
          {/each}
        </div>
        <div class="two">
          <input class="field" bind:value={category} placeholder="분류 직접 쓰기" aria-label="분류" autocomplete="off" />
          <input class="field" type="date" bind:value={date} aria-label="날짜" />
        </div>
        <button class="primary submit" type="submit" disabled={!amountText || saving}>{saving ? "기록하는 중…" : "기록하기"}</button>
      </form>
    </div>
  </div>
{/if}

{#if detail}
  <TxDetail group={detail.group} parent={detail.parent} onclose={() => (detailKey = null)}
    onedit={(e) => (editing = e)} {onopen} onshow={(e) => (detailKey = recordKey(e))}
    ondone={(text) => { say("ok", text); load(); }} {beforewrite} />
{/if}
{#if editing}
  <FinanceEditor entry={editing} categories={data?.categories ?? []} onclose={() => (editing = null)}
    {beforewrite} {onopen} ondone={(text) => { say("ok", text); load(); }} />
{/if}
{#if phoneSetup}
  <PhoneDialog {beforewrite} onclose={() => (phoneSetup = false)} onrecorded={load} />
{/if}
{#if showBudgets}
  <BudgetDialog {budgets} categories={data?.categories ?? []} onclose={() => (showBudgets = false)}
    onsaved={(b) => { budgets = b; say("ok", "예산을 저장했어요"); }} />
{/if}

<style>
  .mf {
    --card: var(--bg);
    --page: var(--bg-side);
    --c0: var(--accent);
    --c1: #3d8bfd;
    --c2: #20b28a;
    --c3: #f2a33a;
    --c4: #b8b8c2;
    --plus: #3d6bfd;
    position: relative;
    flex: 1;
    min-height: 0;
    display: flex;
    flex-direction: column;
    background: var(--page);
  }
  :global(:root[data-theme="dark"]) .mf {
    --c1: #6aa5ff;
    --c2: #3cc9a0;
    --c3: #f5b95e;
    --c4: #5f5f68;
    --plus: #7f9dff;
  }
  .scroll {
    flex: 1;
    min-height: 0;
    overflow: auto;
    padding: 8px 16px 104px;
    box-sizing: border-box;
  }
  h2 {
    margin: 0;
    font-size: 17px;
    font-weight: 700;
  }
  button {
    font: inherit;
    color: inherit;
    -webkit-tap-highlight-color: transparent;
  }
  small {
    display: block;
    margin-top: 2px;
    font-size: 13px;
    font-weight: 400;
    color: var(--text-faint);
  }
  .muted {
    color: var(--text-faint);
  }

  /* ---------------------------------------------------------------- tabs */
  .tabs {
    position: sticky;
    top: -8px;
    z-index: 2;
    display: flex;
    gap: 8px;
    margin: -8px -16px 0;
    padding: 10px 16px;
    overflow-x: auto;
    background: var(--page);
    scrollbar-width: none;
  }
  .tabs button {
    flex: none;
    min-height: 40px;
    padding: 0 16px;
    border: 0;
    border-radius: 20px;
    background: var(--card);
    color: var(--text-muted);
    font-size: 15px;
    font-weight: 600;
  }
  .tabs button.on {
    background: var(--text);
    color: var(--bg);
  }

  /* --------------------------------------------------------- month + hero */
  .month {
    display: flex;
    align-items: center;
    gap: 2px;
    margin: 8px 0 0 -8px;
  }
  .round {
    width: 44px;
    height: 44px;
    display: inline-flex;
    align-items: center;
    justify-content: center;
    border: 0;
    border-radius: 22px;
    background: none;
    color: var(--text-muted);
  }
  .round:active:not(:disabled) {
    background: var(--hover);
  }
  .round:disabled {
    opacity: 0.25;
  }
  .month-name {
    min-height: 44px;
    padding: 0 6px;
    border: 0;
    background: none;
    font-size: 17px;
    font-weight: 700;
  }
  .month-name:disabled {
    color: var(--text);
    opacity: 1;
  }
  .hero {
    padding: 4px 4px 20px;
  }
  .hero p {
    margin: 0;
  }
  .hero-label {
    font-size: 16px;
    color: var(--text-muted);
  }
  .hero-amount {
    margin-top: 4px !important;
    font-size: 34px;
    font-weight: 800;
    letter-spacing: -0.02em;
    font-variant-numeric: tabular-nums;
  }
  .hero-amount span {
    margin-left: 2px;
    font-size: 26px;
    font-weight: 700;
  }
  .hero-sub {
    margin-top: 8px !important;
    font-size: 15px;
    color: var(--text-muted);
  }
  .hero-sub strong {
    color: var(--danger);
    font-weight: 700;
  }
  .hero-sub strong.less {
    color: var(--plus);
  }

  /* ---------------------------------------------------------------- cards */
  .card {
    display: block;
    width: 100%;
    box-sizing: border-box;
    margin: 0 0 12px;
    padding: 20px;
    border: 0;
    border-radius: 20px;
    background: var(--card);
    text-align: left;
  }
  button.card:active {
    filter: brightness(0.97);
  }
  .sums {
    padding: 8px 20px;
  }
  .sum-row {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 12px;
    min-height: 52px;
    font-size: 16px;
    color: var(--text-muted);
  }
  .sum-row + .sum-row {
    border-top: 1px solid var(--border);
  }
  .sum-row strong {
    color: var(--text);
    font-size: 17px;
    font-variant-numeric: tabular-nums;
    white-space: nowrap;
  }
  .plus {
    color: var(--plus) !important;
  }

  .row-link {
    display: flex !important;
    align-items: center;
    gap: 14px;
    min-height: 44px;
    color: var(--text-faint);
  }
  .ico {
    flex: none;
    width: 42px;
    height: 42px;
    display: inline-flex;
    align-items: center;
    justify-content: center;
    border-radius: 21px;
    background: var(--accent-bg);
    color: var(--accent);
  }
  .row-text {
    flex: 1;
    min-width: 0;
    color: var(--text);
  }
  .row-text strong {
    font-size: 16px;
  }

  .budget-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    color: var(--text-faint);
  }
  .budget-title {
    font-size: 15px;
    color: var(--text-muted);
  }
  .budget-big {
    display: block;
    margin: 4px 0 14px;
    font-size: 22px;
    font-weight: 800;
  }
  .budget-big.over {
    color: var(--danger);
  }
  .bar,
  .mini-bar {
    position: relative;
    display: block;
    height: 12px;
    border-radius: 6px;
    background: var(--hover);
    overflow: hidden;
  }
  .fill {
    display: block;
    height: 100%;
    border-radius: inherit;
    background: var(--accent);
  }
  .fill.over {
    background: var(--danger);
  }
  .pace {
    position: absolute;
    top: 0;
    bottom: 0;
    width: 2px;
    background: var(--text);
    opacity: 0.5;
  }
  .budget-foot {
    display: block;
    margin-top: 8px;
    font-size: 14px;
    color: var(--text-faint);
    font-variant-numeric: tabular-nums;
  }
  .mini {
    display: grid;
    grid-template-columns: 4.5em 1fr auto;
    align-items: center;
    gap: 10px;
    margin-top: 12px;
    font-size: 14px;
    color: var(--text-muted);
  }
  .mini-bar {
    height: 8px;
  }
  .mini-left {
    font-variant-numeric: tabular-nums;
  }

  /* ----------------------------------------------------------- categories */
  .cats h2 {
    margin-bottom: 16px;
  }
  .stack {
    display: flex;
    gap: 3px;
    height: 14px;
    margin-bottom: 8px;
    border-radius: 7px;
    overflow: hidden;
  }
  .stack span {
    flex-basis: 0;
    min-width: 4px;
  }
  .c0 { background: var(--c0); }
  .c1 { background: var(--c1); }
  .c2 { background: var(--c2); }
  .c3 { background: var(--c3); }
  .c4 { background: var(--c4); }
  .cats ul {
    margin: 0;
    padding: 0;
    list-style: none;
  }
  .cats li button {
    width: 100%;
    display: flex;
    align-items: center;
    gap: 12px;
    min-height: 52px;
    padding: 0 8px;
    margin: 0 -8px;
    box-sizing: content-box;
    border: 0;
    border-radius: 12px;
    background: none;
    font-size: 16px;
  }
  .cats li button.on {
    background: var(--accent-bg);
  }
  .dot {
    flex: none;
    width: 12px;
    height: 12px;
    border-radius: 6px;
  }
  .cat-name {
    flex: 1;
    min-width: 0;
    text-align: left;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .cat-pct {
    color: var(--text-faint);
    font-size: 14px;
  }
  .cat-amount {
    min-width: 6.5em;
    text-align: right;
    font-weight: 700;
    font-variant-numeric: tabular-nums;
  }

  /* ----------------------------------------------------------------- list */
  .list {
    margin: 0 0 12px;
    padding: 20px 20px 8px;
    border-radius: 20px;
    background: var(--card);
  }
  .list-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    margin-bottom: 4px;
  }
  .clear {
    min-height: 40px;
    padding: 0 12px;
    border: 0;
    border-radius: 10px;
    background: var(--hover);
    font-size: 14px;
  }
  .day + .day {
    margin-top: 8px;
  }
  .day-head {
    display: flex;
    justify-content: space-between;
    padding: 16px 0 6px;
    font-size: 14px;
    color: var(--text-faint);
    font-variant-numeric: tabular-nums;
  }
  .tx {
    width: 100%;
    display: flex;
    align-items: center;
    gap: 14px;
    min-height: 64px;
    padding: 8px 0;
    border: 0;
    background: none;
    text-align: left;
  }
  .tx:active {
    opacity: 0.6;
  }
  .badge {
    flex: none;
    width: 42px;
    height: 42px;
    display: inline-flex;
    align-items: center;
    justify-content: center;
    border-radius: 21px;
    background: var(--hover);
    color: var(--text-muted);
    font-size: 16px;
    font-weight: 700;
  }
  .badge.income {
    background: color-mix(in srgb, var(--plus) 14%, transparent);
    color: var(--plus);
  }
  .tx-main {
    flex: 1;
    min-width: 0;
    display: flex;
    flex-direction: column;
    gap: 3px;
  }
  .tx-title,
  .tx-sub {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .tx-title {
    font-size: 16px;
    font-weight: 600;
  }
  .tx-sub {
    font-size: 13px;
    color: var(--text-faint);
  }
  .tx-sub:empty {
    display: none;
  }
  .tx-amount {
    flex: none;
    font-size: 16px;
    font-weight: 700;
    font-variant-numeric: tabular-nums;
  }
  .tx-amount.plus {
    color: var(--plus);
  }
  .empty {
    padding: 28px 0 24px;
    text-align: center;
    color: var(--text-faint);
  }
  .empty p {
    margin: 0 0 16px;
    font-size: 16px;
  }
  .undated h2 {
    font-size: 16px;
  }
  .undated p {
    margin: 4px 0 6px;
    font-size: 14px;
  }
  .note {
    margin: 4px 4px 0;
    font-size: 13px;
    color: var(--text-faint);
    line-height: 1.5;
  }
  .note code {
    font-size: 12px;
  }

  .toast {
    display: flex;
    align-items: center;
    gap: 8px;
    margin: 0 0 12px;
    padding: 6px 6px 6px 16px;
    border-radius: 14px;
    background: var(--notice-bg);
    color: var(--notice);
    font-size: 15px;
  }
  .toast.error {
    background: var(--danger-bg);
    color: var(--danger);
  }
  .toast span {
    flex: 1;
  }
  .toast button {
    width: 40px;
    height: 40px;
    border: 0;
    background: none;
  }

  .primary {
    min-height: 52px;
    padding: 0 24px;
    border: 0;
    border-radius: 14px;
    background: var(--accent);
    color: #fff;
    font-size: 17px;
    font-weight: 700;
  }
  .primary:disabled {
    opacity: 0.4;
  }

  .fab {
    position: absolute;
    right: 18px;
    bottom: 18px;
    z-index: 3;
    width: 60px;
    height: 60px;
    display: inline-flex;
    align-items: center;
    justify-content: center;
    border: 0;
    border-radius: 30px;
    background: var(--accent);
    color: #fff;
    box-shadow: 0 6px 18px rgb(0 0 0 / 0.22);
  }
  .fab:active {
    transform: scale(0.95);
  }

  /* 고정지출·예정·자산 keep their own logic; here they get the same rounded
     white cards on the grey page, bigger numbers and finger-sized rows. */
  .sub-view {
    margin-top: 8px;
  }
  .mf .sub-view :global(:is(.fixed, .forecast, .assets)) {
    gap: 12px;
  }
  .mf .sub-view :global(:is(.intro, .hint)) {
    margin: 0 4px;
    font-size: 14px;
    line-height: 1.55;
  }
  .mf .sub-view :global(.tiles) {
    grid-template-columns: repeat(auto-fit, minmax(140px, 1fr));
    gap: 10px;
  }
  .mf .sub-view :global(:is(.tile, .panel)) {
    padding: 18px 20px;
    border: 0;
    border-radius: 20px;
    background: var(--card);
  }
  .mf .sub-view :global(.tile .value) {
    font-size: 22px;
    font-weight: 800;
  }
  .mf .sub-view :global(.panel-head h2) {
    font-size: 17px;
  }
  .mf .sub-view :global(.rows li),
  .mf .sub-view :global(.row) {
    min-height: 56px;
  }
  .mf .sub-view :global(:is(.name, .amount)) {
    font-size: 16px;
  }
  .mf .sub-view :global(button) {
    min-height: 44px;
  }

  /* ---------------------------------------------------------- add sheet */
  .sheet-backdrop {
    position: fixed;
    inset: 0;
    z-index: 100;
    display: flex;
    align-items: flex-end;
    background: rgb(0 0 0 / 0.4);
  }
  .sheet {
    width: 100%;
    max-height: calc(100dvh - env(safe-area-inset-top) - 24px);
    overflow: auto;
    box-sizing: border-box;
    padding: 10px 20px calc(20px + env(safe-area-inset-bottom));
    border-radius: 24px 24px 0 0;
    background: var(--bg);
    outline: none;
    animation: sheet-up 0.22s ease-out;
  }
  @keyframes sheet-up {
    from { transform: translateY(40%); opacity: 0.4; }
  }
  .grab {
    display: block;
    width: 40px;
    height: 5px;
    margin: 0 auto 14px;
    border-radius: 3px;
    background: var(--border);
  }
  .sheet form {
    display: flex;
    flex-direction: column;
    gap: 14px;
  }
  .kind {
    display: flex;
    gap: 8px;
  }
  .kind button {
    min-height: 40px;
    padding: 0 18px;
    border: 0;
    border-radius: 20px;
    background: var(--hover);
    color: var(--text-muted);
    font-size: 15px;
    font-weight: 600;
  }
  .kind button.on {
    background: var(--text);
    color: var(--bg);
  }
  .sheet h2 {
    font-size: 22px;
    font-weight: 800;
  }
  .big-amount {
    display: flex;
    align-items: baseline;
    gap: 4px;
    border-bottom: 2px solid var(--accent);
    padding-bottom: 6px;
  }
  .big-amount input {
    flex: 1;
    min-width: 0;
    border: 0;
    outline: none;
    background: none;
    color: var(--text);
    font: inherit;
    font-size: 32px;
    font-weight: 800;
    font-variant-numeric: tabular-nums;
  }
  .big-amount span {
    font-size: 26px;
    font-weight: 700;
  }
  .field {
    min-height: 52px;
    width: 100%;
    box-sizing: border-box;
    padding: 0 16px;
    border: 0;
    border-radius: 14px;
    background: var(--bg-side);
    color: var(--text);
    font: inherit;
    font-size: 16px;
  }
  .field:focus {
    outline: 2px solid var(--accent-soft);
  }
  .two {
    display: grid;
    grid-template-columns: 1fr 1fr;
    gap: 10px;
  }
  .chips {
    display: flex;
    flex-wrap: wrap;
    gap: 8px;
  }
  .chips button {
    min-height: 40px;
    padding: 0 14px;
    border: 1px solid var(--border);
    border-radius: 20px;
    background: var(--bg);
    font-size: 15px;
  }
  .chips button.on {
    border-color: var(--accent);
    background: var(--accent-bg);
    color: var(--accent);
    font-weight: 600;
  }
  .submit {
    width: 100%;
    margin-top: 4px;
  }
</style>
