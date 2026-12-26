import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';
import { checkLedger, computeTasteBaselineHash } from '../check-ledger.mjs';
import { buildJavaEnv, parseJavaHomeFromAgentsLocal, parseSettingsModules } from '../lib/tool-env.mjs';
import { acquireLock, isLongRunningClientInvocation, releaseOwnedLock } from '../run-gradle.mjs';
import { resolveProdTargets, validateExtraArgs } from '../run-jscpd.mjs';

const THIS_DIR = path.dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = path.resolve(THIS_DIR, '..', '..');

function writeRel(root, rel, content) {
  const full = path.join(root, rel);
  fs.mkdirSync(path.dirname(full), { recursive: true });
  fs.writeFileSync(full, content, 'utf8');
}

function seedMinimalKratosRepo(root) {
  writeRel(root, 'AGENTS.md', '# Test\nSee [PROTOCOL](kratos/PROTOCOL.md).\n');
  writeRel(root, 'kratos/PROTOCOL.md', '# Protocol\n');
  writeRel(
    root,
    'kratos/tracks.md',
    '# Tracks\n\n## Active / Queued\n| Track ID | Title | Status | Entry |\n| :--- | :--- | :--- | :--- |\n',
  );
  writeRel(
    root,
    'kratos/BACKLOG.md',
    '# Actionable Backlog (`cap: 30`)\n\n| 优先级 | 待办 | 来源 |\n| :--- | :--- | :--- |\n| P1 | Example item | `src/A.java` |\n',
  );
  writeRel(
    root,
    'kratos/decisions/ACTIVE.md',
    '# Active Decisions (`1 / 15`)\n\n### [DEC-20261227-01] Sample\n- body\n',
  );
  writeRel(root, 'kratos/knowledge/index.md', '# Knowledge Index\n');
  writeRel(
    root,
    'kratos/product.md',
    '# Product\n\n## 1. 当前现实（`[Live]`）\n- ok\n\n## 2. 品味基线\n- Line one\n',
  );
  writeRel(root, 'kratos/tech-stack.md', '# Tech Stack\n');
  writeRel(root, 'kratos/product-ambitions.md', '# Ambitions\n');
  writeRel(root, 'kratos/archive/index.md', '# Archive\n');
}

test('live repository passes checkLedger with zero errors', () => {
  const res = checkLedger(REPO_ROOT, { checkWorktrees: false });
  assert.deepEqual(res.errors, []);
});

test('checkLedger catches tampered taste baseline, oversized knowledge card, broken link, and dual active tracks', () => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'voxelc-ledger-test-'));
  try {
    seedMinimalKratosRepo(tmp);
    const hash = computeTasteBaselineHash(path.join(tmp, 'kratos/product.md')).sha256;

    const clean = checkLedger(tmp, { expectedTasteHash: hash, checkWorktrees: false });
    assert.deepEqual(clean.errors, []);

    writeRel(tmp, 'kratos/product.md', '# Product\n\n## 2. 品味基线\n- Tampered!\n');
    writeRel(tmp, 'kratos/knowledge/too-long.md', `${'line\n'.repeat(85)}`);
    writeRel(tmp, 'AGENTS.md', '# Test\nSee [Missing](kratos/nope.md).\n');
    writeRel(
      tmp,
      'kratos/tracks.md',
      '# Tracks\n\n## Active / Queued\n| ID | T | S | E |\n| :--- | :--- | :--- | :--- |\n| a | A | `[~]` | x |\n| b | B | [~] In Progress | y |\n',
    );
    writeRel(tmp, 'kratos/tracks/sample_20261227/plan.md', 'Anchor [red_lock: <>] bad.\n');
    writeRel(tmp, 'conductor/legacy.md', '# Old\n');

    const bad = checkLedger(tmp, { expectedTasteHash: hash, checkWorktrees: false });
    assert.ok(bad.errors.some((e) => e.includes('sha256 mismatch')));
    assert.ok(bad.errors.some((e) => e.includes('exceeds 80 lines')));
    assert.ok(bad.errors.some((e) => e.includes('Broken link')));
    assert.ok(bad.errors.some((e) => e.includes('2 active [~] tracks')));
    assert.ok(bad.errors.some((e) => e.includes('Malformed red_lock anchor')));
    assert.ok(bad.errors.some((e) => e.includes('Legacy conductor/')));
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});

test('tool-env, run-gradle ownership lock, and run-jscpd threshold guard behave safely', async () => {
  const parsed = parseJavaHomeFromAgentsLocal('- `JAVA_HOME = "H:\\Tools\\jbr-25"`\n');
  assert.equal(parsed, 'H:\\Tools\\jbr-25');

  const mods = parseSettingsModules("include 'voxelc-api'\ninclude \"voxelc-core\"\n");
  assert.deepEqual(mods, ['voxelc-api', 'voxelc-core']);

  const { env } = buildJavaEnv(REPO_ROOT, { Path: 'C:\\Windows\\System32' });
  assert.ok(env.Path && env.Path.includes('C:\\Windows\\System32'));

  assert.equal(isLongRunningClientInvocation([':voxelc-adapter:runClientVvl']), true);
  assert.equal(isLongRunningClientInvocation([':voxelc-adapter:runClientWithAgent']), true);
  assert.equal(isLongRunningClientInvocation(['fastTest']), false);

  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'voxelc-lock-test-'));
  try {
    const lockPath = path.join(tmp, 'gradle.lock');
    await acquireLock(lockPath, 'tok-a', ['fastTest']);
    assert.equal(releaseOwnedLock(lockPath, 'tok-other'), false);
    assert.equal(fs.existsSync(lockPath), true);
    assert.equal(releaseOwnedLock(lockPath, 'tok-a'), true);
    assert.equal(fs.existsSync(lockPath), false);
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }

  assert.throws(() => validateExtraArgs(['--threshold', '100']), /Overriding --threshold/);
  assert.throws(() => validateExtraArgs(['--threshold=5']), /Overriding --threshold/);

  const targets = resolveProdTargets(REPO_ROOT);
  assert.ok(targets.includes('voxelc-core/src/main'));
  assert.ok(targets.includes('voxelc-adapter/src/client'));
  assert.ok(targets.includes('tools'));
  assert.ok(!targets.some((t) => t.includes('src/test')));
});
