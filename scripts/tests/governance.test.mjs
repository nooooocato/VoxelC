import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';
import { checkLedger, computeTasteBaselineHash } from '../check-ledger.mjs';
import { buildJavaEnv, parseJavaHomeFromAgentsLocal, parseSettingsModules } from '../lib/tool-env.mjs';
import {
  DEFAULT_ADMIN_TIMEOUT_SEC,
  TIMEOUT_EXIT_CODE,
  acquireLock,
  applyOptionalDaemonFlag,
  isLongRunningClientInvocation,
  isProcessAlive,
  isReadOnlyAdminInvocation,
  normalizeGradleEnv,
  releaseOwnedLock,
  resolveTimeoutMs,
  runManagedChild,
  shouldSkipBuildLock,
} from '../run-gradle.mjs';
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

    writeRel(
      tmp,
      'kratos/guides/sample.md',
      '# Guide\nInline syntax example: `![caption](relative/path.png)`.\n',
    );
    const cleanWithInlineExample = checkLedger(tmp, {
      expectedTasteHash: hash,
      checkWorktrees: false,
    });
    assert.deepEqual(cleanWithInlineExample.errors, []);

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

  assert.equal(isReadOnlyAdminInvocation(['--status']), true);
  assert.equal(isReadOnlyAdminInvocation(['--stop']), true);
  assert.equal(isReadOnlyAdminInvocation(['--version']), true);
  assert.equal(isReadOnlyAdminInvocation(['--help']), true);
  assert.equal(isReadOnlyAdminInvocation(['--status', '--info']), true);
  assert.equal(isReadOnlyAdminInvocation(['fastTest']), false);
  assert.equal(isReadOnlyAdminInvocation(['fastTest', '--status']), false);
  assert.equal(isReadOnlyAdminInvocation([]), false);

  assert.equal(shouldSkipBuildLock(['--status'], false), true);
  assert.equal(shouldSkipBuildLock(['--stop'], false), true);
  assert.equal(shouldSkipBuildLock(['--version'], false), true);
  assert.equal(shouldSkipBuildLock(['--help'], false), true);
  assert.equal(shouldSkipBuildLock([':voxelc-adapter:runClientVvl'], false), true);
  assert.equal(shouldSkipBuildLock(['fastTest'], false), false);
  assert.equal(shouldSkipBuildLock(['fastTest'], true), true);

  assert.equal(resolveTimeoutMs(['--status'], {}), DEFAULT_ADMIN_TIMEOUT_SEC * 1000);
  assert.equal(resolveTimeoutMs(['--stop'], { VOXELC_GRADLE_ADMIN_TIMEOUT_SEC: '12' }), 12000);
  assert.equal(resolveTimeoutMs(['--version'], { VOXELC_GRADLE_ADMIN_TIMEOUT_SEC: '0' }), null);
  assert.equal(resolveTimeoutMs(['fastTest'], {}), null);
  assert.equal(resolveTimeoutMs(['fastTest'], { VOXELC_GRADLE_TIMEOUT_SEC: '45' }), 45000);
  assert.equal(
    resolveTimeoutMs([':voxelc-adapter:runClientVvl'], { VOXELC_GRADLE_TIMEOUT_SEC: '45' }),
    null,
  );

  const normalizedLocal = normalizeGradleEnv({ CI: '1', PATH: 'x' });
  assert.equal('CI' in normalizedLocal, false);
  const normalizedRealCi = normalizeGradleEnv({ CI: 'true', GITHUB_ACTIONS: 'true' });
  assert.equal(normalizedRealCi.CI, 'true');
  const normalizedKeepCi = normalizeGradleEnv({ CI: '1', VOXELC_KEEP_CI: '1' });
  assert.equal(normalizedKeepCi.CI, '1');

  assert.deepEqual(applyOptionalDaemonFlag(['fastTest'], {}), ['fastTest']);
  assert.deepEqual(applyOptionalDaemonFlag(['fastTest'], { VOXELC_GRADLE_NO_DAEMON: '1' }), [
    '--no-daemon',
    'fastTest',
  ]);
  assert.deepEqual(applyOptionalDaemonFlag(['--status'], { VOXELC_GRADLE_NO_DAEMON: '1' }), [
    '--status',
  ]);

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

