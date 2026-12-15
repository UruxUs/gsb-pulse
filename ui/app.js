/* GSB Pulse — Reactive WebView2 Frontend Controller */
(() => {
  const RING_CIRCUMFERENCE = 2 * Math.PI * 56; // 351.858
  let currentState = null;
  let sessionTimerBase = 0;
  let sessionTimerSyncedAt = Date.now();
  let isAuthenticated = false;

  const $ = (sel) => document.querySelector(sel);
  const $$ = (sel) => Array.from(document.querySelectorAll(sel));

  function api() {
    return window.pywebview && window.pywebview.api ? window.pywebview.api : null;
  }

  // ── Formatting helpers ──────────────────────────────────────────────────
  function fmtGB(mb) {
    if (mb === null || mb === undefined || isNaN(mb)) return "—";
    if (mb >= 1024) return (mb / 1024).toFixed(2) + " GB";
    return mb.toFixed(0) + " MB";
  }

  function fmtRingGB(mb) {
    if (mb === null || mb === undefined || isNaN(mb)) return "—";
    return (mb / 1024).toFixed(mb >= 10240 ? 1 : 2);
  }

  function fmtSpeed(kbps) {
    if (!kbps || kbps < 0.1) return "0 KB/s";
    if (kbps >= 1024) return (kbps / 1024).toFixed(2) + " MB/s";
    return kbps.toFixed(0) + " KB/s";
  }

  function fmtDuration(sec) {
    sec = Math.max(0, Math.floor(sec || 0));
    const d = Math.floor(sec / 86400);
    const h = Math.floor((sec % 86400) / 3600);
    const m = Math.floor((sec % 3600) / 60);
    const s = sec % 60;
    const pad = (n) => String(n).padStart(2, "0");
    return d > 0 ? `${d}g ${pad(h)}:${pad(m)}:${pad(s)}` : `${pad(h)}:${pad(m)}:${pad(s)}`;
  }

  function fmtTimeAgo(ts) {
    if (!ts) return "—";
    const diff = Math.max(0, Math.floor(Date.now() / 1000 - ts));
    if (diff < 10) return "Az önce";
    if (diff < 60) return `${diff} sn önce`;
    const mins = Math.floor(diff / 60);
    if (mins < 60) return `${mins} dk önce`;
    return `${Math.floor(mins / 60)} sa önce`;
  }

  function escapeHtml(str) {
    return String(str ?? "")
      .replaceAll("&", "&amp;")
      .replaceAll("<", "&lt;")
      .replaceAll(">", "&gt;")
      .replaceAll('"', "&quot;");
  }

  // ── Toast notifications (native popover="manual") ───────────────────────
  function showToast(message, type = "info", durationMs = 4500) {
    // Suppress while modal dialog is open
    if (document.querySelector("dialog[open]")) return;

    const region = $("#toast-region");
    const toast = document.createElement("div");
    toast.className = `toast-item ${type}`;
    toast.setAttribute("popover", "manual");
    toast.id = `toast-${Date.now()}-${Math.random().toString(16).slice(2, 6)}`;
    toast.innerHTML = `
      <span>${escapeHtml(message)}</span>
      <button type="button" class="toast-close" popovertarget="${toast.id}" popovertargetaction="hide" aria-label="Kapat">×</button>
    `;
    region.appendChild(toast);
    try {
      toast.showPopover();
    } catch (_) {}

    if (typeof document.ariaNotify === "function") {
      try { document.ariaNotify(message); } catch (_) {}
    } else {
      $("#sr-announcer").textContent = message;
    }

    let timer = setTimeout(() => {
      if (!toast.contains(document.activeElement)) {
        try { toast.hidePopover(); } catch (_) {}
        toast.remove();
      }
    }, durationMs);

    toast.addEventListener("toggle", (e) => {
      if (e.newState === "closed") {
        clearTimeout(timer);
        toast.remove();
      }
    });
  }

  // ── Navigation ──────────────────────────────────────────────────────────
  const VIEW_TITLES = {
    dashboard: "Genel Bakış",
    accounts: "Hesaplar",
    settings: "Otomasyon & Ayarlar",
    logs: "Canlı Günlük",
  };

  function switchView(name) {
    $$(".nav-btn").forEach((b) => b.classList.toggle("active", b.dataset.view === name));
    $$(".view").forEach((v) => v.classList.toggle("active", v.id === `view-${name}`));
    $("#page-title").textContent = VIEW_TITLES[name] || "GSB Pulse";
    if (name === "logs") loadLogs();
  }

  $$(".nav-btn").forEach((btn) => {
    btn.addEventListener("click", () => switchView(btn.dataset.view));
  });
  $("#topbar-account-pill").addEventListener("click", () => switchView("accounts"));

  // ── Theme Handling ──────────────────────────────────────────────────────
  function applyTheme(theme) {
    const t = ["dark", "light", "system"].includes(theme) ? theme : "dark";
    document.documentElement.dataset.theme = t;
    const sel = $("#theme-select");
    if (sel && sel.value !== t) sel.value = t;
  }

  // ── Render Quota Ring ───────────────────────────────────────────────────
  function renderRing(prefix, pkg, defaultTitle) {
    const fg = $(`#${prefix}-ring-fg`);
    const pctBadge = $(`#${prefix}-pkg-pct`);
    if (!pkg) {
      $(`#${prefix}-pkg-title`).textContent = defaultTitle;
      $(`#${prefix}-pkg-dates`).textContent = "GSB oturumu aktif olduğunda görünür";
      pctBadge.textContent = "—%";
      $(`#${prefix}-rem-gb`).textContent = "—";
      $(`#${prefix}-total-gb`).textContent = "—";
      $(`#${prefix}-used-gb`).textContent = "—";
      $(`#${prefix}-daily-gb`).textContent = "—";
      if (prefix === "primary") $(`#${prefix}-rem-time`).textContent = "—";
      fg.style.strokeDashoffset = RING_CIRCUMFERENCE;
      return;
    }

    const pct = Math.max(0, Math.min(100, pkg.percent_remaining));
    const offset = RING_CIRCUMFERENCE * (1 - pct / 100);
    fg.style.strokeDashoffset = offset.toFixed(2);

    // Semantic threshold color
    fg.classList.remove("amber", "crimson");
    pctBadge.classList.remove("emerald", "cyan", "amber", "crimson");
    if (pct <= 15) {
      fg.classList.add("crimson");
      pctBadge.classList.add("crimson");
    } else if (pct <= 35) {
      fg.classList.add("amber");
      pctBadge.classList.add("amber");
    } else {
      pctBadge.classList.add(prefix === "social" ? "cyan" : "emerald");
    }

    const titleMap = { total: "Genel Kota", "social media": "Sosyal Medya Kotası" };
    const cleanTitle = titleMap[(pkg.package_type || "").toLowerCase()] || pkg.package_type || defaultTitle;
    $(`#${prefix}-pkg-title`).textContent = cleanTitle;
    $(`#${prefix}-pkg-dates`).textContent =
      pkg.start_date && pkg.end_date ? `${pkg.start_date} – ${pkg.end_date}` : "Aktif dönem";
    pctBadge.textContent = `${pct.toFixed(1)}%`;
    $(`#${prefix}-rem-gb`).textContent = fmtRingGB(pkg.remaining_mb);
    $(`#${prefix}-total-gb`).textContent = fmtGB(pkg.total_mb);
    $(`#${prefix}-used-gb`).textContent = fmtGB(pkg.used_mb);
    $(`#${prefix}-daily-gb`).textContent = pkg.daily_budget_mb ? `${fmtGB(pkg.daily_budget_mb)}/gün` : "—";
    if (prefix === "primary") {
      $(`#${prefix}-rem-time`).textContent = pkg.remaining_time || "—";
    }
  }

  // ── Render Sparkline ────────────────────────────────────────────────────
  function renderBandwidth(bw) {
    if (!bw) return;
    $("#bw-rx").textContent = fmtSpeed(bw.rx_kbps);
    $("#bw-tx").textContent = fmtSpeed(bw.tx_kbps);
    $("#bw-session-total").textContent = `Oturum: ${(bw.session_total_mb || 0).toFixed(1)} MB`;

    const pts = bw.spark_rx || [];
    if (pts.length < 2) return;
    const W = 320, H = 68, padTop = 8, padBot = 4;
    const maxVal = Math.max(50, ...pts);
    const step = W / (pts.length - 1);

    const coords = pts.map((v, i) => {
      const x = (i * step).toFixed(1);
      const y = (H - padBot - (v / maxVal) * (H - padTop - padBot)).toFixed(1);
      return [x, y];
    });
    const lineD = "M " + coords.map(([x, y]) => `${x},${y}`).join(" L ");
    const areaD = `${lineD} L ${W},${H} L 0,${H} Z`;
    $("#spark-line").setAttribute("d", lineD);
    $("#spark-area").setAttribute("d", areaD);
  }

  // ── Render Accounts ─────────────────────────────────────────────────────
  function renderAccounts(accounts) {
    $("#nav-account-count").textContent = String(accounts.length);
    const active = accounts.find((a) => a.is_active);
    $("#topbar-account-name").textContent = active ? `${active.label} (${active.tc_masked})` : "Hesap eklenmedi";

    const grid = $("#accounts-grid");
    if (!accounts.length) {
      grid.innerHTML = `
        <div class="card" style="grid-column:1/-1; text-align:center; padding:34px;">
          <h3>Henüz GSB Hesabı Eklenmedi</h3>
          <p class="card-sub">Tek tıkla bağlanmak ve Auto-Pilot'u kullanmak için bir hesap ekleyin veya eski config.ini dosyalarınızı içe aktarın.</p>
        </div>`;
      return;
    }

    grid.innerHTML = accounts
      .map((acc) => {
        const hasQuota = acc.last_remaining_mb !== null && acc.last_total_mb;
        const pct = hasQuota ? Math.max(0, Math.min(100, (acc.last_remaining_mb / acc.last_total_mb) * 100)) : 0;
        const quotaLine = hasQuota
          ? `${fmtGB(acc.last_remaining_mb)} / ${fmtGB(acc.last_total_mb)} (${pct.toFixed(0)}%)`
          : "Kota henüz senkronize edilmedi";
        return `
          <article class="account-card ${acc.is_active ? "active" : ""}">
            <div class="acc-head">
              <div>
                <div class="acc-name">${escapeHtml(acc.label)}</div>
                <div class="acc-tc">${escapeHtml(acc.tc_masked)}</div>
              </div>
              ${acc.is_active ? '<span class="badge emerald">Aktif</span>' : ""}
            </div>
            ${acc.last_owner_name ? `<div class="acc-owner">👤 ${escapeHtml(acc.last_owner_name)}</div>` : ""}
            <div>
              <div class="card-sub mono" style="margin-bottom:6px">${quotaLine}</div>
              <div class="acc-quota-bar"><div class="acc-quota-fill" style="width:${pct.toFixed(1)}%"></div></div>
            </div>
            <div class="acc-actions">
              <button type="button" class="primary-btn sm" data-switch-acc="${acc.id}" style="flex:1">
                ${acc.is_active ? "Bu Hesapla Bağlan" : "Geçiş Yap & Bağlan"}
              </button>
              <button type="button" class="secondary-btn sm" data-edit-acc="${acc.id}" data-label="${escapeHtml(acc.label)}">Düzenle</button>
              <button type="button" class="danger-ghost-btn sm" data-del-acc="${acc.id}" title="Hesabı sil">Sil</button>
            </div>
          </article>
        `;
      })
      .join("");

    grid.querySelectorAll("[data-switch-acc]").forEach((btn) => {
      btn.addEventListener("click", async () => {
        const id = btn.dataset.switchAcc;
        showToast("Hesap geçişi ve bağlantı başlatılıyor…", "info");
        const res = await api().switch_account(id, true);
        if (res && res.message) showToast(res.message, res.ok ? "success" : "warn");
      });
    });

    grid.querySelectorAll("[data-edit-acc]").forEach((btn) => {
      btn.addEventListener("click", () => {
        openAccountModal({ id: btn.dataset.editAcc, label: btn.dataset.label });
      });
    });

    grid.querySelectorAll("[data-del-acc]").forEach((btn) => {
      btn.addEventListener("click", async () => {
        const res = await api().delete_account(btn.dataset.delAcc);
        if (res && res.ok) showToast("Hesap şifreli kasadan silindi.", "info");
      });
    });
  }

  // ── Main State Renderer ─────────────────────────────────────────────────
  function renderState(st) {
    if (!st) return;
    currentState = st;

    const settings = st.settings || {};
    applyTheme(settings.theme || "dark");

    // Legacy import banner
    const legacy = st.legacy_configs || [];
    const banner = $("#legacy-import-banner");
    if (legacy.length > 0 && (!st.accounts || st.accounts.length === 0)) {
      banner.classList.remove("hidden");
      $("#legacy-import-desc").textContent = `${legacy.length} adet eski config.ini (${legacy.map((x) => x.tc_masked).join(", ")}) bulundu. Tek tıkla şifreli kasaya aktarabilirsiniz.`;
    } else {
      banner.classList.add("hidden");
    }

    // Sidebar Auto-Pilot
    const apOn = Boolean(settings.auto_pilot);
    $("#quick-autopilot-toggle").checked = apOn;
    $("#sidebar-autopilot").classList.toggle("off", !apOn);
    $("#sidebar-autopilot-text").textContent = apOn ? "7/24 İzliyor" : "Duraklatıldı";

    // Policy quick bar + settings radio sync
    const pol = settings.other_device_policy || "ask";
    $$(".seg-btn").forEach((b) => b.classList.toggle("active", b.dataset.policy === pol));
    const radio = document.querySelector(`input[name="policy"][value="${pol}"]`);
    if (radio) radio.checked = true;

    // Settings switches & fields
    $$("[data-setting]").forEach((el) => {
      el.checked = Boolean(settings[el.dataset.setting]);
    });
    $$("[data-setting-num]").forEach((el) => {
      if (document.activeElement !== el) el.value = settings[el.dataset.settingNum] ?? "";
    });
    $$("[data-setting-text]").forEach((el) => {
      if (document.activeElement !== el) el.value = settings[el.dataset.settingText] ?? "";
    });

    // Hero status card
    const hero = $("#hero-card");
    const pill = $("#global-status-pill");
    const btnConn = $("#btn-hero-connect");
    const btnDisc = $("#btn-hero-disconnect");
    const spinner = $("#hero-spinner");
    const icon = $("#hero-btn-icon");
    const label = $("#hero-btn-label");

    hero.classList.remove("state-warn", "state-offline", "state-connecting");
    pill.classList.remove("connected", "warn", "offline");

    const overall = st.overall_status;
    const portal = st.portal || {};
    const inet = st.internet || {};

    isAuthenticated = Boolean(portal.authenticated);
    sessionTimerBase = portal.live_session_seconds || 0;
    sessionTimerSyncedAt = Date.now();

    if (st.busy) {
      hero.classList.add("state-connecting");
      pill.textContent = "İşlem sürüyor…";
      pill.classList.add("warn");
      $("#hero-title").textContent = st.busy_message || "Bağlanılıyor…";
      $("#hero-sub").textContent = "GSB Wi-Fi portalı ile haberleşiliyor";
      btnConn.disabled = true;
      spinner.classList.remove("hidden");
      icon.classList.add("hidden");
      label.textContent = "Bağlanılıyor…";
    } else {
      btnConn.disabled = false;
      spinner.classList.add("hidden");
      icon.classList.remove("hidden");

      if (overall === "connected") {
        pill.textContent = "GSB Wi-Fi Bağlı";
        pill.classList.add("connected");
        $("#hero-title").textContent = "GSB Wi-Fi Oturumu Aktif";
        $("#hero-sub").textContent = "İnternet erişimi doğrulandı • Canlı kota izleniyor";
        label.textContent = "Yeniden Doğrula";
        btnDisc.classList.remove("hidden");
      } else if (overall === "authenticated_limited") {
        hero.classList.add("state-warn");
        pill.textContent = "Portal Aktif / Ağ Kısıtlı";
        pill.classList.add("warn");
        $("#hero-title").textContent = "Oturum Açık, İnternet Testi Yanıt Vermedi";
        $("#hero-sub").textContent = "DNS veya geçici ağ yoğunluğu olabilir";
        label.textContent = "Yeniden Bağlan";
        btnDisc.classList.remove("hidden");
      } else if (overall === "portal_login_needed") {
        hero.classList.add("state-warn");
        pill.textContent = "Giriş Gerekli";
        pill.classList.add("warn");
        $("#hero-title").textContent = "GSB Portalı Giriş Bekliyor";
        $("#hero-sub").textContent = "Tek tıkla oturum açarak internete bağlanabilirsiniz";
        label.textContent = "Tek Tıkla Bağlan";
        btnDisc.classList.add("hidden");
      } else if (overall === "online_non_gsb") {
        pill.textContent = "İnternet Aktif";
        pill.classList.add("connected");
        $("#hero-title").textContent = "İnternet Bağlantısı Aktif";
        $("#hero-sub").textContent = portal.error || "GSB portalı şu an farklı ağ üzerinden erişilmiyor";
        label.textContent = "GSB Girişi Dene";
        btnDisc.classList.add("hidden");
      } else {
        hero.classList.add("state-offline");
        pill.textContent = "Çevrimdışı";
        pill.classList.add("offline");
        $("#hero-title").textContent = "İnternet Bağlantısı Yok";
        $("#hero-sub").textContent = portal.error || "GSBWIFI ağına bağlanıp giriş yapabilirsiniz";
        label.textContent = "Tek Tıkla Bağlan";
        btnDisc.classList.add("hidden");
      }
    }

    $("#meta-owner").textContent = portal.owner_name || "—";
    $("#meta-session-time").textContent = isAuthenticated ? fmtDuration(sessionTimerBase) : "—";
    $("#meta-login-time").textContent = portal.login_time || "—";
    $("#meta-latency").textContent = inet.latency_ms != null ? `${inet.latency_ms} ms` : "—";

    // Quotas
    renderRing("primary", portal.primary, "Genel Kota");
    renderRing("social", portal.social, "Sosyal Medya Kotası");
    $("#quota-last-sync").textContent = portal.authenticated ? fmtTimeAgo(portal.fetched_at) : "—";

    // Wi-Fi card
    const wifi = st.wifi || {};
    if (wifi.connected && wifi.ssid) {
      $("#wifi-ssid").textContent = wifi.ssid;
      $("#wifi-details").textContent = `Sinyal %${wifi.signal || 0} • ${wifi.band || "Wi-Fi"} • ${Math.round(wifi.rx_mbps || 0)} Mbps`;
    } else {
      $("#wifi-ssid").textContent = "Wi-Fi Bağlı Değil";
      $("#wifi-details").textContent = "Bağlanmak için GSBWIFI'a Geç butonunu kullanın";
    }

    // WARP card
    const warp = st.warp || {};
    const warpBadge = $("#warp-badge");
    const warpBtn = $("#btn-toggle-warp");
    const warpIcon = $("#warp-icon-box");
    warpBadge.textContent = warp.label || "Kapalı";
    warpBadge.classList.toggle("on", Boolean(warp.connected));
    warpIcon.classList.toggle("active", Boolean(warp.connected));
    if (!warp.installed) {
      warpBtn.textContent = "Kurulu Değil";
      warpBtn.disabled = true;
    } else {
      warpBtn.disabled = false;
      warpBtn.textContent = warp.connected ? "Kapat" : "Aç";
    }

    // Bandwidth & Accounts
    renderBandwidth(st.bandwidth);
    renderAccounts(st.accounts || []);

    // Pending kick modal
    if (st.pending_kick) {
      openKickModal(st.pending_kick);
    }
  }

  // Live 1-second session uptime ticker
  setInterval(() => {
    if (isAuthenticated && currentState && !currentState.busy) {
      const elapsed = Math.floor((Date.now() - sessionTimerSyncedAt) / 1000);
      $("#meta-session-time").textContent = fmtDuration(sessionTimerBase + elapsed);
      if (currentState.portal && currentState.portal.fetched_at) {
        $("#quota-last-sync").textContent = fmtTimeAgo(currentState.portal.fetched_at);
      }
    }
  }, 1000);

  // ── Logs ────────────────────────────────────────────────────────────────
  function appendLogRow(entry) {
    const box = $("#log-console");
    if (!box) return;
    const row = document.createElement("div");
    row.className = "log-row";
    row.innerHTML = `
      <span class="log-ts">${escapeHtml(entry.ts)}</span>
      <span class="log-lvl ${escapeHtml(entry.level)}">${escapeHtml(entry.level)}</span>
      <span class="log-msg">${escapeHtml(entry.message)}</span>
    `;
    box.appendChild(row);
    box.scrollTop = box.scrollHeight;
  }

  async function loadLogs() {
    if (!api()) return;
    const logs = await api().get_logs();
    const box = $("#log-console");
    box.innerHTML = "";
    (logs || []).forEach(appendLogRow);
  }

  // ── Kick Modal ──────────────────────────────────────────────────────────
  const kickDialog = $("#kick-dialog");
  function openKickModal(info) {
    $("#kick-device-summary").textContent =
      (info && info.device_summary) || "Hesabınızda başka bir cihazda aktif oturum bulunuyor.";
    $("#kick-remember-auto").checked = false;
    if (!kickDialog.open) kickDialog.showModal();
  }

  $("#btn-kick-cancel").addEventListener("click", async () => {
    kickDialog.close("cancel");
    if (api()) {
      const res = await api().resolve_kick(false, false);
      if (res && res.message) showToast(res.message, "info");
    }
  });

  $("#btn-kick-confirm").addEventListener("click", async () => {
    const remember = $("#kick-remember-auto").checked;
    kickDialog.close("confirm");
    if (api()) {
      showToast("Diğer cihaz çıkarılıyor ve giriş yapılıyor…", "info");
      const res = await api().resolve_kick(true, remember);
      if (res && res.message) showToast(res.message, res.ok ? "success" : "error");
    }
  });

  kickDialog.addEventListener("cancel", async () => {
    if (api()) await api().resolve_kick(false, false);
  });

  // ── Account Modal ───────────────────────────────────────────────────────
  const accDialog = $("#account-dialog");
  const accForm = $("#account-form");

  function openAccountModal(editData = null) {
    accForm.reset();
    $("#acc-pw").type = "password";
    if (editData) {
      $("#acc-dialog-title").textContent = "Hesabı Düzenle";
      $("#acc-edit-id").value = editData.id;
      $("#acc-label").value = editData.label || "";
      $("#acc-tc").required = false;
      $("#acc-pw").required = false;
      $("#acc-tc").placeholder = "Değiştirmek istemiyorsanız boş bırakın";
      $("#acc-pw").placeholder = "Değiştirmek istemiyorsanız boş bırakın";
    } else {
      $("#acc-dialog-title").textContent = "Yeni GSB Hesabı Ekle";
      $("#acc-edit-id").value = "";
      $("#acc-tc").required = true;
      $("#acc-pw").required = true;
      $("#acc-tc").placeholder = "11 haneli TC Kimlik No";
      $("#acc-pw").placeholder = "e-Devlet / GSB Wi-Fi şifreniz";
    }
    accDialog.showModal();
  }

  $("#btn-add-account").addEventListener("click", () => openAccountModal(null));
  $("#btn-acc-cancel").addEventListener("click", () => accDialog.close());
  $("#btn-pw-toggle").addEventListener("click", () => {
    const inp = $("#acc-pw");
    inp.type = inp.type === "password" ? "text" : "password";
  });

  accForm.addEventListener("submit", async (e) => {
    e.preventDefault();
    if (!accForm.reportValidity()) return;
    const editId = $("#acc-edit-id").value;
    const label = $("#acc-label").value.trim();
    const tc = $("#acc-tc").value.trim();
    const pw = $("#acc-pw").value.trim();

    let res;
    if (editId) {
      res = await api().update_account(editId, label, tc, pw);
    } else {
      res = await api().add_account(label, tc, pw, true);
    }
    if (res && res.ok) {
      accDialog.close();
      showToast(editId ? "Hesap güncellendi." : "Hesap Windows DPAPI kasasına kaydedildi.", "success");
    } else {
      showToast((res && res.message) || "Hesap kaydedilemedi.", "error");
    }
  });

  // ── Action Wiring ───────────────────────────────────────────────────────
  $("#btn-hero-connect").addEventListener("click", async () => {
    if (!api()) return;
    if (!currentState?.accounts?.length) {
      switchView("accounts");
      openAccountModal(null);
      showToast("Önce bir GSB hesabı ekleyin.", "warn");
      return;
    }
    const res = await api().connect(null);
    if (res && res.status !== "needs_kick_confirmation" && res.message) {
      showToast(res.message, res.ok ? "success" : res.status === "other_device_connected" ? "warn" : "error");
    }
  });

  $("#btn-hero-disconnect").addEventListener("click", async () => {
    if (!api()) return;
    const res = await api().disconnect();
    if (res && res.message) showToast(res.message, res.ok ? "info" : "error");
  });

  $("#btn-refresh").addEventListener("click", async () => {
    if (!api()) return;
    const btn = $("#btn-refresh");
    btn.classList.add("spinning");
    try {
      const snap = await api().refresh_now();
      renderState(snap);
      showToast("Kota ve bağlantı durumu güncellendi.", "info", 2400);
    } finally {
      btn.classList.remove("spinning");
    }
  });

  $("#btn-toggle-warp").addEventListener("click", async () => {
    if (!api()) return;
    const res = await api().toggle_warp();
    if (res && res.message) showToast(res.message, res.ok ? "success" : "error");
  });

  $("#btn-connect-gsbwifi").addEventListener("click", async () => {
    if (!api()) return;
    const res = await api().connect_wifi(null);
    if (res && res.message) showToast(res.message, res.ok ? "success" : "warn");
  });

  $("#btn-open-portal").addEventListener("click", () => api() && api().open_portal_browser());
  $("#btn-clear-logs").addEventListener("click", async () => {
    if (api()) {
      await api().clear_logs();
      $("#log-console").innerHTML = "";
    }
  });

  async function doImportLegacy() {
    if (!api()) return;
    const res = await api().import_legacy();
    if (res && res.ok) {
      showToast(`${res.count} hesap şifreli kasaya aktarıldı!`, "success");
    } else {
      showToast((res && res.message) || "Eski yapılandırma bulunamadı.", "warn");
    }
  }
  $("#btn-import-legacy").addEventListener("click", doImportLegacy);
  $("#btn-import-legacy-banner").addEventListener("click", doImportLegacy);

  // Quick policy buttons + settings radio
  async function setPolicy(policy) {
    if (!api()) return;
    await api().update_settings({ other_device_policy: policy });
    const names = { ask: "Bana Sor", auto: "Otomatik At", never: "Sadece Bildir" };
    showToast(`Başka cihaz politikası: ${names[policy] || policy}`, "info", 2400);
  }
  $$(".seg-btn").forEach((b) => b.addEventListener("click", () => setPolicy(b.dataset.policy)));
  $$('input[name="policy"]').forEach((r) => r.addEventListener("change", () => setPolicy(r.value)));

  // Quick Auto-Pilot toggle
  $("#quick-autopilot-toggle").addEventListener("change", async (e) => {
    if (api()) await api().update_settings({ auto_pilot: e.target.checked });
  });

  // Settings switches & inputs
  $$("[data-setting]").forEach((el) => {
    el.addEventListener("change", async () => {
      if (api()) await api().update_settings({ [el.dataset.setting]: el.checked });
    });
  });
  $$("[data-setting-num]").forEach((el) => {
    el.addEventListener("change", async () => {
      const val = parseInt(el.value, 10);
      if (api() && !isNaN(val)) await api().update_settings({ [el.dataset.settingNum]: val });
    });
  });
  $$("[data-setting-text]").forEach((el) => {
    el.addEventListener("change", async () => {
      if (api() && el.value.trim()) await api().update_settings({ [el.dataset.settingText]: el.value.trim() });
    });
  });
  $("#theme-select").addEventListener("change", async (e) => {
    applyTheme(e.target.value);
    if (api()) await api().update_settings({ theme: e.target.value });
  });

  // ── Event Receiver from Python Backend ──────────────────────────────────
  window.__pulseEvent = (type, payload) => {
    if (type === "state") renderState(payload);
    else if (type === "bandwidth") renderBandwidth(payload);
    else if (type === "log") appendLogRow(payload);
    else if (type === "kick_prompt") openKickModal(payload);
  };

  async function bootstrap() {
    if (!api()) return;
    const snap = await api().get_state();
    renderState(snap);
    await loadLogs();
  }

  window.addEventListener("pywebviewready", bootstrap);
  if (api()) bootstrap();
})();
