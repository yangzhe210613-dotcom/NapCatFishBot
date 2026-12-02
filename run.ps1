param(
    [string]$Config = "config/agent.json",
    # 覆盖 JSON 顶层 host：本机 127.0.0.1 / 内网 172.24.42.183 / 公网 39.96.75.192
    [string]$BotHost = ""
)

$ErrorActionPreference = "Stop"
$dir = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location $dir
chcp 65001 | Out-Null
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8

function Find-Jdk {
    $candidates = @()
    if ($env:JAVA_HOME) { $candidates += $env:JAVA_HOME }

    $javac = Get-Command javac.exe -ErrorAction SilentlyContinue
    if ($javac) { $candidates += (Split-Path (Split-Path $javac.Source -Parent) -Parent) }

    foreach ($root in @("C:\Program Files\JetBrains", "C:\Program Files\Eclipse Adoptium", "C:\Program Files\Java")) {
        Get-ChildItem $root -Directory -ErrorAction SilentlyContinue | ForEach-Object {
            $candidates += $_.FullName
            $candidates += (Join-Path $_.FullName "jbr")
        }
    }

    foreach ($c in $candidates) {
        if ($c -and (Test-Path (Join-Path $c "bin\javac.exe"))) { return $c }
    }
    return $null
}

if (-not (Test-Path "config\agent.json")) {
    Copy-Item "config\agent.example.json" "config\agent.json"
    Write-Host "[大肥鱼] 已生成 config\agent.json，请填入 DeepSeek API Key 后重新运行。" -ForegroundColor Yellow
    exit 1
}
if (-not (Test-Path "config\persona.txt")) {
    Copy-Item "config\persona.example.txt" "config\persona.txt"
    Write-Host "[大肥鱼] 已生成 config\persona.txt（可按喜好改人设）。"
}

$jdk = Find-Jdk
if (-not $jdk) {
    Write-Host "[大肥鱼] 没有找到 JDK。请安装 JDK 17+，或设置 JAVA_HOME。" -ForegroundColor Red
    exit 1
}

Write-Host "[大肥鱼] 使用 JDK: $jdk"
New-Item -ItemType Directory -Force -Path out | Out-Null
$sources = Get-ChildItem -Path "src" -Recurse -Filter "*.java" | ForEach-Object { $_.FullName }
if (-not $sources -or $sources.Count -eq 0) {
    Write-Host "[大肥鱼] 未找到 src 下的 Java 源码。" -ForegroundColor Red
    exit 1
}
& (Join-Path $jdk "bin\javac.exe") -encoding UTF-8 -d out @sources
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

# Cursor/现代终端是 UTF-8；显式指定控制台编码，避免 Java 误用 GBK 导致乱码
$javaArgs = @(
    "-Dfile.encoding=UTF-8",
    "-Dfishbot.console.encoding=UTF-8",
    "-cp", "out",
    "fishbot.NapCatFishBot",
    $Config
)
if ($BotHost -and $BotHost.Trim().Length -gt 0) {
    $javaArgs += @("--host", $BotHost.Trim())
    Write-Host "[大肥鱼] 使用 host=$BotHost"
}
& (Join-Path $jdk "bin\java.exe") @javaArgs
