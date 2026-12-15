import {drawTimelineChart, renderPassBreakdown} from './charts.js';
import {escHtml, initGpuProfiler, refreshGpuProfiler, renderCompileConfigSummary, updateGpuProfilerMetrics} from './gpu_profiler.js';
import {initDebugHarness} from './debug_harness.js';
import {initLodWorkbench} from './lod_workbench.js';

let pollTimerId = null;
let pollIntervalMs = 500;
let pollingPaused = false;
let formDirty = false;
let lastMetricsPayload = null;
let lastConfigPayload = null;

/**
 * Formats a nullable metric value, rendering null/undefined as 'n/a'.
 * @param {number|string|null|undefined} value
 * @param {string=} suffix
 * @return {string}
 */
function formatMetric(value, suffix = '') {
  if (value === null || value === undefined) {
    return 'n/a';
  }
  if (typeof value === 'number' && !Number.isFinite(value)) {
    return 'n/a';
  }
  return `${value}${suffix}`;
}

/**
 * Formats a fixed-precision number or returns 'n/a'.
 * @param {?number|undefined} value
 * @param {number} digits
 * @param {string=} suffix
 * @return {string}
 */
function formatFixed(value, digits, suffix = '') {
  if (typeof value !== 'number' || !Number.isFinite(value)) {
    return 'n/a';
  }
  return `${value.toFixed(digits)}${suffix}`;
}

/**
 * Formats a byte count into human-readable KiB/MiB/GiB.
 * @param {?number|undefined} bytes
 * @return {string}
 */
function formatBytes(bytes) {
  if (typeof bytes !== 'number' || !Number.isFinite(bytes) || bytes < 0) {
    return 'n/a';
  }
  if (bytes >= 1073741824) {
    return `${(bytes / 1073741824).toFixed(2)} GiB`;
  }
  if (bytes >= 1048576) {
    return `${(bytes / 1048576).toFixed(1)} MiB`;
  }
  if (bytes >= 1024) {
    return `${(bytes / 1024).toFixed(1)} KiB`;
  }
  return `${bytes} B`;
}

/**
 * Computes average and p95 frame interval over rolling history.
 * @param {!Array<!Object>} history
 * @return {{avgMs: ?number, p95Ms: ?number}}
 */
function computeFrameStats(history) {
  const vals = [];
  for (const s of history) {
    if (typeof s.frameIntervalMs === 'number' && s.frameIntervalMs > 0) {
      vals.push(s.frameIntervalMs);
    }
  }
  if (!vals.length) {
    return {avgMs: null, p95Ms: null};
  }
  vals.sort((a, b) => a - b);
  const sum = vals.reduce((acc, v) => acc + v, 0);
  const p95Idx = Math.min(vals.length - 1, Math.floor(vals.length * 0.95));
  return {avgMs: sum / vals.length, p95Ms: vals[p95Idx]};
}

/**
 * Sets textContent on an element by id if present.
 * @param {string} id
 * @param {string} text
 */
function setText(id, text) {
  const el = document.getElementById(id);
  if (el) {
    el.textContent = text;
  }
}

/**
 * Renders the KPI cards at the top of the dashboard.
 * @param {!Object} latest
 * @param {!Array<!Object>} history
 */
