package com.ecommerce.order.dto;

import lombok.Data;

import java.math.BigDecimal;

/** 内部接口返回给支付服务的订单支付信息（不含明细，最小暴露面） */
@Data
public class OrderPayInfoVO {

    private String orderNo;

    private Long userId;

    private BigDecimal payAmount;

    /** 0-待支付 1-已支付 2-已发货 3-已完成 4-已取消 */
    private Integer status;
}
