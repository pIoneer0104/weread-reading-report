# ============================================================
#  探测：书籍内容类接口
#  目的：确认能否拿到 简介 / 章节结构 / 热门划线
#  这三样是"AI 结合书籍具体内容做解读"的数据基础
#
#  运行前设置 Key（用户级，只需一次）：
#    [Environment]::SetEnvironmentVariable("WEREAD_API_KEY","wrk-你的key","User")
# ============================================================

$ErrorActionPreference = "Stop"
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }

$gateway = "https://i.weread.qq.com/api/agent/gateway"
$skillVersion = "1.0.6"
$outDir = "d:\考研\reading-clock\data\raw\book"

$apiKey = $env:WEREAD_API_KEY
if ([string]::IsNullOrWhiteSpace($apiKey)) {
    $apiKey = [Environment]::GetEnvironmentVariable('WEREAD_API_KEY', 'User')
}
if ([string]::IsNullOrWhiteSpace($apiKey)) {
    Write-Host "[X] 未找到 WEREAD_API_KEY" -ForegroundColor Red
    Write-Host '    请先执行（只需一次）：' -ForegroundColor Yellow
    Write-Host '    [Environment]::SetEnvironmentVariable("WEREAD_API_KEY","wrk-你的key","User")' -ForegroundColor White
    exit 1
}
$apiKey = $apiKey.Trim()

if (-not (Test-Path $outDir)) { New-Item -ItemType Directory -Path $outDir -Force | Out-Null }

function Invoke-Raw {
    param([string]$ApiName, [hashtable]$Extra)
    $payload = @{ api_name = $ApiName; skill_version = $skillVersion }
    foreach ($k in $Extra.Keys) { $payload[$k] = $Extra[$k] }
    $json = $payload | ConvertTo-Json -Compress
    $jf = [System.IO.Path]::GetTempFileName()
    $rf = [System.IO.Path]::GetTempFileName()
    [System.IO.File]::WriteAllText($jf, $json, (New-Object System.Text.UTF8Encoding($false)))
    $code = & curl.exe -s -X POST $gateway -H "Authorization: Bearer $apiKey" -H "Content-Type: application/json" --data-binary "@$jf" -o $rf -w "%{http_code}"
    Remove-Item $jf -ErrorAction SilentlyContinue
    $code = "$code".Trim()
    $raw = ""
    if (Test-Path $rf) { $raw = Get-Content $rf -Raw -Encoding UTF8 }
    Remove-Item $rf -ErrorAction SilentlyContinue
    return @{ code = $code; raw = $raw }
}

function Try-Api {
    param([string]$Label, [string[]]$Candidates, [hashtable]$Extra)
    foreach ($name in $Candidates) {
        $r = Invoke-Raw -ApiName $name -Extra $Extra
        if ($r.code -ne "200") {
            Write-Host ("  [HTTP {0}] {1}  <- {2}" -f $r.code, $Label, $name) -ForegroundColor DarkYellow
            continue
        }
        $obj = $null
        try { $obj = $r.raw | ConvertFrom-Json } catch { }
        if (-not $obj) { Write-Host ("  [非JSON] {0}  <- {1}" -f $Label, $name) -ForegroundColor DarkYellow; continue }
        if ($obj.errcode -and $obj.errcode -ne 0) {
            Write-Host ("  [errcode={0}] {1}  <- {2}" -f $obj.errcode, $Label, $name) -ForegroundColor DarkYellow
            continue
        }
        $safe = ($name -replace '[^a-zA-Z0-9]', '_')
        $target = Join-Path $outDir ("{0}{1}.json" -f $Label, $safe)
        [System.IO.File]::WriteAllText($target, $r.raw, (New-Object System.Text.UTF8Encoding($false)))
        Write-Host ("  [OK] {0}  <- {1}  ({2} 字节)" -f $Label, $name, $r.raw.Length) -ForegroundColor Green
        return @{ name = $name; obj = $obj; file = $target }
    }
    Write-Host ("  [X] {0} 所有候选都失败" -f $Label) -ForegroundColor Red
    return $null
}

# 取字段：兼容 { xxx } 与 { data: { xxx } } 两种结构
function Get-Field {
    param($Obj, [string]$Name)
    if ($null -eq $Obj) { return $null }
    $p = $Obj.PSObject.Properties[$Name]
    if ($p) { return $p.Value }
    if ($Obj.data) {
        $q = $Obj.data.PSObject.Properties[$Name]
        if ($q) { return $q.Value }
    }
    return $null
}

$bookId = "22799671"
$title = "半生缘"

Write-Host ""
Write-Host "===== 探测目标：$title ($bookId) =====" -ForegroundColor Cyan

