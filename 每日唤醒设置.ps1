param([switch]$Remove)
$ErrorActionPreference='Stop'
$env:PSModulePath=(Join-Path $PSHOME 'Modules')+';'+$env:PSModulePath
$config=Join-Path $PSScriptRoot 'config/launcher.json'
if(!(Test-Path -LiteralPath $config)){
    if($Remove){
        Get-ScheduledTask -TaskName 'InternshipWorkbench-Portable-*' -ErrorAction SilentlyContinue | Unregister-ScheduledTask -Confirm:$false -ErrorAction SilentlyContinue
        Write-Output '已取消每日唤醒及本地服务守护。';return
    }
    throw '请先双击“打开工作台”完成初始化。'
}
$c=Get-Content -LiteralPath $config -Raw -Encoding UTF8|ConvertFrom-Json
$port=[int]$c.port
if($port -lt 1024 -or $port -gt 65535 -or $port -eq 9527){throw '端口无效，未注册任务。'}
$taskName='InternshipWorkbench-Portable-'+$port
$guardName=$taskName+'-Guard'
if($Remove){foreach($name in @($taskName,$guardName)){Unregister-ScheduledTask -TaskName $name -Confirm:$false -ErrorAction SilentlyContinue};Write-Output '已取消每日唤醒及本地服务守护。';return}
$shell=Join-Path $env:WINDIR 'System32/WindowsPowerShell/v1.0/powershell.exe'
$principal=New-ScheduledTaskPrincipal -UserId ([Security.Principal.WindowsIdentity]::GetCurrent().Name) -LogonType Interactive -RunLevel Limited
$settings=New-ScheduledTaskSettingsSet -StartWhenAvailable -WakeToRun -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -ExecutionTimeLimit (New-TimeSpan -Minutes 3) -MultipleInstances IgnoreNew
$script=Join-Path $PSScriptRoot '启动工作台.ps1'
$action=New-ScheduledTaskAction -Execute $shell -Argument ('-NoProfile -WindowStyle Hidden -ExecutionPolicy Bypass -File "'+$script+'" -NoBrowser -NoSetup -FromGuard') -WorkingDirectory $PSScriptRoot
$triggers=@((New-ScheduledTaskTrigger -Daily -At '06:55'),(New-ScheduledTaskTrigger -AtLogOn -User ([Security.Principal.WindowsIdentity]::GetCurrent().Name)))
Register-ScheduledTask -TaskName $taskName -Action $action -Trigger $triggers -Settings $settings -Principal $principal -Force|Out-Null
$script=Join-Path $PSScriptRoot '服务在线守护.ps1'
$action=New-ScheduledTaskAction -Execute $shell -Argument ('-NoProfile -WindowStyle Hidden -ExecutionPolicy Bypass -File "'+$script+'"') -WorkingDirectory $PSScriptRoot
$trigger=New-ScheduledTaskTrigger -Daily -At '00:00'
$repeat=New-ScheduledTaskTrigger -Once -At ([DateTime]::Today) -RepetitionInterval (New-TimeSpan -Minutes 5) -RepetitionDuration (New-TimeSpan -Hours 23 -Minutes 55)
$trigger.Repetition=$repeat.Repetition
Register-ScheduledTask -TaskName $guardName -Action $action -Trigger $trigger -Settings $settings -Principal $principal -Force|Out-Null
Write-Output '已启用开机登录唤醒与后台服务在线守护（每 5 分钟检查一次，覆盖任意自定义定时段）。请在网页按需开启每日定时；点击“停止工作台”后不会被守护重新打开。'
