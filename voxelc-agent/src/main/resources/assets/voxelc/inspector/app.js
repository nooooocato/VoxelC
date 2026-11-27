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
  return `${value}${suffix}`;
}

/**
 * Renders the latest frame telemetry into the metrics list.
 * @param {!Object} payload
 */
function renderMetrics(payload) {
  const list = document.getElementById('metrics-list');
  const badge = document.getElementById('status-badge');
  if (!list || !badge) {
    return;
  }
  const latest = payload.latest;
  if (!latest) {
    badge.textContent = 'Idle';
    list.innerHTML = '<dt>Status</dt><dd>n/a</dd>';
    return;
  }
  badge.textContent = `${latest.viewMode} | #${latest.frameIndex}`;
  const rows = [
    ['Frame Interval', formatMetric(latest.frameIntervalMs, ' ms')],
    ['CPU Total', formatMetric(latest.cpuTotalMs, ' ms')],
    ['GPU Total', formatMetric(latest.gpuTotalMs, ' ms')],
    ['GPU Span', formatMetric(latest.gpuSpanMs, ' ms')],
    ['Unattributed GPU', formatMetric(latest.unattributedGpuMs, ' ms')],
    ['Resident Sections', formatMetric(latest.residentSections)],
    ['Min Active Tile Quads', formatMetric(latest.minActiveTileQuads)],
    ['Heaviest Tile ID', formatMetric(latest.heaviestTileId)],
  ];
  list.innerHTML = rows
      .map(([k, v]) => `<dt>${k}</dt><dd>${v}</dd>`)
      .join('');
}

/**
 * Loads initial configuration and binds form/action handlers.
 * @return {!Promise<void>}
 */
async function loadConfig() {
  const res = await fetch('/api/config');
  if (!res.ok) {
    return;
  }
  const data = await res.json();
  const select = document.getElementById('viewMode');
  if (select && Array.isArray(data.viewModes)) {
    select.innerHTML = data.viewModes
        .map((m) => `<option value="${m}">${m}</option>`)
        .join('');
    select.value = data.values.viewMode || 'OFF';
  }
  const frustum = document.getElementById('maxFrustumDistance');
  if (frustum) {
    frustum.value = data.values.maxFrustumDistance ?? 32;
  }
  const maxQuads = document.getElementById('maxSetupQuads');
  if (maxQuads) {
    maxQuads.value = data.values.maxSetupQuads ?? 2097152;
  }
  const hiz = document.getElementById('twoPhaseHiZEnabled');
  if (hiz) {
    hiz.checked = Boolean(data.values.twoPhaseHiZEnabled);
  }
}

/**
 * Polls /api/metrics once and updates the DOM.
 * @return {!Promise<void>}
 */
async function pollMetrics() {
  try {
    const res = await fetch('/api/metrics');
    if (res.ok) {
      renderMetrics(await res.json());
    }
  } catch (err) {
    const badge = document.getElementById('status-badge');
    if (badge) {
      badge.textContent = 'Disconnected';
    }
  }
}

/**
 * Initializes event listeners and periodic metric polling.
 */
function initInspector() {
  const form = document.getElementById('config-form');
  const statusEl = document.getElementById('action-status');
  if (form) {
    form.addEventListener('submit', async (event) => {
      event.preventDefault();
      const patch = {
        viewMode: document.getElementById('viewMode').value,
        maxFrustumDistance: Number(
            document.getElementById('maxFrustumDistance').value),
        maxSetupQuads: Number(document.getElementById('maxSetupQuads').value),
        twoPhaseHiZEnabled:
            document.getElementById('twoPhaseHiZEnabled').checked,
      };
      const res = await fetch('/api/config', {
        method: 'POST',
        headers: {'Content-Type': 'application/json'},
        body: JSON.stringify(patch),
      });
      if (statusEl) {
        statusEl.textContent = res.ok ? 'Config applied' : `Error ${res.status}`;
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
      if (statusEl) {
        statusEl.textContent = `${action}: ${res.status}`;
      }
    });
  }
  loadConfig();
  pollMetrics();
  setInterval(pollMetrics, 1000);
}

if (typeof document !== 'undefined') {
  initInspector();
}

export {formatMetric, initInspector, renderMetrics};
