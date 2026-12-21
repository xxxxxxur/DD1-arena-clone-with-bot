/**
 * Butcher's Circus Championship Mode (BO3 Simultaneous Ban/Pick Arena) Frontend Module.
 */

export function createChampionshipController(ctx) {
  const { $, appState, heroName, showView, connectRoom, closeAllBuildingModals, openBuildingModal, draftStage } = ctx;

  const champState = {
    stagedHeroes: [],
    lastStepKey: null,
    lastRevealKey: null,
    labMode: "standard", // "standard" | "championship"
    hoveredHero: null,
  };

  function updateDraftPosters(draft, viewerSeat) {
    if (!draft || !draftStage) return;

    const p0Picks = draft.p0_picks || [];
    const p1Picks = draft.p1_picks || [];

    // Left mural: hovered/staged hero if viewer is seat 0, else latest P0 revealed pick
    let leftHero = null;
    if (viewerSeat === 0 && champState.hoveredHero) {
      leftHero = champState.hoveredHero;
    } else if (viewerSeat === 0 && champState.stagedHeroes.length) {
      leftHero = champState.stagedHeroes[champState.stagedHeroes.length - 1];
    } else if (p0Picks.length) {
      leftHero = p0Picks[p0Picks.length - 1];
    }

    // Right mural: hovered/staged hero if viewer is seat 1, else latest P1 revealed pick
    let rightHero = null;
    if (viewerSeat === 1 && champState.hoveredHero) {
      rightHero = champState.hoveredHero;
    } else if (viewerSeat === 1 && champState.stagedHeroes.length) {
      rightHero = champState.stagedHeroes[champState.stagedHeroes.length - 1];
    } else if (p1Picks.length) {
      rightHero = p1Picks[p1Picks.length - 1];
    }

    draftStage.setPosterHeroes(leftHero, rightHero);
  }

  function getChampionshipBots() {
    const fromServer = appState.bootstrap?.championship_bots;
    if (Array.isArray(fromServer) && fromServer.length) return fromServer;
    return [
      { id: "gpt_6_3_astra", tier: "T0+", bp_strategy: "execution", label_zh: "[T0+ · 冠军] GPT 6.3 Astra (31点分层采样 · 极速处决)", label_en: "[T0+ · Champion] GPT 6.3 Astra (31-pt Stratified · Execution)", desc_zh: "真随机锦标赛56-0全胜冠军：31样本3通道重归一化期望搜索 + 十字军/赏金P3复用极速斩杀", desc_en: "True-RNG 56-0 Champion: 31-sample 3-lane renormalized ChanceOracle + Crusader/BH P3 execution" },
      { id: "gpt_6_2_astra", tier: "T0", bp_strategy: "counterpoint", label_zh: "[T0 · 亚军] GPT 6.2 Astra (P3永动修女 · 针对换装)", label_en: "[T0 · Runner-Up] GPT 6.2 Astra (P3 Vestal · Counter-Equip)", desc_zh: "真随机47-9独一档亚军：位掩码无畏机会成本BP、P3永动修女与反拉人换装 + 多样本搜索", desc_en: "True-RNG 47-9 Runner-Up: Bitmask reserve-cost BP, P3 Vestal core, anti-pull counter-loadouts" },
      { id: "gemini_4_neon", tier: "T1", bp_strategy: "expectimax", label_zh: "[T1 · 季军] Gemini 4 Neon (16样本Expectimax · 正交拉丁方)", label_en: "[T1 · 3rd] Gemini 4 Neon (16-Sample Expectimax · Latin-Square)", desc_zh: "非GPT_6阵营最强者：16样本去重根层期望 + 4世界正交拉丁方Alpha-Beta + 均衡三局体系", desc_en: "Top challenger: 16-sample deduped root Expectimax + 4-world orthogonal Latin-Square Alpha-Beta" },
      { id: "gemini_4_hydrogen", tier: "T1", bp_strategy: "blueprint", label_zh: "[T1 · 黑马] Gemini 4 Hydrogen (闪避恐怖 · G3华丽舞队)", label_en: "[T1 · Dark Horse] Gemini 4 Hydrogen (Dodge Horror · Dance G3)", desc_zh: "真随机59.4% & 单败淘汰亚军：2088行巨型蓝图库，高闪避心脏病折磨流与G3舞队绝杀", desc_en: "True-RNG 59.4% & Single-elim runner-up: 2088-line blueprint library, Dodge Horror & G3 Dance" },
      { id: "gpt_6_3_luna", tier: "T1", bp_strategy: "crn_3stage", label_zh: "[T1 · 灰度测试] GPT 6.3 Luna (3060全阵 · 3阶段CRN)", label_en: "[T1 · Gray Test] GPT 6.3 Luna (3060 Lineups · 3-Stage CRN)", desc_zh: "真随机56.2% (ELO 1613)：枚举全3060种阵容+苦修/咒缚核心，3阶段CRN多采样前瞻", desc_en: "True-RNG 56.2% (ELO 1613): full 3,060-lineup eval + 3-stage CRN multi-sample rollout" },
      { id: "gemini_4_helium", tier: "T2 · 黑马", bp_strategy: "antithetic", label_zh: "[T2 · 黑马] Gemini 4 Helium (对偶CRN · 零冲突三局)", label_en: "[T2 · Dark Horse] Gemini 4 Helium (Antithetic CRN · 3-Game Plan)", desc_zh: "真随机48.4% & 单败四强：对偶方差缩减CRN搜索 + 压力链/标记爆发/苦修三局零冲突体系", desc_en: "True-RNG 48.4% & Semifinalist: Antithetic CRN rollout search + zero-conflict 3-game BO3 plans" },
      { id: "deepseek_1214", tier: "T3", bp_strategy: "planned", label_zh: "[T3] DeepSeek V4.1F 1214 (DeepSeek Next · P3留强避锁)", label_en: "[T3] DeepSeek V4.1F 1214 (DeepSeek Next · Planned P3 Draft)", desc_zh: "真随机25.0%：将最强双核留至P3躲避无畏自锁 + 确定性期望Oracle与回合威胁补偿", desc_en: "True-RNG 25.0%: saves top duo for P3 double-pick + deterministic expected-value Oracle" },
      { id: "gpt_6_luna", tier: "T3", bp_strategy: "heuristic", label_zh: "[T3] GPT 6 Luna (启发式直觉 · 浅层前瞻)", label_en: "[T3] GPT 6 Luna (Heuristic Model · Shallow Lookahead)", desc_zh: "真随机10.9%：灵活角色池BP + 70%静态技能目标估值模型与3宽度浅层前瞻", desc_en: "True-RNG 10.9%: flexible role draft + 70% static skill/target heuristic with 3-wide lookahead" },
      { id: "deepseek_1017", tier: "T3", bp_strategy: "package", label_zh: "[T3] DeepSeek V4.1F 1017 (训犬神秘P3复用 · 稳健搜索)", label_en: "[T3] DeepSeek V4.1F 1017 (HM+Occ P3 Core · Beam Alpha-Beta)", desc_zh: "第一季53.6% / 真随机4.7%：固定训犬师+神秘学者P3三局复用 + Beam/Alpha-Beta搜索", desc_en: "S1 53.6% / True-RNG 4.7%: shared Houndmaster+Occultist P3 backline + Beam/Alpha-Beta" },
    ];
  }

  function populateChampionshipSelects() {
    const bots = getChampionshipBots();
    const fill = (selId, defaultIdx = 0) => {
      const sel = $(selId);
      if (!sel) return;
      const prev = sel.value;
      sel.innerHTML = "";
      for (const b of bots) {
        const opt = document.createElement("option");
        opt.value = b.id;
        opt.textContent = appState.lang === "zh" ? (b.label_zh || b.label || b.id) : (b.label_en || b.label || b.id);
        sel.appendChild(opt);
      }
      if (prev && [...sel.options].some((o) => o.value === prev)) {
        sel.value = prev;
      } else if (bots[defaultIdx]) {
        sel.value = bots[defaultIdx].id;
      }
    };
    fill("champ-vsbot-bot", 0);
    fill("champ-bvb-bot0", 0);
    fill("champ-bvb-bot1", 1);
    updateVsBotDesc();
  }

  function updateVsBotDesc() {
    const el = $("champ-vsbot-desc");
    const sel = $("champ-vsbot-bot");
    if (!el || !sel) return;
    const found = getChampionshipBots().find((b) => b.id === sel.value);
    if (!found) { el.textContent = ""; return; }
    el.textContent = appState.lang === "zh" ? (found.desc_zh || "") : (found.desc_en || "");
  }

  function bindChampionshipEvents() {
    // Modal tabs
    for (const tab of document.querySelectorAll(".champ-tab")) {
      tab.addEventListener("click", () => {
        for (const t of document.querySelectorAll(".champ-tab")) t.classList.remove("active");
        tab.classList.add("active");
        const target = tab.dataset.champTab;
        for (const p of document.querySelectorAll(".champ-panel")) p.classList.add("hidden");
        $(`champ-panel-${target}`)?.classList.remove("hidden");
        appState.audio.playUiClick();
      });
    }

    $("champ-vsbot-bot")?.addEventListener("change", updateVsBotDesc);

    // Start Championship vs Bot
    $("btn-start-champ-vsbot")?.addEventListener("click", async () => {
      appState.audio.playLockIn();
      closeAllBuildingModals();
      const botId = $("champ-vsbot-bot")?.value || "gpt_6_3_astra";
      const res = await fetch("/api/rooms", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          mode: "vs_bot",
          championship: true,
          arena_tier: $("arena-tier-select").value,
          bot1_type: botId,
          bot1_class: botId,
          save_pvb_replay: Boolean($("champ-vsbot-save-replay")?.checked),
        }),
      });
      const data = await res.json();
      if (!res.ok || !data.room_id) {
        alert(data.error || "创建冠军赛房间失败");
        return;
      }
      connectRoom(data.room_id, "0");
    });

    // Start Championship PvP
    $("btn-create-champ-pvp")?.addEventListener("click", async () => {
      appState.audio.playLockIn();
      closeAllBuildingModals();
      const res = await fetch("/api/rooms", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          mode: "pvp",
          championship: true,
          arena_tier: $("arena-tier-select").value,
        }),
      });
      const data = await res.json();
      if (!res.ok || !data.room_id) {
        alert(data.error || "创建双人冠军赛房间失败");
        return;
      }
      connectRoom(data.room_id, "0");
    });

    $("btn-join-champ-pvp")?.addEventListener("click", () => {
      const code = $("champ-join-room-input")?.value?.trim().toUpperCase();
      if (!code) return;
      appState.audio.playUiClick();
      closeAllBuildingModals();
      connectRoom(code, "auto");
    });

    // Start Championship Bot vs Bot Spectate
    $("btn-start-champ-bvb")?.addEventListener("click", async () => {
      appState.audio.playLockIn();
      closeAllBuildingModals();
      const b0 = $("champ-bvb-bot0")?.value || "gpt_6_3_astra";
      const b1 = $("champ-bvb-bot1")?.value || "gpt_6_2_astra";
      const res = await fetch("/api/rooms", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          mode: "bot_vs_bot",
          championship: true,
          arena_tier: $("arena-tier-select").value,
          bot0_type: b0,
          bot0_class: b0,
          bot1_type: b1,
          bot1_class: b1,
        }),
      });
      const data = await res.json();
      if (!res.ok || !data.room_id) {
        alert(data.error || "创建冠军赛观战房间失败");
        return;
      }
      connectRoom(data.room_id, "spectator");
    });

    // Jump from Championship Modal to Championship Tournament Lab
    $("btn-open-champ-tournament")?.addEventListener("click", () => {
      closeAllBuildingModals();
      openBuildingModal("rankings");
      setLabMode("championship");
    });

    // Rankings Lab mode tabs
    $("btn-lab-mode-std")?.addEventListener("click", () => {
      setLabMode("standard");
      appState.audio.playUiClick();
    });
    $("btn-lab-mode-champ")?.addEventListener("click", () => {
      setLabMode("championship");
      appState.audio.playUiClick();
    });

    // Draft view PvP helpers
    $("btn-draft-open-p2")?.addEventListener("click", () => {
      if (!appState.roomId) return;
      const url = `${window.location.origin}/?room=${encodeURIComponent(appState.roomId)}&seat=1`;
      window.open(url, "_blank");
    });
    $("btn-draft-copy-p2")?.addEventListener("click", async () => {
      if (!appState.roomId) return;
      const url = `${window.location.origin}/?room=${encodeURIComponent(appState.roomId)}&seat=1`;
      try {
        await navigator.clipboard.writeText(url);
        $("btn-draft-copy-p2").textContent = "已复制";
        setTimeout(() => { $("btn-draft-copy-p2").textContent = "复制链接"; }, 1600);
      } catch {
        prompt("Player 2 Link:", url);
      }
    });

    // Draft Lock-In button
    $("btn-draft-lock")?.addEventListener("click", () => {
      const room = appState.roomInfo;
      const draft = room?.draft;
      if (!draft || !appState.ws || appState.ws.readyState !== 1) return;
      const need = draft.step_required_count || 1;
      if (champState.stagedHeroes.length !== need) return;
      appState.audio.playLockIn();
      appState.ws.send(JSON.stringify({
        type: "DRAFT_SUBMIT",
        heroes: [...champState.stagedHeroes],
      }));
      champState.stagedHeroes = [];
    });

    // Next game button in results modal
    $("btn-next-game")?.addEventListener("click", () => {
      $("results-modal").classList.add("hidden");
      if (appState.ws && appState.ws.readyState === 1) {
        appState.audio.playLockIn();
        appState.ws.send(JSON.stringify({ type: "NEXT_GAME" }));
      }
    });
  }

  function setLabMode(mode) {
    champState.labMode = mode;
    $("btn-lab-mode-std")?.classList.toggle("active", mode === "standard");
    $("btn-lab-mode-champ")?.classList.toggle("active", mode === "championship");
    const isChamp = mode === "championship";

    // Adjust budget input & matches default hint
    ctx.updateLabBudgetUi?.();
    const matchesInput = $("lab-matches");
    if (matchesInput && isChamp && parseInt(matchesInput.value, 10) > 10) {
      matchesInput.value = "4";
    }
    const bulkSel = $("lab-bulk-bot");
    const bulkBtn = $("btn-lab-apply-bulk");
    const classicBtn = $("btn-lab-select-classic");
    if (bulkSel) bulkSel.classList.toggle("hidden", isChamp);
    if (bulkBtn) bulkBtn.classList.toggle("hidden", isChamp);
    if (classicBtn) classicBtn.classList.toggle("hidden", isChamp);

    const runBtn = $("btn-run-lab");
    if (runBtn) {
      runBtn.textContent = isChamp ? "运行冠军赛 BO3 锦标赛" : "运行无头锦标赛";
    }

    if (isChamp) {
      renderChampionshipLabPicker();
    } else {
      ctx.populateTournamentTeamPicker?.(false);
    }
  }

  function renderChampionshipLabPicker() {
    const container = $("lab-team-list");
    if (!container) return;
    container.innerHTML = "";
    const bots = getChampionshipBots();
    for (const b of bots) {
      const row = document.createElement("div");
      row.className = "lab-team-chip checked champ-lab-chip";
      const label = document.createElement("label");
      label.className = "lab-team-check";
      const cb = document.createElement("input");
      cb.type = "checkbox";
      cb.value = b.id;
      cb.checked = true;
      cb.addEventListener("change", () => {
        row.classList.toggle("checked", cb.checked);
        ctx.updateTournamentSelectionSummary?.();
      });
      const tierBadge = document.createElement("span");
      tierBadge.className = `champ-tier-pill tier-${b.tier.replace("+", "p").toLowerCase()}`;
      tierBadge.textContent = b.tier;
      const nameSpan = document.createElement("span");
      nameSpan.className = "lab-team-name";
      nameSpan.textContent = appState.lang === "zh" ? (b.label_zh || b.id) : (b.label_en || b.id);
      label.appendChild(cb);
      label.appendChild(tierBadge);
      label.appendChild(nameSpan);
      row.appendChild(label);
      container.appendChild(row);
    }
    ctx.updateTournamentSelectionSummary?.();
  }

  // ------------------------------------------------------------------ Draft View Rendering

  function renderDraftView() {
    const room = appState.roomInfo;
    const draft = room?.draft;
    if (!room || !draft) return;

    showView("view-draft");
    $("champ-series-bar")?.classList.add("hidden");

    const stepKey = `${draft.series_game}_${draft.step}`;
    if (champState.lastStepKey !== stepKey) {
      champState.stagedHeroes = [];
      champState.lastStepKey = stepKey;
    }

    const revealKey = `${draft.series_game}_${draft.last_reveal_step}_${(draft.last_reveal_p0 || []).join(",")}_${(draft.last_reveal_p1 || []).join(",")}`;
    if (draft.last_reveal_step && champState.lastRevealKey !== revealKey) {
      champState.lastRevealKey = revealKey;
      appState.audio.playLockIn();
    }

    const seat = appState.seat;
    const isPlayer = seat === 0 || seat === 1;
    const mySubmitted = seat === 0 ? draft.p0_submitted : seat === 1 ? draft.p1_submitted : true;
    const isActionStep = ["P1", "B1", "P2", "P3"].includes(draft.step);
    const canAct = isPlayer && isActionStep && !mySubmitted;

    // Topbar names, statuses, and BO3 pips
    $("draft-p0-name").textContent = room.p0_name || "Player 1";
    $("draft-p1-name").textContent = room.p1_name || "Player 2";
    $("draft-p0-status").textContent = formatSideDraftStatus(room, draft, 0);
    $("draft-p1-status").textContent = formatSideDraftStatus(room, draft, 1);

    renderBo3Pips($("draft-p0-pips"), draft.series_score?.[0] || 0, "p0");
    renderBo3Pips($("draft-p1-pips"), draft.series_score?.[1] || 0, "p1");

    $("draft-p0-tag")?.classList.toggle("hidden", seat !== 0);
    $("draft-p1-tag")?.classList.toggle("hidden", seat !== 1);

    // Center crest & timeline
    $("draft-game-title").textContent = appState.lang === "zh"
      ? `冠军赛 · 第 ${draft.series_game} 局 / 三局两胜 (BO3)`
      : `CHAMPIONSHIP · GAME ${draft.series_game} / BO3`;

    const steps = [
      { id: "P1", label: "P1 选1" },
      { id: "B1", label: "B1 禁1" },
      { id: "P2", label: "P2 选1" },
      { id: "P3", label: "P3 选2" },
      { id: "LOADOUT", label: "配装" },
    ];
    const order = ["P1", "B1", "P2", "P3", "LOADOUT", "COMBAT", "GAME_OVER", "SERIES_OVER"];
    const curIdx = order.indexOf(draft.step);
    const tl = $("draft-timeline");
    tl.innerHTML = "";
    for (const s of steps) {
      const idx = order.indexOf(s.id);
      const pill = document.createElement("span");
      pill.className = "tl-step"
        + (s.id === draft.step ? " active" : "")
        + (idx < curIdx ? " done" : "")
        + (s.id === "B1" ? " is-ban" : "");
      pill.textContent = s.label;
      tl.appendChild(pill);
    }

    // PvP invite quick bar
    const showPvp = room.mode === "pvp";
    $("draft-pvp-bar")?.classList.toggle("hidden", !showPvp);
    if (showPvp) {
      $("draft-room-code").textContent = room.room_id;
    }

    // Step banner
    const stepBanner = $("draft-step-banner");
    stepBanner.classList.toggle("ban-phase", draft.step === "B1");
    $("draft-step-badge").textContent = draft.step;
    $("draft-step-title").textContent = appState.lang === "zh" ? draft.step_desc_zh : draft.step_desc_en;

    if (!isPlayer) {
      $("draft-step-sub").textContent = appState.lang === "zh"
        ? "冠军赛实时观战中 · 双方 Bot 同步 BP 决策"
        : "Live Championship Spectate · Bots Drafting Simultaneously";
    } else if (mySubmitted) {
      $("draft-step-sub").textContent = appState.lang === "zh"
        ? "你已锁定本阶段选择，正在等待对手锁定后同时揭示..."
        : "Locked in! Waiting for opponent to lock in for simultaneous reveal...";
    } else {
      const need = draft.step_required_count || 1;
      $("draft-step-sub").textContent = draft.step === "B1"
        ? (appState.lang === "zh"
            ? "选择 1 名英雄禁用（对双方生效，不可禁用双方 P1 已选英雄）"
            : "Choose 1 hero to ban globally (cannot ban any P1 picked hero)")
        : (appState.lang === "zh"
            ? `请从英雄池中选择 ${need} 名英雄，然后点击「锁定选择」`
            : `Select ${need} hero(es) from the pool and click LOCK IN`);
    }

    // Global B1 Bans display in header
    const gbEl = $("draft-global-bans");
    gbEl.innerHTML = "";
    const effBans = draft.effective_bans || [];
    if (effBans.length) {
      const lbl = document.createElement("span");
      lbl.className = "gb-label";
      lbl.textContent = appState.lang === "zh" ? "本局全局禁用:" : "Global Bans:";
      gbEl.appendChild(lbl);
      for (const hid of effBans) {
        const chip = document.createElement("span");
        chip.className = "gb-chip";
        chip.innerHTML = `<img src="/api/portrait/${hid}/A" /><span>${heroName(hid)}</span>`;
        gbEl.appendChild(chip);
      }
    }

    // Side Pedestals
    renderSidePedestal(0, draft, seat);
    renderSidePedestal(1, draft, seat);

    // 18-Hero Draft Pool Grid
    renderDraftPool(draft, seat, canAct);

    // Staged preview & Lock button
    renderDraftCommandBar(draft, canAct);

    // Sync upper 50% Rim-Lit Spine Stage + Guild Header Posters
    draftStage?.updateDraftState(draft, seat, champState.stagedHeroes);
    updateDraftPosters(draft, seat);

    // BO3 History Ribbon
    renderDraftHistory(draft, room);
  }

  function formatSideDraftStatus(room, draft, side) {
    const submitted = side === 0 ? draft.p0_submitted : draft.p1_submitted;
    const conn = side === 0 ? room.p0_connected : room.p1_connected;
    if (!conn) return appState.lang === "zh" ? "○ 等待加入..." : "○ Waiting...";
    if (submitted) return appState.lang === "zh" ? "已锁定，等待揭示" : "Locked In";
    return appState.lang === "zh" ? "思考 BP 中..." : "Drafting...";
  }

  function renderBo3Pips(container, score, sideCls) {
    if (!container) return;
    container.innerHTML = "";
    for (let i = 0; i < 2; i++) {
      const pip = document.createElement("span");
      pip.className = `bo3-pip ${sideCls}` + (i < score ? " won" : "");
      pip.title = i < score ? "已胜 1 局" : "未胜";
      container.appendChild(pip);
    }
  }

  function renderSidePedestal(side, draft, viewerSeat) {
    const slotsEl = $(side === 0 ? "draft-p0-slots" : "draft-p1-slots");
    const banEl = $(side === 0 ? "draft-p0-ban" : "draft-p1-ban");
    const locksWrap = $(side === 0 ? "draft-p0-locks-wrap" : "draft-p1-locks-wrap");
    const locksEl = $(side === 0 ? "draft-p0-locks" : "draft-p1-locks");

    const picks = side === 0 ? (draft.p0_picks || []) : (draft.p1_picks || []);
    const ban = side === 0 ? draft.p0_ban : draft.p1_ban;
    const selfLocks = side === 0 ? (draft.p0_self_locks || []) : (draft.p1_self_locks || []);
    const submitted = side === 0 ? draft.p0_submitted : draft.p1_submitted;
    const isMe = viewerSeat === side;
    const myPending = isMe ? (draft.my_pending || []) : [];

    const slotDefs = [
      { tag: "P1", role: "核心", step: "P1" },
      { tag: "P2", role: "体系", step: "P2" },
      { tag: "P3", role: "补位", step: "P3" },
      { tag: "P3", role: "反制", step: "P3" },
    ];

    slotsEl.innerHTML = "";
    for (let i = 0; i < 4; i++) {
      const def = slotDefs[i];
      const hid = picks[i] || null;
      const isActiveSlot = draft.step === def.step && !hid;
      const pendingIndex = def.step === "P3" ? (i - 2) : 0;
      const myPendingHid = (isActiveSlot && isMe && submitted && myPending[pendingIndex]) ? myPending[pendingIndex] : null;
      const stagedHid = (isActiveSlot && isMe && !submitted && champState.stagedHeroes[pendingIndex]) ? champState.stagedHeroes[pendingIndex] : null;
      const oppHiddenLocked = isActiveSlot && !isMe && submitted;

      const card = document.createElement("div");
      card.className = "draft-slot"
        + (hid ? " filled" : "")
        + (isActiveSlot ? " active-slot" : "")
        + (stagedHid ? " staged-slot" : "")
        + (myPendingHid || oppHiddenLocked ? " locked-pending" : "");

      const displayHid = hid || myPendingHid || stagedHid;
      if (displayHid) {
        const variant = side === 0 ? "A" : "B";
        card.innerHTML = `
          <div class="ds-badge">${def.tag}</div>
          <img class="ds-portrait" src="/api/portrait/${displayHid}/${variant}" alt="" />
          <div class="ds-info">
            <div class="ds-name">${heroName(displayHid)}</div>
            <div class="ds-sub">${hid ? def.role : (myPendingHid ? "已锁定" : "待锁定")}</div>
          </div>
        `;
      } else {
        card.innerHTML = `
          <div class="ds-badge">${def.tag}</div>
          <div class="ds-empty-icon">${oppHiddenLocked ? "✓" : "?"}</div>
          <div class="ds-info">
            <div class="ds-name muted">${oppHiddenLocked ? "已锁定 · 等待揭示" : `${def.tag} ${def.role}`}</div>
            <div class="ds-sub">${isActiveSlot ? "当前阶段" : "等待选人"}</div>
          </div>
        `;
      }
      slotsEl.appendChild(card);
    }

    // B1 Ban box
    banEl.innerHTML = "";
    const banPending = draft.step === "B1" && submitted;
    const myPendingBan = (banPending && isMe && myPending[0]) ? myPending[0] : null;
    const stagedBan = (draft.step === "B1" && isMe && !submitted && champState.stagedHeroes[0]) ? champState.stagedHeroes[0] : null;
    const displayBan = ban || myPendingBan || stagedBan;
    if (displayBan) {
      banEl.className = "draft-ban-slot has-ban" + (ban ? " revealed" : " pending");
      banEl.innerHTML = `
        <div class="ban-port-wrap">
          <img src="/api/portrait/${displayBan}/A" alt="" />
          <img class="ban-skull-overlay" src="/api/game_asset/campaign/town/buildings/rankings/dead_hero.png" alt="" />
        </div>
        <div class="ban-meta">
          <div class="ban-name">${heroName(displayBan)}</div>
          <div class="ban-tag">${ban ? "B1 全局禁用" : (myPendingBan ? "已锁禁" : "待锁禁")}</div>
        </div>
      `;
    } else {
      banEl.className = "draft-ban-slot" + (draft.step === "B1" ? " active-ban" : "");
      banEl.innerHTML = `<span class="ban-empty">${banPending ? "已锁定禁用" : (draft.step === "B1" ? "选择禁用英雄" : "—")}</span>`;
    }

    // Game 2 / Game 3 independent self-locked P1/P2 heroes
    locksWrap.classList.toggle("hidden", selfLocks.length === 0);
    locksEl.innerHTML = "";
    for (const hid of selfLocks) {
      const chip = document.createElement("div");
      chip.className = "lock-hero-chip";
      chip.title = `${heroName(hid)} — 前局 P1/P2 已使用，本局己方不可再选`;
      chip.innerHTML = `<img src="/api/portrait/${hid}/A" /><span>${heroName(hid)}</span>`;
      locksEl.appendChild(chip);
    }
  }

  function renderDraftPool(draft, viewerSeat, canAct) {
    const grid = $("draft-pool-grid");
    grid.innerHTML = "";

    const legalSet = new Set(draft.legal_heroes || []);
    const effBans = new Set(draft.effective_bans || []);
    const b1Protected = new Set(draft.b1_protected || []);
    const myPicks = new Set(viewerSeat === 0 ? (draft.p0_picks || []) : viewerSeat === 1 ? (draft.p1_picks || []) : []);
    const myLocks = new Set(viewerSeat === 0 ? (draft.p0_self_locks || []) : viewerSeat === 1 ? (draft.p1_self_locks || []) : []);
    const need = draft.step_required_count || 1;
    const isBan = draft.step === "B1";

    for (const hid of appState.bootstrap.hero_order || []) {
      const hdef = appState.bootstrap.heroes?.[hid];
      const isLegal = canAct && legalSet.has(hid);
      const isStaged = champState.stagedHeroes.includes(hid);
      const isBanned = effBans.has(hid);
      const isMyPick = myPicks.has(hid);
      const isSelfLocked = !isBan && myLocks.has(hid);
      const isProtectedB1 = isBan && b1Protected.has(hid);

      const card = document.createElement("div");
      card.className = "draft-hero-card"
        + (isStaged ? (isBan ? " staged-ban" : " staged-pick") : "")
        + (isBanned ? " is-banned" : "")
        + (isMyPick && !isBan ? " is-picked" : "")
        + (isSelfLocked ? " is-self-locked" : "")
        + (isProtectedB1 ? " is-protected" : "")
        + (!isLegal && canAct ? " disabled" : "");

      let badgeHtml = "";
      if (isBanned) {
        badgeHtml = `<div class="dhc-stamp ban">B1 禁用</div>`;
      } else if (isProtectedB1) {
        badgeHtml = `<div class="dhc-stamp prot">已选不可禁</div>`;
      } else if (isMyPick) {
        badgeHtml = `<div class="dhc-stamp pick">己方已选</div>`;
      } else if (isSelfLocked) {
        badgeHtml = `<div class="dhc-stamp lock">前局禁用</div>`;
      } else if (isStaged) {
        badgeHtml = `<div class="dhc-stamp ${isBan ? "ban" : "staged"}">${isBan ? "拟禁用" : "已勾选"}</div>`;
      }

      card.innerHTML = `
        <img class="dhc-img" src="/api/portrait/${hid}/A" alt="${hid}" />
        ${isBanned ? `<img class="dhc-skull" src="/api/game_asset/campaign/town/buildings/rankings/dead_hero.png" alt="" />` : ""}
        ${badgeHtml}
        <div class="dhc-name">${heroName(hid)}</div>
      `;

      card.addEventListener("mouseenter", () => {
        champState.hoveredHero = hid;
        updateDraftPosters(draft, viewerSeat);
        if (!hdef) return;
        $("draft-hover-info").innerHTML = `
          <b>${heroName(hid)}</b> · HP <span>${hdef.max_hp}</span> · DMG <span>${hdef.dmg_min}-${hdef.dmg_max}</span>
          · DODGE <span>${hdef.dodge}</span> · PROT <span>${Math.round(hdef.prot * 100)}%</span>
          · CRIT <span>${hdef.crit}%</span> · DBR <span>${hdef.deathblow_res}%</span>
        `;
      });
      card.addEventListener("mouseleave", () => {
        if (champState.hoveredHero === hid) {
          champState.hoveredHero = null;
          updateDraftPosters(draft, viewerSeat);
        }
      });

      card.addEventListener("click", () => {
        if (!isLegal) return;
        const idx = champState.stagedHeroes.indexOf(hid);
        if (idx >= 0) {
          champState.stagedHeroes.splice(idx, 1);
        } else {
          if (champState.stagedHeroes.length >= need) {
            champState.stagedHeroes.shift();
          }
          champState.stagedHeroes.push(hid);
        }
        appState.audio.playUiClick();
        renderDraftView();
      });

      grid.appendChild(card);
    }
  }

  function renderDraftCommandBar(draft, canAct) {
    const need = draft.step_required_count || 1;
    const isBan = draft.step === "B1";
    const preview = $("draft-staged-preview");
    preview.innerHTML = "";
    for (const hid of champState.stagedHeroes) {
      const chip = document.createElement("span");
      chip.className = "staged-chip" + (isBan ? " ban" : "");
      chip.innerHTML = `<img src="/api/portrait/${hid}/A" />${heroName(hid)}`;
      preview.appendChild(chip);
    }

    const lockBtn = $("btn-draft-lock");
    const readyToSubmit = canAct && champState.stagedHeroes.length === need;
    lockBtn.disabled = !readyToSubmit;
    lockBtn.className = (isBan ? "btn-gold" : "btn-crimson") + " large";
    if (!canAct) {
      lockBtn.textContent = appState.seat < 0 ? "观战中..." : "等待揭示...";
    } else if (isBan) {
      lockBtn.textContent = `锁定禁用 (${champState.stagedHeroes.length}/${need})`;
    } else {
      lockBtn.textContent = `锁定选择 (${champState.stagedHeroes.length}/${need})`;
    }
  }

  function renderDraftHistory(draft, room) {
    const bar = $("draft-history-bar");
    const hist = draft.history || [];
    bar.classList.toggle("hidden", hist.length === 0);
    bar.innerHTML = "";
    for (const g of hist) {
      const item = document.createElement("div");
      item.className = "dh-item";
      const winnerName = g.winner === 0 ? (room.p0_name || "P1") : (room.p1_name || "P2");
      item.innerHTML = `
        <span class="dh-game">GAME ${g.game_num}</span>
        <span class="dh-win">${winnerName} 胜 (${g.rounds}回合)</span>
        <span class="dh-bans">B1禁: ${heroName(g.team0_ban)} / ${heroName(g.team1_ban)}</span>
      `;
      bar.appendChild(item);
    }
  }

  // ------------------------------------------------------------------ Series Bar & Results Modal

  function updateSeriesBar() {
    const bar = $("champ-series-bar");
    const room = appState.roomInfo;
    if (!bar) return;
    if (!room || !room.championship || !room.draft || room.phase === "DRAFT") {
      bar.classList.add("hidden");
      return;
    }
    const d = room.draft;
    const s0 = d.series_score?.[0] || 0;
    const s1 = d.series_score?.[1] || 0;
    const bansHtml = (d.effective_bans || []).map((h) => heroName(h)).join(" / ");
    bar.innerHTML = `
      <span class="csb-crest"><img src="/api/game_asset/leagues/darkest_2.png" alt="" /> 冠军赛 BO3</span>
      <span class="csb-team p0">${room.p0_name || "P1"}</span>
      <span class="csb-score"><b>${s0}</b> : <b>${s1}</b></span>
      <span class="csb-team p1">${room.p1_name || "P2"}</span>
      <span class="csb-game">第 ${d.series_game} 局</span>
      ${bansHtml ? `<span class="csb-bans">${bansHtml}</span>` : ""}
      <span class="csb-budget">Bot 0.25s</span>
    `;
    bar.classList.remove("hidden");
  }

  function enhanceResultsModal(obs) {
    const room = appState.roomInfo;
    const nextBtn = $("btn-next-game");
    const rematchBtn = $("btn-rematch");
    if (!room || !room.championship || !room.draft) {
      nextBtn?.classList.add("hidden");
      if (rematchBtn) {
        rematchBtn.classList.remove("hidden");
        rematchBtn.textContent = "再来一局 / Rematch";
      }
      return;
    }

    const d = room.draft;
    const s0 = d.series_score?.[0] || 0;
    const s1 = d.series_score?.[1] || 0;
    const isSeriesOver = d.series_winner !== null && d.series_winner !== undefined;

    const titleEl = $("results-title");
    const statsEl = $("results-stats");

    if (isSeriesOver) {
      const winnerName = d.series_winner === 0 ? (room.p0_name || "P1") : (room.p1_name || "P2");
      titleEl.textContent = appState.lang === "zh"
        ? `冠军诞生：${winnerName} (${s0}:${s1})`
        : `CHAMPION: ${winnerName} (${s0}:${s1})`;
      nextBtn?.classList.add("hidden");
      if (rematchBtn) {
        rematchBtn.classList.remove("hidden");
        rematchBtn.textContent = "再来一场 BO3 冠军赛";
      }
    } else {
      const nextGameNum = (d.series_game || 1) + 1;
      titleEl.textContent = appState.lang === "zh"
        ? `第 ${d.series_game} 局结束 · 当前比分 ${s0} : ${s1}`
        : `GAME ${d.series_game} COMPLETE · SCORE ${s0} : ${s1}`;
      if (nextBtn) {
        nextBtn.classList.remove("hidden");
        nextBtn.textContent = appState.lang === "zh"
          ? `进入第 ${nextGameNum} 局 BP（独立禁用本局 P1/P2）`
          : `Start Game ${nextGameNum} Draft`;
      }
      rematchBtn?.classList.add("hidden");
    }

    // Append BO3 history recap
    const histHtml = (d.history || []).map((g) => {
      const wName = g.winner === 0 ? (room.p0_name || "P1") : (room.p1_name || "P2");
      return `<div class="champ-res-row">第 ${g.game_num} 局：<b>${wName}</b> 胜 (${g.rounds}回合) · B1禁: ${heroName(g.team0_ban)}/${heroName(g.team1_ban)}</div>`;
    }).join("");
    statsEl.innerHTML += `
      <div class="champ-res-box">
        <div class="champ-res-score">BO3 总比分：<b>${room.p0_name || "P1"} ${s0}</b> - <b>${s1} ${room.p1_name || "P2"}</b></div>
        ${histHtml}
      </div>
    `;
  }

  return {
    state: champState,
    populateChampionshipSelects,
    bindChampionshipEvents,
    renderDraftView,
    updateSeriesBar,
    enhanceResultsModal,
    setLabMode,
    getChampionshipBots,
  };
}
