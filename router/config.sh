# ============================================================================
#  campusnet 配置  ——  部署位置: /etc/campusnet/config.sh
#  已填好（账号 20230000000 / 后缀 @unicom 均已用真实门户验证正确）
#  部署后收紧权限：chmod 600 /etc/campusnet/config.sh
# ============================================================================

# 学号 / 工号（不带 @ 后缀）
USER_ACCOUNT="20230000000"

# 校园网密码
USER_PASSWORD="YOUR_PASSWORD"

# 运营商后缀 —— 已用真实门户逐项验证：
#   @unicom → 走到"策略检查"（正确）
#   @dx / @lt / @cmcc / 不带后缀 → 全部被 AC 拒绝
USER_SUFFIX="@unicom"

# 认证门户（校园网网关）
PORTAL="10.10.31.5"
HTTP_PORT="801"

# WAN 接口名 —— 必须填对！确认命令：
#     ip route | grep default
# 看 "dev" 后面是什么就填什么（可能是 wan / eth1 / eth0.2 等）
WAN_IF="wan"

# 检查间隔(秒)
CHECK_INTERVAL="30"

# 登录失败重试次数 / 单次请求超时(秒)
RETRY="3"
TIMEOUT="8"

# 登录成功后等待多少秒再复测外网
WAKE_AFTER_LOGIN="8"

# 调试日志 1=开 0=关（排错时打开）
DEBUG="0"
