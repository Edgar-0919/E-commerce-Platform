# JMeter 压力测试教程 — 单 SKU 1000+ QPS

## 1. 测试目标

针对电商平台核心链路（下单 → Redis Lua 库存锁定），验证**单 SKU 在并发下单场景下稳定达到 1000 QPS 以上**，同时确保：

- 库存不超卖（Redis Lua 原子锁 + DB 乐观锁 + 对账兜底）
- 错误率 < 1%
- P95 响应时间 < 500ms

## 2. 环境准备

### 2.1 安装 JMeter

```powershell
# 访问 https://jmeter.apache.org/download_jmeter.cgi 下载 5.6.3 zip 包
# 解压到任意目录，如 D:\tools\apache-jmeter-5.6.3
```

启动 JMeter GUI：
```powershell
cd D:\tools\apache-jmeter-5.6.3\bin
.\jmeter.bat
```

### 2.2 启动基础设施

```bash
cd backend/docker
docker compose up -d
```

### 2.3 初始化数据库

```bash
# 依次执行建表 + 种子数据
mysql -u root -p < backend/sql/01-user-service.sql
mysql -u root -p < backend/sql/02-product-service.sql
mysql -u root -p < backend/sql/03-order-service.sql
mysql -u root -p < backend/sql/04-marketing-service.sql
mysql -u root -p < backend/sql/99-seed.sql
```

### 2.4 启动后端服务

```bash
cd backend
mvn clean install -DskipTests
# 顺序启动：gateway → user-service → product-service → order-service
```

### 2.5 压测前：确保库存充足

目标 SKU `2000`（华为Mate 60 Pro 曜金黑/256GB），种子数据中 `available_stock = 480`。

压测前需要将库存充到足够大（如 100 万），避免库存不足导致测试提前终止：

```sql
USE db_product;
UPDATE t_stock SET total_stock = 1000000, locked_stock = 0, available_stock = 1000000, version = 0 WHERE sku_id = 2000;
```

然后同步 Redis：
```bash
curl -X PUT http://localhost:8080/api/inventory/sync/2000
```

### 2.6 压测前：确保测试用户地址存在

种子数据中用户 `buyer01`（userId=4）已有地址 `addressId=100`。如需更多并发用户，需提前创建地址。

## 3. JMeter Test Plan 结构

```
Test Plan: single-sku-order-stress
├── Config Elements
│   ├── HTTP Request Defaults         → 配置 Gateway 地址
│   ├── HTTP Header Manager           → Content-Type: application/json
│   ├── HTTP Cookie Manager           → 自动管理 Cookie
│   └── CSV Data Set Config           → 读取测试用户凭据
├── setUp Thread Group（仅一次）
│   └── 登录获取 Token                 → 提取 JWT 存入 JMeter 属性
├── Thread Group: 下单压测
│   ├── Sampler: HTTP Request (Login)
│   │   └── Post Processor: JSON Extractor  → 提取 token
│   ├── Sampler: HTTP Request (Create Order)
│   │   ├── Config Element: HTTP Header Manager → 注入 Authorization
│   │   ├── Post Processor: JSON Extractor     → 提取 orderNo, orderId
│   │   └── Assertion: Response Assertion      → 验证 code=200
│   └── Sampler: HTTP Request (Pay)  [可选]
│       └── Assertion: Response Assertion
├── Listeners
│   ├── Aggregate Report
│   ├── Summary Report
│   ├── View Results Tree（仅调试时用）
│   └── Backend Listener（可选，对接 InfluxDB + Grafana）
└── Timer
    └── Synchronizing Timer（集合点，用于瞬间并发）
```

## 4. 逐步构建 JMeter Test Plan

### 4.1 创建 Test Plan

打开 JMeter GUI → File → New → 右键 "Test Plan" → Rename 为 "single-sku-order-stress"

### 4.2 Config Elements

#### 4.2.1 HTTP Request Defaults

右键 Test Plan → Add → Config Element → HTTP Request Defaults

| Field | Value |
|-------|-------|
| Protocol [http] | http |
| Server Name or IP | localhost |
| Port Number | 8080 |

#### 4.2.2 HTTP Header Manager（全局）

