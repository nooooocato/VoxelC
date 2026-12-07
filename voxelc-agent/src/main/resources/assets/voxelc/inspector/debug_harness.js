/**
 * Lightweight Web Inspector panel controls for the dev-only VoxelC Debug Harness:
 * scenario presets, 5-station render testbench, quick cold-path capture, and rollback.
 */

/**
 * Posts JSON to an automation endpoint and updates the harness output box.
 * @param {string} url
 * @param {!Object} payload
 * @param {string} label
 * @return {!Promise<void>}
 */
async function postHarnessAction(url, payload, label) {
  const out = document.getElementById('debug-harness-output');
  if (out) {
    out.textContent = `Running ${label}...`;
  }
  try {
    const res = await fetch(url, {
      method: 'POST',
      headers: {'Content-Type': 'application/json'},
      body: JSON.stringify(payload),
    });
    const text = await res.text();
    if (out) {
      try {
        out.textContent = JSON.stringify(JSON.parse(text), null, 2);
      } catch {
        out.textContent = text;
      }
    }
  } catch (err) {
    if (out) {
      out.textContent = `Error running ${label}: ${err.message || err}`;
    }
  }
}

/**
 * Wires Debug Harness card controls if present in the DOM.
 */
export function initDebugHarness() {
  const scenarioBtn = document.getElementById('harness-apply-scenario-btn');
  const scenarioSel = document.getElementById('harness-scenario-select');
  if (scenarioBtn && scenarioSel) {
    scenarioBtn.addEventListener('click', () => {
      postHarnessAction('/api/automation/scenario', {action: 'apply', preset: scenarioSel.value},
          `scenario:${scenarioSel.value}`);
    });
  }
  const tbBtn = document.getElementById('harness-testbench-btn');
  if (tbBtn) {
    tbBtn.addEventListener('click', () => {
      postHarnessAction('/api/automation/testbench', {action: 'build'}, 'testbench:build');
    });
  }
  const capBtn = document.getElementById('harness-capture-btn');
  if (capBtn) {
    capBtn.addEventListener('click', () => {
      postHarnessAction('/api/capture/run', {tier: 'stage_strip', label: 'webui_capture'}, 'capture:stage_strip');
    });
  }
  const rbBtn = document.getElementById('harness-rollback-btn');
  if (rbBtn) {
    rbBtn.addEventListener('click', () => {
      postHarnessAction('/api/automation/rollback', {}, 'rollback');
    });
  }
}
