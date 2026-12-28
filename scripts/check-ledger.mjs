import { execFileSync } from 'node:child_process';
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const SCRIPT_DIR = path.dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = path.resolve(SCRIPT_DIR, '..');

// Locked after human HITL #1 approval of kratos/product.md "## 2. 品味基线".
export const TASTE_BASELINE_SHA256 = '35becf35e82b6dd33aa820de408227645f482ae9a12513bf451db8bb2311ee96';

export const REQUIRED_FILES = Object.freeze([
  'AGENTS.md',
  'kratos/PROTOCOL.md',
  'kratos/tracks.md',
  'kratos/BACKLOG.md',
  'kratos/decisions/ACTIVE.md',
  'kratos/knowledge/index.md',
  'kratos/product.md',
  'kratos/tech-stack.md',
  'kratos/product-ambitions.md',
  'kratos/archive/index.md',
]);

const ABS_DRIVE_RE = /(?<![A-Za-z0-9_])[A-Za-z]:[\\/]/;
const FILE_URI_RE = /file:\/\/\//;
const PLACEHOLDER_RE = /<(?:PROJECT_NAME|PRIMARY_TOOLCHAIN|MODULE_BOUNDARY_OR_CORE_INVARIANTS|PLACEHOLDER)>/;
const PROTOCOL_CMD_PLACEHOLDER_RE = /^-\s+`L[0-4](?:\.5|-perf)?`[^：:]*[：:]\s*`<cmd>`/m;

function walkMarkdown(dir, out = []) {
  if (!fs.existsSync(dir)) return out;
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      walkMarkdown(full, out);
    } else if (entry.name.endsWith('.md')) {
      out.push(full);
    }
  }
  return out;
}

export function stripFencesAndComments(text) {
  const lines = text.split(/\r?\n/);
  const kept = [];
  let fenceChar = null;
  let fenceLen = 0;
  for (const line of lines) {
    const trimmed = line.trimStart();
    if (fenceChar === null) {
      const open = trimmed.match(/^(`{3,})(?!.*`)|^(~{3,})/);
      if (open) {
        const token = open[1] || open[2];
        fenceChar = token[0];
        fenceLen = token.length;
        continue;
      }
      kept.push(line);
    } else {
      const closeRe = new RegExp(`^${fenceChar}{${fenceLen},}[ \\t]*$`);
      if (closeRe.test(trimmed)) {
        fenceChar = null;
        fenceLen = 0;
      }
    }
  }
  return kept
    .join('\n')
    .replace(/(`+)[^\n`]*?\1|<!--[\s\S]*?-->/g, (match, inlineTicks) =>
      inlineTicks ? match : '',
    );
}

export function computeTasteBaselineHash(productFull) {
  if (!fs.existsSync(productFull)) return null;
  const lines = fs.readFileSync(productFull, 'utf8').split(/\r?\n/);
  const startIdx = lines.findIndex((line) => line.startsWith('## 2. 品味基线'));
  if (startIdx < 0) return null;
  let endIdx = lines.length;
  for (let i = startIdx + 1; i < lines.length; i += 1) {
    if (lines[i].startsWith('## ')) {
      endIdx = i;
      break;
    }
  }
  const sectionText = lines.slice(startIdx, endIdx).join('\n').trimEnd();
  return {
    startLine: startIdx + 1,
    endLine: endIdx,
    sha256: crypto.createHash('sha256').update(sectionText, 'utf8').digest('hex'),
  };
}

