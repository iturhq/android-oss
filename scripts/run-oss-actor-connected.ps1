param(
    [string]$DeviceSerial = 'emulator-5556',
    [string]$DeviceResource = 'android-api29',
    [string]$ExpectedApiLevel = '29',
    [int]$DeviceSettleSeconds = 0,
    [string]$EmulatorResource = 'android-connected-prod-emulators',
    [string]$AdminPath = (Join-Path (Split-Path (Split-Path $PSScriptRoot -Parent) -Parent) 'admin-web'),
    [string]$TestClass = '',
    [string]$RetainedArtifactDirectory = '',
    [int]$AuthPort = 42005,
    [int]$FirestorePort = 42006,
    [int]$FunctionsPort = 42007,
    [int]$HubPort = 42008,
    [int]$LoggingPort = 42009,
    [int]$WebsocketPort = 42010,
    [int]$EventarcPort = 42011,
    [int]$TasksPort = 42012
)

$ErrorActionPreference = 'Stop'

if (-not $env:ITUR_RESOURCE_LOCK) {
    throw 'ITUR_RESOURCE_LOCK is required to run connected Android tests.'
}

$nodeRelativePath = '.tooling\node-v24.21.0-win-x64\node.exe'
$workspace = Split-Path (Split-Path $PSScriptRoot -Parent) -Parent
while (-not (Test-Path (Join-Path $workspace $nodeRelativePath) -PathType Leaf)) {
    $parent = Split-Path $workspace -Parent
    if ($parent -eq $workspace) {
        throw 'Could not locate the workspace portable Node executable.'
    }
    $workspace = $parent
}
$fixtureRevision = (& git -C $AdminPath rev-parse HEAD).Trim()
if ($LASTEXITCODE -ne 0 -or $fixtureRevision -ne 'b543e16c8460f7b98e84f91fa4b765bfa4c62a74') {
    throw 'Admin fixture must be an isolated checkout at the pinned revision.'
}
if (& git -C $AdminPath status --porcelain --untracked-files=no) {
    throw 'Admin fixture has tracked modifications.'
}
if (-not (Test-Path (Join-Path $AdminPath 'functions\lib\index.js'))) {
    throw 'Build the pinned Admin Functions fixture before running the actor suite.'
}
if (-not (Test-Path (Join-Path $AdminPath 'actor-fixtures\node_modules\firebase-admin'))) {
    throw 'Install the pinned actor fixture dependencies before running the actor suite.'
}
$node = Join-Path $workspace $nodeRelativePath
$env:PATH = "$(Split-Path $node);$env:PATH"
$firebase = Join-Path $AdminPath 'node_modules\firebase-tools\lib\bin\firebase.js'
$firebaseJavaHome = Join-Path $workspace '.tooling\jdk21\jdk-21.0.12.1+1'
$firebaseLog = [System.IO.Path]::GetTempFileName()
$firebaseErrorLog = [System.IO.Path]::GetTempFileName()
$firebaseConfigHome = Join-Path ([System.IO.Path]::GetTempPath()) "itur-firebase-$([Guid]::NewGuid())"
$firebaseConfig = Join-Path $AdminPath ".firebase-etst-$([Guid]::NewGuid().ToString('N')).json"
$fixtureLease = [Guid]::NewGuid().ToString('N')
$firebaseDebugLogs = @('firebase-debug.log', 'firestore-debug.log') | ForEach-Object {
    Join-Path $AdminPath $_
}
$preexistingFirebaseDebugLogs = @($firebaseDebugLogs | Where-Object { Test-Path -LiteralPath $_ })
$failureLogDirectory = Join-Path (Split-Path $PSScriptRoot -Parent) 'build\reports\oss-actor'
$firebaseProcess = $null

$androidLocked = $false
$firebaseLocked = $false
$suiteStarted = $false
$succeeded = $false
$script:LastNativeExitCode = 0

