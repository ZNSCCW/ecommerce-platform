-- ==========================================================
-- V2：安全加固 + 下单幂等
-- 全新环境直接跑 docs/init.sql 即可（已包含本文件所有变更）；
-- 已有环境按顺序执行本脚本，执行前先备份。
-- ==========================================================

-- 1. 订单表：下单幂等键 + (user_id, request_id) 唯一索引
--    没有索引时并发重复请求仍会插入两笔；MySQL 唯一索引允许多个 NULL，
--    所以不带 Idempotency-Key 的老客户端不受影响。
USE `db_order`;
ALTER TABLE `t_order`
    ADD COLUMN `request_id` varchar(64) DEFAULT NULL COMMENT '下单幂等键（客户端 Idempotency-Key）' AFTER `remark`;
ALTER TABLE `t_order`
    ADD UNIQUE KEY `uk_user_request` (`user_id`, `request_id`);

-- 2. 支付流水：trade_no 改为唯一索引，作为回调幂等的数据库兜底
--    执行前先查重复：SELECT trade_no, COUNT(*) FROM t_pay_record
--                    WHERE trade_no IS NOT NULL GROUP BY trade_no HAVING COUNT(*) > 1;
USE `db_payment`;
ALTER TABLE `t_pay_record` DROP INDEX `idx_trade_no`;
ALTER TABLE `t_pay_record` ADD UNIQUE KEY `uk_trade_no` (`trade_no`);

-- 3. 说明：本次还调整了应用层代码（内部接口鉴权、支付金额校验、事务边界），
--    无需额外 DDL。部署时需为所有服务注入同一个 INTERNAL_API_KEY 环境变量。
