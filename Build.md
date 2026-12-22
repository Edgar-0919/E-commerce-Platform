# E-Commerce Platform — 电商平台

## 项目概述

前后端分离的电商平台，后端基于 Spring Cloud Alibaba 微服务架构，前端 Vue 3 + Element Plus。

## 技术栈

| 层 | 技术 | 版本 |
|----|------|------|
| JDK | OpenJDK | 17 |
| 框架 | Spring Boot / Spring Cloud / Spring Cloud Alibaba | 3.2.4 / 2023.0.1 / 2023.0.1.0 |
| 注册配置 | Nacos | 2.3.2 |
| 网关 | Spring Cloud Gateway | - |
| ORM | MyBatis-Plus (mybatis-plus-spring-boot3-starter) | 3.5.9 |
| 缓存 | Redis | 7.2 |
| 消息队列 | Spring Cloud Stream + RabbitMQ | 4.1.0 |
| 认证 | Spring Security + JWT (jjwt) | 0.12.6 |
| 服务调用 | OpenFeign（声明式RPC） | - |
| 消息驱动 | Spring Cloud Stream（RabbitMQ Binder）— 函数式编程模型 | 4.1.0 |
| 数据一致性 | 消息队列 + 幂等 + 对账兜底（最终一致） | - |
| 前端 | Vue 3 + Vite + Element Plus + Pinia + JavaScript | - |

## 项目结构

```
ecommerce-platform/
├── CLAUDE.md                     # 本文件 — 项目参考
├── backend/                      # 后端 Maven 多模块项目
│   ├── pom.xml                   # 父POM，统一版本管理
│   ├── common/                   # 公共模块
│   │   ├── common-core/          # Result、枚举、异常、工具类
│   │   ├── common-security/      # JWT、Security配置
│   │   ├── common-web/           # 全局异常处理、统一响应封装
│   │   ├── common-mybatis/       # BaseEntity、MP配置
│   │   ├── common-cache/         # Redis
│   │   ├── common-mq/            # Spring Cloud Stream 生产者抽象
│   │   └── common-feign/         # Feign拦截器
│   ├── gateway/                  # API 网关
│   ├── services/                 # 微服务 (4个)
│   │   ├── user-service/         # 用户中心（含商户申请、商户管理）
│   │   ├── product-service/      # 商品服务（含库存、搜索）
│   │   ├── order-service/        # 订单服务（含支付、购物车）
│   │   └── marketing-service/    # 营销服务
│   ├── sql/                      # 各服务建表SQL
│   └── docker/                   # Docker Compose
├── frontend/                     # Vue 3 前端 — pnpm workspace monorepo
│   ├── package.json               # workspace 根配置
│   ├── _archive/                  # 拆分前的旧单项目代码（归档参考）
│   └── packages/
│       ├── shared/                # 共享包（组件、样式、工具、composable）
│       │   ├── components/         #   BackToTop/BreadcrumbNav/EmptyState/ErrorState/LazyImage/SkeletonLoader
│       │   ├── styles/             #   tokens.css + element-override.css
│       │   ├── utils/              #   format.js + request.js（createRequest 工厂）
│       │   └── composables/        #   useAsyncData.js
│       ├── ecommerce-web/         # C端用户系统（端口 5173）
│       │   ├── src/
│       │   │   ├── api/           #   request.js + user/product/cart/order/search/payment/marketing
│       │   │   ├── components/    #   CHeader/CFooter/ProductCard（业务组件）
│       │   │   ├── layout/        #   WebLayout.vue
│       │   │   ├── router/        #   独立路由 + 鉴权（14条）
│       │   │   ├── store/         #   user.js + theme.js
│       │   │   ├── styles/        #   web.css（C端专属样式）
│       │   │   └── views/         #   Home/Goods/Order/User/NotFound（含商户申请页面）
│       │   ├── vite.config.js
│       │   └── index.html
│       └── ecommerce-admin/       # B端管理系统（端口 5174）
│           ├── src/
│           │   ├── api/           #   request.js + admin.js (46个端点) + auth.js
│           │   ├── layout/        #   AdminLayout.vue
│           │   ├── router/        #   独立路由 + 鉴权（12条）
│           │   ├── store/         #   admin.js
│           │   ├── styles/        #   admin.css（B端专属样式）
│           │   └── views/         #   Dashboard/GoodsManage/OrderManage/UserManage/System
│           ├── vite.config.js
│           └── index.html
└── .gitignore
```

## 微服务内部包结构

每个服务遵循 DDD-lite 分层：

```
{service}/src/main/java/com/ecommerce/{service}/
├── controller/      # REST 接口
├── service/         # 业务接口
│   └── impl/        # 业务实现
├── mapper/          # MyBatis-Plus Mapper
├── model/
│   ├── entity/      # 数据库实体
│   ├── dto/         # 数据传输对象
│   ├── vo/          # 视图对象
│   └── converter/   # MapStruct 转换器
├── config/          # 服务配置
└── feign/           # Feign 客户端
```

## 前端架构

### 共享包 `@ecommerce/shared`
npm workspace 共享包，消除 C 端和 B 端代码重复。包含：

| 目录 | 内容 | 说明 |
|------|------|------|
| `components/` | BackToTop, BreadcrumbNav, EmptyState, ErrorState, LazyImage, SkeletonLoader | 6 个通用 UI 组件 |
| `styles/` | tokens.css, element-override.css | 设计令牌 + Element Plus 主题覆盖 |
| `utils/` | format.js, request.js | 格式化工具 + Axios 实例工厂 |
| `composables/` | useAsyncData.js | 异步数据加载状态管理 |

