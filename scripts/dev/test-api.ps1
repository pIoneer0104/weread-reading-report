# ============================================================
#  微信读书 API 验证脚本
#  作用：确认你的 Key 能用，并检查我们需要的字段是否齐全
#
#  使用方法（两步）：
#    1. 在当前 PowerShell 窗口执行（换成你自己的 key）：
#         $env:WEREAD_API_KEY = "wrk-xxxxxxxx"
#    2. 运行本脚本：
#         powershell -ExecutionPolicy Bypass -File "d:\考研\reading-clock\test-api.ps1"
# ============================================================

$ErrorActionPreference = "Stop"

# 让控制台按 UTF-8 显示中文，避免乱码
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }

$gateway = "https://i.weread.qq.com/api/agent/gateway"
$skillVersion = "1.0.6"

Write-Host ""
Write-Host "=============================================" -ForegroundColor DarkGray
Write-Host "  微信读书 API 验证" -ForegroundColor White
Write-Host "=============================================" -ForegroundColor DarkGray

# ---------- 步骤 0：检查 Key 有没有设置 ----------
if ([string]::IsNullOrWhiteSpace($env:WEREAD_API_KEY)) {
    Write-Host ""
    Write-Host "  [X] 没有找到环境变量 WEREAD_API_KEY" -ForegroundColor Red
    Write-Host ""
    Write-Host "  请先在当前窗口执行下面这行（wrk-xxx 换成你的真实 key）：" -ForegroundColor Yellow
    Write-Host '      $env:WEREAD_API_KEY = "wrk-xxxxxxxx"' -ForegroundColor White
    Write-Host ""
    Write-Host "  然后再运行本脚本。" -ForegroundColor Yellow
    Write-Host ""
    exit 1
}

$keyLen = $env:WEREAD_API_KEY.Length
Write-Host ""
Write-Host "  [OK] Key 已加载，长度 $keyLen 位" -ForegroundColor Green

# ---------- 通用调用函数 ----------
function Invoke-WereadApi {
    param(
        [string]$Label,
        [string]$ApiName,
        [hashtable]$Extra = @{}
    )

    Write-Host ""
    Write-Host "---------------------------------------------" -ForegroundColor DarkGray
    Write-Host "  >> $Label" -ForegroundColor Cyan
    Write-Host "     $ApiName" -ForegroundColor DarkGray

    # 组装请求体：api_name 和 skill_version 必须平铺在最外层
    $payload = @{ api_name = $ApiName; skill_version = $skillVersion }
    foreach ($k in $Extra.Keys) { $payload[$k] = $Extra[$k] }
    $json = $payload | ConvertTo-Json -Compress

    Write-Host "     请求体: $json" -ForegroundColor DarkGray

    $tmpFile = [System.IO.Path]::GetTempFileName()
    $jsonFile = [System.IO.Path]::GetTempFileName()

    # 关键：PowerShell 5.1 在把参数传给外部程序(curl.exe)时，会破坏 JSON 里的双引号，
    # 导致服务端收到 {api_name:/readdata/detail} 这种非法 JSON。
    # 解决办法：先把 JSON 写进临时文件，让 curl 用 @文件名 的方式自己读。
    [System.IO.File]::WriteAllText($jsonFile, $json, (New-Object System.Text.UTF8Encoding($false)))

    $curlArgs = @(
        "-s", "-X", "POST", $gateway,
        "-H", "Authorization: Bearer $($env:WEREAD_API_KEY)",
        "-H", "Content-Type: application/json",
        "--data-binary", "@$jsonFile",
        "-o", $tmpFile,
        "-w", "%{http_code}"
    )

    $httpCode = & curl.exe @curlArgs 2>$null
    $httpCode = "$httpCode".Trim()
    Remove-Item $jsonFile -ErrorAction SilentlyContinue

    if ($httpCode -ne "200") {
        Write-Host "     请求体（实际发送）: $json" -ForegroundColor DarkGray
        Write-Host "     [X] HTTP 状态码 $httpCode（正常应该是 200）" -ForegroundColor Red
        if (Test-Path $tmpFile) {
            $errRaw = Get-Content $tmpFile -Raw -Encoding UTF8
            if ($errRaw) { Write-Host "     返回内容：$errRaw" -ForegroundColor DarkYellow }
        }
        Remove-Item $tmpFile -ErrorAction SilentlyContinue
        return $null
    }

    $raw = Get-Content $tmpFile -Raw -Encoding UTF8
    Remove-Item $tmpFile -ErrorAction SilentlyContinue

    try {
        $obj = $raw | ConvertFrom-Json
    }
    catch {
        Write-Host "     [X] 返回的不是合法 JSON" -ForegroundColor Red
        Write-Host "     $raw" -ForegroundColor DarkYellow
        return $null
    }

    if ($obj.errcode -and $obj.errcode -ne 0) {
        Write-Host "     [X] 业务错误 errcode=$($obj.errcode)  $($obj.errmsg)" -ForegroundColor Red
        return $null
    }

    Write-Host "     [OK] 调用成功" -ForegroundColor Green
    return $obj
}

