# ============================================================
#  probe-time.ps1  —  探测 preferTime（24 小时时段分布）在哪种统计模式下返回
#  用法：先确保当前窗口已设置 $env:WEREAD_API_KEY，然后运行本脚本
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

$modes = @("weekly", "monthly", "annually", "overall")
$hourNames = @("6","7","8","9","10","11","12","13","14","15","16","17","18","19","20","21","22","23","0","1","2","3","4","5")

foreach ($m in $modes) {
    Write-Host ""
    Write-Host "========== mode = $m ==========" -ForegroundColor Cyan

    $r = Call-Gateway @{ api_name = "/readdata/detail"; skill_version = $skillVersion; mode = $m }
    Write-Host "  HTTP $($r.Code)"

    if ($r.Code -ne "200") {
        Write-Host "  $($r.Raw)" -ForegroundColor DarkYellow
        continue
    }

    $obj = $r.Raw | ConvertFrom-Json
    if ($obj.errcode -and $obj.errcode -ne 0) {
        Write-Host "  errcode=$($obj.errcode)  $($obj.errmsg)" -ForegroundColor Red
        continue
    }

    $hours = if ($null -ne $obj.totalReadTime) { [math]::Round($obj.totalReadTime / 3600, 1) } else { "null" }
    Write-Host "  totalReadTime = $($obj.totalReadTime) 秒  (约 $hours 小时)"
    Write-Host "  readDays      = $($obj.readDays)"

    $pt = $obj.preferTime
    if ($null -ne $pt) {
        $arr = @($pt)
        $sumSec = ($arr | Measure-Object -Sum).Sum
        Write-Host "  preferTime    : [有]  长度=$($arr.Count)  总和=$sumSec 秒" -ForegroundColor Green

        $max = ($arr | Measure-Object -Maximum).Maximum
        for ($i = 0; $i -lt $arr.Count; $i++) {
            $sec = [int]$arr[$i]
            $mins = [math]::Round($sec / 60, 1)
            if ($max -gt 0) { $bar = "#" * [int]([math]::Round($sec / $max * 25)) } else { $bar = "" }
            Write-Host ("   {0,2}点 {1,9} 分钟  {2}" -f $hourNames[$i], $mins, $bar)
        }
        Write-Host "  原始数组: $($arr -join ',')" -ForegroundColor DarkGray
    } else {
        Write-Host "  preferTime    : [缺失]" -ForegroundColor Yellow
    }

    if ($obj.preferTimeWord) {
        Write-Host "  preferTimeWord: $($obj.preferTimeWord)" -ForegroundColor Green
    } else {
        Write-Host "  preferTimeWord: [缺失]" -ForegroundColor Yellow
    }

    $allFields = ($obj.PSObject.Properties.Name | Sort-Object) -join ', '
    Write-Host "  全部字段: $allFields" -ForegroundColor DarkGray
}

Write-Host ""
Write-Host "探测结束。请把完整输出贴回。" -ForegroundColor White
