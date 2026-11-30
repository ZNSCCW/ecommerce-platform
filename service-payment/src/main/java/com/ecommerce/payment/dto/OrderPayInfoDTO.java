package com.ecommerce.payment.dto;

import lombok.Data;

import java.math.BigDecimal;

/** 订单服务内部接口返回的支付所需信息 */
@Data
public class OrderPayInfoDTO {

    private String orderNo;

    private Long userId;

    private BigDecimal payAmount;

    /** 0-待支付 1-已支付 2-已发货 3-已完成 4-已取消 */
    private Integer status;
}