# ============================================================
#  测试 1：阅读统计 —— 验证核心字段 preferTime 是否存在
# ============================================================
$stat = Invoke-WereadApi -Label "测试1：阅读统计（本年）" -ApiName "/readdata/detail" -Extra @{ mode = "annually" }

if ($stat) {
    Write-Host ""
    Write-Host "  返回的字段清单：" -ForegroundColor White
    $fields = $stat.PSObject.Properties.Name | Sort-Object
    Write-Host "     $($fields -join ', ')" -ForegroundColor DarkGray

    Write-Host ""
    Write-Host "  关键字段检查：" -ForegroundColor White

    # 总阅读时长
    if ($null -ne $stat.totalReadTime) {
        $hours = [math]::Round($stat.totalReadTime / 3600, 1)
        Write-Host "     [OK] totalReadTime = $($stat.totalReadTime) 秒  (约 $hours 小时)" -ForegroundColor Green
    } else {
        Write-Host "     [!]  没有 totalReadTime" -ForegroundColor Yellow
    }

    # 阅读天数
    if ($null -ne $stat.readDays) {
        Write-Host "     [OK] readDays = $($stat.readDays) 天" -ForegroundColor Green
    } else {
        Write-Host "     [!]  没有 readDays" -ForegroundColor Yellow
    }

    # 时段分布 —— 这是我们项目的核心
    if ($null -ne $stat.preferTime) {
        $pt = @($stat.preferTime)
        Write-Host "     [OK] preferTime 存在，共 $($pt.Count) 个数字  <<< 项目核心数据" -ForegroundColor Green
        Write-Host ""
        Write-Host "     24 小时时段分布（注意：索引 0 是早上 6 点）：" -ForegroundColor White

        $hourNames = @("6点","7点","8点","9点","10点","11点","12点","13点","14点","15点","16点","17点","18点","19点","20点","21点","22点","23点","0点","1点","2点","3点","4点","5点")
        $maxVal = ($pt | Measure-Object -Maximum).Maximum
        for ($i = 0; $i -lt [Math]::Min(24, $pt.Count); $i++) {
            $sec = [int]$pt[$i]
            $mins = [math]::Round($sec / 60)
            if ($maxVal -gt 0) {
                $barLen = [int]([math]::Round($sec / $maxVal * 30))
            } else { $barLen = 0 }
            $bar = "#" * $barLen
            $line = "       {0,-5} {1,6} 分钟  {2}" -f $hourNames[$i], $mins, $bar
            if ($sec -gt 0) {
                Write-Host $line -ForegroundColor Cyan
            } else {
                Write-Host $line -ForegroundColor DarkGray
            }
        }

        # 找出峰值时段
        $peakIdx = 0
        for ($i = 1; $i -lt $pt.Count; $i++) { if ($pt[$i] -gt $pt[$peakIdx]) { $peakIdx = $i } }
        Write-Host ""
        Write-Host "     你的阅读高峰在：$($hourNames[$peakIdx])" -ForegroundColor Yellow
    } else {
        Write-Host "     [X] 没有 preferTime  <<< 这个字段缺失，项目方案要调整" -ForegroundColor Red
    }

    # 偏好时段文案
    if ($stat.preferTimeWord) {
        Write-Host "     [OK] preferTimeWord = $($stat.preferTimeWord)" -ForegroundColor Green
    }
}

