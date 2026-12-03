# ============================================================
#  阅读生物钟 · 弃书分析数据集构建 v2
#  输入：data\raw 下的原始 JSON
#  输出：data\analysis 下的 books.csv / books.json / summary.json
#
#  判定口径：
#    everRead    = bookId 在 shareInfo.hadReadingBookIds 中（读过）
#    everFinished= bookId 在 shareInfo.finishReadingBookIds 中（读完）
#    读完        = everFinished
#    在读        = 读过、未读完、距参考时间 <= 30 天
#    阅读停滞    = 读过、未读完、31~90 天
#    弃书        = 读过、未读完、> 90 天
#    未翻开      = 从未读过（囤书）
# ============================================================

$ErrorActionPreference = "Stop"
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }

$rawDir = "d:\考研\reading-clock\data\raw"
$outDir = "d:\考研\reading-clock\data\analysis"
if (-not (Test-Path $outDir)) { New-Item -ItemType Directory -Path $outDir -Force | Out-Null }

function Read-Json([string]$name) {
    $path = Join-Path $rawDir "$name.json"
    if (-not (Test-Path $path)) { throw "缺少原始文件：$path" }
    return Get-Content $path -Raw -Encoding UTF8 | ConvertFrom-Json
}

$shelf = Read-Json "shelf"
$notes = Read-Json "notebooks"
$overall = Read-Json "readdata-overall"

$now = [DateTimeOffset]::Now
$referenceDate = $now.ToString("yyyy-MM-dd")
$activeDays = 30
$dormantDays = 90

# ---------- 索引 ----------
$hadSet = New-Object System.Collections.Generic.HashSet[string]
foreach ($id in @($overall.shareInfo.hadReadingBookIds)) { [void]$hadSet.Add("$id") }
$finSet = New-Object System.Collections.Generic.HashSet[string]
foreach ($id in @($overall.shareInfo.finishReadingBookIds)) { [void]$finSet.Add("$id") }

$noteMap = @{}
foreach ($n in @($notes.books)) { if ($n.bookId) { $noteMap["$($n.bookId)"] = $n } }

$readLongestMap = @{}
$rank = 0
foreach ($item in @($overall.readLongest)) {
    $rank++
    $bid = "$($item.book.bookId)"
    if ($bid) { $readLongestMap[$bid] = @{ readTime = [int]$item.readTime; rank = $rank } }
}

# ---------- 逐书 ----------
$rows = New-Object System.Collections.Generic.List[object]

foreach ($b in @($shelf.books)) {
    $bid = "$($b.bookId)"
    $everRead = $hadSet.Contains($bid)
    $everFinished = $finSet.Contains($bid)

    $refTime = if ($b.readUpdateTime) { [DateTimeOffset]::FromUnixTimeSeconds([long]$b.readUpdateTime).ToLocalTime() } else { $null }
    $days = if ($refTime) { [int][Math]::Floor(($now - $refTime).TotalDays) } else { $null }
    $refMeaning = if ($everRead) { "最后阅读时间" } else { "未读过，疑为加入书架时间" }

    if ($everFinished) { $state = "读完" }
    elseif (-not $everRead) { $state = "未翻开" }
    elseif ($null -eq $days) { $state = "无时间" }
    elseif ($days -le $activeDays) { $state = "在读" }
    elseif ($days -le $dormantDays) { $state = "阅读停滞" }
    else { $state = "弃书" }

    $cat = "$($b.category)".Trim()
    $catParent = if ($cat) { ($cat -split "-")[0] } else { "未分类" }
    $catChild = if ($cat -and ($cat -split "-").Count -gt 1) { ($cat -split "-")[1] } else { $cat }

    $note = $noteMap[$bid]
    $prog = $null
    if ($note -and $null -ne $note.readingProgress) { $prog = [int]$note.readingProgress }
    $band = if ($null -eq $prog) { "无数据" }
            elseif ($prog -lt 10) { "0-10%" }
            elseif ($prog -lt 30) { "10-30%" }
            elseif ($prog -lt 60) { "30-60%" }
            elseif ($prog -lt 90) { "60-90%" }
            else { "90-100%" }

    $rl = $readLongestMap[$bid]

    $rows.Add([PSCustomObject]@{
        bookId            = $bid
        title             = $b.title
        author            = $b.author
        category          = if ($cat) { $cat } else { "未分类" }
        categoryParent    = $catParent
        categoryChild     = $catChild
        everRead          = [int]$everRead
        everFinished      = [int]$everFinished
        shelfStatus       = $state
        refTime           = if ($refTime) { $refTime.ToString("yyyy-MM-dd HH:mm:ss") } else { "" }
        refTimeMeaning    = $refMeaning
        daysSinceRef      = $days
        readingProgress   = $prog
        progressBand      = $band
        noteCount         = if ($note) { [int]$note.noteCount } else { 0 }
        bookmarkCount     = if ($note) { [int]$note.bookmarkCount } else { 0 }
        reviewCount       = if ($note) { [int]$note.reviewCount } else { 0 }
        readTimeSeconds   = if ($rl) { $rl.readTime } else { $null }
        readTimeRank      = if ($rl) { $rl.rank } else { $null }
        isTop             = [int]$b.isTop
        secret            = [int]$b.secret
    })
}

