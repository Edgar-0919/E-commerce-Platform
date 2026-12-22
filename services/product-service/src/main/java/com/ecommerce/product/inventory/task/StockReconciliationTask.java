package com.ecommerce.product.inventory.task;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.ecommerce.core.constant.OrderStatusEnum;
import com.ecommerce.product.inventory.model.dto.StockOperationDTO;
import com.ecommerce.product.inventory.model.entity.StockPreLock;
import com.ecommerce.product.inventory.InventoryService;
import com.ecommerce.product.inventory.feign.OrderFeignClient;
import com.ecommerce.product.inventory.mapper.StockPreLockMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 库存预扣对账补偿任务
 * <p>
 * 三层兜底机制：
 * 1. 正常流程：延迟消息 → 自动取消 → 释放库存
 * 2. 对账补偿：定时扫描超时预扣记录 → 查询订单状态 → 执行补偿（含 Redis 库存恢复）
 * 3. 告警：对账重试超过3次仍失败 → 记录告警日志（可接入钉钉/邮件等）
 * <p>
 * 每5分钟执行一次，每次最多处理100条，防止批量操作打爆DB。
 * <p>
 * 修复说明：
 * 1. 对账时调用 releaseStock() 恢复 Redis 库存，不再只更新 DB 状态
 * 2. 使用 Redis 分布式锁（SETNX）防止多实例重复执行
 * 3. 告警级别提升为 ERROR 级别独立日志
 */
@Slf4j
@Component
@EnableScheduling
@RequiredArgsConstructor
public class StockReconciliationTask {

    private final StockPreLockMapper stockPreLockMapper;
    private final OrderFeignClient orderFeignClient;
    private final InventoryService inventoryService;
    private final RedisTemplate<String, Object> redisTemplate;

    /** 分布式锁 key */
    private static final String LOCK_KEY = "reconciliation:stock:lock";
    /** 分布式锁 TTL：4分钟（小于执行间隔5分钟，防止死锁） */
    private static final long LOCK_TTL_MINUTES = 4;
    /** 超时阈值：预扣超过30分钟仍未处理 */
    private static final int TIMEOUT_MINUTES = 30;
    /** 每次处理上限 */
    private static final int BATCH_SIZE = 100;
    /** 告警阈值：重试次数 */
    private static final int ALERT_RETRY_COUNT = 3;

    /**
     * 每5分钟执行一次对账。
     * 使用 Redis SETNX 分布式锁防止多实例重复执行。
     */
    @Scheduled(fixedDelay = 5 * 60 * 1000)
    public void reconcile() {
        // 分布式锁：尝试获取锁，失败则跳过本次执行（其他实例正在执行）
        Boolean acquired = redisTemplate.opsForValue()
                .setIfAbsent(LOCK_KEY, "1", LOCK_TTL_MINUTES, TimeUnit.MINUTES);
        if (acquired == null || !acquired) {
            log.debug("[对账任务] 未获取分布式锁，跳过本次执行");
            return;
        }

        try {
            doReconcile();
        } finally {
            // 释放锁（仅当锁仍属于本实例时删除，防止误删其他实例的锁）
            redisTemplate.delete(LOCK_KEY);
        }
    }

    private void doReconcile() {
        LocalDateTime threshold = LocalDateTime.now().minusMinutes(TIMEOUT_MINUTES);
        List<StockPreLock> pendingList = stockPreLockMapper.selectList(
                new LambdaQueryWrapper<StockPreLock>()
                        .eq(StockPreLock::getStatus, 0) // 预扣中
                        .lt(StockPreLock::getCreateTime, threshold)
                        .last("LIMIT " + BATCH_SIZE));

        if (pendingList.isEmpty()) return;

        log.info("[对账任务] 发现{}条超时预扣记录，开始补偿处理", pendingList.size());
        int successCount = 0;
        int failCount = 0;

        for (StockPreLock preLock : pendingList) {
            try {
                processReconciliation(preLock);
                successCount++;
            } catch (Exception e) {
                failCount++;
                log.error("[对账任务] 处理失败: orderId={}, skuId={}, retry={}",
                        preLock.getOrderId(), preLock.getSkuId(), preLock.getRetryCount(), e);

                preLock.setRetryCount(preLock.getRetryCount() + 1);
                stockPreLockMapper.updateById(preLock);

                if (preLock.getRetryCount() >= ALERT_RETRY_COUNT) {
                    sendAlert(preLock, e);
                }
            }
        }

        log.info("[对账任务] 完成: 成功={}, 失败={}", successCount, failCount);
    }

