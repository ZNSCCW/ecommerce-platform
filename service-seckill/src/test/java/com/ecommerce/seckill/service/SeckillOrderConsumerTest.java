package com.ecommerce.seckill.service;

import com.ecommerce.common.Result;
import com.ecommerce.seckill.entity.SeckillOrder;
import com.ecommerce.seckill.feign.ProductFeignClient;
import com.ecommerce.seckill.mapper.SeckillOrderMapper;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.messaging.Message;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link SeckillOrderConsumer} 单元测试（纯 Mockito，不加载 Spring、不连 MySQL/Redis/Feign/RocketMQ）。
 *
 * <p>覆盖消费秒杀消息的五种结果：首次建单并扣库存、重复消费跳过、库存不足取消、
 * Feign 异常抛出等待重试、非法消息丢弃。重点验证「先落单再扣库存」时
 * {@code stock_deducted} 标记与延迟取消消息的发送时机。
 */
@ExtendWith(MockitoExtension.class)
class SeckillOrderConsumerTest {

    private static final String MESSAGE = "100:1001:9001:9.90";
    private static final Long ACTIVITY_ID = 100L;
    private static final Long SKU_ID = 1001L;
    private static final Long USER_ID = 9001L;
    private static final Long ORDER_ID = 100L;
    private static final String ORDER_NO = "S100";
    private static final String CANCEL_TOPIC = "seckill-cancel-topic";
    /** 与 SeckillOrderConsumer.DELAY_LEVEL_30MIN 一致 */
    private static final int DELAY_LEVEL_30MIN = 16;

    /** 构造参数顺序：orderMapper, productFeignClient, seckillOrderService, rocketMQTemplate */
    @Mock
    private SeckillOrderMapper orderMapper;

    @Mock
    private ProductFeignClient productFeignClient;

    @Mock
    private SeckillOrderService seckillOrderService;

    @Mock
    private RocketMQTemplate rocketMQTemplate;

    @InjectMocks
    private SeckillOrderConsumer consumer;

    // ==================== 首次消息：建单 + 扣库存 + 延迟取消消息 ====================

    @Test
    void shouldCreateOrderDeductStockAndScheduleCancelWhenFirstSeen() {
        when(orderMapper.findByUserActivityAndSku(USER_ID, ACTIVITY_ID, SKU_ID)).thenReturn(null);
        when(orderMapper.insert(any(SeckillOrder.class))).thenAnswer(invocation -> {
            SeckillOrder inserted = invocation.getArgument(0);
            inserted.setId(ORDER_ID);
            inserted.setOrderNo(ORDER_NO);
            return 1;
        });
        when(productFeignClient.deductStock(SKU_ID, 1, ORDER_NO)).thenReturn(Result.success(true));
        when(orderMapper.markStockDeducted(ORDER_ID)).thenReturn(1);

        consumer.onMessage(MESSAGE);

        ArgumentCaptor<SeckillOrder> insertedCaptor = ArgumentCaptor.forClass(SeckillOrder.class);
        verify(orderMapper).insert(insertedCaptor.capture());
        SeckillOrder order = insertedCaptor.getValue();
        assertThat(order.getOrderNo()).isEqualTo(ORDER_NO);
        assertThat(order.getUserId()).isEqualTo(USER_ID);
        assertThat(order.getActivityId()).isEqualTo(ACTIVITY_ID);
        assertThat(order.getSkuId()).isEqualTo(SKU_ID);
        assertThat(order.getSeckillPrice()).isEqualByComparingTo("9.90");
        assertThat(order.getQuantity()).isEqualTo(1);
        // 先落 pending、未扣库存的单，后续重试据此判断是否已处理
        assertThat(order.getStatus()).isEqualTo(SeckillOrder.PENDING);
        assertThat(order.getStockDeducted()).isZero();
        assertThat(order.getExpireTime()).isNotNull();

        // 传入 orderNo 幂等扣减真实库存，并标记 stock_deducted=1
        verify(productFeignClient).deductStock(SKU_ID, 1, ORDER_NO);
        verify(orderMapper).markStockDeducted(ORDER_ID);

        // 同时投递 30 分钟延迟取消消息，payload 为订单号
        ArgumentCaptor<Message> cancelMessage = ArgumentCaptor.forClass(Message.class);
        verify(rocketMQTemplate).syncSend(eq(CANCEL_TOPIC), cancelMessage.capture(),
                eq(3_000L), eq(DELAY_LEVEL_30MIN));
        assertThat(cancelMessage.getValue().getPayload()).isEqualTo(ORDER_NO);
        verify(seckillOrderService, never()).cancelAfterStockDeductFailed(anyString());
    }

    // ==================== 竞态保护：扣真库后订单已被取消 → 立即回补真库 ====================

    @Test
    void shouldRestoreRealStockWhenMarkStockDeductedReturnsZeroAfterOrderCanceled() {
        when(orderMapper.findByUserActivityAndSku(USER_ID, ACTIVITY_ID, SKU_ID))
                .thenReturn(order(ORDER_NO, 0));
        when(productFeignClient.deductStock(SKU_ID, 1, ORDER_NO)).thenReturn(Result.success(true));
        // 扣库存期间订单被对账/超时取消，markStockDeducted(AND status=0) 返回 0
        when(orderMapper.markStockDeducted(ORDER_ID)).thenReturn(0);
        SeckillOrder canceled = order(ORDER_NO, 0);
        canceled.setStatus(SeckillOrder.CANCELED);
        when(orderMapper.findByOrderNo(ORDER_NO)).thenReturn(canceled);

        consumer.onMessage(MESSAGE);

        // 必须立即反向回补真实库存（带 orderNo 幂等），且不得发延迟取消消息
        verify(productFeignClient).restoreStock(SKU_ID, 1, ORDER_NO);
        verifyNoInteractions(rocketMQTemplate);
    }

