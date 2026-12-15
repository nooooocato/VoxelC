/**
 * Unified LOD Workbench UI supporting Live Minecraft mode (Freeze, FreeCam,
 * orthogonal Render Filter, 4-layer Column & Pixel X-Ray) and Standalone
 * Offline .vclod5 / pyramid_v5 Inspection mode using one shared frontend.
 */

const LOD_COLORS = {
  '-1': '#151b23',
  '0': '#7ec850',
  '1': '#4caf50',
  '2': '#2196f3',
  '3': '#ffb300',
  '4': '#9c27b0',
  'fine1m': '#1fe6ee',
};

const wbState = {
  liveAvailable: false,
  standaloneOffline: false,
  frozen: false,
  mapData: null,
  columnIndex: new Map(),
  selectedCol: null,
  highlightCol: null,
  zoom: 12,
  panX: 0,
  panY: 0,
  dragging: false,
  dragMoved: false,
  dragStartX: 0,
  dragStartY: 0,
  lastXrayTimestamp: 0,
};

/**
 * Reads a numeric input value by element ID with a safe default fallback.
 * @param {string} id
 * @param {number} fallback
 * @return {number}
 */
function readNumInput(id, fallback) {
  const el = document.getElementById(id);
  if (!el) {
    return fallback;
  }
  const n = Number(el.value);
  return Number.isFinite(n) ? n : fallback;
}

/**
 * Rebuilds the O(1) `(cx, cz)` hover lookup index from `wbState.mapData`.
 */
function rebuildColumnIndex() {
  wbState.columnIndex = new Map();
  const data = wbState.mapData;
  if (!data || !Array.isArray(data.columns)) {
    return;
  }
  for (const col of data.columns) {
    wbState.columnIndex.set(`${col.cx},${col.cz}`, col);
  }
}

/**
 * Fetches JSON from a relative workbench API endpoint without throwing on
 * network drop or non-JSON responses.
 * @param {string} url
 * @param {!Object=} optBody
 * @return {!Promise<!Object>}
 */
async function fetchWorkbenchJson(url, optBody = null) {
  const init = optBody === null ? {method: 'GET'} : {
    method: 'POST',
    headers: {'Content-Type': 'application/json'},
    body: JSON.stringify(optBody),
  };
  try {
    const res = await fetch(url, init);
    const text = await res.text();
    try {
      return {status: res.status, okHttp: res.ok, json: JSON.parse(text)};
    } catch {
      return {
        status: res.status,
        okHttp: res.ok,
        json: {ok: false, raw: text},
      };
    }
  } catch (err) {
    return {
      status: 0,
      okHttp: false,
      json: {ok: false, error: String(err)},
    };
  }
}

/**
 * Sets workbench status banner text cleanly.
 * @param {string} msg
 */
function setWbStatus(msg) {
  const el = document.getElementById('wb-status-msg');
  if (el) {
    el.textContent = msg;
  }
}

/**
 * Updates live vs standalone offline badge and control availability.
 * @return {!Promise<void>}
 */
async function detectWorkbenchMode() {
  const {json} = await fetchWorkbenchJson('/api/automation/status');
  wbState.standaloneOffline = Boolean(json && json.standaloneOffline);
  wbState.liveAvailable = Boolean(
      json && json.available && !wbState.standaloneOffline);

  const badge = document.getElementById('wb-mode-badge');
  if (badge) {
    badge.textContent = wbState.liveAvailable
      ? 'LIVE + OFFLINE'
      : 'OFFLINE WORKBENCH';
    badge.className = wbState.liveAvailable
      ? 'badge badge-ok'
      : 'badge badge-warn';
  }
  const cacheInput = document.getElementById('wb-cache-dir');
  if (cacheInput && !cacheInput.value && json && json.defaultCacheDir) {
    cacheInput.value = json.defaultCacheDir;
  }
  const card = document.getElementById('lod-workbench-card');
  if (card) {
    for (const el of card.querySelectorAll('.wb-live-only')) {
      el.disabled = !wbState.liveAvailable;
    }
  }
}

/**
 * Sends updated RenderDebugFilter checkboxes or preset to the host.
 * @param {string=} optPreset
 * @return {!Promise<void>}
 */
