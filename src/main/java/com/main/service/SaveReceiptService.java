package com.main.service;

import com.main.exception.BusinessException;
import com.main.youtube.config.YoutubeProperties;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;

/** 取件时登记服务端实测字节，手机保存成功后按首次确认日计量。独立于内存任务，允许重启后补报。 */
@Service
public class SaveReceiptService {
    private static final DefaultRedisScript<Long> CONFIRM = new DefaultRedisScript<>("""
            local value = redis.call('GET', KEYS[1])
            if value == 'done' then return 0 end
            if value ~= ARGV[1] then return -1 end
            redis.call('INCRBY', KEYS[2], ARGV[2])
            redis.call('PEXPIRE', KEYS[2], ARGV[3])
            redis.call('SET', KEYS[1], 'done', 'PX', ARGV[4])
            return 1
            """, Long.class);

    private final StringRedisTemplate redis;
    private final Duration ttl;

    public SaveReceiptService(StringRedisTemplate redis, YoutubeProperties properties) {
        this.redis = redis;
        // 覆盖任务存活期、清理间隔和客户端离线重试期。重新取件不能覆盖已确认标记。
        this.ttl = Duration.ofHours(Math.max(0, properties.getRetentionHours()) + 48L);
    }

    private String key(String jobId, String token, Integer index) {
        if (!jobId.matches("[0-9a-f]{12}") || token == null || !token.matches("[0-9a-f]{32}")
                || (index != null && index < 0)) {
            throw new BusinessException("保存凭证无效");
        }
        return "save:" + jobId + ":" + token + ":" + (index == null ? "file" : index);
    }

    public void register(String jobId, String token, Integer index, Long userId, String visitorUid, long bytes) {
        if (bytes <= 0) throw new BusinessException("文件为空");
        String value = bytes + ":" + UsageService.subject(userId, visitorUid);
        redis.opsForValue().setIfAbsent(key(jobId, token, index), value, ttl);
    }

    public void confirm(String jobId, String token, Integer index) {
        String receipt = key(jobId, token, index);
        String value = redis.opsForValue().get(receipt);
        if ("done".equals(value)) return;
        if (value == null) throw new BusinessException("保存凭证无效或已过期");
        int separator = value.indexOf(':');
        String quota = UsageService.quotaKey(value.substring(separator + 1), UsageService.quotaNow().toLocalDate());
        // 与并发回执竞争时，只有第一次能变更额度。重复确认（包括跨日重试）仍返回成功。
        Long result = redis.execute(CONFIRM, List.of(receipt, quota), value, value.substring(0, separator),
                Long.toString(UsageService.QUOTA_KEY_TTL_MS), Long.toString(ttl.toMillis()));
        if (result == null || result < 0) throw new BusinessException("保存凭证已失效");
    }
}
