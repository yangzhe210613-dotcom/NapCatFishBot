param(
    [string]$Config = "config/agent.json"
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

$jdk = Find-Jdk
if (-not $jdk) {
    Write-Host '[RVC Worker] No JDK found. Install JDK 17+ or set JAVA_HOME.' -ForegroundColor Red
    exit 1
}

Write-Host ('[RVC Worker] Using JDK: ' + $jdk)
New-Item -ItemType Directory -Force -Path out | Out-Null
$sources = Get-ChildItem -Path "src" -Recurse -Filter "*.java" | ForEach-Object { $_.FullName }
if (-not $sources -or $sources.Count -eq 0) {
    Write-Host '[RVC Worker] No Java sources under src.' -ForegroundColor Red
    exit 1
}
& (Join-Path $jdk "bin\javac.exe") -encoding UTF-8 -d out @sources
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

Write-Host '[RVC Worker] Starting... Applio must be ready; server Bot uses rvc.mode=remote'
$javaArgs = @(
    "-Dfile.encoding=UTF-8",
    "-Dfishbot.console.encoding=UTF-8",
    "-cp", "out",
    "fishbot.speech.RvcWorkerMain",
    $Config
)
& (Join-Path $jdk "bin\java.exe") @javaArgs