async function applyRenderFilter(optPreset = '') {
  if (!wbState.liveAvailable) {
    return;
  }
  let payload;
  if (optPreset === 'ALL') {
    payload = {reset: true};
  } else if (optPreset) {
    payload = {preset: optPreset};
  } else {
    let mask = 0;
    for (let i = 0; i <= 4; i++) {
      const cb = document.getElementById(`wb-lod-${i}`);
      if (cb && cb.checked) {
        mask |= (1 << i);
      }
    }
    const fineEl = document.getElementById('wb-sub-fine1m');
    const coarseEl = document.getElementById('wb-sub-2m');
    const s0El = document.getElementById('wb-sub-stream0');
    const s1El = document.getElementById('wb-sub-stream1');
    payload = {
      lodMask5: mask,
      allowLod1Fine1m: fineEl ? fineEl.checked : true,
      allowLod1Coarse2m: coarseEl ? coarseEl.checked : true,
      allowStream0Voxel: s0El ? s0El.checked : true,
      allowStream1General: s1El ? s1El.checked : true,
    };
  }
  const {json} = await fetchWorkbenchJson(
      '/api/control/render-filter', payload);
  syncFilterCheckboxes(json);
  const msg = json.ok
    ? `Filter: ${json.preset || json.lodMask5}`
    : (json.error || 'Filter error');
  setWbStatus(msg);
}

/**
 * Synchronizes Render Filter checkboxes to host response state.
 * @param {!Object} state
 */
function syncFilterCheckboxes(state) {
  if (!state || !state.ok) {
    return;
  }
  const mask = Number(state.lodMask5) || 0;
  for (let i = 0; i <= 4; i++) {
    const cb = document.getElementById(`wb-lod-${i}`);
    if (cb) {
      cb.checked = (mask & (1 << i)) !== 0;
    }
  }
  const pairs = [
    ['wb-sub-fine1m', 'allowLod1Fine1m'],
    ['wb-sub-2m', 'allowLod1Coarse2m'],
    ['wb-sub-stream0', 'allowStream0Voxel'],
    ['wb-sub-stream1', 'allowStream1General'],
  ];
  for (const [id, key] of pairs) {
    const el = document.getElementById(id);
    if (el && typeof state[key] === 'boolean') {
      el.checked = state[key];
    }
  }
}

/**
 * Toggles freeze + FreeCam or applies FreeCam pose telemetry.
 * @param {boolean} frozen
 * @param {boolean} withFreecam
 * @return {!Promise<void>}
 */
async function sendFreezeCommand(frozen, withFreecam) {
  if (!wbState.liveAvailable) {
    return;
  }
  const {json} = await fetchWorkbenchJson(
      '/api/control/freeze', {frozen, withFreecam});
  updateFreezeReadout(json);
  if (frozen) {
    await refreshLiveLodMap();
  }
}

/**
 * Teleports or returns FreeCam to origin.
 * @param {boolean} returnOrigin
 * @return {!Promise<void>}
 */
async function sendFreeCamPose(returnOrigin) {
  if (!wbState.liveAvailable) {
    return;
  }
  const payload = returnOrigin ? {returnToOrigin: true} : {
    enabled: true,
    x: readNumInput('wb-fc-x', 0),
    y: readNumInput('wb-fc-y', 96),
    z: readNumInput('wb-fc-z', 0),
    yaw: readNumInput('wb-fc-yaw', 0),
    pitch: readNumInput('wb-fc-pitch', 0),
    speed: readNumInput('wb-fc-speed', 24),
  };
  const {json} = await fetchWorkbenchJson('/api/control/freecam', payload);
  updateFreezeReadout(json);
}

/**
 * Updates FreeCam coordinate inputs and readout label from API JSON.
 * @param {!Object} data
 */
function updateFreezeReadout(data) {
  const el = document.getElementById('wb-freeze-readout');
  if (!data || !data.ok) {
    if (el && data && data.error) {
      el.textContent = data.error;
    }
    return;
  }
  if (typeof data.frozen === 'boolean') {
    wbState.frozen = data.frozen;
  }
  if (typeof data.x === 'number') {
    const setNum = (id, v) => {
      const inp = document.getElementById(id);
      if (inp && typeof v === 'number') {
        inp.value = v.toFixed(1);
      }
    };
    setNum('wb-fc-x', data.x);
    setNum('wb-fc-y', data.y);
    setNum('wb-fc-z', data.z);
    setNum('wb-fc-yaw', data.yaw);
    setNum('wb-fc-pitch', data.pitch);
    setNum('wb-fc-speed', data.speed);
  }
  if (el) {
    let mode = data.mode;
    if (!mode) {
      if (data.enabled) {
        mode = wbState.frozen ? 'FROZEN + FREECAM' : 'FREECAM ON';
      } else {
        mode = wbState.frozen ? 'FROZEN' : 'LIVE';
      }
    }
    el.textContent = `State: ${mode}`;
  }
}

