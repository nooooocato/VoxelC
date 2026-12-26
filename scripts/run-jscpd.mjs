import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { findLocalNodeBin, getWindowsShell, parseSettingsModules } from './lib/tool-env.mjs';

const SCRIPT_DIR = path.dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = path.resolve(SCRIPT_DIR, '..');

export function resolveProdTargets(repoRoot) {
  const settingsPath = path.join(repoRoot, 'settings.gradle');
  if (!fs.existsSync(settingsPath)) {
    throw new Error('settings.gradle not found');
  }
  const modules = parseSettingsModules(fs.readFileSync(settingsPath, 'utf8'));
  if (modules.length === 0) {
    throw new Error('No Gradle modules derived from settings.gradle');
  }
  const targets = [];
  for (const mod of modules) {
    for (const sub of ['src/main', 'src/client']) {
      const rel = `${mod}/${sub}`;
      if (fs.existsSync(path.join(repoRoot, rel))) {
        targets.push(rel);
      }
    }
  }
  if (fs.existsSync(path.join(repoRoot, 'tools'))) {
    targets.push('tools');
  }
  return targets;
}

export function validateExtraArgs(extraArgs) {
  for (const arg of extraArgs) {
    if (arg === '--threshold' || arg === '-l' || arg.startsWith('--threshold=')) {
      throw new Error(`Overriding --threshold is blocked in run-jscpd.mjs (locked at <= 1.5%): ${arg}`);
    }
  }
}

const IS_MAIN =
  Boolean(process.argv[1]) &&
  path.resolve(process.argv[1]) === fileURLToPath(import.meta.url);

if (IS_MAIN) {
  const extraArgs = process.argv.slice(2);
  try {
    validateExtraArgs(extraArgs);
  } catch (err) {
    console.error(`run-jscpd: FAIL — ${err.message}`);
    process.exit(2);
  }
  const jscpdBin = findLocalNodeBin(REPO_ROOT, 'jscpd');
  if (!jscpdBin) {
    console.error('run-jscpd: FAIL — jscpd not found; run npm ci / npm install first.');
    process.exit(1);
  }
  const prodTargets = resolveProdTargets(REPO_ROOT);
  const args = [
    ...prodTargets,
    '--format',
    'java,hlsl',
    '--formats-exts',
    'java:java;hlsl:slang,hlsl',
    '--min-lines',
    '10',
    '--min-tokens',
    '50',
    '--threshold',
    '1.5',
    '--reporters',
    'console,json',
    '--output',
    'build/reports/jscpd',
    '--silent',
    ...extraArgs,
  ];

  const result =
    process.platform === 'win32'
      ? spawnSync(getWindowsShell(), ['/d', '/s', '/c', jscpdBin, ...args], {
          cwd: REPO_ROOT,
          stdio: 'inherit',
        })
      : spawnSync(jscpdBin, args, {
          cwd: REPO_ROOT,
          stdio: 'inherit',
        });

  if (result.status === 0) {
    console.log(`run-jscpd: OK (${prodTargets.length} prod+tools targets <= 1.5% threshold)`);
  }
  process.exit(result.status ?? 1);
}
