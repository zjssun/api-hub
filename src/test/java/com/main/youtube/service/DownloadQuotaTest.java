package com.main.youtube.service;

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
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DownloadQuotaTest {
    @TempDir Path root;
    private final UsageService usage = mock();
    private final DownloadJobStore store = mock();
    private final RedisUtils<String> cache = mock();
    private final ProcessRunner runner = mock();
    private final SaveReceiptService receipts = mock();
    private final DownloadRequest request = new DownloadRequest();
    private DownloadService downloads;

    @BeforeEach
    void setup() {
        YoutubeProperties config = new YoutubeProperties();
        config.setOutputDir(root.toString());
        YtDlpService parser = mock();
        request.setUrl("https://example.org/video");
        when(parser.normalizeUrl(request.getUrl())).thenReturn(request.getUrl());
        when(usage.remainingBytes(any(), any())).thenReturn(100L);
        downloads = new DownloadService(config, mock(), parser, runner, usage, cache, receipts, store);
    }

    @AfterEach
    void shutdown() {
        downloads.shutdown();
    }

    @Test
    void freshDownloadRequiresOwnerAndToken() throws Exception {
        Path file = Files.write(root.resolve("movie.mp4"), new byte[42]);
        when(runner.runStreaming(any(), any(), any(), any())).thenAnswer(call -> {
            Consumer<String> output = call.getArgument(2);
            output.accept("YTFILE|" + file);
            return 0;
        });
        JobInfo job = downloads.submit(request, null, "visitor", "owner");
        String id = job.getJobId();
        await().atMost(Duration.ofSeconds(5)).until(() -> downloads.get(id, job.getSaveToken()).getStatus() == JobStatus.FINISHED);
        assertNull(downloads.get(id, job.getSaveToken()).getSaveToken());
        assertNotNull(job.getSaveToken());
        assertThrows(WechatVerifier.AccessError.class, () -> downloads.getJobFile(id, null, null, "owner"));
        assertThrows(WechatVerifier.AccessError.class, () -> downloads.get(id, "wrong"));
        assertThrows(WechatVerifier.AccessError.class, () -> downloads.cancelOrDelete(id, "wrong"));
        verifyNoInteractions(receipts);
        downloads.getJobFile(id, null, job.getSaveToken(), "owner");
        verify(receipts).register(id, job.getSaveToken(), null, null, "visitor", 42);
        verifyNoMoreInteractions(receipts);
        verify(store).finish(any());
    }

    @Test
    void noTaskWithoutWechatIdentity() {
        assertThrows(WechatVerifier.AccessError.class, () -> downloads.submit(request, 8L, "visitor", null));
        verifyNoInteractions(store, runner, cache);
    }

    @Test
    void cancelWhileRunningDoesNotCharge() throws Exception {
        var started = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        when(runner.runStreaming(any(), any(), any(), any())).thenAnswer(call -> {
            started.countDown();
            resume.await(5, TimeUnit.SECONDS);
            return 0;
        });
        JobInfo job = downloads.submit(request, 8L, "visitor", "owner");
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertEquals(JobStatus.CANCELED, downloads.cancelOrDelete(job.getJobId(), job.getSaveToken()).getStatus());
        } finally {
            resume.countDown();
        }
        assertThrows(BusinessException.class, () -> downloads.getJobFile(job.getJobId(), null, job.getSaveToken(), "owner"));
        verifyNoInteractions(receipts);
        verify(store, never()).finish(any());
        verify(store).delete(job.getJobId());
    }

    @Test
    void failedJobDoesNotChargeOrIssueReceipt() {
        when(runner.runStreaming(any(), any(), any(), any())).thenReturn(1);
        JobInfo job = downloads.submit(request, 8L, "visitor", "owner");
        await().atMost(Duration.ofSeconds(5)).until(() -> downloads.get(job.getJobId(), job.getSaveToken()).getStatus() == JobStatus.FAILED);
        assertThrows(BusinessException.class, () -> downloads.getJobFile(job.getJobId(), null, job.getSaveToken(), "owner"));
        verifyNoInteractions(receipts);
        verify(store, never()).finish(any());
    }

    @Test
    void cacheHitRegistersOnlyRequestedFiles() {
        when(cache.get(anyString())).thenAnswer(call -> {
            String key = call.getArgument(0);
            Path dir = Files.createDirectories(root.resolve("_cache").resolve(key.substring("dlcache:".length())));
            Files.write(dir.resolve("a.mp4"), new byte[11]);
            Files.write(dir.resolve("b.mp4"), new byte[13]);
            Files.write(dir.resolve("merged.mp4"), new byte[21]);
            return """
                    {"files":[{"fileName":"a.mp4"},{"fileName":"b.mp4"}],"merged":"merged.mp4"}
                    """;
        });
        JobInfo job = downloads.submit(request, 8L, "visitor", "owner");
        String id = job.getJobId();
        String token = job.getSaveToken();
        assertEquals(JobStatus.FINISHED, job.getStatus());
        assertThrows(BusinessException.class, () -> downloads.getJobFile(id, 2, token, "owner"));
        assertThrows(WechatVerifier.AccessError.class, () -> downloads.getJobFile(id, 0, "wrong", "owner"));
        downloads.getJobFile(id, 0, token, "owner");
        downloads.getJobFile(id, 1, token, "owner");
        assertThrows(BusinessException.class, () -> downloads.getJobFile(id, null, token, "owner"));
        downloads.confirmSaved(id, token, 1);
        verify(receipts).register(id, token, 0, 8L, "visitor", 11);
        verify(receipts).register(id, token, 1, 8L, "visitor", 13);
        verify(receipts).confirm(id, token, 1);
        JobInfo merged = downloads.submit(request, 8L, "visitor", "owner");
        downloads.getJobFile(merged.getJobId(), null, merged.getSaveToken(), "owner");
        verify(receipts).register(merged.getJobId(), merged.getSaveToken(), null, 8L, "visitor", 21);
        verify(store, times(2)).finish(any());
        verifyNoMoreInteractions(receipts);
    }
}
