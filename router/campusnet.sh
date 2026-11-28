#!/bin/sh
# ============================================================================
#  campusnet.sh  —  校园网自动登录 (Dr.COM ePortal / 10.10.31.5)
#  适用: iStoreOS / OpenWrt (BusyBox ash)
#
#  功能: WAN 口接校园网有线口, 由路由器自己完成 Portal 认证;
#        掉线 / 重启 / 换口后自动重新登录.
#
#  用法:
#    sh /etc/campusnet/campusnet.sh login     # 立即登录一次
#    sh /etc/campusnet/campusnet.sh status    # 查看状态
#    sh /etc/campusnet/campusnet.sh monitor   # 前台常驻监控(调试用)
#    sh /etc/campusnet/campusnet.sh start     # 后台启动监控
#    sh /etc/campusnet/campusnet.sh stop      # 停止监控
#
#  依赖: curl (iStoreOS 一般自带; 缺了运行 opkg update && opkg install curl)
# ============================================================================

CONF=/etc/campusnet/config.sh
PIDFILE=/var/run/campusnet.pid
LOGFILE=/var/log/campusnet.log
[ -f "$CONF" ] && . "$CONF"

# ---- 默认配置(可被 config.sh 覆盖) ----
: "${PORTAL:=10.10.31.5}"
: "${HTTP_PORT:=801}"
: "${USER_ACCOUNT:=}"
: "${USER_PASSWORD:=}"
: "${USER_SUFFIX=-}"
: "${JS_VERSION:=4.1.3}"
: "${TERMINAL_TYPE:=1}"
: "${WAN_IF:=wan}"
: "${CHECK_INTERVAL:=30}"
# 每次登录最多重试次数. 注意: do_login 内重试 + 监控 30s 轮询,
# RETRY=3 时失败态下约每 40 秒发 6 个请求, 可能触发门户限流.
: "${RETRY:=1}"
: "${TIMEOUT:=8}"
: "${WAKE_AFTER_LOGIN:=8}"
: "${DEBUG:=0}"

log() {
    _t=$(date '+%Y-%m-%d %H:%M:%S')
    printf '%s [%s] %s\n' "$_t" "$1" "$2"
    printf '%s [%s] %s\n' "$_t" "$1" "$2" >> "$LOGFILE" 2>/dev/null
    # 日志超过 512KB 就截断
    if [ -f "$LOGFILE" ]; then
        _sz=$(wc -c < "$LOGFILE" 2>/dev/null || echo 0)
        [ "$_sz" -gt 524288 ] 2>/dev/null && tail -n 500 "$LOGFILE" > "$LOGFILE.tmp" && mv "$LOGFILE.tmp" "$LOGFILE"
    fi
}
debug() { [ "$DEBUG" = "1" ] && log DEBUG "$1"; return 0; }

have_curl() { command -v curl >/dev/null 2>&1; }

# ---- 取 WAN 口 IP ----
get_local_ip() {
    _ip=$(ip -4 addr show "$WAN_IF" 2>/dev/null | awk '/inet /{print $2}' | cut -d/ -f1 | head -n1)
    [ -n "$_ip" ] && { echo "$_ip"; return 0; }
    # 回退: 默认路由的源地址
    _ip=$(ip route get 1.1.1.1 2>/dev/null | awk '{for(i=1;i<=NF;i++) if($i=="src"){print $(i+1); exit}}')
    [ -n "$_ip" ] && { echo "$_ip"; return 0; }
    # 再回退: 从门户 socket 拿本端地址
    command -v ss >/dev/null 2>&1 && ss -n 2>/dev/null | grep "$PORTAL:$HTTP_PORT" | head -n1 | awk '{print $5}' | cut -d: -f1
}

