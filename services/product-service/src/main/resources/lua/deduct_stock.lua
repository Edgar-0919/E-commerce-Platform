-- 确认扣减：支付成功后调用，清除锁定记录
-- KEYS[1]: lock key (stock:lock:{orderId}:{skuId})
-- ARGV[1]: quantity to deduct
-- 返回值: 1=成功, -1=lock key 不存在或数量不足, 2=lock key 完全不存在(可能已被清理)
-- 注意：stock key 在锁定时已扣减，此处只清理 lock key，DB 持久化由 Java 层完成
--
-- 修复说明：
-- 扣减后若 lock key 归零则删除，不再残留空 key

local locked = redis.call('get', KEYS[1])
if locked == false then
    return 2  -- lock key 完全不存在
end
if tonumber(locked) < tonumber(ARGV[1]) then
    return -1  -- 数量不足
end
local remaining = redis.call('decrby', KEYS[1], ARGV[1])
if remaining <= 0 then
    redis.call('del', KEYS[1])
end
return 1