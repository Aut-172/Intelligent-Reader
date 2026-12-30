[CmdletBinding()]
param(
    [string]$WindowsApp = (Join-Path $PSScriptRoot '../client/windowsApp/build/install/windowsApp/bin/windowsApp.bat'),
    [switch]$SmokeTest
)

$ErrorActionPreference = 'Stop'
if ($PSVersionTable.PSVersion.Major -lt 7) { throw 'Use PowerShell 7 (pwsh).' }
$packyKey = $env:PACKY_AZURE_API_KEY
if (!$packyKey) { $packyKey = [Environment]::GetEnvironmentVariable('PACKY_AZURE_API_KEY', 'User') }
if (!$packyKey) { throw 'Set PACKY_AZURE_API_KEY before starting the live demo.' }
$serverRoot = (Resolve-Path (Join-Path $PSScriptRoot '../server')).Path
$reader = (Resolve-Path -LiteralPath $WindowsApp).Path
if ([IO.Path]::GetExtension($reader) -notin @('.bat', '.exe')) { throw 'WindowsApp must be a .bat or .exe.' }
$java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin/java.exe' } else { (Get-Command java.exe -ErrorAction Stop).Source }
$javac = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin/javac.exe' } else { (Get-Command javac.exe -ErrorAction Stop).Source }
foreach ($file in @($java, $javac, $reader)) { if (!(Test-Path -LiteralPath $file -PathType Leaf)) { throw "Missing: $file" } }
$versionText = (& $java -version 2>&1) -join ' '
if ($LASTEXITCODE -ne 0 -or $versionText -notmatch 'version "(\d+)\.' -or [int]$Matches[1] -lt 21) { throw 'JDK 21 or newer is required.' }
$pgRoots = @(Get-ChildItem (Join-Path $serverRoot 'target/embedded-pg') -Directory | Where-Object { Test-Path (Join-Path $_.FullName 'bin/initdb.exe') })
if ($pgRoots.Count -ne 1) { throw 'Expected one embedded PostgreSQL binary in server/target/embedded-pg.' }
$bin = Join-Path $pgRoots[0].FullName 'bin'

function New-RandomHex([int]$bytes) {
    $buffer = New-Object byte[] $bytes
    [Security.Cryptography.RandomNumberGenerator]::Fill($buffer)
    [Convert]::ToHexString($buffer).ToLowerInvariant()
}
function Get-AvailablePort([int]$preferred) {
    foreach ($port in @($preferred, 0)) {
        $listener = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, $port)
        try { $listener.Start(); return ([Net.IPEndPoint]$listener.LocalEndpoint).Port }
        catch [Net.Sockets.SocketException] { if ($port -eq 0) { throw } }
        finally { $listener.Stop() }
    }
}
function Start-Child([string]$file, [string[]]$arguments, [hashtable]$variables, [bool]$stripPackyKey = $false) {
    $info = [Diagnostics.ProcessStartInfo]::new()
    $info.FileName = $file
    $info.UseShellExecute = $false
    foreach ($argument in $arguments) { [void]$info.ArgumentList.Add($argument) }
    foreach ($key in $variables.Keys) { $info.Environment[$key] = [string]$variables[$key] }
    if ($stripPackyKey) { [void]$info.Environment.Remove('PACKY_AZURE_API_KEY') }
    [Diagnostics.Process]::Start($info)
}

