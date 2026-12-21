# 功能测试流程

> 所有请求通过 Gateway（`http://localhost:8080`）。  
> 所有 curl 命令均写在一行，可直接复制到 CMD 执行。  
> 2026-10 起网关加了统一鉴权：白名单之外的接口没带有效 token 会被**网关**直接 401，
> 不会再转发到服务。网关的 401 文案是 `未登录 / Token无效 / Token已失效`，
> 服务侧 JwtAuthFilter 的文案是 `未登录或Token已过期`——排查时先看是哪一个。

测试前确保：
- 中间件已启动：`docker compose up -d`
- 所有服务已启动：`start-all.bat`（或逐个 java -jar）
- 数据库已初始化：Navicat 运行 `docs/init.sql`

---

## 1. 网关统一鉴权（先跑这个）

> 网关白名单见 `gateway/src/main/resources/application.yml` 的 `gateway.auth.whitelist`。
> 白名单里只有：注册/登录/刷新、商品前台只读、秒杀活动与库存查询、支付回调、actuator。
> 内部接口已统一迁至 `/internal/**`（包括商品服务 `/internal/product/**`），网关对含 `/internal/` 的路径硬拒绝 403 并无条件剥离 `X-Internal-Token` 头。

### 1.1 白名单接口匿名可访问 → 200

```cmd
curl -s "http://localhost:8080/api/product/spu/page?page=1&size=1"
```
返回商品 JSON（`code:200`），不是 401。

```cmd
curl -s http://localhost:8080/api/seckill/activities
```

### 1.2 受保护接口不带 token → 401（网关拦截）

```cmd
curl -s http://localhost:8080/api/user/info
```
返回 `{"code":401,"msg":"未登录","data":null}`。

```cmd
curl -s -X POST http://localhost:8080/api/seckill -H "Content-Type: application/json" -d "{\"activityId\":1,\"skuId\":1}"
```
返回 `{"code":401,"msg":"未登录","data":null}`。

### 1.3 内部接口不会被外部访问 → 403（网关硬拦截）

```cmd
curl -s http://localhost:8080/internal/product/sku/1
```

即使带上普通用户 token 或伪造 `X-Internal-Token` 头，经由网关访问任何含 `/internal/` 的路径都会被 `GatewayAuthFilter` 硬拒绝返回 403；
内网直连服务端口访问 `/internal/**` 时，则由 `InternalApiKeyFilter` 校验服务间共享密钥 `X-Internal-Token`，缺头/错头返回 `{"code":401,"msg":"内部接口鉴权失败"}`。

### 1.4 refresh token 不能当 access 用 → 401

用登录返回的 `refreshToken` 当 access token 请求：

```cmd
curl -s http://localhost:8080/api/user/info -H "Authorization: Bearer <refreshToken>"
```
返回 `{"code":401,"msg":"Token无效",...}`——网关额外校验了 `type=access`，否则 7 天的 refresh 等于把会话有效期放大 14 倍。

### 1.5 登出后 token 立即失效（Redis 黑名单）

```cmd
curl -s -X POST http://localhost:8080/api/user/logout -H "Authorization: Bearer <accessToken>" -H "Content-Type: application/json" -d "{\"refreshToken\":\"<refreshToken>\"}"
```

```cmd
curl -s http://localhost:8080/api/user/info -H "Authorization: Bearer <accessToken>"
```
返回 `{"code":401,"msg":"Token已失效",...}`。

### 1.6 伪造 X-User-Id 无效

```cmd
curl -s http://localhost:8080/api/user/info -H "Authorization: Bearer <accessToken>" -H "X-User-Id: 999"
```
返回的仍是 token 对应的用户——网关会先删掉客户端自带的 `X-User-Id`，再写入验签得到的 userId。

---

## 2. 注册与登录

```bash
curl -s -X POST http://localhost:8080/api/user/register -H "Content-Type: application/json" -d "{\"username\":\"alice\",\"password\":\"123456\"}"
```

