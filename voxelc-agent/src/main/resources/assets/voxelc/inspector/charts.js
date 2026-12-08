/**
 * @fileoverview Zero-dependency HTML5 Canvas frame-time chart and per-pass GPU
 * bar chart renderer for VoxelC Web Inspector.
 */

const PASS_SPECS = [
  {index: 14, label: 'Transfer', color: '#8b949e'},
  {index: 0, label: 'Clear', color: '#58a6ff'},
  {index: 1, label: 'QuadSetup', color: '#39c5cf'},
  {index: 15, label: 'QuadSetupGen', color: '#2ea043'},
  {index: 13, label: 'QuadSetupDyn', color: '#56d4dd'},
  {index: 2, label: 'PrefixSum', color: '#79c0ff'},
  {index: 3, label: 'Scatter', color: '#a5d6ff'},
  {index: 4, label: 'Larrabee', color: '#3fb950'},
  {index: 5, label: 'HiZ Build', color: '#d29922'},
  {index: 6, label: 'Phase2 HiZ', color: '#e3b341'},
  {index: 20, label: 'TileClassify', color: '#7ee787'},
  {index: 19, label: 'SeedVanilla', color: '#a371f7'},
  {index: 7, label: 'BlitVoxel', color: '#bc8cff'},
  {index: 8, label: 'BlitGeneral', color: '#d2a8ff'},
  {index: 17, label: 'SkyClouds', color: '#58d1eb'},
  {index: 11, label: 'DebugBlit', color: '#f778ba'},
  {index: 9, label: 'Translucent', color: '#ffa657'},
  {index: 10, label: 'Resolve', color: '#f85149'},
  {index: 18, label: 'HandSub', color: '#ff9bce'},
];

/**
 * Draws the rolling 90-frame timeline chart onto a canvas element.
 * @param {?HTMLCanvasElement} canvas
 * @param {!Array<!Object>} history
 */
function drawTimelineChart(canvas, history) {
  if (!canvas) {
    return;
  }
  const ctx = canvas.getContext('2d');
  if (!ctx) {
    return;
  }

  const dpr = window.devicePixelRatio || 1;
  const cssW = Math.max(300, canvas.clientWidth || 900);
  const cssH = 220;
  if (canvas.width !== Math.round(cssW * dpr) ||
      canvas.height !== Math.round(cssH * dpr)) {
    canvas.width = Math.round(cssW * dpr);
    canvas.height = Math.round(cssH * dpr);
  }
  ctx.setTransform(dpr, 0, 0, dpr, 0, 0);

  const padL = 44;
  const padR = 12;
  const padT = 14;
  const padB = 22;
  const plotW = cssW - padL - padR;
  const plotH = cssH - padT - padB;

  ctx.fillStyle = '#0d1117';
  ctx.fillRect(0, 0, cssW, cssH);

  let maxMs = 18.0;
  for (const s of history) {
    const vals = [s.frameIntervalMs, s.gpuSpanMs, s.gpuTotalMs, s.cpuTotalMs];
    for (const v of vals) {
      if (typeof v === 'number' && Number.isFinite(v) && v > maxMs) {
        maxMs = v;
      }
    }
  }
  maxMs = Math.ceil(maxMs / 5) * 5;

  const yForMs = (ms) => padT + plotH - (Math.min(ms, maxMs) / maxMs) * plotH;

  // Horizontal grid lines and 60 / 144 FPS reference guides.
  ctx.font = '10px ui-monospace, SFMono-Regular, Consolas, monospace';
  ctx.textAlign = 'right';
  ctx.textBaseline = 'middle';
  const gridSteps = 4;
  for (let i = 0; i <= gridSteps; i++) {
    const ms = (maxMs * i) / gridSteps;
    const y = yForMs(ms);
    ctx.strokeStyle = '#1f2937';
    ctx.lineWidth = 1;
    ctx.beginPath();
    ctx.moveTo(padL, y);
    ctx.lineTo(padL + plotW, y);
    ctx.stroke();
    ctx.fillStyle = '#8b949e';
    ctx.fillText(`${ms.toFixed(0)}ms`, padL - 6, y);
  }

  drawRefLine(ctx, padL, plotW, yForMs(16.67), '60fps', '#3d4f66');
  drawRefLine(ctx, padL, plotW, yForMs(6.94), '144fps', '#2d4739');

  if (!history.length) {
    ctx.fillStyle = '#8b949e';
    ctx.textAlign = 'center';
    ctx.fillText('Waiting for telemetry samples...', padL + plotW / 2,
        padT + plotH / 2);
    return;
  }

  const series = [
    {key: 'frameIntervalMs', color: '#58a6ff', width: 1.5},
    {key: 'gpuSpanMs', color: '#d29922', width: 1.5},
    {key: 'gpuTotalMs', color: '#3fb950', width: 2.0},
    {key: 'cpuTotalMs', color: '#bc8cff', width: 1.4},
  ];

  const count = history.length;
  const xStep = count > 1 ? plotW / (count - 1) : plotW;

  for (const s of series) {
    ctx.strokeStyle = s.color;
    ctx.lineWidth = s.width;
    ctx.beginPath();
    let started = false;
    for (let i = 0; i < count; i++) {
      const val = history[i][s.key];
      if (typeof val !== 'number' || !Number.isFinite(val)) {
        started = false;
        continue;
      }
      const x = padL + i * xStep;
      const y = yForMs(val);
      if (!started) {
        ctx.moveTo(x, y);
        started = true;
      } else {
        ctx.lineTo(x, y);
      }
    }
    ctx.stroke();
  }

  ctx.fillStyle = '#8b949e';
  ctx.textAlign = 'left';
  ctx.fillText(`#${history[0].frameIndex}`, padL, cssH - 8);
  ctx.textAlign = 'right';
  ctx.fillText(`#${history[count - 1].frameIndex}`, padL + plotW, cssH - 8);
}

