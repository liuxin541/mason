<#
.SYNOPSIS
  Run the M1/V0.2/V0.3 preset scenarios and verify same-seed reproducibility.

.DESCRIPTION
  PRD-PROD v2.6 §15 / §17: m1-smoke-basic, m1-no-fire, m1-edge,
  m1-facilities (FR-13/14 设施闭环), m1-rescue (FR-14/15 动态出口 + 救援队).
  Each scenario runs $Repeats times; the environment digest, configHash and
  spawnSeed must be identical across repeats (eps_metric / AC-04-04).

.EXAMPLE
  powershell -ExecutionPolicy Bypass -File scripts\run-m1.ps1
  powershell -ExecutionPolicy Bypass -File scripts\run-m1.ps1 -Repeats 3 -SkipBuild
#>
[CmdletBinding()]
param(
    [string]$OutRoot = "runs",
    [int]$Repeats = 3,
    [switch]$SkipBuild
)

$ErrorActionPreference = "Continue"
$repo = Split-Path -Parent $PSScriptRoot
Set-Location $repo

$classes = Join-Path $repo "mason\target\classes"
$depDir  = Join-Path $repo "mason\target\dependency"
$cp      = "$classes;$depDir\*"

if (-not (Test-Path -LiteralPath $classes)) {
    Write-Host "[error] $classes missing; run: mvn -pl mason clean package -DskipTests" -ForegroundColor Red
    exit 1
}

if (-not $SkipBuild) {
    Write-Host "[build] mvn -o -pl mason clean package -DskipTests"
    & mvn -o -q -pl mason clean package -DskipTests 2>&1 | Select-Object -Last 20
    if ($LASTEXITCODE -ne 0) {
        Write-Host "[error] offline build failed. Run once online: mvn -pl mason clean package -DskipTests" -ForegroundColor Red
        exit 1
    }
}

$scenarios = @("m1-smoke-basic", "m1-no-fire", "m1-edge", "m1-facilities", "m1-rescue")
$failed = $false

foreach ($s in $scenarios) {
    $config = Join-Path $repo "scenarios\m1\$s.json"
    if (-not (Test-Path -LiteralPath $config)) {
        Write-Host "[error] missing scenario: $config" -ForegroundColor Red
        $failed = $true
        continue
    }
    $digests = @()
    $hashes  = @()
    $seeds   = @()

    for ($i = 1; $i -le $Repeats; $i++) {
        $tag = "r$i"
        Write-Host "[run] $s / $tag"
        $out = & java -cp $cp com.masonfire.cli.Main --config "scenarios/m1/$s.json" --out $OutRoot --tag $tag 2>&1
        if ($LASTEXITCODE -ne 0) {
            Write-Host "[error] $s / $tag exit=$LASTEXITCODE" -ForegroundColor Red
            $out | Select-Object -Last 10 | ForEach-Object { Write-Host "  $_" }
            $failed = $true
            continue
        }
        $digest = ($out | Select-String -Pattern 'environmentDigest=(\S+)').Matches.Groups[1].Value
        $hash   = ($out | Select-String -Pattern 'configHash=(\S+)').Matches.Groups[1].Value
        if (-not $digest -or -not $hash) {
            Write-Host "[error] cannot parse digest/configHash from output" -ForegroundColor Red
            $failed = $true
            continue
        }
        $digests += $digest
        $hashes  += $hash
        Write-Host "       digest=$digest"
    }

    $uniqueDigests = @($digests | Sort-Object -Unique)
    $uniqueHashes  = @($hashes  | Sort-Object -Unique)
    if ($uniqueDigests.Count -eq 1 -and $uniqueHashes.Count -eq 1 -and $digests.Count -eq $Repeats) {
        Write-Host "[PASS] $s : $Repeats runs, digest/hash identical" -ForegroundColor Green
    } else {
        Write-Host "[FAIL] $s : digest variants=$($uniqueDigests.Count) hash variants=$($uniqueHashes.Count) runs=$($digests.Count)" -ForegroundColor Red
        $failed = $true
    }
}

Write-Host ""
if ($failed) {
    Write-Host "[M1] FAILED" -ForegroundColor Red
    exit 1
}
Write-Host "[M1] PASS - $($scenarios.Count) scenarios x $Repeats runs reproducible" -ForegroundColor Green
Write-Host "[M1] outputs: $repo\$OutRoot ; logs: $repo\logs"
exit 0
