package com.ecommerce.order.service;

import com.ecommerce.common.BusinessException;
import com.ecommerce.common.Result;
import com.ecommerce.order.domain.OrderStateMachine;
import com.ecommerce.order.dto.CreateOrderRequest;
import com.ecommerce.order.dto.OrderPayInfoVO;
import com.ecommerce.order.dto.OrderVO;
import com.ecommerce.order.dto.SkuDTO;
import com.ecommerce.order.entity.Order;
import com.ecommerce.order.entity.OrderItem;
import com.ecommerce.order.feign.ProductFeignClient;
import com.ecommerce.order.mapper.OrderItemMapper;
import com.ecommerce.order.mapper.OrderMapper;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.messaging.Message;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * OrderService 单元测试：全部依赖 Mock，不启动 Spring / 不连 DB / 不连 MQ。
 *
 * <p>重点覆盖一致性契约：
 * <ul>
 *   <li>幂等命中不重复扣库存；</li>
 *   <li>扣库存失败只回补已成功的部分；</li>
 *   <li>本地建单失败回补全部已扣库存；</li>
 *   <li>延迟消息发送失败 → 取消订单并只回补一次（不能重复回补）；</li>
 *   <li>取消/支付的状态与权限校验。</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("OrderService 下单/取消/支付核心逻辑")
class OrderServiceTest {

    private static final Long USER_ID = 1L;
    private static final String IDEMPOTENCY_KEY = "idem-key-001";

    @Mock
    private OrderMapper orderMapper;

    @Mock
    private OrderItemMapper orderItemMapper;

    @Mock
    private ProductFeignClient productFeignClient;

    @Mock
    private RocketMQTemplate rocketMQTemplate;

    @Mock
    private OrderTxService orderTxService;

    @InjectMocks
    private OrderService orderService;

    // ==================== createOrder ====================

    @Test
    @DisplayName("幂等命中：直接返回已有订单，不扣库存、不建单、不发消息")
    void createOrder_whenIdempotencyKeyHits_returnsExistingOrderWithoutSideEffects() {
        Order existing = order(55L, USER_ID, "NO-55", OrderStateMachine.PENDING);
        existing.setTotalAmount(new BigDecimal("25.00"));
        existing.setPayAmount(new BigDecimal("25.00"));
        when(orderMapper.findByUserIdAndRequestId(USER_ID, IDEMPOTENCY_KEY)).thenReturn(existing);
        when(orderItemMapper.findByOrderId(55L)).thenReturn(List.of());

        OrderVO vo = orderService.createOrder(USER_ID, requestOf(item(101L, 1)), IDEMPOTENCY_KEY);

        assertThat(vo.getId()).isEqualTo(55L);
        assertThat(vo.getOrderNo()).isEqualTo("NO-55");
        assertThat(vo.getUserId()).isEqualTo(USER_ID);
        assertThat(vo.getStatus()).isEqualTo(OrderStateMachine.PENDING);
        assertThat(vo.getStatusDesc()).isEqualTo("待支付");
        assertThat(vo.getTotalAmount()).isEqualByComparingTo("25.00");
        assertThat(vo.getItems()).isEmpty();

        verify(orderMapper).findByUserIdAndRequestId(USER_ID, IDEMPOTENCY_KEY);
        verify(productFeignClient, never()).getSku(anyLong());
        verify(productFeignClient, never()).deductStock(anyLong(), anyInt());
        verify(orderTxService, never()).create(any(Order.class), anyList());
        verify(rocketMQTemplate, never()).syncSend(anyString(), any(Message.class), anyLong(), anyInt());
    }