/**
 * Fetches live `/api/inspect/lod-map` around camera or freeze origin.
 * @return {!Promise<void>}
 */
async function refreshLiveLodMap() {
  if (!wbState.liveAvailable) {
    return;
  }
  const rad = readNumInput('wb-map-radius', 24);
  const {json} = await fetchWorkbenchJson(`/api/inspect/lod-map?radius=${rad}`);
  if (json && json.ok) {
    wbState.mapData = json;
    wbState.mapData.mode = 'live';
    rebuildColumnIndex();
    drawLodMapCanvas();
    const count = Array.isArray(json.columns) ? json.columns.length : 0;
    setWbStatus(`Live LOD map loaded (${count} cols)`);
  } else {
    setWbStatus((json && json.error) || 'Failed to load live LOD map');
  }
}

/**
 * Executes an offline `/api/offline/*` command (`summary`, `audit`, `map`,
 * `page`).
 * @param {string} op
 * @return {!Promise<void>}
 */
async function runOfflineOp(op) {
  const cacheInput = document.getElementById('wb-cache-dir');
  const cacheDir = cacheInput ? cacheInput.value.trim() : '';
  const payload = cacheDir ? {cacheDir} : {};
  if (op === 'page') {
    payload.lod = readNumInput('wb-page-lod', 1);
    payload.px = readNumInput('wb-page-x', 0);
    payload.pz = readNumInput('wb-page-z', 0);
  }
  setWbStatus(`Running offline ${op}...`);
  const {json} = await fetchWorkbenchJson(`/api/offline/${op}`, payload);
  if (op === 'map' && json && json.ok) {
    wbState.mapData = json;
    wbState.mapData.mode = 'offline';
    rebuildColumnIndex();
    drawLodMapCanvas();
    const count = Array.isArray(json.columns) ? json.columns.length : 0;
    setWbStatus(`Offline map loaded (${count} cols)`);
    return;
  }
  const out = document.getElementById('wb-column-out');
  if (out) {
    out.textContent = JSON.stringify(json, null, 2);
  }
  const statusMsg = json && json.ok
    ? `Offline ${op} ok`
    : ((json && json.error) || `Offline ${op} failed`);
  setWbStatus(statusMsg);
}

/**
 * Inspects a clicked chunk column `(cx, cz)` via live or offline API.
 * @param {number} cx
 * @param {number} cz
 * @return {!Promise<void>}
 */
async function inspectColumnAt(cx, cz) {
  wbState.selectedCol = {cx, cz};
  drawLodMapCanvas();
  let res;
  const useOffline =
      (wbState.mapData && wbState.mapData.mode === 'offline') ||
      !wbState.liveAvailable;
  if (useOffline) {
    const cacheInput = document.getElementById('wb-cache-dir');
    const cacheDir = cacheInput ? cacheInput.value.trim() : '';
    const qs = cacheDir ? `&cacheDir=${encodeURIComponent(cacheDir)}` : '';
    res = await fetchWorkbenchJson(
        `/api/offline/column?cx=${cx}&cz=${cz}${qs}`);
  } else {
    res = await fetchWorkbenchJson(`/api/inspect/column?cx=${cx}&cz=${cz}`);
  }
  renderColumnDrawer(res.json);
}

/**
 * Runs live center pixel X-Ray and displays `lodContext` + SKY ray diagnosis.
 * @return {!Promise<void>}
 */
async function runCenterPixelXray() {
  if (!wbState.liveAvailable) {
    return;
  }
  setWbStatus('Capturing center pixel 4-layer X-Ray...');
  const {json} = await fetchWorkbenchJson('/api/inspect/pixel', {center: true});
  if (json && json.lodContext) {
    wbState.highlightCol = {cx: json.lodContext.cx, cz: json.lodContext.cz};
    drawLodMapCanvas();
  }
  renderColumnDrawer(json);
  const msg = json && json.ok
    ? 'Center Pixel X-Ray complete'
    : ((json && json.error) || 'X-Ray error');
  setWbStatus(msg);
}

