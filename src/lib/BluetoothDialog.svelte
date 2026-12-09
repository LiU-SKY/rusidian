<script lang="ts">
  import { onMount, untrack } from "svelte";
  import {
    btPcCancel, btPcPair, btPcStatus, btPcUnpair, btPhoneDevices, btPhonePair, btPhonePermission, btPhoneSetAuto,
    btPhoneStatus, btPhoneSync, btPhoneUnpair, onBtSync, phoneLocalOpenAccess, setSyncFolders,
    type BtDevice, type BtPcStatus, type BtPhoneStatus, type TreeNode,
  } from "./api";
  import Icon from "./Icon.svelte";
  import { mobile, onPhone } from "./mobile.svelte";

  interface Props {
    /** The vault's file tree (folders are offered for sync, on the PC). */
    tree: TreeNode[];
    /** Folders chosen now (shared with Git sync). */
    folders: string[];
    onclose: () => void;
    /** The folder choice was saved. */
    onfolders?: () => void;
    /** The phone synced (files may have changed). */
    beforesync?: () => Promise<void>;
    onsynced?: () => void;
  }

  let { tree, folders: startFolders, onclose, onfolders, beforesync, onsynced }: Props = $props();

  let error = $state<string | null>(null);
  let notice = $state<string | null>(null);
  let dialog: HTMLDivElement | undefined = $state();

  onMount(() => {
    const before = document.activeElement as HTMLElement | null;
    dialog?.focus();
    return () => {
      if (before?.isConnected) before.focus();
    };
  });

  function onkeydown(e: KeyboardEvent) {
    if (e.key === "Escape") {
      e.preventDefault();
      onclose();
    }
    e.stopPropagation();
  }

  const when = (ms: number | null | undefined) => {
    if (!ms) return "아직 안 함";
    const d = new Date(ms);
    const today = new Date().toDateString() === d.toDateString();
    const hm = `${String(d.getHours()).padStart(2, "0")}:${String(d.getMinutes()).padStart(2, "0")}`;
    return today ? `오늘 ${hm}` : `${d.getMonth() + 1}월 ${d.getDate()}일 ${hm}`;
  };
  const folderName = (path: string) => path.split(/[\\/]/).filter(Boolean).pop() ?? path;

  // ------------------------------------------------------------- the PC

  let pc = $state<BtPcStatus | null>(null);
  let selected = $state<string[]>(untrack(() => [...startFolders]));
  let folderDirty = $state(false);
  let open = $state<Record<string, boolean>>(
    untrack(() => Object.fromEntries(
      startFolders.flatMap((f) => f.split("/").slice(0, -1).map((_, i, a) => [a.slice(0, i + 1).join("/"), true])),
    )),
  );

  async function refreshPc() {
    try {
      pc = await btPcStatus();
    } catch (e) {
      error = String(e);
    }
  }

  async function pairPc() {
    error = null;
    try {
      await btPcPair();
      await refreshPc();
    } catch (e) {
      error = String(e);
    }
  }

  /** The unpair button asks once more (which phone, or "phone" on the phone). */
  let confirming = $state<string | null>(null);

  async function unpairPc(phone: string) {
    if (confirming !== phone) {
      confirming = phone;
      return;
    }
    confirming = null;
    try {
      await btPcUnpair(phone);
      await refreshPc();
    } catch (e) {
      error = String(e);
    }
  }

  async function saveFolders() {
    try {
      await setSyncFolders(selected);
      folderDirty = false;
      notice = "동기화할 폴더를 저장했습니다.";
      onfolders?.();
    } catch (e) {
      error = String(e);
    }
  }

  const covered = (path: string) => selected.some((s) => path === s || path.startsWith(`${s}/`));
  const coveredByParent = (path: string) => selected.some((s) => path.startsWith(`${s}/`));
  const partial = (path: string) => !covered(path) && selected.some((s) => s.startsWith(`${path}/`));
  function toggle(path: string, on: boolean) {
    const rest = selected.filter((s) => s !== path && !s.startsWith(`${path}/`));
    selected = on ? [...rest, path].sort() : rest;
    folderDirty = true;
  }
  const dirs = (nodes: TreeNode[]) => nodes.filter((n) => n.is_dir && !n.name.startsWith("."));

  // ----------------------------------------------------------- the phone

  let phone = $state<BtPhoneStatus | null>(null);
  let devices = $state<BtDevice[]>([]);
  let address = $state("");
  let code = $state("");
  let working = $state(false);

  async function refreshPhone() {
    try {
      phone = await btPhoneStatus();
      if (phone.permission && !phone.paired) {
        devices = await btPhoneDevices();
        if (!address || !devices.some((d) => d.address === address)) {
          address = devices.find((d) => d.computer)?.address ?? devices[0]?.address ?? "";
        }
      }
    } catch (e) {
      error = String(e);
    }
  }

  async function askPermission() {
    await btPhonePermission();
    // The system dialog answers later: look again a few times.
    for (const ms of [1500, 4000, 8000]) setTimeout(refreshPhone, ms);
  }

  async function run(work: () => Promise<{ text: string }>) {
    error = null;
    notice = null;
    working = true;
    try {
      await beforesync?.();
      const r = await work();
      notice = r.text;
      code = "";
      onsynced?.();
    } catch (e) {
      error = String(e);
    } finally {
      working = false;
      await refreshPhone();
    }
  }

  async function unpairPhone() {
    if (confirming !== "phone") {
      confirming = "phone";
      return;
    }
    confirming = null;
    await btPhoneUnpair();
    await refreshPhone();
  }

  async function setAuto(on: boolean) {
    await btPhoneSetAuto(on);
    await refreshPhone();
  }

  // ------------------------------------------------------------- refresh

  onMount(() => {
    if (onPhone) {
      refreshPhone();
      // Back from the system's notification access screen.
      const onShow = () => { if (!document.hidden) refreshPhone(); };
      document.addEventListener("visibilitychange", onShow);
      return () => document.removeEventListener("visibilitychange", onShow);
    }
    refreshPc();
    // The code's countdown, and what the server thread reports.
    const tick = setInterval(() => { if (pc?.code) refreshPc(); }, 1000);
    const unlisten = onBtSync(refreshPc);
    return () => {
      clearInterval(tick);
      unlisten.then((u) => u());
    };
  });

  function close() {
    if (!onPhone && pc?.code) btPcCancel();
    onclose();
  }