# ---------- 汇总 ----------
$total = $rows.Count
$finished = @($rows | Where-Object { $_.shelfStatus -eq "读完" }).Count
$reading = @($rows | Where-Object { $_.shelfStatus -eq "在读" }).Count
$stalled = @($rows | Where-Object { $_.shelfStatus -eq "阅读停滞" }).Count
$abandoned = @($rows | Where-Object { $_.shelfStatus -eq "弃书" }).Count
$neverRead = @($rows | Where-Object { $_.shelfStatus -eq "未翻开" }).Count
$readNotFinished = $total - $finished - $neverRead

$hoardingRate = [Math]::Round($neverRead / $total * 100, 1)
$abandonRate = if ($readNotFinished -gt 0) { [Math]::Round($abandoned / $readNotFinished * 100, 1) } else { 0 }

$sleepBuckets = @(
    [PSCustomObject]@{ bucket = "0-30天";    count = @($rows | Where-Object { $_.shelfStatus -in @("在读", "阅读停滞", "弃书") -and $_.daysSinceRef -le 30 }).Count }
    [PSCustomObject]@{ bucket = "31-90天";   count = @($rows | Where-Object { $_.shelfStatus -in @("在读", "阅读停滞", "弃书") -and $_.daysSinceRef -gt 30 -and $_.daysSinceRef -le 90 }).Count }
    [PSCustomObject]@{ bucket = "91-180天";  count = @($rows | Where-Object { $_.shelfStatus -in @("在读", "阅读停滞", "弃书") -and $_.daysSinceRef -gt 90 -and $_.daysSinceRef -le 180 }).Count }
    [PSCustomObject]@{ bucket = "180天以上"; count = @($rows | Where-Object { $_.shelfStatus -in @("在读", "阅读停滞", "弃书") -and $_.daysSinceRef -gt 180 }).Count }
)

$statusByCategory = @($rows | Group-Object categoryParent | ForEach-Object {
    [PSCustomObject]@{
        category    = $_.Name
        total       = $_.Count
        finished    = @($_.Group | Where-Object { $_.shelfStatus -eq "读完" }).Count
        reading     = @($_.Group | Where-Object { $_.shelfStatus -eq "在读" }).Count
        stalled     = @($_.Group | Where-Object { $_.shelfStatus -eq "阅读停滞" }).Count
        abandoned   = @($_.Group | Where-Object { $_.shelfStatus -eq "弃书" }).Count
        neverRead   = @($_.Group | Where-Object { $_.shelfStatus -eq "未翻开" }).Count
    }
} | Sort-Object total -Descending)

$monthlyRef = @($rows | Where-Object { $_.refTime } | Group-Object { $_.refTime.Substring(0, 7) } | Sort-Object Name | ForEach-Object {
    [PSCustomObject]@{
        month     = $_.Name
        total     = $_.Count
        neverRead = @($_.Group | Where-Object { $_.shelfStatus -eq "未翻开" }).Count
        read      = @($_.Group | Where-Object { $_.shelfStatus -ne "未翻开" }).Count
    }
})

$progressCoverage = @($rows | Where-Object { $null -ne $_.readingProgress }).Count
$readTimeCoverage = @($rows | Where-Object { $null -ne $_.readTimeSeconds }).Count

$registTime = if ($overall.registTime) { [DateTimeOffset]::FromUnixTimeSeconds([long]$overall.registTime).ToLocalTime().ToString("yyyy-MM-dd") } else { "" }
$totalReadSeconds = [long]$overall.totalReadTime
$readDays = [int]$overall.readDays
$avgPerDayMinutes = if ($readDays -gt 0) { [Math]::Round($totalReadSeconds / $readDays / 60, 1) } else { 0 }

