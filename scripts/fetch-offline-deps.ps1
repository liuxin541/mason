<#
.SYNOPSIS
  把 M1 所需依赖一次性下载到 mason/repository/ 本地仓库。

.DESCRIPTION
  对应 docs/internal/m1-offline-deps.md。本脚本只调用 mvn dependency:get，
  不修改任何 pom.xml，不删除现有 jar。运行环境需要一次外网访问 Maven Central。

.PARAMETER RepoLocal
  本地仓库根目录，默认 E:\xuexi\MASON\mason\mason\repository

.PARAMETER SkipDownload
  只打印将要下载的坐标，不执行 mvn。

.EXAMPLE
  powershell -ExecutionPolicy Bypass -File scripts\fetch-offline-deps.ps1
  powershell -ExecutionPolicy Bypass -File scripts\fetch-offline-deps.ps1 -SkipDownload
#>
[CmdletBinding()]
param(
    [string]$RepoLocal = "E:\xuexi\MASON\mason\mason\repository",
    [switch]$SkipDownload
)

# Maven 会把 JDK 的 sun.misc.Unsafe 警告写到 stderr；PS 5.1 会把它包装成
# NativeCommandError，Stop 模式下会直接中断整个循环，因此这里用 Continue。
$ErrorActionPreference = "Continue"

# 与 docs/internal/m1-offline-deps.md 第 2/3 节一一对应
$artifacts = @(
    # --- runtime / compile ---
    "com.fasterxml.jackson.core:jackson-databind:2.16.1",
    "com.fasterxml.jackson.core:jackson-core:2.16.1",
    "com.fasterxml.jackson.core:jackson-annotations:2.16.1",
    # 1.3.x 线最新为 1.3.3（1.3.6 在 Maven Central 不存在，v1 清单有误）
    "com.networknt:json-schema-validator:1.3.3",
    "info.picocli:picocli:4.7.6",
    "ch.qos.logback:logback-classic:1.2.13",
    "ch.qos.logback:logback-core:1.2.13",
    "org.slf4j:slf4j-api:1.7.36",
    # --- test ---
    "org.junit.jupiter:junit-jupiter:5.10.2",
    # 正确 artifact 为 junit-platform-console（console-launcher 并不存在）
    "org.junit.platform:junit-platform-console:1.10.2",
    # 兼容桥：§6.0 要求原型 JUnit3 测试保留可跑，不改造、不编译排除
    "junit:junit:4.13.2",
    "org.junit.vintage:junit-vintage-engine:5.10.2",
    # --- build plugins (作为 artifact 拉一次，pom 后续声明) ---
    "org.jacoco:jacoco-maven-plugin:0.8.11",
    "org.apache.maven.plugins:maven-surefire-plugin:3.2.5"
)

Write-Host "[info] target local repo: $RepoLocal"
Write-Host "[info] artifacts to fetch: $($artifacts.Count)"
Write-Host ""

if (-not (Test-Path -LiteralPath $RepoLocal)) {
    Write-Host "[info] creating repo root..."
    New-Item -ItemType Directory -Path $RepoLocal -Force | Out-Null
}

foreach ($a in $artifacts) {
    Write-Host ("[fetch] {0}" -f $a)
    if ($SkipDownload) { continue }

    # -Dtransitive=true 让 Maven 自动把传递依赖也拉进本地仓库
    # -DremoteRepositories 显式走 Maven Central，避开 settings.xml 镜像配置差异
    # -Dmaven.repo.local 指定本地仓库到项目内，不污染用户 ~/.m2
    # stderr 合并到 stdout，避免 Windows PowerShell 5.1 把 Maven 的警告抛成终止错误
    $mvnOutput = & mvn -q dependency:get `
        "-Dartifact=$a" `
        -Dtransitive=true `
        -DremoteRepositories=central::default::https://repo1.maven.org/maven2 `
        "-Dmaven.repo.local=$RepoLocal" 2>&1
    $exit = $LASTEXITCODE

    if ($exit -ne 0) {
        Write-Warning "[warn] failed: $a (exit=$exit)"
        $mvnOutput | Select-Object -Last 12 | ForEach-Object { Write-Host ("  " + $_) }
    }
}

Write-Host ""
Write-Host "[done] local repo jar count:"
$jars = Get-ChildItem -LiteralPath $RepoLocal -Recurse -File -Filter *.jar
Write-Host ("  {0} jars" -f $jars.Count)

Write-Host ""
Write-Host "[next] 1) 校验关键 jar 是否落盘："
Write-Host "         Get-ChildItem '$RepoLocal' -Recurse -Filter jackson-databind*.jar"
Write-Host "       2) 在 pom.xml 中按 docs/internal/m1-offline-deps.md 第 2/3 节声明依赖与插件"
Write-Host "       3) 离线验证：mvn -o -pl mason clean compile"
