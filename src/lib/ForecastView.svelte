<script lang="ts">
  import { cashForecast, setCards, type Card, type ForecastOverview, type Upcoming } from "./api";
  import { addDays, dayLabel, localDate, parseYmd } from "./dates";
  import Icon from "./Icon.svelte";

  interface Props {
    /** Bumped when vault files change; reloads. */
    version: number;
  }

  let { version }: Props = $props();

  let overview = $state<ForecastOverview | null>(null);
  let error = $state<string | null>(null);
  let notice = $state<string | null>(null);
  /** How far ahead to look. */
  let horizon = $state<"month" | "30" | "60">("month");
  /** Open card form: an existing card (index) or a new one (index null). */
  let editing = $state<{ index: number | null; value: Card } | null>(null);
  let seq = 0;

  const today = localDate();
  function until(): string {
    if (horizon === "30") return addDays(today, 30);
    if (horizon === "60") return addDays(today, 60);
    const d = parseYmd(today);
    const last = new Date(d.getFullYear(), d.getMonth() + 1, 0).getDate();
    return `${today.slice(0, 8)}${String(last).padStart(2, "0")}`;
  }

  async function load() {
    const s = ++seq;
    try {
      const o = await cashForecast(today, until());
      if (s === seq) {
        overview = o;
        error = null;
      }
    } catch (e) {
      if (s === seq) error = String(e);
    }
  }

  $effect(() => {
    version;
    horizon;
    load();
  });

  const won = (cents: number) => `${(cents / 100).toLocaleString("ko-KR", { maximumFractionDigits: 2 })}원`;
  const items = $derived(overview?.forecast.items ?? []);
  const income = $derived(overview?.forecast.income ?? 0);
  const expense = $derived(overview?.forecast.expense ?? 0);

  function sub(u: Upcoming): string {
    if (u.source === "fixed") return u.days < 0 ? "고정 · 기록 없음" : u.income ? "고정수입" : "고정지출";
    const [from, to] = (u.period ?? "~").split("~");
    const md = (s: string) => (s ? `${parseYmd(s).getMonth() + 1}/${parseYmd(s).getDate()}` : "");
    return `카드 대금 · ${md(from)}~${md(to)} 사용 ${u.uses}건${u.partial ? " (진행 중, 더 늘 수 있음)" : ""}`;
  }

  // ------------------------------------------------------------ cards
  let cName = $state("");
  let cKeyword = $state("");
  let cPay = $state(14);
  let cStart = $state(1);
  let formError = $state<string | null>(null);

  function openCard(index: number | null) {
    const v = index === null ? { name: "", keyword: "", pay_day: 14, start_day: 1 } : overview!.cards[index];
    editing = { index, value: v };
    cName = v.name;
    cKeyword = v.keyword;
    cPay = v.pay_day;
    cStart = v.start_day;
    formError = null;
  }

  async function saveCard(e: SubmitEvent) {
    e.preventDefault();
    if (!editing || !overview) return;
    if (!cName.trim()) return void (formError = "카드 이름을 적으세요.");
    for (const d of [cPay, cStart]) {
      if (!Number.isInteger(d) || d < 1 || d > 31) return void (formError = "날짜는 1~31일입니다.");
    }
    const card: Card = { name: cName.trim(), keyword: cKeyword.trim() || cName.trim(), pay_day: cPay, start_day: cStart };
    const { index } = editing;
    const list = index === null ? [...overview.cards, card] : overview.cards.map((c, i) => (i === index ? card : c));
    editing = null;
    await save(list, index === null ? `'${card.name}'을(를) 추가했습니다.` : "카드를 고쳤습니다.");
  }

  async function deleteCard() {
    if (!editing || editing.index === null || !overview) return;
    const index = editing.index;
    const name = overview.cards[index].name;
    editing = null;
    await save(overview.cards.filter((_, i) => i !== index), `'${name}'을(를) 뺐습니다.`);
  }

  async function save(list: Card[], text: string) {
    try {
      await setCards(list);
      notice = text;
      await load();
    } catch (e) {
      error = String(e);
    }
  }

  /** "전월 1일~말일" style description of a card's usage period. */
  function periodText(c: Card): string {
    if (c.start_day === 1) return `결제일 ${c.pay_day}일 · 이용기간 시작 매달 1일`;
    return `결제일 ${c.pay_day}일 · 이용기간 ${c.start_day}일~다음 달 ${c.start_day - 1}일`;
  }
