param([string]$Date = '')
$ErrorActionPreference = 'Stop'
$isPortable = Test-Path -LiteralPath (Join-Path $PSScriptRoot 'app/workbench.jar') -PathType Leaf
$port = if ($isPortable) { 9567 } else { 9537 }
$configFile = Join-Path $PSScriptRoot 'config/launcher.json'
if (Test-Path -LiteralPath $configFile) {
    try {
        $cfg = Get-Content -LiteralPath $configFile -Raw -Encoding UTF8 | ConvertFrom-Json
        if ($cfg.port -and [int]$cfg.port -ge 1024 -and [int]$cfg.port -le 65535) { $port = [int]$cfg.port }
    } catch {}
}

# Prefer live workbench built-in API (works on fresh Windows with ZERO Python installed)
$query = if ($Date) { '?date=' + [Uri]::EscapeDataString($Date) } else { '' }
try {
    $resp = Invoke-RestMethod -Method Post -Uri ("http://127.0.0.1:$port/api/v2/daily-report/save" + $query) -TimeoutSec 15
    Write-Output ("日报已生成：" + $resp.savedMarkdownPath)
    Write-Output ("模式：" + $resp.jobTypeLabel + "；确认有效投递：" + $resp.totalDelivered + " 份；筛选候选：" + $resp.totalScreened + " 个")
    return
} catch {
    # Workbench not running; fall back to offline Python script if available.
}

$db = if ($isPortable) { Join-Path $PSScriptRoot 'app/data/parallel/workbench.db' } else { Join-Path $PSScriptRoot 'get_jobs/data/parallel/workbench.db' }
$outDir = if ($isPortable) { Join-Path $PSScriptRoot 'reports' } else { Join-Path $PSScriptRoot 'outputs/日报' }
if (!(Test-Path -LiteralPath $db -PathType Leaf)) {
    throw '尚未找到投递数据库，请先启动工作台并至少运行一轮筛选。'
}

$python = $null
foreach ($name in @('python.exe', 'py.exe')) {
    $cmd = Get-Command $name -ErrorAction SilentlyContinue
    if ($cmd -and $cmd.Source -notlike '*\WindowsApps\*') { $python = $cmd.Source; break }
}
if (!$python) {
    throw '工作台当前未运行且本机未安装 Python 3；请先双击“打开工作台”，然后在网页“每日投递日报”区域一键生成并保存。'
}

$arguments = @((Join-Path $PSScriptRoot 'scripts/daily_report.py'), '--database', $db, '--output', $outDir)
if ($Date) { $arguments += @('--date', $Date) }
$env:PYTHONIOENCODING = 'utf-8'
& $python @arguments
if ($LASTEXITCODE -ne 0) { throw '日报统计失败，请检查上方原因。' }
