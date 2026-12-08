<script lang="ts">
  // The phone's home screen: what is left of today (timed schedule and to-dos,
  // tasks gone past their date), and money at a glance (spent this month
  // against the budget, what is spent today, what goes out or comes in soon).
  import {
    addTask, cashForecast, externalEvents, financeRange, getBudgets, listCalendars, listTasks, toggleTask,
    type Budgets, type FinanceItem, type TaskItem, type Upcoming,
  } from "./api";
  import { addDays, dayLabel, localDate, localTime, WEEKDAYS, parseYmd } from "./dates";
  import { onDay, toLocal, type LocalEvent } from "./externalEvents";
  import Icon from "./Icon.svelte";

  interface Props {
    /** Bumped when vault files change; reloads. */
    version: number;
    onopen: (path: string) => void;
    beforewrite: () => Promise<void>;
    /** Go to a full view. */
    onshow: (kind: "calendar" | "tasks" | "finance") => void;
  }

  let { version, onopen, beforewrite, onshow }: Props = $props();

  let today = $state(localDate());
  let now = $state(localTime());
  let tasks = $state<TaskItem[]>([]);
  let events = $state<LocalEvent[]>([]);
  let spent = $state<FinanceItem[]>([]);
  let budgets = $state<Budgets | null>(null);
  let upcoming = $state<Upcoming[]>([]);
  let error = $state<string | null>(null);
  let loaded = $state(false);
  let seq = 0;

  async function load() {
    const s = ++seq;
    today = localDate();
    now = localTime();
    const month = today.slice(0, 7);
    try {
      const [t, f, b, c] = await Promise.all([
        listTasks(false),
        financeRange(`${month}-01`, today),
        getBudgets().catch(() => null),
        cashForecast(today, addDays(today, 14)).catch(() => null),
      ]);
      if (s !== seq) return;
      tasks = t;
      spent = f.entries;
      budgets = b;
      upcoming = c?.forecast.items ?? [];
      error = null;
    } catch (e) {
      if (s === seq) error = String(e);
    } finally {
      if (s === seq) loaded = true;
    }
    try {
      const sources = await listCalendars();
      if (!sources.some((c) => c.enabled)) return void (events = []);
      const res = await externalEvents(today, addDays(today, 1));
      if (s !== seq) return;
      const byId = new Map(sources.map((c) => [c.id, c]));
      events = res.events.map((e, i) => toLocal(e, byId.get(e.calendar), i)).filter((e) => onDay(e, today));
    } catch {
      // External calendars are a bonus here; the calendar view shows their errors.
    }
  }

  $effect(() => {
    version;
    load();
  });

  // The clock moves on: what is "left" changes every minute.
  $effect(() => {
    const timer = setInterval(() => {
      now = localTime();
      if (localDate() !== today) load();
    }, 30_000);
    return () => clearInterval(timer);
  });

  // ------------------------------------------------------------ schedule
  /** A task's own day: due, else scheduled, else start. */
  const dayOf = (t: TaskItem) => t.due ?? t.scheduled ?? t.start;

  interface Slot {
    key: string;
    time: string | null;
    end: string | null;
    title: string;
    sub: string | null;
    color: string | null;
    task: TaskItem | null;
  }

  const slots = $derived.by((): Slot[] => {
    const fromTasks: Slot[] = tasks
      .filter((t) => t.time && dayOf(t) === today)
      .map((t) => ({ key: `t:${t.path}:${t.line}`, time: t.time, end: t.end_time, title: t.text, sub: null, color: null, task: t }));
    const fromEvents: Slot[] = events.map((e) => ({
      key: e.key,
      time: e.allDay ? null : e.startTime,
      end: e.allDay ? null : e.endTime,
      title: e.title,
      sub: [e.calendarName, e.location].filter(Boolean).join(" · "),
      color: e.color,
      task: null,
    }));
    return [...fromTasks, ...fromEvents].sort((a, b) => (a.time ?? "").localeCompare(b.time ?? ""));
  });
  /** Over: its end (or, without one, its start) has passed. */
  const over = (s: Slot) => !!s.time && (s.end ?? s.time) < now;
  const left = $derived(slots.filter((s) => !over(s)));
  const past = $derived(slots.filter(over));
  let showPast = $state(false);
  const nextSlot = $derived(left.find((s) => s.time && s.time >= now) ?? null);

  const todos = $derived(tasks.filter((t) => !t.time && dayOf(t) === today));
  const late = $derived(tasks.filter((t) => { const d = dayOf(t); return !!d && d < today; }));

  async function complete(t: TaskItem) {
    try {
      await beforewrite();
      await toggleTask(t, today);
      await load();
    } catch (e) {
      error = String(e);
    }
  }

  let newText = $state("");
  async function quickAdd(e: SubmitEvent) {
    e.preventDefault();
    const text = newText.trim();
    if (!text) return;
    try {
      await beforewrite();
      await addTask(text, today, today, localTime());
      newText = "";
      await load();
    } catch (err) {
      error = String(err);
    }
  }

  // ------------------------------------------------------------ money
  const won = (cents: number) => `${Math.round(cents / 100).toLocaleString("ko-KR")}원`;
  const outOf = (list: FinanceItem[]) =>
    list.filter((e) => e.kind === "expense" && e.parent_line === null).reduce((n, e) => n + e.amount, 0);
  const monthSpent = $derived(outOf(spent));
  const todaySpent = $derived(spent.filter((e) => e.date === today && e.kind === "expense" && e.parent_line === null));
  const budget = $derived(budgets?.total ?? null);
  const share = $derived(budget ? Math.min(1, monthSpent / budget) : 0);
  /** Share of the month gone, to compare spending with. */
  const monthShare = $derived.by(() => {
    const d = parseYmd(today);
    return d.getDate() / new Date(d.getFullYear(), d.getMonth() + 1, 0).getDate();
  });
  const soon = $derived(upcoming.filter((u) => u.days >= -3).slice(0, 4));

  const heading = $derived.by(() => {
    const d = parseYmd(today);
    return `${d.getMonth() + 1}월 ${d.getDate()}일 ${WEEKDAYS[d.getDay()]}요일`;
  });
  const remaining = $derived(left.length + todos.length + late.length);
  const summary = $derived(!loaded ? "" : remaining === 0 ? "오늘은 남은 일이 없어요" : `남은 일 ${remaining}개`);