</script>

{#snippet branchList(nodes: TreeNode[], depth: number)}
  {#each dirs(nodes) as n (n.path)}
    {@const sub = dirs(n.children)}
    <li>
      <div class="frow" style:padding-left="{depth * 18}px">
        {#if sub.length}
          <button class="twisty" onclick={() => (open[n.path] = !open[n.path])} aria-label={open[n.path] ? "접기" : "펼치기"}>
            <Icon name={open[n.path] ? "chevron-down" : "chevron-right"} size={13} />
          </button>
        {:else}
          <span class="twisty"></span>
        {/if}
        <label>
          <input type="checkbox" checked={covered(n.path)} indeterminate={partial(n.path)} disabled={coveredByParent(n.path)}
            onchange={(e) => toggle(n.path, e.currentTarget.checked)} />
          {n.name}
        </label>
      </div>
      {#if sub.length && open[n.path]}<ul>{@render branchList(n.children, depth + 1)}</ul>{/if}
    </li>
  {/each}
{/snippet}

<div class="backdrop" role="presentation" onpointerdown={(e) => e.target === e.currentTarget && close()}>
  <div class="dialog" class:phone={mobile.on} role="dialog" aria-modal="true" aria-labelledby="bt-title" tabindex="-1"
    bind:this={dialog} {onkeydown}>
    <header>
      <Icon name="bluetooth" size={18} />
      <h2 id="bt-title">{onPhone ? "PC와 블루투스 동기화" : "휴대폰 블루투스 동기화"}</h2>
      <button class="close" onclick={close} aria-label="닫기"><Icon name="close" size={16} /></button>
    </header>

    <div class="body">
      {#if error}<p class="warn" role="alert">{error}</p>{/if}
      {#if notice}<p class="ok" aria-live="polite">{notice}</p>{/if}

      {#if !onPhone}
        {#if pc && !pc.supported}
          <p class="warn">블루투스 동기화는 Windows PC에서만 됩니다.</p>
        {:else if pc}
          <section>
            <p class="state">
              <span class={["dot", pc.listening ? "on" : "off"]} aria-hidden="true"></span>
              {#if pc.listening}휴대폰을 기다리는 중 (Rusidian이 켜져 있는 동안)
              {:else if pc.error}{pc.error}
              {:else if !pc.phones.length && !pc.code}아직 연결한 휴대폰이 없습니다.
              {:else}블루투스를 준비하는 중…{/if}
            </p>
          </section>

          {#if pc.code}
            <section class="code-box">
              <p>휴대폰의 Rusidian에서 왼쪽 메뉴 아래 <b>PC 동기화</b>를 열고 이 PC를 고른 뒤 아래 숫자를 입력하세요.</p>
              <div class="code" aria-label="연결 코드">{pc.code.code.slice(0, 3)} {pc.code.code.slice(3)}</div>
              <p class="help">
                {Math.floor(pc.code.seconds_left / 60)}분 {pc.code.seconds_left % 60}초 동안 유효 · 이 vault(<b>{folderName(pc.code.vault)}</b>)와 동기화합니다
                {#if pc.code.tries_left < 5} · 남은 시도 {pc.code.tries_left}번{/if}
              </p>
              <button class="link" onclick={async () => { await btPcCancel(); await refreshPc(); }}>코드 닫기</button>
            </section>
          {/if}

          <section>
            <h3>연결한 휴대폰</h3>
            {#if pc.phones.length}
              <ul class="phones">
                {#each pc.phones as p (p.phone)}
                  <li>
                    <div class="pinfo">
                      <b>{p.name}</b> <span class="muted">→ {folderName(p.vault)}</span>
                      <div class={["last", { bad: !p.last_ok }]}>마지막 동기화: {when(p.last_sync)}{p.last_result ? ` · ${p.last_result}` : ""}</div>
                    </div>
                    <button class="small danger" onclick={() => unpairPc(p.phone)}>{confirming === p.phone ? "정말 끊기" : "연결 끊기"}</button>
                  </li>
                {/each}
              </ul>
            {:else}
              <p class="muted">없음</p>
            {/if}
            {#if !pc.code}
              <button class="primary" onclick={pairPc}><Icon name="plus" size={14} /> 휴대폰 연결</button>
            {/if}
            <p class="help">
              먼저 Windows 설정의 <b>Bluetooth 및 장치</b>에서 휴대폰과 PC를 한 번 페어링해 두세요. 그 뒤로는 휴대폰이 가까이 오면
              (15분마다, 둘이 블루투스로 연결될 때, 휴대폰에 은행·카드 알림이 올 때) 알아서 동기화합니다. 인터넷을 거치지 않습니다.
            </p>
            <p class="help">
              처음 연결하면 설정과 재무 노트(가계부·자산·고정지출 기록과 데일리 노트)를 먼저 보내고, 휴대폰은 알림을 읽을 은행·카드 앱을 스스로 고릅니다.
              휴대폰에 온 은행·카드 알림은 동기화 때 이 PC로 와서 가계부에 적힙니다.
            </p>
          </section>

          <section>
            <h3>동기화할 것</h3>
            <p class="help"><code>.obsidian</code> 설정 폴더는 항상, 노트 폴더는 고른 것만 오갑니다. Git 동기화와 같은 선택입니다.
              양쪽에서 같은 파일을 고치면 PC 쪽이 원래 이름을 갖고, 휴대폰 쪽은 <code>(충돌 …)</code> 사본으로 둘 다 남습니다.</p>
            {#if dirs(tree).length}
              <ul class="tree">{@render branchList(tree, 0)}</ul>
              {#if folderDirty}<button class="primary" onclick={saveFolders}>폴더 선택 저장</button>{/if}
            {:else}
              <p class="muted">vault에 폴더가 없습니다.</p>
            {/if}
          </section>
        {/if}
      {:else if phone}
        {#if !phone.supported}
          <p class="warn">이 휴대폰에는 블루투스가 없습니다.</p>
        {:else if !phone.permission}
          <section>
            <p>PC에 연결하려면 <b>근처 기기</b> 권한이 필요합니다.</p>
            <button class="primary" onclick={askPermission}>권한 허용</button>
          </section>
        {:else if !phone.enabled}
          <p class="warn">블루투스를 켜 주세요.</p>
          <button onclick={refreshPhone}>다시 확인</button>
        {:else if phone.paired}
          <section>
            <p class="state"><span class={["dot", phone.last_ok ? "on" : "off"]} aria-hidden="true"></span>
              <b>{phone.pc_name}</b>{phone.vault_name ? ` · ${phone.vault_name}` : ""}</p>
            <p class={["last", { bad: !phone.last_ok }]}>마지막 동기화: {when(phone.last_sync)}{phone.last_result ? ` · ${phone.last_result}` : ""}</p>
            <button class="primary" disabled={working || phone.busy} onclick={() => run(btPhoneSync)}>
              {working || phone.busy ? "동기화 중…" : "지금 동기화"}
            </button>
          </section>
          <section>
            <h3>휴대폰 준비</h3>
            <ul class="setup">
              <li class="done">PC와 연결 · 재무 노트와 설정 받기</li>
              <li class={phone.apps_picked ? "done" : "todo"}>
                {#if phone.apps_picked}알림 읽을 앱 {phone.apps_picked}개{phone.setup_apps ? `: ${phone.setup_apps}` : ""}
                {:else}알림 읽을 앱: 재무 → 휴대폰 알림에서 고르세요{/if}
              </li>
              <li class={phone.notification_access ? "done" : "todo"}>
                {#if phone.notification_access}알림 접근 허용됨
                {:else}알림 접근 허용 <button class="small" onclick={() => phoneLocalOpenAccess().catch((e) => (error = String(e)))}>설정 열기</button>{/if}
              </li>
              <li class={phone.auto ? "done" : "todo"}>자동 동기화</li>
            </ul>
            <p class="help">은행·카드 알림은 모아 두었다가 PC와 동기화할 때 PC로 보냅니다. PC가 가계부에 적고 그 기록이 이 휴대폰으로 돌아옵니다.</p>
          </section>
          <section>
            <label class="item"><input type="checkbox" checked={phone.auto} onchange={(e) => setAuto(e.currentTarget.checked)} />
              <span>자동 동기화 <span class="muted">— 15분마다, 그리고 PC와 블루투스로 연결될 때. PC가 멀리 있으면 몇 초 만에 그냥 넘어갑니다.</span></span></label>
          </section>
          <section>
            <button class="small danger" onclick={unpairPhone}>{confirming === "phone" ? "정말 끊기 (다시 쓰려면 코드로 다시 연결)" : "PC와 연결 끊기"}</button>
          </section>
        {:else}
          <section>
            <ol class="steps">
              <li>휴대폰 블루투스 설정에서 PC와 한 번 페어링합니다.</li>
              <li>PC의 Rusidian에서 <b>명령 팔레트 → 휴대폰 블루투스 동기화 → 휴대폰 연결</b>을 눌러 6자리 코드를 띄웁니다.</li>
              <li>아래에서 PC를 고르고 코드를 입력합니다.</li>
            </ol>
            {#if devices.length}
              <label class="field">PC
                <select bind:value={address}>
                  {#each devices as d (d.address)}<option value={d.address}>{d.name}{d.computer ? "" : " (컴퓨터가 아닐 수 있음)"}</option>{/each}
                </select>
              </label>
              <label class="field">PC에 보이는 코드
                <input inputmode="numeric" autocomplete="one-time-code" maxlength="7" placeholder="123 456" bind:value={code} />
              </label>
              <button class="primary" disabled={working || !address || code.replace(/\D/g, "").length !== 6}
                onclick={() => run(() => btPhonePair(address, code))}>{working ? "연결하는 중…" : "연결하고 동기화"}</button>
            {:else}
              <p class="warn">페어링된 기기가 없습니다. 휴대폰 블루투스 설정에서 PC를 먼저 페어링하세요.</p>
              <button onclick={refreshPhone}>다시 확인</button>
            {/if}
          </section>
        {/if}
      {/if}
    </div>
  </div>
</div>

<style>
  .backdrop {
    position: fixed;
    inset: 0;
    z-index: 60;
    background: rgb(0 0 0 / 0.25);
    display: flex;
    align-items: center;
    justify-content: center;
  }
  .dialog {
    width: min(560px, calc(100vw - 32px));
    max-height: calc(100vh - 48px);
    display: flex;
    flex-direction: column;
    background: var(--bg);
    border: 1px solid var(--border);
    border-radius: 10px;
    box-shadow: 0 16px 48px rgb(0 0 0 / 0.25);
    outline: none;
  }
  .dialog.phone {
    width: calc(100vw - 20px);
  }
  header {
    display: flex;
    align-items: center;
    gap: 8px;
    padding: 14px 14px 10px 20px;
    border-bottom: 1px solid var(--border);
  }
  h2 {
    margin: 0;
    font-size: 16px;
  }
  .close {
    margin-left: auto;
    display: inline-flex;
    border: 0;
    background: none;
    color: var(--text-muted);
    padding: 5px;
    border-radius: 5px;
    cursor: pointer;
  }
  .body {
    flex: 1;
    min-height: 0;
    overflow: auto;
    padding: 6px 20px 16px;
    font-size: 13px;
  }
  section {
    padding: 10px 0;
    border-bottom: 1px solid var(--border);
  }
  section:last-child {
    border-bottom: 0;
  }
  h3 {
    margin: 0 0 8px;
    font-size: 13px;
  }
  p {
    margin: 0 0 8px;
    line-height: 1.6;
  }
  .state {
    display: flex;
    align-items: center;
    gap: 8px;
    margin: 0;
  }
  .dot {
    width: 8px;
    height: 8px;
    border-radius: 50%;
    flex: none;
  }
  .dot.on {
    background: #3aa55d;
  }
  .dot.off {
    background: var(--text-faint);
  }
  .code-box {
    text-align: center;
  }
  .code {
    font-family: var(--font-mono);
    font-size: 34px;
    font-weight: 600;
    letter-spacing: 4px;
    margin: 6px 0 4px;
  }
  .phones {
    list-style: none;
    margin: 0 0 10px;
    padding: 0;
  }
  .phones li {
    display: flex;
    align-items: center;
    gap: 10px;
    padding: 6px 0;
  }
  .pinfo {
    flex: 1;
    min-width: 0;
  }
  .last {
    font-size: 12px;
    color: var(--text-faint);
  }
  .last.bad {
    color: var(--danger);
  }
  .help {
    margin: 8px 0 0;
    font-size: 12px;
    color: var(--text-faint);
  }
  .help b {
    color: var(--text-muted);
  }
  .muted {
    color: var(--text-faint);
  }
  code {
    font-family: var(--font-mono);
    background: var(--code-bg);
    padding: 0 3px;
    border-radius: 3px;
  }
  .setup {
    list-style: none;
    margin: 0 0 6px;
    padding: 0;
    line-height: 2;
  }
  .setup li::before {
    display: inline-block;
    width: 22px;
  }
  .setup li.done::before {
    content: "✓";
    color: #3aa55d;
  }
  .setup li.todo::before {
    content: "○";
    color: var(--text-faint);
  }
  .steps {
    margin: 0 0 10px;
    padding-left: 20px;
    line-height: 1.7;
  }
  .field {
    display: flex;
    flex-direction: column;
    gap: 4px;
    margin-bottom: 10px;
    font-size: 12px;
    color: var(--text-muted);
  }
  input:not([type="checkbox"]),
  select {
    border: 1px solid var(--border);
    border-radius: 6px;
    background: var(--bg);
    color: var(--text);
    font: inherit;
    font-size: 15px;
    padding: 8px;
    outline: none;
  }
  input:focus,
  select:focus {
    border-color: var(--accent);
  }
  input[type="checkbox"] {
    accent-color: var(--accent);
  }
  .item {
    display: flex;
    gap: 8px;
    align-items: flex-start;
  }
  .item input {
    margin-top: 3px;
  }
  .tree,
  .tree ul {
    list-style: none;
    margin: 0;
    padding: 0;
  }
  .tree {
    margin: 8px 0;
    max-height: 200px;
    overflow: auto;
    border: 1px solid var(--border);
    border-radius: 8px;
    padding: 6px;
  }
  .frow {
    display: flex;
    align-items: center;
    gap: 2px;
  }
  .frow label {
    display: flex;
    align-items: center;
    gap: 6px;
    padding: 2px 0;
  }
  .twisty {
    flex: none;
    width: 20px;
    height: 20px;
    display: inline-flex;
    align-items: center;
    justify-content: center;
    border: 0;
    background: none;
    color: var(--text-faint);
    padding: 0;
    cursor: pointer;
  }
  .warn {
    padding: 8px 10px;
    border-radius: 6px;
    background: var(--danger-bg);
    color: var(--danger);
    font-size: 12px;
  }
  .ok {
    padding: 8px 10px;
    border-radius: 6px;
    background: var(--bg-side);
    font-size: 12px;
  }
  .link {
    border: 0;
    background: none;
    color: var(--accent);
    font: inherit;
    font-size: 12px;
    padding: 0;
    cursor: pointer;
  }
  button:not(.close):not(.twisty):not(.link) {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    border: 1px solid var(--border);
    border-radius: 6px;
    background: var(--bg);
    color: var(--text);
    font: inherit;
    font-size: 13px;
    padding: 6px 14px;
    cursor: pointer;
  }
  button.primary {
    border-color: var(--accent);
    background: var(--accent);
    color: #fff;
  }
  button.small {
    font-size: 12px;
    padding: 4px 10px;
  }
  button.danger {
    color: var(--danger);
  }
  button:disabled {
    opacity: 0.5;
    cursor: default;
  }
</style>
