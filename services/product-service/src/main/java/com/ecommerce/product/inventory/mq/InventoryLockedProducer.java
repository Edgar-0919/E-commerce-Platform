package com.ecommerce.product.inventory.mq;

import com.ecommerce.mq.producer.AbstractMqProducer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 库存锁定事件生产者 — 本服务 lockStock 内部调用，发到 product-service 本地 MQ 由 consumer 消费。
 * <p>
 * 使用本服务自身的 MQ binding 而非跨服务发送，避免 Feign + MQ 双层网络开销。
 */
@Slf4j
@Component
public class InventoryLockedProducer extends AbstractMqProducer {

    private static final String BINDING = "inventoryLocked-out-0";

    public void sendInventoryLocked(Object event) {
        send(BINDING, event);
    }
}