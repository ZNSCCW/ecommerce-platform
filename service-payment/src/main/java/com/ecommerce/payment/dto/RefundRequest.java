package com.ecommerce.payment.dto;

import jakarta.validation.constraints.NotBlank;
import lombok.Data;

/** 退款请求（管理员） */
@Data
public class RefundRequest {

    @NotBlank(message = "订单号不能为空")
    private String orderNo;

    private String reason;
}