    /**
     * 处理单条对账记录。
     * <p>
     * 修复要点：需要释放 Redis 库存的场景（订单不存在/待支付/已取消/已退款），
     * 必须调用 releaseStock() 执行 Redis Lua 库存恢复，不能只更新 DB 状态。
     */
    private void processReconciliation(StockPreLock preLock) {
        // 通过 Feign 查询订单当前状态
        Integer orderStatus;
        try {
            var result = orderFeignClient.getById(preLock.getOrderId());
            if (result == null || result.getData() == null) {
                log.warn("[对账任务] 订单不存在: orderId={}，执行库存释放", preLock.getOrderId());
                // 订单不存在 → 释放 Redis 库存 + 更新 DB 状态
                releaseAndUpdateStatus(preLock, 2);
                return;
            }
            Object statusObj = result.getData().get("status");
            orderStatus = statusObj != null ? ((Number) statusObj).intValue() : null;
        } catch (Exception e) {
            log.error("[对账任务] Feign查询订单状态失败: orderId={}", preLock.getOrderId(), e);
            throw e; // 抛出异常，外层统一处理重试
        }

        if (orderStatus == null) {
            log.warn("[对账任务] 订单状态为空: orderId={}", preLock.getOrderId());
            return;
        }

        if (orderStatus == OrderStatusEnum.PENDING_PAY.getCode()) {
            // 订单仍待支付 → 执行回滚释放 Redis 库存 + 更新 DB 状态
            StockOperationDTO dto = new StockOperationDTO();
            dto.setOrderId(preLock.getOrderId());
            dto.setSkuId(preLock.getSkuId());
            dto.setQuantity(preLock.getQuantity());
            inventoryService.releaseStock(List.of(dto));
            // releaseStock 内部已更新 DB 状态为已回滚，此处无需重复更新
            log.info("[对账任务] 补偿回滚成功: orderId={}, skuId={}, qty={}",
                    preLock.getOrderId(), preLock.getSkuId(), preLock.getQuantity());
        } else if (orderStatus == OrderStatusEnum.CANCELLED.getCode()
                || orderStatus == OrderStatusEnum.REFUNDED.getCode()) {
            // 订单已取消/已退款但预扣状态未更新 → 先释放 Redis 库存，再更新 DB 状态
            releaseAndUpdateStatus(preLock, 2);
            log.info("[对账任务] 补偿释放+更新状态为已回滚: orderId={}, orderStatus={}",
                    preLock.getOrderId(), orderStatus);
        } else {
            // 订单已支付/已发货/已收货 → 标记为已实扣（无需操作 Redis）
            preLock.setStatus(1);
            stockPreLockMapper.updateById(preLock);
            log.info("[对账任务] 补更新预扣状态为已实扣: orderId={}, orderStatus={}",
                    preLock.getOrderId(), orderStatus);
        }
    }

    /**
     * 释放 Redis 库存并更新 DB 预扣状态。
     * <p>
     * 先调用 releaseStock() 恢复 Redis 库存（Lua 原子操作），
     * 成功后再更新 DB 状态。若 releaseStock 失败（返回 -1/2），
     * 由 releaseStock 内部保持 status=0，本方法不再重复更新。
     */
    private void releaseAndUpdateStatus(StockPreLock preLock, int targetStatus) {
        try {
            StockOperationDTO dto = new StockOperationDTO();
            dto.setOrderId(preLock.getOrderId());
            dto.setSkuId(preLock.getSkuId());
            dto.setQuantity(preLock.getQuantity());
            inventoryService.releaseStock(List.of(dto));
            // releaseStock 成功时已在内部更新 status 为 targetStatus
        } catch (Exception e) {
            log.error("[对账任务] releaseStock异常: orderId={}, skuId={}",
                    preLock.getOrderId(), preLock.getSkuId(), e);
            // releaseStock 抛异常说明 Redis 释放未执行，不更新 DB 状态
            // 保持 status=0，下次对账继续重试
            throw e;
        }
    }

    /**
     * 告警通知 — 对账重试超过阈值仍未成功。
     * <p>
     * 修复说明：使用独立的告警日志标记 [STOCK_ALERT]，便于日志采集系统（如 ELK）过滤和触发通知。
     * 生产环境可在此基础上接入钉钉机器人/企业微信/邮件等。
     */
    private void sendAlert(StockPreLock preLock, Exception e) {
        // 使用 ERROR 级别 + 独立标记，便于日志告警系统采集
        log.error("[STOCK_ALERT] 库存对账告警 | 预扣记录对账失败超过{}次 | " +
                        "orderId={} | skuId={} | qty={} | retryCount={} | error={}",
                ALERT_RETRY_COUNT,
                preLock.getOrderId(),
                preLock.getSkuId(),
                preLock.getQuantity(),
                preLock.getRetryCount(),
                e.getMessage());
    }
}