function renderKpis(latest, history) {
  const stats = computeFrameStats(history);
  const curFps = typeof latest.frameIntervalMs === 'number' &&
      latest.frameIntervalMs > 0 ? (1000 / latest.frameIntervalMs) : null;
  const avgFps = stats.avgMs ? (1000 / stats.avgMs) : null;
  const p95Fps = stats.p95Ms ? (1000 / stats.p95Ms) : null;

  setText('kpi-fps', curFps !== null ?
      `${curFps.toFixed(0)} fps` : 'n/a');
  setText('kpi-interval', avgFps !== null ?
      `Avg ${avgFps.toFixed(0)} | p95 ${p95Fps.toFixed(0)} fps` :
      `Interval: ${formatFixed(latest.frameIntervalMs, 2, ' ms')}`);

  setText('kpi-gpu', `${formatFixed(latest.gpuTotalMs, 2, ' ms')} / ` +
      `${formatFixed(latest.gpuSpanMs, 2, ' ms')}`);
  const timings = Array.isArray(latest.passTimingsMs) ? latest.passTimingsMs : null;
  const handMs = timings && typeof timings[18] === 'number' &&
      Number.isFinite(timings[18]) ? timings[18] : null;
  const handSuffix = handMs !== null ? ` | HandSub: ${handMs.toFixed(2)} ms` : '';
  setText('kpi-unattr',
      `Unattributed: ${formatFixed(latest.unattributedGpuMs, 2, ' ms')}${handSuffix}`);

  setText('kpi-cpu', formatFixed(latest.cpuTotalMs, 2, ' ms'));
  const pcieCopies = typeof latest.pcieCopyCount === 'number' ? latest.pcieCopyCount : 0;
  const pcieMbps = typeof latest.pcieUploadGbps === 'number' ?
      (latest.pcieUploadGbps * 1000).toFixed(1) : '0.0';
  setText('kpi-staging',
      `PCIe: ${formatBytes(latest.stagingUploadBytes)} | ${pcieCopies} cp | ${pcieMbps} MB/s`);

  setText('kpi-bw', formatFixed(latest.estimatedBandwidthGbps, 2, ' GB/s'));
  setText('kpi-viewport',
      `Viewport: ${latest.viewportWidth}x${latest.viewportHeight}`);

  setText('kpi-sections', formatMetric(latest.residentSections));
  setText('kpi-slotbound',
      `Slot Bound: ${formatMetric(latest.activeSectionSlotBound)}`);

  const dc = Array.isArray(latest.diagnosticCounters) ?
      latest.diagnosticCounters : null;
  const activeTiles = dc ? dc[6] : null;
  const setupOv = dc ? dc[0] : null;
  const tileOv = dc ? dc[10] : null;
  setText('kpi-tiles', formatMetric(activeTiles));
  setText('kpi-overflows',
      `Overflows: ${formatMetric(setupOv)} / ${formatMetric(tileOv)}`);
}

/**
 * Renders hardware snapshot capabilities and adaptive thresholds.
 * @param {?Object} hw
 * @param {?Object} latest
 */
function renderHardware(hw, latest) {
  const list = document.getElementById('hardware-list');
  const pills = document.getElementById('hw-features');
  const tier = document.getElementById('hw-tier-badge');
  if (!hw || !list) {
    return;
  }
  if (tier) {
    tier.textContent = hw.architectureTier || 'UNKNOWN';
  }
  if (pills) {
    const feats = [
      ['Int64 Buffer Atomics', hw.shaderBufferInt64Atomics],
      ['Int64 Shared Atomics', hw.shaderSharedInt64Atomics],
      ['Bindless Set=2', hw.bindlessTextures],
      ['Subgroup Size Ctrl', hw.subgroupSizeControl],
      ['Sampler Filter Minmax', hw.samplerFilterMinmax],
      ['Packed 4x8 DP4A', hw.hasPackedDp4a],
    ];
    pills.innerHTML = feats.map(([name, on]) =>
      `<span class="pill ${on ? 'pill-on' : 'pill-off'}">${name}</span>`
    ).join('');
  }
  renderCompileConfigSummary();
  let tileGridStr = 'n/a';
  if (latest && latest.viewportWidth > 0 && latest.viewportHeight > 0) {
    const tx = Math.ceil(latest.viewportWidth / 32);
    const ty = Math.ceil(latest.viewportHeight / 32);
    const aspect = (latest.viewportWidth / latest.viewportHeight).toFixed(2);
    tileGridStr = `${tx}x${ty} (${tx * ty} tiles, ${aspect}:1)`;
  }
  const rows = [
    ['GPU', formatMetric(hw.gpuName)],
    ['Vulkan API', formatMetric(hw.vulkanApiVersion)],
    ['Compute Units', formatMetric(hw.computeUnits)],
    ['Subgroup Size', formatMetric(hw.subgroupSize)],
    ['Dedicated VRAM', formatBytes(hw.dedicatedVramBytes)],
    ['Max Shared Mem', formatBytes(hw.maxSharedMemoryBytes)],
    ['Viewport Tile Grid', tileGridStr],
    ['Heavy Tile Chunk (Dynamic)', `${formatMetric(hw.heavyTileChunkQuads)} quads`],
    ['Micro Quad Threshold', `${formatMetric(hw.microMaxPixels)} px`],
    ['Micro Cutout Threshold', `${formatMetric(hw.microCutoutMaxPixels)} px`],
    ['Raster / Translucent Batch',
        `${formatMetric(hw.rasterBatchSize)} / ${formatMetric(hw.translucentBatchSize)}`],
  ];
  list.innerHTML = rows
      .map(([k, v]) => `<dt>${escHtml(k)}</dt><dd>${escHtml(v)}</dd>`)
      .join('');
}

