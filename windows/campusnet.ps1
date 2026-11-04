#Requires -Version 5.1
<#
    ============================================================================
    校园网自动登录工具  (Dr.COM ePortal / 10.10.31.5)
    ============================================================================
    功能：
      * 开机 / 登录 Windows 后静默启动，自动登录校园网
      * 每隔一段时间检查是否掉线，掉线自动重新登录
      * WiFi 断线重连、睡眠唤醒、换 AP 都会立即触发检查
      * 单实例运行，不会重复占用

    用法：
      -Action menu           交互菜单
      -Action monitor        后台监控（常驻，掉线自动登录）
      -Action login          立即登录一次
      -Action status         查看状态
      -Action install        安装开机自启
      -Action uninstall      取消开机自启
      -Action check          自检（登录链路 + 自启状态）
    ============================================================================
#>
[CmdletBinding()]
param(
    [ValidateSet('menu', 'monitor', 'once', 'login', 'logout', 'status', 'install', 'uninstall', 'task', 'check')]
    [string]$Action = 'menu',

    [string]$ConfigPath = '',
    [switch]$DryRun,
    [int]$IntervalSeconds = 20,
    [int]$StartupDelay = 15,

    # monitor 模式跑一次就退出（供计划任务每 N 分钟调用，最可靠）
    [switch]$Once,

    # 任务重复间隔(分钟)，仅 -Action task 使用
    [int]$TaskIntervalMinutes = 2
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version 2.0

# ---------------------------------------------------------------- 路径与日志

$script:RootDir = if ($PSScriptRoot) { $PSScriptRoot } else { Split-Path -Parent $MyInvocation.MyCommand.Definition }
if ([string]::IsNullOrWhiteSpace($ConfigPath)) { $ConfigPath = Join-Path $script:RootDir 'config.json' }
$script:LogDir = Join-Path $script:RootDir 'logs'
$script:LogFile = Join-Path $script:LogDir ('campusnet-{0:yyyy-MM}.log' -f (Get-Date))

if (-not (Test-Path -LiteralPath $script:LogDir)) { New-Item -ItemType Directory -Path $script:LogDir -Force | Out-Null }

function Write-Log {
    param(
        [Parameter(Mandatory)][string]$Message,
        [ValidateSet('INFO', 'OK', 'WARN', 'ERROR', 'DEBUG')][string]$Level = 'INFO'
    )
    $line = '{0} [{1}] {2}' -f (Get-Date -Format 'yyyy-MM-dd HH:mm:ss'), $Level, $Message
    $color = 'Gray'
    switch ($Level) {
        'OK' { $color = 'Green' }
        'WARN' { $color = 'Yellow' }
        'ERROR' { $color = 'Red' }
        'DEBUG' { $color = 'DarkGray' }
    }
    try { Write-Host $line -ForegroundColor $color } catch { Write-Host $line }
    try { Add-Content -LiteralPath $script:LogFile -Value $line -Encoding UTF8 } catch { }
}

function Clear-OldLogs {
    try {
        Get-ChildItem -LiteralPath $script:LogDir -Filter 'campusnet-*.log' -ErrorAction SilentlyContinue |
            Where-Object { $_.LastWriteTime -lt (Get-Date).AddDays(-60) } |
            Remove-Item -Force -ErrorAction SilentlyContinue
    } catch { }
}

# ---------------------------------------------------------------- 配置

function Get-Config {
    param([string]$Path, [switch]$AllowPlaceholderPassword)

    if (-not (Test-Path -LiteralPath $Path)) { throw "找不到配置文件：$Path" }
    try {
        $cfg = (Get-Content -LiteralPath $Path -Raw -Encoding UTF8) | ConvertFrom-Json
    } catch {
        throw "配置文件不是合法 JSON：$Path`n$($_.Exception.Message)"
    }

    $defaults = [ordered]@{
        account          = ''
        password         = ''
        suffix           = ''
        portal           = '10.10.31.5'
        httpPort         = 801
        terminalType     = '1'
        timeoutSeconds   = 8
        retryCount       = 2
        verifyAfterLogin = $true
    }
    foreach ($k in $defaults.Keys) {
        if ($null -eq $cfg.PSObject.Properties[$k]) {
            $cfg | Add-Member -NotePropertyName $k -NotePropertyValue $defaults[$k] -Force
        }
    }

    if ([string]::IsNullOrWhiteSpace($cfg.account)) { throw 'config.json 里的 account（学号 / 工号）没有填写。' }

    if (-not $AllowPlaceholderPassword) {
        if ([string]::IsNullOrWhiteSpace($cfg.password) -or $cfg.password -match '替换|请填|这里|你的密码|你的真实密码|password') {
            throw 'config.json 里的 password 还是占位内容，请填成真实密码。'
        }
    }
    return $cfg
}

# ---------------------------------------------------------------- 网络与门户

function Get-LocalIPv4 {
    param([string]$Portal)

    $ips = @()
    try {
        $ips = [System.Net.Dns]::GetHostAddresses([System.Net.Dns]::GetHostName()) |
            Where-Object { $_.AddressFamily -eq 'InterNetwork' } |
            ForEach-Object { $_.IPAddressToString } |
            Where-Object { $_ -notlike '127.*' -and $_ -notlike '169.254.*' }
    } catch { }

    if (-not $ips -or $ips.Count -eq 0) { throw '获取不到本机 IPv4，请确认已连接校园网。' }

    $p = $Portal.Split('.')
    foreach ($ip in $ips) {
        $q = $ip.Split('.')
        if ($q.Count -eq 4 -and $q[0] -eq $p[0] -and $q[1] -eq $p[1]) { return $ip }
    }
    $pick = $ips | Where-Object { $_ -notlike '172.30.*' -and $_ -notlike '192.168.*' } | Select-Object -First 1
    if ($pick) { return $pick }
    return $ips[0]
}

function Get-LocalMac {
    try {
        foreach ($nic in [System.Net.NetworkInformation.NetworkInterface]::GetAllNetworkInterfaces()) {
            if ($nic.OperationalStatus -ne 'Up' -or $nic.NetworkInterfaceType -eq 'Loopback') { continue }
            $mac = $nic.GetPhysicalAddress().ToString()
            if ($mac.Length -ne 12 -or $mac -match '^0{12}$') { continue }
            if ($mac.StartsWith('00155D') -or $mac.StartsWith('005056')) { continue }
            return $mac
        }
    } catch { }
    return ''
}

function Test-WebUrl {
    param([string]$Url, [int]$TimeoutSeconds = 4, [string]$Expect = '')

    try {
        $r = Invoke-WebRequest -Uri $Url -TimeoutSec $TimeoutSeconds -UseBasicParsing -MaximumRedirection 0 -ErrorAction Stop
        if ($r.StatusCode -lt 200 -or $r.StatusCode -ge 400) { return $false }
        if ($Expect) {
            $body = [System.Text.Encoding]::UTF8.GetString($r.RawContentStream.ToArray())
            return ($body -match $Expect)
        }
        return $true
    } catch {
        return $false
    }
}

function Test-Authenticated {
    param($Config, [int]$TimeoutSeconds = 0)
    if ($TimeoutSeconds -le 0) { $TimeoutSeconds = [int]$Config.timeoutSeconds }

    $probes = @(
        @{ Url = 'http://www.msftconnecttest.com/connecttest.txt'; Expect = 'Microsoft Connect Test' },
        @{ Url = 'http://detectportal.firefox.com/success.txt'; Expect = 'success' },
        @{ Url = 'http://www.baidu.com'; Expect = '' }
    )
    foreach ($p in $probes) {
        if (Test-WebUrl -Url $p.Url -TimeoutSeconds $TimeoutSeconds -Expect $p.Expect) { return $true }
    }
    return $false
}

function Test-PortalReachable {
    param($Config)
    $url = 'http://{0}:{1}/eportal/portal/page/loadConfig?program_index=' -f $Config.portal, $Config.httpPort
    try {
        $r = Invoke-WebRequest -Uri $url -TimeoutSec ([int]$Config.timeoutSeconds) -UseBasicParsing -ErrorAction Stop
        return ($r.StatusCode -eq 200)
    } catch { return $false }
}

function ConvertFrom-JsonpText {
    param([string]$Text)
    $t = $Text.Trim()
    $t = $t -replace '^[A-Za-z_][A-Za-z0-9_]*\s*\(', ''
    $t = $t -replace '\)\s*;?\s*$', ''
    return ($t | ConvertFrom-Json)
}

function Get-PortalSession {
    <# 关键：取本次登录要用的会话令牌 rcn（一次性，过期必须重取 #>
    param($Config)
    $url = 'http://{0}:{1}/eportal/portal/page/loadConfig?program_index=' -f $Config.portal, $Config.httpPort
    $r = Invoke-WebRequest -Uri $url -TimeoutSec ([int]$Config.timeoutSeconds) -UseBasicParsing -ErrorAction Stop
    return (ConvertFrom-JsonpText -Text ([System.Text.Encoding]::UTF8.GetString($r.RawContentStream.ToArray())))
}

function Invoke-PortalPost {
    param(
        [Parameter(Mandatory)][string]$ApiPath,
        [Parameter(Mandatory)][hashtable]$Data,
        [Parameter(Mandatory)][string]$Portal,
        [int]$Port = 801,
        [int]$TimeoutSeconds = 8
    )
    $pairs = foreach ($k in $Data.Keys) {
        '{0}={1}' -f [uri]::EscapeDataString($k), [uri]::EscapeDataString([string]$Data[$k])
    }
    $url = 'http://{0}:{1}/eportal/portal/{2}?{3}' -f $Portal, $Port, $ApiPath, ($pairs -join '&')

    $r = Invoke-WebRequest -Uri $url -Method POST -TimeoutSec $TimeoutSeconds -UseBasicParsing `
        -UserAgent 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36' `
        -Headers @{ Referer = "http://$Portal/a70.htm"; 'X-Requested-With' = 'XMLHttpRequest' } `
        -ErrorAction Stop

    return (ConvertFrom-JsonpText -Text ([System.Text.Encoding]::UTF8.GetString($r.RawContentStream.ToArray())))
}

function ConvertTo-IpInt {
    param([string]$Ip)
    $p = $Ip.Split('.')
    if ($p.Count -ne 4) { return 0 }
    return ([int]$p[0] -shl 24) -bor ([int]$p[1] -shl 16) -bor ([int]$p[2] -shl 8) -bor [int]$p[3]
}

function Get-PortalOnlineList {
    param($Config, [string]$LocalIp = '')
    $data = @{
        callback      = 'cb'
        user_account  = ''
        user_password = ''
        wlan_user_ip  = (ConvertTo-IpInt -Ip $LocalIp)
        curr_user_ip  = (ConvertTo-IpInt -Ip $LocalIp)
        jsVersion     = '4.1.3'
    }
    try {
        return (Invoke-PortalPost -ApiPath 'online_list' -Data $data -Portal $Config.portal `
                -Port $Config.httpPort -TimeoutSeconds ([int]$Config.timeoutSeconds))
    } catch {
        Write-Log "查询门户在线列表失败：$($_.Exception.Message)" 'DEBUG'
        return $null
    }
}

