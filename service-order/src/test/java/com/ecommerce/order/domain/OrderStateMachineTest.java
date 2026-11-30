package com.ecommerce.order.domain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 订单状态机单测：只覆盖「允许/拒绝哪些流转」与状态文案，不依赖 Spring 容器。
 */
@DisplayName("OrderStateMachine 订单状态机")
class OrderStateMachineTest {

    @Test
    @DisplayName("待支付(0) → 已支付(1)：允许")
    void pendingCanTransitToPaid() {
        assertThat(OrderStateMachine.canTransit(OrderStateMachine.PENDING, OrderStateMachine.PAID))
                .isTrue();
    }

    @Test
    @DisplayName("待支付(0) → 已取消(4)：允许")
    void pendingCanTransitToCanceled() {
        assertThat(OrderStateMachine.canTransit(OrderStateMachine.PENDING, OrderStateMachine.CANCELED))
                .isTrue();
    }

    @Test
    @DisplayName("已支付(1) → 已发货(2)：允许")
    void paidCanTransitToShipped() {
        assertThat(OrderStateMachine.canTransit(OrderStateMachine.PAID, OrderStateMachine.SHIPPED))
                .isTrue();
    }

    @Test
    @DisplayName("已发货(2) → 已完成(3)：允许")
    void shippedCanTransitToCompleted() {
        assertThat(OrderStateMachine.canTransit(OrderStateMachine.SHIPPED, OrderStateMachine.COMPLETED))
                .isTrue();
    }

    @Test
    @DisplayName("已取消(4) → 已支付(1)：拒绝，避免取消后又被支付")
    void canceledCannotTransitToPaid() {
        assertThat(OrderStateMachine.canTransit(OrderStateMachine.CANCELED, OrderStateMachine.PAID))
                .isFalse();
    }

    @Test
    @DisplayName("已完成(3) → 待支付(0)：拒绝，已完成不可回退")
    void completedCannotTransitToPending() {
        assertThat(OrderStateMachine.canTransit(OrderStateMachine.COMPLETED, OrderStateMachine.PENDING))
                .isFalse();
    }

    @Test
    @DisplayName("null 入参：from/to 任一为 null 或全为 null 都拒绝")
    void nullArgumentsAreRejected() {
        assertThat(OrderStateMachine.canTransit(null, OrderStateMachine.PAID)).isFalse();
        assertThat(OrderStateMachine.canTransit(OrderStateMachine.PENDING, null)).isFalse();
        assertThat(OrderStateMachine.canTransit(null, null)).isFalse();
    }

    @ParameterizedTest(name = "describe({0}) = {1}")
    @CsvSource({
            "0, 待支付",
            "1, 已支付",
            "2, 已发货",
            "3, 已完成",
            "4, 已取消"
    })
    @DisplayName("describe：五个状态返回对应中文文案")
    void describeReturnsDescriptionForEveryStatus(int status, String expected) {
        assertThat(OrderStateMachine.describe(status)).isEqualTo(expected);
    }

    @Test
    @DisplayName("describe：未知状态返回「未知」")
    void describeReturnsUnknownForUnexpectedStatus() {
        assertThat(OrderStateMachine.describe(99)).isEqualTo("未知");
    }
}