/**
 * Draws a dashed horizontal FPS target reference line.
 * @param {!CanvasRenderingContext2D} ctx
 * @param {number} padL
 * @param {number} plotW
 * @param {number} y
 * @param {string} label
 * @param {string} color
 */
function drawRefLine(ctx, padL, plotW, y, label, color) {
  ctx.save();
  ctx.setLineDash([4, 4]);
  ctx.strokeStyle = color;
  ctx.lineWidth = 1;
  ctx.beginPath();
  ctx.moveTo(padL, y);
  ctx.lineTo(padL + plotW, y);
  ctx.stroke();
  ctx.restore();
  ctx.fillStyle = color;
  ctx.textAlign = 'right';
  ctx.fillText(label, padL + plotW - 4, y - 6);
}

/**
 * Renders the per-pass GPU timing horizontal bar breakdown.
 * @param {?HTMLElement} container
 * @param {?HTMLElement} totalLabel
 * @param {?Object} latest
 */
function renderPassBreakdown(container, totalLabel, latest) {
  if (!container) {
    return;
  }
  const timings = latest && Array.isArray(latest.passTimingsMs) ?
      latest.passTimingsMs : null;
  if (!timings) {
    container.innerHTML = '<div class="muted">No GPU pass timings yet.</div>';
    if (totalLabel) {
      totalLabel.textContent = 'n/a';
    }
    return;
  }
  let maxPass = 0.05;
  for (const spec of PASS_SPECS) {
    const v = timings[spec.index];
    if (typeof v === 'number' && Number.isFinite(v) && v > maxPass) {
      maxPass = v;
    }
  }
  const gpuTotal = latest.gpuTotalMs;
  if (totalLabel) {
    totalLabel.textContent = typeof gpuTotal === 'number' ?
        `GPU Total: ${gpuTotal.toFixed(2)} ms` : 'GPU Total: n/a';
  }
  container.innerHTML = PASS_SPECS.map((spec) => {
    const val = timings[spec.index];
    const measured = typeof val === 'number' && Number.isFinite(val);
    const pct = measured ? Math.min(100, (val / maxPass) * 100) : 0;
    const text = measured ? `${val.toFixed(2)} ms` : 'n/a';
    return `<div class="pass-row">` +
        `<span class="pass-name">${spec.label}</span>` +
        `<div class="pass-track">` +
        `<div class="pass-fill" style="width:${pct.toFixed(1)}%;` +
        `background:${spec.color}"></div></div>` +
        `<span class="pass-val">${text}</span></div>`;
  }).join('');
}

export {PASS_SPECS, drawTimelineChart, renderPassBreakdown};