```bash
curl -s -X POST http://localhost:8080/api/user/login -H "Content-Type: application/json" -d "{\"username\":\"alice\",\"password\":\"123456\"}"
```

返回结果：
```json
{"code":200,"msg":"success","data":{"accessToken":"eyJ...","refreshToken":"eyJ...","userId":2,"username":"alice"}}
```

保存 Token（CMD）：
```cmd
set TOKEN=eyJ...（粘贴 accessToken）
```

### 越权防护验证

```bash
curl -s http://localhost:8080/api/user/3 -H "Authorization: Bearer %TOKEN%"
```
应返回 403（alice 不能查 bob 的信息）。

### 刷新 Token

```bash
curl -s -X POST http://localhost:8080/api/user/refresh -H "Content-Type: application/json" -d "{\"refreshToken\":\"粘贴refreshToken\"}"
```

---

## 3. 商品浏览

```bash
curl -s "http://localhost:8080/api/product/spu/page?page=1&size=10"
```

```bash
curl -s http://localhost:8080/api/product/spu/1
```

```bash
curl -s http://localhost:8080/api/product/category/tree
```

### ES 搜索

```bash
curl -s -X POST http://localhost:8080/api/product/search -H "Content-Type: application/json" -d "{\"keyword\":\"iPhone\",\"page\":1,\"size\":10}"
```

```bash
curl -s -X POST http://localhost:8080/api/product/search -H "Content-Type: application/json" -d "{\"keyword\":\"iPhone\",\"minPrice\":5000,\"maxPrice\":10000,\"sortBy\":\"price_asc\"}"
```

---

## 4. 订单流程

### 创建订单（记为订单 A）

```bash
curl -s -X POST http://localhost:8080/api/order -H "Content-Type: application/json" -H "Authorization: Bearer %TOKEN%" -d "{\"items\":[{\"skuId\":1,\"quantity\":1}]}"
```

返回 `data.id` 为订单 A 的 id、`data.orderNo` 为订单号。

### 查询订单（订单 A）

```bash
curl -s http://localhost:8080/api/order/<订单A的id> -H "Authorization: Bearer %TOKEN%"
```

```bash
curl -s "http://localhost:8080/api/order/page?page=1&size=10" -H "Authorization: Bearer %TOKEN%"
```

### 取消订单（订单 A，须在待支付状态）

> ⚠️ 状态机只允许「待支付」订单取消；**已支付订单取消会返回 `3002 订单状态异常`**（退款属另一流程）。取消成功会 Feign 恢复库存。

```bash
curl -s -X POST http://localhost:8080/api/order/<订单A的id>/cancel -H "Authorization: Bearer %TOKEN%" -d "reason=不想要了"
```

### 再创建订单（记为订单 B，用于支付演示）

> 订单 A 已取消，支付演示需要一笔「待支付」订单，因此再下一单。
> 请求头建议带 `Idempotency-Key`（任意 UUID）：同一个 key 重复提交只会产生一笔订单，
> 不带也可以，但双击/重试会各下一单。

```bash
curl -s -X POST http://localhost:8080/api/order -H "Content-Type: application/json" -H "Authorization: Bearer %TOKEN%" -H "Idempotency-Key: 9f2c1b7e-4d3a-4f2b-9c1e-000000000001" -d "{\"items\":[{\"skuId\":1,\"quantity\":1}]}"
```

### 模拟支付（订单 B）

> 回调必须带 `createPay` 签发的 HMAC 签名（sign 覆盖 payNo|tradeNo|trade_status|total_amount），否则验签失败返回 `failure`。
> **金额必须等于订单的 payAmount**，且订单必须属于当前用户、处于待支付：原实现不校验，
> 0.01 元也能“支付”8999 元订单；现在会返回 `400 支付金额与订单金额不一致`。

**Step 1：创建支付单**（接口是 `POST /api/payment`，不是 /create；orderNo 填订单 B 的订单号，amount 必须与订单金额一致）

```bash
curl -s -X POST http://localhost:8080/api/payment -H "Content-Type: application/json" -H "Authorization: Bearer %TOKEN%" -d "{\"orderNo\":\"<订单B的orderNo>\",\"amount\":8999.00}"
```

