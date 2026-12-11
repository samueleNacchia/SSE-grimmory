param(
    [string]$Phase = "baseline",
    [int]$Runs = 3,
    [int]$DurationSeconds = 60,
    [int]$CooldownSeconds = 20,
    [int]$StartupTimeoutSeconds = 900,
    [string]$BaseUrl = "http://localhost:6060",
    [string]$ComposeFile = (Join-Path (Split-Path -Parent $PSScriptRoot) "dev.docker-compose.yml"),
    [string]$SeedSqlPath = (Join-Path $PSScriptRoot "seed_book.sql"),
    [string]$JmxPlanPath = (Join-Path $PSScriptRoot "plans\base_test.jmx"),
    [string]$ResultsDir = (Join-Path $PSScriptRoot "results_top3"),
    [string]$AnalyzeScript = (Join-Path $PSScriptRoot "analyze_endpoints.py"),
    [string]$EnergiBridgeExe = "C:\Developing\energibridge\energibridge.exe",
    [string]$JMeterBat = "C:\Developing\JMeter\apache-jmeter-5.6.3\apache-jmeter-5.6.3\bin\jmeter.bat",
    [switch]$ForceRebuild,
    [switch]$ResetAndSeed,
    [switch]$CleanResults,
    [switch]$SkipWarmup
)

$ErrorActionPreference = "Stop"
$env:JVM_ARGS = "--sun-misc-unsafe-memory-access=allow"
$normalizedPhase = $Phase.Trim().ToLower()
$BaseUrl = $BaseUrl.TrimEnd("/")

# Verifica privilegi di Amministratore (richiesto dal driver RAPL di EnergiBridge)
$isAdmin = ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
if (-not $isAdmin) { throw "Esegui PowerShell come Amministratore (richiesto da EnergiBridge)." }

foreach ($path in @($EnergiBridgeExe, $JMeterBat, $JmxPlanPath, $ComposeFile)) {
    if (-not (Test-Path -LiteralPath $path)) { throw "Percorso non trovato: '$path'." }
}

function Test-BackendReady {
    try { $null = Invoke-RestMethod -Uri "$BaseUrl/actuator/health" -TimeoutSec 3; return $true } catch { return $false }
}

# [0/4] Avvio Docker Compose (solo backend_db e backend)
if ($ForceRebuild) {
    Write-Host "=== [0/4] ForceRebuild: ricostruzione del solo backend ===" -ForegroundColor Cyan
    docker compose -f $ComposeFile stop backend
    docker compose -f $ComposeFile rm -f backend
    docker compose -f $ComposeFile build --no-cache backend
    if ($LASTEXITCODE -ne 0) { throw "Build del backend fallita." }
    docker compose -f $ComposeFile up -d backend_db backend
} elseif (-not (Test-BackendReady)) {
    Write-Host "=== [0/4] Avvio backend_db e backend ===" -ForegroundColor Cyan
    docker compose -f $ComposeFile up -d --build backend_db backend
} else {
    Write-Host "=== [0/4] Backend già attivo su $BaseUrl ===" -ForegroundColor Green
}

# Spegne il frontend se attivo per evitare interferenze energetiche
$prevErr = $ErrorActionPreference
$ErrorActionPreference = "Continue"
docker compose -f $ComposeFile stop frontend 2>&1 | Out-Null
$ErrorActionPreference = $prevErr

# [1/4] Attesa avvio Backend
$deadline = (Get-Date).AddSeconds($StartupTimeoutSeconds)
while (-not (Test-BackendReady)) {
    if ((Get-Date) -ge $deadline) { throw "Timeout avvio backend su $BaseUrl dopo ${StartupTimeoutSeconds}s." }
    $remaining = [math]::Round(($deadline - (Get-Date)).TotalSeconds)
    Write-Host "In attesa di Spring Boot e MariaDB... (timeout tra ${remaining}s)" -ForegroundColor Yellow
    Start-Sleep -Seconds 30
}

# Seeding opzionale
if ($ResetAndSeed) {
    if (-not (Test-Path -LiteralPath $SeedSqlPath -PathType Leaf)) { throw "File SQL seed non trovato: '$SeedSqlPath'." }
    Write-Host "=== Popolamento Database (1.000 libri) ===" -ForegroundColor Cyan
    $count = docker compose -f $ComposeFile exec -T backend_db mariadb -h 127.0.0.1 -N -B -ugrimmory -pgrimmory grimmory -e "SELECT COUNT(*) FROM book WHERE id BETWEEN 1 AND 1000;" 2>$null
    if ($LASTEXITCODE -ne 0 -or [int]($count.Trim()) -ne 1000) {
        Get-Content -LiteralPath $SeedSqlPath -Raw | docker compose -f $ComposeFile exec -T backend_db mariadb -h 127.0.0.1 -ugrimmory -pgrimmory grimmory
        Start-Sleep -Seconds 10
    }
}

# [2/4] Setup Admin, Login e Smoke Test
Write-Host "=== [2/4] Setup, Login e Smoke Test ===" -ForegroundColor Cyan
$creds = @{ username = "admin"; password = "AdminPassword123!"; name = "Administrator"; email = "admin@grimmory.local" } | ConvertTo-Json
try { $null = Invoke-RestMethod -Uri "$BaseUrl/api/v1/setup" -Method POST -ContentType "application/json" -Body $creds } catch {}

