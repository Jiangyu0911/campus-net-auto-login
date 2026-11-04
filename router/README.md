# 路由器版校园网自动登录（iStoreOS / OpenWrt）

让 **iStoreOS 路由器自己完成 10.10.31.5 的 Portal 认证**，再 NAT 共享给其它设备。
掉线、重启、换网口后会自动重新登录。

> ⚠️ **先读这段**：学校用的正是 Dr.COM 的 APG 防代理/防共享网关，专门检测这种拓扑。
> 用路由器共享**高概率再次被判"路由器/热点共享"并封号到次日凌晨 3:00**。
> 本工具能解决"登录"，**解决不了"被检测"**。详见文末《为什么这个方案会被发现》。

---

## 一、拓扑

```
校园网有线口 ──► iStoreOS 的 WAN 口
                    │  （路由器在这里完成 Portal 认证）
                    └──► LAN / WiFi ──► 你的手机、电脑、平板
```

认证身份 = **路由器 WAN 口的 MAC + 它拿到的校园网 IP**。

---

## 二、安装（在路由器 SSH 里执行）

### 1. 建目录并把脚本放进去

在电脑上用 scp / WinSCP 把 `campusnet.sh`、`config.sh`、`campusnet-init` 传到路由器
（例如传到 `/tmp/`），然后：

```sh
mkdir -p /etc/campusnet
cp /tmp/campusnet.sh    /etc/campusnet/campusnet.sh
cp /tmp/config.sh       /etc/campusnet/config.sh
cp /tmp/campusnet-init  /etc/init.d/campusnet
chmod +x /etc/campusnet/campusnet.sh /etc/init.d/campusnet
# 配置里是密码，收紧权限
chmod 600 /etc/campusnet/config.sh
```

> 也可以直接在路由器上 `vi /etc/campusnet/campusnet.sh` 粘贴内容（iStoreOS 一般带 vi）。

### 2. 填配置

```sh
vi /etc/campusnet/config.sh
```

至少改这三行：

```sh
USER_ACCOUNT="20230000000"          # 你的学号
USER_PASSWORD="你的校园网密码"
USER_SUFFIX="@unicom"             # 联通 @unicom / 电信 @telecom / 移动 @cmcc
```

`WAN_IF` 必须是**真正接校园网的那个接口名**，确认方法：

```sh
ip route | grep default          # 看默认路由走哪个 dev
uci show network | grep ifname   # 看逻辑接口对应的物理设备
```

如果 `ip route` 显示 `default via 172.26.127.254 dev eth1`，那 `WAN_IF` 就填 `eth1`
（也可以填 iStoreOS 的逻辑名，比如 `wan`，脚本用 `ip addr show` 读，两者都支持）。

### 3. 先测一次

```sh
sh /etc/campusnet/campusnet.sh selftest   # 环境自检(推荐先跑): 依赖/配置/WAN/门户/rcn 逐项检查
sh /etc/campusnet/campusnet.sh status     # 看 WAN IP / 门户 / rcn / 是否在线
sh /etc/campusnet/campusnet.sh login      # 手动登录一次
```

成功会看到：

```
2026-10-10 12:00:00 [INFO] 登录尝试 1/3 : 账号=20230000000@unicom IP=172.26.x.x MAC=AABBCCDDEEFF
2026-10-10 12:00:00 [OK] 登录成功: 
```

失败时对照日志（`/var/log/campusnet.log`）：

| 日志提示 | 原因 / 处理 |
| --- | --- |
| `拿不到 WAN 口 IP` | 网线没插对口、或没拿到 DHCP、或 `WAN_IF` 名字填错 |
| `取 rcn 会话令牌失败` | 门户不可达（不在校园网内），或 curl 缺失 → `opkg update && opkg install curl` |
| `Radius检查账号/密码无效` | 账号/密码/运营商后缀填错 |
| `账号被校园网策略拦截` | **你被封号了**，看门户原文提示，等解封 |
| `当前页面已超时` | rcn 失效，脚本会自动重取；持续出现请看《排错》一节 |

### 4. 装开机自启

```sh
/etc/init.d/campusnet enable
/etc/init.d/campusnet start
```

之后路由器重启会自动启动监控（procd 守护，进程挂掉会自动拉起）。

常用管理命令：

```sh
/etc/init.d/campusnet status     # 运行状态
/etc/init.d/campusnet restart    # 重启监控
sh /etc/campusnet/campusnet.sh stop    # 用脚本自己停
logread -e campusnet             # 看 procd 侧日志
tail -f /var/log/campusnet.log   # 看脚本自己的日志
```

> iStoreOS 的 LuCI 里如果启用了「服务 → 校园网认证」之类的插件，注意别和本脚本冲突（两个程序同时抢认证会让 rcn 互相失效）。

---

## 三、它做了什么（协议说明）

这套门户是 Dr.COM ePortal，登录是两步，**关键在第一步的一次性令牌 `rcn`**：

1. `GET  /eportal/portal/page/loadConfig?program_index=`
   → 返回 JSON，里面有 `rcn`（会话令牌）和 `login_method`
2. `POST /eportal/portal/login?<参数>`
   → 参数：`login_method`、`user_account`、`user_password`、`wlan_user_ip`、
     `wlan_user_mac`、`wlan_ac_ip`、`wlan_ac_name`、`jsVersion`、`terminal_type`、
     `lang`、`is_page`、`is_page_new`、`rcn`

**不带 `rcn` 或令牌过期**，服务器一律返回 `当前页面已超时,请重新刷新页面`——
看着像网络故障，其实是令牌失效。所以脚本每次登录前都现场取新令牌。

成功判定：响应里出现 `"result":1` / `"result":"ok"` / `"ret_code":2`。
脚本还会再用 `baidu.com` 等探针复核一次"外网是不是真的通了"。

