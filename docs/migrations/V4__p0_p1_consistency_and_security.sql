-- ==========================================================
-- V4：P0/P1 一致性与安全加固
-- 全新环境直接执行 docs/init.sql；已有环境按顺序执行本文件，执行前先备份。
-- ==========================================================

-- 1. 商品服务：新增库存变动幂等流水表（按 order_no + sku_id + op_type 去重）
USE `db_product`;
CREATE TABLE IF NOT EXISTS `t_stock_log` (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '流水ID',
  `order_no` varchar(64) NOT NULL COMMENT '业务单号（普通订单号/秒杀订单号）',
  `sku_id` bigint NOT NULL COMMENT 'SKU ID',
  `op_type` tinyint NOT NULL COMMENT '操作类型：1-扣减 2-回补',
  `quantity` int NOT NULL COMMENT '变动数量',
  `created_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_order_sku_op` (`order_no`, `sku_id`, `op_type`),
  KEY `idx_sku_id` (`sku_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='库存变动幂等流水表';

-- 2. 订单服务：记录支付流水号 pay_no，支持同一 pay_no 幂等与不同 pay_no 冲突退款
USE `db_order`;
ALTER TABLE `t_order`
    ADD COLUMN `pay_no` varchar(32) DEFAULT NULL COMMENT '支付流水号（用于区分同一支付单幂等重试与重复支付冲突）' AFTER `status`;

-- 3. 秒杀服务：记录 pay_no + 将唯一索引粒度从 (user_id, activity_id) 统一为 (user_id, activity_id, sku_id)
USE `db_seckill`;
ALTER TABLE `t_seckill_order`
    ADD COLUMN `pay_no` varchar(32) DEFAULT NULL COMMENT '支付流水号（用于区分同一支付单幂等重试与重复支付冲突）' AFTER `stock_deducted`,
    DROP INDEX `uk_user_activity`,
    ADD UNIQUE KEY `uk_user_activity_sku` (`user_id`, `activity_id`, `sku_id`);
