param([switch]$Quiet)
$ErrorActionPreference='Stop'
$env:PSModulePath=(Join-Path $PSHOME 'Modules')+';'+$env:PSModulePath
Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing
$file=Join-Path $PSScriptRoot 'config/launcher.json'
$settings=[ordered]@{
    provider='api'
    model=''
    apiBase='https://api.openai.com/v1'
    encryptedApiKey=''
    cliPath=''
    cliArgs=''
    browserPath=''
    codexPath=''
    port=9567
    fastMode=$false
}
if(Test-Path -LiteralPath $file){
    $old=Get-Content -LiteralPath $file -Raw -Encoding UTF8|ConvertFrom-Json
    foreach($key in @($settings.Keys)){if($old.PSObject.Properties.Name -contains $key){$settings[$key]=$old.$key}}
    if(!$settings.cliPath -and $settings.codexPath){$settings.cliPath=$settings.codexPath}
}
$providers=@(
    @{id='api';label='通用模型 API（OpenAI兼容 / Anthropic / Gemini / 本地Ollama或代理）'}
    @{id='antigravity';label='Antigravity CLI（本机订阅直连，无需API密钥）'}
    @{id='claude';label='Claude Code CLI（本机订阅直连，无需API密钥）'}
    @{id='gemini';label='Gemini CLI（本机订阅直连，无需API密钥）'}
    @{id='codex';label='Codex CLI（本机订阅直连，无需API密钥）'}
    @{id='custom-cli';label='自定义本地 CLI 命令（任意无API订阅工具或脚本）'}
)
$selectedIndex=0
for($i=0;$i -lt $providers.Count;$i++){if($providers[$i].id -eq $settings.provider){$selectedIndex=$i;break}}

$form=New-Object Windows.Forms.Form
$form.Text='求职投递工作台 · 模型与环境配置';$form.Size=New-Object Drawing.Size(680,715);$form.StartPosition='CenterScreen';$form.FormBorderStyle='FixedDialog';$form.MaximizeBox=$false
function Add-Field($name,$title,$top,$value){
    $label=New-Object Windows.Forms.Label;$label.Text=$title;$label.Location=New-Object Drawing.Point(22,$top);$label.Size=New-Object Drawing.Size(625,22);$form.Controls.Add($label)
    $box=New-Object Windows.Forms.TextBox;$box.Name=$name;$box.Text=[string]$value;$box.Location=New-Object Drawing.Point(22,($top+23));$box.Size=New-Object Drawing.Size(620,26);$form.Controls.Add($box)
    return $box
}
$intro=New-Object Windows.Forms.Label;$intro.Text='支持任意模型 API，也支持无 API 的本机订阅工具 CLI。每位使用者连接自己的账号，程序不附带共享额度。';$intro.Location=New-Object Drawing.Point(22,12);$intro.Size=New-Object Drawing.Size(625,32);$form.Controls.Add($intro)
$providerBox=New-Object Windows.Forms.ComboBox;$providerBox.DropDownStyle='DropDownList'
foreach($p in $providers){[void]$providerBox.Items.Add($p.label)}
$providerBox.SelectedIndex=$selectedIndex;$providerBox.Location=New-Object Drawing.Point(22,48);$providerBox.Size=New-Object Drawing.Size(620,28);$form.Controls.Add($providerBox)

$model=Add-Field 'model' '模型名称（API必填；订阅CLI可留空使用默认模型）' 88 $settings.model
$apiBase=Add-Field 'apiBase' 'API地址（支持 /v1、/chat/completions、/responses、/messages、:generateContent 或本机代理）' 150 $settings.apiBase
$apiKey=Add-Field 'apiKey' 'API密钥（本机加密保存；已保存可留空；本机 http://127.0.0.1 服务可留空）' 212 '';$apiKey.UseSystemPasswordChar=$true
$cliPath=Add-Field 'cliPath' '本地CLI程序路径或命令名（Antigravity/Claude/Gemini/Codex可留空自动检测）' 274 $settings.cliPath
$cliArgs=Add-Field 'cliArgs' '自定义CLI参数模板（可选；支持 {model} {prompt_file} {schema_file} {output_file}，留空走stdin/stdout）' 336 $settings.cliArgs
$browser=Add-Field 'browser' 'Chrome / Edge 程序路径（一般留空自动检测，非用户资料目录）' 398 $settings.browserPath
$portBox=Add-Field 'port' '工作台本地端口（本机v2一般用9537，独立便携包默认9567）' 460 $settings.port