/**
 * Resolves whether a column payload contains any `fine1m` section.
 * @param {!Object} ctx
 * @return {boolean}
 */
function hasFine1mFlag(ctx) {
  if (typeof ctx.fine1m === 'boolean') {
    return ctx.fine1m;
  }
  if (Array.isArray(ctx.verticalStack)) {
    return ctx.verticalStack.some(
        (r) => Boolean(r && (r.vramFine1m || r.ramFine1m)));
  }
  if (Array.isArray(ctx.sections)) {
    return ctx.sections.some((s) => Boolean(s && s.fine1m));
  }
  return false;
}

/**
 * Renders 4-layer column profile or pixel `lodContext` JSON summary cleanly.
 * @param {!Object} data
 */
function renderColumnDrawer(data) {
  const out = document.getElementById('wb-column-out');
  if (!out) {
    return;
  }
  if (!data || !data.ok) {
    out.textContent = JSON.stringify(data || {}, null, 2);
    return;
  }
  const ctx = data.lodContext || data;
  const lines = [];
  if (typeof ctx.cx === 'number') {
    const tile = ctx.leafTileState || 'n/a';
    const fine = hasFine1mFlag(ctx);
    lines.push(
        `Column (${ctx.cx}, ${ctx.cz}) | desired=L${ctx.desiredLod}` +
        ` actual=L${ctx.actualLod} | tile=${tile} | fine1m=${fine}`);
  }
  if (Array.isArray(ctx.quadtreePath) && ctx.quadtreePath.length) {
    const pathStr = ctx.quadtreePath
        .map((n) => `L${n.level}[${n.tx},${n.tz}:${n.state}]`)
        .join(' -> ');
    lines.push(`Quadtree: ${pathStr}`);
  }
  if (ctx.surfaceTopYByLod || ctx.waterTopYByLod) {
    const surf = JSON.stringify(ctx.surfaceTopYByLod || {});
    const water = JSON.stringify(ctx.waterTopYByLod || {});
    lines.push(`Elevations | surface=${surf} | water=${water}`);
  }
  if (ctx.skyRayDiagnosis) {
    const s = ctx.skyRayDiagnosis;
    lines.push(
        `SKY Ray Diagnosis: ${s.diagnosis}` +
        ` @ (${s.firstFailingCx}, ${s.firstFailingCz}) [${s.failingLayer}]`);
  }
  lines.push('');
  lines.push(JSON.stringify(data, null, 2));
  out.textContent = lines.join('\n');
}

/**
 * Draws interactive top-down 2D LOD / Quadtree / Anomaly map on `<canvas>`.
 */
