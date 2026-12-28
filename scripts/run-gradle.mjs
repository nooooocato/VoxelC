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
export const DEFAULT_ADMIN_TIMEOUT_SEC = 20;
export const TIMEOUT_EXIT_CODE = 124;

const GPU_CLIENT_TASK_RE = /(?:^|:)runClient(?:Vvl|SyncVal|WithAgent)?$/;
const ADMIN_FLAGS = new Set([
  '--status',
  '--stop',
  '--version',
  '-v',
  '--show-version',
  '-V',
  '--help',
  '-h',
  '-?',
]);
const ADMIN_COMPANION_FLAG_RE =
  /^(?:-q|--quiet|-i|--info|-d|--debug|-s|--stacktrace|-S|--full-stacktrace|--console=[a-z]+|--warning-mode=[a-z]+|--no-daemon|--daemon|--offline|--no-scan|--no-color|--color)$/;
const REAL_CI_ENV_KEYS = [
  'GITHUB_ACTIONS',
  'GITLAB_CI',
  'JENKINS_URL',
  'BUILDKITE',
  'CIRCLECI',
  'TF_BUILD',
  'TEAMCITY_VERSION',
];

export function isLongRunningClientInvocation(args) {
  return args.some((arg) => GPU_CLIENT_TASK_RE.test(arg));
}

export function isReadOnlyAdminInvocation(args) {
  if (!Array.isArray(args) || args.length === 0) return false;
  let hasAdminFlag = false;
  for (const arg of args) {
    if (ADMIN_FLAGS.has(arg)) {
      hasAdminFlag = true;
    } else if (!ADMIN_COMPANION_FLAG_RE.test(arg)) {
      return false;
    }
  }
  return hasAdminFlag;
}

function parseTimeoutSeconds(raw) {
  if (raw === undefined || raw === null) return undefined;
  const trimmed = String(raw).trim();
  if (trimmed === '') return undefined;
  const parsed = Number(trimmed);
  if (!Number.isFinite(parsed) || parsed < 0) return undefined;
  return parsed;
}

export function resolveTimeoutMs(args, env = process.env) {
  if (isReadOnlyAdminInvocation(args)) {
    const override = parseTimeoutSeconds(env.VOXELC_GRADLE_ADMIN_TIMEOUT_SEC);
    if (override === 0) return null;
    const sec = override ?? DEFAULT_ADMIN_TIMEOUT_SEC;
    return Math.round(sec * 1000);
  }
  if (isLongRunningClientInvocation(args)) {
    return null;
  }
  const buildSec = parseTimeoutSeconds(env.VOXELC_GRADLE_TIMEOUT_SEC);
  if (buildSec && buildSec > 0) {
    return Math.round(buildSec * 1000);
  }
  return null;
}

export function shouldSkipBuildLock(gradleArgs, explicitNoLock = false) {
  return explicitNoLock || isReadOnlyAdminInvocation(gradleArgs) || isLongRunningClientInvocation(gradleArgs);
}

export function normalizeGradleEnv(baseEnv = process.env) {
  const env = { ...baseEnv };
  const isRealCi = REAL_CI_ENV_KEYS.some((key) => Boolean(env[key]));
  if (!isRealCi && env.VOXELC_KEEP_CI !== '1') {
    for (const key of Object.keys(env)) {
      if (key.toUpperCase() === 'CI') {
        delete env[key];
      }
    }
  }
  return env;
}

