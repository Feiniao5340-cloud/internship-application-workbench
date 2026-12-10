param([Parameter(Mandatory=$true)][string]$EventFile,[switch]$ValidateOnly)
$ErrorActionPreference = 'Stop'
$event = Get-Content -LiteralPath $EventFile -Encoding UTF8 -Raw | ConvertFrom-Json
$eventTime=if($event.time -is [DateTime]){[DateTimeOffset]$event.time}else{[DateTimeOffset]::Parse([string]$event.time,[Globalization.CultureInfo]::InvariantCulture)}
$beijing = [TimeZoneInfo]::ConvertTime($eventTime,[TimeZoneInfo]::FindSystemTimeZoneById('China Standard Time'))
$platformNames=@{boss='BOSS直聘';shixiseng='实习僧';zhilian='智联招聘';job51='应届生实习';lagou='拉勾'}
$label=if($event.platform -and $platformNames.ContainsKey([string]$event.platform)){$platformNames[[string]$event.platform]}else{'求职投递工作台'}
$title = if ($event.type -eq 'retry_exhausted') { "$label：连续5次重试仍未恢复" } elseif ($event.type -eq 'retry_recovered') { "$label：故障已恢复" } elseif ($event.type -eq 'self_test') { '求职投递工作台：通知自检' } elseif ($event.type -eq 'retry_started') { "$label：正在自动重试一次" } elseif ($event.type -eq 'retry_succeeded') { "$label：自动重试成功" } elseif ($event.type -eq 'retry_failed') { "$label：自动重试失败，已暂停" } elseif ($event.type -eq 'daily_limit') { "$label：今天已停止投递" } elseif ($event.type -eq 'round_expired') { "$label：排队轮次已超时" } else { "$label：运行提醒" }
$pauseText=if($event.type -eq 'retry_exhausted'){'仍会每隔10分钟尝试，到达计划结束时间后停止新增发送；未确认发送不会重发。'}elseif($event.type -eq 'retry_recovered'){'已恢复正常定时运行。'}elseif($event.type -eq 'self_test'){'这是通知功能测试，无需处理；未改变任何平台状态。'}elseif($event.type -eq 'retry_started'){'正在自动重试一次；未确认的投递仅核对回执。'}elseif($event.type -eq 'retry_succeeded'){'已恢复定时运行。'}elseif($event.paused -eq $false){'该轮未执行；平台未因此暂停。'}else{'该平台后续投递已暂停，请查看工作台记录。'}
$message = $beijing.ToString('MM-dd HH:mm:ss') + '（北京时间）' + "`r`n轮次：" + $event.round + "`r`n" + $event.message + "`r`n"+$pauseText
if ($ValidateOnly) { @{title=$title;message=$message} | ConvertTo-Json -Compress; return }
Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing
$icon = New-Object System.Windows.Forms.NotifyIcon
try {
    $icon.Icon = [System.Drawing.SystemIcons]::Warning
    $icon.Text = '求职投递工作台'
    $icon.Visible = $true
    $icon.ShowBalloonTip(10000,$title,$message,[System.Windows.Forms.ToolTipIcon]::Warning)
    Start-Sleep -Seconds 15
    Write-Output ('已触发Windows通知：' + $event.round)
} finally { $icon.Dispose() }