**使用方式**：
```javascript
// 统一入口导入组件
import { BackToTop, EmptyState, ErrorState } from '@ecommerce/shared'

// 按路径导入工具函数
import { createRequest } from '@ecommerce/shared/utils/request.js'
import { formatPrice, formatDate } from '@ecommerce/shared/utils/format.js'
import { useAsyncData } from '@ecommerce/shared/composables/useAsyncData.js'
```

**样式导入**（在各自 main.js 中）：
```javascript
import '@ecommerce/shared/styles/tokens.css'
import '@ecommerce/shared/styles/element-override.css'
```

### 请求封装
`createRequest({ tokenKey, loginPath })` 工厂函数创建 Axios 实例，自动处理：
- `Authorization: Bearer <token>` 请求头注入
- 统一响应解包（`code=200` 时返回 `data`，否则 ElMessage 提示）
- 401 自动跳转登录页

C 端和 B 端使用不同 tokenKey 实现认证隔离。

## 架构约定

### 认证流程
Gateway 解析 JWT → 将 userId/username/roles/merchantId 写入请求头 `X-User-Id`、`X-Username`、`X-User-Roles`、`X-Merchant-Id` → 下游服务从请求头读取（不再重复解析 JWT）→ 微服务内通过 `UserContext.get()` 获取当前用户

### 商户数据隔离
- 使用 MyBatis-Plus `TenantLineInnerInterceptor` 实现商户数据隔离，自动在查询中注入 `merchant_id` 条件
- 策略：**指定隔离表**模式，仅对 `t_product`、`t_sku`、`t_stock`、`t_stock_log`、`t_order`、`t_order_item` 表应用商户隔离
- `ROLE_ADMIN` 用户传入 `X-Merchant-Id: ALL` 跳过租户过滤，可查看所有商户数据
- C端用户（`merchantId == null`）时，所有表都不隔离，允许用户浏览全部商品
- `t_merchant_application` 表跳过租户过滤，管理员可查看所有入驻申请

### 服务间通信
- 同步调用：OpenFeign（请求头通过 FeignHeaderInterceptor 自动传递）
- 异步消息：RabbitMQ（Spring Cloud Stream）
  - `payment-success` → product-service（库存扣减）
  - `order-created` → order-service 内部本地调用（购物车清除）
  - `refund-success` → order-service 内部本地调用（订单状态更新）
  - `coupon-use` → marketing-service（优惠券核销）

### 数据一致性
全部采用最终一致方案：
- 订单创建：本地事务 + Feign 同步调用，失败触发本地回滚
- 跨服务状态对齐：消息队列重试 + 幂等 + 定时对账兜底

### 统一响应格式
所有 API 返回 `Result<T>`：`{ code, message, data, timestamp }`
- 成功：code=200
- 业务异常：code 按模块分段（用户1xxxx、商品2xxxx、订单3xxxx、支付4xxxx、库存5xxxx）

### 数据库
- 每服务独立数据库（database-per-service）
- 雪花算法生成分布式ID（MyBatis-Plus IdType.ASSIGN_ID）
- 核心表逻辑删除（deleted 字段）
- 库存表使用乐观锁（version 字段）

### 库存扣减
1. Redis Lua 脚本原子锁库存（防超卖）
2. 支付成功后异步持久化到 DB
3. 订单超时未支付 → 释放 Redis 锁定库存

### Spring Cloud Stream 消息驱动
**编程模型**：函数式编程（`java.util.function.Consumer`）

**消息拓扑**：
| 事件 | 发送方 | 消费方 | Binding |
|------|--------|--------|---------|
| `order-created` | order-service（`OrderEventProducer`） | order-service 内部（`CartService.clearSelected`） | 下单后本地清除购物车选中商品 |
| `payment-success` | order-service（`PaymentProducer`） | product-service（`PaymentConsumer`）— 持久化扣减库存 | 支付成功处理 |
| `coupon-use` | order-service | marketing-service（`CouponUsedConsumer`） | 优惠券核销（异步补偿） |

**死信队列**：所有消费者均配置 `auto-bind-dlq: true` + `republish-to-dlq: true`，消费失败消息自动投递死信队列，防止消息丢失。

## 本地开发

### 1. 启动基础设施
```bash
cd backend/docker
docker compose up -d
```
启动 MySQL(3306)、Redis(6379)、Nacos(8848)、RabbitMQ(5672/15672)

### 2. 初始化数据库
执行 `backend/sql/` 下各服务的建表 SQL

### 3. 启动后端服务
```bash
cd backend
mvn clean install -DskipTests
# 先启动 Gateway，再按需启动各微服务
```

### 4. 启动前端
```bash
cd frontend
npm install
npm run dev
```
前端开发服务器 http://localhost:5173，API 请求代理到 Gateway(8080)

## 易错提醒

1. MyBatis-Plus 依赖必须用 `mybatis-plus-spring-boot3-starter`（不是 `mybatis-plus-boot-starter`），否则启动报 `factoryBeanObjectType` 错误
2. RabbitMQ Management 插件已包含在 `rabbitmq:3.13-management-alpine` 镜像中，无需额外安装
3. JDK 版本统一使用 17
4. 前端使用 pnpm workspace，根目录 `pnpm install` 即可安装所有子包依赖
5. **Spring Cloud Stream**：函数式编程模式下，`@Bean` 方法名必须与 `spring.cloud.stream.function.definition` 配置值一致（如 `orderCreated()` 对应 `definition: orderCreated`）

## 服务端口分配

| 服务 | 端口 |
|------|------|
| Gateway | 8080 |
| Nacos | 8848 |
| ecommerce-web (C端前台) | 5173 |
| ecommerce-admin (B端后台) | 5174 |
| user-service | 8101 |
| product-service | 8102 |
| order-service | 8103 |
| marketing-service | 8108 |
