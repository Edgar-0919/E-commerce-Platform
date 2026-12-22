package com.ecommerce.product.inventory.mq;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.ecommerce.core.util.IdGenerator;
import com.ecommerce.product.inventory.mapper.StockLogMapper;
import com.ecommerce.product.inventory.mapper.StockMapper;
import com.ecommerce.product.inventory.mapper.StockPreLockMapper;
import com.ecommerce.product.inventory.model.entity.Stock;
import com.ecommerce.product.inventory.model.entity.StockLog;
import com.ecommerce.product.inventory.model.entity.StockPreLock;
import com.ecommerce.product.inventory.model.event.InventoryLockedEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.function.Consumer;

/**
 * 库存锁定异步消费者 — 接收 Redis Lua 锁定成功事件，异步写入 DB 预扣流水 + 变更日志。
 * <p>
 * 主链路 lockStock 仅做 Redis Lua（~1ms），DB 写入由此 Consumer 异步处理，
 * 解除主链路的 DB I/O 瓶颈，将 lockStock QPS 从 ~700 提升至 ~2000+。
 * <p>
 * 幂等：先检查 pre_lock 是否已存在，避免重复写入。
 * 失败重试：max-attempts=3，失败后进入死信队列，由对账任务兜底。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class InventoryLockedConsumer {

    private final StockPreLockMapper stockPreLockMapper;
    private final StockLogMapper stockLogMapper;
    private final StockMapper stockMapper;

    @Bean
    public Consumer<InventoryLockedEvent> inventoryLocked() {
        return event -> {
            log.info("收到库存锁定事件: orderId={}, skuId={}, qty={}",
                    event.getOrderId(), event.getSkuId(), event.getQuantity());
            persistLockRecord(event);
        };
    }

    @Transactional
    public void persistLockRecord(InventoryLockedEvent event) {
        // 幂等检查：若已存在预扣记录则跳过
        StockPreLock existing = stockPreLockMapper.selectOne(
                new LambdaQueryWrapper<StockPreLock>()
                        .eq(StockPreLock::getOrderId, event.getOrderId())
                        .eq(StockPreLock::getSkuId, event.getSkuId()));
        if (existing != null) {
            log.info("预扣记录已存在(幂等): orderId={}, skuId={}", event.getOrderId(), event.getSkuId());
            return;
        }

        // 写入预扣流水
        StockPreLock preLock = new StockPreLock();
        preLock.setId(IdGenerator.nextId());
        preLock.setOrderId(event.getOrderId());
        preLock.setSkuId(event.getSkuId());
        preLock.setQuantity(event.getQuantity());
        preLock.setStatus(0); // 预扣中
        stockPreLockMapper.insert(preLock);

        // 获取当前 DB 库存用于变更日志
        Stock stock = stockMapper.selectOne(new LambdaQueryWrapper<Stock>()
                .eq(Stock::getSkuId, event.getSkuId()));
        int before = stock != null ? stock.getAvailableStock() : 0;

        // 写入变更日志
        StockLog stockLog = new StockLog();
        stockLog.setSkuId(event.getSkuId());
        stockLog.setOrderId(event.getOrderId());
        stockLog.setType("lock");
        stockLog.setQuantity(event.getQuantity());
        stockLog.setBeforeQty(before);
        stockLog.setAfterQty(Math.max(0, before - event.getQuantity()));
        stockLog.setCreateTime(LocalDateTime.now());
        stockLogMapper.insert(stockLog);

        log.info("库存预扣DB写入完成: orderId={}, skuId={}, qty={}",
                event.getOrderId(), event.getSkuId(), event.getQuantity());
    }
}