右键 Test Plan → Add → Config Element → HTTP Header Manager

| Name | Value |
|------|-------|
| Content-Type | application/json |

#### 4.2.3 CSV Data Set Config

右键 Test Plan → Add → Config Element → CSV Data Set Config

| Field | Value | 说明 |
|-------|-------|------|
| Filename | `test_users.csv` | 测试用户凭据文件 |
| Variable Names | username,password | CSV 列名 |
| Ignore first line | True | 跳过 CSV 表头 |
| Delimiter | , | |
| Sharing mode | Current thread group | |

`test_users.csv` 内容（放在 JMeter bin 目录或使用绝对路径）：
```csv
username,password
buyer01,123456
buyer02,123456
buyer03,123456
```

> **并发用户不够？** 先用 API 批量注册 100 个测试用户，每个用户创建地址，再写入 CSV。批量注册脚本见附录 A。

### 4.3 Thread Group：下单压测

右键 Test Plan → Add → Threads (Users) → Thread Group

| Field | Value | 说明 |
|-------|-------|------|
| Name | 下单压测 | |
| Number of Threads (users) | 200 | 并发线程数，逐步调大 |
| Ramp-up period (seconds) | 30 | 30 秒内启动完所有线程 |
| Loop Count | Infinite | 勾选 "Forever" |
| Scheduler → Duration (seconds) | 300 | 压测 5 分钟 |

> 调优策略：先 50 threads × 30s ramp-up，观察 QPS 和错误率，逐步调大至 200 → 500 → 1000，直到 QPS 达标或碰到系统瓶颈。

### 4.4 Sampler: HTTP Request (Login)

右键 Thread Group → Add → Sampler → HTTP Request

| Field | Value |
|-------|-------|
| Name | Login |
| HTTP Request → Method | POST |
| HTTP Request → Path | /api/user/login |
| Body Data | `{"username":"${username}","password":"${password}"}` |

#### 添加 JSON Extractor

右键 "Login" → Add → Post Processors → JSON Extractor

| Field | Value |
|-------|-------|
| Name | 提取Token |
| Names of created variables | token |
| JSON Path Expressions | `$.data.token` |
| Default Values | NOT_FOUND |

### 4.5 Sampler: HTTP Request (Create Order)

右键 Thread Group → Add → Sampler → HTTP Request

| Field | Value |
|-------|-------|
| Name | Create Order |
| HTTP Request → Method | POST |
| HTTP Request → Path | /api/order |
| Body Data | 见下方 JSON |

```json
{
  "addressId": 100,
  "items": [
    {
      "skuId": 2000,
      "quantity": 1,
      "price": 6999.00
    }
  ]
}
```

> **关键**：所有线程都下单同一个 SKU（2000），这是"单 SKU 压测"的核心 —— 验证 Redis Lua 脚本在高并发下的库存锁定能力。

#### 添加 HTTP Header Manager（请求级）

右键 "Create Order" → Add → Config Element → HTTP Header Manager

| Name | Value |
|------|-------|
| Authorization | Bearer ${token} |

#### 添加 JSON Extractor

右键 "Create Order" → Add → Post Processors → JSON Extractor

| Field | Value |
|-------|-------|
| Name | 提取OrderNo |
| Names of created variables | orderNo |
| JSON Path Expressions | `$.data.orderNo` |
| Default Values | NOT_FOUND |

#### 添加 Response Assertion

右键 "Create Order" → Add → Assertions → Response Assertion

| Field | Value |
|-------|-------|
| Apply to | Main sample only |
| Field to Test | Text Response |
| Pattern Matching Rules | Contains |
| Patterns to Test | `"code":200` |

### 4.6 Sampler: HTTP Request (Pay) [可选]

下单成功后模拟支付，测试完整链路：

右键 Thread Group → Add → Sampler → HTTP Request

| Field | Value |
|-------|-------|
| Name | Simulate Pay |
| HTTP Request → Method | POST |
| HTTP Request → Path | /api/payment/callback/simulate/${orderNo} |

同样添加 HTTP Header Manager（Authorization: Bearer ${token}）。

### 4.7 Listeners

