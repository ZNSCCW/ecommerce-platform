package com.ecommerce.order.domain;

import java.util.Map;
import java.util.Set;

/**
 * 订单状态机：把"允许哪些状态流转"从 if/else 里抽出来，便于单测和统一报错。
 *
 * <pre>
 * 待支付(0) ──支付──→ 已支付(1) ──发货──→ 已发货(2) ──完成──→ 已完成(3)
 *    └────取消──→ 已取消(4)
 * </pre>
 */
public final class OrderStateMachine {

    public static final int PENDING = 0;
    public static final int PAID = 1;
    public static final int SHIPPED = 2;
    public static final int COMPLETED = 3;
    public static final int CANCELED = 4;
    public static final int REFUNDED = 5;

    private static final Map<Integer, Set<Integer>> TRANSITIONS = Map.of(
            PENDING, Set.of(PAID, CANCELED),
            PAID, Set.of(SHIPPED, REFUNDED),
            SHIPPED, Set.of(COMPLETED)
    );

    private static final Map<Integer, String> DESCRIPTIONS = Map.of(
            PENDING, "待支付",
            PAID, "已支付",
            SHIPPED, "已发货",
            COMPLETED, "已完成",
            CANCELED, "已取消",
            REFUNDED, "已退款"
    );

    private OrderStateMachine() {
    }

    /** 是否允许从 from 流转到 to；未知状态一律拒绝 */
    public static boolean canTransit(Integer from, Integer to) {
        if (from == null || to == null) {
            return false;
        }
        return TRANSITIONS.getOrDefault(from, Set.of()).contains(to);
    }

    public static String describe(Integer status) {
        return DESCRIPTIONS.getOrDefault(status, "未知");
    }
}
