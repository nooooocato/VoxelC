import { spawn } from 'node:child_process';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { buildJavaEnv } from './lib/tool-env.mjs';

const SCRIPT_DIR = path.dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = path.resolve(SCRIPT_DIR, '..');
const javaArgs = process.argv.slice(2);

if (javaArgs.length === 0) {
  console.error('Usage: node scripts/run-java.mjs <java args...>');
  process.exit(1);
}

const { env, javaHome } = buildJavaEnv(REPO_ROOT);
const javaBinName = process.platform === 'win32' ? 'java.exe' : 'java';
const javaBin = javaHome ? path.join(javaHome, 'bin', javaBinName) : javaBinName;
const hasHeapFlag = javaArgs.some((arg) => arg.startsWith('-Xmx') || arg.startsWith('-Xms'));
const effectiveArgs = hasHeapFlag ? javaArgs : ['-Xms32m', '-Xmx768m', ...javaArgs];

const exitCode = await new Promise((resolve, reject) => {
  const child = spawn(javaBin, effectiveArgs, {
    cwd: REPO_ROOT,
    env,
    stdio: 'inherit',
    shell: false,
  });
  child.on('error', reject);
  child.on('exit', (code, signal) => {
    if (signal) resolve(128);
    else resolve(code ?? 1);
  });
});

process.exit(exitCode);
