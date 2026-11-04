#!/data/data/com.termux/files/usr/bin/bash
# ============================================================
#  campus-login.sh —— 校园网自动登录（Android / Termux，免 root）
#  轮询间隔: 300 秒（5 分钟），兼顾及时性与耗电
#
#  用法:
#    bash ~/campus-login.sh         后台常驻循环（正常使用）
#    bash ~/campus-login.sh once    只检查一次就退出（测试用）
#    pkill -f campus-login.sh       停止
#
#  日志: ~/campus-login.log
# ============================================================

PORTAL=10.10.31.5
PORTAL_PORT=801
IFACE=wlan0
INTERVAL=300          # 秒；越大越省电，越小登录越及时

# ── 账号（只改这两行）──
ACCT='20230000000@unicom'
PASS='在这里填你的密码'

LOG=~/campus-login.log
say(){ echo "[$(date '+%m-%d %H:%M:%S')] $*" | tee -a "$LOG"; }

# 日志超过 64KB 就只保留最后 500 行
trim_log(){
  [ -f "$LOG" ] || return 0
  [ "$(wc -c < "$LOG")" -gt 65536 ] 2>/dev/null && { tail -n 500 "$LOG" > "$LOG.tmp" && mv "$LOG.tmp" "$LOG"; }
  return 0
}

# 账号/密码里的 @ 等字符必须 URL 编码
urlenc(){
  printf '%s' "$1" | awk 'BEGIN{for(i=0;i<256;i++)o[sprintf("%c",i)]=i}
  {s=$0;r="";for(i=1;i<=length(s);i++){c=substr(s,i,1);n=o[c]
   if(c~/[A-Za-z0-9._~-]/)r=r c;else if(n=="")r=r c;else r=r sprintf("%%%02X",n)}
   printf "%s",r}'
}

get_ip(){  /system/bin/ip -4 addr show $IFACE 2>/dev/null | awk '/inet /{print $2}' | cut -d/ -f1; }
get_mac(){ /system/bin/ip link show $IFACE 2>/dev/null | awk '/link\/ether/{print toupper($2)}' | tr -d ':'; }

# 门户是否可达 —— 判断"是不是连在校园网 WiFi 上"
portal_up(){
  [ "$(curl -s -o /dev/null -w '%{http_code}' -m 3 \
       "http://$PORTAL:$PORTAL_PORT/eportal/portal/page/loadConfig?program_index=" 2>/dev/null)" = "200" ]
}

# 是否已经能上外网（用 204 探测点，响应体极小）
online(){
  local ip c
  ip=$(get_ip); [ -z "$ip" ] && return 1
  for u in http://connect.rom.miui.com/generate_204 \
           http://www.msftconnecttest.com/connecttest.txt; do
    c=$(curl -s -o /dev/null -w '%{http_code}' -m 4 --interface "$ip" "$u" 2>/dev/null)
    { [ "$c" = "204" ] || [ "$c" = "200" ]; } && return 0
  done
  return 1
}

# 一次性令牌 rcn —— Dr.COM ePortal 的关键，过期就登录失败
get_rcn(){
  curl -s -m 5 "http://$PORTAL:$PORTAL_PORT/eportal/portal/page/loadConfig?program_index=" 2>/dev/null \
    | grep -o '"rcn":"[^"]*"' | head -1 | cut -d'"' -f4
}

login(){
  local ip mac rcn resp
  ip=$(get_ip);   [ -z "$ip" ]  && { say "SKIP  wlan0 没有 IP"; return 1; }
  mac=$(get_mac); [ -z "$mac" ] && { say "SKIP  取不到 MAC"; return 1; }
  rcn=$(get_rcn); [ -z "$rcn" ] && { say "FAIL  取不到 rcn（门户异常或不在校园网）"; return 1; }

  resp=$(curl -s -m 10 -X POST \
    -A "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36" \
    -H "Referer: http://$PORTAL/a70.htm" \
    "http://$PORTAL:$PORTAL_PORT/eportal/portal/login?login_method=1&user_account=$(urlenc "$ACCT")&user_password=$(urlenc "$PASS")&wlan_user_ip=$ip&wlan_user_ipv6=&wlan_user_mac=$mac&wlan_ac_ip=&wlan_ac_name=&jsVersion=4.1.3&terminal_type=2&lang=zh-cn&is_page=1&is_page_new=1234&rcn=$rcn" 2>/dev/null)

  case "$resp" in
    *'"result":1'*|*'"ret_code":2'*|*'"ret_code":"2"'*)
      say "OK    登录成功 ip=$ip"; return 0 ;;
    *tips*)
      say "BLOCK 被策略拦截: $resp"; return 1 ;;
    *)
      say "FAIL  被拒绝: $resp"; return 1 ;;
  esac
}

# 检查一轮：在线返回 0，未在线返回 1
cycle(){
  if online; then
    return 0
  fi
  if portal_up; then
    say "INFO  未认证，尝试登录..."
    login
    sleep 5
    if online; then say "OK    网络已恢复"; return 0; fi
    say "WARN  登录后仍不通"
    return 1
  fi
  return 1
}

# ── 单次模式（测试用）──
if [ "$1" = "once" ]; then
  if online; then echo "当前已在线，无需登录"; exit 0; fi
  if portal_up; then echo "未认证，开始登录..."; login; exit $?; fi
  echo "门户不可达（不在校园网 WiFi？）"; exit 2
fi

# ── 常驻循环 ──
say "=== 启动 (间隔 ${INTERVAL}s, 接口 ${IFACE}) ==="
while :; do
  cycle
  trim_log
  sleep "$INTERVAL"
done