/**
 * Renders the latest frame telemetry into the metrics list, KPIs, and charts.
 * @param {!Object} payload
 */
function renderMetrics(payload) {
  lastMetricsPayload = payload;
  const list = document.getElementById('metrics-list');
  const badge = document.getElementById('status-badge');
  const bBadge = document.getElementById('bottleneck-badge');
  const history = Array.isArray(payload.history) ? payload.history : [];

  drawTimelineChart(document.getElementById('timeline-canvas'), history);
  renderHardware(payload.hardware, payload.latest);
  updateGpuProfilerMetrics(payload);

  if (!list || !badge) {
    return;
  }
  const latest = payload.latest;
  if (!latest) {
    badge.textContent = 'Idle';
    badge.className = 'badge badge-muted';
    setText('raster-avail-label', 'Idle');
    list.innerHTML = '<dt>Status</dt><dd>n/a</dd>';
    renderPassBreakdown(document.getElementById('pass-bars'),
        document.getElementById('pass-total-label'), null);
    return;
  }

  if (latest.viewMode === 'OFF') {
    setText('raster-avail-label', 'Idle');
  } else {
    const availOk = Boolean(latest.rasterCountersAvailable);
    setText('raster-avail-label',
        availOk ? 'Raster Counters: OK' : 'Raster Counters: Unavailable');
  }

  badge.textContent = `${latest.viewMode} | #${latest.frameIndex}`;
  badge.className = latest.viewMode === 'OFF' ?
      'badge badge-muted' : 'badge';

  if (bBadge) {
    const bn = latest.bottleneck || 'n/a';
    bBadge.textContent = `Bottleneck: ${bn}`;
    bBadge.className = bn === 'BALANCED' ? 'badge' :
        (bn === 'n/a' ? 'badge badge-muted' : 'badge badge-warn');
  }

  renderKpis(latest, history);
  renderPassBreakdown(
      document.getElementById('pass-bars'),
      document.getElementById('pass-total-label'),
      latest);

  const dc = Array.isArray(latest.diagnosticCounters) ?
      latest.diagnosticCounters : null;
  const visSec = dc ? dc[1] : null;
  const culledSec = dc ? dc[2] : null;
  const rasterQuads = dc ? dc[4] : null;
  const maxTileQuads = dc ? dc[5] : null;
  const activeTiles = dc ? dc[6] : null;
  const totalTileQuads = dc ? dc[7] : null;
  const hizCulled = dc ? dc[8] : null;
  const hizResurrect = dc ? dc[9] : null;
  const microQuads = dc ? dc[11] : null;
  const splitTiles = dc ? dc[12] : null;
  const cutoutHits = dc ? dc[13] : null;
  const earlyZPruned = dc ? dc[14] : null;

  const avgTile = activeTiles && totalTileQuads !== null ?
      (totalTileQuads / activeTiles).toFixed(1) : null;
  const acceptRate = latest.subblockSlotsTested > 0 &&
      latest.subblockSlotsAccepted !== null ?
      `${((latest.subblockSlotsAccepted * 100) /
          latest.subblockSlotsTested).toFixed(1)}%` : null;

  const rows = [
    ['Visible / Frustum Culled Sec',
        `${formatMetric(visSec)} / ${formatMetric(culledSec)}`],
    ['Hi-Z Culled / Resurrected',
        `${formatMetric(hizCulled)} / ${formatMetric(hizResurrect)}`],
    ['Raster Quads', formatMetric(rasterQuads)],
    ['Dynamic / Hand Quads',
        `${formatMetric(latest.dynamicQuadCount)} / ${formatMetric(latest.handQuadCount)}`],
    ['Micro-Rasterized Quads', formatMetric(microQuads)],
    ['Split Heavy Tiles', formatMetric(splitTiles)],
    ['Cutout Alpha-Mask Hits', formatMetric(cutoutHits)],
    ['Subblock Early-Z Pruned', formatMetric(earlyZPruned)],
    ['Tile Quads (Avg / Max / Min)',
        `${formatMetric(avgTile)} / ${formatMetric(maxTileQuads)} / ` +
        `${formatMetric(latest.minActiveTileQuads)}`],
    ['Heaviest Tile ID', formatMetric(latest.heaviestTileId)],
    ['Subblock Accept Rate', formatMetric(acceptRate)],
    ['LDS Depth Writes (SoA)', formatMetric(latest.rasterSharedAtomics)],
  ];
  list.innerHTML = rows
      .map(([k, v]) => `<dt>${escHtml(k)}</dt><dd>${escHtml(v)}</dd>`)
      .join('');
}