# ============================================================
#  测试 2：书架 —— 验证弃书分析所需的数据
# ============================================================
$shelf = Invoke-WereadApi -Label "测试2：书架同步" -ApiName "/shelf/sync"

if ($shelf) {
    $bookCount = 0
    if ($shelf.books) { $bookCount = @($shelf.books).Count }
    $albumCount = 0
    if ($shelf.albums) { $albumCount = @($shelf.albums).Count }
    Write-Host "     电子书 $bookCount 本，专辑/有声书 $albumCount 个" -ForegroundColor White

    if ($bookCount -gt 0) {
        Write-Host ""
        Write-Host "     前 3 本书的字段样例：" -ForegroundColor White
        $sample = @($shelf.books)[0..([Math]::Min(2, $bookCount - 1))]
        foreach ($b in $sample) {
            $title = if ($b.title) { $b.title } elseif ($b.book.title) { $b.book.title } else { "(无标题)" }
            Write-Host "       - $title" -ForegroundColor Cyan
            $bFields = $b.PSObject.Properties.Name | Sort-Object
            Write-Host "         字段：$($bFields -join ', ')" -ForegroundColor DarkGray
        }
    }
}

# ============================================================
#  测试 3：笔记概览 —— 验证划线与进度数据
# ============================================================
$notes = Invoke-WereadApi -Label "测试3：笔记概览" -ApiName "/user/notebooks" -Extra @{ count = 5 }

if ($notes) {
    if ($null -ne $notes.totalBookCount) {
        Write-Host "     有笔记的书：$($notes.totalBookCount) 本" -ForegroundColor White
    }
    if ($null -ne $notes.totalNoteCount) {
        Write-Host "     笔记总条数：$($notes.totalNoteCount)" -ForegroundColor White
    }
    if ($notes.books -and @($notes.books).Count -gt 0) {
        Write-Host ""
        Write-Host "     笔记字段样例：" -ForegroundColor White
        $nb = @($notes.books)[0]
        $nbFields = $nb.PSObject.Properties.Name | Sort-Object
        Write-Host "       $($nbFields -join ', ')" -ForegroundColor DarkGray
        if ($null -ne $nb.readingProgress) {
            Write-Host "       readingProgress = $($nb.readingProgress)" -ForegroundColor Green
        }
        if ($null -ne $nb.markedStatus) {
            Write-Host "       markedStatus = $($nb.markedStatus)  (1=读完, 0=在读)" -ForegroundColor Green
        }
    }
}

# ============================================================
#  汇总
# ============================================================
Write-Host ""
Write-Host "=============================================" -ForegroundColor DarkGray
Write-Host "  验证结束" -ForegroundColor White
Write-Host "=============================================" -ForegroundColor DarkGray
Write-Host ""
Write-Host "  判断标准：" -ForegroundColor Yellow
Write-Host "    - 三个测试都显示 [OK]  → 项目可以按计划做" -ForegroundColor Gray
Write-Host "    - preferTime 显示 [X]   → 时段分析要换方案" -ForegroundColor Gray
Write-Host "    - 出现 401             → Key 填错了或已失效" -ForegroundColor Gray
Write-Host ""
