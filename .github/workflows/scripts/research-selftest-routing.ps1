param([switch]$SelfTest, [string]$SyntaxFile)

if ($SyntaxFile) {
    $tokens = $null
    $errors = $null
    [System.Management.Automation.Language.Parser]::ParseFile($SyntaxFile, [ref]$tokens, [ref]$errors) | Out-Null
    if ($errors.Count) {
        $errors | ForEach-Object { Write-Error $_.Message }
        exit 1
    }
    exit 0
}

# Registered research roots have a dedicated Ubuntu workflow with its required
# arguments and dependencies. Unknown research roots are NOT silently excluded.
function Get-ResearchSelftestWorkflow([string]$File) {
    $path = $File.Replace('\', '/')
    if ($path.StartsWith('experiments/pronunciation-tts/', [StringComparison]::Ordinal)) {
        return 'pronunciation-tts-experiment.yml'
    }
    if ($path.StartsWith('experiments/pronunciation-rank15-onset-sidecar/', [StringComparison]::Ordinal)) {
        return 'pronunciation-rank15-onset-sidecar.yml'
    }
    if ($path.StartsWith('experiments/pronunciation-modern-finals-native/', [StringComparison]::Ordinal)) {
        return 'pronunciation-modern-finals-native.yml'
    }
    if ($path.StartsWith('experiments/pronunciation-basic-cv-native/', [StringComparison]::Ordinal)) {
        return 'pronunciation-basic-cv-native.yml'
    }
    if ($path.StartsWith('experiments/pronunciation-million-reference/', [StringComparison]::Ordinal)) {
        return 'pronunciation-million-reference.yml'
    }
    if ($path.StartsWith('experiments/pronunciation-public-trend-asr/', [StringComparison]::Ordinal)) {
        return 'pronunciation-public-trend-asr.yml'
    }
    foreach ($root in @(
        'tempo-pattern-search', 'whisper-domain', 'compact-token-v2',
        'anonymous-speaker-study', 'hangul-shorthand', 'noise-robust-pattern',
        'dictation-v3-pipeline', 'dictation-background-study'
    )) {
        if ($path.StartsWith("experiments/$root/", [StringComparison]::Ordinal)) {
            return 'tempo-pattern-search.yml'
        }
    }
    # Android-side rank15 uses the pinned Kotlin/JUnit + NumPy/SciPy host job.
    if ($path.StartsWith('android-appbot/experiments/dictation-next/rank15-onset/', [StringComparison]::Ordinal)) {
        return 'rank15-onset-research.yml'
    }
    return $null
}

if ($SelfTest) {
    $cases = @(
        @('experiments/dictation-v3-pipeline/pipeline_v3.py', 'tempo-pattern-search.yml'),
        @('experiments\anonymous-speaker-study\continuity_test.py', 'tempo-pattern-search.yml'),
        @('experiments/pronunciation-tts/normal_tts.py', 'pronunciation-tts-experiment.yml'),
        @('experiments/pronunciation-rank15-onset-sidecar/fetch_original.sh', 'pronunciation-rank15-onset-sidecar.yml'),
        @('experiments/pronunciation-rank15-onset-sidecar/original_artifact.py', 'pronunciation-rank15-onset-sidecar.yml'),
        @('experiments\pronunciation-rank15-onset-sidecar\sidecar.py', 'pronunciation-rank15-onset-sidecar.yml'),
        @('experiments/pronunciation-rank15-onset-sidecar/test_sidecar.py', 'pronunciation-rank15-onset-sidecar.yml'),
        @('experiments/pronunciation-rank15-onset-sidecar-old/test.py', $null),
        @('experiments/pronunciation-modern-finals-native/finals.py', 'pronunciation-modern-finals-native.yml'),
        @('experiments\pronunciation-modern-finals-native\test_finals.py', 'pronunciation-modern-finals-native.yml'),
        @('experiments/pronunciation-modern-finals-native-old/script.py', $null),
        @('experiments/pronunciation-basic-cv-native/basic.py', 'pronunciation-basic-cv-native.yml'),
        @('experiments\pronunciation-basic-cv-native\test_basic.py', 'pronunciation-basic-cv-native.yml'),
        @('experiments/pronunciation-basic-cv-native-old/script.py', $null),
        @('experiments/pronunciation-million-reference/runner.py', 'pronunciation-million-reference.yml'),
        @('experiments\pronunciation-million-reference\catalog.py', 'pronunciation-million-reference.yml'),
        @('experiments/pronunciation-million-reference-old/runner.py', $null),
        @('experiments/pronunciation-public-trend-asr/benchmark.py', 'pronunciation-public-trend-asr.yml'),
        @('experiments/pronunciation-public-trend-asr/test_benchmark.py', 'pronunciation-public-trend-asr.yml'),
        @('experiments\pronunciation-public-trend-asr\prepare_stt.sh', 'pronunciation-public-trend-asr.yml'),
        @('experiments/pronunciation-public-trend-asr/prepare_kotlin.sh', 'pronunciation-public-trend-asr.yml'),
        @('experiments/pronunciation-public-trend-asr-old/script.py', $null),
        @('experiments/pronunciation-tts-old/script.py', $null),
        @('experiments/unknown/script.py', $null),
        @('scripts/normal_tts.py', $null),
        @('android-local-runner/prepare-harness.py', $null),
        @('experimentsX/whisper-domain/script.sh', $null),
        @('android-appbot/experiments/dictation-next/rank15-onset/rerank.py', 'rank15-onset-research.yml'),
        @('android-appbot\experiments\dictation-next\rank15-onset\evaluate.py', 'rank15-onset-research.yml'),
        @('android-appbot/experiments/dictation-next/rank15-onset/run.sh', 'rank15-onset-research.yml'),
        @('android-appbot/experiments/dictation-next/rank15-onset-old/rerank.py', $null),
        @('android-appbot/experiments/dictation-next/other/rerank.py', $null),
        @('experiments/dictation-next/rank15-onset/run.sh', $null)
    )
    foreach ($case in $cases) {
        if ((Get-ResearchSelftestWorkflow $case[0]) -cne $case[1]) {
            throw "Research workflow routing regression: $($case[0])"
        }
    }
    Write-Host 'Research workflow routing self-test PASS'
}