const NUMERIC_FIELDS = [
  {id: 'horizonMaxDistance', isInt: true},
  {id: 'qualityErrorPx', isInt: false},
  {id: 'maxFrustumDistance', isInt: true},
  {id: 'outOfFrustumRetentionDistance', isInt: true},
  {id: 'maxUploadsPerFrame', isInt: true},
  {id: 'maxSetupQuads', isInt: true},
  {id: 'nearEpsilon', isInt: false},
  {id: 'bobMargin', isInt: false},
];

const LOD_PRESET_KNOBS = {
  0: {horizonMaxDistance: 128, qualityErrorPx: 2.0, vegetationQuality: 0},
  1: {horizonMaxDistance: 256, qualityErrorPx: 1.5, vegetationQuality: 1},
  2: {horizonMaxDistance: 1024, qualityErrorPx: 1.25, vegetationQuality: 2},
  3: {horizonMaxDistance: 2048, qualityErrorPx: 1.0, vegetationQuality: 2},
};

/**
 * Formats a schema bound descriptor into a compact range label.
 * @param {?Object} bound
 * @return {string}
 */
function formatBoundHint(bound) {
  if (!bound) {
    return '';
  }
  const hasMinEx = typeof bound.minExclusive === 'number';
  const lo = hasMinEx ? `(${bound.minExclusive}` : `[${bound.min}`;
  const hi = typeof bound.max === 'number' ? `${bound.max}]` : '∞)';
  return `${lo}, ${hi}`;
}

/**
 * Parses and validates a single numeric input against /api/config bounds.
 * @param {string} id
 * @param {string} rawValue
 * @param {boolean} isInt
 * @param {?Object} bound
 * @return {{ok: boolean, value: ?number, error: ?string}}
 */
function parseNumericField(id, rawValue, isInt, bound) {
  const trimmed = String(rawValue ?? '').trim();
  if (!trimmed) {
    return {ok: false, value: null, error: `${id} is empty`};
  }
  const num = Number(trimmed);
  if (!Number.isFinite(num)) {
    return {ok: false, value: null, error: `${id} must be a valid number`};
  }
  if (isInt && !Number.isInteger(num)) {
    return {ok: false, value: null, error: `${id} must be an integer`};
  }
  if (bound) {
    if (typeof bound.minExclusive === 'number' && num <= bound.minExclusive) {
      return {
        ok: false,
        value: null,
        error: `${id} must be > ${bound.minExclusive} (got ${num})`,
      };
    }
    if (typeof bound.min === 'number' && num < bound.min) {
      return {
        ok: false,
        value: null,
        error: `${id} must be >= ${bound.min} (got ${num})`,
      };
    }
    if (typeof bound.max === 'number' && num > bound.max) {
      return {
        ok: false,
        value: null,
        error: `${id} must be <= ${bound.max} (got ${num})`,
      };
    }
  }
  return {ok: true, value: num, error: null};
}

