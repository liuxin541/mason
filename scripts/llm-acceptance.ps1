#Requires -Version 7.0
<#
V1.3 LLM 能力层统一验收（三条线：实时分析师 / LLM 指挥员 / 场景生成器）。

用法（先设置 MASON_LLM_API_KEY 等环境变量，脚本不接触、不打印 key 内容）：
  pwsh -File scripts/llm-acceptance.ps1
  pwsh -File scripts/llm-acceptance.ps1 -Port 18103 -Scenario scenarios/m1/m1-coordinated.json

行为：复制场景到临时目录（不写仓库）→ 自启 SimHttpServer → 逐条走 HTTP 验收 →
写 <OutDir>/acceptance-summary.json → 停服务。可选真机臂（LLM 指挥员）标记 informational，
不通过不阻断总体结论（模型输出具有随机性，核心结论看分析/规则基线/场景生成三条）。
退出码：0 全部核心项通过；1 存在失败；2 前置条件不满足（未配置 key / 未构建）。
#>
param(
    [int]$Port = 18103,
    [string]$Scenario = 'scenarios/m1/m1-coordinated.json',
    [string]$OutDir = (Join-Path $env:TEMP 'mason-llm-acceptance'),
    [string]$Requirement = '一个 16m×12m 的开放办公室，20 人，北侧和南侧各一个 1.2m 宽的出口，起火点在东北角，热释放 800kW，用默认模块，最大步数 300。'
)

$ErrorActionPreference = 'Stop'
$repo = Split-Path -Parent $PSScriptRoot
$java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin\java.exe' } else { 'java' }

# ---------- 前置检查 ----------
$key = $env:MASON_LLM_API_KEY
if ([string]::IsNullOrWhiteSpace($key) -or $key -eq 'off') {
    Write-Host '前置条件失败：未设置 MASON_LLM_API_KEY（或为 off）。请先配置环境变量后重试。' -ForegroundColor Red
    exit 2
}
$cp = "$repo\mason\target\classes;$repo\mason\target\dependency\*"
if (-not (Test-Path "$repo\mason\target\classes") -or -not (Test-Path "$repo\mason\target\dependency")) {
    Write-Host '前置条件失败：缺少 mason/target/classes 或 mason/target/dependency。先执行 mvn -o -pl mason package -DskipTests。' -ForegroundColor Red
    exit 2
}
$scenSrc = Join-Path $repo $Scenario
if (-not (Test-Path $scenSrc)) { Write-Host "前置条件失败：场景不存在 $scenSrc" -ForegroundColor Red; exit 2 }

New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
$scenDir = Join-Path $OutDir 'scenarios'
$runDir = Join-Path $OutDir 'runs'
if (Test-Path $scenDir) { Remove-Item -LiteralPath $scenDir -Recurse -Force }
New-Item -ItemType Directory -Force -Path $scenDir | Out-Null
$scenName = Split-Path -Leaf $scenSrc
Copy-Item -LiteralPath $scenSrc -Destination (Join-Path $scenDir $scenName)
$outLog = Join-Path $OutDir 'server-out.txt'
$errLog = Join-Path $OutDir 'server-err.txt'
$summaryPath = Join-Path $OutDir 'acceptance-summary.json'

function Invoke-Json {
    param([string]$Method, [string]$Uri, $Payload = $null, [int]$TimeoutSec = 30)
    if ($null -ne $Payload) {
        $json = $Payload | ConvertTo-Json -Depth 8 -Compress
        $bytes = [System.Text.Encoding]::UTF8.GetBytes($json)
        return Invoke-RestMethod -Method $Method -Uri $Uri -ContentType 'application/json; charset=utf-8' -Body $bytes -TimeoutSec $TimeoutSec
    }
    return Invoke-RestMethod -Method $Method -Uri $Uri -TimeoutSec $TimeoutSec
}
function Post-Form {
    param([string]$Uri, [string]$Body)
    return Invoke-RestMethod -Method Post -Uri $Uri -ContentType 'application/x-www-form-urlencoded' -Body $Body -TimeoutSec 15
}
# 服务默认不自动步进（前端打开页面才会发 start）；脚本用单步推进驱动指挥员 tick()
function Step-N {
    param([int]$N = 1)
    for ($k = 0; $k -lt $N; $k++) { $null = Post-Form "$base/command" 'cmd=step' }
}

$checks = [System.Collections.Generic.List[object]]::new()
function Add-Check {
    param([string]$Id, [string]$Line, [bool]$Pass, [string]$Detail, [bool]$Informational = $false)
    $checks.Add([pscustomobject]@{ id = $Id; line = $Line; pass = $Pass; informational = $Informational; detail = $Detail })
    $mark = if ($Pass) { 'PASS' } else { 'FAIL' }
    $color = if ($Pass) { 'Green' } elseif ($Informational) { 'Yellow' } else { 'Red' }
    Write-Host ("[{0}] {1,-22} {2}" -f $mark, $Id, $Detail) -ForegroundColor $color
}

