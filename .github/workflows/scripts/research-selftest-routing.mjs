#!/usr/bin/env node
// Which dedicated workflow runs the self-test of a research script.
//   --self-test            check the routing table (with a failing control)
//   --route <file>         print the workflow name, or nothing
//   --syntax-file <f.ps1>  parse a PowerShell file without running it
import { spawnSync } from 'node:child_process';
import path from 'node:path';
import assert from 'node:assert/strict';
import { fileURLToPath } from 'node:url';

// Registered research roots have a dedicated Ubuntu workflow with its required
// arguments and dependencies. Unknown research roots are NOT silently excluded.
const ROOT_ROUTES = [
  ['experiments/pronunciation-tts/', 'pronunciation-tts-experiment.yml'],
  ['experiments/pronunciation-rank15-onset-sidecar/', 'pronunciation-rank15-onset-sidecar.yml'],
  ['experiments/pronunciation-modern-finals-native/', 'pronunciation-modern-finals-native.yml'],
  ['experiments/pronunciation-basic-cv-native/', 'pronunciation-basic-cv-native.yml'],
  ['experiments/pronunciation-million-reference/', 'pronunciation-million-reference.yml'],
  ['experiments/pronunciation-public-trend-asr/', 'pronunciation-public-trend-asr.yml'],
  ...[
    'tempo-pattern-search', 'whisper-domain', 'compact-token-v2',
    'anonymous-speaker-study', 'hangul-shorthand', 'noise-robust-pattern',
    'dictation-v3-pipeline', 'dictation-background-study',
    'rank15-representative-opt', 'rank15-dtw-native', 'rank15-dtw-bounds',
    'rank15-dtw-simd', 'rank15-dtw-dedup', 'rank15-dtw-neon',
    'rank15-compact-adapter',
  ].map((root) => [`experiments/${root}/`, 'tempo-pattern-search.yml']),
  // Android-side rank15 uses the pinned Kotlin/JUnit + NumPy/SciPy host job.
  ['android-appbot/experiments/dictation-next/rank15-onset/', 'rank15-onset-research.yml'],
];

export function researchSelftestWorkflow(file) {
  const normalized = file.replaceAll('\\', '/');
  if (normalized === '.github/workflows/scripts/run-rank15-exact-tests.sh') return 'tempo-pattern-search.yml';
  return ROOT_ROUTES.find(([prefix]) => normalized.startsWith(prefix))?.[1] ?? null;
}