右键 Thread Group → Add → Listener → Aggregate Report
右键 Thread Group → Add → Listener → Summary Report
右键 Thread Group → Add → Listener → View Results Tree（仅调试时启用，压测时禁用）

> **压测时务必禁用 View Results Tree**，它消耗大量内存，严重影响压测准确性。

### 4.8 Synchronizing Timer（集合点）

右键 Thread Group → Add → Timer → Synchronizing Timer

| Field | Value | 说明 |
|-------|-------|------|
| Number of Simulated Users to Group by | 50 | 每攒够 50 个线程一起发请求 |
| Timeout in milliseconds | 5000 | 超时不再等待 |

> 放在 "Create Order" 请求之前，制造瞬时并发冲击，测试 Redis Lua 脚本的真正并发能力。

## 5. 命令行执行（推荐）

GUI 模式适合调试，真正的压测用命令行：

```powershell
# 先保存测试计划为 jmeter_test_plan.jmx

# 命令行执行
cd D:\tools\apache-jmeter-5.6.3\bin

# 基础执行
.\jmeter -n -t "D:\@works\E-commerce platform\jmeter_test_plan.jmx" -l result.jtl -e -o report

# 带参数覆盖（方便调参）
.\jmeter -n -t "D:\@works\E-commerce platform\jmeter_test_plan.jmx" `
  -Jthreads=200 -Jrampup=30 -Jduration=300 `
  -l result.jtl -e -o report
```

参数说明：
- `-n`：非 GUI 模式
- `-t`：测试计划文件路径
- `-l`：结果输出文件（.jtl）
- `-e -o report`：生成 HTML 报告到 report 目录

## 6. 压测步骤

### 6.1 渐进式加压

不要一步到位，按以下梯度逐步加压：

| 轮次 | Threads | Ramp-up | Duration | 目标 QPS | 观察重点 |
|------|---------|---------|----------|----------|----------|
| 1 | 50 | 30s | 2min | ~100 | 功能正确性，无错误 |
| 2 | 100 | 30s | 3min | ~300 | 响应时间趋势 |
| 3 | 200 | 30s | 5min | ~600 | 错误率、CPU/内存 |
| 4 | 500 | 60s | 5min | ~1000 | Redis 连接数、DB 连接池 |
| 5 | 1000 | 120s | 10min | ~1500+ | 系统瓶颈定位 |

### 6.2 监控指标

压测期间同时观察：

```powershell
# 1. Redis 库存变化（验证无超卖）
redis-cli
> get stock:sku:2000
> keys stock:lock:* | wc -l

# 2. 数据库连接数
mysql -u root -p -e "SHOW PROCESSLIST;"

# 3. 服务日志
# 观察是否有异常、超时、重试日志
```

## 7. 结果分析

### 7.1 Aggregate Report 关键指标

| 指标 | 含义 | 目标值 |
|------|------|--------|
| # Samples | 总请求数 | — |
| Average | 平均响应时间(ms) | < 200ms |
| Median | 中位数响应时间 | < 150ms |
| 90% Line | 90%请求响应时间 | < 300ms |
| 95% Line | 95%请求响应时间 | < 500ms |
| 99% Line | 99%请求响应时间 | < 1000ms |
| Throughput | 吞吐量（QPS） | **> 1000** |
| Error% | 错误率 | < 1% |

### 7.2 验证库存不超卖

压测结束后，验证库存数据一致性：

```sql
-- 1. 查看 DB 库存
SELECT t.total_stock, t.locked_stock, t.available_stock, t.version
FROM t_stock t WHERE t.sku_id = 2000;

-- 2. 查看 Redis 库存
-- redis-cli: get stock:sku:2000

-- 3. 计算已成功订单数
SELECT COUNT(*) FROM t_order o
JOIN t_order_item oi ON o.id = oi.order_id
WHERE oi.sku_id = 2000 AND o.status != 4;

-- 4. 验证：total_stock = 已下单数 + available_stock + locked_stock（应在合理范围）
```

### 7.3 HTML 报告

命令行执行后自动生成 `report/index.html`，包含：