$sessionRoot = Join-Path (Join-Path $serverRoot 'target') ('reader-live-' + [Guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $sessionRoot | Out-Null
$sid = [Security.Principal.WindowsIdentity]::GetCurrent().User.Value
& icacls.exe $sessionRoot /inheritance:r /grant:r "*${sid}:(OI)(CI)F" | Out-Null
if ($LASTEXITCODE -ne 0) { throw 'Could not restrict demo session directory ACL.' }
$data = Join-Path $sessionRoot 'pgdata'
$pgStarted = $false
$server = $null
try {
    $pgPort = Get-AvailablePort 5432
    $httpPort = Get-AvailablePort 8080
    & (Join-Path $bin 'initdb.exe') -D $data -U reader -A trust --no-instructions | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'PostgreSQL initialization failed.' }
    $dbPassword = New-RandomHex 32
    $createOutput = @("ALTER ROLE reader WITH PASSWORD '$dbPassword';", 'CREATE DATABASE intelligent_reader;', '') |
        & (Join-Path $bin 'postgres.exe') --single -D $data -c 'password_encryption=scram-sha-256' postgres 2>&1
    if ($LASTEXITCODE -ne 0 -or ($createOutput -join ' ') -match 'ERROR:') { throw 'Isolated database creation failed.' }
    [IO.File]::WriteAllText((Join-Path $data 'pg_hba.conf'), "host all all 127.0.0.1/32 scram-sha-256`n")
    $pgLog = Join-Path $sessionRoot 'postgres.log'
    & (Join-Path $bin 'pg_ctl.exe') start -D $data -l $pgLog -o "-h 127.0.0.1 -p $pgPort" -w -t 30
    if ($LASTEXITCODE -ne 0) { throw "PostgreSQL startup failed; inspect $pgLog" }
    $pgStarted = $true

    $jar = Join-Path $serverRoot 'target/reader-server-0.1.0-SNAPSHOT.jar'
    if (!(Test-Path $jar)) {
        $maven = (Get-Command mvn.cmd -ErrorAction Stop).Source
        Push-Location $serverRoot
        try { & $maven -q -DskipTests package; if ($LASTEXITCODE -ne 0) { throw 'Spring Boot build failed.' } }
        finally { Pop-Location }
    }
    if (!(Test-Path $jar)) { throw "Missing built JAR: $jar" }
    $crypto = Join-Path $sessionRoot 'spring-security-crypto.jar'
    $archive = [IO.Compression.ZipFile]::OpenRead($jar)
    try {
        $entry = $archive.Entries | Where-Object { $_.FullName -match '^BOOT-INF/lib/spring-security-crypto-[^/]+\.jar$' } | Select-Object -First 1
        if (!$entry) { throw 'BCrypt dependency missing from Boot JAR.' }
        [IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $crypto)
    } finally { $archive.Dispose() }
    $source = Join-Path $sessionRoot 'DemoHash.java'
    [IO.File]::WriteAllText($source, 'import java.io.*; import org.springframework.security.crypto.bcrypt.BCrypt; public class DemoHash { public static void main(String[] args) throws Exception { System.out.println(BCrypt.hashpw(new BufferedReader(new InputStreamReader(System.in)).readLine(), BCrypt.gensalt(12))); } }')
    & $javac -cp $crypto $source
    if ($LASTEXITCODE -ne 0) { throw 'BCrypt helper compilation failed.' }
    $password = New-RandomHex 32
    $hash = ($password | & $java -cp "$sessionRoot;$crypto" DemoHash | Select-Object -First 1)
    if ($LASTEXITCODE -ne 0 -or $hash -notmatch '^\$2[aby]\$\d{2}\$.{53}$') { throw 'BCrypt generation failed.' }
    $login = 'demo-' + (New-RandomHex 12)
    $variables = @{
        READER_BIND_ADDRESS = '127.0.0.1'; READER_PORT = "$httpPort"
        READER_DB_URL = "jdbc:postgresql://127.0.0.1:$pgPort/intelligent_reader"
        READER_DB_USER = 'reader'; READER_DB_PASSWORD = $dbPassword
        PACKY_AZURE_API_KEY = $packyKey
        READER_DEV_ACCOUNT_ID = [Guid]::NewGuid().ToString()
        READER_DEV_LOGIN = $login; READER_DEV_PASSWORD_HASH = $hash
        READER_AI_DEMO_ENABLED = 'true'; READER_SYNC_ENABLED = 'false'
        READER_SYNC_CURSOR_SECRET = (New-RandomHex 32)
    }
    $server = Start-Child $java @('-jar', $jar) $variables
    $base = "http://127.0.0.1:$httpPort"
    $body = @{ loginName = $login; password = $password; deviceId = [Guid]::NewGuid().ToString(); clientVersion = 'local-demo' } | ConvertTo-Json -Compress
    $deadline = [DateTime]::UtcNow.AddSeconds(120)
    $tokens = $null
    while ([DateTime]::UtcNow -lt $deadline) {
        if ($server.HasExited) { throw "Spring Boot exited with code $($server.ExitCode)." }
        try {
            $tokens = Invoke-RestMethod -Uri "$base/api/v1/session/login" -Method Post -ContentType 'application/json' -Headers @{ 'X-Contract-Version' = '1' } -Body $body -TimeoutSec 3
            if ($tokens.accessToken) { break }
        } catch { Start-Sleep -Seconds 2 }
    }
    $password = $null; $body = $null
    if (!$tokens.accessToken) { throw 'Authenticated server readiness timed out.' }
    $access = [string]$tokens.accessToken
    $headers = @{ 'X-Contract-Version' = '1'; Authorization = "Bearer $access" }
    $current = Invoke-RestMethod -Uri "$base/api/v1/session/current" -Headers $headers -TimeoutSec 5
    if (!$current.sessionId -or $current.sessionId -ne $tokens.sessionId) { throw 'Authenticated readiness failed.' }
    Write-Output "Demo ready: $base; PostgreSQL: 127.0.0.1:$pgPort"

    if ($SmokeTest) {
        $requestId = [Guid]::NewGuid().ToString()
        $version = 'a' * 64
        $proof = @{ granted = $true; revoked = $false; purpose = 'ai_query'; provider = 'packy'; policyVersion = 'packy-document-v1'; documentVersionRefs = @($version); expiresAt = [DateTime]::UtcNow.AddMinutes(10).ToString('o') }
        $evidence = @{ schemaVersion = '1'; policyVersion = 'packy-document-v1'; documentVersionRefs = @($version); snippets = @(@{ evidenceId = 'ev-1'; documentVersionRef = $version; text = 'The synthetic lantern was blue.'; locatorRef = 'page-1' }); consentProof = $proof }
        $queryBody = @{ query = 'What colour was the synthetic lantern?'; taskType = 'question_answering'; outputSchemaVersion = '1'; clientRequestId = $requestId; evidencePackage = $evidence } | ConvertTo-Json -Depth 8 -Compress
        $postHeaders = @{ 'X-Contract-Version' = '1'; Authorization = "Bearer $access"; 'Idempotency-Key' = $requestId }
        $created = Invoke-RestMethod -Uri "$base/api/v1/ai/queries" -Method Post -ContentType 'application/json' -Headers $postHeaders -Body $queryBody -TimeoutSec 10
        if (!$created.queryId) { throw 'AI smoke POST returned no queryId.' }
        $result = $null
        $smokeDeadline = [DateTime]::UtcNow.AddSeconds(75)
        while ([DateTime]::UtcNow -lt $smokeDeadline) {
            $result = Invoke-RestMethod -Uri "$base/api/v1/ai/queries/$($created.queryId)" -Headers $headers -TimeoutSec 5
            if ($result.status -in @('completed', 'failed', 'cancelled')) { break }
            Start-Sleep -Milliseconds 500
        }
        if ($result.status -ne 'completed') { throw "AI smoke did not complete: $($result.status)" }
        Write-Output "AI smoke passed: status=$($result.status), model=$($result.answerSchema.modelProfileRef), citations=$(@($result.answerSchema.citationRefs).Count)"
    }
    Write-Output 'Access expires in 15 minutes; restart for a fresh session.'
    $clientVariables = @{ READER_ACCESS_TOKEN = $access; READER_GATEWAY_URL = $base; READER_ALLOW_DEMO_AI = 'true' }
    if ($reader.EndsWith('.bat', [StringComparison]::OrdinalIgnoreCase)) {
        $client = Start-Child $env:ComSpec @('/d', '/s', '/c', "`"`"$reader`" gui`"") $clientVariables $true
    } else { $client = Start-Child $reader @() $clientVariables $true }
    $access = $null; $tokens = $null
    $client.WaitForExit()
    if ($client.ExitCode -ne 0) { throw "Desktop exited with code $($client.ExitCode)." }
} finally {
    if ($server -and !$server.HasExited) { $server.Kill(); $server.WaitForExit() }
    if ($pgStarted) { & (Join-Path $bin 'pg_ctl.exe') stop -D $data -m immediate -w -t 15 | Out-Null }
    Write-Output "Demo stopped. Isolated database and log: $sessionRoot"
}
