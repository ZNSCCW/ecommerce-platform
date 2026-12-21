package com.ecommerce.seckill.config;

import com.ecommerce.seckill.entity.SeckillActivity;
import com.ecommerce.seckill.entity.SeckillProduct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 秒杀活动 / 商品配置的进程内有界缓存（纯 JDK 实现，零新增外部依赖）。
 *
 * <p>特性：
 * <ul>
 *   <li>正常配置缓存 TTL 3 秒，空值缓存 1 秒防穿透；</li>
 *   <li>支持容量上限 {@code maxEntries}（默认 10000）与定期过期清理，防止恶意遍历随机 ID 撑爆堆内存；</li>
 *   <li>满容时先清理过期条目；若仍满容，空值不再挤占有效热点条目，有效条目则淘汰最早过期的条目。</li>
 * </ul>
 */
@Slf4j
@Component
public class SeckillConfigCache {

    private static final long TTL_MS = 3_000L;
    private static final long NULL_TTL_MS = 1_000L;
    private static final long CLEANUP_INTERVAL_MS = 30_000L;
    public static final int DEFAULT_MAX_ENTRIES = 10_000;

    private record Entry(Object value, long expireAt) {
        boolean alive(long now) {
            return now < expireAt;
        }
    }

    private final int maxEntries;
    private final Map<String, Entry> store = new ConcurrentHashMap<>();
    private final AtomicLong lastCleanupAt = new AtomicLong(System.currentTimeMillis());

    public SeckillConfigCache() {
        this(DEFAULT_MAX_ENTRIES);
    }

    @Autowired
    public SeckillConfigCache(@Value("${seckill.config-cache.max-entries:" + DEFAULT_MAX_ENTRIES + "}") int maxEntries) {
        this.maxEntries = Math.max(16, maxEntries);
    }

    public SeckillActivity getActivity(Long activityId, Function<Long, SeckillActivity> loader) {
        return get("activity:" + activityId, () -> loader.apply(activityId));
    }

    public SeckillProduct getProduct(Long activityId, Long skuId, Supplier<SeckillProduct> loader) {
        return get("product:" + activityId + ":" + skuId, loader);
    }

    @SuppressWarnings("unchecked")
    private <T> T get(String key, Supplier<T> loader) {
        long now = System.currentTimeMillis();
        maybePeriodicCleanup(now);

        Entry entry = store.get(key);
        if (entry != null && entry.alive(now)) {
            return (T) entry.value();
        }
        T loaded = loader.get();
        if (loaded == null) {
            // 空值缓存 1 秒防穿透；满容时不让空值挤掉有效热点配置
            putBounded(key, new Entry(null, now + NULL_TTL_MS), true, now);
            return null;
        }
        putBounded(key, new Entry(loaded, now + TTL_MS), false, now);
        return loaded;
    }

    private void putBounded(String key, Entry entry, boolean isNullEntry, long now) {
        if (store.containsKey(key) || store.size() < maxEntries) {
            store.put(key, entry);
            return;
        }
        // 达到上限：先清理全部过期条目
        evictExpired(now);
        if (store.size() < maxEntries) {
            store.put(key, entry);
            return;
        }
        // 清理过期后仍满容：空值直接跳过写入，防止随机 ID 穿透攻击挤占有效条目
        if (isNullEntry) {
            return;
        }
        // 有效配置：优先淘汰一条空值条目或最早过期的条目，保证容量严格有界
        synchronized (this) {
            if (store.size() >= maxEntries && !store.containsKey(key)) {
                String victimKey = findEvictionCandidate();
                if (victimKey != null) {
                    store.remove(victimKey);
                }
            }
            if (store.size() < maxEntries || store.containsKey(key)) {
                store.put(key, entry);
            }
        }
    }

    private String findEvictionCandidate() {
        String candidate = null;
        boolean candidateIsNull = false;
        long earliestExpire = Long.MAX_VALUE;
        for (Map.Entry<String, Entry> e : store.entrySet()) {
            Entry val = e.getValue();
            boolean isNull = val.value() == null;
            if (candidate == null
                    || (isNull && !candidateIsNull)
                    || (isNull == candidateIsNull && val.expireAt() < earliestExpire)) {
                candidate = e.getKey();
                candidateIsNull = isNull;
                earliestExpire = val.expireAt();
            }
        }
        return candidate;
    }

    private void maybePeriodicCleanup(long now) {
        long last = lastCleanupAt.get();
        if (now - last >= CLEANUP_INTERVAL_MS && lastCleanupAt.compareAndSet(last, now)) {
            evictExpired(now);
        }
    }

    /** 主动清理已过期条目，返回清理数量 */
    public int evictExpired() {
        return evictExpired(System.currentTimeMillis());
    }

    private int evictExpired(long now) {
        int before = store.size();
        store.entrySet().removeIf(e -> !e.getValue().alive(now));
        return Math.max(0, before - store.size());
    }

    public int size() {
        return store.size();
    }

    public int getMaxEntries() {
        return maxEntries;
    }

    /** 预热 / 后台改配置时调用，下一次请求立即回源 */
    public void invalidateAll() {
        int size = store.size();
        store.clear();
        if (size > 0) {
            log.info("[seckill] 配置本地缓存已失效, entries={}", size);
        }
    }
}