const CASES = [
  ['.github/workflows/scripts/run-rank15-exact-tests.sh', 'tempo-pattern-search.yml'],
  ['.github/workflows/scripts/run-rank15-exact-tests.sh-old', null],
  ['experiments/dictation-v3-pipeline/pipeline_v3.py', 'tempo-pattern-search.yml'],
  ['experiments\\anonymous-speaker-study\\continuity_test.py', 'tempo-pattern-search.yml'],
  ['experiments/pronunciation-tts/normal_tts.py', 'pronunciation-tts-experiment.yml'],
  ['experiments/pronunciation-rank15-onset-sidecar/fetch_original.sh', 'pronunciation-rank15-onset-sidecar.yml'],
  ['experiments/pronunciation-rank15-onset-sidecar/original_artifact.py', 'pronunciation-rank15-onset-sidecar.yml'],
  ['experiments\\pronunciation-rank15-onset-sidecar\\sidecar.py', 'pronunciation-rank15-onset-sidecar.yml'],
  ['experiments/pronunciation-rank15-onset-sidecar/test_sidecar.py', 'pronunciation-rank15-onset-sidecar.yml'],
  ['experiments/pronunciation-rank15-onset-sidecar-old/test.py', null],
  ['experiments/pronunciation-modern-finals-native/finals.py', 'pronunciation-modern-finals-native.yml'],
  ['experiments\\pronunciation-modern-finals-native\\test_finals.py', 'pronunciation-modern-finals-native.yml'],
  ['experiments/pronunciation-modern-finals-native-old/script.py', null],
  ['experiments/pronunciation-basic-cv-native/basic.py', 'pronunciation-basic-cv-native.yml'],
  ['experiments\\pronunciation-basic-cv-native\\test_basic.py', 'pronunciation-basic-cv-native.yml'],
  ['experiments/pronunciation-basic-cv-native-old/script.py', null],
  ['experiments/pronunciation-million-reference/runner.py', 'pronunciation-million-reference.yml'],
  ['experiments\\pronunciation-million-reference\\catalog.py', 'pronunciation-million-reference.yml'],
  ['experiments/pronunciation-million-reference-old/runner.py', null],
  ['experiments/pronunciation-public-trend-asr/benchmark.py', 'pronunciation-public-trend-asr.yml'],
  ['experiments/pronunciation-public-trend-asr/test_benchmark.py', 'pronunciation-public-trend-asr.yml'],
  ['experiments\\pronunciation-public-trend-asr\\prepare_stt.sh', 'pronunciation-public-trend-asr.yml'],
  ['experiments/pronunciation-public-trend-asr/prepare_kotlin.sh', 'pronunciation-public-trend-asr.yml'],
  ['experiments/pronunciation-public-trend-asr-old/script.py', null],
  ['experiments/pronunciation-tts-old/script.py', null],
  ['experiments/rank15-representative-opt/test.py', 'tempo-pattern-search.yml'],
  ['experiments\\rank15-representative-opt\\test.py', 'tempo-pattern-search.yml'],
  ['experiments/rank15-representative-opt-old/test.py', null],
  ['experiments/rank15-dtw-native/test.py', 'tempo-pattern-search.yml'],
  ['experiments\\rank15-dtw-native\\test.py', 'tempo-pattern-search.yml'],
  ['experiments/rank15-dtw-native-old/test.py', null],
  ['experiments/rank15-dtw-bounds/test.py', 'tempo-pattern-search.yml'],
  ['experiments\\rank15-dtw-bounds\\test.py', 'tempo-pattern-search.yml'],
  ['experiments/rank15-dtw-bounds-old/test.py', null],
  ['experiments/rank15-dtw-simd/test.py', 'tempo-pattern-search.yml'],
  ['experiments\\rank15-dtw-simd\\test.py', 'tempo-pattern-search.yml'],
  ['experiments/rank15-dtw-simd-old/test.py', null],
  ['experiments/rank15-dtw-dedup/test.py', 'tempo-pattern-search.yml'],
  ['experiments\\rank15-dtw-dedup\\test.py', 'tempo-pattern-search.yml'],
  ['experiments/rank15-dtw-dedup-old/test.py', null],
  ['experiments/rank15-dtw-neon/test.py', 'tempo-pattern-search.yml'],
  ['experiments\\rank15-dtw-neon\\test.py', 'tempo-pattern-search.yml'],
  ['experiments/rank15-dtw-neon-old/test.py', null],
  ['experiments/rank15-compact-adapter/test_compact.py', 'tempo-pattern-search.yml'],
  ['experiments\\rank15-compact-adapter\\test_compact.py', 'tempo-pattern-search.yml'],
  ['experiments/rank15-compact-adapter-old/test.py', null],
  ['experiments/unknown/script.py', null],
  ['scripts/normal_tts.py', null],
  ['android-local-runner/prepare-harness.py', null],
  ['experimentsX/whisper-domain/script.sh', null],
  ['android-appbot/experiments/dictation-next/rank15-onset/rerank.py', 'rank15-onset-research.yml'],
  ['android-appbot\\experiments\\dictation-next\\rank15-onset\\evaluate.py', 'rank15-onset-research.yml'],
  ['android-appbot/experiments/dictation-next/rank15-onset/run.sh', 'rank15-onset-research.yml'],
  ['android-appbot/experiments/dictation-next/rank15-onset-old/rerank.py', null],
  ['android-appbot/experiments/dictation-next/other/rerank.py', null],
  ['experiments/dictation-next/rank15-onset/run.sh', null],
];

function checkRouting(route) {
  for (const [file, workflow] of CASES) {
    assert.equal(route(file), workflow, `Research workflow routing regression: ${file}`);
  }
}

export function routingSelfTest() {
  checkRouting(researchSelftestWorkflow);
  // Failing controls: the table check must reject a router that loses or invents a route.
  assert.throws(() => checkRouting(() => null), assert.AssertionError);
  assert.throws(() => checkRouting((f) => researchSelftestWorkflow(f) ?? 'tempo-pattern-search.yml'), assert.AssertionError);
  console.log('Research workflow routing self-test PASS');
}

// PowerShell scripts can still be committed, and only PowerShell's own parser can
// check their syntax, so this one call starts pwsh to parse (never run) the file.
export function powershellSyntaxCheck(file) {
  const command = [
    "$ErrorActionPreference = 'Stop'",
    '$tokens = $null; $errors = $null',
    '$full = (Resolve-Path -LiteralPath $env:WK_SYNTAX_FILE).ProviderPath',
    '[System.Management.Automation.Language.Parser]::ParseFile($full, [ref]$tokens, [ref]$errors) | Out-Null',
    'if ($errors.Count) { $errors | ForEach-Object { [Console]::Error.WriteLine($_.Message) }; exit 1 }',
    'exit 0',
  ].join('\n');
  const result = spawnSync('pwsh', ['-NoProfile', '-NonInteractive', '-Command', command], {
    env: { ...process.env, WK_SYNTAX_FILE: file }, encoding: 'utf8',
  });
  if (result.error) return { status: 1, output: `pwsh could not start: ${result.error.message}` };
  return { status: result.status ?? 1, output: `${result.stdout}${result.stderr}`.trimEnd() };
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const [mode, file] = process.argv.slice(2);
  if (mode === '--self-test') {
    routingSelfTest();
  } else if (mode === '--route' && file) {
    process.stdout.write(`${researchSelftestWorkflow(file) ?? ''}\n`);
  } else if (mode === '--syntax-file' && file) {
    const { status, output } = powershellSyntaxCheck(file);
    if (output) console.error(output);
    process.exitCode = status;
  } else {
    console.error('usage: research-selftest-routing.mjs --self-test | --route <file> | --syntax-file <file.ps1>');
    process.exitCode = 2;
  }
}
