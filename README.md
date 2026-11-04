# 校园网自动登录（Dr.COM ePortal）

学校门户 `10.10.31.5` 每次连上 WiFi 都有概率要手动登录一次。这个仓库把「自动登录」这件事从**协议逆向**一路做到**四个平台的成品**，附带一篇把坑挖到底的长文。

> 所有代码里都不含真实账号密码，配置全部留空由你自己填。

---

## 仓库结构

```
android/   Android App 源码（Kotlin，零第三方依赖，含通知栏网速/流量统计）
windows/   Windows 客户端（PowerShell，计划任务 + 无黑框自启）
router/    OpenWrt 路由器守护脚本（开机自启、掉线重登）
termux/    Termux 脚本（不想装 App 的轻量方案）
blog/      折腾记录长文：从抓包到限速到频段隔离
```

## 选哪个

| 版本 | 适合谁 | 需要什么 | 特点 |
| --- | --- | --- | --- |
| **Android App** | 手机直连校园网 | Android 8.0+ | 连上 WiFi 自动登录；通知栏实时网速 + 今日/本月流量；掉线/异常会通知 |
| **路由器** | 想让整个宿舍自动联网 | 能刷 OpenWrt 的路由器 | 一次登录全屋设备都能用；开机自启、掉线自动补登 |
| **Windows** | 笔记本连校园网 | Windows 10/11 | 计划任务每 5 分钟检查一次，完全静默无黑框 |
| **Termux** | 不想装 App，喜欢命令行 | Termux | 一个 sh 脚本，60 秒轮询 |

> 提醒：校园网账号通常限制同时在线的终端数（我校是 2 台）。把账号长期共享给大量设备可能违反学校规定，请先看清自己学校的条款。

---

## 核心原理

门户是 **Dr.COM（城市热点）ePortal**，登录是**两步**，缺一不可：

### 1. 取一次性令牌

```
GET http://10.10.31.5:801/eportal/portal/page/loadConfig?program_index=
→ jsonpReturn({"code":1,...,"data":{"rcn":"xxxxxxxx",...}})
```

### 2. 提交登录

```
POST http://10.10.31.5:801/eportal/portal/login?
  login_method=1
  &user_account=<学号@后缀>
  &user_password=<密码>
  &wlan_user_ip=<本机IP>
  &wlan_user_ipv6=
  &wlan_user_mac=<大写无冒号的MAC>
  &wlan_ac_ip=&wlan_ac_name=
  &jsVersion=4.1.3
  &terminal_type=1          # 1=电脑 2=手机
  &lang=zh-cn&is_page=1&is_page_new=1234
  &rcn=<上一步拿到的令牌，必须新鲜>
```

### 3. 判定结果

```json
{"result":1}                                    // 成功
{"result":0,"msg":"IP: x.x.x.x 已经在线！","ret_code":2}   // 也等于成功
```

**两个最容易踩的坑**：

1. **`rcn` 是一次性的**。不带或过期，服务器一律回「当前页面已超时，请重新刷新页面」——看起来像网络故障，其实是令牌失效。必须每次登录前现场取。
2. **`wlan_user_mac` 必须大写、不带冒号**（`AABBCCDDEEFF`），小写带冒号会被 AC 拒绝。

---

## 返回码对照表

| 服务器返回 | 真实含义 | 怎么办 |
| --- | --- | --- |
| `当前页面已超时，请重新刷新页面` | `rcn` 过期/缺失 | 重新取 `rcn` 再登录 |
| `Radius检查账号/密码无效！` | 账号或密码错 | 检查密码；若密码确定对，说明**后缀**不对 |
| `AC认证失败` | 账号 + 后缀这个组合不存在 | 换后缀重试（见下） |
| `账号不存在` | 同上，AC 侧查无此账号 | 换后缀重试 |
| `登录策略检查完成` + 违规提示 | **凭据完全正确**，触发了实名管控策略 | 这不是登录失败；请停止共享行为 |
| `{"result":1}` / `ret_code:2` | 成功 / 本来就在线 | 完成 |

**后缀不是猜的**：它是账号在 RADIUS 里的属性。用正确密码逐个试，只有组合存在才会走到策略检查或成功，其余一律 `AC认证失败`。我校实测是 `@unicom`，**门户页面上写的「联通 = @lt」是错的**——一切以实际返回为准。

---

## 编译 Android App

需要 JDK 17 + Android SDK（compileSdk 35）+ Gradle 8.x：

```bash
cd android
gradle assembleDebug          # 产物：app/build/outputs/apk/debug/app-debug.apk
```

工程**零第三方依赖**，只用平台 API（`HttpURLConnection`、`TrafficStats`、`Notification`），不依赖 OkHttp / Compose，离线也能编译。

如果离线构建时提示 Kotlin daemon 连接失败，忽略即可——它会自动回退到无 daemon 编译。
本机签名问题：可以用 `keytool` 在工程根生成 `debug.keystore`（口令 `android`，alias `androiddebugkey`），`build.gradle.kts` 检测到就会使用它。

首次使用：填学号/密码/后缀 → 保存并开启守护 → 立即测试一次。
HyperOS / MIUI 需要在系统设置里额外打开「自启动」并允许「省电无限制」，否则后台会被杀。

---

## 隐私说明

- 仓库内的账号、密码、MAC、手机号**全部为占位符或已打码**。
- 密码只保存在本地（`SharedPreferences` / `config.json` / `/etc/campusnet/config.sh`），请求只发往门户 `10.10.31.5`。
- 判断「是否真的能上网」用的是 `msftconnecttest.com` / `baidu.com` 之类的连通性探测。

## 免责声明

仅供学习与个人便利使用。请遵守所在学校的网络使用规定；因共享账号、绕过认证等行为造成的后果由使用者自行承担。

## 相关文章

- [blog/campus-net-auto-login.md](blog/campus-net-auto-login.md) —— 从抓包到限速到频段隔离的完整折腾记录

## License

[MIT](LICENSE)