/**
 * Sets action-status message and optional tone class.
 * @param {string} text
 * @param {string=} tone 'ok' | 'err' | ''
 */
function setActionStatus(text, tone = '') {
  const el = document.getElementById('action-status');
  if (!el) {
    return;
  }
  el.textContent = text;
  el.className = tone === 'ok' ? 'muted status-ok' :
      (tone === 'err' ? 'muted status-err' : 'muted');
}

/**
 * Populates runtime config inputs from GET /api/config.
 * Skips overwriting controls while the user has unsaved edits or active focus.
 * @param {boolean=} force
 * @return {!Promise<void>}
 */
async function loadConfig(force = false) {
  if (!force && formDirty) {
    return;
  }
  const res = await fetch('/api/config');
  if (!res.ok) {
    return;
  }
  const data = await res.json();
  lastConfigPayload = data;
  const values = data.values || {};
  const defaults = data.defaults || {};
  const bounds = data.bounds || {};
  const activeEl = document.activeElement;

  const select = document.getElementById('viewMode');
  if (select && Array.isArray(data.viewModes)) {
    if (select.options.length !== data.viewModes.length) {
      select.innerHTML = data.viewModes
          .map((m) => `<option value="${escHtml(m)}">${escHtml(m)}</option>`)
          .join('');
    }
    if (force || activeEl !== select) {
      select.value = values.viewMode || 'OFF';
    }
  }

  const presetSel = document.getElementById('lodPreset');
  if (presetSel && Array.isArray(data.lodPresets)) {
    if (presetSel.options.length !== data.lodPresets.length) {
      presetSel.innerHTML = data.lodPresets
          .map((p, idx) => `<option value="${idx}">${escHtml(p)}</option>`)
          .join('');
    }
    if ((force || activeEl !== presetSel) && values.lodPreset !== undefined) {
      presetSel.value = String(values.lodPreset);
    }
  }

  const vegSel = document.getElementById('vegetationQuality');
  if (vegSel && (force || activeEl !== vegSel) && values.vegetationQuality !== undefined) {
    vegSel.value = String(values.vegetationQuality);
  }

  const boolIds = [
    'twoPhaseHiZEnabled',
    'suppressVanillaFullBlocks',
    'detailedF3Mode',
    'cutoutLodEnabled',
  ];
  for (const id of boolIds) {
    const el = document.getElementById(id);
    if (el && (force || activeEl !== el)) {
      el.checked = Boolean(values[id]);
    }
  }

  for (const {id} of NUMERIC_FIELDS) {
    const el = document.getElementById(id);
    const hint = document.querySelector(`[data-hint-for="${id}"]`);
    if (hint && bounds[id]) {
      hint.textContent = formatBoundHint(bounds[id]);
    }
    if (el) {
      if (defaults[id] !== undefined) {
        el.placeholder = `default: ${defaults[id]}`;
      }
      if (values[id] !== undefined && (force || activeEl !== el)) {
        el.value = String(values[id]);
        el.classList.remove('input-invalid');
      }
    }
  }

  setText('startup-config-meta',
      `Startup-only: quadArenaCapacitySlots=${formatMetric(
          values.quadArenaCapacitySlots)} | ` +
      `maxResidentSections=${formatMetric(values.maxResidentSections)}`);
}

/**
 * Polls /api/metrics and /api/config once and updates the DOM.
 * @return {!Promise<void>}
 */
