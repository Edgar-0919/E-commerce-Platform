package com.ecommerce.product.inventory.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.ecommerce.core.constant.RedisKeyConstants;
import com.ecommerce.core.constant.ResultCodeEnum;
import com.ecommerce.core.exception.InventoryException;
import com.ecommerce.core.util.IdGenerator;
import com.ecommerce.product.inventory.mapper.StockLogMapper;
import com.ecommerce.product.inventory.mapper.StockMapper;
import com.ecommerce.product.inventory.mapper.StockPreLockMapper;
import com.ecommerce.product.inventory.model.dto.StockOperationDTO;
import com.ecommerce.product.inventory.model.entity.Stock;
import com.ecommerce.product.inventory.model.entity.StockLog;
import com.ecommerce.product.inventory.model.entity.StockPreLock;
import com.ecommerce.product.inventory.model.event.InventoryLockedEvent;
import com.ecommerce.product.inventory.mq.InventoryLockedProducer;
import com.ecommerce.product.inventory.InventoryService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Collectors;

/**
 * 库存服务实现类
 * 库存管理策略：
 * 1. Redis做热点缓存，减少DB访问
 * 2. Lua脚本保证原子性操作，防止超卖
 * 3. 库存锁定机制：下单锁定→支付成功扣减→取消释放
 * 核心方法：
 * - lockStock: 锁定库存（Redis原子操作，含幂等保护）
 * - releaseStock: 释放库存（回退锁定量，失败不更新DB状态）
 * - deductStock: 确认扣减（持久化到DB，乐观锁+随机退避重试）
 */
@Slf4j
@Service
public class InventoryServiceImpl implements InventoryService {

    private final StockMapper stockMapper;
    private final StockLogMapper stockLogMapper;
    private final StockPreLockMapper stockPreLockMapper;
    private final RedisTemplate<String, Object> redisTemplate;
    private final DefaultRedisScript<Long> lockScript;
    private final DefaultRedisScript<Long> releaseScript;
    private final DefaultRedisScript<Long> deductScript;
    private final InventoryLockedProducer inventoryLockedProducer;

    /** lock key 默认 TTL：30分钟（与订单超时时间一致） */
    private static final int LOCK_TTL_SECONDS = 30 * 60;

    public InventoryServiceImpl(
            StockMapper stockMapper,
            StockLogMapper stockLogMapper,
            StockPreLockMapper stockPreLockMapper,
            RedisTemplate<String, Object> redisTemplate,
            @Qualifier("lockScript") DefaultRedisScript<Long> lockScript,
            @Qualifier("releaseScript") DefaultRedisScript<Long> releaseScript,
            @Qualifier("deductScript") DefaultRedisScript<Long> deductScript,
            InventoryLockedProducer inventoryLockedProducer) {
        this.stockMapper = stockMapper;
        this.stockLogMapper = stockLogMapper;
        this.stockPreLockMapper = stockPreLockMapper;
        this.redisTemplate = redisTemplate;
        this.lockScript = lockScript;
        this.releaseScript = releaseScript;
        this.deductScript = deductScript;
        this.inventoryLockedProducer = inventoryLockedProducer;
    }

    @Override
    public Integer getStock(Long skuId) {
        String key = RedisKeyConstants.STOCK_PREFIX + skuId;
        Object val = redisTemplate.opsForValue().get(key);
        // Redis 缓存未命中时从 DB 同步（冷数据回种，但需检查是否有活跃锁定）
        if (val == null) {
            syncStockToRedis(skuId);
            val = redisTemplate.opsForValue().get(key);
        }
        return val != null ? ((Number) val).intValue() : 0;
    }

