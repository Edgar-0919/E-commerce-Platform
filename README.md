# B2C 微服务电商平台

<p>
  <img src="https://img.shields.io/badge/Java-17-orange.svg" alt="Java 17" />
  <img src="https://img.shields.io/badge/Spring%20Boot-3.2.4-6DB33F.svg" alt="Spring Boot 3.2.4" />
  <img src="https://img.shields.io/badge/Spring%20Cloud-2023.0.1-6DB33F.svg" alt="Spring Cloud 2023.0.1" />
  <img src="https://img.shields.io/badge/Spring%20Cloud%20Alibaba-2023.0.1.0-FF6A00.svg" alt="Spring Cloud Alibaba 2023.0.1.0" />
  <img src="https://img.shields.io/badge/Vue-3.4-42B883.svg" alt="Vue 3.4" />
  <img src="https://img.shields.io/badge/Vite-5.2-646CFF.svg" alt="Vite 5.2" />
  <img src="https://img.shields.io/badge/MySQL-8.0-4479A1.svg" alt="MySQL 8.0" />
  <img src="https://img.shields.io/badge/Redis-7.2-DC382D.svg" alt="Redis 7.2" />
  <img src="https://img.shields.io/badge/RabbitMQ-3.13-FF6600.svg" alt="RabbitMQ 3.13" />
</p>

基于 Spring Cloud Alibaba 与 Vue 3 的前后端分离电商平台：后端由 **Gateway + 4 个业务微服务** 组成，前端是基于 npm workspace 的 **C 端商城 + B 端管理后台** 双应用，二者共享 `@ecommerce/shared` 组件与工具包。

系统支持多商户入驻与数据隔离，覆盖商品浏览、下单、支付、库存扣减到售后退款的完整交易闭环，并在跨服务一致性上采用 Redis Lua 防超卖、RabbitMQ 异步事件与死信队列、定时对账兜底的最终一致性方案。

## 目录

