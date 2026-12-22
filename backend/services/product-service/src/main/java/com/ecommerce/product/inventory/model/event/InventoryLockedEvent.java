package com.ecommerce.product.inventory.model.event;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 库存锁定成功事件 — lockStock 中 Redis Lua 执行成功后发布，
 * 由 Consumer 异步消费写入 DB（pre_lock + stock_log）。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class InventoryLockedEvent {

    /** 订单ID */
    private Long orderId;

    /** SKU ID */
    private Long skuId;

    /** 锁定数量 */
    private Integer quantity;
}