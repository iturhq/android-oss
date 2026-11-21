param(
    [string]$DeviceSerial = 'emulator-5554',
    [Parameter(Mandatory=$true)][string]$AdminPath,
    [string]$TestClass = 'cat.itur.app.FirebaseActorSignInTest',
    [string]$RetainedArtifactDirectory = ''
)

$ErrorActionPreference = 'Stop'

$runnerArguments = @{
    DeviceSerial = $DeviceSerial
    DeviceResource = 'android-api36'
    ExpectedApiLevel = '36'
    # A new Play Store AVD finishes bundled Play services installation and
    # dex-optimization after boot, which force-stops dependent app processes.
    DeviceSettleSeconds = 90
    EmulatorResource = 'android-connected-prod-emulators'
    AdminPath = $AdminPath
    TestClass = $TestClass
    RetainedArtifactDirectory = $RetainedArtifactDirectory
}

# Every run uses fresh guest data without changing the shared Modern AVD.
# Keep the canonical resource name and port so this registry shares its lock.
$npmRelativePath = '.tooling\node-v24.21.0-win-x64\npm.cmd'
$workspace = Split-Path (Split-Path $PSScriptRoot -Parent) -Parent
while (-not (Test-Path (Join-Path $workspace $npmRelativePath) -PathType Leaf)) {
    $parent = Split-Path $workspace -Parent
    if ($parent -eq $workspace) { throw 'Could not locate the workspace portable npm executable.' }
    $workspace = $parent
}
$taskAvdHome = Join-Path ([IO.Path]::GetTempPath()) ("itur-oss-avd-$([guid]::NewGuid().ToString('N'))")
$taskAvd = Join-Path $taskAvdHome 'ETST6D9A.avd'
$registryPath = Join-Path $taskAvdHome 'resources.json'
$oldAvdHome = $env:ANDROID_AVD_HOME
$oldRegistry = $env:ITUR_RESOURCE_REGISTRY
$oldAndroidHome = $env:ANDROID_HOME
$oldJavaHome = $env:JAVA_HOME
$oldPath = $env:PATH
try {
    $sdkRoot = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } elseif ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } else { Join-Path $env:LOCALAPPDATA 'Android\Sdk' }
    $nodeHome = Split-Path (Join-Path $workspace $npmRelativePath) -Parent
    $npm = Join-Path $workspace $npmRelativePath
    $systemImage = Join-Path $sdkRoot 'system-images\android-36\google_apis_playstore\x86_64\system.img'
    foreach ($required in @(
        $npm,
        $systemImage,
        (Join-Path $AdminPath 'package-lock.json'),
        (Join-Path $AdminPath 'functions\package-lock.json'),
        (Join-Path $AdminPath 'actor-fixtures\package-lock.json')
    )) {
        if (-not (Test-Path -LiteralPath $required -PathType Leaf)) { throw "Actor preflight input is missing: $required" }
    }
    $env:ANDROID_HOME = $sdkRoot
    $env:JAVA_HOME = 'C:\Program Files\Eclipse Adoptium\jdk-17.0.20.101-hotspot'
    $env:PATH = "$nodeHome;$oldPath"
    Push-Location $AdminPath
    try {
        & $npm ci --ignore-scripts
        if ($LASTEXITCODE -ne 0) { throw 'Admin fixture dependency install failed.' }
        & $npm ci --prefix functions --ignore-scripts
        if ($LASTEXITCODE -ne 0) { throw 'Admin Functions dependency install failed.' }
        & $npm ci --prefix actor-fixtures --ignore-scripts
        if ($LASTEXITCODE -ne 0) { throw 'Actor fixture dependency install failed.' }
        & $npm --prefix functions run build
        if ($LASTEXITCODE -ne 0) { throw 'Admin Functions fixture build failed.' }
        & $npm --prefix actor-fixtures test
        if ($LASTEXITCODE -ne 0) { throw 'Actor fixture unit tests failed.' }
    } finally { Pop-Location }
    Push-Location (Split-Path $PSScriptRoot -Parent)
    try {
        & .\gradlew.bat :app:assembleLocalDebug :app:assembleLocalDebugAndroidTest `
            -PactorTest=true -PfirebaseAuthPort=42005 -PfirebaseFirestorePort=42006 `
            -PfirebaseFunctionsPort=42007 --no-daemon --console=plain
        if ($LASTEXITCODE -ne 0) { throw 'Actor APK preflight failed.' }
    } finally { Pop-Location }
    New-Item -ItemType Directory -Path $taskAvd -Force | Out-Null
    $skinPath = Join-Path $sdkRoot 'skins\pixel_6a'
    if (-not (Test-Path -LiteralPath $skinPath -PathType Container)) { throw "Pixel 6a emulator skin is missing: $skinPath" }
    $profile = [IO.File]::ReadAllText((Join-Path $PSScriptRoot 'oss-actor-avd.ini'))
    [IO.File]::WriteAllText((Join-Path $taskAvd 'config.ini'), "$profile`nskin.path=$skinPath`n", [Text.UTF8Encoding]::new($false))
    [IO.File]::WriteAllText((Join-Path $taskAvdHome 'ETST6D9A.ini'), "avd.ini.encoding=UTF-8`npath=$taskAvd`ntarget=android-36`n", [Text.UTF8Encoding]::new($false))
    $registry = Get-Content -Raw (Join-Path $workspace 'product\scripts\resources.json') | ConvertFrom-Json
    $resource = @($registry.resources | Where-Object name -eq 'android-api36')
    if ($resource.Count -ne 1) { throw 'Expected exactly one canonical android-api36 resource.' }
    $resource[0].probe.start.avd = 'ETST6D9A'
    $registry | ConvertTo-Json -Depth 50 | Set-Content -Encoding utf8 $registryPath
    $env:ANDROID_AVD_HOME = $taskAvdHome
    $env:ITUR_RESOURCE_REGISTRY = $registryPath
    & (Join-Path $PSScriptRoot 'run-oss-actor-connected.ps1') @runnerArguments
} finally {
    if ($null -eq $oldJavaHome) { Remove-Item Env:JAVA_HOME -ErrorAction SilentlyContinue } else { $env:JAVA_HOME = $oldJavaHome }
    if ($null -eq $oldAndroidHome) { Remove-Item Env:ANDROID_HOME -ErrorAction SilentlyContinue } else { $env:ANDROID_HOME = $oldAndroidHome }
    $env:PATH = $oldPath
    if ($null -eq $oldAvdHome) { Remove-Item Env:ANDROID_AVD_HOME -ErrorAction SilentlyContinue } else { $env:ANDROID_AVD_HOME = $oldAvdHome }
    if ($null -eq $oldRegistry) { Remove-Item Env:ITUR_RESOURCE_REGISTRY -ErrorAction SilentlyContinue } else { $env:ITUR_RESOURCE_REGISTRY = $oldRegistry }
    if (Test-Path -LiteralPath $taskAvdHome) {
        $resolved = (Resolve-Path -LiteralPath $taskAvdHome).Path
        if (-not $resolved.StartsWith([IO.Path]::GetFullPath([IO.Path]::GetTempPath()), [StringComparison]::OrdinalIgnoreCase) -or
            (Split-Path $resolved -Leaf) -notlike 'itur-oss-avd-*') { throw "Unsafe AVD cleanup target: $resolved" }
        Remove-Item -LiteralPath $resolved -Recurse -Force
    }
}