$readLongestTop = @($overall.readLongest | ForEach-Object {
    [PSCustomObject]@{
        bookId          = "$($_.book.bookId)"
        title           = $_.book.title
        author          = $_.book.author
        readTimeSeconds = [int]$_.readTime
        tags            = @($_.tags)
    }
})

$summary = [PSCustomObject]@{
    generatedAt = $now.ToString("yyyy-MM-dd HH:mm:ss")
    referenceDate = $referenceDate
    thresholds = [PSCustomObject]@{ activeWithinDays = $activeDays; dormantWithinDays = $dormantDays }
    shelf = [PSCustomObject]@{
        total            = $total
        finished         = $finished
        reading          = $reading
        stalled          = $stalled
        abandoned        = $abandoned
        neverRead        = $neverRead
        readNotFinished  = $readNotFinished
    }
    rates = [PSCustomObject]@{
        hoardingRatePct = $hoardingRate
        abandonRatePct  = $abandonRate
        finishRatePct   = [Math]::Round($finished / $total * 100, 1)
    }
    sleepBuckets      = $sleepBuckets
    statusByCategory  = $statusByCategory
    monthlyRef        = $monthlyRef
    coverage          = [PSCustomObject]@{
        progressAvailable = $progressCoverage
        progressTotal     = $total
        readTimeAvailable = $readTimeCoverage
        readTimeTotal     = $total
    }
    readingProfile    = [PSCustomObject]@{
        registDate           = $registTime
        totalReadSeconds     = $totalReadSeconds
        totalReadHours       = [Math]::Round($totalReadSeconds / 3600, 1)
        readDays             = $readDays
        avgMinutesPerReadDay = $avgPerDayMinutes
        authorCount          = [int]$overall.authorCount
        notesCount           = [int]$overall.shareInfo.notesCount
        readingWordCount     = [long]$overall.shareInfo.readingWordCount
    }
    preferCategory    = @($overall.preferCategory | ForEach-Object {
        [PSCustomObject]@{ title = $_.categoryTitle; parent = $_.parentCategoryTitle; readingTime = $_.readingTime; readingCount = $_.readingCount; val = $_.val }
    })
    readLongestTop    = $readLongestTop
}

# ---------- 输出 ----------
$rows | Export-Csv -Path (Join-Path $outDir "books.csv") -NoTypeInformation -Encoding UTF8

[PSCustomObject]@{
    generatedAt   = $now.ToString("yyyy-MM-dd HH:mm:ss")
    referenceDate = $referenceDate
    thresholds    = $summary.thresholds
    summary       = $summary
    books         = $rows
} | ConvertTo-Json -Depth 8 | Out-File -FilePath (Join-Path $outDir "books.json") -Encoding UTF8

$summary | ConvertTo-Json -Depth 8 | Out-File -FilePath (Join-Path $outDir "summary.json") -Encoding UTF8

Write-Host ""
Write-Host "===== 数据集已生成 v2 =====" -ForegroundColor Cyan
Write-Host "  书架 $total 本：读完 $finished / 在读 $reading / 阅读停滞 $stalled / 弃书 $abandoned / 未翻开 $neverRead" -ForegroundColor White
Write-Host "  囤书率 $hoardingRate%   真弃书率 $abandonRate%（弃书 / 读过未读完 $readNotFinished）" -ForegroundColor White
Write-Host "  覆盖率：进度 $progressCoverage/$total   单书时长 $readTimeCoverage/$total" -ForegroundColor Yellow
Write-Host ""
Write-Host "  读过未读完的睡眠分布：" -ForegroundColor White
$sleepBuckets | ForEach-Object { "    {0,-10} {1}" -f $_.bucket, $_.count }
Write-Host ""
Write-Host "  分类状态（Top 8）：" -ForegroundColor White
$statusByCategory | Select-Object -First 8 | ForEach-Object {
    "    {0,-10} 共{1,2}  读完{2,2}  在读{3,2}  停滞{4,2}  弃书{5,2}  未翻开{6,2}" -f $_.category, $_.total, $_.finished, $_.reading, $_.stalled, $_.abandoned, $_.neverRead
}
Write-Host ""
Write-Host "  输出目录：$outDir" -ForegroundColor Green
