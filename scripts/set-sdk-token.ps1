param(
    [Parameter(Mandatory = $true, Position = 0)]
    [string]$SdkToken,

    [switch]$OpenPairing,

    [string]$AdbPath
)

$ErrorActionPreference = 'Stop'
$trimmed = $SdkToken.Trim()
if ($trimmed -notmatch '^mgst_[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]$') {
    throw "SDKトークンの形式が不正です。gadgets.muse.ai で発行された 48文字の mgst_... トークンを指定してください。"
}

$adb = $null
if ($AdbPath) {
    if (-not (Test-Path -LiteralPath $AdbPath)) {
        throw "指定された adb が見つかりません: $AdbPath"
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
    throw "adb.exe が見つかりません。C:\echo-unlock\platform-tools\adb.exe または Android SDK platform-tools を確認するか、-AdbPath で指定してください。"
}

Write-Host "Echo Show 5 の Echo Muse へ SDKトークンを送信しています..."
$out = (& $adb shell "am broadcast --include-stopped-packages -a jp.nuits.echomuse.ACTION_SET_TOKEN -n jp.nuits.echomuse/.service.AdminCommandReceiver --es token '$trimmed'") -join "`n"
Write-Host $out
if ($out -notmatch 'result=0' -or $out -notmatch 'data="OK:') {
    throw "SDKトークンの設定に失敗しました。Echo Muse がインストールされているか確認してください: $out"
}

if ($OpenPairing) {
    & $adb shell "am start -n jp.nuits.echomuse/.ui.MainActivity" | Out-Null
    Write-Host "BLEペアリング受付（10分間）を開始しています..."
    $pout = (& $adb shell "am broadcast --include-stopped-packages -a jp.nuits.echomuse.ACTION_START_PAIRING -n jp.nuits.echomuse/.service.AdminCommandReceiver") -join "`n"
    Write-Host $pout
    if ($pout -notmatch 'result=0' -or $pout -notmatch 'data="OK:') {
        throw "BLEペアリング受付の開始に失敗しました: $pout"
    }
}