function drawLodMapCanvas() {
  const canvas = document.getElementById('wb-map-canvas');
  if (!canvas) {
    return;
  }
  const ctx = canvas.getContext('2d');
  const w = canvas.width;
  const h = canvas.height;
  ctx.fillStyle = '#0d1117';
  ctx.fillRect(0, 0, w, h);

  const data = wbState.mapData;
  if (!data || !Array.isArray(data.columns) || !data.columns.length) {
    ctx.fillStyle = '#8b949e';
    ctx.font = '12px monospace';
    ctx.fillText(
        'Click "Load Live Map" or "Load Offline Map" to inspect chunks.',
        16, 28);
    return;
  }

  let centerCx = typeof data.centerCx === 'number' ? data.centerCx : null;
  let centerCz = typeof data.centerCz === 'number' ? data.centerCz : null;
  if (centerCx === null) {
    centerCx = Math.round(((data.minCx || 0) + (data.maxCx || 0)) * 0.5);
    centerCz = Math.round(((data.minCz || 0) + (data.maxCz || 0)) * 0.5);
  }
  const scale = wbState.zoom;
  const originScreenX = w * 0.5 + wbState.panX;
  const originScreenY = h * 0.5 + wbState.panY;

  for (const col of data.columns) {
    const sx = originScreenX + (col.cx - centerCx) * scale;
    const sy = originScreenY + (col.cz - centerCz) * scale;
    if (sx + scale < 0 || sy + scale < 0 || sx > w || sy > h) {
      continue;
    }
    const lod = typeof col.actualLod === 'number' ? col.actualLod : col.bestLod;
    let fill = LOD_COLORS[String(lod)] || LOD_COLORS['-1'];
    if (col.empty) {
      fill = LOD_COLORS['-1'];
    } else if (col.fine1m) {
      fill = LOD_COLORS.fine1m;
    }
    ctx.fillStyle = fill;
    ctx.fillRect(sx, sy, Math.max(1, scale - 1), Math.max(1, scale - 1));
    const strokeBox = Math.max(1, scale - 2);
    if (col.staleLod0 || col.strataBreak || col.waterStep) {
      ctx.strokeStyle = '#ff4d4f';
      ctx.lineWidth = 1.5;
      ctx.strokeRect(sx + 0.5, sy + 0.5, strokeBox, strokeBox);
    } else if (col.dirty) {
      ctx.strokeStyle = '#ffd666';
      ctx.lineWidth = 1;
      ctx.strokeRect(sx + 0.5, sy + 0.5, strokeBox, strokeBox);
    }
  }

  if (Array.isArray(data.tiles)) {
    ctx.strokeStyle = 'rgba(255,255,255,0.16)';
    ctx.lineWidth = 1;
    for (const t of data.tiles) {
      const span = 1 << t.level;
      const minX = (t.tx << t.level) - centerCx;
      const minZ = (t.tz << t.level) - centerCz;
      ctx.strokeRect(
          originScreenX + minX * scale,
          originScreenY + minZ * scale,
          span * scale,
          span * scale);
    }
  }

  if (Array.isArray(data.ringRadii)) {
    const rx = ((data.ringCenterX || 0) / 16 - centerCx) * scale +
        originScreenX;
    const rz = ((data.ringCenterZ || 0) / 16 - centerCz) * scale +
        originScreenY;
    ctx.strokeStyle = 'rgba(255,255,255,0.45)';
    ctx.setLineDash([4, 4]);
    for (const rBlocks of data.ringRadii) {
      if (rBlocks > 0) {
        ctx.beginPath();
        ctx.arc(rx, rz, (rBlocks / 16) * scale, 0, Math.PI * 2);
        ctx.stroke();
      }
    }
    ctx.setLineDash([]);
  }

  const drawMarker = (col, stroke) => {
    if (!col) {
      return;
    }
    const sx = originScreenX + (col.cx - centerCx) * scale;
    const sy = originScreenY + (col.cz - centerCz) * scale;
    ctx.strokeStyle = stroke;
    ctx.lineWidth = 2;
    ctx.strokeRect(sx - 1, sy - 1, scale + 2, scale + 2);
  };
  drawMarker(wbState.highlightCol, '#ffeb3b');
  drawMarker(wbState.selectedCol, '#ffffff');
}

/**
 * Converts canvas mouse event coordinates to chunk `(cx, cz)`.
 * @param {!MouseEvent} ev
 * @return {?{cx: number, cz: number}}
 */
function canvasEventToChunk(ev) {
  const canvas = document.getElementById('wb-map-canvas');
  const data = wbState.mapData;
  if (!canvas || !data) {
    return null;
  }
  const rect = canvas.getBoundingClientRect();
  const px = (ev.clientX - rect.left) * (canvas.width / rect.width);
  const py = (ev.clientY - rect.top) * (canvas.height / rect.height);
  const centerCx = typeof data.centerCx === 'number'
    ? data.centerCx
    : Math.round(((data.minCx || 0) + (data.maxCx || 0)) * 0.5);
  const centerCz = typeof data.centerCz === 'number'
    ? data.centerCz
    : Math.round(((data.minCz || 0) + (data.maxCz || 0)) * 0.5);
  const cx = Math.floor(
      centerCx + (px - canvas.width * 0.5 - wbState.panX) / wbState.zoom);
  const cz = Math.floor(
      centerCz + (py - canvas.height * 0.5 - wbState.panY) / wbState.zoom);
  return {cx, cz};
}

/**
 * Polls `/api/inspect/xray-latest` in live mode to auto-highlight `[` X-Rays.
 * @return {!Promise<void>}
 */
async function pollCrosshairXrayBroadcast() {
  if (!wbState.liveAvailable) {
    return;
  }
  const {okHttp, json} = await fetchWorkbenchJson('/api/inspect/xray-latest');
  const isFresh = okHttp && json && json.ok && json.hasLatest &&
      json.timestampMs > wbState.lastXrayTimestamp;
  if (isFresh) {
    wbState.lastXrayTimestamp = json.timestampMs;
    wbState.highlightCol = {cx: json.cx, cz: json.cz};
    drawLodMapCanvas();
    renderColumnDrawer(json);
    setWbStatus(`Crosshair X-Ray highlight: (${json.cx}, ${json.cz})`);
  }
}