async function pollMetrics() {
  if (pollingPaused) {
    return;
  }
  try {
    const res = await fetch('/api/metrics');
    if (res.ok) {
      const payload = await res.json();
      if (payload && payload.standaloneOffline) {
        pollingPaused = true;
        if (pollTimerId !== null) {
          clearInterval(pollTimerId);
          pollTimerId = null;
        }
        const badge = document.getElementById('status-badge');
        if (badge) {
          badge.textContent = 'Offline Workbench';
          badge.className = 'badge badge-warn';
        }
        return;
      }
      renderMetrics(payload);
    }
    await loadConfig(false);
  } catch (err) {
    const badge = document.getElementById('status-badge');
    if (badge) {
      badge.textContent = 'Disconnected';
      badge.className = 'badge badge-err';
    }
  }
}

/**
 * Restarts the periodic polling interval timer.
 */
function restartPollTimer() {
  if (pollTimerId !== null) {
    clearInterval(pollTimerId);
  }
  pollTimerId = setInterval(pollMetrics, pollIntervalMs);
}

/**
 * Triggers GET /api/inspect/crosshair and renders the report.
 * @return {!Promise<void>}
 */
async function runCrosshairInspect() {
  const out = document.getElementById('crosshair-output');
  if (out) {
    out.textContent = 'Inspecting crosshair target...';
  }
  try {
    const res = await fetch('/api/inspect/crosshair');
    const data = await res.json();
    if (out) {
      out.textContent = res.ok ?
          (data.report || '(empty report)') :
          `Error ${res.status}: ${data.message || ''}`;
    }
  } catch (err) {
    if (out) {
      out.textContent = `Inspect failed: ${err}`;
    }
  }
}

/**
 * Downloads the latest telemetry and config snapshot as a JSON file.
 */
function exportSnapshotJson() {
  const snapshot = {
    exportedAt: new Date().toISOString(),
    metrics: lastMetricsPayload,
    config: lastConfigPayload,
  };
  const blob = new Blob([JSON.stringify(snapshot, null, 2)],
      {type: 'application/json'});
  const url = URL.createObjectURL(blob);
  const link = document.createElement('a');
  link.href = url;
  link.download = `voxelc-inspector-${Date.now()}.json`;
  link.click();
  URL.revokeObjectURL(url);
}

/**
 * Initializes event listeners and periodic metric polling.
 */