$base = "http://127.0.0.1:$Port"
$srv = $null
$model = $env:MASON_LLM_MODEL
if ([string]::IsNullOrWhiteSpace($model)) { $model = 'Qwen/Qwen2.5-7B-Instruct' }

try {
    # ---------- 启动服务 ----------
    $srv = Start-Process -FilePath $java -ArgumentList @('-Dfile.encoding=UTF-8', '-cp', $cp,
        'com.masonfire.server.SimHttpServer', '--port', "$Port", '--scenarios-dir', $scenDir,
        '--out', $runDir, '--config', (Join-Path $scenDir $scenName)) -PassThru `
        -RedirectStandardOutput $outLog -RedirectStandardError $errLog -WindowStyle Hidden
    $ready = $false
    for ($i = 0; $i -lt 80; $i++) {
        Start-Sleep -Milliseconds 500
        try { $null = Invoke-RestMethod -Uri "$base/state" -TimeoutSec 2; $ready = $true; break } catch { }
    }
    if (-not $ready) { throw "服务未在 $Port 就绪（见 $errLog）" }

    # 先推若干步，产生非平凡的态势摘要（人员移动/火烟扩散）
    Step-N 80

    # ---------- 线 A：实时分析师 ----------
    # 模型偶发输出截断/坏 JSON（LLM-006）；分析器本身不自动重试，这里按用户点「立即分析」的方式最多重试 2 次
    $advice = $null
    $tries = 0
    $lastLatest = $null
    for ($try = 1; $try -le 3; $try++) {
        $tries = $try
        $ana = Invoke-Json -Method Post -Uri "$base/llm/analyze"
        $deadline = (Get-Date).AddSeconds(60)
        while ((Get-Date) -lt $deadline) {
            Start-Sleep -Milliseconds 800
            $latest = Invoke-Json -Method Get -Uri "$base/llm/advice/latest"
            if ($latest.status -in @('ok', 'error', 'budget_exhausted')) { $lastLatest = $latest; break }
        }
        if ($null -ne $lastLatest -and $lastLatest.status -eq 'ok') { $advice = $lastLatest; break }
        Start-Sleep -Milliseconds 800
    }
    if ($null -eq $advice) {
        if ($null -eq $lastLatest) {
            Add-Check 'A1.analyze' 'llm.advice' $false "tries=$tries 60s 内未拿到分析结果（timeout）"
        } else {
            Add-Check 'A1.analyze' 'llm.advice' $false ("tries=$tries status=$($lastLatest.status) error=$($lastLatest.error)")
        }
    } else {
        $a = $advice.advice
        $sugCount = @($a.suggestions).Count
        Add-Check 'A1.analyze' 'llm.advice' $true ("tries=$tries status=ok severity=$($a.severity) risks=$(@($a.risks).Count) suggestions=$sugCount latencyMs=$($advice.latencyMs)")
        # A2：采纳通道（用第一条白名单建议试采纳；无建议则用 guidance 空动作验证通道可用性）
        if ($sugCount -ge 1) {
            $s0 = @($a.suggestions)[0]
            $apply = Invoke-Json -Method Post -Uri "$base/llm/advice/apply" -Payload @{ action = $s0.action; params = $s0.params }
            Add-Check 'A2.apply' 'llm.advice' ([bool]$apply.ok) ("action=$($s0.action) ok=$($apply.ok) err=$($apply.error)")
        } else {
            $msg = "模型未给出建议（dropped=$($advice.droppedSuggestions)），采纳通道由单测 LlmAdviceEndpointsTest 覆盖"
            Add-Check 'A2.apply' 'llm.advice' $true $msg $true
        }
    }

    # ---------- 线 B：LLM 指挥员（规则基线必过；LLM 臂 informational） ----------
    $cmdBall = Invoke-Json -Method Post -Uri "$base/llm/commander?mode=heuristic"
    Add-Check 'B1.mode-heuristic' 'llm.command' ([bool]$cmdBall.ok -and $cmdBall.mode -eq 'heuristic') ("ok=$($cmdBall.ok) mode=$($cmdBall.mode) llmAvailable=$($cmdBall.llmAvailable)")
    $heuDeadline = (Get-Date).AddSeconds(30)
    $heuStat = $null
    while ((Get-Date) -lt $heuDeadline) {
        Step-N 2
        $st = Invoke-Json -Method Get -Uri "$base/llm/commander"
        if ($st.decisions -ge 1) { $heuStat = $st; break }
        Start-Sleep -Milliseconds 400
    }
    if ($null -ne $heuStat) {
        Add-Check 'B2.heuristic-run' 'llm.command' ([int]$heuStat.actionsApplied -ge 1) ("decisions=$($heuStat.decisions) applied=$($heuStat.actionsApplied) failed=$($heuStat.actionsFailed)")
    } else {
        Add-Check 'B2.heuristic-run' 'llm.command' $false '30s（含步进）内未产生规则基线决策'
    }

    $baseDecisions = if ($null -ne $heuStat) { [int]$heuStat.decisions } else { 0 }
    $cmdLlm = Invoke-Json -Method Post -Uri "$base/llm/commander?mode=llm"
    $llmOk = ([bool]$cmdLlm.ok -and $cmdLlm.mode -eq 'llm')
    $llmStat = $null
    $llmDeadline = (Get-Date).AddSeconds(90)
    while ($llmOk -and (Get-Date) -lt $llmDeadline) {
        Step-N 1
        $st = Invoke-Json -Method Get -Uri "$base/llm/commander"
        if ($st.decisions -gt $baseDecisions) { $llmStat = $st; break }
        Start-Sleep -Milliseconds 1200
    }
    if (-not $llmOk) {
        Add-Check 'B3.llm-arm' 'llm.command' $false ("切 llm 模式失败：$($cmdLlm.error)") $true
    } elseif ($null -eq $llmStat) {
        Add-Check 'B3.llm-arm' 'llm.command' $false '90s 内未产生 LLM 决策' $true
    } else {
        $lastErr = $llmStat.lastError
        $ok3 = [string]::IsNullOrEmpty($lastErr)
        Add-Check 'B3.llm-arm' 'llm.command' $ok3 ("decisions=$($llmStat.decisions) applied=$($llmStat.actionsApplied) failed=$($llmStat.actionsFailed) lastError=$lastErr") $true
    }
    $null = Invoke-Json -Method Post -Uri "$base/llm/commander?mode=off"

    # ---------- 线 C：场景生成器 ----------
    $gen = Invoke-Json -Method Post -Uri "$base/llm/generate" -Payload @{ requirement = $Requirement } -TimeoutSec 180
    $genOk = [bool]$gen.ok -and -not [string]::IsNullOrEmpty($gen.name)
    Add-Check 'C1.generate' 'llm.generator' $genOk ("ok=$($gen.ok) scenarioId=$($gen.scenarioId) attempts=$($gen.attempts) latencyMs=$($gen.latencyMs) name=$($gen.name) err=$($gen.error)")
    if ($genOk) {
        $list = Invoke-Json -Method Get -Uri "$base/llm/generate"
        $found = @($list.generated | Where-Object { $_.name -eq $gen.name }).Count -ge 1
        Add-Check 'C2.list' 'llm.generator' $found ("generatedCount=$(@($list.generated).Count) contains=$found")
        $load = Invoke-Json -Method Get -Uri ("$base/loadScenario?name=" + [uri]::EscapeDataString($gen.name))
        Add-Check 'C3.load' 'llm.generator' ([bool]$load.ok) ("ok=$($load.ok) scenario=$($load.scenario) err=$($load.error)")
    }

    # ---------- 汇总 ----------
    $core = @($checks | Where-Object { -not $_.informational })
    $info = @($checks | Where-Object { $_.informational })
    $passAll = (@($core | Where-Object { -not $_.pass }).Count -eq 0)
    $summary = [ordered]@{
        kind          = 'llm-layer-acceptance'
        time          = (Get-Date).ToString('o')
        model         = $model
        scenario      = $Scenario
        corePassed    = @($core | Where-Object { $_.pass }).Count
        coreTotal     = $core.Count
        infoPassed    = @($info | Where-Object { $_.pass }).Count
        infoTotal     = $info.Count
        pass          = $passAll
        checks        = $checks
    }
    $summary | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath $summaryPath -Encoding utf8
    Write-Host ''
    Write-Host ("验收结论：核心 {0}/{1} 通过，参考项 {2}/{3} 通过，总体 {4}" -f `
        $summary.corePassed, $summary.coreTotal, $summary.infoPassed, $summary.infoTotal, `
        $(if ($passAll) { 'PASS' } else { 'FAIL' })) -ForegroundColor $(if ($passAll) { 'Green' } else { 'Red' })
    Write-Host "汇总文件：$summaryPath"
    if ($passAll) { exit 0 } else { exit 1 }
}
catch {
    Write-Host "验收异常：$($_.Exception.Message)" -ForegroundColor Red
    exit 1
}
finally {
    if ($srv -and -not $srv.HasExited) { Stop-Process -Id $srv.Id -Force }
}