/* GSB Pulse v2 — Reactive Controller (Simple & Advanced Modes, BSSID Radar, DNS Manager, 4 Themes) */
(() => {
  const RING_CIRCUMFERENCE = 2 * Math.PI * 56;
  let currentState = null;
  let sessionTimerBase = 0;
  let sessionTimerSyncedAt = Date.now();
  let isAuthenticated = false;
  let autoLogoutAt = null;

  let cachedModems = [];
  let modemFilter = "gsb";
  let selectedBssid = "";
  let dnsBenchmarkMap = {};

  const $ = (sel) => document.querySelector(sel);
  const $$ = (sel) => Array.from(document.querySelectorAll(sel));
  const api = () => (window.pywebview && window.pywebview.api ? window.pywebview.api : null);

  // ── Formatting helpers ──────────────────────────────────────────────────
  function fmtGB(mb) {
    if (mb === null || mb === undefined || isNaN(mb)) return "—";
    return mb >= 1024 ? (mb / 1024).toFixed(2) + " GB" : mb.toFixed(0) + " MB";
  }
  function fmtRingGB(mb) {
    if (mb === null || mb === undefined || isNaN(mb)) return "—";
    return (mb / 1024).toFixed(mb >= 10240 ? 1 : 2);
  }
  function fmtSpeed(kbps) {
    if (!kbps || kbps < 0.1) return "0 KB/s";
    return kbps >= 1024 ? (kbps / 1024).toFixed(2) + " MB/s" : kbps.toFixed(0) + " KB/s";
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
    return mins < 60 ? `${mins} dk önce` : `${Math.floor(mins / 60)} sa önce`;
  }
  function escapeHtml(str) {
    return String(str ?? "")
      .replaceAll("&", "&amp;")
      .replaceAll("<", "&lt;")
      .replaceAll(">", "&gt;")
      .replaceAll('"', "&quot;");
  }

  // ── Toast notifications (non-focus-stealing, deduped, capped at 3) ──────
  function showToast(message, type = "info", durationMs = 4200) {
    if (document.querySelector("dialog[open]")) return;
    const region = $("#toast-region");
    const existing = Array.from(region.querySelectorAll(".toast-item span"));
    if (existing.some((el) => el.textContent === message)) return;
    while (region.children.length >= 3) {
      region.firstElementChild.remove();
    }
    const toast = document.createElement("div");
    toast.className = `toast-item ${type}`;
    toast.setAttribute("role", "status");
    toast.innerHTML = `
      <span>${escapeHtml(message)}</span>
      <button type="button" class="toast-close" aria-label="Kapat">×</button>
    `;
    const removeToast = () => {
      clearTimeout(timer);
      toast.remove();
    };
    toast.querySelector(".toast-close").addEventListener("click", removeToast);
    region.appendChild(toast);

    if (typeof document.ariaNotify === "function") {
      try { document.ariaNotify(message); } catch (_) {}
    } else {
      $("#sr-announcer").textContent = message;
    }

    const timer = setTimeout(() => {
      if (!toast.contains(document.activeElement)) {
        toast.remove();
      }
    }, durationMs);
  }

  // ── Navigation & Simple/Advanced Mode ───────────────────────────────────
  const VIEW_TITLES = {
    dashboard: "Genel Bakış",
    modems: "Modem & Radar",
    dns: "DNS & Ağ Araçları",
    accounts: "Hesaplar",
    settings: "Ayarlar & Stil",
    logs: "Canlı Günlük",
  };

  function switchView(name) {
    $$(".nav-btn").forEach((b) => b.classList.toggle("active", b.dataset.view === name));
    $$(".view").forEach((v) => v.classList.toggle("active", v.id === `view-${name}`));
    $("#page-title").textContent = VIEW_TITLES[name] || "GSB Pulse";
    if (name === "logs") loadLogs();
    if (name === "modems" && cachedModems.length === 0) triggerModemScan(false);
    if (name === "dns" && currentState?.dns) renderDnsView(currentState.dns);
  }

  $$(".nav-btn").forEach((btn) => btn.addEventListener("click", () => switchView(btn.dataset.view)));
  $("#topbar-account-pill").addEventListener("click", () => switchView("accounts"));
  $("#btn-goto-modems").addEventListener("click", () => switchView("modems"));

  function applyUiMode(mode) {
    const m = mode === "simple" ? "simple" : "advanced";
    document.documentElement.dataset.mode = m;
    $$(".mode-btn").forEach((b) => b.classList.toggle("active", b.dataset.uiMode === m));
  }

  $$(".mode-btn").forEach((btn) => {
    btn.addEventListener("click", async () => {
      const m = btn.dataset.uiMode;
      applyUiMode(m);
      if (api()) await api().update_settings({ ui_mode: m });
    });
  });

  function applyTheme(theme) {
    const valid = ["komuta", "kagit", "terminal", "gece"];
    const t = valid.includes(theme) ? theme : "komuta";
    document.documentElement.dataset.theme = t;
    $$(".theme-card").forEach((c) => c.classList.toggle("active", c.dataset.themePick === t));
  }

  $$(".theme-card").forEach((card) => {
    card.addEventListener("click", async () => {
      const t = card.dataset.themePick;
      applyTheme(t);
      if (api()) await api().update_settings({ theme: t });
    });
  });

  // ── Keyboard Shortcuts ──────────────────────────────────────────────────
  document.addEventListener("keydown", (e) => {
    if (!e.ctrlKey || document.querySelector("dialog[open]")) return;
    if (e.key.toLowerCase() === "r") {
      e.preventDefault();
      $("#btn-refresh").click();
    } else if (e.key === "Enter") {
      e.preventDefault();
      $("#btn-hero-connect").click();
    } else if (e.key.toLowerCase() === "m") {
      e.preventDefault();
      const next = document.documentElement.dataset.mode === "simple" ? "advanced" : "simple";
      applyUiMode(next);
      if (api()) api().update_settings({ ui_mode: next });
    } else if (["1", "2", "3", "4", "5", "6"].includes(e.key)) {
      const order = ["dashboard", "modems", "dns", "accounts", "settings", "logs"];
      switchView(order[parseInt(e.key, 10) - 1]);
    }
  });

  // ── Quota Rings & Bandwidth ─────────────────────────────────────────────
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
      if (prefix === "primary") {
        $(`#${prefix}-daily-gb`).textContent = "—";
        $(`#${prefix}-rem-time`).textContent = "—";
      }
      fg.style.strokeDashoffset = RING_CIRCUMFERENCE;
      return;
    }

    const pct = Math.max(0, Math.min(100, pkg.percent_remaining));
    fg.style.strokeDashoffset = (RING_CIRCUMFERENCE * (1 - pct / 100)).toFixed(2);
    fg.classList.remove("brass", "crimson");
    pctBadge.classList.remove("olive", "steel", "brass", "crimson");
    if (pct <= 15) {
      fg.classList.add("crimson");
      pctBadge.classList.add("crimson");
    } else if (pct <= 35) {
      fg.classList.add("brass");
      pctBadge.classList.add("brass");
    } else {
      pctBadge.classList.add(prefix === "social" ? "steel" : "olive");
    }

    const titleMap = { total: "GENEL KOTA", toplam: "GENEL KOTA", "social media": "SOSYAL MEDYA KOTASI", "sosyal medya": "SOSYAL MEDYA KOTASI" };
    $(`#${prefix}-pkg-title`).textContent = titleMap[(pkg.package_type || "").toLowerCase()] || pkg.package_type || defaultTitle;
    $(`#${prefix}-pkg-dates`).textContent = pkg.cached_note
      ? pkg.cached_note
      : (pkg.start_date && pkg.end_date ? `${pkg.start_date} – ${pkg.end_date}` : "Aktif dönem");
    pctBadge.textContent = `${pct.toFixed(1)}%`;
    $(`#${prefix}-rem-gb`).textContent = fmtRingGB(pkg.remaining_mb);
    $(`#${prefix}-total-gb`).textContent = fmtGB(pkg.total_mb);
    $(`#${prefix}-used-gb`).textContent = fmtGB(pkg.used_mb);
    if (prefix === "primary") {
      $(`#${prefix}-daily-gb`).textContent = pkg.daily_budget_mb ? `${fmtGB(pkg.daily_budget_mb)}/gün` : "—";
      $(`#${prefix}-rem-time`).textContent = pkg.remaining_time || "—";
    }
  }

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
    const coords = pts.map((v, i) => [
      (i * step).toFixed(1),
      (H - padBot - (v / maxVal) * (H - padTop - padBot)).toFixed(1),
    ]);
    const lineD = "M " + coords.map(([x, y]) => `${x},${y}`).join(" L ");
    $("#spark-line").setAttribute("d", lineD);
    $("#spark-area").setAttribute("d", `${lineD} L ${W},${H} L 0,${H} Z`);
  }

  // ── Subtle Portal Hints Renderer ────────────────────────────────────────
  function renderHints(hints) {
    const boxes = [
      [$("#portal-hints-box"), $("#portal-hints-list")],
      [$("#simple-hints-box"), $("#simple-hints-list")],
    ];
    for (const [box, list] of boxes) {
      if (!hints || hints.length === 0) {
        box.classList.add("hidden");
        box.open = false;
      } else {
        box.classList.remove("hidden");
        list.innerHTML = hints.map((h) => `<li>${escapeHtml(h)}</li>`).join("");
      }
    }
  }

  // ── MODEM RADAR & LIST ──────────────────────────────────────────────────
  async function triggerModemScan(active = true) {
    if (!api()) return;
    const btn = $("#btn-scan-modems");
    btn.disabled = true;
    btn.textContent = "Taranıyor…";
    try {
      const res = await api().scan_modems(active);
      if (res && res.ok) {
        cachedModems = res.aps || [];
        $("#nav-modem-count").textContent = String(res.gsb_count || 0);
        if (!selectedBssid && res.best_gsb) selectedBssid = res.best_gsb.bssid;
        renderModems();
      } else {
        showToast((res && res.error) || "Wi-Fi taraması yapılamadı.", "warn");
      }
    } finally {
      btn.disabled = false;
      btn.textContent = "Aktif Tara";
    }
  }

  function filteredModems() {
    if (modemFilter === "gsb") return cachedModems.filter((a) => a.is_gsb);
    if (modemFilter === "5g") return cachedModems.filter((a) => a.is_5ghz);
    return cachedModems;
  }

  function renderModems() {
    const list = filteredModems();
    $("#radar-count-tag").textContent = `${list.length} AP`;

    const bestGsb = cachedModems.find((a) => a.recommended);
    const btnBest = $("#btn-connect-best-modem");
    if (bestGsb) {
      $("#modem-best-banner").textContent = `Önerilen: ${bestGsb.ssid} (${bestGsb.band}, %${bestGsb.signal}, Skor ${bestGsb.score})`;
      btnBest.classList.remove("hidden");
      btnBest.onclick = () => connectToModem(bestGsb.ssid, bestGsb.bssid);
    } else {
      $("#modem-best-banner").textContent = "Yakında GSB modemi tespit edilmedi.";
      btnBest.classList.add("hidden");
    }

    // Draw SVG Radar Nodes
    const nodesG = $("#radar-nodes");
    nodesG.innerHTML = list
      .map((ap) => {
        const cx = (ap.radar_x * 96).toFixed(1);
        const cy = (ap.radar_y * 96).toFixed(1);
        let fill = "var(--accent-steel)";
        if (ap.recommended) fill = "var(--accent-brass)";
        else if (ap.is_5ghz) fill = "var(--accent-olive)";
        const isSel = ap.bssid === selectedBssid;
        return `
          <g class="radar-node ${isSel ? "selected" : ""}" data-radar-bssid="${escapeHtml(ap.bssid)}">
            ${ap.is_current ? `<circle cx="${cx}" cy="${cy}" r="11" fill="none" stroke="var(--accent-olive)" stroke-width="1.5" stroke-dasharray="2 2"/>` : ""}
            ${isSel ? `<circle class="halo" cx="${cx}" cy="${cy}" r="10"/>` : ""}
            <circle class="blip" cx="${cx}" cy="${cy}" r="${ap.recommended ? 7 : 5.5}" fill="${fill}" stroke="var(--bg-canvas)"/>
            <title>${escapeHtml(ap.ssid)} • ${escapeHtml(ap.bssid)} • ${escapeHtml(ap.band)} • %${ap.signal}</title>
          </g>
        `;
      })
      .join("");

    nodesG.querySelectorAll("[data-radar-bssid]").forEach((g) => {
      g.addEventListener("click", () => {
        selectedBssid = g.dataset.radarBssid;
        renderModems();
      });
    });

    // Render Selected Modem Inspector
    const selAp = list.find((a) => a.bssid === selectedBssid) || list[0];
    const box = $("#selected-ap-box");
    if (selAp) {
      selectedBssid = selAp.bssid;
      const staTxt = selAp.connected_stations != null ? `${selAp.connected_stations} cihaz` : "Bilinmiyor";
      const utilTxt = selAp.channel_util_pct != null ? `%${selAp.channel_util_pct}` : "—";
      box.innerHTML = `
        <div style="display:flex; justify-content:space-between; align-items:center;">
          <strong>${escapeHtml(selAp.ssid)}</strong>
          <span class="score-pill">Skor ${selAp.score}</span>
        </div>
        <div class="mono" style="font-size:11px; color:var(--text-2)">${escapeHtml(selAp.bssid)} • ${escapeHtml(selAp.band)} • Kanal ${selAp.channel || "?"}</div>
        <div style="font-size:11.5px; color:var(--text-2)">Sinyal: <strong>%${selAp.signal}</strong> • Bağlı: <strong>${staTxt}</strong> • Yoğunluk: <strong>${utilTxt}</strong></div>
        <button type="button" class="primary-btn sm" id="btn-radar-connect" style="margin-top:3px">Bu Modeme Bağlan</button>
      `;
      $("#btn-radar-connect").addEventListener("click", () => connectToModem(selAp.ssid, selAp.bssid));
    } else {
      box.innerHTML = `<span class="muted">Bu filtrede erişim noktası bulunamadı.</span>`;
    }

    // Render Structured List
    const listEl = $("#modem-list");
    if (!list.length) {
      listEl.innerHTML = `<div class="empty-box">Bu filtrede modem bulunamadı. 'Tümü' sekmesini deneyebilir veya yeniden tarayabilirsiniz.</div>`;
      return;
    }

    listEl.innerHTML = list
      .map((ap) => {
        const cls = [
          "modem-row",
          ap.recommended ? "recommended" : "",
          ap.is_current ? "current" : "",
          ap.bssid === selectedBssid ? "selected" : "",
        ].join(" ");
        const sta = ap.connected_stations != null ? `Cihaz: ${ap.connected_stations}` : "";
        const util = ap.channel_util_pct != null ? `Yoğunluk: %${ap.channel_util_pct}` : "";
        return `
          <div class="${cls}" data-list-bssid="${escapeHtml(ap.bssid)}">
            <div>
              <div class="modem-title-line">
                <span class="modem-ssid">${escapeHtml(ap.ssid)}</span>
                <span class="mini-tag ${ap.is_5ghz ? "on" : ""}">${escapeHtml(ap.band || "Wi-Fi")}</span>
                ${ap.recommended ? '<span class="badge brass">ÖNERİLEN</span>' : ""}
                ${ap.is_current ? '<span class="badge olive">BAĞLI</span>' : ""}
              </div>
              <div class="modem-metrics">
                <span class="mono">${escapeHtml(ap.bssid)}</span>
                <span class="mono">Sinyal %${ap.signal}</span>
                <span>Ch ${ap.channel || "?"} (${escapeHtml(ap.radio_type || "")})</span>
                ${sta ? `<span>${sta}</span>` : ""}
                ${util ? `<span>${util}</span>` : ""}
              </div>
            </div>
            <div style="display:flex; align-items:center; gap:8px;">
              <span class="score-pill">${ap.score}</span>
              <button type="button" class="secondary-btn sm" data-conn-bssid="${escapeHtml(ap.bssid)}" data-conn-ssid="${escapeHtml(ap.ssid)}">
                ${ap.is_current ? "Yenile" : "Seç"}
              </button>
            </div>
          </div>
        `;
      })
      .join("");

    listEl.querySelectorAll("[data-list-bssid]").forEach((row) => {
      row.addEventListener("click", (e) => {
        if (e.target.closest("button")) return;
        selectedBssid = row.dataset.listBssid;
        renderModems();
      });
    });

    listEl.querySelectorAll("[data-conn-bssid]").forEach((btn) => {
      btn.addEventListener("click", () => connectToModem(btn.dataset.connSsid, btn.dataset.connBssid));
    });
  }

  async function connectToModem(ssid, bssid) {
    if (!api()) return;
    showToast(`${ssid} (${bssid}) modemine bağlanılıyor…`, "info");
    const res = await api().connect_modem(ssid, bssid, true);
    if (res && res.message) showToast(res.message, res.ok ? "success" : "warn");
    triggerModemScan(false);
  }

  $("#btn-scan-modems").addEventListener("click", () => triggerModemScan(true));
  $$("#modem-filter-group .seg-btn").forEach((b) => {
    b.addEventListener("click", () => {
      modemFilter = b.dataset.mfilter;
      $$("#modem-filter-group .seg-btn").forEach((x) => x.classList.toggle("active", x === b));
      renderModems();
    });
  });

  // ── DNS & PING VIEW ─────────────────────────────────────────────────────
  function renderDnsView(dns) {
    if (!dns) return;
    $("#dns-iface").textContent = dns.interface || "Wi-Fi";
    const modeMap = { dhcp: "Otomatik (DHCP)", static: "Statik (Özel)", unknown: "Bilinmiyor" };
    const adminTag = dns.is_admin ? "Yönetici Açık" : "Standart (UAC İster)";
    $("#dns-mode").textContent = `${modeMap[dns.mode] || dns.mode} • ${adminTag}`;
    $("#dns-servers").textContent = dns.servers && dns.servers.length ? dns.servers.join(", ") : "DHCP Varsayılanı";
    if (dns.system_gsb_ip) {
      $("#dns-gsb-ip").textContent = `${dns.system_gsb_ip} (Çözümlendi)`;
    } else if (!dnsBenchmarkMap._tested) {
      $("#dns-gsb-ip").textContent = "Çözümlenemedi (DNS engeli olabilir)";
    }

    $("#btn-relaunch-admin").classList.toggle("hidden", Boolean(dns.is_admin));
    const masterToggle = $("#dns-master-toggle");
    if (masterToggle) masterToggle.checked = Boolean(dns.custom_dns_on);
    $("#btn-dns-see-quota").classList.toggle("hidden", !dns.custom_dns_on);
    if (dns.custom_dns_on) {
      $("#dns-master-desc").textContent = `Özel/Statik DNS açık (${(dns.servers || []).join(", ") || "Statik"}). Kotayı görmek için kapatabilirsiniz.`;
    } else if (dns.using_public_dns) {
      $("#dns-master-desc").textContent = `Özel DNS kapalı (Otomatik DHCP aktif). Ağınız şu an DHCP ile ${(dns.servers || []).join(", ")} dağıtıyor.`;
    } else {
      $("#dns-master-desc").textContent = "Özel DNS kapalı (Otomatik / Yurt DNS). GSB portalı ve kota için önerilen mod.";
    }

    const grid = $("#dns-presets-grid");
    const presets = dns.presets || [];
    grid.innerHTML = presets
      .map((p) => {
        const isActive = dns.preset_id === p.id;
        const bm = dnsBenchmarkMap[p.id];
        const msTxt = bm ? (bm.reachable ? `${bm.latency_ms} ms` : "Yanıt yok") : p.tag;
        const gsbNote = bm && p.id !== "dhcp"
          ? `<span class="muted" style="font-size:11px">GSB Portal: ${bm.gsb_resolved ? "Çözümlüyor" : "Çözümlemiyor"}</span>`
          : `<span class="muted">${isActive ? "Şu an aktif" : ""}</span>`;
        return `
          <article class="dns-preset-card ${isActive ? "active" : ""}">
            <div class="dns-preset-head">
              <strong>${escapeHtml(p.name)}</strong>
              <span class="mini-tag ${isActive ? "on" : ""}">${escapeHtml(msTxt)}</span>
            </div>
            <div class="dns-ip-line">${p.primary ? `${p.primary} / ${p.secondary}` : "Yurt / Modem Otomatik DNS"}</div>
            <div class="dns-desc">${escapeHtml(p.desc)}</div>
            <div class="dns-foot">
              ${gsbNote}
              <button type="button" class="${isActive ? "secondary-btn" : "primary-btn"} sm" data-dns-preset="${p.id}">
                ${isActive ? "Tekrar Uygula" : "Uygula"}
              </button>
            </div>
          </article>
        `;
      })
      .join("");

    grid.querySelectorAll("[data-dns-preset]").forEach((btn) => {
      btn.addEventListener("click", async () => {
        const res = await api().apply_dns_preset(btn.dataset.dnsPreset);
        if (res && res.message) showToast(res.message, res.ok ? "success" : "warn");
        if (res && res.dns) renderDnsView(res.dns);
      });
    });
  }

  $("#dns-master-toggle").addEventListener("change", async (e) => {
    if (!api()) return;
    const enable = e.target.checked;
    const res = await api().toggle_custom_dns(enable);
    if (res && res.message) showToast(res.message, res.ok ? "success" : "warn");
    if (res && res.dns) renderDnsView(res.dns);
  });

  async function runSeeQuotaDisableDns() {
    if (!api()) return;
    showToast("Özel DNS kapatılıyor ve GSB kotası sorgulanıyor…", "info");
    const res = await api().see_quota_disable_dns();
    if (res && res.message) showToast(res.message, res.ok ? "success" : "warn", 6000);
  }
  $("#btn-portal-see-quota").addEventListener("click", runSeeQuotaDisableDns);
  $("#btn-simple-see-quota").addEventListener("click", runSeeQuotaDisableDns);
  $("#btn-dns-see-quota").addEventListener("click", runSeeQuotaDisableDns);

  $("#btn-relaunch-admin").addEventListener("click", async () => {
    if (!api()) return;
    const res = await api().request_admin_relaunch();
    if (res && res.message) showToast(res.message, res.ok ? "info" : "warn");
  });

  $("#btn-benchmark-dns").addEventListener("click", async () => {
    if (!api()) return;
    const btn = $("#btn-benchmark-dns");
    btn.disabled = true;
    btn.textContent = "Ölçülüyor…";
    try {
      const res = await api().benchmark_dns();
      dnsBenchmarkMap = { _tested: true };
      (res.results || []).forEach((r) => { dnsBenchmarkMap[r.id] = r; });
      $("#dns-gsb-ip").textContent = res.system_gsb_ip || "Çözümlenemedi";
      if (currentState?.dns) renderDnsView(currentState.dns);
      if (res.fastest) {
        showToast(`En hızlı DNS: ${res.fastest.name} (${res.fastest.latency_ms} ms)`, "success");
      }
    } finally {
      btn.disabled = false;
      btn.textContent = "DNS Hız Testi Yap";
    }
  });

  $("#btn-flush-dns").addEventListener("click", async () => {
    if (!api()) return;
    const res = await api().flush_dns();
    if (res && res.message) showToast(res.message, res.ok ? "success" : "error");
  });

  $("#custom-dns-form").addEventListener("submit", async (e) => {
    e.preventDefault();
    if (!api()) return;
    const p1 = $("#custom-dns-1").value.trim();
    const p2 = $("#custom-dns-2").value.trim();
    const res = await api().apply_custom_dns(p1, p2);
    if (res && res.message) showToast(res.message, res.ok ? "success" : "warn");
    if (res && res.dns) renderDnsView(res.dns);
  });

  $("#btn-run-ping").addEventListener("click", async () => {
    if (!api()) return;
    const btn = $("#btn-run-ping");
    btn.disabled = true;
    btn.textContent = "Ölçülüyor…";
    try {
      const res = await api().run_ping_suite();
      $("#ping-results").innerHTML = (res.results || [])
        .map((r) => `
          <div class="ping-tile">
            <span>${escapeHtml(r.name)}</span>
            <strong class="mono" style="color:${r.ok ? "var(--accent-olive)" : "var(--accent-crimson)"}">
              ${r.ok ? `${r.ms} ms` : "Erişilemedi"}
            </strong>
          </div>
        `)
        .join("");
    } finally {
      btn.disabled = false;
      btn.textContent = "Test Et";
    }
  });

  // ── ACCOUNTS ────────────────────────────────────────────────────────────
  function renderAccounts(accounts) {
    $("#nav-account-count").textContent = String(accounts.length);
    const active = accounts.find((a) => a.is_active);
    $("#topbar-account-name").textContent = active ? `${active.label} (${active.tc_masked})` : "Hesap eklenmedi";

    // Sync Simple Mode account selector
    const sel = $("#simple-account-select");
    if (sel) {
      if (!accounts.length) {
        sel.innerHTML = `<option value="">Hesap yok</option>`;
      } else {
        sel.innerHTML = accounts
          .map((a) => `<option value="${a.id}" ${a.is_active ? "selected" : ""}>${escapeHtml(a.label)} (${escapeHtml(a.tc_masked)})</option>`)
          .join("");
      }
    }

    const grid = $("#accounts-grid");
    if (!accounts.length) {
      grid.innerHTML = `<div class="panel" style="grid-column:1/-1; text-align:center; padding:30px;"><h3>Henüz GSB Hesabı Eklenmedi</h3><p class="muted">Yeni hesap ekleyin veya eski config.ini dosyalarınızı içe aktarın.</p></div>`;
      return;
    }

    grid.innerHTML = accounts
      .map((acc) => {
        const hasQ = acc.last_remaining_mb !== null && acc.last_total_mb;
        const pct = hasQ ? Math.max(0, Math.min(100, (acc.last_remaining_mb / acc.last_total_mb) * 100)) : 0;
        const quotaLine = hasQ ? `${fmtGB(acc.last_remaining_mb)} / ${fmtGB(acc.last_total_mb)} (${pct.toFixed(0)}%)` : "Kota henüz eşleştirilmedi";
        return `
          <article class="account-card ${acc.is_active ? "active" : ""}">
            <div class="acc-head">
              <div>
                <div class="acc-name">${escapeHtml(acc.label)}</div>
                <div class="acc-tc">${escapeHtml(acc.tc_masked)}</div>
              </div>
              ${acc.is_active ? '<span class="badge olive">AKTİF</span>' : ""}
            </div>
            ${acc.last_owner_name ? `<div class="acc-owner">${escapeHtml(acc.last_owner_name)}</div>` : ""}
            <div>
              <div class="card-sub mono" style="margin-bottom:5px">${quotaLine}</div>
              <div class="meter-track"><div class="meter-fill" style="width:${pct.toFixed(1)}%"></div></div>
            </div>
            <div class="acc-actions">
              <button type="button" class="primary-btn sm" data-switch-acc="${acc.id}" style="flex:1">
                ${acc.is_active ? "Bağlan" : "Geçiş Yap & Bağlan"}
              </button>
              <button type="button" class="secondary-btn sm" data-edit-acc="${acc.id}" data-label="${escapeHtml(acc.label)}">Düzenle</button>
              <button type="button" class="danger-ghost-btn sm" data-del-acc="${acc.id}">Sil</button>
            </div>
          </article>
        `;
      })
      .join("");

    grid.querySelectorAll("[data-switch-acc]").forEach((btn) => {
      btn.addEventListener("click", async () => {
        showToast("Hesap geçişi ve bağlantı başlatılıyor…", "info");
        const res = await api().switch_account(btn.dataset.switchAcc, true);
        if (res && res.message) showToast(res.message, res.ok ? "success" : "warn");
      });
    });
    grid.querySelectorAll("[data-edit-acc]").forEach((btn) => {
      btn.addEventListener("click", () => openAccountModal({ id: btn.dataset.editAcc, label: btn.dataset.label }));
    });
    grid.querySelectorAll("[data-del-acc]").forEach((btn) => {
      btn.addEventListener("click", async () => {
        const res = await api().delete_account(btn.dataset.delAcc);
        if (res && res.ok) showToast("Hesap kasadan silindi.", "info");
      });
    });
  }

  // ── MAIN STATE RENDERER ─────────────────────────────────────────────────
  function renderState(st) {
    if (!st) return;
    currentState = st;
    const settings = st.settings || {};

    applyTheme(settings.theme || "komuta");
    applyUiMode(settings.ui_mode || "advanced");

    // Legacy banner
    const legacy = st.legacy_configs || [];
    const banner = $("#legacy-import-banner");
    if (legacy.length > 0 && (!st.accounts || st.accounts.length === 0)) {
      banner.classList.remove("hidden");
      $("#legacy-import-desc").textContent = `${legacy.length} adet eski config.ini (${legacy.map((x) => x.tc_masked).join(", ")}) bulundu.`;
    } else {
      banner.classList.add("hidden");
    }

    // Update banner & Settings update status sync
    const upd = st.update_info || null;
    const updBanner = $("#update-banner");
    if (upd && upd.ok && upd.release_url) {
      lastReleaseUrl = upd.release_url;
    }
    if (upd && upd.ok && upd.message) {
      const statusEl = $("#update-status-text");
      if (statusEl) statusEl.textContent = upd.message;
      const openRelBtn = $("#btn-open-release");
      if (openRelBtn) openRelBtn.classList.toggle("hidden", !(upd.has_update && upd.release_url));
    }
    if (updBanner) {
      if (upd && upd.ok && upd.has_update && upd.release_url && !updateBannerDismissed) {
        updBanner.classList.remove("hidden");
        $("#update-banner-title").textContent = `Yeni ${upd.platform || ""} sürümü hazır: ${upd.latest_version || ""}`.replace(/\s+/g, " ").trim();
        $("#update-banner-desc").textContent = upd.message || "";
      } else {
        updBanner.classList.add("hidden");
      }
    }

    // Auto-Pilot sync
    const apOn = Boolean(settings.auto_pilot);
    $("#quick-autopilot-toggle").checked = apOn;
    $("#simple-autopilot-toggle").checked = apOn;
    $("#sidebar-autopilot").classList.toggle("off", !apOn);
    $("#sidebar-autopilot-text").textContent = apOn ? "7/24 İzliyor" : "Duraklatıldı";

    // Policy sync across Simple, Toolbar & Settings
    const pol = settings.other_device_policy || "ask";
    $$("[data-policy]").forEach((b) => b.classList.toggle("active", b.dataset.policy === pol));
    const radio = document.querySelector(`input[name="policy"][value="${pol}"]`);
    if (radio) radio.checked = true;

    // Settings controls sync
    $$("[data-setting]").forEach((el) => { el.checked = Boolean(settings[el.dataset.setting]); });
    const insecureSslEl = $("#setting-insecure-ssl");
    if (insecureSslEl) insecureSslEl.checked = settings.verify_ssl === false;

    // Anti-ping-pong yielded banner sync (Simple + Advanced)
    const yielded = Boolean(st.yielded_to_other_device);
    const yieldMsg = st.yield_message || "Paslaşmayı önlemek için Auto-Pilot beklemeye alındı.";
    const sYield = $("#simple-yield-callout");
    const pYield = $("#portal-yield-callout");
    if (sYield) {
      sYield.classList.toggle("hidden", !yielded);
      $("#simple-yield-desc").textContent = yieldMsg;
    }
    if (pYield) {
      pYield.classList.toggle("hidden", !yielded);
      $("#portal-yield-desc").textContent = yieldMsg;
    }
    $$("[data-setting-num]").forEach((el) => {
      if (document.activeElement !== el) el.value = settings[el.dataset.settingNum] ?? "";
    });
    $$("[data-setting-float]").forEach((el) => {
      if (document.activeElement !== el) el.value = settings[el.dataset.settingFloat] ?? "";
    });
    $$("[data-setting-text]").forEach((el) => {
      if (document.activeElement !== el) el.value = settings[el.dataset.settingText] ?? "";
    });

    // Auto-logout timer state
    autoLogoutAt = st.auto_logout_at || null;
    $("#btn-cancel-timer").classList.toggle("hidden", !autoLogoutAt);

    // Status & Hero (Advanced + Simple)
    const overall = st.overall_status;
    const portal = st.portal || {};
    const inet = st.internet || {};
    isAuthenticated = Boolean(portal.authenticated);
    sessionTimerBase = portal.live_session_seconds || 0;
    sessionTimerSyncedAt = Date.now();

    const hero = $("#hero-card");
    const sHero = $("#simple-hero");
    const pill = $("#global-status-pill");
    hero.classList.remove("state-warn", "state-offline", "state-connecting");
    sHero.classList.remove("state-warn", "state-offline", "state-connecting");
    pill.classList.remove("connected", "warn", "offline");

    let title = "", sub = "", btnText = "Tek Tıkla Bağlan", showDisc = false;
    if (st.busy) {
      hero.classList.add("state-connecting");
      sHero.classList.add("state-connecting");
      pill.textContent = "İşlem sürüyor…";
      pill.classList.add("warn");
      title = st.busy_message || "Bağlanılıyor…";
      sub = "GSB Wi-Fi portalı ile haberleşiliyor";
      btnText = "Bağlanılıyor…";
    } else if (overall === "connected") {
      pill.textContent = "GSB Wi-Fi Bağlı";
      pill.classList.add("connected");
      title = "GSB Wi-Fi Oturumu Aktif";
      sub = "İnternet doğrulandı • Canlı kota izleniyor";
      btnText = "Yeniden Doğrula";
      showDisc = true;
    } else if (overall === "connected_no_portal") {
      const ssidName = (st.wifi && st.wifi.ssid) || "GSBWIFI";
      const latTxt = inet.latency_ms != null ? `${inet.latency_ms} ms` : "Aktif";
      pill.textContent = `${ssidName} Bağlı`;
      pill.classList.add("connected");
      title = `${ssidName} Bağlantısı Aktif`;
      sub = `İnternet erişimi doğrulandı (${latTxt}) • Portal şu an yanıt vermiyor`;
      btnText = "Kotayı Yenile";
      showDisc = false;
    } else if (overall === "authenticated_limited") {
      hero.classList.add("state-warn");
      sHero.classList.add("state-warn");
      pill.textContent = "Oturum Açık / Yavaş";
      pill.classList.add("warn");
      title = "Oturum Açık, İnternet Yanıtı Gecikiyor";
      sub = "DNS veya modem yoğunluğu yaşanıyor olabilir";
      btnText = "Yeniden Bağlan";
      showDisc = true;
    } else if (overall === "portal_login_needed") {
      hero.classList.add("state-warn");
      sHero.classList.add("state-warn");
      pill.textContent = "Giriş Gerekli";
      pill.classList.add("warn");
      title = "GSB Portalı Giriş Bekliyor";
      sub = "Tek tıkla oturum açarak internete bağlanabilirsiniz";
    } else if (overall === "online_non_gsb") {
      pill.textContent = "İnternet Aktif";
      pill.classList.add("connected");
      title = "İnternet Bağlantısı Aktif";
      sub = "GSB portalı şu an bu ağ üzerinden erişilebilir değil";
      btnText = "GSB Girişi Dene";
    } else {
      hero.classList.add("state-offline");
      sHero.classList.add("state-offline");
      pill.textContent = "Çevrimdışı";
      pill.classList.add("offline");
      title = "İnternet Bağlantısı Yok";
      sub = "GSBWIFI modemine bağlanıp giriş yapabilirsiniz";
    }

    $("#hero-title").textContent = title;
    $("#hero-sub").textContent = sub;
    $("#simple-title").textContent = title;
    $("#simple-sub").textContent = sub;
    $("#hero-btn-label").textContent = btnText;
    $("#simple-btn-label").textContent = btnText;

    $("#btn-hero-connect").disabled = Boolean(st.busy);
    $("#btn-simple-connect").disabled = Boolean(st.busy);
    $("#hero-spinner").classList.toggle("hidden", !st.busy);
    $("#simple-spinner").classList.toggle("hidden", !st.busy);
    $("#hero-btn-icon").classList.toggle("hidden", Boolean(st.busy));
    $("#btn-hero-disconnect").classList.toggle("hidden", !showDisc || Boolean(st.busy));
    $("#btn-simple-disconnect").classList.toggle("hidden", !showDisc || Boolean(st.busy));

    renderHints(st.portal_hints || []);

    const showDnsCallout = Boolean(st.dns_blocks_quota) && !st.busy;
    $("#portal-dns-callout").classList.toggle("hidden", !showDnsCallout);
    $("#simple-dns-callout").classList.toggle("hidden", !showDnsCallout);
    const showSurveyCallout = Boolean(st.survey_required) && !st.busy;
    const pSurvey = $("#portal-survey-callout");
    const sSurvey = $("#simple-survey-callout");
    if (pSurvey) pSurvey.classList.toggle("hidden", !showSurveyCallout);
    if (sSurvey) sSurvey.classList.toggle("hidden", !showSurveyCallout);
    if (showDnsCallout && st.dns) {
      const svrs = (st.dns.servers || []).join(", ");
      $("#portal-dns-callout-desc").textContent = svrs
        ? `Aktif DNS (${svrs}) wifi.gsb.gov.tr adresini çözümleyemiyor. Kapatıp kotayı getirebilirsiniz.`
        : "wifi.gsb.gov.tr DNS üzerinden çözümlenemedi. Otomatik DNS yenilemeyi deneyebilirsiniz.";
    }

    $("#meta-owner").textContent = portal.owner_name || "—";
    $("#meta-session-time").textContent = isAuthenticated ? fmtDuration(sessionTimerBase) : "—";
    $("#meta-login-time").textContent = portal.login_time || "—";
    updateLatencyOrTimerLabel(inet.latency_ms);

    // Quotas (Advanced + Simple) with Cached Quota Fallback when portal is temporarily unreachable
    const activeAcc = (st.accounts || []).find((a) => a.is_active);
    let primaryPkg = portal.primary;
    if (!primaryPkg && activeAcc && activeAcc.last_remaining_mb != null && activeAcc.last_total_mb) {
      const rem = activeAcc.last_remaining_mb;
      const tot = activeAcc.last_total_mb;
      primaryPkg = {
        package_type: "GENEL KOTA",
        total_mb: tot,
        remaining_mb: rem,
        used_mb: Math.max(0, tot - rem),
        percent_remaining: tot > 0 ? (rem / tot) * 100 : 0,
        cached_note: `Son bilinen kota (${fmtTimeAgo(activeAcc.last_sync)})`,
      };
    }

    renderRing("primary", primaryPkg, "GENEL KOTA");
    renderRing("social", portal.social, "SOSYAL MEDYA KOTASI");
    $("#quota-last-sync").textContent = portal.authenticated
      ? fmtTimeAgo(portal.fetched_at)
      : (activeAcc?.last_sync ? `Önbellek (${fmtTimeAgo(activeAcc.last_sync)})` : "—");

    const insights = st.quota_insights || {};
    $("#quota-today-used").textContent = insights.today_used_mb != null ? fmtGB(insights.today_used_mb) : "—";
    const lowBox = $("#low-quota-note");
    if (insights.low_warning && primaryPkg) {
      lowBox.classList.remove("hidden");
      lowBox.textContent = `Düşük kota uyarısı: Kalan kotanız ${insights.low_threshold_gb} GB eşiğinin altında.`;
    } else {
      lowBox.classList.add("hidden");
    }

    const socialNoteMsg = insights.social_state === "empty"
      ? "Sosyal medya kotanız bitti. Genel kotanız dursa bile sosyal medya uygulamalarında kesinti yaşanabilir."
      : insights.social_state === "low" && insights.social_remaining_mb != null
        ? `Sosyal medya kotanız azaldı (${fmtGB(insights.social_remaining_mb)} kaldı).`
        : "";
    for (const el of [$("#social-quota-note"), $("#simple-social-note")]) {
      if (!el) continue;
      if (socialNoteMsg) {
        el.classList.remove("hidden");
        el.textContent = socialNoteMsg;
      } else {
        el.classList.add("hidden");
      }
    }

    // Simple quota bar
    if (primaryPkg) {
      const p = primaryPkg;
      $("#simple-quota-text").textContent = `${fmtGB(p.remaining_mb)} / ${fmtGB(p.total_mb)} (${p.percent_remaining.toFixed(0)}%)${p.cached_note ? " • Önbellek" : ""}`;
      const bar = $("#simple-quota-bar");
      bar.style.width = `${Math.max(0, Math.min(100, p.percent_remaining)).toFixed(1)}%`;
      bar.classList.toggle("low", p.percent_remaining <= 15);
      bar.classList.toggle("warn", p.percent_remaining > 15 && p.percent_remaining <= 35);
      $("#simple-quota-days").textContent = p.cached_note ? p.cached_note : `Kalan süre: ${p.remaining_time || "—"}`;
      $("#simple-quota-daily").textContent = p.daily_budget_mb ? `Günlük: ~${fmtGB(p.daily_budget_mb)}` : "Günlük: —";
    } else {
      $("#simple-quota-text").textContent = "Bağlanınca görünür";
      $("#simple-quota-bar").style.width = "0%";
      $("#simple-quota-days").textContent = "Kalan süre: —";
      $("#simple-quota-daily").textContent = "Günlük: —";
    }

    // Wi-Fi card
    const wifi = st.wifi || {};
    if (wifi.connected && wifi.ssid) {
      $("#wifi-ssid").textContent = wifi.ssid;
      $("#wifi-details").textContent = `Sinyal %${wifi.signal || 0} • ${wifi.band || "Wi-Fi"} • ${Math.round(wifi.rx_mbps || 0)} Mbps`;
    } else {
      $("#wifi-ssid").textContent = "Wi-Fi Bağlı Değil";
      $("#wifi-details").textContent = "Modem Seç üzerinden erişim noktasına bağlanabilirsiniz";
    }

    // WARP card + Simple WARP
    const warp = st.warp || {};
    warpInstalled = Boolean(warp.installed);
    $("#warp-badge").textContent = warp.label || "Kapalı";
    $("#warp-badge").classList.toggle("on", Boolean(warp.connected));
    $("#warp-icon-box").classList.toggle("active", Boolean(warp.connected));
    $("#simple-warp-status").textContent = warp.label || "Kapalı";
    for (const btn of [$("#btn-toggle-warp"), $("#btn-simple-warp")]) {
      btn.disabled = false;
      btn.textContent = !warpInstalled ? "Nasıl Kurulur?" : warp.connected ? "Kapat" : "Aç";
      btn.title = !warpInstalled ? "Kurulum ve kullanım bilgisini görmek için tıklayın" : "";
    }

    renderBandwidth(st.bandwidth);
    renderAccounts(st.accounts || []);
    if (st.dns) renderDnsView(st.dns);
    if (st.pending_kick) openKickModal(st.pending_kick);
  }

  function updateLatencyOrTimerLabel(latencyMs) {
    const parts = [];
    parts.push(latencyMs != null ? `${latencyMs} ms` : "—");
    if (autoLogoutAt) {
      const rem = Math.max(0, Math.floor(autoLogoutAt - Date.now() / 1000));
      parts.push(`⏱ ${fmtDuration(rem)}`);
    }
    $("#meta-latency").textContent = parts.join(" • ");
  }

  setInterval(() => {
    if (isAuthenticated && currentState && !currentState.busy) {
      const elapsed = Math.floor((Date.now() - sessionTimerSyncedAt) / 1000);
      $("#meta-session-time").textContent = fmtDuration(sessionTimerBase + elapsed);
      if (currentState.portal?.fetched_at) {
        $("#quota-last-sync").textContent = fmtTimeAgo(currentState.portal.fetched_at);
      }
    }
    if (autoLogoutAt && currentState) {
      updateLatencyOrTimerLabel(currentState.internet?.latency_ms);
    }
  }, 1000);

  // ── Logs ────────────────────────────────────────────────────────────────
  function appendLogRow(entry) {
    const box = $("#log-console");
    if (!box) return;
    const row = document.createElement("div");
    row.className = "log-row";
    row.innerHTML = `<span class="log-ts">${escapeHtml(entry.ts)}</span><span class="log-lvl ${escapeHtml(entry.level)}">${escapeHtml(entry.level)}</span><span class="log-msg">${escapeHtml(entry.message)}</span>`;
    box.appendChild(row);
    box.scrollTop = box.scrollHeight;
  }
  async function loadLogs() {
    if (!api()) return;
    const logs = await api().get_logs();
    $("#log-console").innerHTML = "";
    (logs || []).forEach(appendLogRow);
  }

  // ── Kick Modal ──────────────────────────────────────────────────────────
  const kickDialog = $("#kick-dialog");
  function openKickModal(info) {
    $("#kick-device-summary").textContent = (info && info.device_summary) || "Hesabınızda başka bir cihazda aktif oturum bulunuyor.";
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
    $("#btn-pw-toggle").textContent = "Göster";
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
      $("#acc-pw").placeholder = "GSB Wi-Fi şifreniz";
    }
    accDialog.showModal();
  }
  $("#btn-add-account").addEventListener("click", () => openAccountModal(null));
  $("#btn-simple-add-acc").addEventListener("click", () => openAccountModal(null));
  $("#btn-acc-cancel").addEventListener("click", () => accDialog.close());
  $("#btn-pw-toggle").addEventListener("click", () => {
    const inp = $("#acc-pw");
    const show = inp.type === "password";
    inp.type = show ? "text" : "password";
    $("#btn-pw-toggle").textContent = show ? "Gizle" : "Göster";
  });
  accForm.addEventListener("submit", async (e) => {
    e.preventDefault();
    if (!accForm.reportValidity()) return;
    const editId = $("#acc-edit-id").value;
    const res = editId
      ? await api().update_account(editId, $("#acc-label").value.trim(), $("#acc-tc").value.trim(), $("#acc-pw").value.trim())
      : await api().add_account($("#acc-label").value.trim(), $("#acc-tc").value.trim(), $("#acc-pw").value.trim(), true);
    if (res && res.ok) {
      accDialog.close();
      showToast(editId ? "Hesap güncellendi." : "Hesap şifreli kasaya kaydedildi.", "success");
    } else {
      showToast((res && res.message) || "Hesap kaydedilemedi.", "error");
    }
  });

  // ── Core Actions ────────────────────────────────────────────────────────
  async function handleConnect() {
    if (!api()) return;
    if (currentState && currentState.overall_status === "connected_no_portal") {
      const snap = await api().refresh_now();
      renderState(snap);
      showToast(
        snap?.portal?.authenticated ? "Canlı kota güncellendi!" : "Bağlantı aktif; portal şu an yanıt vermedi.",
        snap?.portal?.authenticated ? "success" : "info",
      );
      return;
    }
    if (!currentState?.accounts?.length) {
      openAccountModal(null);
      showToast("Önce bir GSB hesabı ekleyin.", "warn");
      return;
    }
    const res = await api().connect(null);
    if (res && res.status !== "needs_kick_confirmation" && res.message) {
      showToast(res.message, res.ok ? "success" : res.status === "other_device_connected" ? "warn" : "error");
    }
  }
  async function handleDisconnect() {
    if (!api()) return;
    const res = await api().disconnect();
    if (res && res.message) showToast(res.message, res.ok ? "info" : "error");
  }
  let warpInstalled = false;
  const warpHelpDialog = $("#warp-help-dialog");
  function openWarpHelpModal() {
    if (warpHelpDialog && !warpHelpDialog.open) warpHelpDialog.showModal();
  }
  async function handleWarpToggle() {
    if (!warpInstalled) {
      openWarpHelpModal();
      return;
    }
    if (!api()) return;
    const res = await api().toggle_warp();
    if (res && res.message) showToast(res.message, res.ok ? "success" : "error");
  }
  const btnWarpHelpClose = $("#btn-warp-help-close");
  if (btnWarpHelpClose) {
    btnWarpHelpClose.addEventListener("click", () => warpHelpDialog && warpHelpDialog.close());
  }
  const btnWarpOpenSite = $("#btn-warp-open-site");
  if (btnWarpOpenSite) {
    btnWarpOpenSite.addEventListener("click", () => {
      if (api() && api().open_warp_site) api().open_warp_site();
    });
  }
  const btnWarpInlineLink = $("#btn-warp-inline-link");
  if (btnWarpInlineLink) {
    btnWarpInlineLink.addEventListener("click", () => {
      if (api() && api().open_warp_site) api().open_warp_site();
    });
  }

  $("#btn-hero-connect").addEventListener("click", handleConnect);
  $("#btn-simple-connect").addEventListener("click", handleConnect);
  $("#btn-hero-disconnect").addEventListener("click", handleDisconnect);
  $("#btn-simple-disconnect").addEventListener("click", handleDisconnect);
  $("#btn-toggle-warp").addEventListener("click", handleWarpToggle);
  $("#btn-simple-warp").addEventListener("click", handleWarpToggle);

  $("#simple-account-select").addEventListener("change", async (e) => {
    if (api() && e.target.value) {
      await api().switch_account(e.target.value, false);
      showToast("Aktif hesap değiştirildi.", "info", 2000);
    }
  });

  $("#btn-refresh").addEventListener("click", async () => {
    if (!api()) return;
    const btn = $("#btn-refresh");
    btn.classList.add("spinning");
    try {
      const snap = await api().refresh_now();
      renderState(snap);
      showToast("Kota ve ağ durumu güncellendi.", "info", 2200);
    } finally {
      btn.classList.remove("spinning");
    }
  });

  $("#btn-open-portal").addEventListener("click", () => api() && api().open_portal_browser());
  $("#btn-speed-test").addEventListener("click", async () => {
    if (!api()) return;
    const btn = $("#btn-speed-test");
    const strip = $("#speedtest-strip");
    btn.disabled = true;
    btn.textContent = "Ölçülüyor…";
    strip.classList.remove("hidden");
    $("#st-dl").textContent = "…";
    $("#st-ul").textContent = "…";
    $("#st-ping").textContent = "…";
    try {
      const res = await api().run_speed_test();
      if (res && res.ok) {
        $("#st-dl").textContent = `${res.download_mbps} Mbps`;
        $("#st-ul").textContent = `${res.upload_mbps} Mbps`;
        $("#st-ping").textContent = res.ping_ms != null ? `${res.ping_ms} ms` : "—";
        showToast(res.message, "success");
      } else {
        $("#st-dl").textContent = "Hata";
        $("#st-ul").textContent = "—";
        $("#st-ping").textContent = "—";
        showToast((res && res.message) || "Hız testi başarısız.", "warn");
      }
    } finally {
      btn.disabled = false;
      btn.textContent = "Hız Testi";
    }
  });
  $("#btn-clear-logs").addEventListener("click", async () => {
    if (api()) { await api().clear_logs(); $("#log-console").innerHTML = ""; }
  });

  async function doImportLegacy() {
    if (!api()) return;
    const res = await api().import_legacy();
    showToast(res?.ok ? `${res.count} hesap şifreli kasaya aktarıldı.` : (res?.message || "Eski dosya bulunamadı."), res?.ok ? "success" : "warn");
  }
  $("#btn-import-legacy").addEventListener("click", doImportLegacy);
  $("#btn-import-legacy-banner").addEventListener("click", doImportLegacy);

  // Auto-Logout Timer buttons
  $$("[data-timer]").forEach((btn) => {
    btn.addEventListener("click", async () => {
      if (!api()) return;
      const mins = parseInt(btn.dataset.timer, 10);
      const res = await api().set_auto_logout(mins);
      if (res && res.message) showToast(res.message, "info");
    });
  });
  $("#btn-cancel-timer").addEventListener("click", async () => {
    if (!api()) return;
    const res = await api().cancel_auto_logout();
    if (res && res.message) showToast(res.message, "info");
  });

  // Policy & Settings wiring
  async function setPolicy(policy) {
    if (!api()) return;
    await api().update_settings({ other_device_policy: policy });
    const names = { ask: "Bana Sor", auto: "Otomatik At", never: "Sadece Bildir" };
    showToast(`Başka cihaz politikası: ${names[policy] || policy}`, "info", 2200);
  }
  $$("[data-policy]").forEach((b) => b.addEventListener("click", () => setPolicy(b.dataset.policy)));
  $$('input[name="policy"]').forEach((r) => r.addEventListener("change", () => setPolicy(r.value)));

  for (const el of [$("#quick-autopilot-toggle"), $("#simple-autopilot-toggle")]) {
    el.addEventListener("change", async (e) => {
      if (api()) await api().update_settings({ auto_pilot: e.target.checked });
    });
  }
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
  $$("[data-setting-float]").forEach((el) => {
    el.addEventListener("change", async () => {
      const val = parseFloat(el.value);
      if (api() && !isNaN(val)) await api().update_settings({ [el.dataset.settingFloat]: val });
    });
  });
  $$("[data-setting-text]").forEach((el) => {
    el.addEventListener("change", async () => {
      if (api() && el.value.trim()) await api().update_settings({ [el.dataset.settingText]: el.value.trim() });
    });
  });

  // Strict SSL opt-in risky fallback toggle
  const insecureSslToggle = $("#setting-insecure-ssl");
  if (insecureSslToggle) {
    insecureSslToggle.addEventListener("change", async () => {
      if (!api()) return;
      const allowRisky = insecureSslToggle.checked;
      await api().update_settings({ verify_ssl: !allowRisky });
      showToast(
        allowRisky
          ? "Yedek SSL modu açıldı (yalnızca sertifika hatasında geçici kullanın)."
          : "Sıkı SSL sertifika doğrulaması aktif (önerilen).",
        allowRisky ? "warn" : "success",
      );
    });
  }

  // Anti-ping-pong takeover buttons
  for (const btn of [$("#btn-simple-takeover"), $("#btn-portal-takeover")]) {
    if (btn) btn.addEventListener("click", () => { if (api()) api().connect(null); });
  }
  for (const btn of [$("#btn-simple-open-survey"), $("#btn-portal-open-survey")]) {
    if (btn) btn.addEventListener("click", () => { if (api()) api().open_portal_browser(); });
  }

  // Platform-aware read-only update check button & dismissable banner
  let lastReleaseUrl = "";
  let updateBannerDismissed = false;
  const btnUpdateBannerOpen = $("#btn-update-banner-open");
  if (btnUpdateBannerOpen) {
    btnUpdateBannerOpen.addEventListener("click", () => {
      if (api() && lastReleaseUrl) api().open_release_url(lastReleaseUrl);
    });
  }
  const btnUpdateBannerDismiss = $("#btn-update-banner-dismiss");
  if (btnUpdateBannerDismiss) {
    btnUpdateBannerDismiss.addEventListener("click", () => {
      updateBannerDismissed = true;
      const updBanner = $("#update-banner");
      if (updBanner) updBanner.classList.add("hidden");
    });
  }
  const btnCheckUpdates = $("#btn-check-updates");
  const btnOpenRelease = $("#btn-open-release");
  if (btnCheckUpdates) {
    btnCheckUpdates.addEventListener("click", async () => {
      if (!api()) return;
      btnCheckUpdates.disabled = true;
      btnCheckUpdates.textContent = "Bakılıyor…";
      try {
        const res = await api().check_updates();
        const statusEl = $("#update-status-text");
        if (statusEl && res && res.message) statusEl.textContent = res.message;
        if (res && res.ok && res.has_update && res.release_url) {
          lastReleaseUrl = res.release_url;
          if (btnOpenRelease) btnOpenRelease.classList.remove("hidden");
          showToast(res.message, "success", 5000);
        } else {
          if (btnOpenRelease) btnOpenRelease.classList.add("hidden");
          if (res && res.message) showToast(res.message, res.ok ? "info" : "warn");
        }
      } finally {
        btnCheckUpdates.disabled = false;
        btnCheckUpdates.textContent = "Kontrol Et";
      }
    });
  }
  if (btnOpenRelease) {
    btnOpenRelease.addEventListener("click", () => {
      if (api() && lastReleaseUrl) api().open_release_url(lastReleaseUrl);
    });
  }

  // Zero-risk developer feedback & sanitized diagnostics copy
  const btnOpenFeedback = $("#btn-open-feedback");
  if (btnOpenFeedback) {
    btnOpenFeedback.addEventListener("click", () => {
      if (api() && api().open_feedback_page) api().open_feedback_page();
    });
  }
  const btnCopyDiag = $("#btn-copy-diag");
  if (btnCopyDiag) {
    btnCopyDiag.addEventListener("click", async () => {
      if (!api() || !api().get_sanitized_diagnostics) return;
      try {
        const text = await api().get_sanitized_diagnostics();
        if (navigator.clipboard && navigator.clipboard.writeText) {
          await navigator.clipboard.writeText(text);
        }
        showToast("Şifresiz tanı bilgisi panoya kopyalandı.", "success", 3200);
      } catch (_) {
        showToast("Tanı bilgisi kopyalanamadı.", "warn");
      }
    });
  }

  // ── Backend Event Receiver ──────────────────────────────────────────────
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
