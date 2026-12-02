# 取消 RVC Worker 开机自启计划任务
$ErrorActionPreference = "Stop"
$taskName = "NapCatFishBot-RvcWorker"
Unregister-ScheduledTask -TaskName $taskName -Confirm:$false -ErrorAction SilentlyContinue
Write-Host "OK: scheduled task '$taskName' removed (if it existed)."
Write-Host "To stop a running worker, end the java process that has RvcWorkerMain, e.g.:"
Write-Host '  Get-CimInstance Win32_Process | ? { $_.CommandLine -match "RvcWorkerMain" } | % { Stop-Process -Id $_.ProcessId -Force }'