function initInspector() {
  const form = document.getElementById('config-form');

  if (form) {
    const presetSel = document.getElementById('lodPreset');
    if (presetSel) {
      presetSel.addEventListener('change', () => {
        const knobs = LOD_PRESET_KNOBS[Number(presetSel.value)];
        if (knobs) {
          for (const [k, v] of Object.entries(knobs)) {
            const input = document.getElementById(k);
            if (input) { input.value = String(v); }
          }
        }
      });
    }
    form.addEventListener('input', (event) => {
      formDirty = true;
      if (event.target && event.target.classList) {
        event.target.classList.remove('input-invalid');
      }
      if (event.target && (event.target.id === 'horizonMaxDistance' || event.target.id === 'qualityErrorPx')) {
        if (presetSel) { presetSel.value = '4'; }
      }
    });
    form.addEventListener('change', (event) => {
      formDirty = true;
      if (event.target && event.target.id === 'vegetationQuality' && presetSel) {
        presetSel.value = '4';
      }
    });
    form.addEventListener('submit', async (event) => {
      event.preventDefault();
      const bounds = (lastConfigPayload && lastConfigPayload.bounds) || {};
      const patch = {
        viewMode: document.getElementById('viewMode').value,
        twoPhaseHiZEnabled:
            document.getElementById('twoPhaseHiZEnabled').checked,
        suppressVanillaFullBlocks:
            document.getElementById('suppressVanillaFullBlocks').checked,
        detailedF3Mode:
            document.getElementById('detailedF3Mode').checked,
        cutoutLodEnabled:
            document.getElementById('cutoutLodEnabled').checked,
      };
      const presetEl = document.getElementById('lodPreset');
      if (presetEl && presetEl.value !== '') {
        patch.lodPreset = Number(presetEl.value);
      }
      const vegEl = document.getElementById('vegetationQuality');
      if (vegEl && vegEl.value !== '') {
        patch.vegetationQuality = Number(vegEl.value);
      }
      const errors = [];
      for (const {id, isInt} of NUMERIC_FIELDS) {
        const el = document.getElementById(id);
        const parsed = parseNumericField(
            id, el ? el.value : '', isInt, bounds[id] || null);
        if (!parsed.ok) {
          if (el) {
            el.classList.add('input-invalid');
          }
          errors.push(parsed.error);
        } else {
          if (el) {
            el.classList.remove('input-invalid');
          }
          patch[id] = parsed.value;
        }
      }
      if (errors.length > 0) {
        setActionStatus(errors[0], 'err');
        return;
      }
      const res = await fetch('/api/config', {
        method: 'POST',
        headers: {'Content-Type': 'application/json'},
        body: JSON.stringify(patch),
      });
      if (res.ok) {
        formDirty = false;
        setActionStatus('Config applied', 'ok');
        await loadConfig(true);
      } else {
        const err = await res.json().catch(() => ({}));
        setActionStatus(`Error ${res.status}: ${err.message || ''}`, 'err');
      }
    });
  }

  for (const btn of document.querySelectorAll('button[data-reset-field]')) {
    btn.addEventListener('click', () => {
      const fieldId = btn.getAttribute('data-reset-field');
      const defaults = (lastConfigPayload && lastConfigPayload.defaults) || {};
      const el = fieldId ? document.getElementById(fieldId) : null;
      if (el && fieldId && defaults[fieldId] !== undefined) {
        el.value = String(defaults[fieldId]);
        el.classList.remove('input-invalid');
        formDirty = true;
        setActionStatus(`Reset ${fieldId} to ${defaults[fieldId]} (click Apply)`, '');
      }
    });
  }

  for (const btn of document.querySelectorAll('button[data-action]')) {
    btn.addEventListener('click', async () => {
      const action = btn.getAttribute('data-action');
      const res = await fetch('/api/actions', {
        method: 'POST',
        headers: {'Content-Type': 'application/json'},
        body: JSON.stringify({action}),
      });
      setActionStatus(
          res.ok ? `${action}: ok` : `${action}: failed (${res.status})`,
          res.ok ? 'ok' : 'err');
      if (action === 'resetDefaults' && res.ok) {
        formDirty = false;
        await loadConfig(true);
      }
      if (action === 'reloadShaders' && res.ok) {
        setTimeout(refreshGpuProfiler, 250);
      }
    });
  }

  const pollSelect = document.getElementById('poll-interval');
  if (pollSelect) {
    pollSelect.addEventListener('change', () => {
      pollIntervalMs = Math.max(100, Number(pollSelect.value) || 500);
      restartPollTimer();
    });
  }

  const toggleBtn = document.getElementById('toggle-poll-btn');
  if (toggleBtn) {
    toggleBtn.addEventListener('click', () => {
      pollingPaused = !pollingPaused;
      toggleBtn.textContent = pollingPaused ? 'Resume' : 'Pause';
      if (!pollingPaused) {
        pollMetrics();
      }
    });
  }

  const exportBtn = document.getElementById('export-json-btn');
  if (exportBtn) {
    exportBtn.addEventListener('click', exportSnapshotJson);
  }

  const isaBtn = document.getElementById('export-isa-btn');
  if (isaBtn) {
    isaBtn.addEventListener('click', () => {
      window.open('/api/shader-isa?format=text', '_blank', 'noopener');
    });
  }

  const inspectBtn = document.getElementById('inspect-crosshair-btn');
  if (inspectBtn) {
    inspectBtn.addEventListener('click', runCrosshairInspect);
  }

  const copyBtn = document.getElementById('copy-crosshair-btn');
  if (copyBtn) {
    copyBtn.addEventListener('click', async () => {
      const out = document.getElementById('crosshair-output');
      if (out && navigator.clipboard) {
        await navigator.clipboard.writeText(out.textContent || '');
        setActionStatus('Crosshair report copied', 'ok');
      }
    });
  }

  initGpuProfiler();
  initDebugHarness();
  initLodWorkbench();
  loadConfig();
  pollMetrics();
  restartPollTimer();
}

if (typeof document !== 'undefined') {
  initInspector();
}

export {formatMetric, initInspector, renderMetrics};