# ---------- 1. 书籍详情：简介、字数、评分、分类 ----------
Write-Host ""
Write-Host ">> /book/info" -ForegroundColor White
$info = Try-Api -Label "info" -Candidates @("/book/info", "/web/book/info") -Extra @{ bookId = $bookId }
if ($info) {
    $o = $info.obj
    Write-Host ("    顶层字段: {0}" -f ($o.PSObject.Properties.Name -join ', ')) -ForegroundColor DarkGray
    if ($o.data) { Write-Host ("    data 字段: {0}" -f ($o.data.PSObject.Properties.Name -join ', ')) -ForegroundColor DarkGray }

    $t = Get-Field $o "title"
    $a = Get-Field $o "author"
    $cat = Get-Field $o "category"
    $wc = Get-Field $o "wordCount"
    $intro = Get-Field $o "intro"
    if ($null -ne $t) { Write-Host "    书名: $t" -ForegroundColor Green }
    if ($null -ne $a) { Write-Host "    作者: $a" -ForegroundColor Green }
    if ($null -ne $cat) { Write-Host "    分类: $cat" -ForegroundColor Green }
    if ($null -ne $wc) { Write-Host "    字数: $wc" -ForegroundColor Green }
    if ($intro) {
        $cut = [string]$intro
        if ($cut.Length -gt 300) { $cut = $cut.Substring(0, 300) + "..." }
        Write-Host "    简介(前300字):" -ForegroundColor Green
        Write-Host "    $cut" -ForegroundColor Gray
    } else {
        Write-Host "    [!] 没有 intro 字段" -ForegroundColor Yellow
    }
}

# ---------- 2. 章节结构 ----------
Write-Host ""
Write-Host ">> /book/chapterinfo" -ForegroundColor White
$chap = Try-Api -Label "chapters" -Candidates @("/book/chapterinfo", "/web/book/chapterinfo") -Extra @{ bookId = $bookId }
if ($chap) {
    $o = $chap.obj
    $chapters = Get-Field $o "chapters"
    if ($null -eq $chapters) { $chapters = Get-Field $o "chapterInfos" }
    if ($chapters) {
        $arr = @($chapters)
        Write-Host ("    章节数: {0}" -f $arr.Count) -ForegroundColor Green
        if ($arr.Count -gt 0) {
            Write-Host ("    单章字段: {0}" -f ($arr[0].PSObject.Properties.Name -join ', ')) -ForegroundColor DarkGray
        }
        Write-Host "    前 10 章:" -ForegroundColor Green
        $n = [Math]::Min(10, $arr.Count)
        for ($i = 0; $i -lt $n; $i++) {
            $ct = Get-Field $arr[$i] "title"
            Write-Host ("      {0}. {1}" -f ($i + 1), $ct) -ForegroundColor Gray
        }
    } else {
        Write-Host "    [!] 没找到 chapters 数组" -ForegroundColor Yellow
    }
}

# ---------- 3. 热门划线 ----------
Write-Host ""
Write-Host ">> /book/underlines" -ForegroundColor White
$ul = Try-Api -Label "underlines" -Candidates @("/book/underlines", "/book/bookmarklist", "/web/book/underlines") -Extra @{ bookId = $bookId }
if ($ul) {
    $o = $ul.obj
    $items = Get-Field $o "underlines"
    if ($null -eq $items) { $items = Get-Field $o "bookmarks" }
    if ($null -eq $items) { $items = Get-Field $o "items" }
    if ($items) {
        $arr = @($items)
        Write-Host ("    划线数: {0}" -f $arr.Count) -ForegroundColor Green
        if ($arr.Count -gt 0) {
            Write-Host ("    单条字段: {0}" -f ($arr[0].PSObject.Properties.Name -join ', ')) -ForegroundColor DarkGray
        }
        Write-Host "    前 5 条:" -ForegroundColor Green
        $n = [Math]::Min(5, $arr.Count)
        for ($i = 0; $i -lt $n; $i++) {
            $mt = Get-Field $arr[$i] "markText"
            if (-not $mt) { $mt = Get-Field $arr[$i] "text" }
            if (-not $mt) { $mt = Get-Field $arr[$i] "content" }
            Write-Host ("      - {0}" -f $mt) -ForegroundColor Gray
        }
    } else {
        Write-Host "    [!] 没找到划线数组" -ForegroundColor Yellow
    }
}

# ---------- 4. 阅读进度详情 ----------
Write-Host ""
Write-Host ">> /book/readinfo" -ForegroundColor White
$rd = Try-Api -Label "readinfo" -Candidates @("/book/readinfo", "/web/book/readinfo") -Extra @{ bookId = $bookId }
if ($rd) {
    $o = $rd.obj
    Write-Host ("    顶层字段: {0}" -f ($o.PSObject.Properties.Name -join ', ')) -ForegroundColor DarkGray
    if ($o.data) { Write-Host ("    data 字段: {0}" -f ($o.data.PSObject.Properties.Name -join ', ')) -ForegroundColor DarkGray }
    $prog = Get-Field $o "progress"
    if ($null -eq $prog) { $prog = Get-Field $o "readingProgress" }
    if ($null -ne $prog) { Write-Host "    进度: $prog" -ForegroundColor Green }
}

Write-Host ""
Write-Host "===== 探测结束，原始返回已存到 $outDir =====" -ForegroundColor Cyan
Write-Host "把上面的输出整段贴回来即可。" -ForegroundColor Gray
Write-Host ""