- [项目简介](#项目简介)
- [功能模块](#功能模块)
- [系统架构](#系统架构)
- [技术栈](#技术栈)
- [项目结构](#项目结构)
- [快速开始](#快速开始)
- [核心设计](#核心设计)
- [API 文档](#api-文档)
- [常见问题](#常见问题)

## 项目简介

**核心特性**

- **微服务架构**：Gateway + user / product / order / marketing 四个业务微服务，database-per-service 数据隔离
- **统一认证**：Spring Security + JWT，Gateway 统一解析令牌并注入用户上下文，下游服务无需重复解析
- **多商户隔离**：MyBatis-Plus 多租户插件自动注入 `merchant_id` 过滤条件，支持商户入驻申请与审核
- **库存防超卖**：Redis Lua 脚本原子锁定库存，支付成功后经 MQ 异步落库（DB 乐观锁）
- **最终一致性**：本地事务 + OpenFeign + RabbitMQ + 幂等校验 + 死信队列 + 定时对账兜底
- **双端前端**：C 端商城与 B 端管理后台独立构建、登录态隔离，抽离共享包消除重复代码
- **开箱即用**：Docker Compose 一键拉起 MySQL / Redis / Nacos / RabbitMQ，初始化 SQL 自动执行
- **接口文档**：SpringDoc OpenAPI 3，各服务自带 Swagger UI

## 功能模块

### 服务与端口

| 模块 | 目录 | 端口 | 职责 |
|------|------|------|------|
| Gateway | `backend/gateway` | 8080 | JWT 解析与鉴权、路由转发、CORS、用户上下文头注入 |
| user-service | `backend/services/user-service` | 8101 | 注册登录、个人信息、收货地址、商户入驻申请与审核、商户管理 |
| product-service | `backend/services/product-service` | 8102 | 商品列表/详情、分类树、品牌与规格、商品搜索、库存扣减/恢复 |
| order-service | `backend/services/order-service` | 8103 | 购物车、下单（按商户拆单）、支付、退款/退货、订单超时取消 |
| marketing-service | `backend/services/marketing-service` | 8108 | 优惠券模板/领取/核销、积分、促销活动、轮播图 |
| ecommerce-web（C 端） | `frontend/packages/ecommerce-web` | 5173 | 首页、商品搜索与详情、购物车、结算支付、订单与个人中心 |
| ecommerce-admin（B 端） | `frontend/packages/ecommerce-admin` | 5174 | 仪表盘、商品/分类/品牌/规格/库存、订单/退款、用户、商户、营销管理 |

### 功能清单

**C 端商城**

- 首页轮播、商品推荐；深色 / 浅色主题切换（支持跟随系统偏好）
- 商品搜索、分类筛选、商品详情（多规格 SKU）
- 购物车、确认订单（地址、优惠券、积分抵扣）、支付结果页
- 我的订单、订单详情、取消订单、确认收货、退款/退货申请
- 个人中心、收货地址管理、我的优惠券、商户入驻申请

**B 端管理后台**

- 仪表盘统计（订单趋势、销量排行等图表）
- 商品管理：上下架、新增/编辑、分类、品牌、规格参数、库存管理
- 订单管理：查询、发货、取消、退款/退货审核
- 用户管理、商户管理（含入驻申请审核）
- 营销管理：优惠券模板、轮播图

<details>
<summary>前端页面路由</summary>

**C 端（ecommerce-web）**

| 路径 | 页面 | 鉴权 |
|------|------|------|
| `/home` | 首页 | 公开 |
| `/login` | 登录 | 公开 |
| `/register` | 注册（默认 ROLE_USER） | 公开 |
| `/product/:id` | 商品详情 | 公开 |
| `/search` | 搜索结果 | 公开 |
| `/cart` | 购物车 | 需登录 |
| `/order` | 我的订单 | 需登录 |
| `/order/:id` | 订单详情 | 需登录 |
| `/checkout` | 确认订单 | 需登录 |
| `/payment/result` | 支付结果 | 需登录 |
| `/user` | 个人中心 | 需登录 |
| `/user/coupons` | 我的优惠券 | 需登录 |
| `/user/merchant-apply` | 商户入驻申请 | 需登录 |
| `/:pathMatch(.*)*` | 404 | 公开 |

**B 端（ecommerce-admin）**

| 路径 | 页面 | 角色 |
|------|------|------|
| `/admin/login` | 管理员登录 | 公开 |
| `/admin/dashboard` | 仪表盘 | ADMIN, MERCHANT |
| `/admin/products` | 商品列表 | ADMIN, MERCHANT |
| `/admin/products/create` | 新增商品 | ADMIN, MERCHANT |
| `/admin/products/:id/edit` | 编辑商品 | ADMIN, MERCHANT |
| `/admin/brands` | 品牌管理 | ADMIN, MERCHANT |
| `/admin/categories` | 分类管理 | ADMIN, MERCHANT |
| `/admin/inventory` | 库存管理 | ADMIN, MERCHANT |
| `/admin/orders` | 订单管理 | ADMIN, MERCHANT |
| `/admin/refunds` | 退款管理 | ADMIN, MERCHANT |
| `/admin/users` | 用户管理 | ADMIN only |
| `/admin/merchants` | 商户管理（含入驻审核） | ADMIN only |
| `/admin/coupons` | 优惠券管理 | ADMIN, MERCHANT |

</details>

## 系统架构

```mermaid
flowchart LR
    subgraph client["前端应用"]
        WEB["C 端商城<br/>ecommerce-web :5173"]
        ADMIN["B 端管理后台<br/>ecommerce-admin :5174"]
    end

    subgraph gateway["网关层"]
        GW["Gateway :8080<br/>JWT 解析 · 路由转发 · 用户上下文注入"]
    end

    subgraph services["微服务层"]
        US["user-service :8101"]
        PS["product-service :8102"]
        OS["order-service :8103"]
        MS["marketing-service :8108"]
    end

    subgraph infra["基础设施层"]
        NACOS["Nacos :8848<br/>注册中心 / 配置中心"]
        MYSQL[("MySQL 8.0<br/>4 个独立数据库")]
        REDIS[("Redis 7.2<br/>缓存 / 库存锁定")]
        MQ[("RabbitMQ<br/>异步事件 / 延迟消息")]
    end

    WEB --> GW
    ADMIN --> GW
    GW --> US
    GW --> PS
    GW --> OS
    GW --> MS

    US -.-> NACOS
    PS -.-> NACOS
    OS -.-> NACOS
    MS -.-> NACOS

    US --> MYSQL
    PS --> MYSQL
    OS --> MYSQL
    MS --> MYSQL
    PS --> REDIS
    OS --> REDIS
    OS --> MQ
    MQ -.-> PS
    MQ -.-> MS
```

### 微服务内部分层

```text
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
├── config/          # 服务级配置
└── feign/           # Feign 客户端
```

## 技术栈

**后端**

| 技术 | 版本 | 说明 |
|------|------|------|
| JDK | 17 | 运行环境 |
| Spring Boot | 3.2.4 | 基础框架 |
| Spring Cloud | 2023.0.1 | 微服务套件 |
| Spring Cloud Alibaba | 2023.0.1.0 | Nacos 集成 |
| Spring Cloud Gateway | — | API 网关 |
| Nacos | 2.3.2 | 注册中心 + 配置中心 |
| MyBatis-Plus | 3.5.9 | ORM、分页插件、多租户拦截器 |
| MySQL | 8.0 | 关系型数据库（每服务独立库） |
| Redis | 7.2 | 缓存、库存锁定 |
| Spring Cloud Stream + RabbitMQ | 4.1.0 | 函数式消息驱动、TTL 延迟消息 |
| Spring Security + JWT (jjwt) | 0.12.6 | 认证授权 |
| OpenFeign + Spring Cloud LoadBalancer | — | 服务间同步调用 |
| Jakarta Bean Validation | — | 参数校验 |
| SpringDoc OpenAPI 3 | — | API 文档 |

**前端**

| 技术 | 版本 | 说明 |
|------|------|------|
| Vue 3 | ^3.4 | 渐进式前端框架 |
| Vite | ^5.2 | 构建工具 |
| Element Plus | ^2.7 | UI 组件库 |
| Vue Router | ^4.3 | 路由管理（路由级懒加载） |
| Pinia | ^2.1 | 状态管理 |
| Axios | ^1.7 | HTTP 请求（统一封装拦截器） |
| ECharts | ^6.0 | 图表（仅 B 端 Dashboard） |
| @vueuse/core | ^14.3 | 组合式工具（主题切换等） |
| npm workspaces | — | monorepo 管理 |

## 项目结构

```text
.
├── README.md
├── backend/                        # 后端 Maven 多模块项目
│   ├── pom.xml                     # 父 POM，统一版本管理
│   ├── common/                     # 7 个公共模块
│   │   ├── common-core/            #   Result、枚举、异常、工具类
│   │   ├── common-security/        #   JWT 工具、Security 配置
│   │   ├── common-web/             #   全局异常、统一响应、SpringDoc
│   │   ├── common-mybatis/         #   BaseEntity、MP 配置、多租户拦截器
│   │   ├── common-cache/           #   Redis 序列化与缓存配置
│   │   ├── common-mq/              #   Spring Cloud Stream 生产者抽象
│   │   └── common-feign/           #   Feign 拦截器（传递用户上下文）
│   ├── gateway/                    # API 网关（:8080）
│   ├── services/                   # 业务微服务（4 个）
│   │   ├── user-service/           #   用户中心（:8101）
│   │   ├── product-service/        #   商品 / 库存 / 搜索（:8102）
│   │   ├── order-service/          #   订单 / 购物车 / 支付（:8103）
│   │   └── marketing-service/      #   营销 / 优惠券（:8108）
│   ├── sql/                        # 建表脚本 + 种子数据
│   │   ├── 01-user-service.sql
│   │   ├── 02-product-service.sql
│   │   ├── 03-order-service.sql
│   │   ├── 04-marketing-service.sql
│   │   └── 99-seed.sql
│   └── docker/                     # Docker Compose 基础设施
│       └── docker-compose.yml
└── frontend/                       # 前端 npm workspace monorepo
    ├── package.json                # workspace 根配置
    └── packages/
        ├── shared/                 # @ecommerce/shared 共享包
        │   ├── components/         #   BackToTop / BreadcrumbNav / EmptyState
        │   │                       #   ErrorState / LazyImage / SkeletonLoader
        │   ├── styles/             #   tokens.css + element-override.css
        │   ├── utils/              #   request.js（Axios 工厂）+ format.js + regionData.js
        │   └── composables/        #   useAsyncData.js
        ├── ecommerce-web/          # C 端商城（:5173）
        │   └── src/
        │       ├── api/            #   请求层（user / product / cart / order / search / payment / marketing）
        │       ├── components/     #   CHeader / CFooter / ProductCard
        │       ├── layout/         #   WebLayout.vue
        │       ├── router/         #   路由与鉴权（14 条）
        │       ├── store/          #   user.js + theme.js
        │       ├── styles/         #   web.css
        │       └── views/          #   Home / Goods / Order / User / NotFound
        └── ecommerce-admin/        # B 端管理后台（:5174）
            └── src/
                ├── api/            #   请求层（auth / admin / spec）
                ├── layout/         #   AdminLayout.vue
                ├── router/         #   路由与鉴权（12 条）
                ├── store/          #   admin.js
                ├── styles/         #   admin.css
                └── views/          #   Dashboard / GoodsManage / OrderManage / UserManage / System
```

## 快速开始

### 环境要求

| 工具 | 版本 |
|------|------|
| JDK | 17+ |
| Maven | 3.8+ |
| Node.js | 18+ |
| npm | 9+ |
| Docker Desktop | 4.0+ |

### 1. 启动基础设施

```bash
cd backend/docker
docker compose up -d
```

启动后可通过以下地址访问：

| 服务 | 地址 | 账号 / 密码 |
|------|------|-------------|
| MySQL | `localhost:3306` | root / root123 |
| Redis | `localhost:6379` | — |
| Nacos | http://localhost:8848/nacos | nacos / nacos |
| RabbitMQ Management | http://localhost:15672 | guest / guest |

> `backend/sql/` 挂载至 MySQL 容器的 `/docker-entrypoint-initdb.d`，容器首次启动时按文件名顺序自动执行：`01-` ~ `04-` 建库建表，`99-` 写入种子数据。如修改过 SQL 需重新初始化，可执行 `docker compose down -v` 后重新启动。

### 2. 编译并启动后端

```bash
cd backend
mvn clean install -DskipTests
```

建议先启动 Gateway，再启动业务微服务：

```bash
# 终端 1
cd backend/gateway
mvn spring-boot:run

# 终端 2 ~ 5（按需启动）
cd backend/services/user-service && mvn spring-boot:run
cd backend/services/product-service && mvn spring-boot:run
cd backend/services/order-service && mvn spring-boot:run
cd backend/services/marketing-service && mvn spring-boot:run
```

启动完成后，Nacos 控制台应能看到已注册的服务；访问 `http://localhost:8080/api/product/page?page=1&size=10` 验证 Gateway 路由正常。

### 3. 安装依赖并启动前端

```bash
cd frontend
npm install
```

```bash
# 启动 C 端：http://localhost:5173
npm run dev:web

# 启动 B 端：http://localhost:5174
npm run dev:admin
```

两个开发服务器均已配置代理，`/api` 请求自动转发到 `http://localhost:8080`（后端 Gateway）。生产构建命令：`npm run build:web`、`npm run build:admin`；本地预览：`npm run preview:web`、`npm run preview:admin`。

### 4. 访问入口

| 入口 | 地址 |
|------|------|
| C 端商城 | http://localhost:5173 |
| B 端管理后台 | http://localhost:5174 |
| Gateway Swagger UI | http://localhost:8080/swagger-ui.html |
| Nacos 控制台 | http://localhost:8848/nacos |
| RabbitMQ 控制台 | http://localhost:15672 |

## 核心设计

### 认证与用户上下文

- Gateway 是唯一解析 JWT 的节点，校验通过后向请求头写入 `X-User-Id`、`X-Username`、`X-User-Roles`、`X-Merchant-Id`
- 下游服务从请求头读取用户上下文，业务代码通过 `UserContext.get()` 获取当前用户，不再重复解析令牌
- C 端与 B 端使用独立的 localStorage token key（`ecommerce_web_token` / `ecommerce_admin_token`），登录态互不干扰
- 401 响应自动清除 token 并跳转对应登录页

### 多商户数据隔离

- 基于 MyBatis-Plus 多租户插件自动在查询中注入 `merchant_id` 条件
- 隔离表：`t_product`、`t_sku`、`t_stock`、`t_stock_log`、`t_stock_pre_lock`、`t_order`、`t_order_item`、`t_coupon_template`、`t_user_coupon`
- `ROLE_ADMIN` 传入 `X-Merchant-Id: ALL` 跳过租户过滤，可查看所有商户数据
- C 端用户（`merchantId == null`）不做租户过滤，允许浏览全部商品
- `t_merchant_application` 跳过租户过滤，管理员可查看所有入驻申请
- 商户入驻流程：C 端填写资料提交申请 → B 端管理员审核 → 通过后自动创建商户记录并分配 `ROLE_MERCHANT` 角色

### 统一响应与错误码

所有 API 返回 `Result<T>`：

```json
{
  "code": 200,
  "message": "操作成功",
  "data": {},
  "timestamp": 1711008000000
}
```

| 错误码范围 | 模块 |
|-----------|------|
| 200 | 成功 |
| 1xxxx | 用户模块 |
| 2xxxx | 商品模块 |
| 3xxxx | 订单模块 |
| 4xxxx | 支付模块 |
| 5xxxx | 库存模块 |

### 库存扣减与订单超时

```mermaid
flowchart LR
    A["用户下单"] --> B["Redis Lua 原子锁库存"]
    B --> C["生成预锁记录<br/>t_stock_pre_lock"]
    C --> D{"支付状态"}
    D -->|"支付成功"| E["MQ: payment-success"]
    E --> F["DB 乐观锁扣减库存<br/>更新 t_stock / 写入 t_stock_log"]
    F --> G["回写预锁状态<br/>status = 1"]
    D -->|"超时未支付（30 分钟）"| H["释放 Redis 锁定库存"]
    H --> I["回写预锁状态<br/>status = 2"]
```

1. 下单：Redis Lua 脚本原子锁定库存（防超卖），生成预锁记录 `t_stock_pre_lock`
2. 支付成功：消费 `payment-success` 消息，DB 乐观锁（`version` 字段）扣减库存，写入 `t_stock_log`，回写预锁状态
3. 超时未支付：下单时投递 30 分钟延迟消息（RabbitMQ 原生 TTL + DLX，不依赖插件），到期自动取消订单并释放 Redis 锁定库存
4. 定时对账任务兜底，保证跨服务最终一致

### 异步消息（Spring Cloud Stream + RabbitMQ）

采用函数式编程模型（`java.util.function.Consumer`），`@Bean` 方法名与 `spring.cloud.stream.function.definition` 配置值一致。

| 事件 | 生产者 | 消费者 | 说明 |
|------|--------|--------|------|
| `payment-success` | order-service | product-service | 支付成功后持久化扣减库存 |
| `refund-success` | order-service | product-service | 退款成功后恢复库存 |
| `coupon-use` | order-service | marketing-service | 优惠券核销（Feign 失败时 MQ 兜底） |
| `order-timeout` | order-service | order-service | 30 分钟延迟消息，触发超时取消 |
| `inventory-locked` | product-service | product-service | 预锁记录异步落库 |
| `order-created` | order-service | 本地调用 | 下单后清除购物车选中商品 |

**消息可靠性**

- 所有消费者配置 `auto-bind-dlq: true` + `republish-to-dlq: true`，消费失败自动进入死信队列，防止消息丢失
- 关键事件（`payment-success`、`refund-success`）在事务提交后（`afterCommit`）发送
- 跨服务状态对齐依赖：MQ 重试 + 消费幂等 + 定时对账兜底

### 数据库约定

- 每服务独立数据库（database-per-service），物理上共享同一 MySQL 实例
- 雪花算法生成分布式 ID（MyBatis-Plus `IdType.ASSIGN_ID`）
- 核心表逻辑删除（`deleted` 字段）
- 库存表使用乐观锁（`version` 字段）
- 所有业务表包含 `merchant_id` 字段（NOT NULL，默认值 1 为平台自营商户）

### 前端架构要点

- 请求层通过 `createRequest({ tokenKey, loginPath })` 工厂创建 Axios 实例，统一处理请求头注入、`Result<T>` 解包、401 跳转
- `@ecommerce/shared` 提供 6 个通用组件（BackToTop / BreadcrumbNav / EmptyState / ErrorState / LazyImage / SkeletonLoader）、CSS 设计令牌、`createRequest` 工厂、格式化工具与 `useAsyncData`
- C 端支持深色 / 浅色主题切换（CSS 变量 + 持久化 + 跟随系统偏好）
- 路由级懒加载 + vendor 分包（vue-vendor、element-plus、echarts），并配套骨架屏、空状态、错误态、懒加载图片、页面过渡

## API 文档

各服务启动后访问 SpringDoc OpenAPI 文档：

| 服务 | Swagger UI 地址 |
|------|-----------------|
| Gateway | http://localhost:8080/swagger-ui.html |
| user-service | http://localhost:8101/swagger-ui.html |
| product-service | http://localhost:8102/swagger-ui.html |
| order-service | http://localhost:8103/swagger-ui.html |
| marketing-service | http://localhost:8108/swagger-ui.html |

### 常用端点

**C 端（用户端）**

| 方法 | 路径 | 说明 |
|------|------|------|
| POST | `/api/user/login` | 用户登录 |
| POST | `/api/user/register` | 用户注册 |
| GET | `/api/user/info` | 获取当前用户信息 |
| GET | `/api/product/page` | 商品分页列表（仅上架商品） |
| GET | `/api/product/{id}` | 商品详情 |
| POST | `/api/order` | 创建订单 |
| GET | `/api/order/page` | 订单列表 |
| POST | `/api/order/{id}/cancel` | 取消订单 |
| GET | `/api/cart/list` | 购物车列表 |
| POST | `/api/cart/add` | 添加购物车 |

**B 端（管理端）**

| 方法 | 路径 | 说明 |
|------|------|------|
| POST | `/api/admin/login` | 管理员登录 |
| GET | `/api/admin/dashboard` | 仪表盘数据 |
| POST | `/api/admin/product` | 新增商品 |
| PUT | `/api/admin/product/{id}` | 编辑商品 |
| GET | `/api/admin/merchants/applications` | 商户入驻申请列表 |
| POST | `/api/admin/merchants/approve/{id}` | 审核通过商户申请 |
| POST | `/api/admin/merchants/reject/{id}` | 拒绝商户申请 |

## 常见问题

1. **MyBatis-Plus 启动报 `factoryBeanObjectType` 错误**：依赖需使用 `mybatis-plus-spring-boot3-starter`（不是 `mybatis-plus-boot-starter`）。
2. **JDK 版本**：统一使用 JDK 17。
3. **RabbitMQ 管理插件**：`rabbitmq:3.13-management-alpine` 镜像已内置 Management 插件，无需额外安装。
4. **Spring Cloud Stream 函数式模型**：`@Bean` 方法名必须与 `spring.cloud.stream.function.definition` 配置值一致（如 `paymentSuccess()` 对应 `definition: paymentSuccess`）。
5. **前端依赖安装**：前端使用 npm workspace，在 `frontend/` 根目录执行 `npm install` 即安装所有子包依赖（含 `@ecommerce/shared`）。
6. **基础设施重置**：修改 SQL 后需重建数据库时，在 `backend/docker` 下执行 `docker compose down -v` 再 `docker compose up -d`。