- **APDEX**（应用性能指数）：目标 > 0.9
- **Requests Summary**：各请求类型的成功/失败饼图
- **Statistics**：详细统计表
- **Response Times Over Time**：响应时间趋势图
- **Transactions Per Second**：QPS 趋势图

## 8. 常见问题与调优

### 8.1 JMeter 本身成为瓶颈

- 单台 JMeter 最多产生约 2000-5000 QPS（取决于机器配置）
- 如果 QPS 上不去，先用任务管理器查看 JMeter 进程 CPU 是否跑满
- 解决方案：分布式压测（多台机器运行 JMeter Server，一台 Master 控制）

### 8.2 连接池耗尽

MySQL 默认 `max_connections = 151`，高并发下可能耗尽：
```sql
-- 临时调大
SET GLOBAL max_connections = 500;
```

### 8.3 Redis 连接数不足

Lettuce 默认连接池较小，在 `product-service` 的 `application.yml` 中调整：
```yaml
spring:
  data:
    redis:
      lettuce:
        pool:
          max-active: 50
          max-idle: 20
          min-idle: 10
```

### 8.4 模拟登录成为瓶颈

如果登录接口本身成为瓶颈，可将 token 提前生成，用 CSV 文件直接读取 token 而非每次登录：

```csv
username,password,token
buyer01,123456,eyJhbGciOiJIUzI1NiJ9...
```

然后在 Create Order 请求中直接使用 `${token}` 变量，跳过 Login 步骤。

## 9. 附录 A：批量创建测试用户脚本

```powershell
# 批量注册 100 个测试用户 + 创建地址
# 保存为 create_test_users.ps1，放在项目根目录

$gateway = "http://localhost:8080"

for ($i = 1; $i -le 100; $i++) {
    $username = "perfuser{0:D3}" -f $i
    $body = @{
        username = $username
        password = "123456"
        nickname = "压测用户$i"
        phone    = "1380000{0:D4}" -f $i
    } | ConvertTo-Json

    # 注册
    $response = Invoke-RestMethod -Uri "$gateway/api/user/register" -Method Post -Body $body -ContentType "application/json"
    
    if ($response.code -eq 200) {
        # 登录获取 token
        $loginBody = @{ username = $username; password = "123456" } | ConvertTo-Json
        $loginResp = Invoke-RestMethod -Uri "$gateway/api/user/login" -Method Post -Body $loginBody -ContentType "application/json"
        $token = $loginResp.data.token
        
        # 创建地址
        $addrBody = @{
            receiverName = "测试用户$i"
            phone        = "1380000{0:D4}" -f $i
            province     = "广东省"
            city         = "深圳市"
            district     = "南山区"
            detail       = "测试地址$i"
            isDefault    = $true
        } | ConvertTo-Json
        
        Invoke-RestMethod -Uri "$gateway/api/user/address" -Method Post -Body $addrBody -ContentType "application/json" -Headers @{ Authorization = "Bearer $token" }
        
        Write-Host "用户 $username 创建完成"
    }
}

Write-Host "全部完成"
```

> 注意：`/api/user/address` 接口路径需确认，实际可能为 `/api/user/addresses`，请根据实际 API 调整。

## 10. 附录 B：单机 JMeter 调优参数

`bin/jmeter.bat` 中调整 JVM 参数：

```bash
# 默认
HEAP="-Xms1g -Xmx1g"

# 压测推荐（根据机器内存调整）
HEAP="-Xms4g -Xmx4g -XX:MaxMetaspaceSize=256m"
```

同时修改 `bin/jmeter.properties`：
```properties
# 关闭不必要的日志
jmeter.save.saveservice.output_format=csv
jmeter.save.saveservice.assertion_results_failure_message=false
jmeter.save.saveservice.assertion_results=none

# 减少 GC 开销
summariser.interval=30
```

## 11. 附录 C：测试计划 JMX 文件生成

GUI 操作步骤：
1. 按第 4 节逐步构建
2. File → Save Test Plan as → `single_sku_stress_test.jmx`
3. 用命令行执行

---

**预期结果**：单 SKU 下单压测稳定在 1000+ QPS，Redis Lua 原子锁无超卖，错误率 < 1%，P95 < 500ms。