返回 `data.payForm` 是一个 HTML 表单，里面含 `out_trade_no / trade_no / trade_status / total_amount / sign` 五个字段。

**Step 2：模拟回调**（把 payForm 里的值填进来）

```bash
curl -s -X POST "http://localhost:8080/api/payment/notify" -H "Content-Type: application/x-www-form-urlencoded" -d "out_trade_no=<payNo>&trade_no=<tradeNo>&trade_status=TRADE_SUCCESS&total_amount=<金额>&sign=<sign>"
```

返回 `success` 后订单 B 状态变为「已支付」（幂等：重复回调返回 success 不重复处理）。

### 越权支付已修复（回归用例）

> V2 之前 `POST /api/order/{id}/pay` 与 `/api/order/pay-by-order-no` 是 permitAll，
> 任意登录用户都能把别人的订单改成已支付。现在这两个接口已删除：

```bash
curl -s -X POST "http://localhost:8080/api/order/pay-by-order-no?orderNo=<任意订单号>" -H "Authorization: Bearer %TOKEN%"
```

应返回 404（网关无此路由）；直连订单服务 `:8083` 也只会命中 Security 的 authenticated 规则。
支付状态只能由支付服务在 HMAC 验签通过后，走 `POST /internal/order/pay-by-order-no + X-Internal-Token` 修改。

### 退款（管理员）

> 只支持已支付未发货订单（普通单 1→5，秒杀单 1→3），重复调用幂等。
> 秒杀单退款会同时回补 Redis 库存与真实 SKU 库存。

```bash
curl -s -X POST http://localhost:8080/api/payment/refund -H "Content-Type: application/json" -H "Authorization: Bearer <管理员Token>" -d "{\"orderNo\":\"<订单号>\",\"reason\":\"用户申请退款\"}"
```

验证：

```sql
SELECT status FROM db_payment.t_pay_record WHERE order_no = '<订单号>';   -- 3=已退款
SELECT status FROM db_order.t_order WHERE order_no = '<订单号>';          -- 5=已退款（普通单）
SELECT status FROM db_seckill.t_seckill_order WHERE order_no = '<订单号>';-- 3=已退款（秒杀单）
```

---

## 5. 秒杀测试

### 准备数据

在 Navicat 中执行：
```sql
UPDATE db_seckill.t_seckill_activity
SET status = 1,
    start_time = DATE_SUB(NOW(), INTERVAL 1 HOUR),
    end_time = DATE_ADD(NOW(), INTERVAL 1 DAY)
WHERE id = 1;

UPDATE db_seckill.t_seckill_product SET seckill_stock = 10 WHERE activity_id = 1 AND sku_id = 1;
```

### 预热库存

> ⚠️ warm-up 接口限 ADMIN/SUPER_ADMIN（防任意用户刷满库存），**必须用管理员账号登录**拿 token：

```bash
curl -s -X POST http://localhost:8080/api/user/login -H "Content-Type: application/json" -d "{\"username\":\"admin\",\"password\":\"admin123\"}"
```

```bash
curl -s -X POST http://localhost:8080/api/seckill/warm-up/1 -H "Authorization: Bearer <管理员Token>"
```

### 查看活动与库存

```bash
curl -s http://localhost:8080/api/seckill/activities
```

```bash
curl -s http://localhost:8080/api/seckill/stock/1/1
```

### 秒杀

```bash
curl -s -X POST http://localhost:8080/api/seckill -H "Content-Type: application/json" -H "Authorization: Bearer %TOKEN%" -d "{\"activityId\":1,\"skuId\":1}"
```

预期返回：
```json
{"code":200,"msg":"success","data":{"code":1,"msg":"正在排队，请稍后查看订单结果"}}
```

重复秒杀应返回"请勿重复下单"。

### 验证秒杀订单（MQ 异步建单）

秒杀返回"排队中"后，等几秒让 RocketMQ 消费者异步建单，再查库：