# ---- 取 WAN 口 MAC ----
get_local_mac() {
    for _p in "/sys/class/net/$WAN_IF/address" "/sys/class/net/$WAN_IF/../address"; do
        if [ -r "$_p" ]; then
            _m=$(tr 'a-f' 'A-F' < "$_p" | tr -d ':\n ')
            [ ${#_m} -eq 12 ] && { echo "$_m"; return 0; }
        fi
    done
    if command -v ip >/dev/null 2>&1; then
        _m=$(ip link show "$WAN_IF" 2>/dev/null | awk '/link\/ether/{print $2; exit}' | tr 'a-f' 'A-F' | tr -d ':')
        [ ${#_m} -eq 12 ] && { echo "$_m"; return 0; }
    fi
    echo ""
}

# ---- IP 转十进制(门户接口需要) ----
ip_to_int() {
    _a=$(echo "$1" | cut -d. -f1); _b=$(echo "$1" | cut -d. -f2)
    _c=$(echo "$1" | cut -d. -f3); _d=$(echo "$1" | cut -d. -f4)
    [ -z "$_d" ] && { echo 0; return; }
    echo $(( _a * 16777216 + _b * 65536 + _c * 256 + _d ))
}

# ---- URL 编码 ----
urlencode() {
    printf '%s' "$1" | awk '
    BEGIN { for (i = 0; i < 256; i++) ord[sprintf("%c", i)] = i }
    {
        s = $0; out = ""
        for (i = 1; i <= length(s); i++) {
            c = substr(s, i, 1)
            n = ord[c]
            if (c ~ /[A-Za-z0-9._~-]/) out = out c
            else if (n == "") out = out c
            else out = out sprintf("%%%02X", n)
        }
        printf "%s", out
    }'
}

# ---- jsonp -> 取字段值(粗略但够用) ----
jsonp_field() {
    _key="$1"
    sed -e "s/.*\"$_key\"[[:space:]]*:[[:space:]]*\"\([^\"]*\)\".*/\1/" | head -n1
}

# ---- 门户是否可达 ----
portal_reachable() {
    if have_curl; then
        _r=$(curl -s -o /dev/null -w '%{http_code}' --max-time "$TIMEOUT" \
             "http://$PORTAL:$HTTP_PORT/eportal/portal/page/loadConfig?program_index=" 2>/dev/null)
        [ "$_r" = "200" ] && return 0
    else
        wget -q -O /dev/null -T "$TIMEOUT" \
             "http://$PORTAL:$HTTP_PORT/eportal/portal/page/loadConfig?program_index=" 2>/dev/null && return 0
    fi
    return 1
}

# ---- 取会话令牌 rcn ----
# 门户偶发会返回空响应或 HTML 错误页("系统发生错误"), 所以这里做多次重试.
get_rcn() {
    _i=1
    while [ "$_i" -le 3 ]; do
        _body=$(curl -s --max-time "$TIMEOUT" \
            "http://$PORTAL:$HTTP_PORT/eportal/portal/page/loadConfig?program_index=" 2>/dev/null)
        if [ -n "$_body" ]; then
            _rcn=$(printf '%s' "$_body" | sed -e 's/.*"rcn"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/' | head -n1)
            case "$_rcn" in
                ""|*rcn*|*DOCTYPE*|*html*) : ;;      # 拿到错误页/空值, 重试
                *)
                    _lm=$(printf '%s' "$_body" | sed -e 's/.*"login_method"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/' | head -n1)
                    case "$_lm" in
                        ""|*login_method*) _lm=1 ;;
                    esac
                    echo "$_rcn $_lm"
                    return 0
                    ;;
            esac
        fi
        debug "取 rcn 失败(第 $_i 次), 响应前 60 字: $(printf '%s' "$_body" | head -c 60)"
        _i=$((_i + 1))
        sleep 2
    done
    return 1
}

# ---- 外网是否真的通(判断是否已认证) ----
# 只认 204: 未认证时门户会劫持任意 http 请求并返回 200/302,
# 若把 200 当在线, 会在"其实没认证"的状态下永远判在线、再也不登录.
is_online() {
    _code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 6 \
        "http://connect.rom.miui.com/generate_204" 2>/dev/null)
    [ "$_code" = "204" ]
}

# ---- 策略封禁检测 ----
# 学校策略拦截时返回里带 tips (实名上网管控/路由器共享).
# 学校固定"封禁至次日凌晨 3:00", 所以冷静期直接跳到次日 03:05;
# 固定 6 小时的写法会因"到期即重试→又撞→再推 6 小时"把恢复时间一路推后.
BAN_FILE=/var/run/campusnet.banned
ban_active() {
    [ -f "$BAN_FILE" ] || return 1
    _until=$(cat "$BAN_FILE" 2>/dev/null)
    [ -n "$_until" ] && [ "$(date +%s)" -lt "$_until" ]
}
set_ban() {
    _now=$(date +%s)
    _tomorrow=$(date -d "@$((_now + 86400))" +%Y-%m-%d 2>/dev/null)
    _until=$(date -d "$_tomorrow 03:05:00" +%s 2>/dev/null)
    if [ -n "$_until" ] && [ "$_until" -gt "$_now" ]; then
        echo "$_until" > "$BAN_FILE"
    else
        echo $(( _now + 21600 )) > "$BAN_FILE"
    fi
}
clear_ban() {
    rm -f "$BAN_FILE"
}

