$ErrorActionPreference = 'Stop'
$root = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
Push-Location $root
try {
    # 只接受默认服务中已开机的指定模拟器，不在手机上尝试安装。
    if ($env:ADB_SERVER_SOCKET -or $env:ANDROID_ADB_SERVER_ADDRESS -or
        ($env:ANDROID_ADB_SERVER_PORT -and $env:ANDROID_ADB_SERVER_PORT -ne '5037')) {
        throw 'Expected the default localhost ADB server'
    }
    $devices = & (Join-Path $PSScriptRoot 'check-adb.ps1')
    $devices
    if ($devices -notcontains 'emulator-5562 device') { throw 'Expected emulator-5562 in device state' }
    $boot = adb -s emulator-5562 shell getprop sys.boot_completed
    if ($LASTEXITCODE -ne 0 -or "$boot".Trim() -ne '1') { throw 'Emulator boot incomplete' }
    & .\gradlew.bat -PrecoveryValidation=true :app:assembleDebug :app:assembleDebugAndroidTest
    if ($LASTEXITCODE -ne 0) { throw 'Validation build failed' }
    # 复用现有的模拟器、双包名、instrumentation 目标和签名检查。
    $tests = @(
        'com.blitz.downloader.data.BatchTagReviewIntegrationTest#diagnosticEntryKeepsGroupSelectionAndOpensZeroSuggestions'
        'com.blitz.downloader.activity.DiagnosticActivityTest'
        'com.blitz.downloader.data.RecoveryDatabaseTest#migrateV41'
        'com.blitz.downloader.data.DatabaseBackupTest#fileAndAuthorizedStreamRestoreUseValidatedSingleFile'
    )
    & .\tools\recovery\run-emulator-tests.ps1 -Class ($tests -join ',')
} finally {
    Pop-Location
}
