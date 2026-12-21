package com.ecommerce.seckill.config;

import org.springframework.data.redis.core.script.DefaultRedisScript;

/**
 * 秒杀服务共享的原子 Redis Lua 脚本定义。
 */
public final class SeckillRedisScripts {

    /**
     * 原子回补秒杀库存：仅当库存 key 仍存在（活动未过期）时才 INCRBY，
     * 避免 hasKey + increment 非原子竞态在活动结束后残留无 TTL 的僵尸 key。
     */
    public static final String RESTORE_STOCK_LUA =
            "if redis.call('EXISTS', KEYS[1]) == 1 then return redis.call('INCRBY', KEYS[1], ARGV[1]) else return 0 end";

    public static final DefaultRedisScript<Long> RESTORE_STOCK_SCRIPT;

    /**
     * 原子回滚用户限购计数：存在时减 ARGV[1]，结果 &lt;= 0 则删除 key；
     * 保证 limit_per_user &gt; 1 时只撤销本次失败请求，不清空用户之前成功抢到的次数。
     */
    public static final String ROLLBACK_LIMIT_LUA =
            "local cur = redis.call('GET', KEYS[1]); " +
            "if not cur then return 0 end; " +
            "local next = tonumber(cur) - tonumber(ARGV[1]); " +
            "if next <= 0 then redis.call('DEL', KEYS[1]); return 0; " +
            "else redis.call('DECRBY', KEYS[1], tonumber(ARGV[1])); return next; end";

    public static final DefaultRedisScript<Long> ROLLBACK_LIMIT_SCRIPT;

    static {
        RESTORE_STOCK_SCRIPT = new DefaultRedisScript<>();
        RESTORE_STOCK_SCRIPT.setScriptText(RESTORE_STOCK_LUA);
        RESTORE_STOCK_SCRIPT.setResultType(Long.class);

        ROLLBACK_LIMIT_SCRIPT = new DefaultRedisScript<>();
        ROLLBACK_LIMIT_SCRIPT.setScriptText(ROLLBACK_LIMIT_LUA);
        ROLLBACK_LIMIT_SCRIPT.setResultType(Long.class);
    }

    private SeckillRedisScripts() {
    }
}
