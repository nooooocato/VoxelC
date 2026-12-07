/**
 * Lightweight Web Inspector panel controls for the dev-only VoxelC Debug
 * Harness: scenario presets, 5-station render testbench, quick cold-path
 * capture, and rollback.
 */

let actionInFlight = false;

/**
 * Sets the disabled state of all interactive harness controls inside the card.
 * @param {boolean} disabled
 */
function setHarnessControlsDisabled(disabled) {
  const card = document.getElementById('debug-harness-card');
  if (!card) {
    return;
  }
  const controls = card.querySelectorAll('button, select');
  for (const el of controls) {
    el.disabled = disabled;
  }
}

/**
 * Posts JSON to an automation endpoint and updates the harness output box.
 * @param {string} url
 * @param {!Object} payload
 * @param {string} label
 * @return {!Promise<void>}
 */
async function postHarnessAction(url, payload, label) {
  const out = document.getElementById('debug-harness-output');
  if (actionInFlight) {
    return;
  }
  actionInFlight = true;
  setHarnessControlsDisabled(true);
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
      let formatted = text;
      try {
        formatted = JSON.stringify(JSON.parse(text), null, 2);
      } catch {
        // Keep raw body text when response is non-JSON.
      }
      out.textContent = res.ok
          ? formatted
          : `HTTP ${res.status} (${label}):\n${formatted}`;
    }
  } catch (err) {
    if (out) {
      out.textContent = `Error running ${label}: ${err.message || err}`;
    }
  } finally {
    actionInFlight = false;
    setHarnessControlsDisabled(false);
  }
}

/**
 * Queries `/api/automation/status` and disables controls when detached.
 * @return {!Promise<void>}
 */
async function syncHarnessAvailability() {
  const out = document.getElementById('debug-harness-output');
  try {
    const res = await fetch('/api/automation/status');
    if (!res.ok) {
      setHarnessControlsDisabled(true);
      return;
    }
    const status = await res.json();
    if (status && status.available === false) {
      setHarnessControlsDisabled(true);
      if (out) {
        out.textContent =
            'Debug harness detached (voxelc-debug-fabric not loaded).';
      }
    }
  } catch {
    // Keep controls interactive if status probe temporarily fails.
  }
}

/**
 * Wires Debug Harness card controls if present in the DOM.
 */
export function initDebugHarness() {
  syncHarnessAvailability();
  const scenarioBtn = document.getElementById('harness-apply-scenario-btn');
  const scenarioSel = document.getElementById('harness-scenario-select');
  if (scenarioBtn && scenarioSel) {
    scenarioBtn.addEventListener('click', () => {
      postHarnessAction(
          '/api/automation/scenario',
          {action: 'apply', preset: scenarioSel.value},
          `scenario:${scenarioSel.value}`);
    });
  }
  const viewBtn = document.getElementById('harness-export-views-btn');
  const viewSel = document.getElementById('harness-view-select');
  if (viewBtn && viewSel) {
    viewBtn.addEventListener('click', () => {
      postHarnessAction(
          '/api/capture/run',
          {mode: 'views', view: viewSel.value, label: `webui_${viewSel.value}`},
          `views:${viewSel.value}`);
    });
  }
  const profBtn = document.getElementById('harness-profile-passes-btn');
  if (profBtn) {
    profBtn.addEventListener('click', () => {
      postHarnessAction(
          '/api/capture/run',
          {mode: 'profile-passes', samples: 5, includeHand: true},
          'profile-passes');
    });
  }
  const diagBtn = document.getElementById('harness-diagnose-btn');
  if (diagBtn) {
    diagBtn.addEventListener('click', () => {
      postHarnessAction(
          '/api/capture/run',
          {mode: 'diagnose', label: 'webui_diagnose', samples: 3},
          'diagnose');
    });
  }
  const restoreBtn = document.getElementById('harness-restore-window-btn');
  if (restoreBtn) {
    restoreBtn.addEventListener('click', () => {
      postHarnessAction(
          '/api/automation/window',
          {action: 'restore'},
          'window:restore');
    });
  }
  const tbBtn = document.getElementById('harness-testbench-btn');
  if (tbBtn) {
    tbBtn.addEventListener('click', () => {
      postHarnessAction(
          '/api/automation/testbench',
          {action: 'build'},
          'testbench:build');
    });
  }
  const capBtn = document.getElementById('harness-capture-btn');
  if (capBtn) {
    capBtn.addEventListener('click', () => {
      postHarnessAction(
          '/api/capture/run',
          {tier: 'stage_strip', label: 'webui_capture'},
          'capture:stage_strip');
    });
  }
  const rbBtn = document.getElementById('harness-rollback-btn');
  if (rbBtn) {
    rbBtn.addEventListener('click', () => {
      postHarnessAction('/api/automation/rollback', {}, 'rollback');
    });
  }
}
