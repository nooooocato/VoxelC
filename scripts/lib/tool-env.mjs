import { execFileSync } from 'node:child_process';
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';

export function isJdk25OrHigher(javaHome) {
  if (!javaHome || !fs.existsSync(javaHome)) return false;
  const releaseFile = path.join(javaHome, 'release');
  if (!fs.existsSync(releaseFile)) return false;
  const text = fs.readFileSync(releaseFile, 'utf8');
  const match = text.match(/^JAVA_VERSION="(\d+)/m);
  return match ? Number(match[1]) >= 25 : false;
}

export function parseJavaHomeFromAgentsLocal(text) {
  const match = text.match(/JAVA_HOME\s*=\s*"([^"]+)"/);
  return match ? match[1] : null;
}

export function resolveMainWorktreeRoot(repoRoot) {
  try {
    const commonDir = execFileSync(
      'git',
      ['-C', repoRoot, 'rev-parse', '--path-format=absolute', '--git-common-dir'],
      { encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'] },
    ).trim();
    if (commonDir) {
      return path.dirname(commonDir);
    }
  } catch {
    // Non-git fallback returns null.
  }
  return null;
}

export function detectJavaHome(repoRoot, env = process.env) {
  if (isJdk25OrHigher(env.VOXELC_JAVA_HOME)) {
    return env.VOXELC_JAVA_HOME;
  }
  const candidateRoots = [repoRoot];
  const mainRoot = resolveMainWorktreeRoot(repoRoot);
  if (mainRoot && path.resolve(mainRoot) !== path.resolve(repoRoot)) {
    candidateRoots.push(mainRoot);
  }
  for (const root of candidateRoots) {
    const localAgents = path.join(root, 'AGENTS.local.md');
    if (fs.existsSync(localAgents)) {
      const candidate = parseJavaHomeFromAgentsLocal(fs.readFileSync(localAgents, 'utf8'));
      if (isJdk25OrHigher(candidate)) {
        return candidate;
      }
    }
  }
  if (isJdk25OrHigher(env.JAVA_HOME)) {
    return env.JAVA_HOME;
  }
  return env.JAVA_HOME || null;
}

export function buildJavaEnv(repoRoot, baseEnv = process.env) {
  const env = { ...baseEnv };
  const javaHome = detectJavaHome(repoRoot, baseEnv);
  if (javaHome) {
    env.JAVA_HOME = javaHome;
    const binDir = path.join(javaHome, 'bin');
    const sep = process.platform === 'win32' ? ';' : ':';
    const pathKey = Object.keys(env).find((key) => key.toLowerCase() === 'path') ?? 'PATH';
    const currentPath = env[pathKey] ?? '';
    env[pathKey] = currentPath ? `${binDir}${sep}${currentPath}` : binDir;
  }
  return { env, javaHome };
}

export function getWindowsShell(env = process.env) {
  const key = Object.keys(env).find((k) => k.toLowerCase() === 'comspec');
  return (key && env[key]) || 'cmd.exe';
}

function fileSha256(filePath) {
  if (!fs.existsSync(filePath)) return null;
  return crypto.createHash('sha256').update(fs.readFileSync(filePath)).digest('hex');
}

export function findLocalNodeBin(repoRoot, toolName) {
  const binName = process.platform === 'win32' ? `${toolName}.cmd` : toolName;
  const localBin = path.join(repoRoot, 'node_modules', '.bin', binName);
  if (fs.existsSync(localBin)) return localBin;

  const mainRoot = resolveMainWorktreeRoot(repoRoot);
  if (mainRoot) {
    const mainBin = path.join(mainRoot, 'node_modules', '.bin', binName);
    const lockA = fileSha256(path.join(repoRoot, 'package-lock.json'));
    const lockB = fileSha256(path.join(mainRoot, 'package-lock.json'));
    if (lockA && lockA === lockB && fs.existsSync(mainBin)) {
      return mainBin;
    }
  }
  return null;
}

export function parseSettingsModules(settingsText) {
  const modules = [];
  for (const line of settingsText.split(/\r?\n/)) {
    const match = line.match(/^\s*include\s+['"]([^'"]+)['"]/);
    if (match) {
      modules.push(match[1]);
    }
  }
  return modules;
}
