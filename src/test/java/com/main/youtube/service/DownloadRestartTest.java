package com.main.youtube.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.main.exception.BusinessException;
import com.main.redis.RedisUtils;
import com.main.service.DownloadJobStore;
import com.main.service.SaveReceiptService;
import com.main.service.UsageService;
import com.main.youtube.config.YoutubeProperties;
import com.main.youtube.entity.dto.DownloadRequest;
import com.main.youtube.entity.dto.JobInfo;
import com.main.youtube.entity.enums.JobStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 使用 -Dtest.redis.port 指向独立测试 Redis。各次启动仅共用 Redis 与临时下载目录。 */
@EnabledIfSystemProperty(named = "test.redis.port", matches = "[0-9]+")
class DownloadRestartTest {
    @TempDir Path root;
    private final YoutubeProperties properties = new YoutubeProperties();
    private final RedisUtils<String> cache = mock();
    private final UsageService usage = mock();
    private final DownloadRequest request = new DownloadRequest();
    private final String visitor = UUID.randomUUID().toString();
    private final String quota = "quota:" + LocalDate.now(ZoneId.of("Asia/Shanghai"))
            .format(DateTimeFormatter.BASIC_ISO_DATE) + ":v:" + visitor;
    private LettuceConnectionFactory factory;
    private StringRedisTemplate redis;
    private DownloadService service;

    @BeforeEach
    void setup() {
        factory = new LettuceConnectionFactory("127.0.0.1", Integer.getInteger("test.redis.port"));
        factory.afterPropertiesSet();
        redis = new StringRedisTemplate(factory);
        properties.setOutputDir(root.toString());
        properties.setMaxConcurrent(1);
        request.setUrl("https://example.org/video");
        request.setQuality(720);
        when(usage.remainingBytes(null, visitor)).thenReturn(100L);
    }

    private void start(ProcessRunner runner) {
        YtDlpService parser = mock();
        when(parser.normalizeUrl(request.getUrl())).thenReturn(request.getUrl());
        var store = new DownloadJobStore(redis, new ObjectMapper().findAndRegisterModules(), properties);
        service = new DownloadService(properties, mock(), parser, runner, usage, cache,
                new SaveReceiptService(redis, properties), store);
        service.restoreJobs();
    }

    @AfterEach
    void close() {
        if (service != null) service.shutdown();
        factory.destroy();
    }

    @Test
    void runningAndQueuedRecoverWithOriginalIdsAndTokensThenFinishOnlyOnce() throws Exception {
        var started = new CountDownLatch(1);
        ProcessRunner blocked = mock();
        when(blocked.runStreaming(any(), any(), any(), any())).thenAnswer(call -> {
            started.countDown();
            Thread.sleep(30000);
            return 1;
        });
        properties.setCacheEnabled(false);
        start(blocked);
        JobInfo first = service.submit(request, null, visitor, "owner");
        assertTrue(started.await(5, TimeUnit.SECONDS));
        String id = first.getJobId();
        Files.write(root.resolve(id).resolve("clip.mp4.part"), new byte[3]);
        JobInfo queued = service.submit(request, null, visitor, "owner");
        assertEquals(JobStatus.QUEUED, queued.getStatus());
        JobInfo canceled = service.submit(request, null, visitor, "owner");
        service.cancelOrDelete(canceled.getJobId(), canceled.getSaveToken());
        service.shutdown();

        ProcessRunner resumed = mock();
        when(usage.remainingBytes(null, visitor)).thenReturn(70L);
        when(resumed.runStreaming(any(), any(), any(), any())).thenAnswer(call -> {
            List<String> cmd = call.getArgument(0);
            assertTrue(cmd.contains("--continue"));
            assertEquals("70", cmd.get(cmd.indexOf("--max-filesize") + 1));
            assertTrue(cmd.get(cmd.indexOf("-f") + 1).contains("height<=720"));
            Path dir = Path.of(cmd.get(cmd.indexOf("-o") + 1)).getParent();
            if (dir.equals(root.resolve(id))) assertTrue(Files.exists(dir.resolve("clip.mp4.part")));
            Path file = Files.write(dir.resolve("clip.mp4"), new byte[17]);
            Consumer<String> output = call.getArgument(2);
            output.accept("YTFILE|" + file);
            return 0;
        });
        start(resumed);
        service.restoreJobs();
        await().atMost(Duration.ofSeconds(5)).until(() -> service.get(id, first.getSaveToken()).getStatus() == JobStatus.FINISHED
                && service.get(queued.getJobId(), queued.getSaveToken()).getStatus() == JobStatus.FINISHED);
        verify(resumed, times(2)).runStreaming(any(), any(), any(), any());
        assertThrows(BusinessException.class, () -> service.get(canceled.getJobId(), canceled.getSaveToken()));
        assertNull(redis.opsForValue().get(quota));
        service.shutdown();

        ProcessRunner idle = mock();
        start(idle);
        assertEquals(first.getCreatedAt(), service.get(id, first.getSaveToken()).getCreatedAt());
        assertNull(service.get(id, first.getSaveToken()).getSaveToken());
        assertThrows(WechatVerifier.AccessError.class, () -> service.getJobFile(id, null, "wrong", "owner"));
        assertThrows(WechatVerifier.AccessError.class, () -> service.getJobFile(id, null, first.getSaveToken(), "other"));
        assertThrows(WechatVerifier.AccessError.class, () -> service.getJobFile(id, null, first.getSaveToken(), null));
        assertThrows(WechatVerifier.AccessError.class, () -> service.get(id, null));
        assertEquals(17, Files.size(service.getJobFile(id, null, first.getSaveToken(), "owner")));
        assertEquals(17, Files.size(service.getJobFile(queued.getJobId(), null, queued.getSaveToken(), "owner")));
        assertNull(redis.opsForValue().get(quota));
        service.confirmSaved(id, first.getSaveToken(), null);
        assertEquals("17", redis.opsForValue().get(quota));
        service.confirmSaved(queued.getJobId(), queued.getSaveToken(), null);
        assertEquals("34", redis.opsForValue().get(quota));
        verifyNoInteractions(idle);
    }

