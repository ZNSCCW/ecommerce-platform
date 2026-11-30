package com.ecommerce.payment.service;

import cn.hutool.core.lang.Snowflake;
import cn.hutool.core.util.IdUtil;
import com.ecommerce.common.BusinessException;
import com.ecommerce.common.Result;
import com.ecommerce.payment.config.PayConfig;
import com.ecommerce.payment.dto.OrderPayInfoDTO;
import com.ecommerce.payment.dto.PayRequest;
import com.ecommerce.payment.dto.PayResponse;
import com.ecommerce.payment.entity.PayRecord;
import com.ecommerce.payment.feign.OrderFeignClient;
import com.ecommerce.payment.mapper.PayRecordMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentService {

    private static final Snowflake SNOWFLAKE = IdUtil.getSnowflake(1, 3);
    private static final String TRADE_SUCCESS = "TRADE_SUCCESS";

    private final PayConfig payConfig;
    private final PayRecordMapper payRecordMapper;
    private final OrderFeignClient orderFeignClient;
    private final RocketMQTemplate rocketMQTemplate;

    /**
     * 创建支付。
     *
     * <p>安全约束（原实现缺失）：金额与订单号完全由客户端传入，从不核对订单——
     * 攻击者可以用 0.01 元支付 8999 元订单，或替别人的订单付款。
     * 现在先调订单服务内部接口核对归属、金额和状态，再落支付流水。
     */
    public PayResponse createPay(PayRequest request, Long userId) {
        if (!payConfig.isMockMode()) {
            throw new BusinessException(500, "未集成真实支付宝：pay.mock-mode=false 但 alipay-sdk 未启用。"
                    + "学习环境请设置 pay.mock-mode=true 使用模拟支付；"
                    + "正式集成请按 PayConfig 注释引入 alipay-sdk 并填沙箱凭证");
        }

        OrderPayInfoDTO order = validateOrder(request, userId);
        BigDecimal amount = order.getPayAmount().setScale(2, RoundingMode.HALF_UP);

        String payNo = String.valueOf(SNOWFLAKE.nextId());
        PayRecord record = new PayRecord();
        record.setPayNo(payNo);
        record.setOrderNo(order.getOrderNo());
        record.setUserId(userId);
        record.setPayAmount(amount);
        record.setPayChannel(request.getChannel() != null ? request.getChannel() : 1);
        record.setStatus(0);
        payRecordMapper.insert(record);

        // 模拟支付表单（集成真实支付宝时替换为 AlipayTradePagePayRequest）
        String tradeNo = "MOCK" + System.currentTimeMillis();
        String totalAmount = amount.toPlainString();
        // 对回调参数做 HMAC 签名：handleNotify 验签通过才允许更新状态，防止伪造回调
        // 签名必须覆盖 trade_status，否则攻击者可篡改该字段而签名仍有效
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

        log.info("支付创建成功（模拟模式）: payNo={}, orderNo={}, amount={}", payNo, order.getOrderNo(), totalAmount);

        return PayResponse.builder()
                .payNo(payNo)
                .orderNo(order.getOrderNo())
                .amount(totalAmount)
                .payForm(mockForm)
                .qrCode("http://mock-qr-code")
                .build();
    }

    /**
     * 向订单服务确认：订单存在、属于当前用户、金额一致、仍处于待支付。
     * 任一不满足都拒绝创建支付，避免"付了钱但订单不是你的 / 金额不对"。
     */
    private OrderPayInfoDTO validateOrder(PayRequest request, Long userId) {
        Result<OrderPayInfoDTO> result;
        try {
            result = orderFeignClient.getByOrderNo(request.getOrderNo());
        } catch (Exception e) {
            log.error("查询订单失败: orderNo={}", request.getOrderNo(), e);
            throw new BusinessException(503, "订单服务暂不可用，请稍后重试");
        }
        if (result == null || result.getData() == null) {
            throw new BusinessException(400, "订单不存在");
        }
        OrderPayInfoDTO order = result.getData();
        if (!userId.equals(order.getUserId())) {
            throw new BusinessException(403, "无权支付该订单");
        }
        if (order.getStatus() == null || order.getStatus() != 0) {
            throw new BusinessException(400, "订单状态不允许支付");
        }
        BigDecimal amount = request.getAmount().setScale(2, RoundingMode.HALF_UP);
        if (order.getPayAmount() == null || amount.compareTo(order.getPayAmount().setScale(2, RoundingMode.HALF_UP)) != 0) {
            throw new BusinessException(400, "支付金额与订单金额不一致");
        }
        return order;
    }

    /**
     * 处理支付回调通知。
     *
     * <p>幂等：以 trade_no 去重 + {@code UPDATE ... WHERE status = 0} 原子迁移，
     * 多实例并发回调也只会有一个成功，不再依赖 {@code synchronized(this)}。
     */
    public String handleNotify(Map<String, String> params) {
        String payNo = params.get("out_trade_no");
        String tradeNo = params.get("trade_no");
        String tradeStatus = params.get("trade_status");
        String sign = params.get("sign");

        // 验签：模拟模式回调必须携带 createPay 签发的 HMAC 签名。
        // 未验签前任何参数都不可信，验签失败一律拒绝更新支付状态（防伪造回调）
        if (!hmacVerify(payNo, tradeNo, tradeStatus, params.get("total_amount"), sign)) {
            log.warn("支付回调验签失败，拒绝更新: payNo={}, tradeNo={}", payNo, tradeNo);
            return "failure";
        }

        log.info("支付回调: payNo={}, tradeNo={}, status={}", payNo, tradeNo, tradeStatus);

        if (!TRADE_SUCCESS.equals(tradeStatus)) {
            return "success";
        }

        // 幂等处理：按 trade_no 去重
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

        int updated;
        try {
            updated = payRecordMapper.markPaid(payNo, tradeNo);
        } catch (DuplicateKeyException e) {
            // trade_no 唯一索引兜底：同一笔交易已被并发回调处理
            log.info("回调并发重复，已按幂等处理: tradeNo={}", tradeNo);
            return "success";
        }
        if (updated == 0) {
            return "success";
        }

        // Feign 调用放在状态更新之后、事务之外，避免长事务占连接
        notifyOrderService(record.getOrderNo());
        return "success";
    }

    /** 用配置的 mockSecret 对回调参数做 HMAC-SHA256 签名（覆盖 payNo|tradeNo|tradeStatus|totalAmount） */
    private String hmacSign(String payNo, String tradeNo, String tradeStatus, String totalAmount) {
        return hmacHex(payNo + "|" + tradeNo + "|" + tradeStatus + "|" + totalAmount);
    }

    /** 恒定时间比较签名，防时序攻击；任一参数缺失即拒绝 */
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

    /** HTML 转义，防止表单值注入 HTML（XSS 向量） */
    private String htmlEscape(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }

    private void notifyOrderService(String orderNo) {
        try {
            Result<Void> result = orderFeignClient.payByOrderNo(orderNo);
            if (result != null && result.getCode() == 200) {
                log.info("订单支付状态已更新: orderNo={}", orderNo);
            } else {
                log.error("订单服务更新支付状态失败: orderNo={}, result={}", orderNo, result);
            }
        } catch (Exception e) {
            log.error("Feign 调用订单服务失败", e);
            // MQ 补偿
            try {
                rocketMQTemplate.syncSend("payment-success-topic", orderNo);
            } catch (Exception mqErr) {
                log.error("MQ 补偿消息发送失败", mqErr);
            }
        }
    }
}
