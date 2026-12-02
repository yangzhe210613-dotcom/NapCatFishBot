# 注册「登录时自动后台启动 RVC Worker」计划任务（无需一直开着命令行）
# 用法（管理员 PowerShell 更稳，普通用户一般也可）：
#   .\install-rvc-worker-autostart.ps1
# 卸载：
#   .\uninstall-rvc-worker-autostart.ps1

$ErrorActionPreference = "Stop"
$dir = Split-Path -Parent $MyInvocation.MyCommand.Path
$taskName = "NapCatFishBot-RvcWorker"
$runner = Join-Path $dir "run-rvc-worker-background.ps1"

if (-not (Test-Path $runner)) {
    throw "missing $runner"
}

$ps = Join-Path $env:SystemRoot "System32\WindowsPowerShell\v1.0\powershell.exe"
# 自启时跳过编译（请先成功跑过一次前台/后台脚本以生成 out\）
$arg = "-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File `"$runner`" -NoCompile"

$action = New-ScheduledTaskAction -Execute $ps -Argument $arg -WorkingDirectory $dir
$trigger = New-ScheduledTaskTrigger -AtLogOn -User $env:USERNAME
$settings = New-ScheduledTaskSettingsSet `
    -AllowStartIfOnBatteries `
    -DontStopIfGoingOnBatteries `
    -StartWhenAvailable `
    -RestartCount 3 `
    -RestartInterval (New-TimeSpan -Minutes 1) `
    -ExecutionTimeLimit ([TimeSpan]::Zero)

# 先删同名旧任务
Unregister-ScheduledTask -TaskName $taskName -Confirm:$false -ErrorAction SilentlyContinue

Register-ScheduledTask `
    -TaskName $taskName `
    -Action $action `
    -Trigger $trigger `
    -Settings $settings `
    -Description "NapCatFishBot RVC Worker (hidden, at logon)" | Out-Null

Write-Host "OK: scheduled task '$taskName' registered (AtLogOn)."
Write-Host "Start now once:"
Write-Host "  Start-ScheduledTask -TaskName '$taskName'"
Write-Host "Or: .\run-rvc-worker-background.ps1"
Write-Host "Logs: C:\log\RVC Worker\rvc-worker-*.log"
Write-Host "Temp: C:\tmp\RVC Worker\tmp-rvc-worker"
Write-Host "Also keep Tailscale set to start with Windows if server uses 100.x remote RVC."