    @Test
    void unmergedFilesSurviveCacheMoveAndMissingArtifactsAreNotRequeued() throws Exception {
        ProcessRunner runner = mock();
        when(runner.runStreaming(any(), any(), any(), any())).thenAnswer(call -> {
            List<String> cmd = call.getArgument(0);
            Path dir = Path.of(cmd.get(cmd.indexOf("-o") + 1)).getParent();
            Consumer<String> output = call.getArgument(2);
            output.accept("YTFILE|" + Files.write(dir.resolve("one.mp4"), new byte[6]));
            output.accept("YTFILE|" + Files.write(dir.resolve("two.mp4"), new byte[9]));
            return 0;
        });
        start(runner);
        JobInfo job = service.submit(request, null, visitor, "owner");
        String id = job.getJobId();
        await().atMost(Duration.ofSeconds(5)).until(() -> service.get(id, job.getSaveToken()).getStatus() == JobStatus.FINISHED);
        service.shutdown();
        ProcessRunner idle = mock();
        start(idle);
        assertEquals(List.of(6L, 9L), service.get(id, job.getSaveToken()).getFileSizes());
        Path first = service.getJobFile(id, 0, job.getSaveToken(), "owner");
        assertEquals("one.mp4", first.getFileName().toString());
        service.shutdown();
        Files.delete(first);
        start(idle);
        assertThrows(BusinessException.class, () -> service.get(id, job.getSaveToken()));
        verifyNoInteractions(idle);
        assertNull(redis.opsForValue().get(quota));
    }

    @Test
    void cachedPlaylistKeepsOrderModeAndReceiptsAndRespectsDeletion() throws Exception {
        when(cache.get(anyString())).thenAnswer(call -> {
            String key = call.getArgument(0);
            Path dir = Files.createDirectories(root.resolve("_cache").resolve(key.substring("dlcache:".length())));
            Files.write(dir.resolve("b.mp4"), new byte[12]);
            Files.write(dir.resolve("a.mp4"), new byte[9]);
            Files.write(dir.resolve("both.mp4"), new byte[20]);
            return """
                    {"files":[{"fileName":"b.mp4"},{"fileName":"a.mp4"}],"merged":"both.mp4"}
                    """;
        });
        ProcessRunner idle = mock();
        start(idle);
        JobInfo job = service.submit(request, null, visitor, "owner");
        String id = job.getJobId(), token = job.getSaveToken();
        service.getJobFile(id, 0, token, "owner");
        service.confirmSaved(id, token, 0);
        String key = "youtube:job:v1:" + id;
        assertTrue(redis.getExpire(key) > 0 && redis.getExpire(key) <= 86400);
        service.shutdown();
        start(idle);
        assertEquals(List.of("b.mp4", "a.mp4"), service.get(id, job.getSaveToken()).getFileNames());
        assertThrows(BusinessException.class, () -> service.getJobFile(id, null, token, "owner"));
        service.confirmSaved(id, token, 0);
        assertEquals("12", redis.opsForValue().get(quota));
        assertEquals(9, Files.size(service.getJobFile(id, 1, token, "owner")));
        service.cancelOrDelete(id, token);
        assertFalse(redis.hasKey(key));
        service.shutdown();
        start(idle);
        assertThrows(BusinessException.class, () -> service.get(id, token));
        verifyNoInteractions(idle);
    }
}
