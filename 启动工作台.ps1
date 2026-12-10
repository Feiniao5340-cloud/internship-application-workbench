param([switch]$NoBrowser,[switch]$NoSetup,[switch]$FromGuard)
$ErrorActionPreference='Stop'
$env:PSModulePath=(Join-Path $PSHOME 'Modules')+';'+$env:PSModulePath
function Read-State($Port){try{$r=Invoke-WebRequest -UseBasicParsing -Uri "http://127.0.0.1:$Port/api/v2/status" -TimeoutSec 3;[Text.Encoding]::UTF8.GetString($r.RawContentStream.ToArray())|ConvertFrom-Json}catch{return $null}}
function Find-Browser {
    $candidates=@();foreach($name in @('chrome.exe','msedge.exe')){$found=Get-Command $name -ErrorAction SilentlyContinue;if($found){$candidates+=$found.Source};foreach($hive in @('HKCU:','HKLM:')){$key="$hive\Software\Microsoft\Windows\CurrentVersion\App Paths\$name";if(Test-Path $key){$candidates+=(Get-Item $key).GetValue('')}}}
    foreach($prefix in @($env:ProgramFiles,${env:ProgramFiles(x86)},$env:LOCALAPPDATA)){if($prefix){$candidates+=Join-Path $prefix 'Google/Chrome/Application/chrome.exe';$candidates+=Join-Path $prefix 'Microsoft/Edge/Application/msedge.exe'}}
    $candidates|Where-Object {$_ -and (Test-Path -LiteralPath $_ -PathType Leaf)}|Select-Object -First 1
}
function Find-Cli([string]$Provider) {
    $names=switch($Provider){
        'antigravity' {@('agy.exe','agy.cmd','agy')}
        'claude' {@('claude.exe','claude.cmd','claude')}
        'gemini' {@('gemini.exe','gemini.cmd','gemini')}
        'codex' {@('codex.exe','codex.cmd')}
        default {@()}
    }
    foreach($n in $names){
        $found=Get-Command $n -ErrorAction SilentlyContinue
        if($found){return $found.Source}
    }
    if($Provider -eq 'antigravity'){
        $defaultAgy=Join-Path $env:LOCALAPPDATA 'agy/bin/agy.exe'
        if(Test-Path -LiteralPath $defaultAgy -PathType Leaf){return $defaultAgy}
    }
    if($Provider -eq 'codex'){
        $folder=Join-Path $env:LOCALAPPDATA 'OpenAI/Codex/bin'
        if(Test-Path -LiteralPath $folder){$candidate=Get-ChildItem -LiteralPath $folder -Filter codex.exe -File -Recurse|Sort-Object LastWriteTime -Descending|Select-Object -First 1;if($candidate){return $candidate.FullName}}
    }
    return ''
}
function Resolve-SystemProxy {
    $ps=Get-ItemProperty 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Internet Settings' -ErrorAction SilentlyContinue
    if(!$ps -or $ps.ProxyEnable -ne 1 -or !$ps.ProxyServer){return ''}
    $raw=[string]$ps.ProxyServer
    $target=$raw.Trim()
    if($target.Contains('=')){
        $https='';$http=''
        foreach($seg in $target.Split(';')){
            $kv=$seg.Trim().Split('=',2)
            if($kv.Count -eq 2){
                if($kv[0].Trim().ToLowerInvariant() -eq 'https'){$https=$kv[1].Trim()}
                elseif($kv[0].Trim().ToLowerInvariant() -eq 'http'){$http=$kv[1].Trim()}
            }
        }
        $target=if($https){$https}else{$http}
    }
    if(!$target -or $target -match '^socks'){return ''}
    if($target -match '^https?://'){return $target}
    if($target -match '^[A-Za-z0-9._-]+:\d+$'){return 'http://'+$target}
    return ''
}

