# 前端迁移期冒烟：用指定页面（默认 web/dist/fireescape.html）启动一个引擎 + headless Edge，跑 cdp-smoke.mjs
# 用法:
#   pwsh -File web/scripts/smoke.ps1 -Engine new    -Port 18201 -CdpPort 9231
#   pwsh -File web/scripts/smoke.ps1 -Engine legacy -Port 18202 -CdpPort 9232
#   pwsh -File web/scripts/smoke.ps1 -Engine noai   -Port 18203 -CdpPort 9233   # 无 /llm 的极简桩：验 llmUnsupported 降级
# 说明：new/legacy 通过 -Dfireescape.webpage 覆盖页面来源（WebAssets 支持），不覆盖 classpath 里的正式页面。
param(
    [ValidateSet('new', 'legacy', 'noai')][string]$Engine = 'new',
    [string]$Page = '',
    [int]$Port = 18201,
    [int]$CdpPort = 9231,
    [string]$OutPng = ''
)
$ErrorActionPreference = 'Stop'
$webRoot = Split-Path -Parent $PSScriptRoot
$repoRoot = Split-Path -Parent $webRoot
if (-not $Page) { $Page = Join-Path $webRoot 'dist\fireescape.html' }
if (-not $OutPng) { $OutPng = Join-Path $webRoot ("dist\smoke-" + $Engine + ".png") }
$java = if ($env:MASON_JAVA) { $env:MASON_JAVA } else { 'C:\Program Files\Java\jdk-25\bin\java.exe' }
$edge = if ($env:MASON_EDGE) { $env:MASON_EDGE } else { 'C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe' }
$cp = (Join-Path $repoRoot 'mason\target\classes') + ';' + (Join-Path $repoRoot 'mason\target\dependency\*')
$logOut = Join-Path $env:TEMP ("mason-smoke-" + $Engine + "-out.txt")
$logErr = Join-Path $env:TEMP ("mason-smoke-" + $Engine + "-err.txt")

if ($Engine -eq 'noai') {
    $srv = Start-Process -FilePath 'node' -ArgumentList @((Join-Path $PSScriptRoot 'noai-stub.mjs'), "$Port", "$Page") -WorkingDirectory $repoRoot -PassThru -RedirectStandardOutput $logOut -RedirectStandardError $logErr -WindowStyle Hidden
} else {
    $mainClass = if ($Engine -eq 'new') { 'com.masonfire.server.SimHttpServer' } else { 'sim.app.fireescape.FireEscapeHttpServer' }
    $engineArgs = if ($Engine -eq 'new') {
        @('-Dfile.encoding=UTF-8', "-Dfireescape.webpage=$Page", '-cp', $cp, $mainClass, '--port', "$Port", '--scenarios-dir', 'scenarios\bim')
    } else {
        @('-Dfile.encoding=UTF-8', "-Dfireescape.webpage=$Page", '-cp', $cp, $mainClass, '--test', '--no-browser', '--port', "$Port")
    }
    $srv = Start-Process -FilePath $java -ArgumentList $engineArgs -WorkingDirectory $repoRoot -PassThru -RedirectStandardOutput $logOut -RedirectStandardError $logErr -WindowStyle Hidden
}
$edgeProc = $null
$profile = Join-Path $env:TEMP ("mason-edge-" + [Guid]::NewGuid().ToString('N').Substring(0, 8))
try {
    $ready = $false
    for ($i = 0; $i -lt 80; $i++) {
        Start-Sleep -Milliseconds 400
        try { $null = Invoke-RestMethod -Uri "http://127.0.0.1:$Port/state" -TimeoutSec 2; $ready = $true; break } catch { }
    }
    if (-not $ready) { Write-Output 'SERVER_NOT_READY'; if (Test-Path $logErr) { Get-Content $logErr -Tail 20 }; return }

    $edgeProc = Start-Process -FilePath $edge -ArgumentList @('--headless=new', '--disable-gpu', '--no-first-run', '--no-default-browser-check', '--use-angle=swiftshader', '--enable-unsafe-swiftshader', '--window-size=1600,1000', "--remote-debugging-port=$CdpPort", "--user-data-dir=$profile", 'about:blank') -PassThru
    $wsUrl = $null
    for ($i = 0; $i -lt 50; $i++) {
        Start-Sleep -Milliseconds 400
        try {
            $targets = Invoke-RestMethod -Uri "http://127.0.0.1:$CdpPort/json/list" -TimeoutSec 2
            $pg = $targets | Where-Object { $_.type -eq 'page' } | Select-Object -First 1
            if ($pg) { $wsUrl = $pg.webSocketDebuggerUrl; break }
        } catch { }
    }
    if (-not $wsUrl) { Write-Output 'CDP_NOT_READY'; return }

    Write-Output ("=== engine=" + $Engine + " page=" + $Page + " ===")
    & node (Join-Path $PSScriptRoot 'cdp-smoke.mjs') $wsUrl "http://127.0.0.1:$Port/" $OutPng $Engine 2>&1 | ForEach-Object { $_ }
} finally {
    if ($edgeProc -and -not $edgeProc.HasExited) { Stop-Process -Id $edgeProc.Id -Force }
    if ($srv -and -not $srv.HasExited) { Stop-Process -Id $srv.Id -Force }
    try { if (Test-Path $profile) { Remove-Item -LiteralPath $profile -Recurse -Force -ErrorAction SilentlyContinue } } catch { }
}