package com.ecommerce.seckill.dto;

import lombok.Data;

import java.math.BigDecimal;

/** 秒杀订单支付信息（返回给支付服务做校验） */
@Data
public class SeckillOrderPayInfoVO {

    private String orderNo;

    private Long userId;

    private BigDecimal payAmount;

    /** 0-待支付 1-已支付 2-已取消 3-已退款 */
    private Integer status;
}