$root=[IO.Path]::GetFullPath($PSScriptRoot);$config=Join-Path $root 'config/launcher.json'
$stopMarker=Join-Path $root 'config/manual-stop.flag'
if($FromGuard -and (Test-Path -LiteralPath $stopMarker)){Write-Output '用户已明确停止工作台，未自动恢复。';return}
if(!$FromGuard -and (Test-Path -LiteralPath $stopMarker)){Remove-Item -LiteralPath $stopMarker -Force}
if(!(Test-Path -LiteralPath $config)){
    if($NoSetup){throw '尚未初始化配置，请先双击“打开工作台”。'}
    New-Item -ItemType Directory -Path (Split-Path -Path $config -Parent) -Force|Out-Null
    $defaultCfg=[ordered]@{provider='api';model='';apiBase='https://api.openai.com/v1';encryptedApiKey='';cliPath='';cliArgs='';browserPath='';codexPath='';port=9567;fastMode=$false}
    $defaultCfg|ConvertTo-Json|Set-Content -LiteralPath $config -Encoding UTF8
}
$c=Get-Content -LiteralPath $config -Raw -Encoding UTF8|ConvertFrom-Json
$port=[int]$c.port;if($port -lt 1024 -or $port -gt 65535 -or $port -eq 9527){throw '端口配置无效，请使用 9567 等可用端口。'}
$url="http://127.0.0.1:$port/parallel.html";$registry=Join-Path $root 'logs/process.json'
$mutex=New-Object Threading.Mutex($false,('Local\InternshipWorkbench-'+$port));$locked=$mutex.WaitOne(0)
if(!$locked){$mutex.Dispose();throw '工作台正在启动，请稍候。'}
try{
    $state=Read-State $port
    if($state){
        if(!(Test-Path -LiteralPath $registry)){throw '该端口已有未登记的服务，未启动第二个实例。'}
        $record=Get-Content -LiteralPath $registry -Raw -Encoding UTF8|ConvertFrom-Json
        $process=Get-CimInstance Win32_Process -Filter ('ProcessId='+[int]$record.pid)
        $cmdLine=if($process -and $process.CommandLine){[string]$process.CommandLine}else{''}
        if($state.distribution -ne 'portable-preview' -or !$process -or !$cmdLine.Contains((Join-Path $root 'app/workbench.jar'))){throw '端口由另一个工作台使用，请先关闭它。'}
        if(!$NoBrowser){Start-Process $url};Write-Output '工作台已在运行，保留原启停状态。';return
    }
    if(Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue){throw '端口被其他程序占用，未启动。'}
    $java=Join-Path $root 'runtime/java/bin/java.exe';$node=Join-Path $root 'runtime/node/node.exe';$jar=Join-Path $root 'app/workbench.jar';$driver=Join-Path $root 'driver'
    foreach($file in @($java,$node,$jar,(Join-Path $driver 'package/cli.js'))){if(!(Test-Path -LiteralPath $file -PathType Leaf)){throw '发布包不完整，请完整解压下载的Windows便携包。'}}
    $manifest=Get-Content -LiteralPath (Join-Path $root 'release-manifest.json') -Raw -Encoding UTF8|ConvertFrom-Json
    if((Get-FileHash -LiteralPath $jar -Algorithm SHA256).Hash.ToLowerInvariant() -ne $manifest.jarSha256){throw '程序校验失败，请重新下载发布包。'}
    $browser=if($c.browserPath){[string]$c.browserPath}else{''}
    if($browser -and !(Test-Path -LiteralPath $browser -PathType Leaf)){throw ('配置的浏览器路径不存在：'+$browser)}
    if(!$browser){$browser=Find-Browser}
    if(!$browser){throw '未找到Chrome或Edge。请安装浏览器，或在“配置模型”中填写浏览器程序路径。'}
    $provider=if($c.provider){[string]$c.provider}else{'api'}
    $cliExec=if($c.PSObject.Properties.Name -contains 'cliPath' -and $c.cliPath){[string]$c.cliPath}elseif($c.PSObject.Properties.Name -contains 'codexPath' -and $c.codexPath){[string]$c.codexPath}else{Find-Cli $provider}
    $cliArgs=if($c.PSObject.Properties.Name -contains 'cliArgs' -and $c.cliArgs){[string]$c.cliArgs}else{''}
    $proxyArg=Resolve-SystemProxy
    foreach($name in @('logs','app/db')){New-Item -ItemType Directory -Path (Join-Path $root $name) -Force|Out-Null}
    $arguments=@('-Dfile.encoding=UTF-8',('-Dplaywright.cli.dir="'+$driver+'"'),'-jar',('"'+$jar+'"'),'--server.address=127.0.0.1',('--server.port='+$port),'--internship.browser-enabled=false','--internship.live-enabled=false','--internship.sending-enabled=false','--internship.model-enabled=false','--internship.v2.enabled=true','--internship.v2.protect-production-accounts=false','--internship.v2.live-enabled=true','--internship.v2.model-enabled=true','--internship.v2.sending-enabled=true','--internship.v2.notifications-enabled=true',('--internship.browser-executable="'+$browser+'"'),('--internship.model-provider='+$provider),('--internship.model-name='+$c.model),('--internship.codex-fast-mode='+([bool]$c.fastMode).ToString().ToLowerInvariant()))
    if($proxyArg){$arguments+=('--internship.model-proxy='+$proxyArg)}
    $envNames=@('PLAYWRIGHT_NODEJS_PATH','WORKBENCH_LOG_FILE','WORKBENCH_MODEL_PROVIDER','WORKBENCH_API_KEY','WORKBENCH_API_BASE','WORKBENCH_API_MODEL','WORKBENCH_CLI_EXECUTABLE','WORKBENCH_CLI_ARGS','WORKBENCH_CLI_MODEL')
    $saved=@{};foreach($name in $envNames){$saved[$name]=[Environment]::GetEnvironmentVariable($name,'Process')}
    try{
        $env:PLAYWRIGHT_NODEJS_PATH=$node
        $env:WORKBENCH_LOG_FILE=(Join-Path $root 'logs/app.log')
        $env:WORKBENCH_MODEL_PROVIDER=$provider
        $env:WORKBENCH_API_KEY='';$env:WORKBENCH_API_BASE='';$env:WORKBENCH_API_MODEL=''
        $env:WORKBENCH_CLI_EXECUTABLE=$cliExec;$env:WORKBENCH_CLI_ARGS=$cliArgs;$env:WORKBENCH_CLI_MODEL=[string]$c.model
        if($provider -eq 'api'){
            if($c.encryptedApiKey){$secure=ConvertTo-SecureString $c.encryptedApiKey;$credential=New-Object Net.NetworkCredential('', $secure);$env:WORKBENCH_API_KEY=$credential.Password}
            $env:WORKBENCH_API_BASE=[string]$c.apiBase;$env:WORKBENCH_API_MODEL=[string]$c.model
        }
        $stamp=[DateTime]::Now.ToString('yyyyMMdd-HHmmss-fff')
        $process=Start-Process -FilePath $java -ArgumentList $arguments -WorkingDirectory (Join-Path $root 'app') -WindowStyle Hidden -PassThru -RedirectStandardOutput (Join-Path $root ('logs/service-'+$stamp+'.log')) -RedirectStandardError (Join-Path $root ('logs/error-'+$stamp+'.log'))
    }finally{foreach($name in $envNames){[Environment]::SetEnvironmentVariable($name,$saved[$name],'Process')}}
    @{pid=$process.Id;startedAt=$process.StartTime.ToUniversalTime().ToString('o');root=$root;port=$port}|ConvertTo-Json|Set-Content -LiteralPath $registry -Encoding UTF8
    $until=[DateTime]::UtcNow.AddSeconds(60);$state=$null
    do{Start-Sleep -Seconds 1;$state=Read-State $port;if(!(Get-Process -Id $process.Id -ErrorAction SilentlyContinue)){throw '工作台启动失败，详情在logs文件夹。'}}while(!$state -and [DateTime]::UtcNow -lt $until)
    if(!$state){throw '工作台仍未就绪，请查看logs文件夹；没有启动第二份。'}
    if(!$NoBrowser){Start-Process $url};Write-Output ('工作台已就绪：'+$url+'；定时状态：'+[bool]$state.schedule.enabled)
}finally{if($locked){$mutex.ReleaseMutex()};$mutex.Dispose()}
