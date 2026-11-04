#!/bin/sh
# ============================================================================
#  campusnet-hide.sh  ——  降特征 nftables 规则 (可选)
#
#  作用: 收敛 MSS / 统一 TTL, 减少"同一 IP 后面挂多台异构设备"的外部特征。
#
#  ⚠️ 重要: 这只能降低被判定为"路由器共享"的概率, 不能保证不被发现。
#     学校若明确禁止共享, 请优先去问网络中心能否登记多设备。
#
#  用法:
#    sh campusnet-hide.sh apply     # 应用规则
#    sh campusnet-hide.sh show      # 查看当前规则
#    sh campusnet-hide.sh clear     # 撤销规则(网络异常时用这个救急!)
#
#  前提: iStoreOS 用 fw4(nftables)。若用旧版 iptables/fw3, 见 README 里的 iptables 版。
# ============================================================================

TABLE=campusnet
CHAIN=hide
LAN_IF="${LAN_IF:-br-lan}"
WAN_IF="${WAN_IF:-wan}"
CLAMP_MTU="${CLAMP_MTU:-1400}"
UNIFY_TTL="${UNIFY_TTL:-64}"

apply_rules() {
    # 幂等: 先清掉旧的
    nft delete table inet "$TABLE" 2>/dev/null

    nft -f - <<EOF
table inet $TABLE {
    chain $CHAIN {
        type filter hook forward priority -5; policy accept;

        # 只处理 LAN -> WAN 的转发, 不影响路由器自身流量
        iifname "$LAN_IF" oifname "$WAN_IF" tcp flags syn \
            tcp option maxseg size set $CLAMP_MTU

        # 统一 TTL, 抹掉各终端初始 TTL 的差异(Windows 128 / 手机 64 等)
        iifname "$LAN_IF" oifname "$WAN_IF" ip ttl set $UNIFY_TTL
    }
}
EOF

    if [ $? -eq 0 ]; then
        echo "✓ 已应用降特征规则 (MSS=$CLAMP_MTU, TTL=$UNIFY_TTL)"
        echo "  撤销: sh $0 clear"
    else
        echo "✗ 应用失败。可能内核/nft 版本不支持, 或不是 fw4。"
        echo "  尝试: opkg update && opkg install kmod-nft-core nftables-json"
        exit 1
    fi
}

show_rules() {
    echo "--- 当前规则 ---"
    nft list table inet "$TABLE" 2>/dev/null || echo "(没有规则)"
    echo "--- 系统现有 TTL/MSS 相关规则(仅供参考) ---"
    nft list ruleset 2>/dev/null | grep -iE 'ttl|maxseg' | head -20
}

clear_rules() {
    if nft delete table inet "$TABLE" 2>/dev/null; then
        echo "✓ 已撤销降特征规则"
    else
        echo "没有找到规则, 无需撤销"
    fi
}

case "$1" in
    apply) apply_rules ;;
    show)  show_rules ;;
    clear) clear_rules ;;
    *)
        echo "用法: sh $0 {apply|show|clear}"
        exit 1
        ;;
esac
