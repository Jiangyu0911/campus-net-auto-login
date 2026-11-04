#Requires -Version 5.1
<#
    Setup.ps1 —— 一键修复 + 安装（真正无窗口）

    为什么需要它：
      * powershell.exe -WindowStyle Hidden 仍会闪一个黑框；
        Windows 上真正无窗口的办法是用 wscript.exe 跑一个 VBS，
        由 VBS 以窗口模式 0(隐藏) 启动 powershell。
      * 本脚本会先清掉所有旧的、会导致闪窗的自启方式，
        再用"VBS + 计划任务"重装一套干净的。

    做什么：
      1) 删除旧计划任务、旧启动项
      2) 部署到 %LOCALAPPDATA%\CampusNetAutoLogin
      3) 生成 VBS 隐藏启动器
      4) 注册计划任务（登录时启动 + 每 2 分钟检查，全部隐藏窗口）
      5) 立即登录一次并验证

    用法：右键 安装自启.cmd → 以管理员身份运行
#>
[CmdletBinding()]
param(
    [int]$IntervalMinutes = 2,
    [switch]$Uninstall
)

$ErrorActionPreference = 'Continue'   # 沙箱/权限报错不应该中断流程

$script:RootDir = if ($PSScriptRoot) { $PSScriptRoot } else { Split-Path -Parent $MyInvocation.MyCommand.Definition }
$InstallDir = Join-Path $env:LOCALAPPDATA 'CampusNetAutoLogin'
$TaskName = 'CampusNetAutoLogin'
$VbsPath = Join-Path $InstallDir 'run-hidden.vbs'
$LogDir = Join-Path $InstallDir 'logs'

function Say { param([string]$m, [string]$c = 'Gray') Write-Host $m -ForegroundColor $c }
function Hit { param([string]$m) Write-Host $m -ForegroundColor Green }

# ---------------------------------------------------------------- 清旧
function Remove-Old {
    Say '─── 清理旧的自启方式 ───' 'Cyan'

    # 1) 计划任务（用 PowerShell cmdlet，比 schtasks 更可靠）
    try {
        $t = Get-ScheduledTask -TaskName $TaskName -ErrorAction SilentlyContinue
        if ($t) {
            Unregister-ScheduledTask -TaskName $TaskName -Confirm:$false -ErrorAction Stop
            Hit "  已删除计划任务: $TaskName"
        } else { Say '  无同名计划任务' }
    } catch {
        Say "  删除计划任务失败: $($_.Exception.Message)" 'Yellow'
    }

    # 2) 启动文件夹里的旧启动器
    $startup = [Environment]::GetFolderPath('Startup')
    foreach ($n in @('CampusNetAutoLogin.cmd', 'CampusNetAutoLogin.vbs', 'CampusNetAutoLogin.lnk')) {
        $p = Join-Path $startup $n
        if (Test-Path -LiteralPath $p) {
            try { Remove-Item -LiteralPath $p -Force -ErrorAction Stop; Hit "  已删除启动项: $n" }
            catch { Say "  删除 $n 失败（权限）: $($_.Exception.Message)" 'Yellow' }
        }
    }
}

if ($Uninstall) {
    Remove-Old
    Say ''
    Hit '已卸载完成（工具文件仍保留在 %LOCALAPPDATA%\CampusNetAutoLogin）'
    Say '如需彻底删除，手动删掉该目录即可。'
    exit 0
}

# ---------------------------------------------------------------- 部署
Say '─── 部署文件 ───' 'Cyan'
New-Item -ItemType Directory -Path $InstallDir -Force | Out-Null
New-Item -ItemType Directory -Path $LogDir -Force | Out-Null

foreach ($f in @('campusnet.ps1', 'config.json')) {
    $src = Join-Path $script:RootDir $f
    if (Test-Path -LiteralPath $src) {
        Copy-Item -LiteralPath $src -Destination (Join-Path $InstallDir $f) -Force
        Say "  已复制: $f"
    }
}

$mainScript = Join-Path $InstallDir 'campusnet.ps1'
if (-not (Test-Path -LiteralPath $mainScript)) { Say "致命错误：没有找到 campusnet.ps1" 'Red'; exit 1 }

# ---------------------------------------------------------------- VBS 隐藏启动器
Say '─── 生成隐藏启动器（关键：消除黑框闪窗）───' 'Cyan'