# ---- 拼最终账号 ----
full_account() {
    case "$USER_ACCOUNT" in
        *@*) echo "$USER_ACCOUNT" ;;
        *)   echo "$USER_ACCOUNT$USER_SUFFIX" ;;
    esac
}

# ---- 登录 ----
do_login() {
    _ip=$(get_local_ip)
    if [ -z "$_ip" ]; then
        log WARN "拿不到 WAN 口 IP, 可能没插网线或没拿到 DHCP"
        return 1
    fi
    _mac=$(get_local_mac)
    [ -z "$_mac" ] && _mac="000000000000"
    _acct=$(full_account)

    _try=1
    while [ "$_try" -le "$RETRY" ]; do
        _pair=$(get_rcn)
        if [ -z "$_pair" ]; then
            log WARN "取 rcn 会话令牌失败(第 $_try 次)"
            _try=$((_try + 1)); sleep 3; continue
        fi
        _rcn=$(echo "$_pair" | awk '{print $1}')
        _lm=$(echo "$_pair" | awk '{print $2}')
        [ -z "$_lm" ] && _lm=1

        _q="login_method=$_lm"
        _q="$_q&user_account=$(urlencode "$_acct")"
        _q="$_q&user_password=$(urlencode "$USER_PASSWORD")"
        _q="$_q&wlan_user_ip=$_ip"
        _q="$_q&wlan_user_ipv6="
        _q="$_q&wlan_user_mac=$_mac"
        _q="$_q&wlan_ac_ip=&wlan_ac_name="
        _q="$_q&jsVersion=$JS_VERSION"
        _q="$_q&terminal_type=$TERMINAL_TYPE"
        _q="$_q&lang=zh-cn&is_page=1&is_page_new=1234"
        _q="$_q&rcn=$_rcn"

        log INFO "登录尝试 $_try/$RETRY : 账号=$_acct IP=$_ip MAC=$_mac"
        # 门户 2026-11 升级: 登录接口只接受 GET. POST 一律返回
        # {"result":0,"msg":"当前页面已超时,请重新刷新页面","ret_code":"1"}
        # 曾误判为"令牌失效", 实为方法不对.
        _resp=$(curl -s --max-time "$TIMEOUT" \
            -A "Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/131.0.0.0 Safari/537.36" \
            -H "Referer: http://$PORTAL/a70.htm" \
            "http://$PORTAL:$HTTP_PORT/eportal/portal/login?$_q" 2>/dev/null)
        debug "响应: $_resp"

        # 空响应 / HTML 错误页: 门户偶发拒答, 属于可重试情况
        case "$_resp" in
            "")           log WARN "门户返回空响应(偶发), 重试"; _try=$((_try + 1)); sleep $((_try * 4)); continue ;;
            *DOCTYPE*|*<html*)
                log WARN "门户返回错误页(偶发), 重试"
                _try=$((_try + 1)); sleep $((_try * 4)); continue
                ;;
        esac

        case "$_resp" in
            *'"result":1'*|*'"result":"ok"'*|*'"ret_code":2'*|*'"ret_code":"2"'*)
                log OK "登录成功: $(printf '%s' "$_resp" | jsonp_field msg)"
                clear_ban
                return 0
                ;;
        esac

        _msg=$(printf '%s' "$_resp" | jsonp_field msg)
        log WARN "登录被拒绝: $_msg"

        # 令牌失效 / 门户自我保护: 门户在同一来源被频繁请求时会整段返回这个,
        # 必须重新取 rcn 并退避重试(不能死循环猛打, 否则越打越不通)
        case "$_msg" in
            *已超时*|*超时*)
                _try=$((_try + 1))
                _wait=$((_try * 5))
                log WARN "会话令牌失效或被门户限流, ${_wait} 秒后重取令牌重试 (第 $_try 次)"
                sleep "$_wait"
                continue
                ;;
        esac

        # 策略拦截(路由器/共享 违规封禁) —— 重试无用, 直接退出并跳到次日 03:05
        case "$_resp" in
            *tips*|*策略*)
                set_ban
                log ERROR "账号被校园网策略拦截(判定路由器/共享), 已进入冷静期, 次日 03:05 后再试。"
                log ERROR "原文: $(printf '%s' "$_resp" | sed -e 's/.*"msg":"\([^"]*\)".*/\1/' | head -n1)"
                return 1
                ;;
        esac
        # 密码/账号错误 —— 重试无用
        case "$_msg" in
            *无效*|*不正确*|*密码*|*账号*)
                log ERROR "账号或密码不正确, 请检查 config.sh 的 USER_ACCOUNT / USER_PASSWORD / USER_SUFFIX"
                return 1
                ;;
        esac
        _try=$((_try + 1))
        sleep $((_try * 3))
    done

    log ERROR "登录失败(已尝试 $RETRY 次)"
    return 1
}

