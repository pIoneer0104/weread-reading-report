# ============================================================
#  批量验证统计
#  从本地数据库汇总七章长文的生成结果，输出汇总与逐章明细。
#  指标口径见 docs/experiment.md。
#
#  运行前设置数据库密码：
#      $env:DB_PASSWORD = "你的密码"
#  执行：
#      powershell -ExecutionPolicy Bypass -File scripts\batch-validate.ps1
#
#  输出：
#      docs/experiment-summary.csv   汇总指标
#      docs/experiment-chapters.csv  逐章明细（不含任何书籍内容）
# ============================================================

param(
    [string]$DbHost = "127.0.0.1",
    [int]$DbPort = 3306,
    [string]$DbUser = "root",
    [string]$DbName = "reading_report",
    [string]$OutDir = "docs"
)

$ErrorActionPreference = "Stop"
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }

$mysql = $env:MYSQL_BIN
if ([string]::IsNullOrWhiteSpace($mysql)) { $mysql = "mysql" }
if (-not (Get-Command $mysql -ErrorAction SilentlyContinue)) {
    Write-Host "[X] 找不到 mysql 客户端，请把它的 bin 目录加入 PATH，或设置 MYSQL_BIN 指向 mysql.exe" -ForegroundColor Red
    exit 1
}
if ([string]::IsNullOrWhiteSpace($env:DB_PASSWORD)) {
    Write-Host "[X] 没有找到 DB_PASSWORD" -ForegroundColor Red
    Write-Host '    请先执行：$env:DB_PASSWORD = "你的数据库密码"' -ForegroundColor Yellow
    exit 1
}
# mysql 客户端从 MYSQL_PWD 读取密码，避免把密码放进命令行参数
$env:MYSQL_PWD = $env:DB_PASSWORD

function Invoke-Sql {
    param([string]$Sql)
    $rows = @(& $mysql -h $DbHost -P $DbPort -u $DbUser -D $DbName `
        --default-character-set=utf8mb4 -B -N -e $Sql 2>&1)
    if ($LASTEXITCODE -ne 0) {
        throw "SQL 执行失败：$($rows -join ' ')"
    }
    # 逗号防止只有一行时被展开成字符串，调用方仍能按数组索引
    return ,$rows
}

Write-Host ""
Write-Host "===== 批量验证统计 =====" -ForegroundColor Cyan

$base = (Invoke-Sql @"
SELECT COUNT(DISTINCT report_id), COUNT(*),
       SUM(status='done'), SUM(status='needs_review'), SUM(status='fallback')
FROM report_chapter
"@)[0] -split "`t"

$reports     = [int]$base[0]
$chapters    = [int]$base[1]
$done        = [int]$base[2]
$needsReview = [int]$base[3]
$fallback    = [int]$base[4]

$fallbackReports = [int]((Invoke-Sql "SELECT COUNT(DISTINCT report_id) FROM report_chapter WHERE status='fallback'")[0])
$firstPass = [int]((Invoke-Sql @"
SELECT COUNT(*) FROM report_chapter c
WHERE c.status='done'
  AND (SELECT COUNT(*) FROM ai_call_log a
       WHERE a.report_id=c.report_id AND a.chapter_key=c.chapter_key AND a.stage='chapter')=1
"@)[0])
$chapterCalls = [int]((Invoke-Sql "SELECT COUNT(*) FROM ai_call_log WHERE stage='chapter'")[0])
$totalTokens  = [long]((Invoke-Sql "SELECT SUM(prompt_tokens+completion_tokens) FROM report_chapter")[0])

$passRate      = [math]::Round($done / $chapters * 100, 1)
$firstPassRate = [math]::Round($firstPass / $chapters * 100, 1)
$avgCalls      = [math]::Round($chapterCalls / $chapters, 2)
$tokensPerReport = [math]::Round($totalTokens / $reports)
$tokensPerChapter = [math]::Round($totalTokens / $chapters)

Write-Host ("  报告数        {0}" -f $reports) -ForegroundColor White
Write-Host ("  章节数        {0}" -f $chapters) -ForegroundColor White
Write-Host ("  通过 done     {0}  ({1}%)" -f $done, $passRate) -ForegroundColor Green
Write-Host ("  复核 needs_review {0}" -f $needsReview) -ForegroundColor Yellow
Write-Host ("  兜底 fallback {0} 章 / {1} 份报告" -f $fallback, $fallbackReports) -ForegroundColor Yellow
Write-Host ("  平均调用      {0} 次/章" -f $avgCalls) -ForegroundColor White
Write-Host ("  首次通过      {0} 章 ({1}%)" -f $firstPass, $firstPassRate) -ForegroundColor White
Write-Host ("  token 合计    {0}，单份约 {1}，单章约 {2}" -f $totalTokens, $tokensPerReport, $tokensPerChapter) -ForegroundColor White

if (-not (Test-Path $OutDir)) {
    New-Item -ItemType Directory -Path $OutDir -Force | Out-Null
}

$summaryPath = Join-Path $OutDir "experiment-summary.csv"
$summary = @(
    "metric,value",
    "reports,$reports",
    "chapters,$chapters",
    "done,$done",
    "needs_review,$needsReview",
    "fallback,$fallback",
    "fallback_reports,$fallbackReports",
    "chapter_pass_rate_percent,$passRate",
    "first_attempt_pass,$firstPass",
    "first_attempt_pass_rate_percent,$firstPassRate",
    "avg_chapter_calls,$avgCalls",
    "total_tokens,$totalTokens",
    "tokens_per_report,$tokensPerReport",
    "tokens_per_chapter,$tokensPerChapter"
)
[System.IO.File]::WriteAllLines((Resolve-Path $OutDir).Path + "\experiment-summary.csv", $summary,
    (New-Object System.Text.UTF8Encoding($false)))

$detail = Invoke-Sql @"
SELECT c.report_id, c.chapter_key, c.status, c.word_count,
       (SELECT COUNT(*) FROM ai_call_log a
        WHERE a.report_id=c.report_id AND a.chapter_key=c.chapter_key AND a.stage='chapter') AS attempts,
       c.prompt_tokens, c.completion_tokens
FROM report_chapter c
ORDER BY c.report_id, c.id
"@

$detailPath = Join-Path $OutDir "experiment-chapters.csv"
$lines = New-Object System.Collections.Generic.List[string]
$lines.Add("report_id,chapter_key,status,word_count,attempts,prompt_tokens,completion_tokens")
foreach ($row in $detail) {
    $lines.Add(($row -split "`t") -join ",")
}
[System.IO.File]::WriteAllLines((Resolve-Path $OutDir).Path + "\experiment-chapters.csv", $lines,
    (New-Object System.Text.UTF8Encoding($false)))

Write-Host ""
Write-Host ("已写入 {0}" -f $summaryPath) -ForegroundColor Green
Write-Host ("已写入 {0}（{1} 行）" -f $detailPath, $detail.Count) -ForegroundColor Green
Write-Host ""
