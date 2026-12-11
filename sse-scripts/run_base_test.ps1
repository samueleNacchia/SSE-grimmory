param(
    [string]$Phase = "screening",
    [int]$Runs = 1,
    [int]$DurationSeconds = 30,
    [int]$CooldownSeconds = 20,
    [int]$StartupTimeoutSeconds = 900,
    [string]$BaseUrl = "http://localhost:6060",
    [string]$ComposeFile = (Join-Path (Split-Path -Parent $PSScriptRoot) "dev.docker-compose.yml"),
    [string]$SeedSqlPath = (Join-Path $PSScriptRoot "seed_book.sql"),
    [string]$JmxPlanPath = (Join-Path $PSScriptRoot "plans\base_test.jmx"),
    [string]$ResultsDir = (Join-Path $PSScriptRoot "results_screening"),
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

$isAdmin = ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
if (-not $isAdmin) { throw "Esegui PowerShell come Amministratore (richiesto da EnergiBridge)." }

foreach ($path in @($EnergiBridgeExe, $JMeterBat, $JmxPlanPath, $ComposeFile)) {
    if (-not (Test-Path -LiteralPath $path)) { throw "Percorso non trovato: '$path'." }
}

function Test-BackendReady {
    try { $null = Invoke-RestMethod -Uri "$BaseUrl/actuator/health" -TimeoutSec 3; return $true } catch { return $false }
}

# [0/4] Avvio Docker Compose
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

$prevErr = $ErrorActionPreference
$ErrorActionPreference = "Continue"
docker compose -f $ComposeFile stop frontend 2>&1 | Out-Null
$ErrorActionPreference = $prevErr

# [1/4] Attesa Backend
$deadline = (Get-Date).AddSeconds($StartupTimeoutSeconds)
while (-not (Test-BackendReady)) {
    if ((Get-Date) -ge $deadline) { throw "Timeout avvio backend su $BaseUrl dopo ${StartupTimeoutSeconds}s." }
    Start-Sleep -Seconds 30
}

# Seeding opzionale
if ($ResetAndSeed) {
    if (-not (Test-Path -LiteralPath $SeedSqlPath -PathType Leaf)) { throw "File SQL seed non trovato: '$SeedSqlPath'." }
    Write-Host "=== Popolamento Database ===" -ForegroundColor Cyan
    $count = docker compose -f $ComposeFile exec -T backend_db mariadb -h 127.0.0.1 -N -B -ugrimmory -pgrimmory grimmory -e "SELECT COUNT(*) FROM book WHERE id BETWEEN 1 AND 1000;" 2>$null
    if ($LASTEXITCODE -ne 0 -or [int]($count.Trim()) -ne 1000) {
        Get-Content -LiteralPath $SeedSqlPath -Raw | docker compose -f $ComposeFile exec -T backend_db mariadb -h 127.0.0.1 -ugrimmory -pgrimmory grimmory
        Start-Sleep -Seconds 10
    }
}

# [2/4] Setup Admin, Login e Pre-check degli Endpoint
Write-Host "=== [2/4] Setup, Login e Verifica Endpoint ===" -ForegroundColor Cyan
$creds = @{ username = "admin"; password = "AdminPassword123!"; name = "Administrator"; email = "admin@grimmory.local" } | ConvertTo-Json
try { $null = Invoke-RestMethod -Uri "$BaseUrl/api/v1/setup" -Method POST -ContentType "application/json" -Body $creds } catch {}

$loginBody = @{ username = "admin"; password = "AdminPassword123!" } | ConvertTo-Json
$token = (Invoke-RestMethod -Uri "$BaseUrl/api/v1/auth/login" -Method POST -ContentType "application/json" -Body $loginBody).accessToken
if (-not $token) { throw "Token JWT non ottenuto." }

$allTargets = @(
# Area 1: Catalogo e Ricerca
    @{ Name = "books_all";               Path = "/api/v1/books" },
    @{ Name = "books_page";              Path = "/api/v1/books/page" },
    @{ Name = "books_facets";            Path = "/api/v1/books/facets" },
    @{ Name = "books_ids";               Path = "/api/v1/books/ids" },
    @{ Name = "book_detail_1";           Path = "/api/v1/books/1" },
    @{ Name = "book_recommendations_1";  Path = "/api/v1/books/1/recommendations" },
    @{ Name = "app_books";               Path = "/api/v1/app/books" },
    @{ Name = "app_continue_reading";    Path = "/api/v1/app/books/continue-reading" },
    @{ Name = "app_recently_added";      Path = "/api/v1/app/books/recently-added" },

    # Area 2: Statistiche Lettura e Ascolto
    @{ Name = "stats_page_turner";       Path = "/api/v1/user-stats/reading/page-turner-scores" },
    @{ Name = "stats_heatmap";           Path = "/api/v1/user-stats/reading/heatmap" },
    @{ Name = "stats_heatmap_monthly";   Path = "/api/v1/user-stats/reading/heatmap/monthly" },
    @{ Name = "stats_timeline";          Path = "/api/v1/user-stats/reading/timeline" },
    @{ Name = "stats_speed";             Path = "/api/v1/user-stats/reading/speed" },
    @{ Name = "stats_genres";            Path = "/api/v1/user-stats/reading/genres" },
    @{ Name = "stats_completion_race";   Path = "/api/v1/user-stats/reading/completion-race" },
    @{ Name = "stats_session_scatter";   Path = "/api/v1/user-stats/reading/session-scatter" },
    @{ Name = "listen_monthly_pace";     Path = "/api/v1/user-stats/listening/monthly-pace" },
    @{ Name = "listen_finish_funnel";    Path = "/api/v1/user-stats/listening/finish-funnel" },
    @{ Name = "listen_longest_books";    Path = "/api/v1/user-stats/listening/longest-books" },

    # Area 3: Librerie, Autori e Serie
    @{ Name = "libraries";               Path = "/api/v1/libraries" },
    @{ Name = "authors";                 Path = "/api/v1/authors" },
    @{ Name = "app_series";              Path = "/api/v1/app/series" },
    @{ Name = "shelves";                 Path = "/api/v1/shelves" }
)

# Filtra solo gli endpoint che rispondono 200 OK
$validTargets = @()
foreach ($t in $allTargets) {
    try {
        $resp = Invoke-WebRequest -Uri "$BaseUrl$($t.Path)" -Headers @{ Authorization = "Bearer $token" } -TimeoutSec 10
        if ($resp.StatusCode -eq 200) {
            Write-Host "  [OK]   $($t.Path) ($([math]::Round($resp.RawContentLength / 1KB, 2)) KB)" -ForegroundColor Green
            $validTargets += $t
        }
    } catch {
        Write-Host "  [SKIP] $($t.Path) -> Errore/Non disponibile ($($_.Exception.Message))" -ForegroundColor DarkYellow
    }
}

if ($validTargets.Count -eq 0) { throw "Nessun endpoint valido trovato." }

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

# Warm-up rapido JVM
if (-not $SkipWarmup) {
    Write-Host "`n=== Warm-up JVM (15s) ===" -ForegroundColor Yellow
    $warmupJtl = Join-Path $ResultsDir "warmup_${normalizedPhase}_$(Get-Date -Format 'yyyyMMdd_HHmmss').jtl"
    & $JMeterBat -n -t $JmxPlanPath "-Jjwt_token=$token" "-Jhost=$($targetUri.Host)" "-Jport=$($targetUri.Port)" "-Jprotocol=$($targetUri.Scheme)" "-Jduration=15" "-Jendpoint=$($validTargets[0].Path)" "-Jendpoint_label=warmup" -l $warmupJtl | Out-Null
    Start-Sleep -Seconds $CooldownSeconds
}

# [3/4] Esecuzione Screening con EnergiBridge
sc.exe start rapl 2>$null | Out-Null
Start-Sleep -Seconds 2

try {
    $idx = 0
    foreach ($t in $validTargets) {
        $idx++
        $epName = $t.Name
        $epPath = $t.Path

        Write-Host "`n=== [3/4] ($idx/$($validTargets.Count)) [$epName -> $epPath] ($Runs run x ${DurationSeconds}s) ===" -ForegroundColor Cyan
        for ($i = 1; $i -le $Runs; $i++) {
            $token = (Invoke-RestMethod -Uri "$BaseUrl/api/v1/auth/login" -Method POST -ContentType "application/json" -Body $loginBody).accessToken
            $ts = Get-Date -Format "yyyyMMdd_HHmmss_fff"
            $ebCsv = Join-Path $ResultsDir "eb_${normalizedPhase}_${epName}_run${i}_${ts}.csv"
            $jmJtl = Join-Path $ResultsDir "jm_${normalizedPhase}_${epName}_run${i}_${ts}.jtl"

            & $EnergiBridgeExe --interval 200 --output $ebCsv --summary `
                $JMeterBat -n -t $JmxPlanPath "-Jjwt_token=$token" @baseJmeterArgs "-Jendpoint=$epPath" "-Jendpoint_label=$epName" -l $jmJtl

            if ($LASTEXITCODE -ne 0) { throw "Errore nella run $i di $epName." }
            if ($i -lt $Runs) { Start-Sleep -Seconds $CooldownSeconds }
        }
        if ($idx -lt $validTargets.Count) { Start-Sleep -Seconds $CooldownSeconds }
    }
} finally {
    sc.exe stop rapl 2>$null | Out-Null
}

# [4/4] Analisi Python automatica
Write-Host "`n=== [4/4] Generazione classifica consumi ===" -ForegroundColor Green
$venvPython = Join-Path $PSScriptRoot ".venv\Scripts\python.exe"
$pythonCmd = if (Test-Path $venvPython) { $venvPython } else { "python" }

if (Test-Path -LiteralPath $AnalyzeScript) {
    # Passa la cartella results_screening allo script Python
    & $pythonCmd $AnalyzeScript $ResultsDir
}

Write-Host "`n=== Screening completato! Risultati in: $ResultsDir ===" -ForegroundColor Green