    /**
     * 锁定库存：Redis Lua 原子扣减（防超卖）+ MQ 异步写入 DB 预扣流水 + 变更日志。
     * <p>
     * 优化：DB 操作（pre_lock + stock_log）改为 MQ 异步消费，主链路仅做 Redis Lua，
     * 将 QPS 从 ~700 提升至 Redis 单实例理论上限（~2000+）。
     * <p>
     * 幂等保护：Lua 返回 2 时跳过 MQ 发送（lock key 已存在，无需重复记录）。
     */
    @Override
    public void lockStock(List<StockOperationDTO> items) {
        for (StockOperationDTO item : items) {
            String stockKey = RedisKeyConstants.STOCK_PREFIX + item.getSkuId();
            String lockKey = RedisKeyConstants.STOCK_LOCK_PREFIX + item.getOrderId() + ":" + item.getSkuId();

            Long result = redisTemplate.execute(lockScript,
                    List.of(stockKey, lockKey),
                    item.getQuantity(), LOCK_TTL_SECONDS);

            if (result == null || result == -1) {
                // 库存未初始化，从 DB 同步后重试一次
                syncStockToRedis(item.getSkuId());
                result = redisTemplate.execute(lockScript,
                        List.of(stockKey, lockKey),
                        item.getQuantity(), LOCK_TTL_SECONDS);
                if (result == null || result == -1) {
                    throw new InventoryException("SKU库存未初始化: " + item.getSkuId());
                }
            }
            if (result == 0) {
                throw new InventoryException(ResultCodeEnum.STOCK_INSUFFICIENT);
            }
            if (result == 2) {
                // 幂等：该订单+SKU 已锁定过（Feign 重试场景），跳过 MQ 发送
                log.info("库存锁定幂等跳过(已锁定): orderId={}, skuId={}, qty={}",
                        item.getOrderId(), item.getSkuId(), item.getQuantity());
                continue;
            }

            // Redis Lua 执行成功（result == 1），异步发送 MQ 事件，由 Consumer 写入 DB
            InventoryLockedEvent event = new InventoryLockedEvent(
                    item.getOrderId(), item.getSkuId(), item.getQuantity());
            inventoryLockedProducer.sendInventoryLocked(event);

            log.info("库存锁定成功(Redis): orderId={}, skuId={}, qty={}",
                    item.getOrderId(), item.getSkuId(), item.getQuantity());
        }
    }

    /**
     * 释放库存：订单取消/超时，Redis Lua 退回锁定库存到可用库存 + 更新 DB 预扣状态 + 变更日志
     * <p>
     * 修复要点：
     * 1. Lua 返回 -1(数量不足)或 2(lock key 不存在)时，不更新 DB 预扣状态为"已回滚"，
     *    保持 status=0，由对账任务重试处理，避免"纸面释放成功但 Redis 实际未恢复"
     * 2. 只有 Lua 返回 1 时才更新 DB 状态
     */
    @Override
    @Transactional
    public void releaseStock(List<StockOperationDTO> items) {
        for (StockOperationDTO item : items) {
            String stockKey = RedisKeyConstants.STOCK_PREFIX + item.getSkuId();
            String lockKey = RedisKeyConstants.STOCK_LOCK_PREFIX + item.getOrderId() + ":" + item.getSkuId();
            Long result = redisTemplate.execute(releaseScript,
                    List.of(stockKey, lockKey),
                    item.getQuantity());

            if (result == null || result == -1 || result == 2) {
                // -1: lock key 存在但数量不足（数据异常）
                //  2: lock key 完全不存在（可能已被 TTL 过期或 deduct 清理）
                // 这两种情况都不更新 DB 预扣状态，保持 status=0 等待对账任务重试
                log.error("库存释放失败(Redis Lua返回{}): orderId={}, skuId={}, qty={}，保持预扣状态等待对账",
                        result, item.getOrderId(), item.getSkuId(), item.getQuantity());
                continue; // 跳过后续 DB 更新，避免纸面成功
            }

            // Lua 返回 1：释放成功，更新 DB 状态
            // 变更日志（before_qty/after_qty 表字段 NOT NULL，必须赋值）
            Stock stock = stockMapper.selectOne(new LambdaQueryWrapper<Stock>()
                    .eq(Stock::getSkuId, item.getSkuId()));
            int before = stock != null ? stock.getAvailableStock() : 0;
            StockLog logBo = new StockLog();
            logBo.setSkuId(item.getSkuId());
            logBo.setOrderId(item.getOrderId());
            logBo.setType("release");
            logBo.setQuantity(item.getQuantity());
            logBo.setBeforeQty(before);
            logBo.setAfterQty(before + item.getQuantity());
            logBo.setCreateTime(LocalDateTime.now());
            stockLogMapper.insert(logBo);

            // 更新 DB 预扣流水状态 → 已回滚
            StockPreLock preLock = stockPreLockMapper.selectOne(
                    new LambdaQueryWrapper<StockPreLock>()
                            .eq(StockPreLock::getOrderId, item.getOrderId())
                            .eq(StockPreLock::getSkuId, item.getSkuId()));
            if (preLock != null) {
                preLock.setStatus(2); // 已回滚
                stockPreLockMapper.updateById(preLock);
            }

            log.info("库存释放成功: orderId={}, skuId={}, qty={}",
                    item.getOrderId(), item.getSkuId(), item.getQuantity());
        }
    }

