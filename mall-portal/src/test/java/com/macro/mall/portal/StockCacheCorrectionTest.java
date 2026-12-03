package com.macro.mall.portal;

import com.macro.mall.mapper.PmsSkuStockMapper;
import com.macro.mall.model.PmsSkuStock;
import com.macro.mall.portal.component.SkuStockCache;
import com.macro.mall.portal.domain.CartPromotionItem;
import com.macro.mall.portal.service.impl.OmsPortalOrderServiceImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.AopTestUtils;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 缓存修正逻辑验证：事务回滚后，缓存应按数据库真实可售量<b>覆盖</b>，而不是简单加减。
 *
 * <p><b>修复前的缺陷</b>：下单失败时统一执行 Redis {@code +n} 归还。
 * 但当数据库返回 0（库存不足）时，说明缓存本身偏高，加回去只是维持错误——
 * 下次请求还会被 Redis 放行、还会被数据库拒绝，缓存彻底失去拦截作用，直到对账任务修正。
 *
 * <p><b>修复后</b>：统一查库，用 {@code stock - lock_stock} 覆盖缓存。
 * 无论失败原因是「库存不足」还是「数据库异常」，都能得到一个正确的值。
 */
@SpringBootTest
@TestPropertySource(properties = {
        "mall.order.cancel-scan.enabled=false",
        "spring.data.redis.timeout=2000ms"
})
public class StockCacheCorrectionTest {

    private static final Long SKU_ID = 110L;

    @Autowired
    private OmsPortalOrderServiceImpl orderService;

    @Autowired
    private SkuStockCache skuStockCache;

    @Autowired
    private PmsSkuStockMapper skuStockMapper;

    @Autowired
    private StringRedisTemplate stringRedisTemplate;

    private int originStock;
    private int originLockStock;

    @BeforeEach
    public void prepare() {
        PmsSkuStock origin = skuStockMapper.selectByPrimaryKey(SKU_ID);
        originStock = origin.getStock();
        originLockStock = origin.getLockStock();
        clearCache();
    }

    @AfterEach
    public void cleanup() {
        PmsSkuStock restore = new PmsSkuStock();
        restore.setId(SKU_ID);
        restore.setStock(originStock);
        restore.setLockStock(originLockStock);
        skuStockMapper.updateByPrimaryKeySelective(restore);
        clearCache();
    }

    /**
     * 核心场景：缓存偏高（5），数据库实际可售为 0。
     * 修正后缓存应该是 0，而不是「5 减 1 再还回去」得到的 5。
     */
    @Test
    public void shouldOverwriteCacheWithDbValueWhenCacheIsHigher() throws Exception {
        // 数据库：stock=100, lock=100 → 可售 0
        updateDbStock(100, 100);
        // 缓存：手动设为 5（模拟之前归还未成功等原因导致的偏高）
        skuStockCache.reset(SKU_ID, 5);

        invokeCorrectCache();

        Integer after = skuStockCache.getCachedStock(SKU_ID);

        System.out.println();
        System.out.println("========== 缓存偏高场景 ==========");
        System.out.println("  数据库可售量   : 0");
        System.out.println("  修正前缓存     : 5");
        System.out.println("  修正后缓存     : " + after + "（期望 0）");
        System.out.println("---------------------------------");
        System.out.println();

        assertEquals(0, after, "缓存应被数据库真实值覆盖，而不是维持偏高的 5");
    }

    /**
     * 反向场景：缓存偏低（0），数据库实际可售为 8。
     * 修正后缓存应该是 8——这解决了「缓存少卖」的问题。
     */
    @Test
    public void shouldOverwriteCacheWithDbValueWhenCacheIsLower() throws Exception {
        // 数据库：stock=108, lock=100 → 可售 8
        updateDbStock(108, 100);
        skuStockCache.reset(SKU_ID, 0);

        invokeCorrectCache();

        Integer after = skuStockCache.getCachedStock(SKU_ID);

        System.out.println("缓存偏低场景：数据库可售 8，修正前 0，修正后 " + after + "（期望 8）");

        assertEquals(8, after, "缓存应被数据库真实值覆盖，恢复可售");
    }

    /** 反射调用私有方法 correctCacheFromDb，避免为了测试把方法改成 public */
    private void invokeCorrectCache() throws Exception {
        CartPromotionItem item = new CartPromotionItem();
        item.setProductSkuId(SKU_ID);
        item.setQuantity(1);
        List<CartPromotionItem> list = Collections.singletonList(item);

        Method method = OmsPortalOrderServiceImpl.class.getDeclaredMethod("correctCacheFromDb", List.class);
        method.setAccessible(true);
        // 必须调用目标对象而不是代理对象：CGLIB 代理是子类，字段注入发生在 target 上，
        // 直接在代理上反射调用私有方法会拿到未注入的 null 字段
        OmsPortalOrderServiceImpl target = AopTestUtils.getTargetObject(orderService);
        method.invoke(target, list);
    }

    private void updateDbStock(int stock, int lockStock) {
        PmsSkuStock skuStock = new PmsSkuStock();
        skuStock.setId(SKU_ID);
        skuStock.setStock(stock);
        skuStock.setLockStock(lockStock);
        skuStockMapper.updateByPrimaryKeySelective(skuStock);
    }

    private void clearCache() {
        stringRedisTemplate.delete(SkuStockCache.cacheKey(SKU_ID));
        stringRedisTemplate.delete(SkuStockCache.cacheKey(SKU_ID) + ":loading");
    }
}
