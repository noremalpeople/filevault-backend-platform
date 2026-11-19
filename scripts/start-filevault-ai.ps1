[CmdletBinding()]
param(
    [string]$DocPilotPath = (Join-Path (Split-Path -Parent (Split-Path -Parent $PSScriptRoot)) 'docpilot-agent'),
    [string]$ConfigPath = (Join-Path (Split-Path -Parent $PSScriptRoot) '.env.local'),
    [ValidateRange(1024, 65535)][int]$PythonPort = 8011,
    [switch]$SkipBuild,
    [switch]$Smoke,
    [switch]$VerifyRestart,
    [switch]$VerifyJournal,
    [switch]$VerifyInFlight,
    [switch]$VerifyCheckpointWindows
)
$ErrorActionPreference = 'Stop'
if (@($Smoke,$VerifyRestart,$VerifyJournal,$VerifyInFlight,$VerifyCheckpointWindows).Where({ $_.IsPresent }).Count -gt 1) {
    throw 'Choose Smoke, VerifyRestart, VerifyJournal, VerifyInFlight, or VerifyCheckpointWindows.'
}
$root = Split-Path -Parent $PSScriptRoot
$doc = (Resolve-Path -LiteralPath $DocPilotPath).Path
$configuration = @{}
foreach ($line in Get-Content -LiteralPath $ConfigPath) {
    if ($line -match '^(FILEVAULT_[A-Z0-9_]+)=(.*)$') { $configuration[$Matches[1]] = $Matches[2] }
}
if (!$configuration.FILEVAULT_AI_KEY -or $configuration.FILEVAULT_AI_KEY.Length -lt 32) {
    throw 'Set FILEVAULT_AI_KEY to at least 32 random characters in the ignored FileVault configuration.'
}
$previous = @{}
function Set-LocalEnvironment($Name, $Value) {
    if (!$previous.ContainsKey($Name)) { $previous[$Name] = [Environment]::GetEnvironmentVariable($Name, 'Process') }
    [Environment]::SetEnvironmentVariable($Name, $Value, 'Process')
}
function Wait-Healthy($Process, $Url) {
    $deadline = [DateTime]::UtcNow.AddSeconds(45)
    while ([DateTime]::UtcNow -lt $deadline -and !$Process.HasExited) {
        try { if ((Invoke-RestMethod $Url -TimeoutSec 2).status -eq 'UP') { return } } catch { }
        Start-Sleep -Milliseconds 350
    }
    throw "Service did not report UP at $Url. Review its local startup logs."
}
$pythonProcess = $null
$javaProcess = $null
Push-Location -LiteralPath $root
try {
    foreach ($entry in $configuration.GetEnumerator()) {
        if ($entry.Value) { Set-LocalEnvironment $entry.Key $entry.Value }
    }
    $javaHome = if ($env:FILEVAULT_JAVA_HOME) { $env:FILEVAULT_JAVA_HOME } else { $env:JAVA_HOME }
    $java = if ($javaHome) { Join-Path $javaHome 'bin/java.exe' } else { (Get-Command java.exe).Source }
    $python = Join-Path $doc '.venv/Scripts/python.exe'
    if (!(Test-Path -LiteralPath $python -PathType Leaf)) { throw 'Create the DocPilot Python 3.12 .venv first.' }
    $version = & $java --version
    if ($LASTEXITCODE -or $version[0] -notmatch '\b21\.'){ throw 'Set FILEVAULT_JAVA_HOME to a Java 21 JDK.' }
    if ($javaHome) { Set-LocalEnvironment 'JAVA_HOME' $javaHome }
    $dbPort = if ($env:FILEVAULT_DB_PORT) { [int]$env:FILEVAULT_DB_PORT } else { 3308 }
    $socket = [Net.Sockets.TcpClient]::new()
    try { $socket.ConnectAsync('127.0.0.1', $dbPort).WaitAsync([TimeSpan]::FromSeconds(3)).GetAwaiter().GetResult() | Out-Null }
    finally { $socket.Dispose() }
    $javaPort = if ($env:FILEVAULT_PORT) { [int]$env:FILEVAULT_PORT } else { 8082 }
    if ($javaPort -eq $PythonPort) { throw 'Use different local Java and Python ports.' }
    function Assert-AvailablePort($Port) {
        $listener = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, $Port)
        try { $listener.Start() } finally { $listener.Stop() }
    }
    Assert-AvailablePort $PythonPort
    Assert-AvailablePort $javaPort
    $dist = Join-Path $root 'frontend/dist'
    $jar = 'backend/target/filevault-backend-0.1.0-SNAPSHOT.jar'
    $log = Join-Path $root ('.local/start-' + [guid]::NewGuid().ToString('N').Substring(0, 8))
    New-Item -ItemType Directory -Force $log | Out-Null
    if (!$SkipBuild) {
        Push-Location frontend
        try {
            & npm.cmd ci
            if ($LASTEXITCODE) { throw 'npm install failed.' }
            & npm.cmd run build
            if ($LASTEXITCODE) { throw 'Vue build failed.' }
        } finally { Pop-Location }
        Push-Location backend
        try {
            & .\mvnw.cmd verify
            if ($LASTEXITCODE) { throw 'Maven verification failed.' }
        } finally { Pop-Location }
    }
    if (!(Test-Path -LiteralPath $jar) -or !(Test-Path -LiteralPath (Join-Path $dist 'index.html'))) {
        throw 'Build FileVault and Vue before using SkipBuild.'
    }
    Set-LocalEnvironment 'FILEVAULT_AI_ENABLED' 'true'
    Set-LocalEnvironment 'FILEVAULT_AI_URL' "http://127.0.0.1:$PythonPort"
    Set-LocalEnvironment 'DOCPILOT_INTERNAL_KEY' $env:FILEVAULT_AI_KEY
    Set-LocalEnvironment 'DOCPILOT_JAVA_AUTHORITY_URL' "http://127.0.0.1:$javaPort/internal/docpilot/verify"
    Set-LocalEnvironment 'FILEVAULT_WEB_ROOT' ([Uri]::new($dist + [IO.Path]::DirectorySeparatorChar)).AbsoluteUri
    if (!$env:FILEVAULT_STORAGE_ROOT) { Set-LocalEnvironment 'FILEVAULT_STORAGE_ROOT' (Join-Path $root '.local/storage') }
    if ($VerifyJournal -or $VerifyInFlight -or $VerifyCheckpointWindows) {
        Set-LocalEnvironment 'FILEVAULT_AI_TEST_JAVA' $java
        Set-LocalEnvironment 'FILEVAULT_AI_TEST_URL' "http://127.0.0.1:$javaPort"
        Set-LocalEnvironment 'FILEVAULT_AI_TEST_DOCPILOT' $doc
        Set-LocalEnvironment 'FILEVAULT_AI_TEST_PYTHON' $python
        $journalOptions = @(if ($VerifyInFlight) { '--in-flight' } elseif ($VerifyCheckpointWindows) { '--checkpoint-windows' })
        & node.exe scripts/verify-journal-restart.mjs @journalOptions
        if ($LASTEXITCODE) { throw 'Durable stream restart verification failed.' }
        return
    }
    $pythonProcess = Start-Process -FilePath $python -WorkingDirectory $doc -PassThru -WindowStyle Hidden `
        -ArgumentList "-m uvicorn app.main:app --host 127.0.0.1 --port $PythonPort --no-access-log" `
        -RedirectStandardOutput (Join-Path $log 'docpilot.log') -RedirectStandardError (Join-Path $log 'docpilot-error.log')
    Wait-Healthy $pythonProcess "http://127.0.0.1:$PythonPort/health/ready"
    if ($VerifyRestart) {
        Set-LocalEnvironment 'FILEVAULT_AI_TEST_JAVA' $java
        Set-LocalEnvironment 'FILEVAULT_AI_TEST_URL' "http://127.0.0.1:$javaPort"
        Set-LocalEnvironment 'FILEVAULT_AI_TEST_DOCPILOT' $doc
        Set-LocalEnvironment 'FILEVAULT_AI_TEST_PYTHON' $python
        & node.exe scripts/verify-ai-restart.mjs
        if ($LASTEXITCODE) { throw 'AI restart verification failed.' }
        return
    }
    $javaProcess = Start-Process -FilePath $java -WorkingDirectory $root -PassThru -WindowStyle Hidden `
        -ArgumentList "-Djava.io.tmpdir=.local -jar $jar" `
        -RedirectStandardOutput (Join-Path $log 'filevault.log') -RedirectStandardError (Join-Path $log 'filevault-error.log')
    Wait-Healthy $javaProcess "http://127.0.0.1:$javaPort/actuator/health"
    Write-Output "FileVault UP at http://127.0.0.1:$javaPort and DocPilot UP on port $PythonPort."
    if (!$Smoke) {
        while (!$javaProcess.HasExited -and !$pythonProcess.HasExited) { Start-Sleep -Seconds 1 }
        throw 'A service exited. Inspect .local/start-* logs and restart.'
    }
} finally {
    foreach ($process in @($javaProcess, $pythonProcess)) {
        if ($process -and !$process.HasExited) { Stop-Process -Id $process.Id; $process.WaitForExit(5000) | Out-Null }
    }
    foreach ($entry in $previous.GetEnumerator()) {
        if ($null -eq $entry.Value) {
            Remove-Item -LiteralPath "Env:$($entry.Key)" -ErrorAction SilentlyContinue
        } else {
            [Environment]::SetEnvironmentVariable($entry.Key, $entry.Value, 'Process')
        }
    }
    Pop-Location
}
