# ============================================================
#  probe-status.ps1  —  解码 markedStatus，并确认 readUpdateTime 能否作为"最近阅读时间"
#  用法：确保当前窗口已设置 $env:WEREAD_API_KEY，然后运行本脚本
# ============================================================

$ErrorActionPreference = "Stop"
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }

$gateway = "https://i.weread.qq.com/api/agent/gateway"
$skillVersion = "1.0.6"

if ([string]::IsNullOrWhiteSpace($env:WEREAD_API_KEY)) {
    Write-Host "[X] 没有找到环境变量 WEREAD_API_KEY，请先设置后再运行" -ForegroundColor Red
    exit 1
}

function Call-Gateway {
    param([hashtable]$Payload)

    $json = $Payload | ConvertTo-Json -Compress
    $jf = [System.IO.Path]::GetTempFileName()
    $of = [System.IO.Path]::GetTempFileName()
    [System.IO.File]::WriteAllText($jf, $json, (New-Object System.Text.UTF8Encoding($false)))

    $cargs = @(
        "-s", "-X", "POST", $gateway,
        "-H", "Authorization: Bearer $($env:WEREAD_API_KEY)",
        "-H", "Content-Type: application/json",
        "--data-binary", "@$jf",
        "-o", $of,
        "-w", "%{http_code}"
    )
    $code = & curl.exe @cargs 2>$null
    Remove-Item $jf -ErrorAction SilentlyContinue

    $raw = Get-Content $of -Raw -Encoding UTF8
    Remove-Item $of -ErrorAction SilentlyContinue

    return [pscustomobject]@{ Code = "$code".Trim(); Raw = $raw }
}

function FromUnix($ts) {
    if ($null -eq $ts -or "$ts" -eq "" -or $ts -eq 0) { return "-" }
    return ([datetimeoffset]::FromUnixTimeSeconds([int64]$ts)).ToLocalTime().ToString("yyyy-MM-dd")
}

# ---------- 1. 拉书架，建立 bookId -> 书籍 映射 ----------
$shelfResp = Call-Gateway @{ api_name = "/shelf/sync"; skill_version = $skillVersion }
$shelf = $shelfResp.Raw | ConvertFrom-Json
$shelfBooks = @($shelf.books)
$shelfMap = @{}
foreach ($b in $shelfBooks) { $shelfMap[$b.bookId] = $b }

Write-Host "===== 书架概览 =====" -ForegroundColor Cyan
Write-Host "书架书籍数: $($shelfBooks.Count)"
$finDist = $shelfBooks | Group-Object finishReading | ForEach-Object { "finishReading=$($_.Name):$($_.Count)本" }
Write-Host ("finishReading 分布: " + ($finDist -join '   '))
$hasReadUpd = @($shelfBooks | Where-Object { $null -ne $_.readUpdateTime -and $_.readUpdateTime -ne 0 }).Count
Write-Host "有 readUpdateTime 的书: $hasReadUpd / $($shelfBooks.Count)"

# ---------- 2. 拉全部笔记书（带分页）----------
$allNb = @()
$lastSort = $null
while ($true) {
    $pl = @{ api_name = "/user/notebooks"; skill_version = $skillVersion; count = 50 }
    if ($null -ne $lastSort) { $pl["lastSort"] = $lastSort }
    $resp = Call-Gateway $pl
    if ($resp.Code -ne "200") { Write-Host "  笔记接口返回 HTTP $($resp.Code)" -ForegroundColor Red; break }
    $o = $resp.Raw | ConvertFrom-Json
    $allNb += @($o.books)
    if ($o.hasMore -eq 1 -and @($o.books).Count -gt 0) {
        $lastSort = @($o.books)[-1].sort
    } else { break }
}

Write-Host ""
Write-Host "===== markedStatus 取值分布（共 $($allNb.Count) 本有笔记的书）=====" -ForegroundColor Cyan
$allNb | Group-Object markedStatus | Sort-Object Name | ForEach-Object {
    Write-Host ("  markedStatus = {0}   -> {1} 本" -f $_.Name, $_.Count)
}

Write-Host ""
Write-Host "===== 逐本明细 =====" -ForegroundColor Cyan
Write-Host ("{0,-26} {1,12} {2,9} {3,13} {4,14} {5,6} {6,7}" -f "书名","markedStatus","progress","finishRead","最近阅读","note","review")
foreach ($x in $allNb) {
    $title = if ($x.book -and $x.book.title) { $x.book.title } else { $x.bookId }
    if ($title.Length -gt 24) { $title = $title.Substring(0, 24) }
    $sb = $shelfMap[$x.bookId]
    $fr = if ($sb) { $sb.finishReading } else { "N/A" }
    $ru = if ($sb) { FromUnix $sb.readUpdateTime } else { "N/A" }
    Write-Host ("{0,-26} {1,12} {2,9} {3,13} {4,14} {5,6} {6,7}" -f $title, $x.markedStatus, $x.readingProgress, $fr, $ru, $x.noteCount, $x.reviewCount)
}

Write-Host ""
Write-Host "===== 书架前 8 本（验证 readUpdateTime 是否等于最近阅读时间）=====" -ForegroundColor Cyan
$n = [Math]::Min(7, $shelfBooks.Count - 1)
foreach ($b in @($shelfBooks)[0..$n]) {
    $t = if ($b.title.Length -gt 22) { $b.title.Substring(0, 22) } else { $b.title }
    Write-Host ("  {0,-24} finish={1}  readUpdateTime={2}  updateTime={3}" -f $t, $b.finishReading, (FromUnix $b.readUpdateTime), (FromUnix $b.updateTime))
}

Write-Host ""
Write-Host "探测结束。请把完整输出贴回。" -ForegroundColor White