function Acquire-Resource([string]$Resource) {
    & $env:ITUR_RESOURCE_LOCK acquire $Resource
    if ($LASTEXITCODE -ne 0) { throw "Could not acquire $Resource." }
}

function Invoke-Native([string]$Command, [string[]]$Arguments) {
    # Native tools use stderr for ordinary diagnostics. Under Stop PowerShell
    # turns those diagnostics into terminating NativeCommandErrors before their
    # exit code can be assessed. Keep diagnostics visible and retain the native
    # exit code for the caller's explicit check.
    $previousErrorActionPreference = $ErrorActionPreference
    try {
        $ErrorActionPreference = 'Continue'
        & $Command @Arguments
        $script:LastNativeExitCode = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $previousErrorActionPreference
    }
}

function Retain-InstalledApk(
    [string]$PackageName,
    [string]$OutputName,
    [string]$ExpectedApk
) {
    $packagePathOutput = (Invoke-Native 'adb' @('-s', $DeviceSerial, 'shell', 'pm', 'path', $PackageName))
    if ($script:LastNativeExitCode -ne 0) { throw "Could not resolve installed package $PackageName." }
    $packagePaths = @($packagePathOutput -split "`r?`n" | Where-Object { $_ -like 'package:*' })
    if ($packagePaths.Count -ne 1) {
        throw "Expected one installed APK for $PackageName; found $($packagePaths.Count)."
    }

    $devicePath = $packagePaths[0].Substring('package:'.Length).Trim()
    $destination = Join-Path $RetainedArtifactDirectory $OutputName
    Invoke-Native 'adb' @('-s', $DeviceSerial, 'pull', $devicePath, $destination)
    if ($script:LastNativeExitCode -ne 0 -or -not (Test-Path -LiteralPath $destination -PathType Leaf)) {
        throw "Could not retain the installed APK for $PackageName."
    }

    $installedHash = (Get-FileHash -LiteralPath $destination -Algorithm SHA256).Hash
    $expectedHash = (Get-FileHash -LiteralPath $ExpectedApk -Algorithm SHA256).Hash
    if ($installedHash -ne $expectedHash) {
        throw "Installed APK hash for $PackageName differs from the qualified build artifact."
    }
    Write-Output "Installed APK receipt: package=$PackageName; sha256=$installedHash; file=$destination"
}

function Stop-RunnerProcess([int]$ProcessId) {
    $process = Get-Process -Id $ProcessId -ErrorAction SilentlyContinue
    if (-not $process) { return }

    # Use the process tree rather than only the firebase CLI: Firestore and
    # Functions can outlive that CLI after a failed connected test.
    & cmd.exe /c "taskkill.exe /PID $ProcessId /T /F >nul 2>nul"
    if ($LASTEXITCODE -ne 0 -and (Get-Process -Id $ProcessId -ErrorAction SilentlyContinue)) {
        throw "Could not terminate Firebase runner process tree rooted at PID $ProcessId."
    }
}

function Wait-TcpPort([int]$Port, [int]$TimeoutSeconds = 120) {
    $deadline = [DateTime]::UtcNow.AddSeconds($TimeoutSeconds)
    while ([DateTime]::UtcNow -lt $deadline) {
        try {
            $client = [System.Net.Sockets.TcpClient]::new()
            $client.Connect('127.0.0.1', $Port)
            $client.Dispose()
            return
        } catch {
            Start-Sleep -Milliseconds 250
        }
    }
    throw "Timed out waiting for Firebase Emulator Suite port $Port."
}

function Get-PortListeners([int]$Port) {
    @(Get-NetTCPConnection -State Listen -LocalPort $Port -ErrorAction SilentlyContinue |
        Select-Object -ExpandProperty OwningProcess -Unique)
}