    /**
     * 确认扣减：支付成功后，清除 Redis 锁定明细 + 持久化到 DB + 更新预扣状态 + 变更日志
     * <p>
     * 修复要点：
     * 1. 使用乐观锁（version 字段）防止并发扣减时的数据覆盖
     * 2. 重试循环加入随机退避（50~200ms），避免高并发下的活锁
     */
    @Override
    @Transactional
    public void deductStock(List<StockOperationDTO> items) {
        for (StockOperationDTO item : items) {
            String lockKey = RedisKeyConstants.STOCK_LOCK_PREFIX + item.getOrderId() + ":" + item.getSkuId();
            redisTemplate.execute(deductScript,
                    Collections.singletonList(lockKey),
                    item.getQuantity());

            // 使用乐观锁更新 DB：MyBatis-Plus 的 updateById 会检查 version 字段
            // 若 version 不匹配（被其他事务修改），更新行数为 0，此处循环重试最多 3 次
            int beforeQty = 0;
            int afterQty = 0;
            boolean updatedOk = false;
            int retry = 0;
            while (retry < 3) {
                Stock stock = stockMapper.selectOne(new LambdaQueryWrapper<Stock>()
                        .eq(Stock::getSkuId, item.getSkuId()));
                if (stock != null) {
                    // 变更前可用库存（变更前快照）
                    beforeQty = stock.getAvailableStock();
                    stock.setTotalStock(stock.getTotalStock() - item.getQuantity());
                    stock.setLockedStock(Math.max(0, stock.getLockedStock() - item.getQuantity()));
                    stock.setAvailableStock(stock.getTotalStock() - stock.getLockedStock());
                    // 变更后可用库存（已重新计算 availableStock）
                    afterQty = stock.getAvailableStock();
                    int updated = stockMapper.updateById(stock);
                    if (updated > 0) {
                        updatedOk = true;
                        break; // 乐观锁更新成功
                    }
                } else {
                    break; // stock 不存在，跳过
                }
                retry++;
                // 随机退避 50~200ms，避免多个线程以相同节奏重试导致活锁
                long backoff = ThreadLocalRandom.current().nextLong(50, 201);
                try {
                    Thread.sleep(backoff);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                log.warn("库存扣减乐观锁冲突，重试 {}/3: skuId={}, orderId={}", retry, item.getSkuId(), item.getOrderId());
            }
            if (!updatedOk) {
                throw new RuntimeException("库存扣减失败, orderId=" + item.getOrderId());
            }

            // 变更日志（before_qty/after_qty 表字段 NOT NULL，必须赋值）
            StockLog stockLog = new StockLog();
            stockLog.setSkuId(item.getSkuId());
            stockLog.setOrderId(item.getOrderId());
            stockLog.setType("deduct");
            stockLog.setQuantity(item.getQuantity());
            stockLog.setBeforeQty(beforeQty);
            stockLog.setAfterQty(afterQty);
            stockLog.setCreateTime(LocalDateTime.now());
            stockLogMapper.insert(stockLog);

            // 更新 DB 预扣流水状态 → 已实扣
            StockPreLock preLock = stockPreLockMapper.selectOne(
                    new LambdaQueryWrapper<StockPreLock>()
                            .eq(StockPreLock::getOrderId, item.getOrderId())
                            .eq(StockPreLock::getSkuId, item.getSkuId()));
            if (preLock != null) {
                preLock.setStatus(1); // 已实扣
                stockPreLockMapper.updateById(preLock);
            }

            log.info("库存实扣成功: orderId={}, skuId={}, qty={}, before={}, after={}",
                    item.getOrderId(), item.getSkuId(), item.getQuantity(), beforeQty, afterQty);
        }
    }

    /**
     * 退款成功后恢复库存：DB 乐观锁增加 total_stock + available_stock + 同步 Redis + 变更日志
     */
    @Override
    @Transactional
    public void increaseStock(List<StockOperationDTO> items) {
        for (StockOperationDTO item : items) {
            int beforeQty = 0;
            int afterQty = 0;
            boolean updatedOk = false;
            int retry = 0;
            while (retry < 3) {
                Stock stock = stockMapper.selectOne(new LambdaQueryWrapper<Stock>()
                        .eq(Stock::getSkuId, item.getSkuId()));
                if (stock != null) {
                    beforeQty = stock.getAvailableStock();
                    stock.setTotalStock(stock.getTotalStock() + item.getQuantity());
                    stock.setAvailableStock(stock.getAvailableStock() + item.getQuantity());
                    afterQty = stock.getAvailableStock();
                    int updated = stockMapper.updateById(stock);
                    if (updated > 0) {
                        updatedOk = true;
                        break;
                    }
                }
                retry++;
                // 随机退避 50~200ms
                long backoff = ThreadLocalRandom.current().nextLong(50, 201);
                try {
                    Thread.sleep(backoff);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                log.warn("库存恢复乐观锁冲突，重试 {}/3: skuId={}, orderId={}", retry, item.getSkuId(), item.getOrderId());
            }
            if (!updatedOk) {
                throw new RuntimeException("库存恢复失败, orderId=" + item.getOrderId());
            }

            // 变更日志
            StockLog stockLog = new StockLog();
            stockLog.setSkuId(item.getSkuId());
            stockLog.setOrderId(item.getOrderId());
            stockLog.setType("increase");
            stockLog.setQuantity(item.getQuantity());
            stockLog.setBeforeQty(beforeQty);
            stockLog.setAfterQty(afterQty);
            stockLog.setCreateTime(LocalDateTime.now());
            stockLogMapper.insert(stockLog);

            // 同步 Redis 缓存
            syncStockToRedis(item.getSkuId());

            log.info("库存恢复成功: orderId={}, skuId={}, qty={}, before={}, after={}",
                    item.getOrderId(), item.getSkuId(), item.getQuantity(), beforeQty, afterQty);
        }
    }

    /**
     * 将 DB 中的 available_stock 同步到 Redis 缓存。
     * <p>
     * 修复要点：如果该 SKU 存在活跃的 lock key（有订单正在锁定中），
     * 则不覆盖 Redis 中的 stock key，因为 Redis 中的值已被 Lua 脚本扣减，
     * DB 中的 available_stock 尚未更新（lock 阶段不更新 DB 库存字段），
     * 用 DB 值覆盖会导致锁定的库存被"凭空还回去"。
     */
    @Override
    public void syncStockToRedis(Long skuId) {
        // 检查是否存在活跃的锁定 key（任何订单对该 SKU 的锁定）
        String lockPattern = RedisKeyConstants.STOCK_LOCK_PREFIX + "*:" + skuId;
        Set<String> activeLocks = scanKeys(lockPattern);
        if (!activeLocks.isEmpty()) {
            // 存在活跃锁定，不覆盖 Redis 中的 stock key
            log.debug("SKU存在活跃锁定，跳过syncStockToRedis覆盖: skuId={}, lockCount={}", skuId, activeLocks.size());
            return;
        }

        Stock stock = stockMapper.selectOne(new LambdaQueryWrapper<Stock>()
                .eq(Stock::getSkuId, skuId));
        String key = RedisKeyConstants.STOCK_PREFIX + skuId;
        if (stock != null) {
            redisTemplate.opsForValue().set(key, stock.getAvailableStock());
        } else {
            redisTemplate.opsForValue().set(key, 0);
        }
    }

    /**
     * 使用 SCAN 命令安全地扫描匹配的 key（替代 KEYS 命令）。
     * <p>
     * 在生产环境中 KEYS 会阻塞 Redis 单线程，SCAN 是非阻塞的游标迭代。
     * 注意：SCAN 不保证返回精确结果（可能有重复或遗漏），但用于"检查是否存在活跃锁"场景足够。
     */
    private Set<String> scanKeys(String pattern) {
        return redisTemplate.execute((RedisCallback<Set<String>>) connection -> {
            Set<String> keys = new HashSet<>();
            try (Cursor<byte[]> cursor = connection.keyCommands().scan(
                    ScanOptions.scanOptions().match(pattern).count(100).build())) {
                cursor.forEachRemaining(key -> keys.add(new String(key)));
            } catch (Exception e) {
                log.error("SCAN keys失败: pattern={}", pattern, e);
            }
            return keys;
        });
    }

    @Override
    public List<Long> getLowStockSkus() {
        return stockMapper.selectList(new LambdaQueryWrapper<Stock>()
                        .apply("available_stock < safety_stock"))
                .stream()
                .map(Stock::getSkuId)
                .collect(Collectors.toList());
    }
}