</script>

<div class="forecast view-in">
  <p class="intro">
    오늘부터 앞으로 <strong>들어올 돈과 나갈 돈</strong>입니다. 고정지출 탭의 고정수입·고정지출 중 아직 기록이 없는 것과,
    아래 카드의 이용기간 사용액(카드 대금)을 결제일에 모아 보여줍니다.
  </p>

  {#if error}<p class="message error" role="alert">{error}</p>{/if}
  {#if notice}
    <p class="message ok" role="status">
      {notice}
      <button class="dismiss" onclick={() => (notice = null)} aria-label="닫기"><Icon name="close" size={14} /></button>
    </p>
  {/if}

  <div class="tiles">
    <div class="tile">
      <span class="label">들어올 돈</span>
      <span class="value in">{won(income)}</span>
      <span class="sub">{items.filter((u) => u.income).length}건</span>
    </div>
    <div class="tile">
      <span class="label">나갈 돈</span>
      <span class="value">{won(expense)}</span>
      <span class="sub">{items.filter((u) => !u.income).length}건</span>
    </div>
    <div class="tile">
      <span class="label">차이</span>
      <span class="value" class:in={income - expense >= 0}>{income - expense >= 0 ? "+" : "−"}{won(Math.abs(income - expense))}</span>
      <span class="sub">{dayLabel(until(), today)}까지</span>
    </div>
  </div>

  <section class="panel">
    <div class="panel-head">
      <h2>예정 <span class="n">{items.length}</span></h2>
      <select class="remind" aria-label="기간" bind:value={horizon}>
        <option value="month">이번 달 말까지</option>
        <option value="30">30일</option>
        <option value="60">60일</option>
      </select>
    </div>
    {#if overview && items.length === 0}
      <p class="empty">이 기간에 예정된 돈이 없습니다. 고정지출 탭에서 고정수입·지출을, 아래에서 카드를 등록하세요.</p>
    {/if}
    <ul class="rows">
      {#each items as u, i (i)}
        <li>
          <div class="row static">
            <span class="day"><strong>{parseYmd(u.date).getDate()}</strong>일</span>
            <span class="main">
              <span class="name">{u.name}</span>
              <span class="sub"><span>{sub(u)}</span></span>
            </span>
            <span class="right">
              <span class="amount" class:in={u.income}>{u.income ? "+" : "−"}{won(u.amount)}</span>
              <span class={["state", u.days < 0 ? "late" : u.days <= 3 ? "soon" : "plan"]}>{dayLabel(u.date, today)}</span>
            </span>
          </div>
        </li>
      {/each}
    </ul>
  </section>

  <section class="panel">
    <div class="panel-head">
      <h2>카드 <span class="n">{overview?.cards.length ?? 0}</span></h2>
      <button class="add-btn" onclick={() => openCard(null)}><Icon name="plus" size={14} /> 추가</button>
    </div>
    <p class="hint">기록 내용에 키워드(예: 휴대폰 알림이 붙이는 <code>[KB국민카드]</code>)가 들어간 결제를 그 카드 사용으로 셉니다.</p>
    {#if editing}
      <form class="card-form" onsubmit={saveCard}>
        <label>카드 이름<input bind:value={cName} placeholder="국민카드" required /></label>
        <label>키워드<input bind:value={cKeyword} placeholder={cName || "[KB국민카드]"} spellcheck="false" /></label>
        <label>결제일<span class="d"><input type="number" min="1" max="31" bind:value={cPay} />일</span></label>
        <label>이용기간 시작<span class="d"><input type="number" min="1" max="31" bind:value={cStart} />일</span></label>
        <p class="hint wide">카드사 안내의 "이용기간"이 <strong>전월 1일~말일</strong>이면 1, <strong>전월 12일~당월 11일</strong>이면 12.</p>
        {#if formError}<p class="wide message error" role="alert">{formError}</p>{/if}
        <div class="wide actions">
          {#if editing.index !== null}<button type="button" class="add-btn danger" onclick={deleteCard}><Icon name="trash" size={13} /> 빼기</button>{/if}
          <span class="spacer"></span>
          <button type="button" class="add-btn" onclick={() => (editing = null)}>취소</button>
          <button type="submit" class="add-btn primary">{editing.index === null ? "추가" : "저장"}</button>
        </div>
      </form>
    {/if}
    <ul class="rows">
      {#each overview?.cards ?? [] as c, i (i)}
        <li>
          <button class="row" onclick={() => openCard(i)}>
            <span class="main">
              <span class="name">{c.name}</span>
              <span class="sub"><span>{periodText(c)}</span><span class="kw">'{c.keyword}'</span></span>
            </span>
          </button>
        </li>
      {/each}
    </ul>
  </section>
</div>

<style>
  .forecast {
    display: flex;
    flex-direction: column;
    gap: 16px;
  }
  .intro,
  .hint {
    margin: 0;
    font-size: 13px;
    color: var(--text-muted);
  }
  .hint {
    margin: -6px 0 6px;
    font-size: 12px;
    color: var(--text-faint);
  }
  .remind {
    margin-left: auto;
    border: 1px solid var(--border);
    border-radius: 6px;
    background: var(--bg);
    color: var(--text-muted);
    font: inherit;
    font-size: 12px;
    padding: 3px 6px;
  }
  code {
    font-family: var(--font-mono);
    font-size: 12px;
    background: var(--code-bg);
    padding: 0 3px;
    border-radius: 3px;
  }
  .in {
    color: var(--accent);
  }
  .row.static {
    cursor: default;
  }
  .row.static:hover {
    background: none;
  }
  .card-form {
    display: grid;
    grid-template-columns: 1fr 1fr;
    gap: 10px 14px;
    margin: 4px 0 10px;
    padding: 12px;
    border: 1px solid var(--border);
    border-radius: 8px;
    font-size: 13px;
  }
  .card-form label {
    display: flex;
    flex-direction: column;
    gap: 4px;
    color: var(--text-muted);
  }
  .card-form input {
    border: 1px solid var(--border);
    border-radius: 6px;
    background: var(--bg);
    color: var(--text);
    font: inherit;
    padding: 5px 8px;
  }
  .card-form .d {
    display: flex;
    align-items: center;
    gap: 4px;
  }
  .card-form .d input {
    width: 64px;
  }
  .wide {
    grid-column: 1 / -1;
  }
  .actions {
    display: flex;
    gap: 6px;
  }
  .spacer {
    flex: 1;
  }
  .add-btn.primary {
    background: var(--accent);
    border-color: var(--accent);
    color: white;
  }
  .add-btn.danger {
    color: var(--danger);
  }
  .message {
    display: flex;
    align-items: center;
    gap: 8px;
    margin: 0;
    padding: 8px 12px;
    border-radius: 7px;
    font-size: 13px;
  }
  .message.ok {
    background: var(--accent-bg);
    color: var(--text);
  }
  .message.error {
    background: var(--danger-bg);
    color: var(--danger);
  }
  .dismiss {
    margin-left: auto;
    display: inline-flex;
    border: 0;
    background: none;
    color: inherit;
    cursor: pointer;
  }
  .tiles {
    display: grid;
    grid-template-columns: repeat(3, 1fr);
    gap: 12px;
  }
  .tile {
    display: flex;
    flex-direction: column;
    gap: 2px;
    padding: 12px 14px;
    border: 1px solid var(--border);
    border-radius: 8px;
  }
  .label,
  .tile .sub {
    font-size: 12px;
    color: var(--text-muted);
  }
  .value {
    font-size: 20px;
    font-weight: 700;
    font-variant-numeric: tabular-nums;
  }
  .panel {
    padding: 14px 16px;
    border: 1px solid var(--border);
    border-radius: 8px;
  }
  .panel-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 8px;
  }
  h2 {
    margin: 0 0 10px;
    font-size: 14px;
    font-weight: 600;
  }
  .panel-head h2 {
    margin: 0;
  }
  .n {
    font-weight: 400;
    color: var(--text-faint);
  }
  .empty {
    margin: 10px 0 0;
    font-size: 13px;
    color: var(--text-faint);
  }
  .rows {
    list-style: none;
    margin: 6px 0 0;
    padding: 0;
  }
  .rows li {
    display: flex;
    align-items: center;
    gap: 4px;
  }
  .rows li + li {
    border-top: 1px solid var(--border);
  }
  .row {
    flex: 1;
    display: flex;
    align-items: center;
    gap: 12px;
    min-width: 0;
    padding: 9px 6px;
  }
  .row {
    border: 0;
    border-radius: 7px;
    background: none;
    color: var(--text);
    font: inherit;
    text-align: left;
    cursor: pointer;
  }
  .row:hover {
    background: var(--hover);
  }
  .day {
    flex: none;
    width: 44px;
    text-align: center;
    font-size: 11px;
    color: var(--text-muted);
  }
  .day strong {
    font-size: 16px;
    color: var(--text);
    font-variant-numeric: tabular-nums;
  }
  .main {
    flex: 1;
    min-width: 0;
    display: flex;
    flex-direction: column;
    gap: 2px;
  }
  .name {
    font-size: 14px;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .main .sub {
    display: flex;
    flex-wrap: wrap;
    gap: 2px 8px;
    font-size: 12px;
    color: var(--text-faint);
  }
  .kw {
    font-family: var(--font-mono);
    font-size: 11px;
  }
  .right {
    flex: none;
    display: flex;
    flex-direction: column;
    align-items: flex-end;
    gap: 3px;
  }
  .amount {
    font-size: 14px;
    font-weight: 600;
    font-variant-numeric: tabular-nums;
    white-space: nowrap;
  }
  .state {
    display: inline-flex;
    align-items: center;
    gap: 3px;
    padding: 0 7px;
    border-radius: 9px;
    font-size: 11px;
    line-height: 18px;
    white-space: nowrap;
  }
  .state.soon {
    background: var(--bg-side);
    color: var(--text);
    border: 1px solid var(--border);
  }
  .state.late {
    background: var(--danger-bg);
    color: var(--danger);
  }
  .state.plan {
    background: var(--bg-side);
    color: var(--text-muted);
  }
  .add-btn {
    flex: none;
    display: inline-flex;
    align-items: center;
    gap: 4px;
    border: 1px solid var(--border);
    border-radius: 6px;
    background: var(--bg);
    color: var(--text);
    font: inherit;
    font-size: 12px;
    padding: 4px 10px;
    cursor: pointer;
  }
  .add-btn:hover {
    background: var(--hover);
  }
  /* Phone: the three totals side by side, smaller. */
  @media (max-width: 640px) {
    .tiles {
      grid-template-columns: repeat(3, minmax(0, 1fr));
      gap: 6px;
    }
    .tile {
      padding: 10px 8px;
      min-width: 0;
    }
    .value {
      font-size: 15px;
      overflow-wrap: anywhere;
    }
    .card-form {
      grid-template-columns: 1fr;
    }
    .hint {
      margin: 6px 0;
    }
  }
</style>
