# Windows 版：校园网自动登录（Dr.COM ePortal / 10.10.31.5）

开机自动登录 + 掉线自动补登，装一次就不用再管。

> 这是整套方案里的 Windows 部分。路由器 / 安卓版本见[仓库根目录的 README](../README.md)。

---

## 快速开始

### 1. 填配置

把 `config.example.json` 复制一份改名成 `config.json`，改这两行：

```json
{
  "account": "你的学号",
  "password": "你的密码",
  "suffix": "@unicom"
}
```

`suffix` 是运营商后缀，填错会报 **AC认证失败**。判断方法见下面「后缀怎么填」。

### 2. 先验证一次

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File campusnet.ps1 -Action login
```

看到 `登录成功` 或 `IP: x.x.x.x 已经在线` 就说明凭据和链路都没问题。

### 3. 装成开机自启

**右键 `安装自启.cmd` → 以管理员身份运行**（它会自己弹 UAC 提权）。

它会做四件事：

1. 清掉可能导致黑框闪烁的旧自启方式
2. 把程序和配置部署到 `%LOCALAPPDATA%\CampusNetAutoLogin\`
3. 生成 `run-hidden.vbs` 隐藏启动器（`powershell -WindowStyle Hidden` 仍会闪一下黑框，必须走 VBS）
4. 注册计划任务：登录后启动 + **每 5 分钟检查一次**，掉线自动重登

装完后关掉窗口即可，之后不会再有黑框。

---

## 文件说明

| 文件 | 作用 |
| --- | --- |
| `campusnet.ps1` | 主程序：状态检测 / 登录 / 注销 / 监控 / 安装自启 / 自检 |
| `Setup.ps1` | 一键部署脚本（由 `安装自启.cmd` 调用，也可单独执行） |
| `安装自启.cmd` | 双击入口，自动提权后调用 `Setup.ps1` |
| `config.example.json` | 配置模板，复制成 `config.json` 后填写 |
| `README.md` | 本说明 |

安装后实际运行的位置（源文件夹删了也照样开机自启）：

```
%LOCALAPPDATA%\CampusNetAutoLogin\campusnet.ps1
%LOCALAPPDATA%\CampusNetAutoLogin\config.json
%LOCALAPPDATA%\CampusNetAutoLogin\run-hidden.vbs
%LOCALAPPDATA%\CampusNetAutoLogin\logs\
```

---

## 命令行用法

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File campusnet.ps1 -Action menu      # 交互菜单
powershell -NoProfile -ExecutionPolicy Bypass -File campusnet.ps1 -Action login     # 登录一次
powershell -NoProfile -ExecutionPolicy Bypass -File campusnet.ps1 -Action status    # 看状态
powershell -NoProfile -ExecutionPolicy Bypass -File campusnet.ps1 -Action check     # 自检
powershell -NoProfile -ExecutionPolicy Bypass -File campusnet.ps1 -Action install   # 装自启
powershell -NoProfile -ExecutionPolicy Bypass -File campusnet.ps1 -Action uninstall # 撤自启
powershell -NoProfile -ExecutionPolicy Bypass -File campusnet.ps1 -Action monitor -IntervalSeconds 20
```

`-Action once` 是给计划任务用的「跑一次就退」，不做常驻。

**注意执行策略**：Windows 默认 `Restricted`，所以要带 `-ExecutionPolicy Bypass`；双击 `安装自启.cmd` 时它已经替你加好了。

---

## 工作原理：为什么每次都要重新登录

门户是 **Dr.COM（城市热点）ePortal**，登录分两步：

1. `GET /eportal/portal/page/loadConfig?program_index=` → 拿一个**一次性会话令牌 `rcn`**
2. `POST /eportal/portal/login` → 带上 `user_account`、`user_password`、`wlan_user_ip`、`wlan_user_mac`、`rcn`

坑就在 `rcn`：**不带或过期，服务器一律回「当前页面已超时，请重新刷新页面」**——看着像网络故障，其实是令牌失效。

实测对照：

```
不带 rcn   → 当前页面已超时，请重新刷新页面
带新鲜 rcn → Radius检查账号/密码无效！      ← 字段全对，只差密码
```

本工具每次登录都现场取新令牌，所以不会踩这个坑。

**另一个坑**：`wlan_user_mac` 必须**大写、不带冒号**（如 `AABBCCDDEEFF`），小写带冒号会被 AC 拒绝。

---

## 后缀怎么填

后缀不是随便猜的，是账号在 RADIUS 里的属性。用正确密码逐个试，看返回什么：

| 后缀 | 返回 | 含义 |
| --- | --- | --- |
| `@unicom` | 进入策略检查 / 登录成功 | ✅ 正确 |
| `@telecom` `@cmcc` `@lt` `@dx` | `AC认证失败` | ❌ 组合不存在 |
| 任意错误后缀 | `Radius检查账号/密码无效` | ❌ 账密不匹配 |

> 门户页面上写「联通 = @lt」**是错的**，一定要以实际返回为准。我校实测是 `@unicom`。

---

## 为什么有时返回「登录策略检查完成」

如果你看到：

```
登录策略检查完成
实名上网管控提醒：您账号存在路由器、热点共享等违规行为……
```

说明**账号密码是对的**——只有凭据完全正确才会走到策略检查这一步。这是学校的实名上网告警，
不是登录失败，也不代表账号被封。

需要知道的是：用校园网账号长期给多台设备共享（尤其挂着路由器），确实可能触发这条策略。
**请遵守学校的网络使用规定**，这套工具的本意是「让一台设备自己登录，不用每次手点」。

---

## FAQ

**Q：改密码了怎么办？**
改 `config.json` 的 `password`，然后重新右键 `安装自启.cmd` 运行一次（会把新配置同步到固定目录）。

**Q：密码会被发到别处吗？**
不会。请求只发往门户 `10.10.31.5`，另外用 `msftconnecttest.com` / `baidu.com` 判断是否真的能上网。密码只存在本地文件里。

**Q：会不会重复登录 / 抢掉别的设备？**
不会。先探测外网是否已通，通着就什么都不做；只有确认没认证时才提交。监控是单实例的（Mutex），重复启动会自动退出。

**Q：日志一直提示「门户不可达」？**
当前不在校园网内。这时不会瞎试，回到校园网会自动继续。

**Q：怎么彻底卸载？**
命令行执行 `-Action uninstall`，再删掉 `%LOCALAPPDATA%\CampusNetAutoLogin` 和这个文件夹。

**Q：报 `Unexpected token` / 中文乱码？**
改了 `.ps1` 之后必须存成 **UTF-8 with BOM**，否则 Windows PowerShell 5.1 会按 GBK 解析中文注释直接语法错误。
反过来 `.cmd` 必须是 **纯 ASCII + CRLF**，加了 BOM 或换成 LF 会让 cmd 报 `'em' 不是内部命令` 这类碎片错误。