function Get-AccountForLogin {
    param($Config, [string]$LocalIp)

    $base = $Config.account.Trim()
    $suffix = [string]$Config.suffix
    if ($suffix -and -not $suffix.StartsWith('@')) { $suffix = '@' + $suffix }

    if ($base.Contains('@')) { return $base }
    if ($suffix) { return ($base + $suffix) }

    $info = Get-PortalOnlineList -Config $Config -LocalIp $LocalIp
    if ($info -and $info.list) {
        foreach ($item in $info.list) {
            if ($item.online_ip -eq $LocalIp -and $item.user_account) { return [string]$item.user_account }
        }
        if ($info.list.Count -gt 0 -and $info.list[0].user_account) { return [string]$info.list[0].user_account }
    }
    return $base
}

# ---------------------------------------------------------------- 登录 / 注销

function Invoke-CampusLogin {
    param($Config, [switch]$Quiet)

    try { $localIp = Get-LocalIPv4 -Portal $Config.portal } catch { Write-Log $_.Exception.Message 'ERROR'; return $false }

    $account = Get-AccountForLogin -Config $Config -LocalIp $localIp
    $mac = Get-LocalMac
    if (-not $mac) { $mac = '000000000000' }

    $attempts = [int]$Config.retryCount + 1
    $lastMsg = ''

    for ($i = 1; $i -le $attempts; $i++) {
        try {
            # 每次重试都重新取 rcn —— 令牌是一次性的，过期就会得到"当前页面已超时"
            $session = Get-PortalSession -Config $Config
            $rcn = [string]$session.data.rcn
            if ([string]::IsNullOrWhiteSpace($rcn)) {
                $lastMsg = '门户没有返回 rcn 会话令牌'
                Write-Log "$lastMsg（第 $i 次）" 'WARN'
                Start-Sleep -Seconds 2
                continue
            }

            $data = @{
                login_method   = [string]$session.data.login_method
                user_account   = $account
                user_password  = [string]$Config.password
                wlan_user_ip   = $localIp
                wlan_user_ipv6 = ''
                wlan_user_mac  = $mac
                wlan_ac_ip     = ''
                wlan_ac_name   = ''
                jsVersion      = '4.1.3'
                terminal_type  = [string]$Config.terminalType
                lang           = 'zh-cn'
                is_page        = '1'
                is_page_new    = (Get-Random -Minimum 500 -Maximum 9999)
                rcn            = $rcn
            }

            if ($DryRun) {
                Write-Log "[DryRun] 目标 http://$($Config.portal):$($Config.httpPort)/eportal/portal/login" 'INFO'
                foreach ($k in ($data.Keys | Sort-Object)) {
                    $v = if ($k -eq 'user_password') { '***' } else { [string]$data[$k] }
                    Write-Log ("    {0} = {1}" -f $k, $v) 'INFO'
                }
                return $true
            }

            Write-Log "登录尝试 $i/$attempts ：账号=$account IP=$localIp MAC=$mac" 'INFO'
            $json = Invoke-PortalPost -ApiPath 'login' -Data $data -Portal $Config.portal `
                    -Port $Config.httpPort -TimeoutSeconds ([int]$Config.timeoutSeconds)

            $ok = ($json.result -eq 1) -or ($json.result -eq 'ok') -or ($json.ret_code -eq 2) -or ($json.ret_code -eq '2')
            if ($ok) {
                Write-Log "登录成功：$($json.msg)" 'OK'
                if ($Config.verifyAfterLogin) {
                    $verified = $false
                    foreach ($wait in @(2, 4, 6)) {
                        Start-Sleep -Seconds $wait
                        if (Test-Authenticated -Config $Config) { $verified = $true; break }
                    }
                    if ($verified) { Write-Log '外网连通性确认通过。' 'OK' }
                    else { Write-Log '门户返回成功，但外网暂时还没通（刚上线有延迟，会继续复查）。' 'WARN' }
                }
                return $true
            }

            $lastMsg = [string]$json.msg
            $retCode = [string]$json.ret_code

            # 特殊情况：账号策略拦截（如因"路由器/热点共享"被临时封禁）
            # 这类响应 ret_code 也是 1，但 msg 是"登录策略检查完成"，且 data.tips 里有具体原因
            $policyTips = @()
            if ($json.data -and $json.data.tips) {
                $policyTips = @($json.data.tips | ForEach-Object { [string]$_.msg } | Where-Object { $_ } | Select-Object -Unique)
            }
            if ($policyTips.Count -gt 0) {
                Write-Log '━━━━━━ 账号被校园网策略拦截 ━━━━━━' 'ERROR'
                foreach ($t in $policyTips) { Write-Log $t 'ERROR' }
                Write-Log '这不是工具或密码的问题：请按上面提示处理（如停止使用路由器/热点共享）。' 'ERROR'
                Write-Log '解封后本工具会自动恢复正常登录。' 'WARN'
                return $false
            }

            Write-Log "登录被拒绝：ret_code=$retCode msg=$lastMsg" 'WARN'

            if ($retCode -eq '2') { Write-Log '该 IP 已经在线，无需重复登录。' 'INFO'; return $true }

            if ($retCode -eq '1') {
                if ($lastMsg -match '无效|不正确|密码|账号') {
                    Write-Log '账号或密码不正确，重试没有意义，本次停止。' 'ERROR'
                    Write-Log '请检查 config.json 的 account / password / suffix（联通 @unicom、电信 @telecom、移动 @cmcc）。' 'ERROR'
                    return $false
                }
                if ($lastMsg -match '已超时') {
                    Write-Log '会话令牌失效，重新取令牌后再试。' 'WARN'
                } else {
                    Write-Log "AC 层拒绝（若本机已在线属正常）：$lastMsg" 'WARN'
                }
            }
            Start-Sleep -Seconds 3
        } catch {
            $lastMsg = $_.Exception.Message
            Write-Log "登录请求异常：$lastMsg" 'ERROR'
            Start-Sleep -Seconds 3
        }
    }

    Write-Log "登录失败（已尝试 $attempts 次）：$lastMsg" 'ERROR'
    return $false
}

function Invoke-CampusLogout {
    param($Config)
    $localIp = Get-LocalIPv4 -Portal $Config.portal
    $account = Get-AccountForLogin -Config $Config -LocalIp $localIp
    $mac = Get-LocalMac
    if (-not $mac) { $mac = '000000000000' }

    $data = @{
        login_method   = '1'
        user_account   = $account
        user_password  = ''
        ac_logout      = '0'
        register_mode  = '1'
        wlan_user_ip   = $localIp
        wlan_user_ipv6 = ''
        wlan_vlan_id   = '0'
        wlan_user_mac  = $mac
        wlan_ac_ip     = ''
        wlan_ac_name   = ''
        jsVersion      = '4.1.3'
    }
    try {
        $json = Invoke-PortalPost -ApiPath 'logout' -Data $data -Portal $Config.portal `
                -Port $Config.httpPort -TimeoutSeconds ([int]$Config.timeoutSeconds)
        if (($json.result -eq 1) -or ($json.result -eq 'ok')) { Write-Log "注销成功：$($json.msg)" 'OK'; return $true }
        Write-Log "注销失败：$($json.msg)" 'WARN'
        return $false
    } catch {
        Write-Log "注销异常：$($_.Exception.Message)" 'ERROR'
        return $false
    }
}

# ---------------------------------------------------------------- 状态

function Get-StartupFile {
    $startup = [Environment]::GetFolderPath('Startup')
    if ([string]::IsNullOrWhiteSpace($startup)) {
        $startup = Join-Path $env:APPDATA 'Microsoft\Windows\Start Menu\Programs\Startup'
    }
    return (Join-Path $startup 'CampusNetAutoLogin.cmd')
}

function Test-LauncherFile {
    <# 校验启动项是否可用：存在 + 纯 ASCII + 指向现存脚本 #>
    param([string]$Path)
    if (-not (Test-Path -LiteralPath $Path)) { return $false }
    try {
        $bytes = [System.IO.File]::ReadAllBytes($Path)
        if ($bytes | Where-Object { $_ -gt 127 }) { return $false }
        $text = [System.Text.Encoding]::ASCII.GetString($bytes)
        if ($text -notmatch '-Action\s+monitor') { return $false }
        if ($text -notmatch 'campusnet\.ps1') { return $false }
        return $true
    } catch { return $false }
}

function Show-Status {
    param($Config)
    $localIp = Get-LocalIPv4 -Portal $Config.portal
    $online = Test-Authenticated -Config $Config
    $portal = Test-PortalReachable -Config $Config

    Write-Host ''
    Write-Host '───────────── 校园网状态 ─────────────' -ForegroundColor Cyan
    Write-Host ('  本机 IP          : {0}' -f $localIp)
    Write-Host ('  认证门户         : http://{0}:{1}' -f $Config.portal, $Config.httpPort)
    $portalText = if ($portal) { '是' } else { '否' }
    Write-Host ('  门户是否可达     : {0}' -f $portalText)
    $onlineText = if ($online) { '是（已认证，能上外网）' } else { '否（未认证或已掉线）' }
    Write-Host ('  是否已登录       : {0}' -f $onlineText) -ForegroundColor $(if ($online) { 'Green' } else { 'Yellow' })
    Write-Host ('  配置账号         : {0}' -f $Config.account)
    $sfx = if ($Config.suffix) { $Config.suffix } else { '(未配置，自动推断)' }
    Write-Host ('  运营商后缀       : {0}' -f $sfx)

    if ($portal) {
        try {
            $info = Get-PortalOnlineList -Config $Config -LocalIp $localIp
            if ($info -and $info.list -and $info.list.Count -gt 0) {
                $mine = $info.list | Where-Object { $_.online_ip -eq $localIp }
                if ($mine) {
                    Write-Host ('  门户在线账号     : {0}' -f $mine.user_account)
                    Write-Host ('  本次上线时间     : {0}' -f $mine.online_time)
                } else {
                    Write-Host ('  门户在线记录     : 本机 IP 不在在线列表（共 {0} 条）' -f $info.list.Count)
                }
            } else {
                Write-Host '  门户在线记录     : 无（当前未认证）'
            }
        } catch { }
    }

    $hasTask = [bool](Get-TaskState)
    $taskText = if ($hasTask) { '已开启（计划任务，推荐）' } else { '未开启' }
    Write-Host ('  计划任务         : {0}' -f $taskText) -ForegroundColor $(if ($hasTask) { 'Green' } else { 'Yellow' })

    $hasAuto = (Test-Path -LiteralPath (Get-StartupFile)) -and (Test-LauncherFile -Path (Get-StartupFile))
    $autoText = if ($hasAuto) { '已开启（兜底）' } else { '未开启' }
    Write-Host ('  启动项兜底       : {0}' -f $autoText) -ForegroundColor $(if ($hasAuto) { 'Green' } else { 'DarkGray' })
    Write-Host '──────────────────────────────────────' -ForegroundColor Cyan
    Write-Host ''

    return [pscustomobject]@{ LocalIp = $localIp; PortalReachable = $portal; Authenticated = $online; Task = $hasTask; AutoStart = $hasAuto }
}

# ---------------------------------------------------------------- 后台监控

function Invoke-CheckOnce {
    <# 执行一轮"检查 + 必要时登录"。返回 $true 表示当前在线。 #>
    param($Config, [ref]$FailCount, [switch]$Heartbeat)

    $online = Test-Authenticated -Config $Config
    if ($online) {
        $FailCount.Value = 0
        if ($Heartbeat) {
            # 心跳：每小时最多记一条，用来确认计划任务确实在跑
            $stamp = Join-Path $script:LogDir '.last-heartbeat'
            $due = $true
            if (Test-Path -LiteralPath $stamp) {
                try {
                    $last = [datetime]::Parse((Get-Content -LiteralPath $stamp -Raw).Trim())
                    if (((Get-Date) - $last).TotalMinutes -lt 60) { $due = $false }
                } catch { }
            }
            if ($due) {
                Write-Log '心跳：检查正常，当前已认证在线。' 'OK'
                try { Set-Content -LiteralPath $stamp -Value (Get-Date).ToString('o') -Encoding ASCII } catch { }
            }
        }
        return $true
    }

    Write-Log '检测到未认证 / 掉线。' 'WARN'
    if (Test-PortalReachable -Config $Config) {
        Write-Log '正在自动登录...' 'INFO'
        $ok = Invoke-CampusLogin -Config $Config -Quiet
        if ($ok) {
            Start-Sleep -Seconds 5
            if (Test-Authenticated -Config $Config) {
                Write-Log '自动登录成功，网络已恢复。' 'OK'
                $FailCount.Value = 0
                return $true
            }
            Write-Log '登录接口返回成功，但外网仍未通，稍后复查。' 'WARN'
        } else {
            $FailCount.Value++
            if ($FailCount.Value -eq 1 -or ($FailCount.Value % 10) -eq 0) {
                Write-Log "自动登录失败（累计 $($FailCount.Value) 次）。请检查 config.json 的账号/密码/运营商后缀。" 'ERROR'
            }
        }
    } else {
        $FailCount.Value++
        if ($FailCount.Value -eq 1 -or ($FailCount.Value % 20) -eq 0) {
            Write-Log '外网不通且认证门户不可达（可能没连上校园网 WiFi），继续等待。' 'WARN'
        }
    }
    return $false
}

function Start-CampusMonitor {
    param($Config, [int]$IntervalSeconds, [int]$StartupDelay, [switch]$Once)

    # 单次模式（计划任务每 N 分钟调用）：不加互斥锁、不常驻，跑完就退出
    if ($Once) {
        $fail = 0
        $ref = [ref]$fail
        try {
            $online = Invoke-CheckOnce -Config $Config -FailCount $ref -Heartbeat
            Write-Host ('[{0}] 单次检查完成：{1}' -f (Get-Date -Format 'HH:mm:ss'), $(if ($online) { '已在线' } else { '未在线（已尝试登录）' }))
            if (-not $online) { exit 1 }
        } catch {
            Write-Log "单次检查异常：$($_.Exception.Message)" 'ERROR'
            exit 1
        }
        exit 0
    }

    $created = $false
    $mutex = New-Object System.Threading.Mutex($true, 'Global\CampusNetAutoLogin_v2', [ref]$created)
    if (-not $created) {
        Write-Log '已经有一个监控进程在运行，本次退出。' 'WARN'
        return
    }

    if ($StartupDelay -gt 0) {
        Write-Log "等待 $StartupDelay 秒让网络就绪..." 'INFO'
        Start-Sleep -Seconds $StartupDelay
    }

    $sfx = if ($Config.suffix) { $Config.suffix } else { '(自动)' }
    Write-Log '──────── 校园网自动登录监控已启动 ────────' 'OK'
    Write-Log "账号=$($Config.account)$sfx   检查间隔=$IntervalSeconds 秒" 'INFO'

    # 启动项自修复：旧版本的启动器含中文/旧路径时会失效，这里自动重建
    try {
        $startupFile = Get-StartupFile
        if (Test-Path -LiteralPath $startupFile) {
            if (-not (Test-LauncherFile -Path $startupFile)) {
                Write-Log '检测到开机启动项已过期，正在自动修复...' 'WARN'
                New-LauncherFile -Path $startupFile -ScriptDir $script:RootDir
                if (Test-LauncherFile -Path $startupFile) { Write-Log '启动项已修复。' 'OK' }
                else { Write-Log '启动项修复失败，请在菜单里选 1 重新安装。' 'WARN' }
            }
        }
    } catch {
        Write-Log "启动项自检异常：$($_.Exception.Message)" 'DEBUG'
    }

    $global:CampusNetWake = $false
    try {
        Register-ObjectEvent -InputObject ([System.Net.NetworkInformation.NetworkChange]) `
            -EventName NetworkAvailabilityChanged -Action { $global:CampusNetWake = $true } | Out-Null
        Write-Log '已监听网络变化事件（断线重连会立刻检查）。' 'DEBUG'
    } catch {
        Write-Log "网络事件注册失败（不影响定时检查）：$($_.Exception.Message)" 'DEBUG'
    }

    $wasOnline = $null
    $failCount = 0
    $failRef = [ref]$failCount

    while ($true) {
        try {
            if ($global:CampusNetWake) {
                $global:CampusNetWake = $false
                Write-Log '检测到网络状态变化，立即检查登录状态...' 'DEBUG'
            }

            $online = Test-Authenticated -Config $Config
            if ($online) {
                if ($wasOnline -ne $true) { Write-Log '网络正常，已认证在线。' 'OK'; $failCount = 0 }
                $wasOnline = $true
            } else {
                if ($wasOnline -ne $false) { Write-Log '检测到未认证 / 掉线。' 'WARN' }
                $wasOnline = $false
                $null = Invoke-CheckOnce -Config $Config -FailCount $failRef
            }
        } catch {
            Write-Log "监控循环异常：$($_.Exception.Message)" 'ERROR'
        }

        Start-Sleep -Seconds ([Math]::Max(5, $IntervalSeconds))
    }
}

# ---------------------------------------------------------------- 开机自启

function Get-InstallDir {
    <# 工具的固定安装目录：不依赖工作区，删了源目录也不影响开机自启 #>
    return (Join-Path $env:LOCALAPPDATA 'CampusNetAutoLogin')
}

function Copy-ProjectToInstallDir {
    <# 把脚本和配置复制到固定目录；复制不了就退回用当前目录 #>
    param([string]$FromDir)

    $target = Get-InstallDir
    try {
        if (-not (Test-Path -LiteralPath $target)) { New-Item -ItemType Directory -Path $target -Force | Out-Null }
        foreach ($f in @('campusnet.ps1', 'config.json')) {
            $src = Join-Path $FromDir $f
            if (Test-Path -LiteralPath $src) { Copy-Item -LiteralPath $src -Destination (Join-Path $target $f) -Force }
        }
        $logTarget = Join-Path $target 'logs'
        if (-not (Test-Path -LiteralPath $logTarget)) { New-Item -ItemType Directory -Path $logTarget -Force | Out-Null }

        if (Test-Path -LiteralPath (Join-Path $target 'campusnet.ps1')) { return $target }
    } catch {
        Write-Log "复制到固定目录失败（将直接使用当前目录）：$($_.Exception.Message)" 'WARN'
    }
    return $FromDir
}

function New-LauncherFile {
    <# 生成纯 ASCII 启动器，彻底避开编码 / 换行问题 #>
    param([string]$Path, [string]$ScriptDir)

    $scriptFile = Join-Path $ScriptDir 'campusnet.ps1'
    $lines = @(
        '@echo off',
        'rem Auto-generated by campusnet.ps1',
        'rem Silently starts the campus network auto-login monitor.',
        ('start "" /min powershell.exe -NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File "{0}" -Action monitor' -f $scriptFile)
    )
    $text = ($lines -join "`r`n") + "`r`n"
    [System.IO.File]::WriteAllBytes($Path, [System.Text.Encoding]::ASCII.GetBytes($text))
}

function Install-AutoStart {
    param([string]$SourceDir = '')

    if ([string]::IsNullOrWhiteSpace($SourceDir)) { $SourceDir = $script:RootDir }

    # 1) 复制到固定目录（源目录被删也不影响）
    $installDir = Copy-ProjectToInstallDir -FromDir $SourceDir
    if ($installDir -ne $SourceDir) { Write-Log "已复制到固定目录：$installDir" 'OK' }

    # 2) 写启动项
    $startupFile = Get-StartupFile
    New-LauncherFile -Path $startupFile -ScriptDir $installDir

    if (-not (Test-Path -LiteralPath $startupFile)) { throw "写入启动项失败：$startupFile" }
    if (-not (Test-LauncherFile -Path $startupFile)) { throw "启动项校验失败：$startupFile" }

    Write-Log "已安装开机自启：$startupFile" 'OK'
    Write-Log "启动后运行：$installDir\campusnet.ps1" 'INFO'
    Write-Log '下次开机 / 登录 Windows 后会静默启动，自动登录并持续守护。' 'INFO'
    return $true
}

function Uninstall-AutoStart {
    $startupFile = Get-StartupFile
    if (Test-Path -LiteralPath $startupFile) {
        Remove-Item -LiteralPath $startupFile -Force
        Write-Log "已移除开机自启：$startupFile" 'OK'
    } else {
        Write-Log '没有找到启动项，无需移除。' 'INFO'
    }
    Write-Log '提示：正在运行的监控进程不会自动退出，可在任务管理器结束 powershell.exe，或注销一次。' 'INFO'
    return $true
}

# ---------------------------------------------------------------- 计划任务（最可靠的自启方式）

$script:TaskName = 'CampusNetAutoLogin'

function Get-TaskState {
    try {
        $out = & "$env:SystemRoot\System32\schtasks.exe" /query /tn $script:TaskName 2>&1
        if ($LASTEXITCODE -eq 0) { return ($out -join "`n") }
    } catch { }
    return $null
}

function Get-RunAsUser {
    $u = [System.Security.Principal.WindowsIdentity]::GetCurrent().Name
    if ($u) { return $u }
    return ($env:USERDOMAIN + '\' + $env:USERNAME)
}

function Install-ScheduledTask {
    param([int]$IntervalMinutes = 2, [string]$ScriptDir = '')

    if ([string]::IsNullOrWhiteSpace($ScriptDir)) { $ScriptDir = $script:RootDir }
    $scriptFile = Join-Path $ScriptDir 'campusnet.ps1'
    if (-not (Test-Path -LiteralPath $scriptFile)) { throw "找不到主脚本：$scriptFile" }

    $psArgs = '-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File "{0}" -Action once' -f $scriptFile
    $user = Get-RunAsUser
    # 触发时间取一个过去的整点，让 Repetition 立刻生效
    $start = (Get-Date).AddMinutes(-1).ToString('yyyy-MM-ddTHH:mm:ss')

    $xml = @"
<?xml version="1.0" encoding="UTF-16"?>
<Task version="1.2" xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">
  <RegistrationInfo>
    <Description>校园网自动登录：登录时启动，每 $IntervalMinutes 分钟检查一次是否掉线</Description>
    <Author>$user</Author>
  </RegistrationInfo>
  <Triggers>
    <LogonTrigger>
      <Enabled>true</Enabled>
      <UserId>$user</UserId>
      <Delay>PT15S</Delay>
    </LogonTrigger>
    <TimeTrigger>
      <StartBoundary>$start</StartBoundary>
      <Repetition>
        <Interval>PT$($IntervalMinutes)M</Interval>
        <Duration>P1D</Duration>
        <StopAtDurationEnd>false</StopAtDurationEnd>
      </Repetition>
      <Enabled>true</Enabled>
    </TimeTrigger>
  </Triggers>
  <Principals>
    <Principal id="Author">
      <UserId>$user</UserId>
      <LogonType>InteractiveToken</LogonType>
      <RunLevel>LeastPrivilege</RunLevel>
    </Principal>
  </Principals>
  <Settings>
    <MultipleInstancesPolicy>IgnoreNew</MultipleInstancesPolicy>
    <DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries>
    <StopIfGoingOnBatteries>false</StopIfGoingOnBatteries>
    <AllowHardTerminate>true</AllowHardTerminate>
    <StartWhenAvailable>true</StartWhenAvailable>
    <RunOnlyIfNetworkAvailable>false</RunOnlyIfNetworkAvailable>
    <Enabled>true</Enabled>
    <Hidden>true</Hidden>
    <ExecutionTimeLimit>PT5M</ExecutionTimeLimit>
    <Priority>7</Priority>
    <RestartOnFailure>
      <Interval>PT1M</Interval>
      <Count>3</Count>
    </RestartOnFailure>
  </Settings>
  <Actions Context="Author">
    <Exec>
      <Command>powershell.exe</Command>
      <Arguments>$psArgs</Arguments>
    </Exec>
  </Actions>
</Task>
"@

    $xmlPath = Join-Path $env:TEMP 'campusnet_task.xml'
    [System.IO.File]::WriteAllText($xmlPath, $xml, [System.Text.Encoding]::Unicode)

    $out = & "$env:SystemRoot\System32\schtasks.exe" /create /tn $script:TaskName /xml $xmlPath /f 2>&1
    $code = $LASTEXITCODE
    Remove-Item -LiteralPath $xmlPath -Force -ErrorAction SilentlyContinue

    if ($code -eq 0) {
        Write-Log "已注册计划任务：$script:TaskName（登录时启动 + 每 $IntervalMinutes 分钟检查一次）" 'OK'
        Write-Log '由 Windows 任务计划程序托管：崩溃会自动重跑，不依赖任何窗口' 'INFO'
        return $true
    }

    Write-Log "注册计划任务失败：$($out -join ' ')" 'ERROR'
    Write-Log '原因通常是权限不足。请：右键点击 安装自启.cmd → 以管理员身份运行。' 'ERROR'
    return $false
}

function Uninstall-ScheduledTask {
    $out = & "$env:SystemRoot\System32\schtasks.exe" /delete /tn $script:TaskName /f 2>&1
    if ($LASTEXITCODE -eq 0) {
        Write-Log "已删除计划任务：$script:TaskName" 'OK'
        return $true
    }
    Write-Log "删除计划任务：$($out -join ' ')" 'INFO'
    return $false
}

# ---------------------------------------------------------------- 自检

function Invoke-SelfCheck {
    param($Config)
    Write-Host ''
    Write-Host '════════════ 自检 ════════════' -ForegroundColor Cyan

    Write-Host '[1/5] 配置文件' -ForegroundColor White
    $sfx = if ($Config.suffix) { $Config.suffix } else { '(自动推断)' }
    Write-Host ('      账号: {0}   后缀: {1}' -f $Config.account, $sfx)
    Write-Host ('      密码: 已填写（{0} 位）' -f ([string]$Config.password).Length) -ForegroundColor Green

    Write-Host '[2/5] 本机网络' -ForegroundColor White
    $ip = Get-LocalIPv4 -Portal $Config.portal
    $mac = Get-LocalMac
    $macText = if ($mac) { $mac } else { '(取不到，将用 000000000000)' }
    Write-Host ('      IP: {0}   MAC: {1}' -f $ip, $macText)

    Write-Host '[3/5] 认证门户' -ForegroundColor White
    if (Test-PortalReachable -Config $Config) {
        Write-Host ('      http://{0}:{1} 可达' -f $Config.portal, $Config.httpPort) -ForegroundColor Green
        try {
            $s = Get-PortalSession -Config $Config
            Write-Host ('      会话令牌 rcn: {0}' -f $s.data.rcn) -ForegroundColor Green
        } catch {
            Write-Host ('      rcn 获取失败: {0}' -f $_.Exception.Message) -ForegroundColor Red
        }
    } else {
        Write-Host '      门户不可达（当前可能不在校园网内）' -ForegroundColor Yellow
    }

    Write-Host '[4/5] 登录接口链路（用假密码探测，不影响真实登录）' -ForegroundColor White
    try {
        $s = Get-PortalSession -Config $Config
        $account = Get-AccountForLogin -Config $Config -LocalIp $ip
        $probe = Invoke-PortalPost -ApiPath 'login' -Data @{
            login_method  = '1'
            user_account  = $account
            user_password = '__probe__'
            wlan_user_ip  = $ip
            wlan_user_mac = $mac
            jsVersion     = '4.1.3'
            terminal_type = '1'
            lang          = 'zh-cn'
            is_page       = '1'
            is_page_new   = '1234'
            rcn           = [string]$s.data.rcn
        } -Portal $Config.portal -Port $Config.httpPort -TimeoutSeconds ([int]$Config.timeoutSeconds)

        Write-Host ('      接口响应: {0}' -f $probe.msg) -ForegroundColor Green
        if ([string]$probe.msg -match '已超时') {
            Write-Host '      ✗ 会话令牌没生效，登录会失败。' -ForegroundColor Red
        } else {
            Write-Host '      ✓ 接口正常，服务器已进入账号校验环节。' -ForegroundColor Green
        }
    } catch {
        Write-Host ('      探测失败: {0}' -f $_.Exception.Message) -ForegroundColor Red
    }

    Write-Host '[5/5] 自启方式' -ForegroundColor White
    if (Get-TaskState) {
        Write-Host '      计划任务: 已注册（登录时启动 + 定时检查，最可靠）' -ForegroundColor Green
        try {
            $info = & "$env:SystemRoot\System32\schtasks.exe" /query /tn $script:TaskName /v /fo LIST 2>&1
            foreach ($line in $info) {
                if ($line -match '上次运行时间|Last Run Time|上次结果|Last Result|下次运行时间|Next Run Time') {
                    Write-Host ('      ' + $line.Trim()) -ForegroundColor Gray
                }
            }
        } catch { }
    } else {
        Write-Host '      计划任务: 未注册（菜单里选 1）' -ForegroundColor Yellow
    }
    $startupFile = Get-StartupFile
    if (Test-Path -LiteralPath $startupFile) {
        $ok = Test-LauncherFile -Path $startupFile
        $msg = if ($ok) { '启动项: 已就位（兜底）' } else { '启动项: 存在但已过期' }
        Write-Host ('      ' + $msg) -ForegroundColor $(if ($ok) { 'Gray' } else { 'Yellow' })
    } else {
        Write-Host '      启动项: 无' -ForegroundColor DarkGray
    }

    Write-Host '══════════════════════════════' -ForegroundColor Cyan
    Write-Host ''
}

# ---------------------------------------------------------------- 菜单

function Show-Menu {
    while ($true) {
        $taskOn = [bool](Get-TaskState)
        $autoOn = Test-Path -LiteralPath (Get-StartupFile)
        $stateText = if ($taskOn) { '计划任务已开启' } elseif ($autoOn) { '仅启动项(旧方式)' } else { '未开启' }

        Write-Host ''
        Write-Host '╔══════════════════════════════════════════════╗' -ForegroundColor Cyan
        Write-Host '║        校园网自动登录  (10.10.31.5)          ║' -ForegroundColor Cyan
        Write-Host ('║  当前状态: {0,-33}║' -f $stateText) -ForegroundColor $(if ($taskOn) { 'Green' } else { 'Yellow' })
        Write-Host '╠══════════════════════════════════════════════╣' -ForegroundColor Cyan
        Write-Host '║  1. 安装计划任务（推荐，开机+掉线自动登录）  ║' -ForegroundColor White
        Write-Host '║  2. 卸载计划任务并关闭自启                   ║' -ForegroundColor White
        Write-Host '║  3. 立即登录一次                             ║' -ForegroundColor White
        Write-Host '║  4. 查看当前状态                             ║' -ForegroundColor White
        Write-Host '║  5. 自检（排查问题用）                       ║' -ForegroundColor White
        Write-Host '║  6. 打开日志文件夹                           ║' -ForegroundColor White
        Write-Host '║  0. 退出                                     ║' -ForegroundColor White
        Write-Host '╚══════════════════════════════════════════════╝' -ForegroundColor Cyan

        $choice = Read-Host '请输入数字后回车'
        Write-Host ''

        try {
            switch ($choice) {
                '1' {
                    $null = Get-Config -Path $ConfigPath          # 先校验配置
                    # 同步到固定目录，保证任务指向的文件长期存在
                    $installed = Copy-ProjectToInstallDir -FromDir $script:RootDir
                    if ($installed -ne $script:RootDir) {
                        Write-Host ('已复制到固定目录: {0}' -f $installed) -ForegroundColor Gray
                    }
                    # 计划任务由固定目录里的脚本执行
                    $okTask = $false
                    try {
                        $okTask = Install-ScheduledTask -IntervalMinutes $TaskIntervalMinutes
                    } catch {
                        Write-Host ('注册计划任务出错: {0}' -f $_.Exception.Message) -ForegroundColor Yellow
                    }
                    # 同时保留启动项作为兜底（两者都有也只会跑一个实例）
                    try { $null = Install-AutoStart -SourceDir $installed } catch { }

                    if ($okTask) {
                        Write-Host ''
                        Write-Host '完成！计划任务已注册，由 Windows 托管：' -ForegroundColor Green
                        Write-Host '  · 登录 Windows 后 15 秒自动开始检查' -ForegroundColor Gray
                        Write-Host ('  · 每 {0} 分钟检查一次，掉线自动重登' -f $TaskIntervalMinutes) -ForegroundColor Gray
                        Write-Host '  · 进程崩溃会被系统自动重跑' -ForegroundColor Gray
                    } else {
                        Write-Host ''
                        Write-Host '计划任务注册失败（多半是权限不足）。' -ForegroundColor Red
                        Write-Host '请这样做：右键 安装自启.cmd → 以管理员身份运行' -ForegroundColor Yellow
                        Write-Host '（已写入启动项作为兜底，开机也会登录，但可靠性略低）' -ForegroundColor Yellow
                    }
                }
                '2' {
                    $null = Uninstall-ScheduledTask
                    $null = Uninstall-AutoStart
                }
                '3' {
                    $cfg = Get-Config -Path $ConfigPath
                    $ok = Invoke-CampusLogin -Config $cfg
                    if ($ok) { Write-Host '登录流程完成。' -ForegroundColor Green }
                    else { Write-Host '登录失败，请看上面的红色提示。' -ForegroundColor Red }
                }
                '4' {
                    $cfg = Get-Config -Path $ConfigPath -AllowPlaceholderPassword
                    $null = Show-Status -Config $cfg
                }
                '5' {
                    $cfg = Get-Config -Path $ConfigPath
                    Invoke-SelfCheck -Config $cfg
                }
                '6' { Start-Process explorer.exe $script:LogDir }
                '0' { return }
                default { Write-Host '请输入 0-6 的数字。' -ForegroundColor Yellow }
            }
        } catch {
            Write-Host ('出错: {0}' -f $_.Exception.Message) -ForegroundColor Red
        }
    }
}

# ---------------------------------------------------------------- 入口

Clear-OldLogs

try {
    switch ($Action) {
        'menu'    { Show-Menu }
        'monitor' {
            $cfg = Get-Config -Path $ConfigPath
            Start-CampusMonitor -Config $cfg -IntervalSeconds $IntervalSeconds -StartupDelay $StartupDelay -Once:$Once
        }
        'once'    {
            $cfg = Get-Config -Path $ConfigPath
            Start-CampusMonitor -Config $cfg -IntervalSeconds 0 -StartupDelay 0 -Once
        }
        'login' {
            $cfg = Get-Config -Path $ConfigPath
            if (Invoke-CampusLogin -Config $cfg) { exit 0 } else { exit 1 }
        }
        'logout' {
            $cfg = Get-Config -Path $ConfigPath
            if (Invoke-CampusLogout -Config $cfg) { exit 0 } else { exit 1 }
        }
        'status' {
            $cfg = Get-Config -Path $ConfigPath -AllowPlaceholderPassword
            $null = Show-Status -Config $cfg
        }
        'install'   { $null = Install-AutoStart }
        'uninstall' { $null = Uninstall-AutoStart }
        'task'      {
            # 先同步到固定目录，保证计划任务指向的文件长期存在（源目录被删也不影响）
            $installed = Copy-ProjectToInstallDir -FromDir $script:RootDir
            if ($installed -ne $script:RootDir) { Write-Log "已同步到固定目录：$installed" 'OK' }
            $null = Install-ScheduledTask -IntervalMinutes $TaskIntervalMinutes -ScriptDir $installed
            try { $null = Install-AutoStart -SourceDir $installed } catch { }
        }
        'check'     { Invoke-SelfCheck -Config (Get-Config -Path $ConfigPath) }
    }
} catch {
    Write-Log $_.Exception.Message 'ERROR'
    exit 1
}