$loginBody = @{ username = "admin"; password = "AdminPassword123!" } | ConvertTo-Json
$token = (Invoke-RestMethod -Uri "$BaseUrl/api/v1/auth/login" -Method POST -ContentType "application/json" -Body $loginBody).accessToken
if (-not $token) { throw "Token JWT non ottenuto." }

# Top 3 endpoint emersi dallo screening
$targets = @(
    @{ Name = "books_all";  Path = "/api/v1/books" },
    @{ Name = "app_books";  Path = "/api/v1/app/books" },
    @{ Name = "app_series"; Path = "/api/v1/app/series" }
)

foreach ($t in $targets) {
    $resp = Invoke-WebRequest -Uri "$BaseUrl$($t.Path)" -Headers @{ Authorization = "Bearer $token" }
    Write-Host "  [OK] GET $($t.Path) -> Status $($resp.StatusCode) ($([math]::Round($resp.RawContentLength / 1KB, 2)) KB)" -ForegroundColor Green
}

$targetUri = [System.Uri]$BaseUrl
$baseJmeterArgs = @(
    "-Jhost=$($targetUri.Host)",
    "-Jport=$($targetUri.Port)",
    "-Jprotocol=$($targetUri.Scheme)",
    "-Jduration=$DurationSeconds"
)

New-Item -ItemType Directory -Path $ResultsDir -Force | Out-Null
if ($CleanResults) {
    Get-ChildItem -Path $ResultsDir -Filter "*_${normalizedPhase}_*" -File | Remove-Item -Force
}

# Warm-up JVM (15s su ciascuno dei 3 endpoint per scaldare JIT e cache DB)
if (-not $SkipWarmup) {
    Write-Host "`n=== Warm-up JVM & DB (15s per endpoint) ===" -ForegroundColor Yellow
    foreach ($t in $targets) {
        $warmupJtl = Join-Path $ResultsDir "warmup_${normalizedPhase}_$($t.Name)_$(Get-Date -Format 'yyyyMMdd_HHmmss').jtl"
        & $JMeterBat -n -t $JmxPlanPath "-Jjwt_token=$token" "-Jhost=$($targetUri.Host)" "-Jport=$($targetUri.Port)" "-Jprotocol=$($targetUri.Scheme)" "-Jduration=15" "-Jendpoint=$($t.Path)" "-Jendpoint_label=warmup_$($t.Name)" -l $warmupJtl | Out-Null
    }
    Start-Sleep -Seconds $CooldownSeconds
}

# [3/4] Esecuzione Benchmark Isolato per Endpoint
sc.exe start rapl 2>$null | Out-Null
Start-Sleep -Seconds 2

try {
    foreach ($t in $targets) {
        $epName = $t.Name
        $epPath = $t.Path

        Write-Host "`n=== [3/4] Benchmark [$normalizedPhase | $epName ($epPath)] ($Runs run x ${DurationSeconds}s) ===" -ForegroundColor Cyan
        for ($i = 1; $i -le $Runs; $i++) {
            $token = (Invoke-RestMethod -Uri "$BaseUrl/api/v1/auth/login" -Method POST -ContentType "application/json" -Body $loginBody).accessToken
            $ts = Get-Date -Format "yyyyMMdd_HHmmss_fff"
            $ebCsv = Join-Path $ResultsDir "eb_${normalizedPhase}_${epName}_run${i}_${ts}.csv"
            $jmJtl = Join-Path $ResultsDir "jm_${normalizedPhase}_${epName}_run${i}_${ts}.jtl"

            Write-Host "--- Run $i/$Runs [$normalizedPhase | $epName] ---" -ForegroundColor Magenta
            & $EnergiBridgeExe --interval 200 --output $ebCsv --summary `
                $JMeterBat -n -t $JmxPlanPath "-Jjwt_token=$token" @baseJmeterArgs "-Jendpoint=$epPath" "-Jendpoint_label=$epName" -l $jmJtl

            if ($LASTEXITCODE -ne 0) { throw "Errore nella run $i di $epName." }
            if ($i -lt $Runs) { Start-Sleep -Seconds $CooldownSeconds }
        }
        if ($t -ne $targets[-1]) { Start-Sleep -Seconds $CooldownSeconds }
    }
} finally {
    sc.exe stop rapl 2>$null | Out-Null
}

# [4/4] Analisi Python automatica
Write-Host "`n=== [4/4] Avvio analisi risultati ===" -ForegroundColor Green
$venvPython = Join-Path $PSScriptRoot ".venv\Scripts\python.exe"
$pythonCmd = if (Test-Path $venvPython) { $venvPython } else { "python" }

if (Test-Path -LiteralPath $AnalyzeScript) {
    & $pythonCmd $AnalyzeScript $ResultsDir
} else {
    Write-Host "[WARN] Script di analisi non trovato: '$AnalyzeScript'" -ForegroundColor Yellow
}

Write-Host "`n=== Benchmark [$normalizedPhase] completato! File salvati in: $ResultsDir ===" -ForegroundColor Green