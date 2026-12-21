package com.ecommerce.payment.service;

import cn.hutool.core.lang.Snowflake;
import cn.hutool.core.util.IdUtil;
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
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.Map;

/**
 * 支付服务。
 *
 * <p>支持两种订单来源：
 * <ul>
 *   <li>{@code order_source=0}：普通订单，落 db_order，通过订单服务内部接口读写；</li>
 *   <li>{@code order_source=1}：秒杀订单，落 db_seckill，通过秒杀服务内部接口读写。</li>
 * </ul>
 *
 * <p>安全约束：金额、归属、状态都以订单服务返回值为准，客户端传入的 amount 只用于比对；
 * 回调验签通过后条件更新支付流水，多实例并发回调也只处理一次。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentService {

    public static final int SOURCE_ORDER = 0;
    public static final int SOURCE_SECKILL = 1;

    private static final String TRADE_SUCCESS = "TRADE_SUCCESS";

    @Value("${snowflake.worker-id:${SNOWFLAKE_WORKER_ID:1}}")
    private long workerId = 1L;

    @Value("${snowflake.datacenter-id:${SNOWFLAKE_DATACENTER_ID:3}}")
    private long datacenterId = 3L;

    private volatile Snowflake snowflake;

    private final PayConfig payConfig;
    private final PayRecordMapper payRecordMapper;
    private final OrderFeignClient orderFeignClient;
    private final SeckillFeignClient seckillFeignClient;
    private final RocketMQTemplate rocketMQTemplate;

    @PostConstruct
    public void initSnowflake() {
        this.snowflake = IdUtil.getSnowflake(workerId, datacenterId);
    }

    private Snowflake snowflake() {
        Snowflake current = this.snowflake;
        if (current == null) {
            current = IdUtil.getSnowflake(workerId, datacenterId);
            this.snowflake = current;
        }
        return current;
    }

    /** 统一两种订单来源的视图 */
    private record ResolvedOrder(int source, String orderNo, Long userId,
                                 BigDecimal payAmount, Integer status) {
    }

    // ==================== 创建支付 ====================

    public PayResponse createPay(PayRequest request, Long userId) {
        if (!payConfig.isMockMode()) {
            throw new BusinessException(500, "未集成真实支付宝：pay.mock-mode=false 但 alipay-sdk 未启用。"
                    + "本地开发请设置 pay.mock-mode=true 使用模拟支付；"
                    + "正式集成请按 PayConfig 注释引入 alipay-sdk 并填沙箱凭证");
        }

        ResolvedOrder order = resolveOrder(request.getOrderNo());
        validateOrder(order, request, userId);

        BigDecimal amount = order.payAmount().setScale(2, RoundingMode.HALF_UP);
        String payNo = String.valueOf(snowflake().nextId());

        PayRecord record = new PayRecord();
        record.setPayNo(payNo);
        record.setOrderNo(order.orderNo());
        record.setOrderSource(order.source());
        record.setUserId(userId);
        record.setPayAmount(amount);
        record.setPayChannel(request.getChannel() != null ? request.getChannel() : 1);
        record.setStatus(0);
        payRecordMapper.insert(record);

        String tradeNo = "MOCK" + System.currentTimeMillis();
        String totalAmount = amount.toPlainString();
        String sign = hmacSign(payNo, tradeNo, TRADE_SUCCESS, totalAmount);

        String mockForm = "<form id='alipay-submit' action='" + htmlEscape(payConfig.getNotifyUrl())
                + "' method='POST'>"
                + "<input type='hidden' name='out_trade_no' value='" + htmlEscape(payNo) + "'>"
                + "<input type='hidden' name='trade_no' value='" + htmlEscape(tradeNo) + "'>"
                + "<input type='hidden' name='trade_status' value='" + TRADE_SUCCESS + "'>"
                + "<input type='hidden' name='total_amount' value='" + htmlEscape(totalAmount) + "'>"
                + "<input type='hidden' name='sign' value='" + sign + "'>"
                + "<input type='submit' value='模拟支付'>"
                + "</form>";

        log.info("支付创建成功（模拟模式）: payNo={}, orderNo={}, source={}, amount={}",
                payNo, order.orderNo(), order.source(), totalAmount);

        return PayResponse.builder()
                .payNo(payNo)
                .orderNo(order.orderNo())
                .amount(totalAmount)
                .payForm(mockForm)
                .qrCode("http://mock-qr-code")
                .build();
    }

    /**
     * 订单来源路由：先查普通订单，再查秒杀订单。
     * 两个服务都不可用才返回 503；能查到但不存在返回 400。
     */
    private ResolvedOrder resolveOrder(String orderNo) {
        boolean serviceUnavailable = false;

        try {
            Result<OrderPayInfoDTO> result = orderFeignClient.getByOrderNo(orderNo);
            OrderPayInfoDTO dto = result == null ? null : result.getData();
            if (dto != null) {
                return new ResolvedOrder(SOURCE_ORDER, dto.getOrderNo(), dto.getUserId(),
                        dto.getPayAmount(), dto.getStatus());
            }
        } catch (Exception e) {
            serviceUnavailable = true;
            log.warn("查询普通订单失败: orderNo={}", orderNo, e);
        }

        try {
            Result<SeckillOrderPayInfoDTO> result = seckillFeignClient.getByOrderNo(orderNo);
            SeckillOrderPayInfoDTO dto = result == null ? null : result.getData();
            if (dto != null) {
                return new ResolvedOrder(SOURCE_SECKILL, dto.getOrderNo(), dto.getUserId(),
                        dto.getPayAmount(), dto.getStatus());
            }
            if (result != null && result.getCode() == ResultCode.ORDER_STATUS_ERROR.getCode()) {
                throw new BusinessException(result.getCode(), result.getMsg());
            }
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            serviceUnavailable = true;
            log.warn("查询秒杀订单失败: orderNo={}", orderNo, e);
        }

        if (serviceUnavailable) {
            throw new BusinessException(503, "订单服务暂不可用，请稍后重试");
        }
        throw new BusinessException(400, "订单不存在");
    }

    private void validateOrder(ResolvedOrder order, PayRequest request, Long userId) {
        if (!userId.equals(order.userId())) {
            throw new BusinessException(403, "无权支付该订单");
        }
        if (order.status() == null || order.status() != 0) {
            throw new BusinessException(400, "订单状态不允许支付");
        }
        BigDecimal amount = request.getAmount().setScale(2, RoundingMode.HALF_UP);
        if (order.payAmount() == null
                || amount.compareTo(order.payAmount().setScale(2, RoundingMode.HALF_UP)) != 0) {
            throw new BusinessException(400, "支付金额与订单金额不一致");
        }
    }

    // ==================== 回调 ====================

    public String handleNotify(Map<String, String> params) {
        String payNo = params.get("out_trade_no");
        String tradeNo = params.get("trade_no");
        String tradeStatus = params.get("trade_status");
        String sign = params.get("sign");

        if (!hmacVerify(payNo, tradeNo, tradeStatus, params.get("total_amount"), sign)) {
            log.warn("支付回调验签失败，拒绝更新: payNo={}, tradeNo={}", payNo, tradeNo);
            return "failure";
        }

        log.info("支付回调: payNo={}, tradeNo={}, status={}", payNo, tradeNo, tradeStatus);

        if (!TRADE_SUCCESS.equals(tradeStatus)) {
            return "success";
        }

        PayRecord existing = payRecordMapper.findByTradeNo(tradeNo);
        if (existing != null) {
            log.info("回调已处理过: tradeNo={}", tradeNo);
            return "success";
        }

        PayRecord record = payRecordMapper.findByPayNo(payNo);
        if (record == null) {
            log.error("支付记录不存在: payNo={}", payNo);
            return "failure";
        }
        if (record.getStatus() != 0) {
            return "success";
        }
        String totalAmount = params.get("total_amount");
        if (totalAmount == null || record.getPayAmount() == null
                || new BigDecimal(totalAmount).compareTo(record.getPayAmount()) != 0) {
            log.warn("支付回调金额与流水不一致，拒绝更新: payNo={}, notifyAmount={}, recordAmount={}",
                    payNo, totalAmount, record.getPayAmount());
            return "failure";
        }

        int updated;
        try {
            updated = payRecordMapper.markPaid(payNo, tradeNo);
        } catch (DuplicateKeyException e) {
            log.info("回调并发重复，按幂等处理: tradeNo={}", tradeNo);
            return "success";
        }
        if (updated == 0) {
            return "success";
        }

        notifyAfterPaid(record);
        return "success";
    }

    /**
     * 支付流水已置成功后的下游通知。
     *
     * <p>三种结果：
     * <ul>
     *   <li>订单更新成功（含同一 payNo 幂等重试）→ 正常；</li>
     *   <li>订单业务冲突（已取消 / 未扣库 / 已由其他 payNo 支付 / 不存在）→ 自动退款，避免「收了钱没订单」或双扣；</li>
     *   <li>网络异常 / 下游 5xx → 发 MQ 补偿（携带 source:orderNo:payNo），由消费者重试。</li>
     * </ul>
     */
    private void notifyAfterPaid(PayRecord record) {
        int source = record.getOrderSource() == null ? SOURCE_ORDER : record.getOrderSource();
        try {
            Result<Void> result = paySource(source, record.getOrderNo(), record.getPayNo());
            if (result != null && result.getCode() == 200) {
                log.info("订单支付状态已更新: orderNo={}, payNo={}, source={}",
                        record.getOrderNo(), record.getPayNo(), source);
                return;
            }
            if (isPayConflict(result)) {
                log.error("支付成功但订单状态/支付冲突，触发自动退款: orderNo={}, payNo={}, source={}, result={}",
                        record.getOrderNo(), record.getPayNo(), source, result);
                refundAfterConflict(record);
                return;
            }
            log.error("通知订单服务返回非预期错误，发送 MQ 补偿: orderNo={}, payNo={}, source={}, result={}",
                    record.getOrderNo(), record.getPayNo(), source, result);
            sendCompensation(source, record.getOrderNo(), record.getPayNo());
        } catch (Exception e) {
            log.error("通知订单服务失败，发送 MQ 补偿: orderNo={}, payNo={}, source={}",
                    record.getOrderNo(), record.getPayNo(), source, e);
            sendCompensation(source, record.getOrderNo(), record.getPayNo());
        }
    }

    private Result<Void> paySource(int source, String orderNo, String payNo) {
        return source == SOURCE_SECKILL
                ? seckillFeignClient.payByOrderNo(orderNo, payNo)
                : orderFeignClient.payByOrderNo(orderNo, payNo);
    }

    /**
     * 判断下游支付回写返回是否属于不可重试的业务冲突（需要直接退款而非无限重投）。
     */
    public static boolean isPayConflict(Result<?> result) {
        if (result == null) {
            return false;
        }
        int code = result.getCode();
        return code == ResultCode.ORDER_STATUS_ERROR.getCode()
                || code == ResultCode.ORDER_PAY_CONFLICT.getCode()
                || code == ResultCode.ORDER_NOT_FOUND.getCode();
    }

    /**
     * 订单状态冲突时的自动退款（如订单已超时取消、或同一订单重复发起支付导致第二笔冲突）。
     *
     * <p>注意：此处<b>不能</b>调用下游 {@code refundSource}——冲突意味着订单并未被本笔支付置为「已支付」
     * （例如原本就是已取消态、库存早已回补，或已被另一笔支付单支付成功），调下游退款只会误退有效订单或因状态机拒绝而失败。
     * 正确做法是仅退回本笔支付侧资金并把本条支付流水置为已退款(3)。
     */
    private void refundAfterConflict(PayRecord record) {
        refundAfterConflict(record.getPayNo(), record.getOrderNo());
    }

    /**
     * 按 payNo 执行支付冲突自动退款（同时供 {@link PaymentSuccessConsumer} 在 MQ 补偿遇到业务冲突时调用）。
     */
    public void refundAfterConflict(String payNo, String orderNo) {
        String targetPayNo = (payNo == null || payNo.isBlank()) ? null : payNo.trim();
        if (targetPayNo == null) {
            // 兼容旧版两段式 MQ 消息（无 payNo）：查找该订单可退款的已支付流水
            PayRecord fallback = payRecordMapper.findByOrderNo(orderNo);
            if (fallback == null || !Integer.valueOf(1).equals(fallback.getStatus())) {
                log.warn("支付冲突自动退款跳过（未找到可退款流水）: orderNo={}", orderNo);
                return;
            }
            targetPayNo = fallback.getPayNo();
        }
        try {
            // 模拟模式直接标记支付流水已退款；接入真实支付渠道时在此先调渠道原路退款接口
            int refunded = payRecordMapper.markRefunded(targetPayNo);
            log.info("支付冲突自动退款完成: payNo={}, orderNo={}, updated={}",
                    targetPayNo, orderNo, refunded);
        } catch (Exception e) {
            log.error("支付冲突自动退款失败，需人工介入: payNo={}, orderNo={}",
                    targetPayNo, orderNo, e);
        }
    }

    private void sendCompensation(int source, String orderNo, String payNo) {
        try {
            String payload = (payNo == null || payNo.isBlank())
                    ? source + ":" + orderNo
                    : source + ":" + orderNo + ":" + payNo;
            rocketMQTemplate.syncSend("payment-success-topic", payload);
        } catch (Exception mqErr) {
            log.error("MQ 补偿消息发送失败: orderNo={}, payNo={}", orderNo, payNo, mqErr);
        }
    }

    // ==================== 退款 ====================

    /**
     * 管理员退款：只允许已支付（status=1）的流水退款，重复调用幂等。
     */
    public void refund(String orderNo, String reason) {
        PayRecord record = payRecordMapper.findByOrderNo(orderNo);
        if (record == null) {
            throw new BusinessException(400, "支付记录不存在");
        }
        if (Integer.valueOf(3).equals(record.getStatus())) {
            return;
        }
        if (!Integer.valueOf(1).equals(record.getStatus())) {
            throw new BusinessException(400, "只有已支付的订单可以退款");
        }
        int source = record.getOrderSource() == null ? SOURCE_ORDER : record.getOrderSource();
        refundSource(source, orderNo);
        payRecordMapper.markRefunded(record.getPayNo());
        log.info("退款完成: orderNo={}, payNo={}, source={}, reason={}", orderNo, record.getPayNo(), source, reason);
    }

    private void refundSource(int source, String orderNo) {
        Result<Void> result = source == SOURCE_SECKILL
                ? seckillFeignClient.refundByOrderNo(orderNo)
                : orderFeignClient.refundByOrderNo(orderNo);
        if (result == null || result.getCode() != 200) {
            throw new BusinessException(500, "下游退款失败: orderNo=" + orderNo);
        }
    }

    // ==================== 签名 / 工具 ====================

    private String hmacSign(String payNo, String tradeNo, String tradeStatus, String totalAmount) {
        return hmacHex(payNo + "|" + tradeNo + "|" + tradeStatus + "|" + totalAmount);
    }

    private boolean hmacVerify(String payNo, String tradeNo, String tradeStatus,
                               String totalAmount, String expected) {
        if (payNo == null || tradeNo == null || tradeStatus == null
                || totalAmount == null || expected == null) {
            return false;
        }
        return java.security.MessageDigest.isEqual(
                expected.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                hmacHex(payNo + "|" + tradeNo + "|" + tradeStatus + "|" + totalAmount)
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private String hmacHex(String data) {
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(
                    payConfig.getMockSecret().getBytes(java.nio.charset.StandardCharsets.UTF_8), "HmacSHA256"));
            return java.util.HexFormat.of().formatHex(
                    mac.doFinal(data.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new BusinessException(500, "HMAC 计算失败", e);
        }
    }

    private String htmlEscape(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }
}