# ---- 状态 ----
do_status() {
    echo "────────── 校园网状态 ──────────"
    echo "门户           : http://$PORTAL:$HTTP_PORT"
    echo "WAN 接口       : $WAN_IF"
    echo "WAN IP         : $(get_local_ip)"
    echo "WAN MAC        : $(get_local_mac)"
    echo "账号           : $(full_account)"
    if portal_reachable; then echo "门户可达       : 是"; else echo "门户可达       : 否"; fi
    if is_online; then echo "外网(已认证)   : 是"; else echo "外网(已认证)   : 否"; fi
    _pair=$(get_rcn)
    if [ -n "$_pair" ]; then echo "会话令牌 rcn   : $(echo "$_pair" | awk '{print $1}')"; else echo "会话令牌 rcn   : 获取失败"; fi
    if [ -f "$PIDFILE" ] && kill -0 "$(cat "$PIDFILE" 2>/dev/null)" 2>/dev/null; then
        echo "后台监控       : 运行中 (PID $(cat "$PIDFILE"))"
    else
        echo "后台监控       : 未运行"
    fi
    echo "退出码说明     : 0=成功 1=失败"
    echo "────────────────────────────────"
}

# ---- 监控循环 ----
do_monitor() {
    log OK "──────── 校园网监控启动 (间隔 ${CHECK_INTERVAL}s) ────────"
    _was=""
    while true; do
        # 封禁冷静期: 不探测、不登录, 只等时间过去
        if ban_active; then
            _left=$(( $(cat "$BAN_FILE") - $(date +%s) ))
            log WARN "策略封禁冷静期中, 剩余 $((_left / 60)) 分钟, 跳过登录"
            sleep 300
            continue
        fi
        if is_online; then
            [ "$_was" != "up" ] && log OK "网络正常, 已认证在线。"
            _was="up"
        else
            [ "$_was" != "down" ] && log WARN "检测到未认证 / 掉线。"
            _was="down"
            if portal_reachable; then
                log INFO "正在自动登录..."
                if do_login; then
                    sleep "$WAKE_AFTER_LOGIN"
                    if is_online; then
                        log OK "自动登录成功, 网络已恢复。"
                        _was="up"
                    else
                        log WARN "登录接口返回成功但外网未通, 稍后复查。"
                    fi
                fi
            else
                log WARN "外网不通且门户不可达(检查网线/WAN 是否拿到 IP), 继续等待。"
            fi
        fi
        sleep "$CHECK_INTERVAL"
    done
}

# ---- 后台启停 ----
do_start() {
    if [ -f "$PIDFILE" ] && kill -0 "$(cat "$PIDFILE" 2>/dev/null)" 2>/dev/null; then
        log WARN "监控已在运行 (PID $(cat "$PIDFILE"))"
        return 0
    fi
    # 先探一次, 能上就不必等
    if is_online; then log OK "当前已在线。"; fi
    nohup sh "$0" monitor >> "$LOGFILE" 2>&1 &
    echo $! > "$PIDFILE"
    log OK "监控已后台启动 (PID $(cat "$PIDFILE"))"
}

do_stop() {
    if [ -f "$PIDFILE" ]; then
        _p=$(cat "$PIDFILE" 2>/dev/null)
        [ -n "$_p" ] && kill "$_p" 2>/dev/null && log OK "已停止监控 (PID $_p)"
        rm -f "$PIDFILE"
    else
        log WARN "没有找到 PID 文件, 未在运行?"
    fi
    # 兜底: 杀掉残留进程 (BusyBox 可能没有 pgrep, 用 ps+grep 代替)
    if command -v pgrep >/dev/null 2>&1; then
        for _p in $(pgrep -f "campusnet.sh monitor" 2>/dev/null); do kill "$_p" 2>/dev/null; done
    else
        for _p in $(ps 2>/dev/null | grep "campusnet.sh monitor" | grep -v grep | awk '{print $1}'); do
            kill "$_p" 2>/dev/null
        done
    fi
}

