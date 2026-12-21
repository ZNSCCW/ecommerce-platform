# 微服务电商平台

[![CI](https://github.com/ZNSCCW/ecommerce-platform/actions/workflows/ci.yml/badge.svg)](https://github.com/ZNSCCW/ecommerce-platform/actions/workflows/ci.yml)
[![Java](https://img.shields.io/badge/Java-17-007396?logo=openjdk&logoColor=white)](https://openjdk.org/projects/jdk/17/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.2.5-6DB33F?logo=springboot&logoColor=white)](https://spring.io/projects/spring-boot)
[![License](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

> 基于 Spring Boot 3.2 + Spring Cloud Alibaba 的微服务电商平台，覆盖用户、商品、订单、秒杀、支付五条核心链路。
> 关注高并发下的库存正确性、服务间最终一致性与可运维性，附带压测方案、实测数据与故障复盘。

---

## 目录

- [架构图](#架构图)
- [技术栈](#技术栈)
- [模块说明](#模块说明)
- [快速启动](#快速启动)
- [接口概览](#接口概览)
- [项目亮点](#项目亮点)
- [实测验证](#实测验证)
- [踩坑与修复记录](#踩坑与修复记录)
- [压测数据](#压测数据)

---

## 架构图

```mermaid
graph TB
    Client[用户/前端] --> Gateway[Gateway 网关 :8080]
    
    subgraph 注册中心
        Nacos[Nacos Server :8848]
    end
    
    subgraph 中间件
        MySQL[(MySQL :3306)]
        Redis[(Redis :6379)]
        ES[(Elasticsearch :9200)]
        RMQ[RocketMQ :9876]
    end
    
    Gateway --> User[用户服务 :8081]
    Gateway --> Product[商品服务 :8082]
    Gateway --> Order[订单服务 :8083]
    Gateway --> Seckill[秒杀服务 :8084]
    Gateway --> Payment[支付服务 :8085]
    
    User --> MySQL
    User --> Redis
    
    Product --> MySQL
    Product --> Redis
    Product --> ES
    
    Order --> MySQL
    Order --> RMQ
    Order --> Product
    
    Seckill --> MySQL
    Seckill --> Redis
    Seckill --> RMQ
    Seckill --> Product
    
    Payment --> MySQL
    Payment --> RMQ
    Payment --> Order
    Payment --> Seckill
    
    Admin[Spring Boot Admin :8090] --> User
    Admin --> Product
    Admin --> Order
    Admin --> Seckill
    Admin --> Payment
    
    Nacos -.-> User
    Nacos -.-> Product
    Nacos -.-> Order
    Nacos -.-> Seckill
    Nacos -.-> Payment
    Nacos -.-> Gateway
    Nacos -.-> Admin
```

---

## 技术栈

| 层级 | 技术 | 版本 |
|------|------|------|
| 框架 | Spring Boot | 3.2.5 |
| JDK | Oracle JDK | 17+ |
| 微服务 | Spring Cloud Alibaba | 2023.0.1 |
| 注册中心 | Nacos | 2.3.0（只用 discovery，未接配置中心） |
| 网关 | Spring Cloud Gateway | — |
| ORM | MyBatis-Plus | 3.5.5 |
| 数据库 | MySQL | 8.0 |
| 缓存 | Redis | 7.0 |
| 搜索 | Elasticsearch | 7.17 |
| 消息队列 | RocketMQ | 5.1.4 |
| 分布式锁 | Redisson | 3.29 |
| 服务容错 | Sentinel | — |
| 监控 | Spring Boot Admin | 3.2.3 |
| 工具集 | Hutool | 5.8 |
| JWT | JJWT | 0.12 |

---

## 模块说明

| 模块 | 端口 | 说明 |
|------|------|------|
| `gateway` | 8080 | 统一网关：路由转发、跨域、统一鉴权（白名单 + JWT 验签 + Redis 黑名单，失败直接 401） |
| `common` | — | 公共模块：响应体、异常、JWT 工具、统一鉴权过滤器基类、内部接口密钥校验、配置 |
| `ecommerce-admin` | 8090 | Spring Boot Admin 监控面板 |
| `service-user` | 8081 | 用户服务：注册/登录/JWT/RBAC（角色/权限表 + `@PreAuthorize`） |
| `service-product` | 8082 | 商品服务：CRUD/ES搜索/Redis缓存（写接口 ADMIN） |
| `service-order` | 8083 | 订单服务：状态机/Feign/延迟取消/下单幂等 |
| `service-seckill` | 8084 | 秒杀服务：Redis+Lua/MQ削峰/Outbox 租约/超时对账/退款 |
| `service-payment` | 8085 | 支付服务：双订单来源路由/回调 HMAC 验签/原子幂等/退款 |

---

## 快速启动

### 前置条件

- JDK 17+
- Maven 3.9+
- Docker Desktop（用于运行中间件）
- Navicat（管理 MySQL，可选）

### 1. 启动中间件

```bash
# 启动所有中间件（第一次会拉取镜像，较慢）
docker compose -f ecommerce-platform/docker-compose.yml up -d

# 确认全部 running
docker compose ps
```

> ⚠️ **本机环境注意事项**（踩坑总结，见文末[踩坑与修复记录](#踩坑与修复记录)）：
> 1. **本机已装 MySQL 占 3306 端口**时，docker 里的 `mysql` 容器会起不来——本项目服务写死连 `localhost:3306`，**直接用本机 MySQL 即可**（docker 只跑 redis/nacos/rocketmq/es/kibana）。以后启动中间件用：
>    ```bash
>    docker compose up -d redis nacos rmq-namesrv rmq-broker rmq-dashboard elasticsearch kibana
>    ```
> 2. **RocketMQ broker 首次启动报 `NullPointerException`（假象）**：根因是 Docker Desktop 的 named volume 挂载点属主为 root、broker 以 rocketmq 用户运行无写权限。重建 volume 后需执行一次：
>    ```bash
>    docker run --rm -v ecommerce-platform_broker-data://home/rocketmq/store --user root apache/rocketmq:5.1.4 chown -R rocketmq:rocketmq //home/rocketmq/store
>    ```
> 3. **不要重复启动多套服务**：`start-all.bat` 和手动 `java -jar` 会各自拉起一套进程，秒杀服务的 Redisson 锁跨实例互斥会导致随机"请勿重复下单"。

### 2. 初始化数据库

用 Navicat 连接 `localhost:3306`（root / 123456），运行：

```
文件 → 运行SQL文件 → 选择 docs/init.sql → 执行
```

### 3. 启动服务

**方式一：一键启动（推荐）**

```bash
cd ecommerce-platform
start-all.bat
```

会自动编译 + 依次启动所有服务，按任意键关闭全部。

**方式二：逐个启动**

按顺序启动（Nacos 就绪后）：

```bash
# 编译全部模块
mvn -f ecommerce-platform/pom.xml clean package -DskipTests

# 启动各个服务（每个开一个终端，或使用 IDE 启动类）
java -jar ecommerce-platform/ecommerce-admin/target/ecommerce-admin-1.0.0.jar
java -jar ecommerce-platform/gateway/target/gateway-1.0.0.jar
java -jar ecommerce-platform/service-user/target/service-user-1.0.0.jar
java -jar ecommerce-platform/service-product/target/service-product-1.0.0.jar
java -jar ecommerce-platform/service-order/target/service-order-1.0.0.jar
java -jar ecommerce-platform/service-seckill/target/service-seckill-1.0.0.jar
java -jar ecommerce-platform/service-payment/target/service-payment-1.0.0.jar
```

> **部署前必须改的配置**：`JWT_SECRET`（Token 签名密钥）、`INTERNAL_API_KEY`（服务间内部接口密钥）、
> `PAY_MOCK_SECRET`（模拟支付回调 HMAC 签名密钥，正式集成支付宝后移除）、以及各服务 `application.yml` 里的 MySQL 口令。
> 四者都有开发默认值，直接用等于没设防。多实例部署时还需分别配置 `SNOWFLAKE_WORKER_ID` / `SNOWFLAKE_DATACENTER_ID`。

### 4. 验证

| 地址 | 说明 |
|------|------|
| `http://localhost:8080` | 网关 |
| `http://localhost:8848/nacos` | Nacos 控制台（服务注册列表） |
| `http://localhost:8090` | Admin 监控面板（admin/admin123） |
| `http://localhost:8088` | RocketMQ Dashboard |
| `http://localhost:5601` | Kibana |

---

## 接口概览

所有请求通过 Gateway（`:8080`）转发，Prefix 统一为 `/api`。

### 用户服务

| 方法 | 路径 | 说明 | 需登录 |
|------|------|------|--------|
| POST | `/api/user/register` | 注册 | ❌ |
| POST | `/api/user/login` | 登录 | ❌ |
| POST | `/api/user/refresh` | 刷新 Token | ❌ |
| POST | `/api/user/logout` | 登出 | ✅ |
| GET | `/api/user/info` | 当前用户信息 | ✅ |

### 商品服务

| 方法 | 路径 | 说明 | 需登录 |
|------|------|------|--------|
| GET | `/api/product/spu/page` | 商品分页 | ❌ |
| GET | `/api/product/spu/{id}` | 商品详情 | ❌ |
| POST | `/api/product/search` | ES 搜索商品 | ❌ |
| POST | `/api/product/spu` | 创建商品 | ✅ |
| PUT | `/api/product/spu` | 更新商品 | ✅ |
| PUT | `/api/product/spu/{id}/status` | 上下架 | ✅ |

### 订单服务

| 方法 | 路径 | 说明 | 需登录 |
|------|------|------|--------|
| POST | `/api/order` | 创建订单 | ✅ |
| GET | `/api/order/{id}` | 订单详情 | ✅ |
| GET | `/api/order/page` | 我的订单列表 | ✅ |
| POST | `/api/order/{id}/cancel` | 取消订单 | ✅ |

> 下单建议带 `Idempotency-Key: <uuid>` 请求头：同一个 key 重复提交只会产生一笔订单。

### 秒杀服务

| 方法 | 路径 | 说明 | 需登录 |
|------|------|------|--------|
| POST | `/api/seckill` | 秒杀下单 | ✅ |
| GET | `/api/seckill/order/{activityId}` | 查询我的秒杀订单（支持可选 `?skuId=` 精确查单，扣真库完成后返回 orderNo） | ✅ |
| GET | `/api/seckill/activities` | 秒杀活动列表 | ❌ |
| GET | `/api/seckill/stock/{activityId}/{skuId}` | 实时库存 | ❌ |
| POST | `/api/seckill/warm-up/{activityId}` | 预热库存 | ✅ |

### 支付服务

| 方法 | 路径 | 说明 | 需登录 |
|------|------|------|--------|
| POST | `/api/payment` | 创建支付 | ✅ |
| POST | `/api/payment/refund` | 退款（ADMIN，幂等） | ✅ |
| POST | `/api/payment/notify` | 支付回调 | ❌（支付宝回调） |

---

## 项目亮点

### 秒杀系统（核心亮点）

```
请求 → Gateway(Sentinel限流) → 验证活动 → Lua原子扣库存
     → Redisson防重复 → MQ异步削峰 → 异步创建订单
```

- **Redis + Lua 脚本** 实现库存扣减原子性，消除超卖
- **RocketMQ 异步削峰** 将瞬时高并发流量打散为平滑消费
- **Redisson 分布式锁** 防止同一用户重复下单
- **Sentinel 限流**（依赖与配置已接入，流控规则待部署 dashboard 后启用）

### Redis 缓存三防

- **击穿**：Redisson 分布式锁 + 双重检测
- **穿透**：空值缓存（短 TTL 60s）
- **雪崩**：随机过期时间（基础 TTL + 0–300s 随机偏移）

### 秒杀支付闭环与对账（V3）

秒杀单与普通单分表，但支付链路统一：

```
秒杀建单（t_seckill_order, status=0, expire_time）
    → 支付服务按订单号路由：先查订单服务，再查秒杀服务（order_source）
    → 回调验签 → 条件更新支付流水 → 回写秒杀单
    → 30 分钟未支付：延迟消息 + 对账任务双保险取消，回补 Redis/SKU 库存
    → 已支付退款：1→3，回补库存
```

- 真实库存扣减结果用 `stock_deducted` 落库，且商品侧新增 `t_stock_log(order_no, sku_id, op_type)` 唯一索引流水表实现扣减/回补幂等；
- `getUserOrder` / `getPayInfo` / `markPaid` 均强校验 `stock_deducted = 1`（扣真库完成前不可支付），消费端若因对账/超时取消导致 `markStockDeducted` 返回 0 则立即反向 `restoreStock`；
- 普通单与秒杀单均落库 `pay_no`：同一 `pay_no` 重试幂等返回 200，不同 `pay_no` 重复支付或订单已取消返回明确冲突码（`3002/3003`），支付侧与 `PaymentSuccessConsumer` 均直接触发 `refundAfterConflict` 自动退款并正常 ACK；
- 扣减返回失败（非异常）立即取消订单 + 原子 Lua 回补 Redis，消息 ack，不再进 DLQ；
- 重试耗尽/延迟消息丢失的订单，由独立多线程 `TaskScheduler` 的 `@Scheduled` 对账任务按 `expire_time`、`created_at` 兜底。

### 本地消息表多实例投递（V3 / V4）

```
lockPendingIds: SELECT id FROM t_seckill_outbox WHERE status=0 ORDER BY id LIMIT N FOR UPDATE SKIP LOCKED
claimByIds    : UPDATE t_seckill_outbox SET status=3, claimed_by=实例ID, lease_until=NOW()+30s
                WHERE status=0 AND id IN (...)
findClaimed   : 只查 status=3 AND claimed_by=本实例
releaseExpired: 租约过期仍停在 status=3 的消息放回 status=0
```

- 事务内采用 MySQL 8 `FOR UPDATE SKIP LOCKED` + `UPDATE WHERE id IN (...)` 分步抢占，多实例并行拉取互不阻塞；
- 单批连续发送失败达到熔断阈值（默认 5 次）自动中断本轮并提前释放剩余未发消息租约，配合独立 `TaskScheduler` 线程池避免与对账任务互相阻塞；
- 回写状态（成功/重试/失败补偿）均带 `WHERE id = ? AND status = 3 AND claimed_by = 本实例` 栅栏校验，租约丢失不会误覆盖或重复回补库存；
- 实例崩溃后，租约到期由其他实例接管，不会永久卡住；
- 语义是 at-least-once，消费端用 `uk_user_activity_sku` + `t_stock_log(order_no, sku_id, op_type)` + `stock_deducted` 做全链路幂等。

### 订单状态机

基于 Map 驱动的状态机，严格校验状态转换合法性：

```
待支付 ──→ 已支付 ──→ 已发货 ──→ 已完成
  │
  └──→ 已取消（用户主动 / 30分钟超时自动）
```

### 网关统一鉴权（2026-10 新增）

请求进网关先过 `GatewayAuthFilter`（`GlobalFilter`，`HIGHEST_PRECEDENCE + 10`）：

```
OPTIONS / 白名单              → 直接放行
其余请求 → 取 Bearer Token → 验签 + 校验 type=access
        → Redis 查 token 黑名单（ReactiveStringRedisTemplate，不阻塞事件循环）
        → 通过：删掉客户端自带的 X-User-Id，写入验签得到的 userId 再转发
        → 失败：直接 401 {"code":401,"msg":"未登录 | Token无效 | Token已失效"}
```

- **白名单集中在 `gateway.auth.whitelist`**（格式 `METHOD /ant/path`）：注册/登录/刷新、商品前台只读（spu 列表/详情、sku 列表、分类树、搜索）、秒杀活动/活动商品/库存查询、支付回调、`actuator/health`；网关对任何含 `/internal/` 的路径硬拒绝 403，并无条件剥离客户端伪造的 `X-Internal-Token` 头；
- **为什么不复用 `common` 的 `JwtUtil`**：common 是 Servlet 栈（starter-web + MyBatis-Plus）的聚合模块，网关是 WebFlux，引入后会直接报 *Spring MVC found on classpath*；所以网关只保留验签那段，密钥来源与 common 保持一致（`JWT_SECRET` 环境变量 → `jwt.secret` → 开发默认值）；
- **额外校验 `type=access`**：refresh token 有效期 7 天，如果允许它当 access 用，等于把会话有效期放大 14 倍；
- **服务侧 `JwtAuthFilter` 保留不动**，形成「网关入口认证 + 服务侧防御性校验」双保险：网关收敛入口、集中维护白名单，服务侧防内网直连绕过网关；
- 代价：每请求多一次 Redis `EXISTS`（黑名单）。200 并发实测吞吐差约 3%，在噪声范围内（见下方压测数据）。

### 内部接口鉴权（V2）

服务间 Feign 调用的内部接口（扣库存、改支付状态）原来靠 `permitAll` + “内网隔离”。
服务端口直接暴露在宿主机上时，任何能访问 8081–8085 的进程都能调
`PUT /api/product/internal/sku/stock/deduct` 把库存扣光，或者把任意订单改成已支付。

V2 的设计：

- 所有服务的内部接口统一收敛到 `/internal/**`（订单 `/internal/order/**`、秒杀 `/internal/seckill/**`、商品 `/internal/product/**`），网关不路由 `/internal/**` 且 `GatewayAuthFilter` 对含 `/internal/` 的路径硬返回 403 并无条件剥离 `X-Internal-Token` 头；
- 服务侧新增 `InternalApiKeyFilter`，校验 `X-Internal-Token`（环境变量 `INTERNAL_API_KEY`，
  缺省值只用于本地），校验通过才写入 `ROLE_INTERNAL`；
- `SecurityConfig` 对内部路径要求 `hasRole("INTERNAL")`，不再 `permitAll`；
- Feign 侧由 `InternalFeignConfig` 的 `RequestInterceptor` 自动加头，业务代码无感。

顺带修掉一个越权：`/api/order/{id}/pay` 与 `/api/order/pay-by-order-no` 已删除，
支付状态只能由支付服务走内部接口修改。

### 支付安全：金额与归属校验（V2）

原 `createPay` 直接信任客户端传来的 `orderNo` 和 `amount`，0.01 元就能给 8999 元的订单发起支付，
还能替别人的订单付款。现在先调订单服务内部接口 `GET /internal/order/by-no/{orderNo}`，核对：

1. 订单存在；2. `order.userId == 当前用户`；3. 状态为待支付；4. `amount == order.payAmount`。

回调侧把 `synchronized(this)` 换成 `UPDATE t_pay_record SET status = 1, trade_no = ? WHERE pay_no = ? AND status = 0`
的原子迁移，并给 `trade_no` 加唯一索引：多实例并发回调也只处理一次，重复回调直接返回 `success`。

### 事务边界与下单幂等（V2）

- 原 `createOrder` 直接 `this.doCreateOrder()`，`@Transactional` 因**自调用不经过代理**而不生效，
  订单主表/明细实际是逐条自动提交的；现在拆出 `OrderTxService`，跨 Bean 调用才会走代理，本地多表写入一个事务；
- 扣库存中途失败 → 回滚已扣部分；本地建单失败 → 回补库存；延迟取消消息发送失败 → 立即取消订单并回补，避免“永不超时”的挂单；
- 下单支持 `Idempotency-Key`，`(user_id, request_id)` 唯一索引兜底，双击/重试不会产生两笔订单、也不会扣两次库存；
- 订单状态机抽成 `OrderStateMachine`（可单测），`pay_time` 只在流转到「已支付」时写入。

### 商品与秒杀的 RBAC（V2）

- 商品创建/更新/删除/上下架、SKU 写操作、ES 重建索引都加了 `@PreAuthorize("hasRole('ADMIN')")`；
- 秒杀预热的“ADMIN 校验”从手写 if 改成方法级鉴权；
- 5 份复制粘贴的 `JwtAuthFilter` 收敛为 `common` 里的 `BaseJwtAuthFilter`，各服务只声明自己的匿名白名单。

---

## 实测验证

> 2026-08-13 全链路从零到一实机跑通（本机 MySQL + Docker 中间件），逐环节验证通过：

| # | 环节 | 结果 |
|---|------|------|
| 1 | 用户登录（普通用户 + 管理员） | ✅ JWT 签发/解析正常 |
| 2 | 商品浏览 | ✅ 分页/详情正常 |
| 3 | 下单 | ✅ 订单创建，Feign 取真实价格 |
| 4 | 取消订单（待支付） | ✅ 状态机流转 + Feign 恢复库存 |
| 5 | 支付（createPay + 回调验签 + 金额归属校验） | ✅ HMAC 验签通过，订单 → 已支付；金额/归属不符拒绝；重复回调幂等 |
| 6 | 秒杀预热（管理员） | ✅ ADMIN 权限校验 |
| 7 | 秒杀 | ✅ Lua 扣库存 → MQ 削峰 → 异步建单 |
| 8 | 网关统一鉴权（2026-10-28） | ✅ 白名单放行 / 缺 token 401 / refresh 冒充 access 401 / 登出后黑名单立即生效 |

完整测试流程见 `docs/testing.md`。

### 自动化测试

```bash
mvn test
```

当前共 **186 个单测**（common 14 / gateway 11 / user 8 / product 24 / order 43 / seckill 62 / payment 24），全部通过：

- 单测不依赖 MySQL / Redis / MQ：外部依赖用 Mockito 隔离，`mvn test` 在任意机器可直接跑；
- 覆盖范围：订单状态机与补偿/幂等/退款、`pay_no` 重复支付冲突自动退款与 MQ 补偿、支付金额与归属校验、双订单来源路由、HMAC 验签与环境变量密钥、
  秒杀核心流程（含 `limit_per_user > 1` / 多 SKU / `stock_deducted` 门禁 / 竞态反向回补 / 原子 Lua 回补 / 对账）、Outbox `SKIP LOCKED` 抢占与连续失败熔断、
  有界本地缓存与独立调度线程池、商品按 `orderNo` 幂等库存与 `afterCommit` 缓存失效、搜索参数校验、RefreshToken 随机 `jti` 同秒轮换与 `SET NX` 防重放、网关 `/internal/` 403 硬拦截与头剥离；
- 集成测试（真实 MySQL/Redis/MQ）未纳入默认流程，避免本地没起中间件就红。

---

## 踩坑与修复记录

> 开发/联调中发现并已修复的关键问题，作为复盘记录。
> #1–#6 是早期问题，#7–#10 是 V2 安全与事务加固。

### 1. JwtAuthFilter 未填充 SecurityContext → 业务接口全 401（P0）

**现象**：登录、浏览正常，但下单/秒杀/支付等需登录接口一律返回 401。

**根因**：除 `service-user` 外，其余 4 个服务的 `JwtAuthFilter` 只 `request.setAttribute("userId")`，没有把身份写入 `SecurityContextHolder`。而各服务 `SecurityConfig` 都配了 `anyRequest().authenticated()`，Spring Security 的授权决策读的是 SecurityContext，匿名身份被 `authenticated()` 拒绝。

**修复**：过滤器解析 Token 后构造 `UsernamePasswordAuthenticationToken` 塞进 `SecurityContextHolder`（seckill 额外映射 `ROLE_ADMIN`）。

### 2. SecurityConfig 非法路径模式 `/**/pay` → PatternParseException（P0）

**现象**：order 服务任何请求都返回 401 "Token无效"（异常被 JwtAuthFilter 静默 catch 吞掉，伪装成 Token 问题）。

**根因**：`requestMatchers("/api/order/**/pay")` 里 `/**` 后面还跟 `/pay`——Spring 6 的 `PathPatternParser`（MvcRequestMatcher 底层）**不允许 `**` 后跟其他模式元素**，解析时抛 `PatternParseException`。

**修复**：改为 `/api/order/*/pay`（单段通配）。同时给 JwtAuthFilter 的 catch 补上 `log.error`（原静默吞异常导致排查困难）。

> V2 后续：这个接口本身是越权入口，已被整体删除（见 #7），现在支付状态只能走 `/internal/order/**`。

### 3. 秒杀 lockKey 与 orderedKey 同 key → 永远"请勿重复下单"（P0）

**现象**：秒杀永远返回 4003 请勿重复下单，从未成功。

**根因**：`SeckillService` 里分布式锁 key 和"已下单"去重 key 都用 `ORDERED_PREFIX + activityId:skuId:userId` 拼接——**tryLock 刚创建的锁，紧接着 `hasKey` 检查就命中，100% 误判为已下单**。

**修复**：新增独立 `LOCK_PREFIX = "seckill:lock:"`，锁 key 与去重 key 分离。定位手段：Redis `MONITOR` 抓命令 + 打日志确认 `REPEAT@orderedKey` 分支。

### 4. Redisson codec 序列化 Lua 参数 → "compare number with nil"（P0）

**现象**：秒杀 Lua 脚本报 `ERR attempt to compare number with nil`。

**根因**：seckill 的 `RedisTemplate` 实际是 `RedissonConnectionFactory`（Redisson 自动配置替换），Redisson 默认 codec 会把 `ARGV["1"]` 等参数序列化，Lua 里 `tonumber(ARGV[1])` 拿到 nil。手动 EVAL 明文参数可成功，对照实验定位。

**修复**：改用 `StringRedisTemplate`（String 序列化，key/value/args 均为明文，与 Lua `tonumber` 兼容）。

### 5. 环境类坑（不影响代码，但启动必踩）

- **3306 端口冲突**：本机 MySQL 占 3306，docker mysql 容器起不来；服务写死 localhost:3306，直接用本机 MySQL。
- **RocketMQ broker 假 NPE**：Docker Desktop named volume 属主为 root，broker 无写权限 → store 初始化失败，异常被 shutdown 的 NPE 掩盖。
- **双实例**：多套服务进程并存时 Redisson 锁跨实例互斥，秒杀随机判重。
- **localhost 解析**：Java 解析 `localhost` 可能走 IPv6 `::1`（wslrelay），排查 Redis 时需注意与 `127.0.0.1`（docker）区分。

### 6. 网关想复用 common 的 JwtUtil → Servlet/WebFlux 冲突（P1）

**现象**：给网关加统一鉴权时，第一反应是依赖 `common` 模块直接用 `JwtUtil`，结果网关启动失败，报 *Spring MVC found on classpath*。

**根因**：`common` 的 pom 里有 `spring-boot-starter-web`（Servlet 栈）和 MyBatis-Plus，而网关跑的是 WebFlux；两者同时在 classpath 上，Spring Boot 会判定为 Servlet 应用，与 Gateway 的响应式模型冲突。

**修复**：网关不依赖 `common`，只带 `jjwt` 三个包和一个 40 行的 `JwtVerifier`，密钥读取逻辑与 common 完全一致（`JWT_SECRET` 环境变量 → `jwt.secret` → 开发默认值）。顺带把 `type=access` 的校验也放在这里。

**教训**：模块复用的前提是「运行模型一致」。Servlet 的公共模块不能直接给 WebFlux 用，反过来也一样。

### 7. 支付接口暴露在业务路径且 permitAll → 任意用户可改任意订单（P0，V2 修复）

**现象**：`POST /api/order/{id}/pay` 与 `/api/order/pay-by-order-no` 在订单服务的 `SecurityConfig` 里是 `permitAll`，且 `pay()` 没有归属校验。任何注册用户拿到订单号就能把订单改成「已支付」，完全绕过支付。

**根因**：把“支付回调”当成了业务接口，放在 `/api/order/**` 下；网关虽然要求登录，但登录用户本来就不可信。

**修复**：删除两个公开接口；支付服务改调 `/internal/order/pay-by-order-no`，路径带 `X-Internal-Token`，网关不路由 `/internal/**`。

### 8. 支付金额完全由客户端决定（P0，V2 修复）

**现象**：`createPay` 直接使用 `request.getAmount()`，从不查订单——0.01 元能支付 8999 元订单，也能替别人付款。

**修复**：先调订单服务内部接口核对 `userId / payAmount / status`，任一不符直接拒绝；支付流水金额取订单的 `payAmount`，不取请求值。

### 9. `@Transactional` 自调用失效 → 下单不是原子的（P1，V2 修复）

**现象**：`createOrder` 内部直接 `this.doCreateOrder()`，`doCreateOrder` 上的 `@Transactional` 被 AOP 代理绕过；订单主表和明细逐条自动提交，第二条明细失败会留下“有单头没明细”的脏数据，而库存已经扣了。

**修复**：拆出 `OrderTxService`（跨 Bean 调用才走代理），本地多表写入一个事务；同时补上扣库存失败回滚、建单失败回补、延迟消息发送失败立即取消。

### 10. 内部接口 `permitAll` + 5 份 JwtAuthFilter 漂移（P1，V2 修复）

**现象**：`/api/product/internal/**` 匿名可达（服务端口直连即可扣库存）；5 个服务的 `JwtAuthFilter` 各写各的，有的填 SecurityContext、有的解析 role，修一个 bug 要改 5 处。

**修复**：`InternalApiKeyFilter` + `ROLE_INTERNAL` 统一内部接口鉴权；`BaseJwtAuthFilter` 收敛公共逻辑，各服务只保留 20 行白名单声明。

---

## 压测数据

> 工具：`tools/loadtest/seckill_bench.py`（零依赖 Python，每请求独立用户、自校验超卖）。
> 环境：单机 ASUS TUF FA507NV / Win11 / 16 核 16G / Docker VM 3G / 压测器与被测服务同机。
> 绝对值受同机抢 CPU 与 Docker 资源上限影响，**看相对提升与拐点，不看绝对值**。

| 场景 | 并发 | QPS | Avg RT | P99 RT | 错误率 | 备注 |
|------|------|-----|--------|--------|--------|------|
| 商品详情 · 缓存 bug 态（修复前） | 64 | 99 | 642 ms | 1139 ms | 0% | 命中率 0 + 每请求 2.4 次加锁，属故障态而非「无缓存基线」 |
| 商品详情 · 冷缓存（修复后） | 64 | 1618 | 39.5 ms | 576 ms | 0% | 1000 条商品随机 id，首访回源 |
| 商品详情 · 热缓存（修复后） | 64 | 2385 | 26.8 ms | 44 ms | 0% | 缓存命中，P99 较修复前降 25 倍 |
| 秒杀下单 · 300 并发（基线） | 300 | 79 | 3718 ms | 6837 ms | 0% | 5000 用户 / 库存 5000 / 5000 单落库 / 0 超卖 |
| 秒杀下单 · 200 并发（调大 Hikari 10→80） | 200 | 88 | 2252 ms | 3222 ms | 0% | 连接池不是瓶颈，吞吐仍约 90 |
| 秒杀下单 · 200 并发（关闭 StdOutImpl 后） | 200 | 447 | 443 ms | 2632 ms | 0% | 同一台机、同一份数据，**5 倍提升** |
| 秒杀下单 · 200 并发（复测） | 200 | 602 | 331 ms | 669 ms | 0% | 0 错误、0 重复、5000 单落库 |
| 秒杀下单 · 200 并发（再关 Redisson 锁） | 200 | 440 | 450 ms | 2481 ms | 0% | 无提升，锁不是瓶颈，保持默认开启 |
| 秒杀下单 · 200 并发（+ 配置本地缓存） | 200 | 577 | 339 ms | 589 ms | 0% | 热点路径 DB 查询 3→0，吞吐无变化 |
| 秒杀下单 · 200 并发（配置缓存复测） | 200 | 635 | 312 ms | 478 ms | 0% | 同上，波动范围内 |
| 秒杀下单 · 200 并发（配置缓存 + 关锁） | 200 | 545 | 362 ms | 2074 ms | 0% | 锁仍不是瓶颈 |
| 秒杀下单 · 200 并发（Outbox 异步投递） | 200 | 449 | 441 ms | 1774 ms | 0% | 5000 单落库、outbox 0 残留 |
| 秒杀下单 · 200 并发（Outbox 复测） | 200 | 677 | 291 ms | 458 ms | 0% | 同上，本轮最佳 |
| 全链路混合 | — | 未测 | — | — | — | 依赖 ES，本轮未起 |

> **报数口径**：同一配置多轮在 **447–677 TPS、P99 458–2632 ms** 之间波动（同机竞争所致）。
> 引用时建议报区间 + 说明噪声，而不是只挑最好的 677。
>
> ⚠️ 上面的表是在**带全量中间件（含 ES/Kibana，内存只剩 1.5G）**的环境下测的；下面这组梯度是在
> **精简环境（只起 redis/nacos/rmq，内存宽裕）**下测的，绝对值更高。两组不可混用，组内可比。
> 至于「内存 + ES 的 CPU」各占多少，没做隔离实验，只是推断。

### 并发梯度（固定 5000 用户，只变并发）

| 并发 | 总请求 | 成功 | 4003 重复 | 4004 售罄 | 错误率 | TPS | 相比上一档 | Avg RT | P99 |
|------|--------|------|-----------|-----------|--------|-----|-----------|--------|-----|
| 100 | 5000 | 5000 | 0 | 0 | 0% | 1109.7 | — | 89.7 ms | 229.3 ms |
| 200 | 5000 | 5000 | 0 | 0 | 0% | 1214.2 | +9.4% | 163.3 ms | 268.9 ms |
| 400 | 5000 | 5000 | 0 | 0 | 0% | 1235.9 | +1.8% | 310.5 ms | 357.0 ms |
| 600 | 5000 | 5000 | 0 | 0 | 0% | 1242.0 | +0.5% | 460.9 ms | 556.8 ms |

**结论：单机有效容量约 1.2k TPS，边际收益在 200 并发就掉下来了。**

- 100 → 200 还值得加（+9.4%），200 → 400 只有 +1.8%，400 → 600 只有 +0.5%；
- 但 RT 是线性涨的：90ms → 163 → 310 → 461ms。**200 之后加并发基本只是在加排队**；
- 所以准确说法是「拐点在 200 附近，400 只是彻底走平的位置」，不能说「拐点在 400」。

**Little's Law 自查**：`并发 / Avg RT` 与实测 TPS 对比 —— 100 档 1115 vs 1109（差 0.5%）、
200 档 1225 vs 1214（差 0.9%）、400 档 1288 vs 1236（差 4.2%）、600 档 1302 vs 1242（差 4.8%）。
低并发吻合得很好，**高并发差约 4–5%**，大概率来自 600 个 Python 线程的客户端调度与统计窗口，
不影响「容量约 1.2k」的结论。

> **2026-10-28 加网关统一鉴权后复测**（同一台机、同一批数据、每个请求都过网关）：
> 200 并发 5000 用户，鉴权关闭 **1041 / 1132 TPS**，鉴权开启 **1003 / 1100 TPS**，差约 3%，在噪声范围内
> ——代价就是每请求多一次 Redis `EXISTS`（黑名单）。
> 同批 100/200/400/600 梯度实测 **943 / ~1050 / 954 / 965 TPS**，与上表同一量级、同样在 200 之后走平；
> 这轮宿主可用内存只有 1G 左右、服务用 `-Xmx256m`，绝对值比上表低 10–20%，只做量级参考，不与上表混用。
> 另一个必须记住的点：**同一配置首轮永远偏慢**（200 并发首轮只有 391–608 TPS，JIT 未预热），
> 报数一律取预热后的第二轮。


> **工具可信度**：与 JMeter 5.6.3 在同机、同数据、同参数下对照，量级一致（中位数 584 vs 715 TPS，差 10~20%），docs/benchmark.md §8.1 有完整表格与两个踩坑记录。

> **一次未能定因的失败**：最初按「N 用户 = N 线程」跑 500 并发，出现 36–40 个 HTTP 500。
> 特征：响应体是 Spring 默认错误页（无业务 `code`）、客户端无网络异常记录、库存未被扣减，
> 网关日志为 `Connection refused: getsockopt` —— 请求死在「网关 → 秒杀服务」建连阶段，不是业务逻辑。
> 原因未定位：当时已是精简环境（非内存紧张），且后续 100/200/400/600 四档均未复现，
> 冷启动 JIT/GC、瞬时 accept 队列都可能，**不做单一归因**。

### 压测发现并修复的问题

**1. MyBatis 用 `StdOutImpl` 打印 SQL，`System.out` 全局锁把线程串行化（P0，提升 5 倍）**

`application.yml` 里 `log-impl: org.apache.ibatis.logging.stdout.StdOutImpl`，每条 SQL 都 `System.out.println`；
线程 dump 里 201 个 Tomcat 线程：**70 个卡在 `PrintStream.writeln`（MyBatis `StdOutImpl.debug`）且还占着数据库连接**，
导致另外 **128 个在等 Hikari 连接**，真正在干活的只有 3 个 —— 数据库其实是空的（`Slow_queries=0`）。

- 调大 Hikari 10→30→80 完全无效（79 / 89 / 88 TPS），因为序列化点是 stdout 不是 DB；
- 关掉 StdOutImpl 后同一场景 **88 → 447 TPS**，复测 602 TPS / P99 669ms；
- 修复：5 个服务的 `log-impl` 改为 `Slf4jImpl`（SQL 日志交给日志框架，按级别控制）。

**2. 商品详情缓存从未命中（P0）**

`RedisConfig` 用 `Jackson2JsonRedisSerializer<Object>`，写入是 JSON、读出是 `String`/`LinkedHashMap`，
`ProductCacheService.getSpuCache` 里 `instanceof SpuVO` 永远不成立，于是每个请求都「判定脏数据 → 删缓存 → 加分布式锁 → 查库」。

- 证据：压 10s/1051 请求，Redis `EVAL`（Redisson 锁）增加 2520 次、`SET` 增加 1252 次，即**每请求 2.4 次加锁脚本**；
- 修复：`getSpuCache` 对 `String` / `Map` 做反序列化兜底；
- 效果：同 8 线程 QPS 104 → 449，64 线程热缓存 2385 QPS、P99 44ms。

**3. 扣库存与建单之间没有补偿（历史一致性缺口，已在 V3/V4 闭合）**

早期压测里真实 SKU 库存被前几轮耗尽，消费端 `deductStock` 失败 → 消息重试 16 次进死信；
但 Redis 库存已经扣掉、用户已收到「排队中」，最终既没订单也不退库存。

- V3 补上了 Outbox 本地消息表 + 消费失败立即取消并回补 Redis + `@Scheduled` 对账兜底；
- V4 进一步闭合三类并发竞态：`getUserOrder` / `getPayInfo` / `markPaid` 强校验 `stock_deducted = 1`、消费端 `markStockDeducted` 失败反向回补真实库存、商品侧新增 `t_stock_log(order_no, sku_id, op_type)` 幂等防重投双扣、预热扣除 Outbox 在途消息数。

**4. Redisson 锁：压测证明可以不动**

关掉每用户分布式锁（`-Dseckill.lock.enabled=false`）后 440 TPS，与开启时 447/602 在噪声范围内；
限购本来就由 Lua 的 `KEYS[2]` 原子保证，所以这把锁只增加两次 Redis 往返，不带来收益 —— 但也不值得为它改代码，保持默认开启。

**5. 活动/商品配置本地缓存：DB 查询 3→0，吞吐没变（收益在数据库负载）**

针对「每请求 3 次 DB 查询」加了 3 秒 TTL 的有界进程内缓存（`SeckillConfigCache`，默认上限 10000 条并自动过期清理），并把最后那次
`countByUserAndActivity` 从热点路径移除（防重统一由 Lua `KEYS[2]` 限购计数 + DB `uk_user_activity_sku` 唯一索引兜底，移除了多余的 `orderedKey`）。

- 实测：577 / 635 TPS，与不做缓存的 602 在同一水平；
- 说明 200 并发下瓶颈已经不在 DB 查询次数，而在 MQ 消费端的资源竞争与单实例网关；
- 缓存仍然保留：它把热点路径的数据库查询从 3 次降到 0 次，**降低 DB 压力**，只是在这个并发量级上还没成为吞吐瓶颈。

**6. 本地消息表（Outbox）异步投递：吞吐不变，但补上了一致性缺口**

秒杀请求不再同步等 MQ 回执，改为写 `t_seckill_outbox` 后立即返回，后台每 200ms 批量投递（`SeckillOutboxPublisher`）：
投递失败重试 10 次，仍失败则 `status=2` 并回补 Redis 库存 + 清除限购标记。

- 实测：449 / 677 TPS，与同步 `syncSend` 的 440–635 同一区间 —— 省下的 MQ 回执时间被「写 outbox 的那次 DB insert」抵消；
- 但换来了两件事：**请求线程不再依赖 MQ 可用性**，以及之前「扣了库存但没订单」的缺口有了补偿路径；
- 验证：两轮各 5000 条 outbox 全部 `status=1`、0 pending、0 failed，订单表 5000 条。

### 局限与未覆盖的场景

本轮压测受单机环境限制，以下结论都有边界，引用时要说清楚：

- **同机压测**：压测器（Python 200 线程）、被测服务、Docker VM（3G）共用 16 核 16G，绝对值偏低；
  440–680 TPS 的波动主要来自这里，所以只看相对提升，不看绝对值。
- **三方排队未拆开**：MQ 消费端（5000 条消息并发 Feign 扣库存）、单实例网关、压测客户端自身的排队混在一起，
  要干净区分需要独立压测机或链路级埋点。
- **梯度只有 4 个点（100/200/400/600）且换了精简环境**：边际收益在 200 之后掉到 2% 以下，但 300/500 这些更细的位置、以及 800+ 更高并发没测；
  且该组与上面 447–677 那组环境不同（少起了 ES/Kibana），两组绝对值不能横向比较。
- **混合流量未测**：依赖 Elasticsearch，本轮未启动，`tools/loadtest` 里已备好 `--scenario mixed`。
- **稳定性未验证**：单轮 8–11 秒突发，没有做 10 分钟以上长稳，也没看 JVM 老年代增长与 Full GC。
- **高可用未验证**：Redis / MySQL / RocketMQ / Nacos 都是单实例，主从、故障转移、Sentinel 流控规则都不在本轮范围。
- **秒杀单与普通单仍是两套表**：支付服务需要按 `order_source` 双来源路由，属于可用但不够彻底的方案；
  更彻底的做法是秒杀只做流量入口、统一落订单服务，已列为演进方向。
- **Outbox 是 at-least-once**：多实例/崩溃恢复时可能重复投递，消费端靠 `uk_user_activity_sku` + `t_stock_log(order_no, sku_id, op_type)` + `stock_deducted` 做端到端幂等；
  死信队列的人工重放工具未做。
- **单机与多实例演进**：Snowflake 节点 ID（`SNOWFLAKE_WORKER_ID` / `SNOWFLAKE_DATACENTER_ID`）与 `PAY_MOCK_SECRET` 已支持环境变量配置，Outbox 抢占已切至 MySQL 8 `FOR UPDATE SKIP LOCKED` + 单批连续失败熔断；但对账任务仍为单实例 `@Scheduled`（幂等但多实例会产生重复扫描），生产可替换为分布式调度（XXL-JOB / ElasticJob）。
- **退款范围有限**：只支持已支付未发货（1→5），已发货退款、部分退款、真实支付网关退款未实现（当前为模拟退款）。
- **对账任务是单实例 `@Scheduled`**：多实例会重复执行，操作本身幂等但会产生重复 Feign 调用；
  生产应换成分布式调度（XXL-JOB / ElasticJob）并加执行锁。
- **V3 新链路未压测**：秒杀支付、对账、Outbox 租约只做了单测，没有重新跑端到端压测，旧压测数据不能代表新版本。

> 一句话概括：**在这台单机上，最大的瓶颈是日志（改完 5.6 倍），继续优化的收益已被同机噪声淹没** ——
> 这不是「系统只能做到 600 多 TPS」，而是「再往上测需要独立压测机」。
> 可能的下一步（未验证）：把消费端 Feign 调用移出 `@Transactional` 减少连接占用、Tomcat 线程 200→400、
> 网关多实例、Sentinel 限流规则落地。

> 复现：`docs/benchmark.md` §4；原始报告在 `tools/loadtest/results/`（已 gitignore）。

---

## 项目结构

```
ecommerce-platform/
├── .github/workflows/ci.yml     # CI：mvn verify
├── docker-compose.yml           # 中间件编排
├── pom.xml                      # Maven 父工程
├── LICENSE                      # MIT
├── docs/
│   ├── init.sql                 # 全量建库建表脚本
│   ├── testing.md               # 功能测试流程
│   ├── benchmark.md             # 压测方案（含失效方案复盘）
│   └── migrations/              # 增量变更脚本（已有库升级用）
│       ├── V2__security_hardening.sql
│       ├── V3__seckill_payment_outbox.sql
│       └── V4__p0_p1_consistency_and_security.sql
├── tools/loadtest/              # 压测工具（零依赖 Python）
│   ├── seckill_bench.py         # 秒杀/商品/混合流量压测器
│   ├── README.md                # 执行手册
│   └── sql/                     # 压测数据准备（重置库存、灌 1000 条商品）
├── common/                      # 公共模块
├── gateway/                     # 网关
├── ecommerce-admin/             # Spring Boot Admin 监控
├── service-user/                # 用户服务
├── service-product/             # 商品服务
├── service-order/               # 订单服务
├── service-seckill/             # 秒杀服务
└── service-payment/             # 支付服务
```
