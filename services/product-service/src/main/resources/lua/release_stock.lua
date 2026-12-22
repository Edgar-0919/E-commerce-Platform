-- 释放库存：订单取消/超时时调用，退回锁定库存到可用库存
-- KEYS[1]: stock key
-- KEYS[2]: lock key (stock:lock:{orderId}:{skuId}) — 记录该订单锁定的数量
-- ARGV[1]: quantity to release
-- 返回值: 1=成功, -1=lock key 不存在或数量不足, 2=lock key 完全不存在(可能已被清理)
-- 注意：必须同时操作 lock key 和 stock key，保证数据一致性
--
-- 修复说明：
-- 新增返回值 2：区分"lock key 完全不存在"和"数量不匹配"，
-- Java 层根据返回值决定是否回滚 DB 预扣状态（避免纸面释放成功但 Redis 未恢复的缺陷）

local locked = redis.call('get', KEYS[2])
if locked == false then
    return 2  -- lock key 完全不存在，可能已被 TTL 过期清理或 deduct 已删除
end
if tonumber(locked) < tonumber(ARGV[1]) then
    return -1  -- lock key 存在但数量不足，数据异常
end
-- 原子操作：同时减少 lock key 和增加 stock key
local remaining = redis.call('decrby', KEYS[2], ARGV[1])
redis.call('incrby', KEYS[1], ARGV[1])
-- 若 lock key 已归零，删除以节省内存
if remaining <= 0 then
    redis.call('del', KEYS[2])
end
return 1