    @Test
    void shouldNotRestoreRealStockWhenMarkStockDeductedReturnsZeroBecauseAlreadyDeductedConcurrently() {
        when(orderMapper.findByUserActivityAndSku(USER_ID, ACTIVITY_ID, SKU_ID))
                .thenReturn(order(ORDER_NO, 0));
        when(productFeignClient.deductStock(SKU_ID, 1, ORDER_NO)).thenReturn(Result.success(true));
        when(orderMapper.markStockDeducted(ORDER_ID)).thenReturn(0);
        when(orderMapper.findByOrderNo(ORDER_NO)).thenReturn(order(ORDER_NO, 1));

        consumer.onMessage(MESSAGE);

        // 并发消费已成功标记 stock_deducted=1，绝不能误把有效订单的库存退回
        verify(productFeignClient, never()).restoreStock(anyLong(), any(), anyString());
        verifyNoInteractions(rocketMQTemplate);
    }

    // ==================== 多 SKU 粒度：同一用户同活动可抢不同 SKU ====================

    @Test
    void shouldSupportSameUserBuyingDifferentSkusInSameActivity() {
        Long sku2 = 1002L;
        String msgSku2 = ACTIVITY_ID + ":" + sku2 + ":" + USER_ID + ":19.90";
        when(orderMapper.findByUserActivityAndSku(USER_ID, ACTIVITY_ID, sku2)).thenReturn(null);
        when(orderMapper.insert(any(SeckillOrder.class))).thenAnswer(invocation -> {
            SeckillOrder inserted = invocation.getArgument(0);
            inserted.setId(102L);
            inserted.setOrderNo("S102");
            return 1;
        });
        when(productFeignClient.deductStock(sku2, 1, "S102")).thenReturn(Result.success(true));
        when(orderMapper.markStockDeducted(102L)).thenReturn(1);

        consumer.onMessage(msgSku2);

        verify(orderMapper).findByUserActivityAndSku(USER_ID, ACTIVITY_ID, sku2);
        verify(productFeignClient).deductStock(sku2, 1, "S102");
        verify(orderMapper).markStockDeducted(102L);
    }

    // ==================== 重复消费：库存已扣过 ====================

    @Test
    void shouldSkipWhenStockAlreadyDeducted() {
        when(orderMapper.findByUserActivityAndSku(USER_ID, ACTIVITY_ID, SKU_ID))
                .thenReturn(order(ORDER_NO, 1));

        consumer.onMessage(MESSAGE);

        // 已处理过不再碰商品服务，也不重复扣库存、发消息
        verifyNoInteractions(productFeignClient);
        verifyNoInteractions(seckillOrderService);
        verifyNoInteractions(rocketMQTemplate);
        verify(orderMapper, never()).insert(any(SeckillOrder.class));
        verify(orderMapper, never()).markStockDeducted(anyLong());
    }

    // ==================== 库存不足：取消订单并回补 Redis ====================

    @Test
    void shouldCancelOrderWhenStockDeductReturnsFalse() {
        when(orderMapper.findByUserActivityAndSku(USER_ID, ACTIVITY_ID, SKU_ID))
                .thenReturn(order(ORDER_NO, 0));
        when(productFeignClient.deductStock(SKU_ID, 1, ORDER_NO)).thenReturn(Result.success(false));

        // 永久失败（库存不足/商品下架）要 ack 消息，不能抛异常进 DLQ
        assertThatCode(() -> consumer.onMessage(MESSAGE)).doesNotThrowAnyException();

        verify(seckillOrderService).cancelAfterStockDeductFailed(ORDER_NO);
        verify(orderMapper, never()).markStockDeducted(anyLong());
        verifyNoInteractions(rocketMQTemplate);
    }

    // ==================== Feign 异常：抛出等待 MQ 重试 ====================

    @Test
    void shouldRethrowWhenDeductStockThrowsSoMessageCanBeRetried() {
        when(orderMapper.findByUserActivityAndSku(USER_ID, ACTIVITY_ID, SKU_ID))
                .thenReturn(order(ORDER_NO, 0));
        when(productFeignClient.deductStock(SKU_ID, 1, ORDER_NO))
                .thenThrow(new RuntimeException("product service down"));

        assertThatThrownBy(() -> consumer.onMessage(MESSAGE))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining(ORDER_NO)
                .hasCauseInstanceOf(RuntimeException.class);

        // 瞬时故障不能标记已扣库存，订单保持 pending 等待重试/对账
        verify(orderMapper, never()).markStockDeducted(anyLong());
        verifyNoInteractions(rocketMQTemplate, seckillOrderService);
    }

    // ==================== 非法消息：直接丢弃 ====================

    @Test
    void shouldIgnoreIllegalMessageWithoutFourSegments() {
        assertThatCode(() -> consumer.onMessage("100:1001:9001")).doesNotThrowAnyException();

        verifyNoInteractions(orderMapper);
        verifyNoInteractions(productFeignClient, seckillOrderService, rocketMQTemplate);
    }

    // ==================== 测试数据 ====================

    private SeckillOrder order(String orderNo, int stockDeducted) {
        SeckillOrder order = new SeckillOrder();
        order.setId(ORDER_ID);
        order.setOrderNo(orderNo);
        order.setUserId(USER_ID);
        order.setActivityId(ACTIVITY_ID);
        order.setSkuId(SKU_ID);
        order.setSeckillPrice(new BigDecimal("9.90"));
        order.setQuantity(1);
        order.setStatus(SeckillOrder.PENDING);
        order.setStockDeducted(stockDeducted);
        order.setExpireTime(LocalDateTime.now().plusMinutes(30));
        return order;
    }
}