export function applyOptionalDaemonFlag(gradleArgs, env = process.env) {
  if (env.VOXELC_GRADLE_NO_DAEMON !== '1') return gradleArgs;
  if (isReadOnlyAdminInvocation(gradleArgs)) return gradleArgs;
  if (gradleArgs.includes('--no-daemon') || gradleArgs.includes('--daemon')) return gradleArgs;
  return ['--no-daemon', ...gradleArgs];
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

export function isProcessAlive(pid) {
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

export function killProcessTree(child, signal = 'SIGTERM') {
  if (!child || child.exitCode !== null || !child.pid) return;
  if (process.platform === 'win32') {
    try {
      execFileSync('taskkill', ['/PID', String(child.pid), '/T', '/F'], {
        stdio: 'ignore',
        windowsHide: true,
      });
      return;
    } catch {
      // Fall back to direct kill if taskkill fails or process already exited.
    }
    try {
      child.kill('SIGKILL');
    } catch {
      // Ignore if already exited.
    }
    return;
  }
  try {
    process.kill(-child.pid, signal);
    return;
  } catch {
    // Fall back to direct child kill when not a process group leader.
  }
  try {
    child.kill(signal);
  } catch {
    // Ignore if already exited.
  }
}

function formatTimeoutHint(timeoutMs, args) {
  const seconds = (timeoutMs / 1000).toFixed(timeoutMs % 1000 === 0 ? 0 : 1);
  const cmdLabel = args.length > 0 ? args.join(' ') : '<gradle>';
  return [
    `run-gradle: timed out after ${seconds}s running "${cmdLabel}" (exit ${TIMEOUT_EXIT_CODE}); terminated child process tree and released lock.`,
    'run-gradle: diagnostic hint — if Gradle hung on --status or daemon connect, check for a wedged GradleDaemon holding ~/.gradle/caches/journal-1.lock or a local loopback socket, and inspect ~/.gradle/daemon/9.8.2/daemon-*.out.log before retrying.',
  ].join('\n');
}

export async function runManagedChild({
  cmd,
  args,
  cwd,
  env,
  timeoutMs = null,
  gradleArgs = [],
  lockPath = null,
  lockToken = null,
  stdio = 'inherit',
  onDiagnostic = (msg) => console.error(msg),
  registerSignalHandlers = true,
}) {
  let released = false;
  const release = () => {
    if (released || !lockPath || !lockToken) return;
    released = true;
    releaseOwnedLock(lockPath, lockToken);
  };

  if (lockPath && lockToken) {
    await acquireLock(lockPath, lockToken, gradleArgs);
  }

  let activeChild = null;
  let forceExitTimer = null;
  let timeoutTimer = null;
  let timedOut = false;

  const onSigInt = () => forwardSignal('SIGINT');
  const onSigTerm = () => forwardSignal('SIGTERM');

  const cleanupHandlers = () => {
    if (timeoutTimer) {
      clearTimeout(timeoutTimer);
      timeoutTimer = null;
    }
    if (forceExitTimer) {
      clearTimeout(forceExitTimer);
      forceExitTimer = null;
    }
    if (registerSignalHandlers) {
      process.off('SIGINT', onSigInt);
      process.off('SIGTERM', onSigTerm);
    }
  };

  const forwardSignal = (sig) => {
    if (activeChild && activeChild.exitCode === null) {
      killProcessTree(activeChild, sig);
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

  if (registerSignalHandlers) {
    process.on('SIGINT', onSigInt);
    process.on('SIGTERM', onSigTerm);
  }

  try {
    return await new Promise((resolve, reject) => {
      let settled = false;
      const finish = (code) => {
        if (settled) return;
        settled = true;
        cleanupHandlers();
        release();
        resolve(code);
      };
      const fail = (err) => {
        if (settled) return;
        settled = true;
        cleanupHandlers();
        release();
        reject(err);
      };

      const child = spawn(cmd, args, {
        cwd,
        env,
        stdio,
        shell: false,
        detached: process.platform !== 'win32',
        windowsHide: true,
      });
      activeChild = child;

      if (timeoutMs && timeoutMs > 0) {
        timeoutTimer = setTimeout(() => {
          timedOut = true;
          killProcessTree(child, 'SIGKILL');
          release();
          onDiagnostic(formatTimeoutHint(timeoutMs, gradleArgs));
          forceExitTimer = setTimeout(() => {
            finish(TIMEOUT_EXIT_CODE);
          }, 2000);
          forceExitTimer.unref();
        }, timeoutMs);
        timeoutTimer.unref();
      }

      child.on('error', fail);
      child.on('exit', (code, signal) => {
        if (timedOut) {
          finish(TIMEOUT_EXIT_CODE);
          return;
        }
        if (signal) finish(128);
        else finish(code ?? 1);
      });
    });
  } finally {
    cleanupHandlers();
    release();
  }
}

const IS_MAIN =
  Boolean(process.argv[1]) &&
  path.resolve(process.argv[1]) === fileURLToPath(import.meta.url);

if (IS_MAIN) {
  const rawArgs = process.argv.slice(2);
  const explicitNoLock = rawArgs.includes('--no-lock');
  const parsedArgs = rawArgs.filter((arg) => arg !== '--no-lock');

  if (parsedArgs.length === 0) {
    console.error('Usage: node scripts/run-gradle.mjs [--no-lock] <gradle tasks/args...>');
    process.exit(1);
  }

  const gradleArgs = applyOptionalDaemonFlag(parsedArgs, process.env);
  const isClient = isLongRunningClientInvocation(gradleArgs);
  const skipBuildLock = shouldSkipBuildLock(gradleArgs, explicitNoLock);
  const lockPath = skipBuildLock ? null : resolveLockPath(REPO_ROOT);
  const lockToken = skipBuildLock ? null : crypto.randomUUID();
  const timeoutMs = resolveTimeoutMs(gradleArgs, process.env);

  if (isClient && !explicitNoLock) {
    console.log('run-gradle: GPU client task detected; delegating mutual exclusion to ~/.voxelc/gpu-client.lock');
  }

  const { env: javaEnv } = buildJavaEnv(REPO_ROOT);
  const env = normalizeGradleEnv(javaEnv);
  const isWin = process.platform === 'win32';
  const cmd = isWin ? getWindowsShell(env) : path.join(REPO_ROOT, 'gradlew');
  const fullArgs = isWin
    ? ['/d', '/s', '/c', 'gradlew.bat', '--console=plain', ...gradleArgs]
    : ['--console=plain', ...gradleArgs];

  const exitCode = await runManagedChild({
    cmd,
    args: fullArgs,
    cwd: REPO_ROOT,
    env,
    timeoutMs,
    gradleArgs,
    lockPath,
    lockToken,
  });

  process.exit(exitCode);
}
