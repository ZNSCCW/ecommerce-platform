package com.ecommerce.payment.service;

import com.ecommerce.common.BusinessException;
import com.ecommerce.common.Result;
import com.ecommerce.common.ResultCode;
import com.ecommerce.payment.config.PayConfig;
import com.ecommerce.payment.dto.OrderPayInfoDTO;
import com.ecommerce.payment.dto.PayRequest;
import com.ecommerce.payment.dto.PayResponse;
import com.ecommerce.payment.dto.SeckillOrderPayInfoDTO;
import com.ecommerce.payment.entity.PayRecord;
import com.ecommerce.payment.feign.OrderFeignClient;
import com.ecommerce.payment.feign.SeckillFeignClient;
import com.ecommerce.payment.mapper.PayRecordMapper;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.annotation.Value;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * PaymentService 单元测试（纯 Mockito，不加载 Spring 上下文）。
 *
 * <p>覆盖两类核心逻辑：
 * <ul>
 *   <li>createPay：订单归属 / 状态 / 金额校验，以及正常创建时的模拟支付表单与流水落库；</li>
 *   <li>handleNotify：HMAC-SHA256 验签、按 trade_no 幂等、条件更新后通知订单服务。</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
class PaymentServiceTest {

    /** 测试专用 mockSecret，需与 payConfig 打桩返回值一致 */
    private static final String MOCK_SECRET = "unit-test-mock-secret";
    private static final String TRADE_SUCCESS = "TRADE_SUCCESS";
    private static final String NOTIFY_URL = "http://localhost/api/payment/notify";
    private static final Long USER_ID = 1L;

    @Mock
    private PayConfig payConfig;

    @Mock
    private PayRecordMapper payRecordMapper;

    @Mock
    private OrderFeignClient orderFeignClient;

    @Mock
    private SeckillFeignClient seckillFeignClient;

    @Mock
    private RocketMQTemplate rocketMQTemplate;

    @InjectMocks
    private PaymentService paymentService;

    @BeforeEach
    void setUp() {
        // createPay 先检查 mock 模式；handleNotify 验签需要 mockSecret；表单 action 用 notifyUrl。
        // 不同用例使用到的配置项不同，统一用 lenient 避免严格打桩校验报多余打桩。
        lenient().when(payConfig.isMockMode()).thenReturn(true);
        lenient().when(payConfig.getMockSecret()).thenReturn(MOCK_SECRET);
        lenient().when(payConfig.getNotifyUrl()).thenReturn(NOTIFY_URL);
    }

    // ------------------------------------------------------------------ createPay

    @Test
    @DisplayName("金额与订单不一致：抛 400，且不写入支付流水")
    void createPayShouldRejectAmountMismatch() {
        PayRequest request = payRequest("O100", "0.01");
        when(orderFeignClient.getByOrderNo("O100"))
                .thenReturn(Result.success(order("O100", USER_ID, "100.00", 0)));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> paymentService.createPay(request, USER_ID));