---

## 四、排错

**1）`curl: not found`**
```sh
opkg update && opkg install curl
```
（如果装不上，把脚本里的 `curl` 调用临时换成 `wget` 也能跑，但功能受限。）

**2）WAN 口一直拿不到 IP**
iStoreOS 里检查 WAN 口是不是 DHCP 客户端模式：
```sh
uci show network.wan
```
校园网通常要求 **DHCP**，不是 PPPoE。如果学校要求 PPPoE，那就不该用这套 Portal 认证方案。

**3）登录一直失败但密码没错**
先确认你**没有同时用电脑连校园 WiFi 并被认证**——同一账号两处在线会互相顶掉。
建议：路由器认证期间，电脑不要直连校园 WiFi（或者直连但不要登录门户）。

**4）想看详细过程**
把 `config.sh` 里 `DEBUG="1"`，然后 `sh campusnet.sh login`，会打印服务器原始响应。

**5）改完配置生效**
```sh
/etc/init.d/campusnet restart
```

---

## 五、为什么这个方案会被发现（重要）

Dr.COM 的 APG 防代理网关是**专门为识别路由器/NAT 共享设计的**，常见手段：

| 手段 | 说明 |
| --- | --- |
| **TTL 分析** | 手机、Windows、Mac 经过 NAT 后 IP TTL 不一样，一眼看出后面挂了多个系统 |
| **并发连接 / 流量特征** | 单账号突然出现几十上百个并发会话、多种 User-Agent、多个系统更新源 |
| **在线会话审计** | 后台能看到一个 IP 后面有多少终端（学校这次就是这么查到你的） |
| **DNS / 协议指纹** | 多设备的 DNS 查询模式和协议栈特征不一致 |

所以现实预期是：**能用，但会周期性地被封**。每次封禁是"到次日凌晨 3:00"，
期间你和所有共享设备一起断网。

**更稳妥的替代方向**（建议同时去做）：

1. 问学校网络中心：**一个账号能否登记多台设备**（很多学校允许，只是要备案 MAC）；
2. 问宿舍是否有**独立有线口**（部分宿舍一个床位一个口，各自认证）；
3. 移动设备走校园 WiFi 单独认证（手机 + 电脑各连各的），比路由器 NAT 安全得多；
4. 如果学校明确禁止共享，最省事的做法是**每台设备各自跑本仓库的 Windows 版自动登录**，
   避开"一台路由器代表多设备"的特征。

---

## 六、降特征规则（可选，不能保证不被发现）

`campusnet-hide.sh` 用 nftables 做两件事，**减少**"同一 IP 后面挂多台异构设备"的外部特征：

| 手段 | 作用 | 真实效果 |
| --- | --- | --- |
| **统一 TTL 为 64** | 抹掉 Windows(128) / 手机(64) 的初始 TTL 差异 | ✅ 有效，且**路由器本就会递减 TTL**，等于把它拉回出厂值 |
| **收敛 MSS 到 1400** | 削弱各系统 TCP 选项/MSS 差异 | ✅ 有一定效果 |
| **限制 DNS 只走路由器** | 减少多设备各自解析的特征 | ✅ 有辅助效果 |

```sh
sh /etc/campusnet/campusnet-hide.sh apply   # 应用
sh /etc/campusnet/campusnet-hide.sh show    # 查看
sh /etc/campusnet/campusnet-hide.sh clear   # 撤销(网络异常时用这个救急)
```

开机自动应用：在 `campusnet-init` 的 `start_service()` 里加一行
`sh /etc/campusnet/campusnet-hide.sh apply >/dev/null 2>&1`。

### 为什么"插件式规避"只能降低概率

必须清楚这些手段**治不了**的检测面：

| 检测面 | 能不能被 nftables/插件解决 |
| --- | --- |
| IP TTL 差异 | ✅ 能（统一即可） |
| MSS / TCP 选项组合 | ✅ 能（收敛即可，但会略微降低性能） |
| **TLS 指纹（JA3/JA4、HTTP/2 设置帧）** | ❌ **不能**。这是"同一用户代理连续性"问题，属应用层，nftables 改不到 |
| **并发连接数 / 流量形态** | ⚠️ 只能限流缓解，多设备同时刷视频/游戏必然像多设备 |
| **设备种类与版本** | ❌ 不能，除非每台设备都改 UA（Android 系统级做不到） |
| **认证侧审计** | ❌ 不能。校园网能看到一个账号的在线会话、绑定 MAC/IP 的关联 |
| **行为/流量规模** | ❌ 不能。一个账号突然跑 10 台设备的流量，统计上一眼可见 |

结论：**能压低概率，不能隐身。** 而且历史上大量封禁其实来自最朴素的方式——
网管在交换机上看到某个寝室口挂了台路由器。这一点任何插件都防不住。

> 如果学校明确禁止共享，最稳的路仍然是把精力放在
> **"一个账号登记多台设备"** 或 **"每台设备各自认证"** 上（见上一节）。

### 旧版固件（fw3 / iptables）的等价写法

如果 `nft` 报错或你的 iStoreOS 用的是 fw3：

```sh
iptables -t mangle -A FORWARD -i br-lan -o wan -p tcp --tcp-flags SYN,RST SYN \
    -j TCPMSS --set-mss 1400
iptables -t mangle -A FORWARD -i br-lan -o wan -j TTL --ttl-set 64
```

需要 `kmod-ipt-ttl` 与 `iptables-mod-tcpMSS`（`opkg install`）。

---

## 七、卸载

```sh
/etc/init.d/campusnet stop
/etc/init.d/campusnet disable
sh /etc/campusnet/campusnet-hide.sh clear
rm -rf /etc/campusnet /etc/init.d/campusnet /var/log/campusnet.log
```