$vbsTemplate = @"
' CampusNetAutoLogin - 以完全隐藏的方式启动 PowerShell（无黑框）
' 参数由调用方决定：once=跑一次就退出（给计划任务用）；monitor=常驻
Option Explicit
Dim shell, fso, scriptDir, ps1, act, cmd
Set shell = CreateObject("WScript.Shell")
Set fso = CreateObject("Scripting.FileSystemObject")
scriptDir = fso.GetParentFolderName(WScript.ScriptFullName)
ps1 = scriptDir & "\campusnet.ps1"
act = "once"
If WScript.Arguments.Count > 0 Then act = WScript.Arguments(0)
cmd = "powershell.exe -NoProfile -ExecutionPolicy Bypass -File """ & ps1 & """ -Action " & act
shell.Run cmd, 0, False
"@

$vbsPath = Join-Path $InstallDir 'run-hidden.vbs'
[System.IO.File]::WriteAllText($vbsPath, $vbsTemplate, [System.Text.Encoding]::ASCII)
Hit "  已生成: $vbsPath"

# 计划任务必须用 "once"（跑完即退），否则每 2 分钟会叠加常驻进程
$taskAction = New-ScheduledTaskAction -Execute 'wscript.exe' -Argument ('"{0}" once' -f $vbsPath)

# ---------------------------------------------------------------- 计划任务
Say '─── 注册计划任务（全部隐藏窗口）───' 'Cyan'
$user = [System.Security.Principal.WindowsIdentity]::GetCurrent().Name
if (-not $user) { $user = "$env:USERDOMAIN\$env:USERNAME" }

$action = $taskAction
$t1 = New-ScheduledTaskTrigger -AtLogOn -User $user
$t1.Delay = 'PT15S'
$t2 = New-ScheduledTaskTrigger -Once -At (Get-Date).AddMinutes(-1) `
        -RepetitionInterval (New-TimeSpan -Minutes $IntervalMinutes)
$principal = New-ScheduledTaskPrincipal -UserId $user -LogonType Interactive -RunLevel Limited
$settings = New-ScheduledTaskSettingsSet `
    -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries `
    -StartWhenAvailable -MultipleInstances IgnoreNew `
    -ExecutionTimeLimit (New-TimeSpan -Minutes 5)

$registered = $false
try {
    Register-ScheduledTask -TaskName $TaskName -Action $action -Trigger @($t1, $t2) `
        -Principal $principal -Settings $settings -Force -ErrorAction Stop | Out-Null
    Hit "  已注册计划任务: $TaskName（每 $IntervalMinutes 分钟检查一次）"
    $registered = $true
} catch {
    Say "  Register-ScheduledTask 失败: $($_.Exception.Message)" 'Yellow'
    Say '  改用 schtasks 尝试...' 'Yellow'

    $xml = @"
<?xml version="1.0" encoding="UTF-16"?>
<Task version="1.2" xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">
  <RegistrationInfo><Description>CampusNet auto login (hidden)</Description><Author>$user</Author></RegistrationInfo>
  <Triggers>
    <LogonTrigger><Enabled>true</Enabled><UserId>$user</UserId><Delay>PT15S</Delay></LogonTrigger>
    <TimeTrigger><StartBoundary>$((Get-Date).AddMinutes(-1).ToString('yyyy-MM-ddTHH:mm:ss'))</StartBoundary>
      <Repetition><Interval>PT$($IntervalMinutes)M</Interval><Duration>P1D</Duration><StopAtDurationEnd>false</StopAtDurationEnd></Repetition>
      <Enabled>true</Enabled></TimeTrigger>
  </Triggers>
  <Principals><Principal id="Author"><UserId>$user</UserId><LogonType>InteractiveToken</LogonType><RunLevel>LeastPrivilege</RunLevel></Principal></Principals>
  <Settings>
    <MultipleInstancesPolicy>IgnoreNew</MultipleInstancesPolicy>
    <DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries>
    <StopIfGoingOnBatteries>false</StopIfGoingOnBatteries>
    <StartWhenAvailable>true</StartWhenAvailable>
    <Enabled>true</Enabled><Hidden>true</Hidden>
    <ExecutionTimeLimit>PT5M</ExecutionTimeLimit><Priority>7</Priority>
  </Settings>
  <Actions Context="Author"><Exec><Command>wscript.exe</Command><Arguments>"$VbsPath" once</Arguments></Exec></Actions>
</Task>
"@
    $xmlPath = Join-Path $env:TEMP 'campusnet_hidden_task.xml'
    [System.IO.File]::WriteAllText($xmlPath, $xml, [System.Text.Encoding]::Unicode)
    $out = & "$env:SystemRoot\System32\schtasks.exe" /create /tn $TaskName /xml $xmlPath /f 2>&1
    if ($LASTEXITCODE -eq 0) { Hit "  已通过 schtasks 注册计划任务"; $registered = $true }
    else { Say "  schtasks 也失败: $($out -join ' ')" 'Red' }
    Remove-Item -LiteralPath $xmlPath -Force -ErrorAction SilentlyContinue
}

if (-not $registered) {
    Say ''
    Say '计划任务没装上（通常是权限不足）。退路：用启动文件夹方式（同样无窗口）。' 'Yellow'
    $startup = [Environment]::GetFolderPath('Startup')
    $lnk = Join-Path $startup 'CampusNetAutoLogin.vbs'
    try {
        Copy-Item -LiteralPath $VbsPath -Destination $lnk -Force
        Hit "  已放入启动文件夹: $lnk（无窗口，但只在登录时启动一次）"
    } catch {
        Say "  写入启动文件夹失败: $($_.Exception.Message)" 'Red'
        Say '  请右键 安装自启.cmd → 以管理员身份运行' 'Yellow'
    }
}

# ---------------------------------------------------------------- 立即验证
Say ''
Say '─── 立即登录验证 ───' 'Cyan'
$null = & powershell.exe -NoProfile -ExecutionPolicy Bypass -File $mainScript -Action once
if ($LASTEXITCODE -eq 0) {
    Hit '  ✓ 当前已在线 / 登录成功'
} else {
    Say '  ✗ 未在线，请看上面的红色提示' 'Yellow'
}

Say ''
Say '─── 完成 ───' 'Cyan'
Say "  安装目录: $InstallDir"
Say "  日志目录: $LogDir"
Say "  取消自启: 右键 安装自启.cmd → 以管理员身份运行时加 -Uninstall，或直接删掉计划任务"
Say ''
Say '按任意键关闭...'
$null = $Host.UI.RawUI.ReadKey('NoEcho,IncludeKeyDown')