function Assert-PortsFree([int[]]$Ports, [int]$TimeoutSeconds = 300) {
    $listeners = foreach ($port in $Ports) {
        foreach ($processId in Get-PortListeners $port) {
            [PSCustomObject]@{
                Port = $port
                ProcessId = $processId
                # Command-line inspection is an operator-only recovery aid;
                # this preflight must still fail safely in restricted hosts.
                CommandLine = '<inspect interactively if recovery is required>'
            }
        }
    }
    if ($listeners) {
        $detail = $listeners | ForEach-Object { "port $($_.Port), PID $($_.ProcessId), command: $($_.CommandLine)" }
        throw "Stale Firebase emulator listener(s) detected before launch: $($detail -join '; ')"
    }
    $deadline = [DateTime]::UtcNow.AddSeconds($TimeoutSeconds)
    do {
        $bindFailure = $null
        foreach ($port in $Ports) {
            # firebase.e2e.json binds the suite explicitly to 127.0.0.1. Do not
            # reject an otherwise usable suite when this host has no IPv6
            # loopback listener support.
            foreach ($address in @([System.Net.IPAddress]::Loopback)) {
                $listener = [System.Net.Sockets.TcpListener]::new($address, $port)
                try {
                    $listener.Start()
                } catch {
                    $bindFailure = "Firebase emulator port $port cannot bind on ${address}: $($_.Exception.Message)"
                    break
                } finally {
                    $listener.Stop()
                }
            }
            if ($bindFailure) { break }
        }
        if (-not $bindFailure) { return }
        if ([DateTime]::UtcNow -ge $deadline) { throw $bindFailure }
        Start-Sleep -Seconds 1
    } while ($true)
}

function Wait-CallableReady([int]$Port, [int]$TimeoutSeconds = 120) {
    Add-Type -AssemblyName System.Net.Http -ErrorAction Stop
    $client = [System.Net.Http.HttpClient]::new()
    $deadline = [DateTime]::UtcNow.AddSeconds($TimeoutSeconds)
    try {
        while ([DateTime]::UtcNow -lt $deadline) {
            $content = [System.Net.Http.StringContent]::new('{"data":{}}', [System.Text.Encoding]::UTF8, 'application/json')
            try {
                $response = $client.PostAsync(
                    "http://127.0.0.1:$Port/demo-itur/us-central1/getMyEntitlement",
                    $content
                ).GetAwaiter().GetResult()
                try {
                    if ([int]$response.StatusCode -eq 401) { return }
                    if ([int]$response.StatusCode -ne 404) {
                        throw "Firebase Functions callable readiness probe returned HTTP $([int]$response.StatusCode), expected 401."
                    }
                } finally {
                    $response.Dispose()
                }
            } finally {
                $content.Dispose()
            }
            Start-Sleep -Milliseconds 250
        }
        throw 'Firebase Functions callable readiness probe did not reach HTTP 401 before its timeout.'
    } finally {
        $client.Dispose()
    }
}


