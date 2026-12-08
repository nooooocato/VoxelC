let passOrdinalMap = {};
let archSpecs = {};
let lastIsaPayload = null;
let lastProfilePayload = null;
let lastMetricsSnapshot = null;
let pinnedBaseline = null;
let expandedPassName = '';

/**
 * Rounds value up to step boundary.
 * @param {number} val
 * @param {number} step
 * @return {number}
 */
function ceilStep(val, step) {
  if (val <= 0 || step <= 1) {
    return val;
  }
  return Math.ceil(val / step) * step;
}

/**
 * Updates archSpecs map and dropdown options from /api/gpu-profile.archProfiles.
 * @param {!Array<!Object>} profiles
 */
function syncArchProfiles(profiles) {
  if (!Array.isArray(profiles) || !profiles.length) {
    return;
  }
  const nextMap = {};
  for (const p of profiles) {
    if (p && p.id) {
      nextMap[p.id] = p;
    }
  }
  archSpecs = nextMap;

  const sel = document.getElementById('gpu-arch-select');
  if (!sel || sel.options.length === profiles.length + 1) {
    return;
  }
  const prev = sel.value || 'auto';
  sel.innerHTML = '<option value="auto">Auto (Live GPU)</option>' +
      profiles.map((p) =>
          `<option value="${escHtml(p.id)}">${escHtml(p.displayName)}</option>`
      ).join('');
  sel.value = (prev === 'auto' || nextMap[prev]) ? prev : 'auto';
}

/**
 * Computes client-side occupancy what-if matching GpuOccupancyModel.
 * @param {string} archId
 * @param {number} wg
 * @param {number} actualWave
 * @param {number} vgprs
 * @param {number} sgprs
 * @param {number} lds
 * @return {{pct: ?number, blk: number, limiter: string}}
 */
function computeWhatIfOccupancy(archId, wg, actualWave, vgprs, sgprs, lds) {
  const s = archSpecs[archId];
  if (!s || archId === 'unmodeled') {
    return {pct: null, blk: 0, limiter: 'Unmodeled'};
  }
  const wave = actualWave > 0 ? actualWave : s.wave;
  if (wg <= 0 || wave <= 0) {
    return {pct: 0, blk: 0, limiter: 'Invalid'};
  }
  const wpb = Math.ceil(wg / wave);
  const byW = Math.floor(s.maxW / wpb);
  let byR = byW;
  let byS = byW;
  if (vgprs > 0) {
    if (s.isIntelXe) {
      byR = Math.min(byW, Math.floor((vgprs > 128 ? 64 : 128) / wpb));
    } else if (!s.hasSgpr) {
      const rpw = ceilStep(vgprs * wave, s.rUnit);
      const wps = Math.floor((s.regF / s.subP) / rpw);
      byR = Math.floor(Math.min(s.maxW, wps * s.subP) / wpb);
    } else {
      const vc = (s.sSimd === 0 && wave === 64) ?
          ceilStep(vgprs, Math.max(1, Math.floor(s.vUnit / 2))) * 2 :
          ceilStep(vgprs, s.vUnit);
      const wps = Math.min(Math.floor(s.maxW / s.simds), Math.floor(s.vSimd / vc));
      byR = Math.floor((wps * s.simds) / wpb);
    }
  }
  if (s.hasSgpr && sgprs > 0) {
    if (s.sCap > 0 && sgprs > s.sCap) {
      byS = 0;
    } else if (s.sSimd > 0) {
      const asg = ceilStep(sgprs, s.sUnit);
      const wps = Math.min(Math.floor(s.maxW / s.simds), Math.floor(s.sSimd / asg));
      byS = Math.floor((wps * s.simds) / wpb);
    }
  }
  const byL = lds > 0 ? Math.min(byW, Math.floor(s.ldsMax / ceilStep(lds, s.ldsU))) : byW;
  const blk = Math.max(0, Math.min(byW, s.maxB, byR, byS, byL));
  const pct = (Math.min(s.maxW, blk * wpb) * 100) / s.maxW;
  let lim = 'MaxWarps';
  if (blk <= 0) {
    lim = 'OverLimit';
  } else if (blk < byW) {
    if (byL === blk) {
      lim = 'LDS';
    } else if (byR === blk) {
      lim = 'Regs';
    } else if (byS === blk) {
      lim = 'SGPR';
    } else {
      lim = 'MaxBlocks';
    }
  }
  return {pct, blk, limiter: lim};
}

/**
 * Escapes HTML special characters for safe DOM injection.
 * @param {string} raw
 * @return {string}
 */