$hint=New-Object Windows.Forms.Label;$hint.Text='说明：模型接入方式与模型名可在打开网页后随时热切换（无需重启）；此处主要用于提前调整本地端口或手动指定浏览器路径。';$hint.Location=New-Object Drawing.Point(22,526);$hint.Size=New-Object Drawing.Size(620,46);$form.Controls.Add($hint)
$save=New-Object Windows.Forms.Button;$save.Text='保存配置';$save.Location=New-Object Drawing.Point(22,588);$save.Size=New-Object Drawing.Size(140,36);$form.Controls.Add($save)

$save.Add_Click({try{
    $chosen=$providers[$providerBox.SelectedIndex].id
    $modelText=$model.Text.Trim()
    if($modelText -and $modelText -notmatch '^[A-Za-z0-9_.:/@-]+$'){throw '模型名称包含不支持的字符。'}
    $portVal=[int]$portBox.Text.Trim()
    if($portVal -lt 1024 -or $portVal -gt 65535 -or $portVal -eq 9527){throw '端口须在 1024—65535 之间（避开旧版 9527）。'}
    $settings.provider=$chosen
    $settings.model=$modelText
    $settings.apiBase=$apiBase.Text.Trim()
    $settings.cliPath=$cliPath.Text.Trim()
    $settings.codexPath=if($chosen -eq 'codex'){$settings.cliPath}else{''}
    $settings.cliArgs=$cliArgs.Text.Trim()
    $settings.browserPath=$browser.Text.Trim()
    $settings.port=$portVal
    if($chosen -eq 'api'){
        $uri=[Uri]$settings.apiBase
        $isLocal=$uri.IsLoopback -or $uri.Host -in @('127.0.0.1','localhost','::1')
        if(!$uri.IsAbsoluteUri -or $uri.UserInfo -or $uri.Query -or $uri.Fragment -or !($uri.Scheme -eq 'https' -or ($uri.Scheme -eq 'http' -and $isLocal))){throw 'API地址须为 HTTPS，或本机 HTTP 地址（127.0.0.1 / localhost）。'}
        if(!$modelText -and $settings.apiBase.ToLowerInvariant() -notlike '*:generatecontent*'){throw 'API 模式请填写模型名称。'}
        if($apiKey.Text){$settings.encryptedApiKey=ConvertFrom-SecureString (ConvertTo-SecureString $apiKey.Text -AsPlainText -Force)}
        if(!$isLocal -and !$settings.encryptedApiKey){throw '远程 HTTPS API 请填写自己的 API 密钥。'}
    }
    if($chosen -eq 'custom-cli' -and !$settings.cliPath){throw '自定义 CLI 模式请填写可执行程序路径或命令名。'}
    if($settings.browserPath -and !(Test-Path -LiteralPath $settings.browserPath -PathType Leaf)){throw '指定的浏览器程序不存在，请重新选择或留空自动检测。'}
    if($settings.cliPath -and ($settings.cliPath.Contains('\') -or $settings.cliPath.Contains('/')) -and !(Test-Path -LiteralPath $settings.cliPath -PathType Leaf)){throw '指定的 CLI 程序不存在，请检查路径。'}
    New-Item -ItemType Directory -Path (Split-Path $file -Parent) -Force|Out-Null
    $temp=$file+'.tmp';$settings|ConvertTo-Json|Set-Content -LiteralPath $temp -Encoding UTF8;Move-Item -LiteralPath $temp -Destination $file -Force
    $form.DialogResult=[Windows.Forms.DialogResult]::OK;$form.Close()
}catch{[Windows.Forms.MessageBox]::Show($_.Exception.Message,'配置未保存')|Out-Null}})
$result=$form.ShowDialog();$form.Dispose();if($result -ne [Windows.Forms.DialogResult]::OK){throw '配置已取消，未启动。'}
