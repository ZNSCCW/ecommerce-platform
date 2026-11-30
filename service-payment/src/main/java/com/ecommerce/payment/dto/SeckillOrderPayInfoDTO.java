package com.ecommerce.payment.dto;

import lombok.Data;

import java.math.BigDecimal;

/** 秒杀服务内部接口返回的支付所需信息 */
@Data
public class SeckillOrderPayInfoDTO {

    private String orderNo;

    private Long userId;

    private BigDecimal payAmount;

    /** 0-待支付 1-已支付 2-已取消 3-已退款 */
    private Integer status;
}