    @Test
    @DisplayName("第二件商品扣库存失败：抛 2003，且只回补已扣的第一件")
    void createOrder_whenSecondDeductFails_throwsStockNotEnoughAndRestoresDeductedOnly() {
        when(productFeignClient.getSku(101L)).thenReturn(Result.success(sku(101L, "手机", "10.00")));
        when(productFeignClient.getSku(102L)).thenReturn(Result.success(sku(102L, "耳机", "5.00")));
        when(productFeignClient.deductStock(101L, 2)).thenReturn(Result.success(true));
        when(productFeignClient.deductStock(102L, 1)).thenReturn(Result.success(false));

        assertThatThrownBy(() -> orderService.createOrder(
                USER_ID, requestOf(item(101L, 2), item(102L, 1)), IDEMPOTENCY_KEY))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getCode()).isEqualTo(2003));

        verify(productFeignClient, times(1)).restoreStock(101L, 2);
        verify(productFeignClient, never()).restoreStock(102L, 1);
        verify(orderTxService, never()).create(any(Order.class), anyList());
        verify(rocketMQTemplate, never()).syncSend(anyString(), any(Message.class), anyLong(), anyInt());
    }

    @Test
    @DisplayName("本地建单抛异常：抛 500，且每个已扣库存都回补一次")
    void createOrder_whenOrderTxServiceThrows_throwsFailedAndRestoresAllDeducted() {
        when(productFeignClient.getSku(101L)).thenReturn(Result.success(sku(101L, "手机", "10.00")));
        when(productFeignClient.getSku(102L)).thenReturn(Result.success(sku(102L, "耳机", "5.00")));
        when(productFeignClient.deductStock(101L, 2)).thenReturn(Result.success(true));
        when(productFeignClient.deductStock(102L, 1)).thenReturn(Result.success(true));
        when(orderTxService.create(any(Order.class), anyList()))
                .thenThrow(new RuntimeException("db down"));

        assertThatThrownBy(() -> orderService.createOrder(
                USER_ID, requestOf(item(101L, 2), item(102L, 1)), IDEMPOTENCY_KEY))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(500);
                    assertThat(e.getMessage()).isEqualTo("下单失败");
                });

        verify(productFeignClient, times(1)).restoreStock(101L, 2);
        verify(productFeignClient, times(1)).restoreStock(102L, 1);
        verify(rocketMQTemplate, never()).syncSend(anyString(), any(Message.class), anyLong(), anyInt());
    }

    @Test
    @DisplayName("延迟消息发送失败：立即取消订单并只回补一次库存，最终抛 500")
    void createOrder_whenMqSendFails_cancelsOrderAndRestoresStockOnlyOnce() {
        when(productFeignClient.getSku(101L)).thenReturn(Result.success(sku(101L, "手机", "10.00")));
        when(productFeignClient.deductStock(101L, 2)).thenReturn(Result.success(true));
        when(orderTxService.create(any(Order.class), anyList())).thenAnswer(invocation -> {
            Order created = invocation.getArgument(0);
            created.setId(100L);
            return created;
        });
        when(rocketMQTemplate.syncSend(anyString(), any(Message.class), anyLong(), anyInt()))
                .thenThrow(new RuntimeException("mq down"));
        when(orderTxService.cancelPending(100L, "支付超时，系统自动取消")).thenReturn(true);
        when(orderItemMapper.findByOrderId(100L)).thenReturn(List.of(orderItem(1L, 100L, 101L, 2)));

        assertThatThrownBy(() -> orderService.createOrder(
                USER_ID, requestOf(item(101L, 2)), IDEMPOTENCY_KEY))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(500);
                    assertThat(e.getMessage()).isEqualTo("下单失败，请重试");
                });

        verify(orderTxService, times(1)).cancelPending(100L, "支付超时，系统自动取消");
        verify(orderItemMapper, times(1)).findByOrderId(100L);
        // 只允许回补一次：cancelExpired 回补后，外层 catch 不能因为 persisted=true 再补一遍
        verify(productFeignClient, times(1)).restoreStock(anyLong(), anyInt());
        verify(productFeignClient, times(1)).restoreStock(101L, 2);
    }

    @Test
    @DisplayName("下单成功：返回 VO、发送延迟消息，并按 SKU 真实价格汇总金额")
    void createOrder_success_returnsOrderVoAndSendsTimeoutMessage() {
        when(productFeignClient.getSku(101L)).thenReturn(Result.success(sku(101L, "手机", "1999.00")));
        when(productFeignClient.getSku(102L)).thenReturn(Result.success(sku(102L, "耳机", "99.50")));
        when(productFeignClient.deductStock(101L, 1)).thenReturn(Result.success(true));
        when(productFeignClient.deductStock(102L, 2)).thenReturn(Result.success(true));
        when(orderTxService.create(any(Order.class), anyList())).thenAnswer(invocation -> {
            Order created = invocation.getArgument(0);
            created.setId(66L);
            return created;
        });
        OrderItem persistedItem = orderItem(1L, 66L, 101L, 1);
        persistedItem.setSkuName("手机");
        when(orderItemMapper.findByOrderId(66L)).thenReturn(List.of(persistedItem));

        OrderVO vo = orderService.createOrder(
                USER_ID, requestOf(item(101L, 1), item(102L, 2)), "idem-key-ok");

        assertThat(vo.getId()).isEqualTo(66L);
        assertThat(vo.getStatus()).isEqualTo(OrderStateMachine.PENDING);
        assertThat(vo.getStatusDesc()).isEqualTo("待支付");
        assertThat(vo.getTotalAmount()).isEqualByComparingTo("2198.00");
        assertThat(vo.getPayAmount()).isEqualByComparingTo("2198.00");
        assertThat(vo.getItems()).hasSize(1);
        assertThat(vo.getItems().get(0).getSkuName()).isEqualTo("手机");

        ArgumentCaptor<Order> orderCaptor = ArgumentCaptor.forClass(Order.class);
        verify(orderTxService).create(orderCaptor.capture(), anyList());
        Order persisted = orderCaptor.getValue();
        assertThat(persisted.getUserId()).isEqualTo(USER_ID);
        assertThat(persisted.getRequestId()).isEqualTo("idem-key-ok");
        assertThat(persisted.getStatus()).isEqualTo(OrderStateMachine.PENDING);
        assertThat(persisted.getOrderNo()).isNotBlank();
        assertThat(persisted.getTotalAmount()).isEqualByComparingTo("2198.00");

        ArgumentCaptor<Message> messageCaptor = ArgumentCaptor.forClass(Message.class);
        verify(rocketMQTemplate).syncSend(
                eq("order-cancel-topic"), messageCaptor.capture(), anyLong(), anyInt());
        assertThat(messageCaptor.getValue().getPayload()).isEqualTo("66");
    }

    // ==================== cancel ====================

    @Test
    @DisplayName("取消订单非本人：抛 403，不执行取消与库存回补")
    void cancel_whenUserIdDoesNotMatch_throwsForbidden() {
        when(orderMapper.selectById(1L)).thenReturn(order(1L, 2L, "NO-1", OrderStateMachine.PENDING));

        assertThatThrownBy(() -> orderService.cancel(1L, USER_ID, "x"))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getCode()).isEqualTo(403));

        verify(orderTxService, never()).cancelPending(anyLong(), anyString());
        verify(productFeignClient, never()).restoreStock(anyLong(), anyInt());
    }

    @Test
    @DisplayName("取消订单不存在：抛 3001")
    void cancel_whenOrderMissing_throwsOrderNotFound() {
        assertThatThrownBy(() -> orderService.cancel(9L, USER_ID, "x"))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getCode()).isEqualTo(3001));

        verify(orderTxService, never()).cancelPending(anyLong(), anyString());
    }

    @Test
    @DisplayName("订单已不是待支付：cancelPending=false → 抛 3002 且不回补库存")
    void cancel_whenCancelPendingReturnsFalse_throwsStatusError() {
        when(orderMapper.selectById(6L)).thenReturn(order(6L, USER_ID, "NO-6", OrderStateMachine.PAID));
        when(orderTxService.cancelPending(6L, "不想要了")).thenReturn(false);

        assertThatThrownBy(() -> orderService.cancel(6L, USER_ID, "不想要了"))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getCode()).isEqualTo(3002));

        verify(productFeignClient, never()).restoreStock(anyLong(), anyInt());
    }

    @Test
    @DisplayName("取消成功：按订单明细回补库存一次")
    void cancel_success_restoresStockOnce() {
        when(orderMapper.selectById(5L)).thenReturn(order(5L, USER_ID, "NO-5", OrderStateMachine.PENDING));
        when(orderTxService.cancelPending(5L, "不想要了")).thenReturn(true);
        when(orderItemMapper.findByOrderId(5L)).thenReturn(List.of(orderItem(1L, 5L, 101L, 2)));

        orderService.cancel(5L, USER_ID, "不想要了");

        verify(orderTxService).cancelPending(5L, "不想要了");
        verify(productFeignClient, times(1)).restoreStock(101L, 2);
    }

    // ==================== cancelExpired ====================

    @Test
    @DisplayName("超时取消失败（订单已支付/已取消）：跳过库存回补，避免越补越多")
    void cancelExpired_whenCancelPendingReturnsFalse_skipsStockRestore() {
        when(orderTxService.cancelPending(eq(8L), anyString())).thenReturn(false);

        orderService.cancelExpired(8L);

        verify(orderItemMapper, never()).findByOrderId(anyLong());
        verify(productFeignClient, never()).restoreStock(anyLong(), anyInt());
    }

    @Test
    @DisplayName("超时取消成功：按订单明细回补库存一次")
    void cancelExpired_success_restoresStockOnce() {
        when(orderTxService.cancelPending(eq(7L), anyString())).thenReturn(true);
        when(orderItemMapper.findByOrderId(7L)).thenReturn(List.of(orderItem(3L, 7L, 301L, 3)));

        orderService.cancelExpired(7L);

        verify(orderTxService).cancelPending(7L, "支付超时，系统自动取消");
        verify(productFeignClient, times(1)).restoreStock(301L, 3);
    }

    // ==================== payByOrderNo / getPayInfo ====================

    @Test
    @DisplayName("payByOrderNo：订单不存在 → 抛 3001")
    void payByOrderNo_whenOrderMissing_throwsOrderNotFound() {
        assertThatThrownBy(() -> orderService.payByOrderNo("MISSING"))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getCode()).isEqualTo(3001));

        verify(orderTxService, never()).markPaid(anyLong(), any());
    }

    @Test
    @DisplayName("payByOrderNo：正常订单委托 OrderTxService.markPaid（兼容空 payNo）")
    void payByOrderNo_success_updatesStatusToPaid() {
        when(orderMapper.findByOrderNo("NO-7"))
                .thenReturn(order(7L, USER_ID, "NO-7", OrderStateMachine.PENDING));

        orderService.payByOrderNo("NO-7");

        verify(orderTxService).markPaid(7L, null);
    }

    @Test
    @DisplayName("payByOrderNo：透传 payNo 到 OrderTxService.markPaid")
    void payByOrderNo_withPayNo_delegatesPayNo() {
        when(orderMapper.findByOrderNo("NO-7"))
                .thenReturn(order(7L, USER_ID, "NO-7", OrderStateMachine.PENDING));

        orderService.payByOrderNo("NO-7", "PAY-100");

        verify(orderTxService).markPaid(7L, "PAY-100");
    }

    @Test
    @DisplayName("getPayInfo：订单不存在 → 抛 3001")
    void getPayInfo_whenOrderMissing_throwsOrderNotFound() {
        assertThatThrownBy(() -> orderService.getPayInfo("MISSING"))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getCode()).isEqualTo(3001));
    }

    @Test
    @DisplayName("getPayInfo：返回订单号/用户/金额/状态的最小视图")
    void getPayInfo_success_mapsPayFields() {
        Order existing = order(8L, 3L, "NO-8", OrderStateMachine.PAID);
        existing.setPayAmount(new BigDecimal("88.00"));
        when(orderMapper.findByOrderNo("NO-8")).thenReturn(existing);

        OrderPayInfoVO vo = orderService.getPayInfo("NO-8");

        assertThat(vo.getOrderNo()).isEqualTo("NO-8");
        assertThat(vo.getUserId()).isEqualTo(3L);
        assertThat(vo.getPayAmount()).isEqualByComparingTo("88.00");
        assertThat(vo.getStatus()).isEqualTo(OrderStateMachine.PAID);
    }

    @Test
    @DisplayName("Snowflake workerId/datacenterId 可通过配置覆盖并生成有效单号")
    void snowflake_respectsConfiguredWorkerAndDatacenterId() {
        ReflectionTestUtils.setField(orderService, "workerId", 7L);
        ReflectionTestUtils.setField(orderService, "datacenterId", 5L);
        orderService.initSnowflake();

        when(productFeignClient.getSku(101L)).thenReturn(Result.success(sku(101L, "手机", "10.00")));
        when(productFeignClient.deductStock(101L, 1)).thenReturn(Result.success(true));
        when(orderTxService.create(any(Order.class), anyList())).thenAnswer(invocation -> {
            Order created = invocation.getArgument(0);
            created.setId(88L);
            return created;
        });
        when(orderItemMapper.findByOrderId(88L)).thenReturn(List.of());

        OrderVO vo = orderService.createOrder(USER_ID, requestOf(item(101L, 1)), null);
        long orderNo = Long.parseLong(vo.getOrderNo());

        // Hutool Snowflake 位布局：workerId 占 bit[12..16]，datacenterId 占 bit[17..21]
        assertThat((orderNo >> 12) & 0x1FL).isEqualTo(7L);
        assertThat((orderNo >> 17) & 0x1FL).isEqualTo(5L);
    }

    // ==================== fixtures ====================

    private static Order order(Long id, Long userId, String orderNo, Integer status) {
        Order order = new Order();
        order.setId(id);
        order.setUserId(userId);
        order.setOrderNo(orderNo);
        order.setStatus(status);
        order.setTotalAmount(new BigDecimal("10.00"));
        order.setPayAmount(new BigDecimal("10.00"));
        return order;
    }

    private static OrderItem orderItem(Long id, Long orderId, Long skuId, Integer quantity) {
        OrderItem item = new OrderItem();
        item.setId(id);
        item.setOrderId(orderId);
        item.setSkuId(skuId);
        item.setSkuName("商品-" + skuId);
        item.setSkuImage("https://img.example.com/" + skuId + ".png");
        item.setPrice(new BigDecimal("10.00"));
        item.setQuantity(quantity);
        item.setSubtotal(new BigDecimal("10.00").multiply(BigDecimal.valueOf(quantity)));
        return item;
    }

    private static SkuDTO sku(Long id, String name, String price) {
        SkuDTO sku = new SkuDTO();
        sku.setId(id);
        sku.setName(name);
        sku.setPrice(new BigDecimal(price));
        sku.setImage("https://img.example.com/" + id + ".png");
        return sku;
    }

    private static CreateOrderRequest.OrderItemRequest item(Long skuId, int quantity) {
        CreateOrderRequest.OrderItemRequest item = new CreateOrderRequest.OrderItemRequest();
        item.setSkuId(skuId);
        item.setQuantity(quantity);
        return item;
    }

    private static CreateOrderRequest requestOf(CreateOrderRequest.OrderItemRequest... items) {
        CreateOrderRequest request = new CreateOrderRequest();
        request.setItems(List.of(items));
        return request;
    }
}
