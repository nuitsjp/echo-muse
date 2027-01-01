param(
    [string]$OutDir = ".\wake-captures",

    [switch]$ClearAfterPull,

    [string]$AdbPath
)

$ErrorActionPreference = 'Stop'

$adb = $null
if ($AdbPath) {
    if (-not (Test-Path -LiteralPath $AdbPath)) {
        throw "The specified adb was not found: $AdbPath"
    }
    $adb = (Resolve-Path -LiteralPath $AdbPath).Path
} else {
    $adbCmd = Get-Command adb -ErrorAction SilentlyContinue
    if ($adbCmd) {
        $adb = $adbCmd.Source
    } else {
        $candidates = @(
            'C:\echo-unlock\platform-tools\adb.exe',
            $(if ($env:ANDROID_HOME) { Join-Path $env:ANDROID_HOME 'platform-tools\adb.exe' }),
            $(if ($env:ANDROID_SDK_ROOT) { Join-Path $env:ANDROID_SDK_ROOT 'platform-tools\adb.exe' }),
            $(if ($env:LOCALAPPDATA) { Join-Path $env:LOCALAPPDATA 'Android\Sdk\platform-tools\adb.exe' }),
            'C:\android-sdk\platform-tools\adb.exe'
        ) | Where-Object { $_ -and (Test-Path -LiteralPath $_) }
        $adb = $candidates | Select-Object -First 1
    }
}
if (-not $adb) {
    throw "adb.exe was not found. Check C:\echo-unlock\platform-tools\adb.exe or Android SDK platform-tools, or specify its path with -AdbPath."
}

$statusOut = (& $adb shell "am broadcast --include-stopped-packages -a jp.nuits.echomuse.ACTION_SET_WAKE_CAPTURE -n jp.nuits.echomuse/.service.AdminCommandReceiver") -join "`n"
Write-Host $statusOut

$checkDir = (& $adb shell "run-as jp.nuits.echomuse sh -c 'test -d no_backup/wake-captures/captures && echo OK || echo EMPTY'") -join "`n"
if ($checkDir.Trim() -ne 'OK') {
    Write-Host "No captured wake-word recordings found on the device."
    exit 0
}

New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
$resolvedOut = (Resolve-Path -LiteralPath $OutDir).Path
$tmpTar = Join-Path ([System.IO.Path]::GetTempPath()) ("echo-muse-wake-captures-" + [System.Guid]::NewGuid().ToString("N") + ".tar")

try {
    $psi = [System.Diagnostics.ProcessStartInfo]::new()
    $psi.FileName = $adb
    $psi.Arguments = "exec-out run-as jp.nuits.echomuse tar -cf - -C no_backup/wake-captures ."
    $psi.UseShellExecute = $false
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    $proc = [System.Diagnostics.Process]::Start($psi)
    try {
        $fs = [System.IO.File]::Open($tmpTar, [System.IO.FileMode]::Create, [System.IO.FileAccess]::Write)
        try {
            $proc.StandardOutput.BaseStream.CopyTo($fs)
        } finally {
            $fs.Dispose()
        }
        $stderr = $proc.StandardError.ReadToEnd()
        $proc.WaitForExit()
        if ($proc.ExitCode -ne 0) {
            throw "adb tar export failed (exit $($proc.ExitCode)): $stderr"
        }
    } finally {
        $proc.Dispose()
    }

    if ((Get-Item -LiteralPath $tmpTar).Length -eq 0) {
        throw "Exported archive was empty. Ensure a debuggable Echo Muse APK is installed."
    }

    & tar -xf $tmpTar -C $resolvedOut
    if ($LASTEXITCODE -ne 0) {
        throw "Failed to extract archive to $resolvedOut (tar exit $LASTEXITCODE)"
    }
} finally {
    if (Test-Path -LiteralPath $tmpTar) {
        Remove-Item -LiteralPath $tmpTar -Force -ErrorAction SilentlyContinue
    }
}

$capturesPath = Join-Path $resolvedOut 'captures'
$jsonFiles = if (Test-Path -LiteralPath $capturesPath) {
    Get-ChildItem -LiteralPath $capturesPath -Filter '*.json' | Sort-Object Name
} else {
    @()
}
Write-Host ("Extracted {0} wake-word capture(s) to {1}" -f $jsonFiles.Count, $resolvedOut)

if ($jsonFiles.Count -gt 0) {
    $reasons = @{}
    foreach ($f in $jsonFiles) {
        try {
            $meta = Get-Content -LiteralPath $f.FullName -Raw -Encoding UTF8 | ConvertFrom-Json
            $key = if ($null -eq $meta.call_end_reason -or "$($meta.call_end_reason)" -eq '') { '(none)' } else { "$($meta.call_end_reason)" }
            if (-not $reasons.ContainsKey($key)) { $reasons[$key] = 0 }
            $reasons[$key]++
        } catch {
            if (-not $reasons.ContainsKey('(parse_error)')) { $reasons['(parse_error)'] = 0 }
            $reasons['(parse_error)']++
        }
    }
    Write-Host "Call end reason breakdown:"
    foreach ($entry in ($reasons.GetEnumerator() | Sort-Object Name)) {
        Write-Host ("  {0}: {1}" -f $entry.Key, $entry.Value)
    }
}

if ($ClearAfterPull) {
    Write-Host "Clearing wake-word captures on the device..."
    $clearOut = (& $adb shell "am broadcast --include-stopped-packages -a jp.nuits.echomuse.ACTION_SET_WAKE_CAPTURE -n jp.nuits.echomuse/.service.AdminCommandReceiver --ez clear true") -join "`n"
    Write-Host $clearOut
    if ($clearOut -notmatch 'result=0' -or $clearOut -notmatch 'data="OK:') {
        throw "Failed to clear captures on device: $clearOut"
    }
}