        assertThat(ex.getCode()).isEqualTo(400);
        assertThat(ex.getMessage()).isEqualTo("支付金额与订单金额不一致");
        verify(payRecordMapper, never()).insert(any(PayRecord.class));
    }

    @Test
    @DisplayName("订单属于他人：抛 403，且不写入支付流水")
    void createPayShouldRejectOtherUsersOrder() {
        PayRequest request = payRequest("O100", "100.00");
        when(orderFeignClient.getByOrderNo("O100"))
                .thenReturn(Result.success(order("O100", 2L, "100.00", 0)));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> paymentService.createPay(request, USER_ID));

        assertThat(ex.getCode()).isEqualTo(403);
        assertThat(ex.getMessage()).isEqualTo("无权支付该订单");
        verify(payRecordMapper, never()).insert(any(PayRecord.class));
    }

    @Test
    @DisplayName("订单已支付：抛 400，且不写入支付流水")
    void createPayShouldRejectAlreadyPaidOrder() {
        PayRequest request = payRequest("O100", "100.00");
        when(orderFeignClient.getByOrderNo("O100"))
                .thenReturn(Result.success(order("O100", USER_ID, "100.00", 1)));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> paymentService.createPay(request, USER_ID));

        assertThat(ex.getCode()).isEqualTo(400);
        assertThat(ex.getMessage()).isEqualTo("订单状态不允许支付");
        verify(payRecordMapper, never()).insert(any(PayRecord.class));
    }

    @Test
    @DisplayName("订单不存在：Feign 返回错误码 / data 为 null 时抛 400")
    void createPayShouldRejectMissingOrder() {
        PayRequest request = payRequest("O404", "100.00");
        when(orderFeignClient.getByOrderNo("O404"))
                .thenReturn(Result.error(400, "订单不存在"));
        when(seckillFeignClient.getByOrderNo("O404"))
                .thenReturn(Result.error(400, "订单不存在"));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> paymentService.createPay(request, USER_ID));

        assertThat(ex.getCode()).isEqualTo(400);
        assertThat(ex.getMessage()).isEqualTo("订单不存在");
        verify(payRecordMapper, never()).insert(any(PayRecord.class));
    }

    @Test
    @DisplayName("订单服务异常：Feign 抛异常时转 503")
    void createPayShouldRejectWhenOrderServiceUnavailable() {
        PayRequest request = payRequest("O100", "100.00");
        when(orderFeignClient.getByOrderNo("O100"))
                .thenThrow(new RuntimeException("service-order 不可用"));
        when(seckillFeignClient.getByOrderNo("O100"))
                .thenReturn(Result.error(400, "订单不存在"));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> paymentService.createPay(request, USER_ID));

        assertThat(ex.getCode()).isEqualTo(503);
        verify(payRecordMapper, never()).insert(any(PayRecord.class));
    }

    @Test
    @DisplayName("正常创建：返回模拟支付表单，并按订单金额落库一条待支付流水")
    void createPayShouldCreateMockPayFormAndPersistRecord() {
        PayRequest request = payRequest("O100", "100.00");
        when(orderFeignClient.getByOrderNo("O100"))
                .thenReturn(Result.success(order("O100", USER_ID, "100.00", 0)));
        when(payRecordMapper.insert(any(PayRecord.class))).thenReturn(1);

        PayResponse response = paymentService.createPay(request, USER_ID);

        assertThat(response.getPayNo()).isNotBlank();
        assertThat(response.getOrderNo()).isEqualTo("O100");
        assertThat(response.getAmount()).isEqualTo("100.00");
        assertThat(response.getPayForm())
                .contains("TRADE_SUCCESS", "sign", "out_trade_no", "total_amount");
        assertThat(response.getQrCode()).isNotBlank();

        ArgumentCaptor<PayRecord> captor = ArgumentCaptor.forClass(PayRecord.class);
        verify(payRecordMapper).insert(captor.capture());
        PayRecord saved = captor.getValue();
        assertThat(saved.getPayNo()).isEqualTo(response.getPayNo());
        assertThat(saved.getOrderNo()).isEqualTo("O100");
        assertThat(saved.getUserId()).isEqualTo(USER_ID);
        assertThat(saved.getPayAmount()).isEqualTo(new BigDecimal("100.00"));
        assertThat(saved.getPayChannel()).isEqualTo(1);
        assertThat(saved.getStatus()).isZero();
    }

    // --------------------------------------------------------------- handleNotify

    @Test
    @DisplayName("验签失败：返回 failure，且不查询 / 更新支付记录")
    void handleNotifyShouldReturnFailureOnInvalidSign() {
        Map<String, String> params = new HashMap<>();
        params.put("out_trade_no", "P1");
        params.put("trade_no", "T1");
        params.put("trade_status", TRADE_SUCCESS);
        params.put("total_amount", "100.00");
        params.put("sign", "deadbeef");

        assertThat(paymentService.handleNotify(params)).isEqualTo("failure");

        verify(payRecordMapper, never()).markPaid(anyString(), anyString());
        verify(payRecordMapper, never()).findByPayNo(anyString());
    }

    @Test
    @DisplayName("验签成功：条件更新为已支付并透传 payNo 通知订单服务")
    void handleNotifyShouldMarkPaidAndNotifyOrderOnValidSign() {
        Map<String, String> params = signedNotifyParams("P1", "T1", "100.00");

        when(payRecordMapper.findByTradeNo("T1")).thenReturn(null);
        when(payRecordMapper.findByPayNo("P1")).thenReturn(payRecord("P1", "O100", 0));
        when(payRecordMapper.markPaid("P1", "T1")).thenReturn(1);
        when(orderFeignClient.payByOrderNo("O100", "P1")).thenReturn(Result.<Void>success());

        assertThat(paymentService.handleNotify(params)).isEqualTo("success");

        verify(payRecordMapper).markPaid("P1", "T1");
        verify(orderFeignClient).payByOrderNo("O100", "P1");
    }

    @Test
    @DisplayName("幂等：同一 trade_no 已处理过时直接返回 success，不重复更新")
    void handleNotifyShouldBeIdempotentWhenTradeNoAlreadyProcessed() {
        Map<String, String> params = signedNotifyParams("P1", "T1", "100.00");
        when(payRecordMapper.findByTradeNo("T1")).thenReturn(payRecord("P1", "O100", 1));

        assertThat(paymentService.handleNotify(params)).isEqualTo("success");

        verify(payRecordMapper, never()).markPaid(anyString(), anyString());
        verify(payRecordMapper, never()).findByPayNo(anyString());
    }

    @Test
    @DisplayName("秒杀订单：普通订单查不到时路由到秒杀服务，并记录 order_source=1")
    void createPayShouldRouteSeckillOrder() {
        PayRequest request = payRequest("S100", "50.00");
        when(orderFeignClient.getByOrderNo("S100")).thenReturn(Result.error(400, "订单不存在"));
        when(seckillFeignClient.getByOrderNo("S100"))
                .thenReturn(Result.success(seckillOrder("S100", USER_ID, "50.00", 0)));
        when(payRecordMapper.insert(any(PayRecord.class))).thenReturn(1);

        PayResponse response = paymentService.createPay(request, USER_ID);

        assertThat(response.getOrderNo()).isEqualTo("S100");
        assertThat(response.getAmount()).isEqualTo("50.00");
        ArgumentCaptor<PayRecord> captor = ArgumentCaptor.forClass(PayRecord.class);
        verify(payRecordMapper).insert(captor.capture());
        assertThat(captor.getValue().getOrderSource()).isEqualTo(1);
        assertThat(captor.getValue().getOrderNo()).isEqualTo("S100");
    }

    @Test
    @DisplayName("退款：已支付流水调下游退款并条件更新为已退款")
    void refundShouldCallSourceAndMarkRefunded() {
        PayRecord record = payRecord("P1", "O100", 1);
        when(payRecordMapper.findByOrderNo("O100")).thenReturn(record);
        when(orderFeignClient.refundByOrderNo("O100")).thenReturn(Result.success());
        when(payRecordMapper.markRefunded("P1")).thenReturn(1);

        paymentService.refund("O100", "用户申请");

        verify(orderFeignClient).refundByOrderNo("O100");
        verify(payRecordMapper).markRefunded("P1");
    }

    @Test
    @DisplayName("退款：未支付流水直接拒绝，不调下游")
    void refundShouldRejectUnpaidRecord() {
        when(payRecordMapper.findByOrderNo("O100")).thenReturn(payRecord("P1", "O100", 0));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> paymentService.refund("O100", "x"));

        assertThat(ex.getCode()).isEqualTo(400);
        verify(orderFeignClient, never()).refundByOrderNo(anyString());
    }

    @Test
    @DisplayName("回调金额与流水不一致：返回 failure，不更新流水")
    void handleNotifyShouldRejectAmountMismatchWithPayRecord() {
        Map<String, String> params = signedNotifyParams("P1", "T1", "0.01");
        when(payRecordMapper.findByTradeNo("T1")).thenReturn(null);
        when(payRecordMapper.findByPayNo("P1")).thenReturn(payRecord("P1", "O100", 0));

        assertThat(paymentService.handleNotify(params)).isEqualTo("failure");

        verify(payRecordMapper, never()).markPaid(anyString(), anyString());
        verify(orderFeignClient, never()).payByOrderNo(anyString(), anyString());
    }

    @Test
    @DisplayName("回调冲突自动退款：订单已取消时仅将支付流水置为已退款，不误调下游订单退款")
    void handleNotifyShouldRefundPayRecordOnlyWhenOrderStatusConflicts() {
        Map<String, String> params = signedNotifyParams("P1", "T1", "100.00");
        when(payRecordMapper.findByTradeNo("T1")).thenReturn(null);
        when(payRecordMapper.findByPayNo("P1")).thenReturn(payRecord("P1", "O100", 0));
        when(payRecordMapper.markPaid("P1", "T1")).thenReturn(1);
        when(orderFeignClient.payByOrderNo("O100", "P1")).thenReturn(Result.error(3002, "订单状态不允许支付"));
        when(payRecordMapper.markRefunded("P1")).thenReturn(1);

        assertThat(paymentService.handleNotify(params)).isEqualTo("success");

        verify(payRecordMapper).markRefunded("P1");
        verify(orderFeignClient, never()).refundByOrderNo(anyString());
        verify(seckillFeignClient, never()).refundByOrderNo(anyString());
    }

    @Test
    @DisplayName("秒杀单重复支付冲突(3003)：第二笔回调自动退款，彻底消除静默双扣")
    void handleNotifyShouldRefundSecondPayRecordWhenSeckillOrderPaidByAnotherPayNo() {
        Map<String, String> params = signedNotifyParams("P2", "T2", "100.00");
        PayRecord secondPay = payRecord("P2", "S100", 0);
        secondPay.setOrderSource(PaymentService.SOURCE_SECKILL);

        when(payRecordMapper.findByTradeNo("T2")).thenReturn(null);
        when(payRecordMapper.findByPayNo("P2")).thenReturn(secondPay);
        when(payRecordMapper.markPaid("P2", "T2")).thenReturn(1);
        when(seckillFeignClient.payByOrderNo("S100", "P2"))
                .thenReturn(Result.error(ResultCode.ORDER_PAY_CONFLICT.getCode(), "秒杀订单已由其他支付单支付"));
        when(payRecordMapper.markRefunded("P2")).thenReturn(1);

        assertThat(paymentService.handleNotify(params)).isEqualTo("success");

        verify(seckillFeignClient).payByOrderNo("S100", "P2");
        verify(payRecordMapper).markRefunded("P2");
        // 绝不能误退已成功的第一笔订单
        verify(seckillFeignClient, never()).refundByOrderNo(anyString());
        verify(rocketMQTemplate, never()).syncSend(anyString(), any(Object.class));
    }

    @Test
    @DisplayName("下游通知网络异常：发送三段式 source:orderNo:payNo MQ 补偿消息")
    void handleNotifyShouldSendThreeSegmentMqCompensationOnDownstreamException() {
        Map<String, String> params = signedNotifyParams("P1", "T1", "100.00");
        PayRecord record = payRecord("P1", "S100", 0);
        record.setOrderSource(PaymentService.SOURCE_SECKILL);

        when(payRecordMapper.findByTradeNo("T1")).thenReturn(null);
        when(payRecordMapper.findByPayNo("P1")).thenReturn(record);
        when(payRecordMapper.markPaid("P1", "T1")).thenReturn(1);
        when(seckillFeignClient.payByOrderNo("S100", "P1"))
                .thenThrow(new RuntimeException("seckill timeout"));

        assertThat(paymentService.handleNotify(params)).isEqualTo("success");

        verify(rocketMQTemplate).syncSend("payment-success-topic", "1:S100:P1");
        verify(payRecordMapper, never()).markRefunded(anyString());
    }

    @Test
    @DisplayName("秒杀订单未扣减真实库存(3002)：createPay 拒绝发起支付并透传业务码")
    void createPayShouldPropagate3002WhenSeckillStockNotDeductedYet() {
        PayRequest request = payRequest("S100", "50.00");
        when(orderFeignClient.getByOrderNo("S100")).thenReturn(Result.error(3001, "订单不存在"));
        when(seckillFeignClient.getByOrderNo("S100"))
                .thenReturn(Result.error(ResultCode.ORDER_STATUS_ERROR.getCode(), "秒杀订单库存尚未扣减完成，暂不可支付"));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> paymentService.createPay(request, USER_ID));

        assertThat(ex.getCode()).isEqualTo(ResultCode.ORDER_STATUS_ERROR.getCode());
        verify(payRecordMapper, never()).insert(any(PayRecord.class));
    }

    @Test
    @DisplayName("PayConfig.mockSecret 支持环境变量 PAY_MOCK_SECRET 覆盖")
    void payConfigMockSecretShouldDeclareEnvFallbackPlaceholder() throws NoSuchFieldException {
        Field field = PayConfig.class.getDeclaredField("mockSecret");
        Value valueAnnotation = field.getAnnotation(Value.class);
        assertThat(valueAnnotation).isNotNull();
        assertThat(valueAnnotation.value())
                .isEqualTo("${pay.mock-secret:${PAY_MOCK_SECRET:dev-mock-secret-change-me}}");
    }

    // -------------------------------------------------------------------- helpers

    private static PayRequest payRequest(String orderNo, String amount) {
        PayRequest request = new PayRequest();
        request.setOrderNo(orderNo);
        request.setAmount(new BigDecimal(amount));
        request.setChannel(1);
        return request;
    }

    private static OrderPayInfoDTO order(String orderNo, Long userId, String payAmount, Integer status) {
        OrderPayInfoDTO dto = new OrderPayInfoDTO();
        dto.setOrderNo(orderNo);
        dto.setUserId(userId);
        dto.setPayAmount(new BigDecimal(payAmount));
        dto.setStatus(status);
        return dto;
    }

    private static SeckillOrderPayInfoDTO seckillOrder(String orderNo, Long userId,
                                                       String payAmount, Integer status) {
        SeckillOrderPayInfoDTO dto = new SeckillOrderPayInfoDTO();
        dto.setOrderNo(orderNo);
        dto.setUserId(userId);
        dto.setPayAmount(new BigDecimal(payAmount));
        dto.setStatus(status);
        return dto;
    }

    /** 注意：status 必须显式 setStatus(0)，handleNotify 中 record.getStatus() != 0 会拆箱 */
    private static PayRecord payRecord(String payNo, String orderNo, Integer status) {
        PayRecord record = new PayRecord();
        record.setPayNo(payNo);
        record.setOrderNo(orderNo);
        record.setUserId(USER_ID);
        record.setPayAmount(new BigDecimal("100.00"));
        record.setPayChannel(1);
        record.setStatus(status);
        return record;
    }

    /** 按 PaymentService 的算法（secret + payNo|tradeNo|tradeStatus|totalAmount，小写 hex）生成合法回调参数 */
    private static Map<String, String> signedNotifyParams(String payNo, String tradeNo, String totalAmount) {
        Map<String, String> params = new HashMap<>();
        params.put("out_trade_no", payNo);
        params.put("trade_no", tradeNo);
        params.put("trade_status", TRADE_SUCCESS);
        params.put("total_amount", totalAmount);
        params.put("sign", hmacSha256Hex(payNo + "|" + tradeNo + "|" + TRADE_SUCCESS + "|" + totalAmount));
        return params;
    }

    private static String hmacSha256Hex(String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(MOCK_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("测试侧 HMAC-SHA256 计算失败", e);
        }
    }
}
