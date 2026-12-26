import { execFileSync, spawn } from 'node:child_process';
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { buildJavaEnv, getWindowsShell } from './lib/tool-env.mjs';

const SCRIPT_DIR = path.dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = path.resolve(SCRIPT_DIR, '..');
const POLL_MS = 250;
const STALE_TIMEOUT_MS = 30 * 60 * 1000;
const GPU_CLIENT_TASK_RE = /(?:^|:)runClient(?:Vvl|SyncVal|WithAgent)?$/;

export function isLongRunningClientInvocation(args) {
  return args.some((arg) => GPU_CLIENT_TASK_RE.test(arg));
}

function resolveLockPath(repoRoot) {
  try {
    const commonDir = execFileSync(
      'git',
      ['-C', repoRoot, 'rev-parse', '--path-format=absolute', '--git-common-dir'],
      { encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'] },
    ).trim();
    if (commonDir && fs.existsSync(commonDir)) {
      return path.join(commonDir, 'voxelc-gradle.lock');
    }
  } catch {
    // Non-git fallback uses local .work directory.
  }
  const fallbackDir = path.join(repoRoot, '.work');
  fs.mkdirSync(fallbackDir, { recursive: true });
  return path.join(fallbackDir, 'voxelc-gradle.lock');
}

function isProcessAlive(pid) {
  if (!Number.isInteger(pid) || pid <= 0) return false;
  try {
    process.kill(pid, 0);
    return true;
  } catch {
    return false;
  }
}

function tryBreakStaleLock(lockPath) {
  try {
    const raw = fs.readFileSync(lockPath, 'utf8');
    const info = JSON.parse(raw);
    const ageMs = Date.now() - (Number(info.startedAt) || 0);
    if (!isProcessAlive(Number(info.pid)) || ageMs > STALE_TIMEOUT_MS) {
      fs.rmSync(lockPath, { force: true });
      return true;
    }
  } catch {
    try {
      const stat = fs.statSync(lockPath);
      if (Date.now() - stat.mtimeMs > 5000) {
        fs.rmSync(lockPath, { force: true });
        return true;
      }
    } catch {
      return true;
    }
  }
  return false;
}

export async function acquireLock(lockPath, token, args = []) {
  let warned = false;
  for (;;) {
    try {
      const fd = fs.openSync(lockPath, 'wx');
      const payload = JSON.stringify({
        token,
        pid: process.pid,
        cwd: REPO_ROOT,
        startedAt: Date.now(),
        args,
      });
      fs.writeFileSync(fd, `${payload}\n`, 'utf8');
      fs.closeSync(fd);
      return;
    } catch (err) {
      if (err && err.code !== 'EEXIST') throw err;
      if (tryBreakStaleLock(lockPath)) continue;
      if (!warned) {
        console.log(`run-gradle: waiting for cross-worktree lock (${lockPath})...`);
        warned = true;
      }
      // eslint-disable-next-line no-await-in-loop
      await new Promise((resolve) => setTimeout(resolve, POLL_MS));
    }
  }
}

export function releaseOwnedLock(lockPath, token) {
  try {
    if (!fs.existsSync(lockPath)) return false;
    const info = JSON.parse(fs.readFileSync(lockPath, 'utf8'));
    if (info && info.token === token) {
      fs.rmSync(lockPath, { force: true });
      return true;
    }
  } catch {
    // Never blindly delete an unreadable lock that may belong to a live peer.
  }
  return false;
}

const IS_MAIN =
  Boolean(process.argv[1]) &&
  path.resolve(process.argv[1]) === fileURLToPath(import.meta.url);

if (IS_MAIN) {
  const rawArgs = process.argv.slice(2);
  const explicitNoLock = rawArgs.includes('--no-lock');
  const gradleArgs = rawArgs.filter((arg) => arg !== '--no-lock');

  if (gradleArgs.length === 0) {
    console.error('Usage: node scripts/run-gradle.mjs [--no-lock] <gradle tasks/args...>');
    process.exit(1);
  }

  const skipBuildLock = explicitNoLock || isLongRunningClientInvocation(gradleArgs);
  const lockPath = skipBuildLock ? null : resolveLockPath(REPO_ROOT);
  const lockToken = crypto.randomUUID();

  if (lockPath) {
    await acquireLock(lockPath, lockToken, gradleArgs);
  } else if (!explicitNoLock) {
    console.log('run-gradle: GPU client task detected; delegating mutual exclusion to ~/.voxelc/gpu-client.lock');
  }

  let released = false;
  const release = () => {
    if (released || !lockPath) return;
    released = true;
    releaseOwnedLock(lockPath, lockToken);
  };

  const { env } = buildJavaEnv(REPO_ROOT);
  const isWin = process.platform === 'win32';
  const cmd = isWin ? getWindowsShell(env) : path.join(REPO_ROOT, 'gradlew');
  const fullArgs = isWin
    ? ['/d', '/s', '/c', 'gradlew.bat', '--console=plain', ...gradleArgs]
    : ['--console=plain', ...gradleArgs];

  let activeChild = null;
  let forceExitTimer = null;

  const forwardSignal = (sig) => {
    if (activeChild && activeChild.exitCode === null) {
      try {
        activeChild.kill(sig);
      } catch {
        // Ignore if child already exited.
      }
      if (!forceExitTimer) {
        forceExitTimer = setTimeout(() => {
          release();
          process.exit(130);
        }, 3000);
        forceExitTimer.unref();
      }
    } else {
      release();
      process.exit(130);
    }
  };

  process.on('SIGINT', () => forwardSignal('SIGINT'));
  process.on('SIGTERM', () => forwardSignal('SIGTERM'));

  const exitCode = await new Promise((resolve, reject) => {
    const child = spawn(cmd, fullArgs, {
      cwd: REPO_ROOT,
      env,
      stdio: 'inherit',
      shell: false,
    });
    activeChild = child;
    child.on('error', reject);
    child.on('exit', (code, signal) => {
      if (forceExitTimer) clearTimeout(forceExitTimer);
      if (signal) resolve(128);
      else resolve(code ?? 1);
    });
  });

  release();
  process.exit(exitCode);
}