# ---- 环境自检(装完先跑这个) ----
do_selftest() {
    echo "════════════ 环境自检 ════════════"
    _ok=0

    echo "[1/6] shell 与依赖"
    echo "      脚本       : $0"
    if have_curl; then
        echo "      curl       : $(curl --version 2>/dev/null | head -n1)"
    else
        echo "      curl       : 缺失!  请执行: opkg update && opkg install curl"
        _ok=1
    fi
    command -v awk >/dev/null 2>&1 && echo "      awk        : 有" || { echo "      awk        : 缺失!"; _ok=1; }
    command -v sed >/dev/null 2>&1 && echo "      sed        : 有" || { echo "      sed        : 缺失!"; _ok=1; }

    echo "[2/6] 配置"
    if [ -z "$USER_ACCOUNT" ]; then
        echo "      ✗ USER_ACCOUNT 为空"; _ok=1
    else
        echo "      账号       : $USER_ACCOUNT   后缀: $USER_SUFFIX"
    fi
    case "$USER_PASSWORD" in
        ""|*填*|*你的密码*|*password*) echo "      ✗ USER_PASSWORD 还没填真实密码"; _ok=1 ;;
        *) echo "      密码       : 已填写(${#USER_PASSWORD} 位)" ;;
    esac

    echo "[3/6] WAN 接口"
    _lip=$(get_local_ip); _lmac=$(get_local_mac)
    if [ -n "$_lip" ]; then
        echo "      接口       : $WAN_IF"
        echo "      IP         : $_lip"
    else
        echo "      ✗ 从接口 $WAN_IF 拿不到 IP(检查 WAN_IF 是否填对 / 网线是否插好)"; _ok=1
    fi
    if [ -n "$_lmac" ]; then echo "      MAC        : $_lmac"; else echo "      ! MAC 取不到, 将用 000000000000"; fi

    echo "[4/6] 默认路由"
    ip route 2>/dev/null | grep '^default' || echo "      ✗ 没有默认路由"

    echo "[5/6] 认证门户 $PORTAL:$HTTP_PORT"
    if portal_reachable; then
        echo "      ✓ 门户可达"
        _pair=$(get_rcn)
        if [ -n "$_pair" ]; then
            echo "      ✓ 会话令牌 rcn = $(echo "$_pair" | awk '{print $1}')  login_method = $(echo "$_pair" | awk '{print $2}')"
        else
            echo "      ✗ 取 rcn 失败(门户返回内容异常)"; _ok=1
        fi
    else
        echo "      ✗ 门户不可达(当前不在校园网内?)"; _ok=1
    fi

    echo "[6/6] 外网连通(判断是否已认证)"
    if is_online; then echo "      ✓ 已认证, 能上外网"; else echo "      - 未认证(需要登录, 正常)"; fi

    echo "══════════════════════════════════"
    if [ "$_ok" = "0" ]; then
        echo "自检通过, 可以执行:  sh $0 login"
    else
        echo "自检发现问题, 请看上面带 ✗ 的行"
    fi
    echo "══════════════════════════════════"
    return "$_ok"
}

# ---- 语法自检: 用真实 shell 校验本脚本(bash -n / dash -n / sh -n) ----
check_syntax() {
    if sh -n "$0" 2>/dev/null; then
        return 0
    fi
    echo "⚠ 本脚本存在语法错误, 下面是 shell 的报错原文:"
    sh -n "$0"
    return 1
}

# ---- 入口 ----
# login / start / monitor 前先做一次语法自检, 有问题立刻暴露而不是静默失败
case "$1" in
    login|start|monitor)
        check_syntax || exit 1
        ;;
esac

case "$1" in
    login)    do_login; exit $? ;;
    status)   do_status ;;
    selftest) do_selftest ;;
    monitor)  do_monitor ;;
    start)    do_start ;;
    stop)     do_stop ;;
    restart)  do_stop; sleep 1; do_start ;;
    *)
        echo "用法: sh $0 {login|status|selftest|monitor|start|stop|restart}"
        exit 1
        ;;
esac
