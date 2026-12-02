param(
    [string]$Config = "config/agent.json",
    [switch]$NoCompile
)

# 无窗口启动 RVC Worker；业务日志 C:\log\RVC Worker，控制台重定向同目录
$ErrorActionPreference = "Stop"
$dir = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location -LiteralPath $dir
$logDir = "C:\log\RVC Worker"
$tmpDir = "C:\tmp\RVC Worker\tmp-rvc-worker"
New-Item -ItemType Directory -Force -Path $logDir | Out-Null
New-Item -ItemType Directory -Force -Path $tmpDir | Out-Null

# 已在跑则不重复拉起（先于 JDK 检测）
$existing = @()
foreach ($proc in @(Get-CimInstance Win32_Process -ErrorAction SilentlyContinue)) {
    $cmd = $proc.CommandLine
    if ($cmd -and $cmd.Contains("fishbot.speech.RvcWorkerMain")) {
        $existing += $proc
    }
}
if ($existing.Count -gt 0) {
    Write-Host ("[RVC Worker] already running pid=" + $existing[0].ProcessId)
    exit 0
}

function Find-Jdk {
    $candidates = New-Object System.Collections.Generic.List[string]
    if ($env:JAVA_HOME) { [void]$candidates.Add($env:JAVA_HOME) }

    $javacCmd = Get-Command javac.exe -ErrorAction SilentlyContinue
    if ($javacCmd -and $javacCmd.Source) {
        $homeFromPath = Split-Path (Split-Path $javacCmd.Source -Parent) -Parent
        if ($homeFromPath) { [void]$candidates.Add($homeFromPath) }
    }

    foreach ($root in @("C:\Program Files\JetBrains", "C:\Program Files\Eclipse Adoptium", "C:\Program Files\Java")) {
        $dirs = @(Get-ChildItem -LiteralPath $root -Directory -ErrorAction SilentlyContinue)
        foreach ($d in $dirs) {
            [void]$candidates.Add($d.FullName)
            [void]$candidates.Add((Join-Path $d.FullName "jbr"))
        }
    }

    foreach ($c in $candidates) {
        if (-not $c) { continue }
        $javacPath = Join-Path $c "bin\javac.exe"
        if (Test-Path -LiteralPath $javacPath) {
            return [string]$c
        }
    }
    return $null
}

$jdk = [string](Find-Jdk)
if ([string]::IsNullOrWhiteSpace($jdk)) {
    throw "No JDK found. Install JDK 17+ or set JAVA_HOME."
}

$javaExe = Join-Path $jdk "bin\java.exe"
$javacExe = Join-Path $jdk "bin\javac.exe"
if (-not (Test-Path -LiteralPath $javaExe)) {
    throw "java.exe not found under JDK: $jdk"
}

$stamp = Get-Date -Format "yyyy-MM-dd"
$outLog = Join-Path $logDir "console-$stamp.out.log"
$errLog = Join-Path $logDir "console-$stamp.err.log"

$classFile = Join-Path $dir "out\fishbot\speech\RvcWorkerMain.class"
if (-not $NoCompile) {
    New-Item -ItemType Directory -Force -Path (Join-Path $dir "out") | Out-Null
    $sources = @(Get-ChildItem -Path (Join-Path $dir "src") -Recurse -Filter "*.java" | ForEach-Object { $_.FullName })
    if ($sources.Count -eq 0) {
        throw "No Java sources under src."
    }
    & $javacExe -encoding UTF-8 -d (Join-Path $dir "out") @sources
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
}

if (-not (Test-Path -LiteralPath $classFile)) {
    throw "RvcWorkerMain not compiled. Run once without -NoCompile, or run .\run-rvc-worker.ps1 first."
}

$argList = @(
    "-Dfile.encoding=UTF-8",
    "-Dfishbot.console.encoding=UTF-8",
    "-cp", "out",
    "fishbot.speech.RvcWorkerMain",
    $Config
)

$p = Start-Process -FilePath $javaExe `
    -ArgumentList $argList `
    -WorkingDirectory $dir `
    -WindowStyle Hidden `
    -RedirectStandardOutput $outLog `
    -RedirectStandardError $errLog `
    -PassThru

if (-not $p) {
    throw "Start-Process failed for $javaExe"
}
Write-Host ("[RVC Worker] started pid=" + $p.Id + " (no console). logs: " + $logDir)
