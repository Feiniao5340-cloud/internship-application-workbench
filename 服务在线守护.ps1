param([switch]$ValidateOnly)
$ErrorActionPreference='Stop'
$isPortable=Test-Path -LiteralPath (Join-Path $PSScriptRoot 'app/workbench.jar') -PathType Leaf
$logDirectory=if($isPortable){Join-Path $PSScriptRoot 'logs'}else{Join-Path $PSScriptRoot 'work/logs'}
$stopMarker=Join-Path $PSScriptRoot 'config/manual-stop.flag'
$configFile=Join-Path $PSScriptRoot 'config/launcher.json'

if(Test-Path -LiteralPath $stopMarker){
    [pscustomobject]@{action='skipped';reason='manual-stop'}|ConvertTo-Json -Compress
    return
}

$port=if($isPortable){9567}else{9537}
if(Test-Path -LiteralPath $configFile){
    try{
        $cfg=Get-Content -LiteralPath $configFile -Raw -Encoding UTF8|ConvertFrom-Json
        if($cfg.port -and [int]$cfg.port -ge 1024 -and [int]$cfg.port -le 65535){$port=[int]$cfg.port}
    }catch{}
}

function Send-GuardNotice([string]$Type,[string]$Message){
    New-Item -ItemType Directory -Path $logDirectory -Force|Out-Null
    $notice=Join-Path $logDirectory 'service-guard-notice.json'
    if(Test-Path -LiteralPath $notice){
        try{$old=Get-Content -LiteralPath $notice -Raw -Encoding UTF8|ConvertFrom-Json;if($old.type -eq $Type -and $old.message -eq $Message){return}}catch{}
    }
    @{time=[DateTimeOffset]::UtcNow.ToString('o');round='本地服务在线守护';type=$Type;message=$Message;paused=$false}|ConvertTo-Json|Set-Content -LiteralPath $notice -Encoding UTF8
    $notifier=Join-Path $PSScriptRoot '显示投递异常通知.ps1'
    if(Test-Path -LiteralPath $notifier){
        $shell=Join-Path $env:WINDIR 'System32/WindowsPowerShell/v1.0/powershell.exe'
        Start-Process -FilePath $shell -ArgumentList @('-NoProfile','-NonInteractive','-WindowStyle','Hidden','-ExecutionPolicy','Bypass','-File',('"'+$notifier+'"'),'-EventFile',('"'+$notice+'"')) -WindowStyle Hidden|Out-Null
    }
}

$mutex=New-Object Threading.Mutex($false,('Local\InternshipWorkbenchGuard-'+$port))
if(!$mutex.WaitOne(0)){$mutex.Dispose();return}
try {
    $state=$null
    try{
        $response=Invoke-WebRequest -UseBasicParsing -Uri "http://127.0.0.1:$port/api/v2/status" -TimeoutSec 6
        $state=[Text.Encoding]::UTF8.GetString($response.RawContentStream.ToArray())|ConvertFrom-Json
    }catch{}
    if($state -and $state.version){
        [pscustomobject]@{action='healthy';port=$port;scheduleEnabled=[bool]$state.schedule.enabled}|ConvertTo-Json -Compress
        return
    }
    if(Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue){
        throw ("端口 $port 已被其他程序占用或服务无响应，未强制关闭或启动第二份。")
    }
    if($ValidateOnly){
        [pscustomobject]@{action='would-recover';port=$port;portable=$isPortable}|ConvertTo-Json -Compress
        return
    }

    New-Item -ItemType Directory -Path $logDirectory -Force|Out-Null
    $at=[DateTimeOffset]::UtcNow.ToString('o')
    @{at=$at;type='service_missing';port=$port;message='服务意外离线，正在按已保存状态恢复；不解除平台暂停或重发简历。'}|ConvertTo-Json -Compress|Add-Content -LiteralPath (Join-Path $logDirectory 'service-guard.jsonl') -Encoding UTF8

    if($isPortable){
        & (Join-Path $PSScriptRoot '启动工作台.ps1') -NoBrowser -NoSetup -FromGuard
    } else {
        & (Join-Path $PSScriptRoot '唤醒定时投递.ps1')
    }
    @{at=[DateTimeOffset]::UtcNow.ToString('o');type='service_recovered';port=$port}|ConvertTo-Json -Compress|Add-Content -LiteralPath (Join-Path $logDirectory 'service-guard.jsonl') -Encoding UTF8
    Send-GuardNotice 'retry_succeeded' '工作台服务已自动恢复；原定时开关、防重复投递、网站验证和平台故障暂停均保持不变。'
} catch {
    New-Item -ItemType Directory -Path $logDirectory -Force|Out-Null
    @{at=[DateTimeOffset]::UtcNow.ToString('o');type='guard_failed';message=$_.Exception.Message}|ConvertTo-Json -Compress|Add-Content -LiteralPath (Join-Path $logDirectory 'service-guard.jsonl') -Encoding UTF8
    try{Send-GuardNotice 'service_failed' ('服务在线检查失败：'+$_.Exception.Message)}catch{}
    throw
} finally {$mutex.ReleaseMutex();$mutex.Dispose()}