function escHtml(raw) {
  return String(raw ?? '')
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;')
      .replace(/'/g, '&#39;');
}

/**
 * Syncs pass timing ordinal map from backend /api/metrics or /api/gpu-profile payload.
 * @param {?Object<string, number>} ordinals
 */
function syncPassOrdinals(ordinals) {
  if (ordinals && typeof ordinals === 'object') {
    passOrdinalMap = ordinals;
  }
}

/**
 * Resolves live pass timing from the current telemetry sample.
 * @param {string} passName
 * @return {?number}
 */
function getPassTimingMs(passName) {
  const latest = lastMetricsSnapshot && lastMetricsSnapshot.latest;
  if (!latest || !Array.isArray(latest.passTimingsMs)) {
    return null;
  }
  const ord = passOrdinalMap[passName];
  if (ord === undefined) {
    return null;
  }
  const v = latest.passTimingsMs[ord];
  return typeof v === 'number' && Number.isFinite(v) ? v : null;
}

/**
 * Formats a compile-config key-value map as a sorted comma-separated list.
 * @param {?Object<string, string>} obj
 * @return {string}
 */
function formatCompileMap(obj) {
  if (!obj || typeof obj !== 'object') {
    return '-';
  }
  const entries = Object.entries(obj).sort(([a], [b]) => a.localeCompare(b));
  return entries.length ?
      entries.map(([k, v]) => `${k}=${v}`).join(', ') : '-';
}

/**
 * Returns the latest compileConfig object from /api/shader-isa or /api/gpu-profile.
 * @return {?Object}
 */
function getLastCompileConfig() {
  return (lastIsaPayload && lastIsaPayload.compileConfig) ||
      (lastProfilePayload && lastProfilePayload.compileConfig) ||
      null;
}

/**
 * Renders effective BackendProfile, compile macros, and spec constants in the Hardware card.
 */
function renderCompileConfigSummary() {
  const el = document.getElementById('hw-compile-config');
  if (!el) {
    return;
  }
  const cfg = getLastCompileConfig();
  if (!cfg || !cfg.backendProfile || cfg.backendProfile === 'UNKNOWN') {
    el.textContent = 'CompileConfig: waiting for compute pipeline build...';
    return;
  }
  el.textContent =
      `BackendProfile=${cfg.backendProfile} | ` +
      `Macros[${formatCompileMap(cfg.compileMacros)}] | ` +
      `Spec[${formatCompileMap(cfg.specConstants)}]`;
}

/**
 * Renders the combined ISA, occupancy, local-memory, and baseline diff table.
 */
function renderIsaTable() {
  const tbody = document.getElementById('gpu-isa-tbody');
  const meta = document.getElementById('gpu-prof-meta');
  const archSel = document.getElementById('gpu-arch-select');
  renderCompileConfigSummary();
  if (!tbody) {
    return;
  }
  const reports = (lastIsaPayload && Array.isArray(lastIsaPayload.reports)) ?
      lastIsaPayload.reports : [];
  const liveArch = (lastIsaPayload && lastIsaPayload.archProfile) || 'unmodeled';
  const selArch = archSel && archSel.value !== 'auto' ? archSel.value : liveArch;
  if (meta) {
    const gpu = (lastIsaPayload && lastIsaPayload.gpuName) || 'unknown';
    const tool = (lastProfilePayload && lastProfilePayload.recommendedTool) || '';
    const cfg = getLastCompileConfig();
    const profPart = cfg && cfg.backendProfile ? ` | profile=${cfg.backendProfile}` : '';
    meta.textContent = `${gpu} | active=${liveArch} | what-if=${selArch}${profPart}` +
        (tool ? ` | ${tool}` : '');
  }
  if (!reports.length) {
    tbody.innerHTML = '<tr><td colspan="9" class="muted">No driver ISA reports captured yet (enter world).</td></tr>';
    return;
  }

  const rowsHtml = [];
  for (const r of reports) {
    const a = r.analysis || {};
    const occ = selArch === liveArch && a.modeled === false ?
        {pct: null, blk: 0, limiter: 'Unmodeled'} :
        computeWhatIfOccupancy(
            selArch, a.workgroupThreads || 64, r.subgroupSize || 0,
            a.vgprs || 0, a.sgprs || 0, a.sharedMemoryBytes || 0);
    const ms = getPassTimingMs(r.passName);
    const msStr = ms !== null ? ms.toFixed(3) :
        (r.passName === 'RASTER_LARRABEE_CUTOUT' ? 'in RASTER' :
        (r.passName === 'HIZ_BUILD_PASS_B' ? 'in HIZ' : '-'));
    const base = pinnedBaseline && pinnedBaseline.passes[r.passName];
    let deltaHtml = '';
    if (base) {
      const dv = (a.vgprs || 0) - base.vgprs;
      const dStr = dv === 0 ? '0r' : `${dv > 0 ? '+' : ''}${dv}r`;
      const dm = ms !== null && base.ms !== null ? ms - base.ms : null;
      const mStr = dm !== null ? ` ${dm > 0 ? '+' : ''}${dm.toFixed(2)}ms` : '';
      const cls = dv > 0 ? 'delta-bad' : (dv < 0 ? 'delta-good' : 'muted');
      deltaHtml = ` <span class="${cls}">(${dStr}${mStr})</span>`;
    }
    const lmem = a.localMemoryBytes || 0;
    const spill = a.explicitSpillBytes || 0;
    const spillCnt = a.spillInstructionCount || 0;
    const isFail = Boolean(a.spillViolation || a.localMemoryRegression || a.sgprViolation);
    const lmemClass = isFail ? 'status-err' : (lmem + spill > 0 ? 'badge-warn-txt' : '');
    const sgprStr = a.sgprs > 0 ? String(a.sgprs) : '-';
    const occCell = occ.pct === null ?
        'N/A (unmodeled)' : `${occ.pct.toFixed(1)}% (${occ.blk}b, ${occ.limiter})`;
    const statusStr = spillCnt > 0 ? `SPILL(${spillCnt}i)` :
        (a.spillViolation ? 'SPILL_FAIL' :
        (a.localMemoryRegression ? 'LMEM_REGR' :
        (a.sgprViolation ? 'SGPR_CAP' :
        (lmem + spill > 0 ? `scratch<=${a.localMemoryBaselineBytes}B` : 'OK'))));

    rowsHtml.push(
        `<tr class="isa-row" data-pass="${escHtml(r.passName)}">` +
        `<td><code>${escHtml(r.passName)}</code></td>` +
        `<td class="num">${msStr}${deltaHtml}</td>` +
        `<td class="num">${a.workgroupThreads || '-'}</td>` +
        `<td class="num">${a.vgprs || 0}</td>` +
        `<td class="num">${sgprStr}</td>` +
        `<td class="num">${a.sharedMemoryBytes || 0}</td>` +
        `<td class="num ${lmemClass}">${lmem} / ${spill}</td>` +
        `<td>${occCell}</td>` +
        `<td>${escHtml(statusStr)}</td></tr>`);

    if (expandedPassName === r.passName) {
      const statsTxt = (r.statistics || [])
          .map((s) => `${s.name}=${s.value}`).join(', ');
      const irText = (r.internalRepresentations || [])
          .map((ir) => `--- ${ir.name} ---\n${ir.isText ? ir.text : `<binary ${ir.byteLength}B>`}`)
          .join('\n');
      rowsHtml.push(
          `<tr class="isa-detail-row"><td colspan="9">` +
          `<pre class="console-out">${escHtml(statsTxt)}\n\n${escHtml(irText.slice(0, 6000))}</pre>` +
          `</td></tr>`);
    }
  }
  tbody.innerHTML = rowsHtml.join('');
}

/**
 * Renders dynamic PMU triage risk signals & top hot pass counters.
 */
function renderPmuSignals() {
  const wrap = document.getElementById('gpu-pmu-signals');
  if (!wrap) {
    return;
  }
  const signals = (lastProfilePayload && Array.isArray(lastProfilePayload.signals)) ?
      lastProfilePayload.signals : [];
  const hot = (lastProfilePayload && Array.isArray(lastProfilePayload.topHotPasses)) ?
      lastProfilePayload.topHotPasses : [];
  const hotHtml = hot.map((h) => {
    const occTxt = typeof h.occupancyPct === 'number' ?
        `${Number(h.occupancyPct).toFixed(1)}% ${escHtml(h.limiter)}` :
        escHtml(h.limiter || 'unmodeled');
    return `<div class="pmu-hot"><strong>Hot: ${escHtml(h.passName)}</strong> ` +
        `(${Number(h.gpuMs).toFixed(3)} ms, VGPR=${h.vgprs}, ${occTxt}) ` +
        `<span class="muted">Counters: ${escHtml((h.recommendedCounters || []).join(', '))}</span></div>`;
  }).join('');
  const sigHtml = signals.map((s) => {
    const tone = s.severity === 'CRIT' ? 'badge-err' :
        (s.severity === 'WARN' ? 'badge-warn' : 'badge');
    return `<div class="pmu-card">` +
        `<div class="pmu-card-head"><span class="badge ${tone}">${escHtml(s.severity)}</span>` +
        `<strong>${escHtml(s.category)}</strong><code class="muted">${escHtml(s.targetPass)}</code></div>` +
        `<div class="pmu-summary">${escHtml(s.summary)}</div>` +
        `<div class="pmu-val">${escHtml(s.measuredValue)}</div>` +
        `<div class="pmu-ctrs muted">${escHtml((s.pmuCounters || []).join(', '))}</div></div>`;
  }).join('');
  wrap.innerHTML = (hotHtml ? `<div class="pmu-hot-list">${hotHtml}</div>` : '') +
      `<div class="pmu-grid">${sigHtml || '<span class="muted">Waiting for frame data...</span>'}</div>`;
}

/**
 * Fetches /api/shader-isa and /api/gpu-profile from the Web Inspector server.
 * @return {!Promise<void>}
 */
async function refreshGpuProfiler() {
  try {
    const [isaRes, profRes] = await Promise.all([
      fetch('/api/shader-isa'),
      fetch('/api/gpu-profile'),
    ]);
    if (profRes.ok) {
      lastProfilePayload = await profRes.json();
      syncPassOrdinals(lastProfilePayload.passOrdinals);
      syncArchProfiles(lastProfilePayload.archProfiles);
    }
    if (isaRes.ok) {
      lastIsaPayload = await isaRes.json();
    }
    renderIsaTable();
    renderPmuSignals();
  } catch (err) {
    // Preserve previous panel state on transient disconnect.
  }
}

/**
 * Pins the current pass timings and VGPR counts as an A/B baseline.
 */
function pinCurrentBaseline() {
  const statusEl = document.getElementById('gpu-baseline-status');
  const reports = (lastIsaPayload && Array.isArray(lastIsaPayload.reports)) ?
      lastIsaPayload.reports : [];
  if (!reports.length) {
    if (statusEl) {
      statusEl.textContent = 'No ISA data to pin';
    }
    return;
  }
  const passes = {};
  for (const r of reports) {
    passes[r.passName] = {
      vgprs: (r.analysis && r.analysis.vgprs) || 0,
      ms: getPassTimingMs(r.passName),
    };
  }
  pinnedBaseline = {pinnedAt: new Date().toLocaleTimeString(), passes};
  if (statusEl) {
    statusEl.textContent = `Pinned @ ${pinnedBaseline.pinnedAt}`;
  }
  renderIsaTable();
}

/**
 * Updates profiler display when a new /api/metrics snapshot arrives.
 * @param {!Object} metricsPayload
 */
function updateGpuProfilerMetrics(metricsPayload) {
  lastMetricsSnapshot = metricsPayload;
  if (metricsPayload && metricsPayload.passOrdinals) {
    syncPassOrdinals(metricsPayload.passOrdinals);
  }
  if (!lastIsaPayload) {
    refreshGpuProfiler();
    return;
  }
  renderIsaTable();
  fetch('/api/gpu-profile').then((r) => (r.ok ? r.json() : null)).then((d) => {
    if (d) {
      lastProfilePayload = d;
      syncPassOrdinals(d.passOrdinals);
      syncArchProfiles(d.archProfiles);
      renderPmuSignals();
    }
  }).catch(() => {});
}

/**
 * Initializes event handlers for the GPU Microarchitecture & PMU Triage card.
 */
function initGpuProfiler() {
  const refreshBtn = document.getElementById('gpu-refresh-isa-btn');
  if (refreshBtn) {
    refreshBtn.addEventListener('click', refreshGpuProfiler);
  }
  const archSel = document.getElementById('gpu-arch-select');
  if (archSel) {
    archSel.addEventListener('change', renderIsaTable);
  }
  const pinBtn = document.getElementById('gpu-pin-baseline-btn');
  if (pinBtn) {
    pinBtn.addEventListener('click', pinCurrentBaseline);
  }
  const exportBtn = document.getElementById('gpu-export-triage-btn');
  if (exportBtn) {
    exportBtn.addEventListener('click', () => {
      window.open('/api/gpu-profile?format=markdown', '_blank', 'noopener');
    });
  }
  const tbody = document.getElementById('gpu-isa-tbody');
  if (tbody) {
    tbody.addEventListener('click', (event) => {
      const row = event.target.closest('tr[data-pass]');
      if (!row) {
        return;
      }
      const p = row.getAttribute('data-pass') || '';
      expandedPassName = expandedPassName === p ? '' : p;
      renderIsaTable();
    });
  }
  refreshGpuProfiler();
}

export {
  escHtml,
  getLastCompileConfig,
  initGpuProfiler,
  refreshGpuProfiler,
  renderCompileConfigSummary,
  updateGpuProfilerMetrics,
};
