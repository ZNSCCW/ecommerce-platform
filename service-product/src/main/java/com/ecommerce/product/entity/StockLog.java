package com.ecommerce.product.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 库存变动幂等流水表（t_stock_log）。
 *
 * <p>配合唯一索引 {@code uk_order_sku_op (order_no, sku_id, op_type)}，
 * 保证同一业务单号对同一 SKU 的扣减或回补只生效一次，防止 MQ / Outbox 重投造成双扣或双补。
 */
@Data
@TableName("t_stock_log")
public class StockLog {

    public static final int OP_DEDUCT = 1;
    public static final int OP_RESTORE = 2;

    @TableId(type = IdType.AUTO)
    private Long id;

    private String orderNo;

    private Long skuId;

    /** 1-扣减 2-回补 */
    private Integer opType;

    private Integer quantity;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;
}
