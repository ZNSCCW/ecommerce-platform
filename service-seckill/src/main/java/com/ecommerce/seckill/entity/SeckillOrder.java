package com.ecommerce.seckill.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 秒杀订单表（秒杀成功生成的订单）。
 *
 * <p>与普通订单分表存放：秒杀单的价格、库存来源都与普通单不同，
 * 支付服务通过 {@code order_source=1} 路由到秒杀服务。
 */
@Data
@TableName("t_seckill_order")
public class SeckillOrder {

    public static final int PENDING = 0;
    public static final int PAID = 1;
    public static final int CANCELED = 2;
    public static final int REFUNDED = 3;

    @TableId(type = IdType.AUTO)
    private Long id;

    private String orderNo;

    private Long userId;

    private Long activityId;

    private Long skuId;

    private BigDecimal seckillPrice;

    private Integer quantity;

    /** 0-待支付 1-已支付 2-已取消 3-已退款 */
    private Integer status;

    /** 真实 SKU 库存是否已扣减：0-未扣 1-已扣；用于消费重试、支付门禁与失败补偿 */
    private Integer stockDeducted;

    /** 支付流水号（用于区分同一支付单幂等重试与重复支付冲突） */
    private String payNo;

    private LocalDateTime payTime;

    private LocalDateTime cancelTime;

    private String cancelReason;

    private LocalDateTime expireTime;

    @TableLogic
    private Integer deleted;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updatedAt;
}
