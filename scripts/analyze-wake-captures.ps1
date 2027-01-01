param(
    [string]$CapturesDir = ".\wake-captures",

    [switch]$Pull,

    [switch]$ClearAfterPull,

    [string]$Thresholds = "60,70,75,80,85,90",

    [string]$OutDir = "",

    [string]$AdbPath = ""
)

$ErrorActionPreference = 'Stop'
$repoRoot = Split-Path -Parent $PSScriptRoot

if ($Pull) {
    $pullScript = Join-Path $PSScriptRoot 'pull-wake-captures.ps1'
    $pullArgs = @('-File', $pullScript, '-OutDir', $CapturesDir)
    if ($ClearAfterPull) { $pullArgs += '-ClearAfterPull' }
    if ($AdbPath) { $pullArgs += @('-AdbPath', $AdbPath) }
    & pwsh -NoProfile @pullArgs
    if ($LASTEXITCODE -ne 0) {
        throw "pull-wake-captures.ps1 failed (exit $LASTEXITCODE)"
    }
}

if (-not (Test-Path -LiteralPath $CapturesDir)) {
    throw "Captures directory not found: $CapturesDir (pass -Pull to fetch from a connected device first)"
}
$resolvedCaptures = (Resolve-Path -LiteralPath $CapturesDir).Path
$resolvedOut = if ($OutDir) {
    New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
    (Resolve-Path -LiteralPath $OutDir).Path
} else {
    $resolvedCaptures
}

# Ensure JDK 17 is selected for Gradle
$needJdk17 = $true
if ($env:JAVA_HOME -and (Test-Path -LiteralPath (Join-Path $env:JAVA_HOME 'bin\java.exe'))) {
    $verOut = (& (Join-Path $env:JAVA_HOME 'bin\java.exe') -version 2>&1) -join "`n"
    if ($verOut -match 'version "17\.') {
        $needJdk17 = $false
    }
}
if ($needJdk17) {
    $jdkCandidates = @(
        $(if ($env:LOCALAPPDATA) { Join-Path $env:LOCALAPPDATA 'mise\installs\java\temurin-17' }),
        'C:\Program Files\Eclipse Adoptium\jdk-17*',
        'C:\Program Files\Java\jdk-17*'
    ) | Where-Object { $_ } | ForEach-Object {
        Get-Item -Path $_ -ErrorAction SilentlyContinue
    } | Where-Object { Test-Path -LiteralPath (Join-Path $_.FullName 'bin\java.exe') }
    $jdk17 = $jdkCandidates | Select-Object -First 1
    if ($jdk17) {
        $env:JAVA_HOME = $jdk17.FullName
        $env:PATH = "$($env:JAVA_HOME)\bin;$env:PATH"
    }
}

Push-Location $repoRoot
try {
    .\gradlew.bat :app:testDebugUnitTest `
        --tests "jp.nuits.echomuse.service.WakeCaptureOfflineAnalyzerTest.runCliAnalysisWhenSystemPropertyProvided" `
        "-Dwake.captures.dir=$resolvedCaptures" `
        "-Dwake.analysis.out=$resolvedOut" `
        "-Dwake.analysis.thresholds=$Thresholds"
    if ($LASTEXITCODE -ne 0) {
        throw "Offline wake capture analysis failed (exit $LASTEXITCODE)"
    }
} finally {
    Pop-Location
}
