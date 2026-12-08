# 模块对比实验：同一场景分别用 default 与 coordinated 各跑一次，输出关键指标对比。
#
# 用法:
#   ./scripts/compare-modules.ps1                                  # 默认场景 scenarios/m1/m1-coordinated.json
#   ./scripts/compare-modules.ps1 -Scenario scenarios/m1/m1-smoke-basic.json -OutRoot runs/cmp
#
# 说明:
#   - 只改 agents.moduleId / moduleVersion 两个字段，其余配置完全一致，保证可比性；
#   - 输出目录默认在仓库外（$env:TEMP），避免污染工作区；-OutRoot 可显式指定；
#   - 依赖 target/classes 与 mason/repository 的离线依赖。
param(
    [string]$Scenario = "scenarios/m1/m1-coordinated.json",
    [string]$OutRoot = "",
    [int]$Seed = -1,
    [switch]$LegacyExitGate,
    [double]$SpecificFlow = 1.3,
    [switch]$SkipBuild
)

$ErrorActionPreference = "Stop"
$repo = Split-Path -Parent $PSScriptRoot
$mason = Join-Path $repo "mason"
$classes = Join-Path $mason "target\classes"
if ([string]::IsNullOrWhiteSpace($OutRoot)) {
    $OutRoot = Join-Path $env:TEMP ("mason-cmp-" + [DateTime]::Now.ToString("yyyyMMdd-HHmmss"))
}
New-Item -ItemType Directory -Force -Path $OutRoot | Out-Null

if (-not $SkipBuild -and -not (Test-Path (Join-Path $classes "com\masonfire\cli\Main.class"))) {
    Write-Host "[cmp] 编译主源码..."
    Push-Location $repo
    try { & mvn -o -q -pl mason compile } finally { Pop-Location }
}

$jars = (Get-ChildItem -LiteralPath (Join-Path $mason "repository") -Recurse -Filter *.jar |
        ForEach-Object { $_.FullName }) -join ';'
$cp = "$classes;$jars"

$scenarioPath = if ([IO.Path]::IsPathRooted($Scenario)) { $Scenario } else { Join-Path $repo $Scenario }
if (-not (Test-Path $scenarioPath)) { throw "scenario not found: $scenarioPath" }
$raw = Get-Content -LiteralPath $scenarioPath -Raw
if ($Seed -ge 0) {
    $raw = $raw -replace '"seed"\s*:\s*\d+', ('"seed": ' + $Seed)
}

$runs = @(
    @{ Name = "default";     ModuleId = "default";     ModuleVersion = "0.3.2" },
    @{ Name = "coordinated"; ModuleId = "coordinated"; ModuleVersion = "0.4.0" }
)

# 出口通行语义（V1.1 起默认 flow-rate）：-LegacyExitGate 退回 V1.0 容量节流；-SpecificFlow 调比流量 人/(m·s)
$jvmOpts = @()
if ($LegacyExitGate) {
    $jvmOpts += "-Dmason.exitflow.enabled=false"
    Write-Host "[cmp] 出口通行语义: capacity-gated（V1.0 回退，撤离上限 = 出口 cell 数 × 容量）"
} else {
    $jvmOpts += "-Dmason.exitflow.specificFlow=$SpecificFlow"
    Write-Host "[cmp] 出口通行语义: flow-rate, specificFlow=$SpecificFlow 人/(m*s)"
}

$results = @()
foreach ($r in $runs) {
    $cfg = $raw -replace '"moduleId"\s*:\s*"[^"]*"', ('"moduleId": "' + $r.ModuleId + '"')
    $cfg = $cfg -replace '"moduleVersion"\s*:\s*"[^"]*"', ('"moduleVersion": "' + $r.ModuleVersion + '"')
    $cfgPath = Join-Path $OutRoot ("cfg-" + $r.Name + ".json")
    Set-Content -LiteralPath $cfgPath -Value $cfg -Encoding UTF8

    $tag = "cmp-" + $r.Name
    Write-Host "[cmp] run $($r.Name) ..."
    & java @jvmOpts -cp $cp com.masonfire.cli.Main --config $cfgPath --out $OutRoot --tag $tag | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "run failed: $($r.Name) exit=$LASTEXITCODE" }

    $outDir = Get-ChildItem -LiteralPath $OutRoot -Directory -Filter ("*-" + $tag) |
              Sort-Object LastWriteTime -Descending | Select-Object -First 1
    $outJson = Join-Path $outDir.FullName "output.json"
    $j = Get-Content -LiteralPath $outJson -Raw | ConvertFrom-Json
    $m = $j.metrics

    $evacCount = 0
    $flowText = @()
    if ($m.exit_flow) {
        foreach ($p in $m.exit_flow.PSObject.Properties) {
            $flowText += ("{0}:{1}" -f $p.Name, $p.Value)
        }
    }
    # 末帧各 agent 状态 → 已疏散人数（exit_flow 是速率，不能当人数用）
    if ($j.trajectory -and $j.trajectory.Count -gt 0) {
        $lastStep = 0
        foreach ($row in $j.trajectory) { if ($row.step -gt $lastStep) { $lastStep = $row.step } }
        foreach ($row in $j.trajectory) {
            if ($row.step -eq $lastStep -and $row.state -eq "evacuated") { $evacCount++ }
        }
    }
    $rerouteAvg = 0
    if ($m.reroute_count) {
        $vals = @($m.reroute_count.PSObject.Properties | ForEach-Object { [double]$_.Value })
        if ($vals.Count -gt 0) { $rerouteAvg = ($vals | Measure-Object -Average).Average }
    }
    $peak = 0
    if ($m.congestion_density) {
        $peaks = @($m.congestion_density.PSObject.Properties | ForEach-Object { [int]$_.Value })
        if ($peaks.Count -gt 0) { $peak = ($peaks | Measure-Object -Maximum).Maximum }
    }

    $results += [pscustomobject]@{
        module        = $r.Name
        status        = $j.runManifest.simulationStatus
        completion    = if ($null -eq $m.evac_completion_time) { "未完成" } else { [double]$m.evac_completion_time }
        evacuated     = $evacCount
        exitMixed     = ($flowText -join " ")
        rerouteAvg    = [math]::Round($rerouteAvg, 2)
        congestPeak   = $peak
        incapacitated = $m.incapacitated_count
        stuck         = $m.stuck_agent_count
        avgWaiting    = $m.avg_waiting_steps
    }
}

Write-Host ""
$results | Format-Table -AutoSize
Write-Host "[cmp] outputs: $OutRoot"
