-- ==========================================================
-- V3：秒杀订单接入支付/超时/退款，支付单支持订单来源，Outbox 支持多实例
-- 全新环境直接执行 docs/init.sql；已有环境按顺序执行本文件。
-- ==========================================================

-- 1. 秒杀订单：支付、取消、退款、超时对账所需字段
USE `db_seckill`;
ALTER TABLE `t_seckill_order`
    ADD COLUMN `stock_deducted` tinyint NOT NULL DEFAULT '0' COMMENT '真实SKU库存是否已扣：0-未扣 1-已扣' AFTER `status`,
    ADD COLUMN `pay_time` datetime DEFAULT NULL COMMENT '支付时间' AFTER `stock_deducted`,
    ADD COLUMN `cancel_time` datetime DEFAULT NULL COMMENT '取消时间' AFTER `pay_time`,
    ADD COLUMN `cancel_reason` varchar(255) DEFAULT NULL COMMENT '取消原因' AFTER `cancel_time`,
    ADD COLUMN `expire_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '支付超时时间' AFTER `cancel_reason`,
    ADD KEY `idx_status_expire` (`status`, `expire_time`);

-- 已有历史待支付单会被对账任务按 expire_time 取消，符合预期；
-- 若不想动历史数据，先执行：
-- UPDATE db_seckill.t_seckill_order SET expire_time = DATE_ADD(NOW(), INTERVAL 30 MINUTE) WHERE status = 0;

-- 2. 本地消息表：抢占实例 + 租约，避免多实例重复投递
USE `db_seckill`;
ALTER TABLE `t_seckill_outbox`
    ADD COLUMN `claimed_by` varchar(64) DEFAULT NULL COMMENT '投递实例ID' AFTER `retry_count`,
    ADD COLUMN `lease_until` datetime DEFAULT NULL COMMENT '租约到期时间' AFTER `claimed_by`,
    ADD KEY `idx_status_lease` (`status`, `lease_until`);

-- 3. 支付流水：记录订单来源，回调/退款据此路由到订单服务或秒杀服务
USE `db_payment`;
ALTER TABLE `t_pay_record`
    ADD COLUMN `order_source` tinyint NOT NULL DEFAULT '0' COMMENT '订单来源：0-普通订单 1-秒杀订单' AFTER `order_no`;

-- 4. 普通订单状态增加 5-已退款（仅注释变更）
ALTER TABLE `db_order`.`t_order`
    MODIFY COLUMN `status` tinyint NOT NULL DEFAULT '0'
    COMMENT '状态：0-待支付 1-已支付 2-已发货 3-已完成 4-已取消 5-已退款';