/**
 * Initializes the unified LOD Workbench controls, canvas interaction, and
 * listeners.
 * @return {!Promise<void>}
 */
async function initLodWorkbench() {
  const card = document.getElementById('lod-workbench-card');
  if (!card) {
    return;
  }
  await detectWorkbenchMode();

  for (const btn of card.querySelectorAll('button[data-wb-preset]')) {
    btn.addEventListener('click', () => {
      applyRenderFilter(btn.getAttribute('data-wb-preset') || 'ALL');
    });
  }
  const applyFilterBtn = document.getElementById('wb-filter-apply-btn');
  if (applyFilterBtn) {
    applyFilterBtn.addEventListener('click', () => applyRenderFilter(''));
  }

  const wireBtn = (id, fn) => {
    const el = document.getElementById(id);
    if (el) {
      el.addEventListener('click', fn);
    }
  };
  wireBtn('wb-freeze-on-btn', () => sendFreezeCommand(true, false));
  wireBtn('wb-freecam-on-btn', () => sendFreezeCommand(true, true));
  wireBtn('wb-unfreeze-btn', () => sendFreezeCommand(false, true));
  wireBtn('wb-fc-tp-btn', () => sendFreeCamPose(false));
  wireBtn('wb-fc-origin-btn', () => sendFreeCamPose(true));
  wireBtn('wb-live-map-btn', refreshLiveLodMap);
  wireBtn('wb-center-xray-btn', runCenterPixelXray);
  wireBtn('wb-off-summary-btn', () => runOfflineOp('summary'));
  wireBtn('wb-off-audit-btn', () => runOfflineOp('audit'));
  wireBtn('wb-off-map-btn', () => runOfflineOp('map'));
  wireBtn('wb-off-page-btn', () => runOfflineOp('page'));

  const canvas = document.getElementById('wb-map-canvas');
  if (canvas) {
    canvas.addEventListener('wheel', (ev) => {
      ev.preventDefault();
      const factor = ev.deltaY < 0 ? 1.2 : 0.84;
      wbState.zoom = Math.max(2, Math.min(40, wbState.zoom * factor));
      drawLodMapCanvas();
    });
    canvas.addEventListener('mousedown', (ev) => {
      wbState.dragging = true;
      wbState.dragMoved = false;
      wbState.dragStartX = ev.clientX;
      wbState.dragStartY = ev.clientY;
    });
    canvas.addEventListener('mousemove', (ev) => {
      if (wbState.dragging) {
        const dx = ev.clientX - wbState.dragStartX;
        const dy = ev.clientY - wbState.dragStartY;
        if (Math.abs(dx) > 2 || Math.abs(dy) > 2) {
          wbState.dragMoved = true;
        }
        wbState.dragStartX = ev.clientX;
        wbState.dragStartY = ev.clientY;
        wbState.panX += dx;
        wbState.panY += dy;
        drawLodMapCanvas();
      } else {
        const pos = canvasEventToChunk(ev);
        const hoverEl = document.getElementById('wb-map-hover');
        if (pos && hoverEl && wbState.mapData) {
          const hit = wbState.columnIndex.get(`${pos.cx},${pos.cz}`);
          if (hit) {
            const lod = hit.actualLod ?? hit.bestLod;
            const fine = Boolean(hit.fine1m);
            const st = hit.tileState || '';
            hoverEl.textContent =
                `(${pos.cx}, ${pos.cz}) L${lod} fine1m=${fine} ${st}`.trim();
          } else {
            hoverEl.textContent = `(${pos.cx}, ${pos.cz})`;
          }
        }
      }
    });
    window.addEventListener('mouseup', (ev) => {
      if (!wbState.dragging) {
        return;
      }
      wbState.dragging = false;
      if (!wbState.dragMoved && ev.target === canvas) {
        const pos = canvasEventToChunk(ev);
        if (pos) {
          inspectColumnAt(pos.cx, pos.cz);
        }
      }
    });
  }

  drawLodMapCanvas();
  if (wbState.standaloneOffline) {
    await runOfflineOp('map');
  } else if (wbState.liveAvailable) {
    setInterval(pollCrosshairXrayBroadcast, 1000);
  }
}

export {drawLodMapCanvas, initLodWorkbench};