test('run-gradle admin invocations bypass lock and timeout kills hanging child tree with exit 124', async () => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'voxelc-gradle-timeout-test-'));
  try {
    const busyLockPath = path.join(tmp, 'voxelc-gradle.lock');
    fs.writeFileSync(
      busyLockPath,
      `${JSON.stringify({ token: 'held-by-peer', pid: process.pid, startedAt: Date.now(), args: ['check'] })}\n`,
      'utf8',
    );

    const adminCode = await runManagedChild({
      cmd: process.execPath,
      args: ['-e', 'process.exit(0)'],
      cwd: tmp,
      env: process.env,
      timeoutMs: resolveTimeoutMs(['--status'], {}),
      gradleArgs: ['--status'],
      lockPath: null,
      lockToken: null,
      stdio: 'ignore',
      registerSignalHandlers: false,
    });
    assert.equal(adminCode, 0);
    assert.equal(fs.existsSync(busyLockPath), true);

    const grandchildPidFile = path.join(tmp, 'grandchild.pid');
    const launcherScript = path.join(tmp, 'hang-tree.mjs');
    fs.writeFileSync(
      launcherScript,
      [
        "import { spawn } from 'node:child_process';",
        "import fs from 'node:fs';",
        `const child = spawn(process.execPath, ['-e', 'setInterval(() => {}, 60000)'], { stdio: 'ignore' });`,
        `fs.writeFileSync(${JSON.stringify(grandchildPidFile)}, String(child.pid), 'utf8');`,
        'setInterval(() => {}, 60000);',
      ].join('\n'),
      'utf8',
    );

    const isWin = process.platform === 'win32';
    const launcherCmd = path.join(tmp, 'hang-tree.cmd');
    if (isWin) {
      fs.writeFileSync(
        launcherCmd,
        `@echo off\r\n"${process.execPath}" "${launcherScript}"\r\n`,
        'utf8',
      );
    }
    const cmd = isWin ? process.env.ComSpec || 'cmd.exe' : process.execPath;
    const args = isWin ? ['/d', '/s', '/c', launcherCmd] : [launcherScript];

    const timeoutLockPath = path.join(tmp, 'timeout.lock');
    const diagnostics = [];
    const exitCode = await runManagedChild({
      cmd,
      args,
      cwd: tmp,
      env: process.env,
      timeoutMs: 900,
      gradleArgs: ['--status'],
      lockPath: timeoutLockPath,
      lockToken: 'tok-timeout',
      stdio: 'ignore',
      onDiagnostic: (msg) => diagnostics.push(msg),
      registerSignalHandlers: false,
    });

    assert.equal(exitCode, TIMEOUT_EXIT_CODE);
    assert.equal(fs.existsSync(timeoutLockPath), false);
    assert.ok(diagnostics.some((msg) => msg.includes('journal-1.lock')));

    assert.equal(fs.existsSync(grandchildPidFile), true);
    const grandchildPid = Number(fs.readFileSync(grandchildPidFile, 'utf8').trim());
    assert.ok(Number.isInteger(grandchildPid) && grandchildPid > 0);
    let alive = isProcessAlive(grandchildPid);
    for (let i = 0; i < 20 && alive; i += 1) {
      // eslint-disable-next-line no-await-in-loop
      await new Promise((resolve) => setTimeout(resolve, 100));
      alive = isProcessAlive(grandchildPid);
    }
    assert.equal(alive, false, `Expected grandchild PID ${grandchildPid} to be terminated`);

    const spawnErrLockPath = path.join(tmp, 'spawn-err.lock');
    await assert.rejects(
      () =>
        runManagedChild({
          cmd: path.join(tmp, 'definitely-missing-binary-voxelc'),
          args: [],
          cwd: tmp,
          env: process.env,
          timeoutMs: 5000,
          gradleArgs: ['fastTest'],
          lockPath: spawnErrLockPath,
          lockToken: 'tok-err',
          stdio: 'ignore',
          registerSignalHandlers: false,
        }),
    );
    assert.equal(fs.existsSync(spawnErrLockPath), false);
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});
