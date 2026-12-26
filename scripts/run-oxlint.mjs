import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { findLocalNodeBin, getWindowsShell } from './lib/tool-env.mjs';

const SCRIPT_DIR = path.dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = path.resolve(SCRIPT_DIR, '..');

const oxlintBin = findLocalNodeBin(REPO_ROOT, 'oxlint');
if (!oxlintBin) {
  console.error('run-oxlint: FAIL — oxlint not found; run npm ci / npm install first.');
  process.exit(1);
}

const targets = ['scripts'].filter((rel) => fs.existsSync(path.join(REPO_ROOT, rel)));
if (targets.length === 0) {
  console.log('run-oxlint: OK (no JS targets present)');
  process.exit(0);
}

const args = ['--config', '.oxlintrc.json', ...targets, ...process.argv.slice(2)];
const result =
  process.platform === 'win32'
    ? spawnSync(getWindowsShell(), ['/d', '/s', '/c', oxlintBin, ...args], {
        cwd: REPO_ROOT,
        stdio: 'inherit',
      })
    : spawnSync(oxlintBin, args, {
        cwd: REPO_ROOT,
        stdio: 'inherit',
      });

process.exit(result.status ?? 1);