</script>

<div class="today view-in">
  <header class="hero">
    <p class="date">{heading}</p>
    <h1>{summary || "\u00a0"}</h1>
    {#if loaded && remaining > 0}
      <p class="chips">
        <span>일정 {left.length}</span><span>할일 {todos.length}</span>
        {#if late.length}<span class="late">밀린 할일 {late.length}</span>{/if}
      </p>
    {/if}
    {#if nextSlot}
      <p class="next"><Icon name="clock" size={14} /> 다음: <b>{nextSlot.time}</b> {nextSlot.title}</p>
    {/if}
  </header>

  {#if error}<p class="message error" role="alert">{error}</p>{/if}

  <section class="card">
    <div class="card-head">
      <h2>오늘 일정</h2>
      <button class="more" onclick={() => onshow("calendar")}>캘린더 <Icon name="chevron-right" size={14} /></button>
    </div>
    {#if loaded && slots.length === 0}
      <p class="empty">시간이 정해진 일정이 없어요.</p>
    {/if}
    <ul class="timeline">
      {#each left as s (s.key)}
        {@const nowOn = !!s.time && s.time <= now && !!s.end && now < s.end}
        <li class:now={nowOn}>
          <span class="when">
            <span class="t">{s.time ?? "종일"}</span>
            {#if s.end}<span class="e">{s.end}</span>{/if}
          </span>
          <span class="bar" style:background={s.color ?? undefined}></span>
          <button class="what" onclick={() => s.task && onopen(s.task.path)} disabled={!s.task}>
            <span class="title">{s.title}</span>
            {#if nowOn}<span class="sub live">지금 진행 중</span>{:else if s.sub}<span class="sub">{s.sub}</span>{/if}
          </button>
          {#if s.task}
            <button class="check" onclick={() => complete(s.task!)} aria-label="{s.title} 완료"><Icon name="check" size={16} /></button>
          {/if}
        </li>
      {/each}
    </ul>
    {#if past.length}
      <button class="fold" onclick={() => (showPast = !showPast)}>
        <Icon name={showPast ? "chevron-up" : "chevron-down"} size={14} /> 지난 일정 {past.length}개
      </button>
      {#if showPast}
        <ul class="timeline past">
          {#each past as s (s.key)}
            <li>
              <span class="when"><span class="t">{s.time}</span></span>
              <span class="bar"></span>
              <button class="what" onclick={() => s.task && onopen(s.task.path)} disabled={!s.task}><span class="title">{s.title}</span></button>
              {#if s.task}
                <button class="check" onclick={() => complete(s.task!)} aria-label="{s.title} 완료"><Icon name="check" size={16} /></button>
              {/if}
            </li>
          {/each}
        </ul>
      {/if}
    {/if}
  </section>

  <section class="card">
    <div class="card-head">
      <h2>할일</h2>
      <button class="more" onclick={() => onshow("tasks")}>전체 <Icon name="chevron-right" size={14} /></button>
    </div>
    <form class="quick" onsubmit={quickAdd}>
      <input bind:value={newText} placeholder="오늘 할일 추가" enterkeyhint="done" />
      <button type="submit" aria-label="추가" disabled={!newText.trim()}><Icon name="plus" size={18} /></button>
    </form>
    <ul class="todos">
      {#each late as t (`${t.path}:${t.line}`)}
        <li>
          <button class="box" onclick={() => complete(t)} aria-label="{t.text} 완료"></button>
          <button class="what" onclick={() => onopen(t.path)}>
            <span class="title">{t.text}</span>
            <span class="sub late">{dayLabel(dayOf(t)!, today)}</span>
          </button>
        </li>
      {/each}
      {#each todos as t (`${t.path}:${t.line}`)}
        <li>
          <button class="box" onclick={() => complete(t)} aria-label="{t.text} 완료"></button>
          <button class="what" onclick={() => onopen(t.path)}>
            <span class="title">{t.text}</span>
            {#if t.priority === "high" || t.priority === "highest"}<span class="sub high">중요</span>{/if}
          </button>
        </li>
      {/each}
    </ul>
    {#if loaded && todos.length + late.length === 0}
      <p class="empty">오늘 할일을 모두 끝냈어요.</p>
    {/if}
  </section>

  <section class="card">
    <div class="card-head">
      <h2>이번 달 돈</h2>
      <button class="more" onclick={() => onshow("finance")}>재무 <Icon name="chevron-right" size={14} /></button>
    </div>
    <div class="spend">
      <span class="big">{won(monthSpent)}</span>
      <span class="of">{budget ? `예산 ${won(budget)} 중` : "썼어요"}</span>
    </div>
    {#if budget}
      <div class="meter" role="meter" aria-valuemin={0} aria-valuemax={100} aria-valuenow={Math.round(share * 100)}
        aria-label="예산 사용">
        <span class="fill" class:over={share > monthShare + 0.05} style:width="{share * 100}%"></span>
        <span class="pace" style:left="{monthShare * 100}%" title="오늘까지 지난 날의 비율"></span>
      </div>
      <p class="hint">
        {budget - monthSpent >= 0 ? `${won(budget - monthSpent)} 남았어요` : `${won(monthSpent - budget)} 넘었어요`}
        {#if share > monthShare + 0.05} · 이번 달 속도보다 많이 쓰고 있어요{/if}
      </p>
    {/if}

    {#if todaySpent.length}
      <h3>오늘 쓴 돈 <span class="n">{won(outOf(todaySpent))}</span></h3>
      <ul class="money">
        {#each todaySpent as e (`${e.path}:${e.line}`)}
          <li>
            <button class="what" onclick={() => onopen(e.path)}>
              <span class="title">{e.memo.replace(/\s*\[[^\]]*\]\s*$/, "") || e.category || "지출"}</span>
              {#if e.category}<span class="sub">#{e.category}</span>{/if}
            </button>
            <span class="amt">−{won(e.amount)}</span>
          </li>
        {/each}
      </ul>
    {/if}

    {#if soon.length}
      <h3>다가오는 돈</h3>
      <ul class="money">
        {#each soon as u, i (i)}
          <li>
            <span class="what static">
              <span class="title">{u.name}</span>
              <span class="sub">{dayLabel(u.date, today)}{u.source === "card" ? " · 카드 대금" : ""}</span>
            </span>
            <span class="amt" class:in={u.income}>{u.income ? "+" : "−"}{won(u.amount)}</span>
          </li>
        {/each}
      </ul>
    {/if}
  </section>
</div>

<style>
  .today {
    flex: 1;
    min-height: 0;
    overflow-y: auto;
    display: flex;
    flex-direction: column;
    gap: 14px;
    padding: 20px max(16px, calc((100% - 640px) / 2)) 28px;
  }
  .today > :global(*) {
    flex: none;
  }
  .hero {
    padding: 4px 4px 2px;
  }
  .date {
    margin: 0;
    font-size: 14px;
    font-weight: 600;
    color: var(--accent);
  }
  h1 {
    margin: 4px 0 0;
    font-size: 26px;
    line-height: 1.3;
    font-weight: 700;
    letter-spacing: -0.01em;
  }
  .chips {
    display: flex;
    flex-wrap: wrap;
    gap: 6px;
    margin: 8px 0 0;
  }
  .chips span {
    padding: 2px 10px;
    border-radius: 999px;
    background: var(--accent-bg);
    color: var(--accent);
    font-size: 13px;
    font-weight: 600;
  }
  .chips .late {
    background: var(--danger-bg);
    color: var(--danger);
  }
  .next {
    display: flex;
    align-items: center;
    gap: 6px;
    margin: 8px 0 0;
    font-size: 14px;
    color: var(--text-muted);
  }
  .next b {
    color: var(--text);
    font-variant-numeric: tabular-nums;
  }
  .card {
    padding: 14px 14px 12px;
    border: 1px solid var(--border);
    border-radius: 14px;
    background: var(--bg);
  }
  .card-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    margin-bottom: 8px;
  }
  h2 {
    margin: 0;
    font-size: 16px;
    font-weight: 700;
  }
  h3 {
    display: flex;
    justify-content: space-between;
    margin: 16px 0 4px;
    font-size: 13px;
    font-weight: 600;
    color: var(--text-muted);
  }
  h3 .n {
    font-variant-numeric: tabular-nums;
  }
  .more {
    display: inline-flex;
    align-items: center;
    gap: 2px;
    border: 0;
    background: none;
    color: var(--text-muted);
    font: inherit;
    font-size: 13px;
    padding: 6px 4px;
    cursor: pointer;
  }
  .empty {
    margin: 4px 0;
    font-size: 14px;
    color: var(--text-faint);
  }
  ul {
    list-style: none;
    margin: 0;
    padding: 0;
  }
  .timeline li {
    display: flex;
    align-items: stretch;
    gap: 10px;
    min-height: 48px;
    padding: 4px 0;
  }
  .when {
    flex: none;
    width: 46px;
    display: flex;
    flex-direction: column;
    justify-content: center;
    font-variant-numeric: tabular-nums;
  }
  .when .t {
    font-size: 15px;
    font-weight: 600;
  }
  .when .e {
    font-size: 12px;
    color: var(--text-faint);
  }
  .bar {
    flex: none;
    width: 4px;
    border-radius: 2px;
    background: var(--accent);
    opacity: 0.55;
  }
  .now .bar {
    opacity: 1;
  }
  .now .when .t {
    color: var(--accent);
  }
  .past li {
    opacity: 0.55;
  }
  .past .bar {
    background: var(--text-faint);
  }
  .what {
    flex: 1;
    min-width: 0;
    display: flex;
    flex-direction: column;
    justify-content: center;
    gap: 2px;
    border: 0;
    background: none;
    color: var(--text);
    font: inherit;
    text-align: left;
    padding: 4px 0;
    cursor: pointer;
  }
  .what:disabled,
  .what.static {
    cursor: default;
    color: var(--text);
  }
  .title {
    font-size: 15px;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .sub {
    font-size: 12px;
    color: var(--text-faint);
  }
  .sub.live {
    color: var(--accent);
    font-weight: 600;
  }
  .sub.late,
  .sub.high {
    color: var(--danger);
  }
  .check {
    flex: none;
    align-self: center;
    width: 40px;
    height: 40px;
    display: inline-flex;
    align-items: center;
    justify-content: center;
    border: 1px solid var(--border);
    border-radius: 50%;
    background: none;
    color: var(--text-faint);
    cursor: pointer;
  }
  .check:active {
    background: var(--accent-bg);
    color: var(--accent);
  }
  .fold {
    display: inline-flex;
    align-items: center;
    gap: 4px;
    margin-top: 4px;
    border: 0;
    background: none;
    color: var(--text-muted);
    font: inherit;
    font-size: 13px;
    padding: 6px 0;
    cursor: pointer;
  }
  .quick {
    display: flex;
    gap: 8px;
    margin-bottom: 4px;
  }
  .quick input {
    flex: 1;
    min-width: 0;
    height: 42px;
    border: 1px solid var(--border);
    border-radius: 10px;
    background: var(--bg-side);
    color: var(--text);
    font: inherit;
    font-size: 15px;
    padding: 0 12px;
  }
  .quick button {
    flex: none;
    width: 42px;
    height: 42px;
    display: inline-flex;
    align-items: center;
    justify-content: center;
    border: 0;
    border-radius: 10px;
    background: var(--accent);
    color: #fff;
    cursor: pointer;
  }
  .quick button:disabled {
    opacity: 0.4;
  }
  .todos li,
  .money li {
    display: flex;
    align-items: center;
    gap: 12px;
    min-height: 46px;
  }
  .todos li + li,
  .money li + li {
    border-top: 1px solid var(--border);
  }
  .box {
    flex: none;
    width: 22px;
    height: 22px;
    border: 2px solid var(--text-faint);
    border-radius: 6px;
    background: none;
    cursor: pointer;
  }
  .box:active {
    border-color: var(--accent);
    background: var(--accent-bg);
  }
  .spend {
    display: flex;
    align-items: baseline;
    gap: 8px;
    flex-wrap: wrap;
  }
  .big {
    font-size: 26px;
    font-weight: 700;
    font-variant-numeric: tabular-nums;
    letter-spacing: -0.01em;
  }
  .of {
    font-size: 13px;
    color: var(--text-muted);
  }
  .meter {
    position: relative;
    height: 8px;
    margin-top: 10px;
    border-radius: 4px;
    background: var(--bg-side);
    border: 1px solid var(--border);
    overflow: visible;
  }
  .fill {
    position: absolute;
    inset: 0 auto 0 0;
    border-radius: 4px;
    background: var(--accent);
  }
  .fill.over {
    background: var(--danger);
  }
  .pace {
    position: absolute;
    top: -4px;
    bottom: -4px;
    width: 2px;
    background: var(--text);
    opacity: 0.5;
  }
  .hint {
    margin: 8px 0 0;
    font-size: 13px;
    color: var(--text-muted);
  }
  .amt {
    flex: none;
    font-size: 15px;
    font-weight: 600;
    font-variant-numeric: tabular-nums;
  }
  .amt.in {
    color: var(--accent);
  }
  .message.error {
    margin: 0;
    padding: 8px 12px;
    border-radius: 8px;
    background: var(--danger-bg);
    color: var(--danger);
    font-size: 13px;
  }
  /* Finger-sized: the "more" links and the round checkboxes. */
  @media (max-width: 640px) {
    .more {
      min-height: 44px;
      margin: -10px -8px;
      padding: 0 8px;
      font-size: 14px;
    }
    .box {
      position: relative;
      width: 26px;
      height: 26px;
    }
    .box::after {
      content: "";
      position: absolute;
      inset: -10px;
    }
    .check {
      width: 44px;
      height: 44px;
    }
  }
</style>