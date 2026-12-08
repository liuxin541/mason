<#
.SYNOPSIS
  Run the M1/V0.2/V0.3 preset scenarios and the stage-B BIM scenarios,
  and verify same-seed reproducibility.

.DESCRIPTION
  PRD-PROD v2.8 §15 / §17: m1-smoke-basic, m1-no-fire, m1-edge,
  m1-facilities (FR-13/14 设施闭环), m1-rescue (FR-14/15 动态出口 + 救援队),
  plus stage-B FR-01 BIM imports: bim-minimal (tracked minimal IFC fixture),
  bim-office-1f (real 6.4 MB 一号办公楼1.ifc, storey 1F).
  Each scenario runs $Repeats times; the environment digest and configHash
  must be identical across repeats (eps_metric / AC-04-04 / AC-01-04).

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

$scenarios = @(
    @{ Name = "m1-smoke-basic";    Rel = "scenarios/m1/m1-smoke-basic.json" },
    @{ Name = "m1-no-fire";        Rel = "scenarios/m1/m1-no-fire.json" },
    @{ Name = "m1-edge";           Rel = "scenarios/m1/m1-edge.json" },
    @{ Name = "m1-facilities";     Rel = "scenarios/m1/m1-facilities.json" },
    @{ Name = "m1-rescue";         Rel = "scenarios/m1/m1-rescue.json" },
    @{ Name = "bim-minimal";       Rel = "scenarios/bim/bim-minimal.json" },
    @{ Name = "bim-office-1f";     Rel = "scenarios/bim/bim-office-1f.json" }
)
$failed = $false

foreach ($s in $scenarios) {
    $name   = $s.Name
    $rel    = $s.Rel
    $config = Join-Path $repo ($rel -replace '/', '\')
    if (-not (Test-Path -LiteralPath $config)) {
        Write-Host "[error] missing scenario: $config" -ForegroundColor Red
        $failed = $true
        continue
    }
    $digests = @()
    $hashes  = @()

    for ($i = 1; $i -le $Repeats; $i++) {
        $tag = "r$i"
        Write-Host "[run] $name / $tag"
        $out = & java -cp $cp com.masonfire.cli.Main --config $rel --out $OutRoot --tag $tag 2>&1
        if ($LASTEXITCODE -ne 0) {
            Write-Host "[error] $name / $tag exit=$LASTEXITCODE" -ForegroundColor Red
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
        Write-Host "[PASS] $name : $Repeats runs, digest/hash identical" -ForegroundColor Green
    } else {
        Write-Host "[FAIL] $name : digest variants=$($uniqueDigests.Count) hash variants=$($uniqueHashes.Count) runs=$($digests.Count)" -ForegroundColor Red
        $failed = $true
    }
}

Write-Host ""
if ($failed) {
    Write-Host "[M1+BIM] FAILED" -ForegroundColor Red
    exit 1
}
Write-Host "[M1+BIM] PASS - $($scenarios.Count) scenarios x $Repeats runs reproducible" -ForegroundColor Green
Write-Host "[M1+BIM] outputs: $repo\$OutRoot ; logs: $repo\logs"
exit 0
