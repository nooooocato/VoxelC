const ARCH_SPECS = {
  sm_61: {wave: 32, maxW: 64, maxB: 32, regF: 65536, subP: 4, rUnit: 256, ldsMax: 98304, ldsU: 256, amd: false},
  sm_75: {wave: 32, maxW: 32, maxB: 16, regF: 65536, subP: 4, rUnit: 256, ldsMax: 65536, ldsU: 256, amd: false},
  sm_86: {wave: 32, maxW: 48, maxB: 16, regF: 65536, subP: 4, rUnit: 256, ldsMax: 102400, ldsU: 128, amd: false},
  sm_89: {wave: 32, maxW: 48, maxB: 24, regF: 65536, subP: 4, rUnit: 256, ldsMax: 102400, ldsU: 128, amd: false},
  gfx1030: {wave: 32, maxW: 32, maxB: 16, vSimd: 1024, vUnit: 8, simds: 2, ldsMax: 65536, ldsU: 256, amd: true, sSimd: 0, sCap: 106},
  gfx1100: {wave: 32, maxW: 32, maxB: 16, vSimd: 1536, vUnit: 24, simds: 2, ldsMax: 65536, ldsU: 512, amd: true, sSimd: 0, sCap: 106},
  gfx900: {wave: 64, maxW: 40, maxB: 16, vSimd: 256, vUnit: 4, simds: 4, ldsMax: 65536, ldsU: 256, amd: true, sSimd: 800, sUnit: 16, sCap: 102},
};

const PASS_ORDINAL_MAP = {
  CLEAR: 0,
  QUAD_SETUP: 1,
  TILE_PREFIX_SUM: 2,
  TILE_SCATTER: 3,
  RASTER_LARRABEE: 4,
  HIZ_BUILD: 5,
  BLIT_VOXEL: 7,
  BLIT_GENERAL: 8,
  RASTER_TRANSLUCENT: 9,
  DEBUG_BLIT: 11,
  QUAD_SETUP_DYNAMIC: 13,
  QUAD_SETUP_GENERAL: 15,
  ENV_SKY_CLOUDS: 17,
};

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
 * Computes client-side occupancy what-if for any selected GPU architecture.
 * @param {string} archId
 * @param {number} wg
 * @param {number} vgprs
 * @param {number} sgprs
 * @param {number} lds
 * @return {{pct: number, blk: number, limiter: string}}
 */
function computeWhatIfOccupancy(archId, wg, vgprs, sgprs, lds) {
  const s = ARCH_SPECS[archId] || ARCH_SPECS.sm_61;
  if (wg <= 0) {
    return {pct: 0, blk: 0, limiter: 'Invalid'};
  }
  const wpb = Math.ceil(wg / s.wave);
  const byW = Math.floor(s.maxW / wpb);
  let byR = byW;
  let byS = byW;
  if (vgprs > 0) {
    if (!s.amd) {
      const rpw = ceilStep(vgprs * s.wave, s.rUnit);
      const wps = Math.floor((s.regF / s.subP) / rpw);
      byR = Math.floor(Math.min(s.maxW, wps * s.subP) / wpb);
    } else {
      const av = ceilStep(vgprs, s.vUnit);
      const wps = Math.min(Math.floor(s.maxW / s.simds), Math.floor(s.vSimd / av));
      byR = Math.floor((wps * s.simds) / wpb);
    }
  }
  if (s.amd && sgprs > 0) {
    if (sgprs > s.sCap) {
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
      .replace(/>/g, '&gt;');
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
  const ord = PASS_ORDINAL_MAP[passName];
  if (ord === undefined) {
    return null;
  }
  const v = latest.passTimingsMs[ord];
  return typeof v === 'number' && Number.isFinite(v) ? v : null;
}

/**
 * Renders the combined ISA, occupancy, local-memory, and baseline diff table.
 */
function renderIsaTable() {
  const tbody = document.getElementById('gpu-isa-tbody');
  const meta = document.getElementById('gpu-prof-meta');
  const archSel = document.getElementById('gpu-arch-select');
  if (!tbody) {
    return;
  }
  const reports = (lastIsaPayload && Array.isArray(lastIsaPayload.reports)) ?
      lastIsaPayload.reports : [];
  const liveArch = (lastIsaPayload && lastIsaPayload.archProfile) || 'sm_61';
  const selArch = archSel && archSel.value !== 'auto' ? archSel.value : liveArch;
  if (meta) {
    const gpu = (lastIsaPayload && lastIsaPayload.gpuName) || 'unknown';
    const tool = (lastProfilePayload && lastProfilePayload.recommendedTool) || '';
    meta.textContent = `${gpu} | active=${liveArch} | what-if=${selArch}` +
        (tool ? ` | ${tool}` : '');
  }
  if (!reports.length) {
    tbody.innerHTML = '<tr><td colspan="9" class="muted">No driver ISA reports captured yet (enter world).</td></tr>';
    return;
  }

  const rowsHtml = [];
  for (const r of reports) {
    const a = r.analysis || {};
    const occ = computeWhatIfOccupancy(
        selArch, a.workgroupThreads || 64, a.vgprs || 0, a.sgprs || 0, a.sharedMemoryBytes || 0);
    const ms = getPassTimingMs(r.passName);
    const msStr = ms !== null ? ms.toFixed(3) : '-';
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
    const lmemClass = (spill > 0 || a.localMemoryRegression) ? 'status-err' :
        (lmem > 0 ? 'badge-warn-txt' : '');
    const sgprStr = a.sgprs > 0 ? String(a.sgprs) : '-';
    const statusStr = spill > 0 ? 'SPILL' :
        (a.localMemoryRegression ? 'LMEM_REGR' :
        (a.sgprViolation ? 'SGPR_CAP' : (lmem > 0 ? `lmem<=${a.localMemoryBaselineBytes}B` : 'OK')));

    rowsHtml.push(
        `<tr class="isa-row" data-pass="${escHtml(r.passName)}">` +
        `<td><code>${escHtml(r.passName)}</code></td>` +
        `<td class="num">${msStr}${deltaHtml}</td>` +
        `<td class="num">${a.workgroupThreads || '-'}</td>` +
        `<td class="num">${a.vgprs || 0}</td>` +
        `<td class="num">${sgprStr}</td>` +
        `<td class="num">${a.sharedMemoryBytes || 0}</td>` +
        `<td class="num ${lmemClass}">${lmem} / ${spill}</td>` +
        `<td>${occ.pct.toFixed(1)}% (${occ.blk}b, ${occ.limiter})</td>` +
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
  const hotHtml = hot.map((h) =>
      `<div class="pmu-hot"><strong>Hot: ${escHtml(h.passName)}</strong> ` +
      `(${Number(h.gpuMs).toFixed(3)} ms, VGPR=${h.vgprs}, ${Number(h.occupancyPct).toFixed(1)}% ${escHtml(h.limiter)}) ` +
      `<span class="muted">Counters: ${escHtml((h.recommendedCounters || []).join(', '))}</span></div>`
  ).join('');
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
    if (isaRes.ok) {
      lastIsaPayload = await isaRes.json();
    }
    if (profRes.ok) {
      lastProfilePayload = await profRes.json();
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
  if (!lastIsaPayload) {
    refreshGpuProfiler();
    return;
  }
  renderIsaTable();
  fetch('/api/gpu-profile').then((r) => (r.ok ? r.json() : null)).then((d) => {
    if (d) {
      lastProfilePayload = d;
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

export {initGpuProfiler, refreshGpuProfiler, updateGpuProfilerMetrics};
