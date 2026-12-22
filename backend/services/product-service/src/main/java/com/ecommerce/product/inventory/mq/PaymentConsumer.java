package com.ecommerce.product.inventory.mq;

import com.ecommerce.core.constant.RedisKeyConstants;
import com.ecommerce.product.inventory.model.dto.StockOperationDTO;
import com.ecommerce.product.inventory.InventoryService;
import com.ecommerce.product.model.entity.Product;
import com.ecommerce.product.mapper.ProductMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * 库存消息消费者 — 接收支付成功事件，触发库存扣减和销量递增
 * <p>
 * 修复说明：使用 SCAN 命令替代 KEYS 命令扫描 lock key，避免生产环境 Redis 阻塞。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PaymentConsumer {

    private final InventoryService inventoryService;
    private final RedisTemplate<String, Object> redisTemplate;
    private final ProductMapper productMapper;

    @Bean
    public Consumer<Map<String, Object>> paymentSuccess() {
        return message -> {
            Long orderId = toLong(message.get("orderId"));
            String paymentNo = (String) message.get("paymentNo");
            log.info("收到支付成功事件: orderId={}, paymentNo={}", orderId, paymentNo);

            if (orderId == null) {
                log.error("支付成功事件缺少orderId: {}", message);
                return;
            }

            // 使用 SCAN 命令扫描 Redis 中该订单的所有锁定量 key: stock:lock:{orderId}:*
            String lockKeyPattern = RedisKeyConstants.STOCK_LOCK_PREFIX + orderId + ":*";
            Set<String> lockKeys = scanKeys(lockKeyPattern);
            if (lockKeys.isEmpty()) {
                log.warn("未找到订单锁定量记录, 可能已被处理: orderId={}", orderId);
                return;
            }

            // 构建 StockOperationDTO 列表，调用 deductStock 完成持久化
            List<StockOperationDTO> items = new ArrayList<>();
            for (String key : lockKeys) {
                String skuIdStr = key.substring(key.lastIndexOf(":") + 1);
                Long skuId = Long.parseLong(skuIdStr);
                Object qtyObj = redisTemplate.opsForValue().get(key);
                if (qtyObj != null) {
                    StockOperationDTO dto = new StockOperationDTO();
                    dto.setOrderId(orderId);
                    dto.setSkuId(skuId);
                    dto.setQuantity(((Number) qtyObj).intValue());
                    items.add(dto);
                }
            }

            if (items.isEmpty()) {
                log.warn("锁定量为空, 无法扣减: orderId={}", orderId);
                return;
            }

            try {
                inventoryService.deductStock(items);
                log.info("库存扣减完成: orderId={}, skuCount={}", orderId, items.size());

                // 更新商品销量
                updateProductSales(orderId, message);

            } catch (Exception e) {
                log.error("库存扣减失败: orderId={}, error={}", orderId, e.getMessage());
                throw new RuntimeException("库存扣减失败, orderId=" + orderId, e);
            }
        };
    }

    @SuppressWarnings("unchecked")
    private void updateProductSales(Long orderId, Map<String, Object> message) {
        try {
            List<Map<String, Object>> orderItems = (List<Map<String, Object>>) message.get("orderItems");
            if (orderItems == null || orderItems.isEmpty()) {
                log.warn("订单明细为空, 跳过销量更新: orderId={}", orderId);
                return;
            }

            for (Map<String, Object> item : orderItems) {
                Long productId = toLong(item.get("productId"));
                Integer quantity = item.get("quantity") instanceof Number
                        ? ((Number) item.get("quantity")).intValue() : null;

                if (productId != null && quantity != null && quantity > 0) {
                    Product product = productMapper.selectById(productId);
                    if (product != null) {
                        int newSales = (product.getSalesCount() != null ? product.getSalesCount() : 0) + quantity;
                        product.setSalesCount(newSales);
                        productMapper.updateById(product);
                        log.info("销量更新成功: productId={}, salesCount={}", productId, newSales);
                    }
                }
            }
        } catch (Exception e) {
            log.error("销量更新失败(不影响主流程): orderId={}, error={}", orderId, e.getMessage());
        }
    }

    /**
     * 使用 SCAN 命令安全地扫描匹配的 key（替代 KEYS 命令）。
     * <p>
     * 修复说明：KEYS 命令是 O(N) 全量扫描，在生产环境会阻塞 Redis 单线程。
     * SCAN 是游标迭代，非阻塞。此方法用于 PaymentConsumer 和 syncStockToRedis。
     */
    private Set<String> scanKeys(String pattern) {
        return redisTemplate.execute((RedisCallback<Set<String>>) connection -> {
            Set<String> keys = new HashSet<>();
            try (Cursor<byte[]> cursor = connection.keyCommands().scan(
                    ScanOptions.scanOptions().match(pattern).count(100).build())) {
                while (cursor.hasNext()) {
                    keys.add(new String(cursor.next()));
                }
            } catch (Exception e) {
                log.error("SCAN keys失败: pattern={}", pattern, e);
            }
            return keys;
        });
    }

    private Long toLong(Object obj) {
        if (obj == null) return null;
        if (obj instanceof Number) return ((Number) obj).longValue();
        try {
            return Long.parseLong(obj.toString());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}