try {
    Acquire-Resource $DeviceResource
    $androidLocked = $true
    Acquire-Resource $EmulatorResource
    $firebaseLocked = $true

    # The Firebase suite also starts Eventarc and Cloud Tasks for Firestore
    # triggers. Reserve every configured port before launch so a concurrent
    # suite cannot make either auxiliary emulator silently choose another port.
    $suitePorts = @($AuthPort, $FirestorePort, $FunctionsPort, $HubPort, $LoggingPort, $WebsocketPort, $EventarcPort, $TasksPort)
    Assert-PortsFree $suitePorts

    Invoke-Native 'adb' @('-s', $DeviceSerial, 'wait-for-device')
    if ($script:LastNativeExitCode -ne 0) { throw "Android device $DeviceSerial is unavailable." }
    $apiLevel = (Invoke-Native 'adb' @('-s', $DeviceSerial, 'shell', 'getprop', 'ro.build.version.sdk')).Trim()
    if ($script:LastNativeExitCode -ne 0) { throw "Could not read Android device $DeviceSerial API level." }
    if ($apiLevel -ne $ExpectedApiLevel) {
        throw "Android device $DeviceSerial is API $apiLevel; API $ExpectedApiLevel is required."
    }
    if ($DeviceSettleSeconds -gt 0) {
        Write-Host "Waiting $DeviceSettleSeconds seconds for Android system package maintenance to settle."
        Start-Sleep -Seconds $DeviceSettleSeconds
    }

    $suiteStarted = $true
    $previousFirebaseJavaHome = $env:JAVA_HOME
    $previousFunctionsDiscoveryTimeout = $env:FUNCTIONS_DISCOVERY_TIMEOUT
    $previousFirebasePath = $env:PATH
    $previousFirebaseConfigHome = $env:XDG_CONFIG_HOME
    $previousActorFixtureLease = $env:ETST_ACTOR_FIXTURE_LEASE
    try {
        New-Item -ItemType Directory -Path $firebaseConfigHome | Out-Null
        $env:JAVA_HOME = $firebaseJavaHome
        $env:FUNCTIONS_DISCOVERY_TIMEOUT = '60000'
        $env:XDG_CONFIG_HOME = $firebaseConfigHome
        $env:ETST_ACTOR_FIXTURE_LEASE = $fixtureLease
        $env:PATH = "$(Join-Path $firebaseJavaHome 'bin');$(Split-Path $node);$previousFirebasePath"
        $config = Get-Content -Raw (Join-Path $AdminPath 'firebase.e2e.json') | ConvertFrom-Json
        $config.emulators.auth.port = $AuthPort
        $config.emulators.firestore.port = $FirestorePort
        $config.emulators.firestore.websocketPort = $WebsocketPort
        $config.emulators.functions.port = $FunctionsPort
        $config.emulators.hub.port = $HubPort
        $config.emulators.logging.port = $LoggingPort
        $config.emulators.eventarc.port = $EventarcPort
        $config.emulators.tasks.port = $TasksPort
        $config | ConvertTo-Json -Depth 50 | Set-Content -Encoding utf8 $firebaseConfig
        $guardian = Join-Path $PSScriptRoot 'firebase-job-guardian.ps1'
        $firebaseProcess = Start-Process 'powershell.exe' -ArgumentList @(
            '-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', ('"' + $guardian + '"'),
            '-Node', ('"' + $node + '"'), '-Firebase', ('"' + $firebase + '"'),
            '-Config', ('"' + $firebaseConfig + '"')
        ) -WorkingDirectory $AdminPath -RedirectStandardOutput $firebaseLog `
            -RedirectStandardError $firebaseErrorLog -WindowStyle Hidden -PassThru
    } finally {
        $env:PATH = $previousFirebasePath
        if ($null -eq $previousFirebaseJavaHome) { Remove-Item Env:JAVA_HOME -ErrorAction SilentlyContinue } else { $env:JAVA_HOME = $previousFirebaseJavaHome }
        if ($null -eq $previousFunctionsDiscoveryTimeout) { Remove-Item Env:FUNCTIONS_DISCOVERY_TIMEOUT -ErrorAction SilentlyContinue } else { $env:FUNCTIONS_DISCOVERY_TIMEOUT = $previousFunctionsDiscoveryTimeout }
        if ($null -eq $previousFirebaseConfigHome) { Remove-Item Env:XDG_CONFIG_HOME -ErrorAction SilentlyContinue } else { $env:XDG_CONFIG_HOME = $previousFirebaseConfigHome }
        if ($null -eq $previousActorFixtureLease) { Remove-Item Env:ETST_ACTOR_FIXTURE_LEASE -ErrorAction SilentlyContinue } else { $env:ETST_ACTOR_FIXTURE_LEASE = $previousActorFixtureLease }
    }
    $AuthPort, $FirestorePort, $FunctionsPort | ForEach-Object { Wait-TcpPort $_ }

    Wait-CallableReady $FunctionsPort
    $env:ANDROID_SERIAL = $DeviceSerial
    $env:JAVA_HOME = 'C:\Program Files\Eclipse Adoptium\jdk-17.0.20.101-hotspot'
    Push-Location (Split-Path $PSScriptRoot -Parent)
    try {
        $gradleArguments = @(':app:connectedLocalDebugAndroidTest', '-PactorTest=true', "-PfirebaseAuthPort=$AuthPort", "-PfirebaseFirestorePort=$FirestorePort", "-PfirebaseFunctionsPort=$FunctionsPort", "-Pandroid.testInstrumentationRunnerArguments.fixtureLease=$fixtureLease", '--no-daemon', '--console=plain')
        if ($TestClass) {
            $gradleArguments += "-Pandroid.testInstrumentationRunnerArguments.class=$TestClass"
        }
        if ($RetainedArtifactDirectory) {
            $gradleArguments += '-Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true'
        }
        Invoke-Native '.\gradlew.bat' $gradleArguments
        if ($script:LastNativeExitCode -ne 0) { throw 'connectedLocalDebugAndroidTest failed.' }
        if ($RetainedArtifactDirectory) {
            New-Item -ItemType Directory -Path $RetainedArtifactDirectory -Force | Out-Null
            try {
                Retain-InstalledApk 'cat.itur.app.oss.local.debug' 'app-local-debug-installed.apk' `
                    (Join-Path (Get-Location) 'app\build\outputs\apk\local\debug\app-local-debug.apk')
                Retain-InstalledApk 'cat.itur.app.oss.local.debug.test' 'app-local-debug-androidTest-installed.apk' `
                    (Join-Path (Get-Location) 'app\build\outputs\apk\androidTest\local\debug\app-local-debug-androidTest.apk')
            } finally {
                foreach ($packageName in @('cat.itur.app.oss.local.debug.test', 'cat.itur.app.oss.local.debug')) {
                    Invoke-Native 'adb' @('-s', $DeviceSerial, 'uninstall', $packageName)
                    if ($script:LastNativeExitCode -ne 0) {
                        Write-Warning "Could not remove retained package $packageName from $DeviceSerial."
                    }
                }
            }
        }
    } finally {
        Pop-Location
    }
    $succeeded = $true
} finally {
    try {
        # Only the process tree launched by this invocation is ours to stop.
        # Port listeners can belong to another session if acquisition failed.
        if ($firebaseProcess -and -not $firebaseProcess.HasExited) {
            Stop-RunnerProcess $firebaseProcess.Id
        }
        if ($suiteStarted) {
            $remainingListeners = @($suitePorts | ForEach-Object { Get-PortListeners $_ })
            if ($remainingListeners) {
                throw "Firebase emulator cleanup left listener process(es): $($remainingListeners -join ', ')."
            }
        }
        if (-not $succeeded) {
            New-Item -ItemType Directory -Path $failureLogDirectory -Force | Out-Null
            $firebaseStdout = Join-Path $failureLogDirectory 'firebase-stdout.log'
            $firebaseStderr = Join-Path $failureLogDirectory 'firebase-stderr.log'
            Copy-Item -LiteralPath $firebaseLog -Destination $firebaseStdout -Force
            Copy-Item -LiteralPath $firebaseErrorLog -Destination $firebaseStderr -Force
            Get-Content -LiteralPath $firebaseStdout, $firebaseStderr
        }
    } finally {
        try {
            Remove-Item $firebaseLog, $firebaseErrorLog, $firebaseConfigHome, $firebaseConfig -Recurse -Force -ErrorAction SilentlyContinue
            $firebaseDebugLogs | Where-Object { $_ -notin $preexistingFirebaseDebugLogs } | ForEach-Object {
                Remove-Item -LiteralPath $_ -Force -ErrorAction SilentlyContinue
            }
        } finally {
            if ($firebaseLocked) { & $env:ITUR_RESOURCE_LOCK release $EmulatorResource }
            if ($androidLocked) { & $env:ITUR_RESOURCE_LOCK release $DeviceResource }
        }
    }
}
