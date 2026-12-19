package com.main.service;

import com.main.exception.BusinessException;
import com.main.youtube.config.YoutubeProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

class SaveReceiptServiceTest {
    @Test
    @EnabledIfSystemProperty(named = "test.redis.port", matches = "[0-9]+")
    void firstConfirmationUsesBeijingDayAndRetryDoesNotChargeNextDay() {
        var factory = new LettuceConnectionFactory("127.0.0.1", Integer.getInteger("test.redis.port"));
        factory.afterPropertiesSet();
        var zone = ZoneId.of("Asia/Shanghai");
        var midnight = ZonedDateTime.parse("2026-12-19T16:00:00Z").withZoneSameInstant(zone);
        var before = midnight.minusSeconds(1);
        try (var clock = mockStatic(ZonedDateTime.class, CALLS_REAL_METHODS)) {
            var redis = new StringRedisTemplate(factory);
            var service = new SaveReceiptService(redis, new YoutubeProperties());
            String token = UUID.randomUUID().toString().replace("-", "");
            String id = token.substring(0, 12);
            clock.when(() -> ZonedDateTime.now(zone)).thenReturn(before, midnight);
            service.register(id, token, 0, null, token, 15);
            service.register(id, token, 1, null, token, 29);
            service.confirm(id, token, 0);
            service.confirm(id, token, 1);
            service.confirm(id, token, 0);
            assertEquals("15", redis.opsForValue().get("quota:20261219:v:" + token));
            assertEquals("29", redis.opsForValue().get("quota:20261220:v:" + token));
        } finally {
            factory.destroy();
        }
    }

    /** 指向本地独立测试 Redis，验证真实序列化、Lua 和并发去重。 */
    @Test
    @EnabledIfSystemProperty(named = "test.redis.port", matches = "[0-9]+")
    void concurrentRetriesChargeOnlyConfirmedIndexesOnce() {
        var factory = new LettuceConnectionFactory("127.0.0.1", Integer.getInteger("test.redis.port"));
        factory.afterPropertiesSet();
        try {
            var redis = new StringRedisTemplate(factory);
            var service = new SaveReceiptService(redis, new YoutubeProperties());
            String token = UUID.randomUUID().toString().replace("-", "");
            String jobId = token.substring(0, 12);
            String visitor = "test-" + token;
            String key = UsageService.quotaKey("v:" + visitor, LocalDate.now(ZoneId.of("Asia/Shanghai")));
            service.register(jobId, token, 0, null, visitor, 15);
            service.register(jobId, token, 1, null, visitor, 29);
            assertNull(redis.opsForValue().get(key));
            assertThrows(BusinessException.class, () -> service.confirm(jobId, token, null));
            assertThrows(BusinessException.class, () -> service.confirm(jobId, token, 2));
            IntStream.range(0, 12).parallel().forEach(i -> service.confirm(jobId, token, 1));
            assertEquals("29", redis.opsForValue().get(key));
            service.register(jobId, token, 1, null, visitor, 29);
            new SaveReceiptService(redis, new YoutubeProperties()).confirm(jobId, token, 1);
            assertEquals("29", redis.opsForValue().get(key));
            service.confirm(jobId, token, 0);
            assertEquals("44", redis.opsForValue().get(key));
            assertTrue(redis.getExpire(key) > 0);
        } finally {
            factory.destroy();
        }
    }
}