```sql
SELECT id, order_no, user_id, activity_id, sku_id, seckill_price, status FROM db_seckill.t_seckill_order;
```

秒杀订单 `status=0`（待支付），同时商品真实库存被 Feign 扣减。

### 秒杀订单支付

秒杀单与普通单分表，但支付接口不变（服务端按订单号自动路由）：

```bash
curl -s -X POST http://localhost:8080/api/payment -H "Content-Type: application/json" -H "Authorization: Bearer %TOKEN%" -d "{\"orderNo\":\"<t_seckill_order.order_no>\",\"amount\":7999.00}"
```

把返回的 payForm 字段按第 4 节的方式 POST 到 `/api/payment/notify`，回调成功后：

```sql
SELECT order_no, status, pay_time, stock_deducted FROM db_seckill.t_seckill_order WHERE order_no = '<orderNo>';
SELECT order_no, order_source, status FROM db_payment.t_pay_record WHERE order_no = '<orderNo>';
```

预期 `t_seckill_order.status=1`、`t_pay_record.order_source=1`、`t_pay_record.status=1`。

### 秒杀超时与对账

把订单改成已超时，等对账任务（默认 60s）处理：

```sql
UPDATE db_seckill.t_seckill_order SET expire_time = DATE_SUB(NOW(), INTERVAL 1 MINUTE) WHERE order_no = '<orderNo>';
```

预期：`status=2`、`cancel_reason='支付超时，系统自动取消'`，Redis 库存 +1、真实 SKU 库存回补。

> 延迟消息（30 分钟）和对账任务是双保险；即使 MQ 消息丢了，对账也会按 `expire_time` 取消。
> 消费端「建单后 5 分钟仍未扣真实库存」的异常单也会被对账任务回补，对应 `stock_deducted=0`。

### 重复测试注意事项

> ⚠️ 秒杀成功后 Redis 会写入 `seckill:limit:{activityId}:{skuId}:{userId}`（活动时长 TTL，唯一限购事实源）。**跨轮次重复实测前必须清理**，否则同一用户会一直命中"请勿重复下单"：

```bash
docker exec ecommerce-redis redis-cli DEL "seckill:limit:1:1:2"   # 2 = alice 的 userId
```

同时清理 DB 里的秒杀订单与普通订单，保证从零重测：
```sql
DELETE FROM db_seckill.t_seckill_order;
DELETE FROM db_order.t_order_item; DELETE FROM db_order.t_order;
DELETE FROM db_payment.t_pay_record;
```

---

## 6. 监控面板

| 地址 | 账号 | 用途 |
|------|------|------|
| `http://localhost:8090` | admin / admin123 | Spring Boot Admin |
| `http://localhost:8848/nacos` | — | 服务注册列表 |
| `http://localhost:8088` | — | RocketMQ 消息管理 |
| `http://localhost:5601` | — | Kibana（ES 可视化） |

---

## 常见问题

| 现象 | 原因 | 解决 |
|------|------|------|
| 401 未登录 | Token 过期或未传 | 重新登录，检查 `Authorization: Bearer {token}` 格式 |
| 401 `未登录`（msg 只有三个字） | 被网关拦截：接口不在白名单、或没带 token | 带 token；确认接口是否该匿名访问，要放行就加进 `gateway.auth.whitelist` |
| 401 `未登录或Token已过期` | 请求到了服务，是服务侧 JwtAuthFilter 拒的 | 重新登录；检查 token 是否已登出进黑名单 |
| 503 Service Unavailable | Nacos 未启动或服务未注册 | `docker compose ps` 检查 Nacos，等服务注册完成 |
| 500 服务器内部错误 | MySQL 连不上或表未建 | 检查 MySQL 服务，运行 `init.sql` |
| 秒杀返回排队中但无订单 | RocketMQ 消费者未处理 | 检查 RocketMQ Dashboard 是否有消息堆积 |
| 商品列表为空 | `init.sql` 未执行 | 运行 SQL 脚本，确认 `t_spu` 表有数据 |
