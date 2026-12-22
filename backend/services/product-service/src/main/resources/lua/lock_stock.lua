-- 锁定库存：下单时调用，原子性地检查库存并扣减可用库存
-- KEYS[1]: stock key (stock:sku:{skuId})
-- KEYS[2]: lock key (stock:lock:{orderId}:{skuId}) — 在 Lua 内原子写入，避免与 decrby 分离
-- ARGV[1]: quantity to lock
-- ARGV[2]: lock TTL in seconds (默认 1800 = 30分钟)
-- 返回值: 1=成功, 0=库存不足, -1=库存未初始化, 2=幂等(已锁定)
--
-- 修复说明：
-- 1. lock key 的 SET 与 stock key 的 DECRBY 在同一 Lua 脚本内原子执行，消除进程崩溃导致库存丢失的缺陷
-- 2. 增加幂等检查：若 lock key 已存在，返回 2 表示已锁定，避免 Feign 重试导致重复扣减
-- 3. lock key 设置 TTL，防止内存泄漏

-- 幂等检查：若该订单+SKU 已锁定，直接返回成功
local existingLock = redis.call('exists', KEYS[2])
if existingLock == 1 then
    return 2  -- already locked (idempotent)
end

local stock = tonumber(redis.call('get', KEYS[1]))
if stock == nil then
    return -1  -- stock key not found (not initialized)
end
if stock >= tonumber(ARGV[1]) then
    redis.call('decrby', KEYS[1], ARGV[1])
    -- 原子写入 lock key + TTL，与 stock key 扣减在同一事务中
    redis.call('set', KEYS[2], ARGV[1], 'EX', ARGV[2])
    return 1  -- lock success
else
    return 0  -- insufficient stock
end