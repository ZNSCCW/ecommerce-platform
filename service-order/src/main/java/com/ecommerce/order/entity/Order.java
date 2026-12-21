package com.ecommerce.order.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

@Data
@TableName("t_order")
public class Order {
    @TableId(type = IdType.AUTO)
    private Long id;

    private String orderNo;

    private Long userId;

    private BigDecimal totalAmount;

    private BigDecimal payAmount;

    /** 0-待支付 1-已支付 2-已发货 3-已完成 4-已取消 5-已退款 */
    private Integer status;

    /** 支付流水号（用于区分同一支付单幂等重试与重复支付冲突） */
    private String payNo;

    private LocalDateTime payTime;

    private LocalDateTime cancelTime;

    private String cancelReason;

    private LocalDateTime expireTime;

    private String remark;

    /** 下单幂等键（客户端 Idempotency-Key），(user_id, request_id) 唯一 */
    private String requestId;

    @TableLogic
    private Integer deleted;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updatedAt;
}
