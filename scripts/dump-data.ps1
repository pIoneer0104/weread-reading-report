# ============================================================
#  阅读生物钟 · 全量数据导出
#  用途：把微信读书接口的原始返回原样落盘，供后续字段分析
#
#  运行前先在当前窗口设置 Key：
#      $env:WEREAD_API_KEY = "wrk-xxxxxxxx"
#  然后执行：
#      powershell -ExecutionPolicy Bypass -File "d:\考研\reading-clock\scripts\dump-data.ps1"
# ============================================================

$ErrorActionPreference = "Stop"
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }

$gateway = "https://i.weread.qq.com/api/agent/gateway"
$skillVersion = "1.0.6"
$outDir = "d:\考研\reading-clock\data\raw"

if ([string]::IsNullOrWhiteSpace($env:WEREAD_API_KEY)) {
    Write-Host "[X] 没有找到 WEREAD_API_KEY" -ForegroundColor Red
    Write-Host '    请先执行：$env:WEREAD_API_KEY = "wrk-你的key"' -ForegroundColor Yellow
    exit 1
}

# 去掉复制时可能带上的首尾空格/换行
$apiKey = $env:WEREAD_API_KEY.Trim()
Write-Host ("  使用 Key：len={0} head={1}..." -f $apiKey.Length, $apiKey.Substring(0, [Math]::Min(6, $apiKey.Length))) -ForegroundColor DarkGray
if (-not (Test-Path $outDir)) {
    New-Item -ItemType Directory -Path $outDir -Force | Out-Null
}

function Invoke-Api {
    param(
        [string]$Name,
        [string]$ApiName,
        [hashtable]$Extra = @{}
    )

    $payload = @{ api_name = $ApiName; skill_version = $skillVersion }
    foreach ($k in $Extra.Keys) { $payload[$k] = $Extra[$k] }
    $json = $payload | ConvertTo-Json -Compress

    $jsonFile = [System.IO.Path]::GetTempFileName()
    $respFile = [System.IO.Path]::GetTempFileName()
    # PowerShell 5.1 传参给 curl.exe 会破坏 JSON 双引号，必须写临时文件再用 --data-binary @
    [System.IO.File]::WriteAllText($jsonFile, $json, (New-Object System.Text.UTF8Encoding($false)))

    $httpCode = & curl.exe -s -X POST $gateway `
        -H "Authorization: Bearer $apiKey" `
        -H "Content-Type: application/json" `
        --data-binary "@$jsonFile" -o $respFile -w "%{http_code}"
    Remove-Item $jsonFile -ErrorAction SilentlyContinue
    $httpCode = "$httpCode".Trim()

    if ($httpCode -ne "200") {
        Write-Host "  [X] $Name HTTP $httpCode" -ForegroundColor Red
        if ($httpCode -eq "401") {
            Write-Host "      Key 被网关拒绝：多为已过期，去 https://weread.qq.com/r/weread-skills 重新生成后替换" -ForegroundColor Yellow
        }
        if (Test-Path $respFile) {
            Write-Host ("      " + (Get-Content $respFile -Raw -Encoding UTF8)) -ForegroundColor DarkYellow
            Remove-Item $respFile -Force
        }
        return $null
    }

    $raw = Get-Content $respFile -Raw -Encoding UTF8
    $target = Join-Path $outDir "$Name.json"
    [System.IO.File]::WriteAllText($target, $raw, (New-Object System.Text.UTF8Encoding($false)))
    Remove-Item $respFile -ErrorAction SilentlyContinue

    try { $obj = $raw | ConvertFrom-Json }
    catch {
        Write-Host "  [X] $Name 返回不是合法 JSON" -ForegroundColor Red
        return $null
    }

    if ($obj.errcode -and $obj.errcode -ne 0) {
        Write-Host "  [X] $Name errcode=$($obj.errcode) $($obj.errmsg)" -ForegroundColor Red
        return $null
    }

    Write-Host "  [OK] $Name -> $target" -ForegroundColor Green
    return $obj
}

Write-Host ""
Write-Host "===== 开始导出 =====" -ForegroundColor Cyan

$shelf = Invoke-Api -Name "shelf" -ApiName "/shelf/sync"
$notes = Invoke-Api -Name "notebooks" -ApiName "/user/notebooks" -Extra @{ count = 200 }
$overall = Invoke-Api -Name "readdata-overall" -ApiName "/readdata/detail" -Extra @{ mode = "overall" }
$annually = Invoke-Api -Name "readdata-annually" -ApiName "/readdata/detail" -Extra @{ mode = "annually" }
$monthly = Invoke-Api -Name "readdata-monthly" -ApiName "/readdata/detail" -Extra @{ mode = "monthly" }
$weekly = Invoke-Api -Name "readdata-weekly" -ApiName "/readdata/detail" -Extra @{ mode = "weekly" }

Write-Host ""
Write-Host "===== 字段盘点 =====" -ForegroundColor Cyan

function Show-Fields {
    param([string]$Label, $Items)
    if ($null -eq $Items -or @($Items).Count -eq 0) {
        Write-Host "  $Label：空" -ForegroundColor Yellow
        return
    }
    $names = New-Object System.Collections.Generic.HashSet[string]
    foreach ($it in @($Items)) {
        foreach ($p in $it.PSObject.Properties.Name) { [void]$names.Add($p) }
    }
    Write-Host "  $Label（$(@($Items).Count) 条）字段：" -ForegroundColor White
    Write-Host "    $((($names | Sort-Object) -join ', '))" -ForegroundColor DarkGray
}

if ($shelf) {
    Show-Fields -Label "书架 books" -Items $shelf.books
    Show-Fields -Label "书架 albums" -Items $shelf.albums
}
if ($notes) {
    if ($null -ne $notes.totalBookCount) { Write-Host "  笔记书总数：$($notes.totalBookCount)" -ForegroundColor White }
    Show-Fields -Label "笔记 books" -Items $notes.books
}
if ($overall) {
    Write-Host "  阅读统计字段：$((($overall.PSObject.Properties.Name | Sort-Object) -join ', '))" -ForegroundColor DarkGray
    if ($null -ne $overall.preferTime) { Write-Host "  preferTime 长度：$(@($overall.preferTime).Count)" -ForegroundColor White }
}

Write-Host ""
Write-Host "导出完成，文件在 $outDir" -ForegroundColor Green
Write-Host "下一步：把 raw 目录下的 json 交给分析环节，产出最终交付字段。" -ForegroundColor Gray
Write-Host ""