export function checkLedger(repoRoot, options = {}) {
  const {
    allowTasteEdit = false,
    expectedTasteHash = TASTE_BASELINE_SHA256,
    checkWorktrees = true,
  } = options;
  const errors = [];
  const warnings = [];

  for (const rel of REQUIRED_FILES) {
    if (!fs.existsSync(path.join(repoRoot, rel))) {
      errors.push(`Missing required Kratos file: ${rel}`);
    }
  }

  if (fs.existsSync(path.join(repoRoot, 'conductor'))) {
    errors.push('Legacy conductor/ directory still exists; remove it after Kratos migration.');
  }

  const mdFiles = [
    path.join(repoRoot, 'AGENTS.md'),
    ...walkMarkdown(path.join(repoRoot, 'kratos')),
  ].filter((file) => fs.existsSync(file));

  const linkRe = /\[[^\]]+\]\(([^)#]+)(?:#[^)]+)?\)/g;
  const kratosRoot = path.join(repoRoot, 'kratos');
  const archiveTracksRoot = path.join(kratosRoot, 'archive');

  for (const file of mdFiles) {
    const raw = fs.readFileSync(file, 'utf8');
    const relFile = path.relative(repoRoot, file).replaceAll('\\', '/');
    const dir = path.dirname(file);

    if (ABS_DRIVE_RE.test(raw)) {
      errors.push(`Hygiene violation in ${relFile}: contains machine-local absolute drive path`);
    }
    if (FILE_URI_RE.test(raw)) {
      errors.push(`Hygiene violation in ${relFile}: contains file:/// URI pointer`);
    }
    const cleaned = stripFencesAndComments(raw);
    const cleanedNoInline = cleaned.replace(/(`+)[^\n`]*?\1/g, '');
    if (PLACEHOLDER_RE.test(cleanedNoInline)) {
      errors.push(`Unfilled template placeholder in ${relFile}`);
    }
    if (relFile === 'kratos/PROTOCOL.md' && PROTOCOL_CMD_PLACEHOLDER_RE.test(cleaned)) {
      errors.push('Unfilled <cmd> placeholder in kratos/PROTOCOL.md §5');
    }

    const relFromArchive = path.relative(archiveTracksRoot, file);
    const inArchivedTrackSubdir =
      !relFromArchive.startsWith('..') && relFromArchive.includes(path.sep);
    for (const match of cleanedNoInline.matchAll(linkRe)) {
      const target = match[1].trim();
      if (/^(https?:|mailto:|conversation:)/.test(target)) continue;
      const resolved = path.resolve(dir, target);
      if (!fs.existsSync(resolved)) {
        const relFromKratos = path.relative(kratosRoot, resolved);
        const targetOutsideKratos = relFromKratos.startsWith('..');
        if (inArchivedTrackSubdir && targetOutsideKratos) continue;
        errors.push(`Broken link in ${relFile}: ${target}`);
      }
    }
  }

  // Knowledge cards <= 80 lines
  const knowledgeDir = path.join(repoRoot, 'kratos', 'knowledge');
  if (fs.existsSync(knowledgeDir)) {
    for (const entry of fs.readdirSync(knowledgeDir, { withFileTypes: true })) {
      if (!entry.isFile() || !entry.name.endsWith('.md')) continue;
      const full = path.join(knowledgeDir, entry.name);
      const lines = fs.readFileSync(full, 'utf8').replace(/\n$/, '').split(/\r?\n/).length;
      if (lines > 80) {
        errors.push(`Knowledge card exceeds 80 lines (${lines}): kratos/knowledge/${entry.name}`);
      }
    }
  }

  // ACTIVE.md quota
  const activeRel = 'kratos/decisions/ACTIVE.md';
  const activeFull = path.join(repoRoot, activeRel);
  if (fs.existsSync(activeFull)) {
    const text = fs.readFileSync(activeFull, 'utf8').replace(/<!--[\s\S]*?-->/g, '');
    const match = text.match(/^#\s+.*\(\s*`?(\d+)\s*\/\s*(\d+)`?\s*\)/m);
    if (!match) {
      errors.push(`Missing quota header "(N / CAP)" in ${activeRel}`);
    } else {
      const declared = Number(match[1]);
      const cap = Number(match[2]);
      const actual = [...text.matchAll(/^###\s+\[DEC-[^\]]+\]/gm)].length;
      if (declared !== actual) {
        errors.push(`${activeRel} header count mismatch: declared=${declared}, actual=${actual}`);
      }
      if (actual > cap) {
        errors.push(`${activeRel} exceeds cap: ${actual} > ${cap}`);
      }
    }
  }

  // BACKLOG.md cap
  const backlogRel = 'kratos/BACKLOG.md';
  const backlogFull = path.join(repoRoot, backlogRel);
  if (fs.existsSync(backlogFull)) {
    const text = fs.readFileSync(backlogFull, 'utf8').replace(/<!--[\s\S]*?-->/g, '');
    const capMatch = text.match(/^#\s+.*\(\s*`?cap:\s*(\d+)`?\s*\)/m);
    if (!capMatch) {
      errors.push(`Missing cap header "(cap: N)" in ${backlogRel}`);
    } else {
      const cap = Number(capMatch[1]);
      const tableRows = text
        .split(/\r?\n/)
        .filter((line) => line.startsWith('|'))
        .filter((line) => !/^\|\s*优先级\s*\|/.test(line))
        .filter((line) => !/^\|\s*:?-+:?\s*\|/.test(line)).length;
      if (tableRows > cap) {
        errors.push(`${backlogRel} exceeds cap: ${tableRows} > ${cap}`);
      } else if (cap > 0 && tableRows / cap >= 0.8) {
        warnings.push(`${backlogRel} reached ${tableRows}/${cap} (>= 80%): prune or metabolize soon.`);
      }
    }
  }

  // plan.md red_lock format
  const tracksDir = path.join(repoRoot, 'kratos', 'tracks');
  if (fs.existsSync(tracksDir)) {
    const redLockRe = /\[red_lock\s*:\s*([^\]\n]*)\]/gi;
    const hexShaRe = /^[0-9a-fA-F]{7,40}$/;
    for (const entry of fs.readdirSync(tracksDir, { withFileTypes: true })) {
      if (!entry.isDirectory()) continue;
      const planPath = path.join(tracksDir, entry.name, 'plan.md');
      if (!fs.existsSync(planPath)) continue;
      const cleaned = stripFencesAndComments(fs.readFileSync(planPath, 'utf8'));
      const rel = path.relative(repoRoot, planPath).replaceAll('\\', '/');
      for (const match of cleaned.matchAll(redLockRe)) {
        const rawVal = match[1].trim();
        if (rawVal.toLowerCase() === '<pending>') continue;
        if (!hexShaRe.test(rawVal)) {
          errors.push(
            `Malformed red_lock anchor ${match[0]} in ${rel} (use 7-40 hex SHA or <pending>)`,
          );
        }
      }
    }
  }

  // tracks.md single active track
  const tracksRel = 'kratos/tracks.md';
  const tracksFull = path.join(repoRoot, tracksRel);
  if (fs.existsSync(tracksFull)) {
    const text = fs.readFileSync(tracksFull, 'utf8').replace(/<!--[\s\S]*?-->/g, '');
    const lines = text.split(/\r?\n/);
    const startIdx = lines.findIndex((line) => /^##\s+Active\b/i.test(line.trim()));
    const sectionLines = [];
    if (startIdx >= 0) {
      for (let i = startIdx + 1; i < lines.length; i += 1) {
        if (/^##\s+/.test(lines[i].trim())) break;
        sectionLines.push(lines[i]);
      }
    } else {
      sectionLines.push(...lines);
    }
    let inProgressCount = 0;
    let completedCount = 0;
    for (const rawLine of sectionLines) {
      const trimmed = rawLine.trim();
      if (!trimmed.startsWith('|')) continue;
      const cells = trimmed
        .split('|')
        .slice(1, -1)
        .map((cell) => cell.trim());
      if (cells.length < 3) continue;
      const statusCell = cells[2].replace(/^`+|`+$/g, '').trim();
      if (/^\[~\](\s|$)/.test(statusCell)) inProgressCount += 1;
      else if (/^\[[xX]\](\s|$)/.test(statusCell)) completedCount += 1;
    }
    if (inProgressCount > 1) {
      errors.push(
        `${tracksRel} has ${inProgressCount} active [~] tracks (limit is 1 serial active track)`,
      );
    }
    if (completedCount >= 3) {
      warnings.push(`${tracksRel} has ${completedCount} unarchived [x] tracks; archive settled tracks.`);
    }
  }

  // Taste baseline tamper lock
  if (!allowTasteEdit) {
    const productRel = 'kratos/product.md';
    const info = computeTasteBaselineHash(path.join(repoRoot, productRel));
    if (!info) {
      errors.push(`Missing "## 2. 品味基线" section in ${productRel}`);
    } else if (info.sha256 !== expectedTasteHash) {
      errors.push(
        `${productRel} "## 2. 品味基线" (lines ${info.startLine}-${info.endLine}) sha256 mismatch (expected ${expectedTasteHash.slice(0, 12)}, got ${info.sha256.slice(0, 12)}). Pass --allow-taste-edit only after human approval.`,
      );
    }
  }

  // Orphan worktree radar
  if (checkWorktrees && fs.existsSync(path.join(repoRoot, '.git'))) {
    try {
      const raw = execFileSync('git', ['-C', repoRoot, 'worktree', 'list', '--porcelain'], {
        encoding: 'utf8',
        stdio: ['ignore', 'pipe', 'ignore'],
        timeout: 3000,
      });
      const worktrees = raw
        .split(/\r?\n/)
        .filter((line) => line.startsWith('worktree '))
        .map((line) => line.slice('worktree '.length).trim());
      const extraCount = Math.max(0, worktrees.length - 1);
      if (extraCount > 0) {
        warnings.push(`Detected ${extraCount} extra git worktree(s); prune finished swarm worktrees.`);
      }
    } catch {
      // Non-fatal in minimal non-git environments.
    }
  }

  return { errors, warnings, mdCount: mdFiles.length };
}

const IS_MAIN =
  Boolean(process.argv[1]) &&
  path.resolve(process.argv[1]) === fileURLToPath(import.meta.url);

if (IS_MAIN) {
  const allowTasteEdit = process.argv.includes('--allow-taste-edit');
  const printTasteHash = process.argv.includes('--print-taste-hash');

  if (printTasteHash) {
    const info = computeTasteBaselineHash(path.join(REPO_ROOT, 'kratos', 'product.md'));
    if (!info) {
      console.error('check-ledger: FAIL — missing "## 2. 品味基线" section');
      process.exit(1);
    }
    console.log(info.sha256);
    process.exit(0);
  }

  const { errors, warnings, mdCount } = checkLedger(REPO_ROOT, { allowTasteEdit });
  for (const warn of warnings) {
    console.warn(`check-ledger: WARN - ${warn}`);
  }
  if (errors.length > 0) {
    console.error('check-ledger: FAIL');
    for (const err of errors) {
      console.error(`  - ${err}`);
    }
    process.exit(1);
  }
  console.log(
    `check-ledger: OK (${REQUIRED_FILES.length} required files, ${mdCount} markdown files verified, taste baseline locked)`,
  );
}
