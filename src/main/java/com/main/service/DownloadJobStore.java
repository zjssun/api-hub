package com.main.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.main.youtube.config.YoutubeProperties;
import com.main.youtube.entity.DownloadJob;
import com.main.youtube.entity.dto.DownloadRequest;
import com.main.youtube.entity.enums.JobStatus;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/** 每个任务目录对应一个 Redis 快照。只存重建任务所需的数据，不保存进程、命令行和输出日志。 */
@Service
public class DownloadJobStore {
    private static final String PREFIX = "youtube:job:v1:";
    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;
    private final Path root;
    private final Duration retention;

    // 待执行与执行中共用 pending。完成时一次性替换为文件清单，用量由保存回执单独处理。
    private static final DefaultRedisScript<Long> WRITE = new DefaultRedisScript<>("""
            if redis.call('HEXISTS', KEYS[1], 'finished') == 1 then return 0 end
            redis.call('HSET', KEYS[1], ARGV[1], ARGV[2])
            if ARGV[1] == 'finished' then redis.call('HDEL', KEYS[1], 'pending') end
            redis.call('PEXPIRE', KEYS[1], ARGV[3])
            return 1
            """, Long.class);

    private static final DefaultRedisScript<Long> MODE = new DefaultRedisScript<>("""
            if redis.call('HEXISTS', KEYS[1], 'finished') == 0 then return 0 end
            redis.call('HSETNX', KEYS[1], 'separate', ARGV[1])
            if redis.call('HGET', KEYS[1], 'separate') == ARGV[1] then return 1 end
            return 0
            """, Long.class);

    public DownloadJobStore(StringRedisTemplate redis, ObjectMapper mapper, YoutubeProperties properties) {
        this.redis = redis;
        this.mapper = mapper;
        this.root = Path.of(properties.getOutputDir()).toAbsolutePath().normalize();
        this.retention = Duration.ofHours(Math.max(1, properties.getRetentionHours()));
    }

    private record Snapshot(Long userId, String visitorUid, String saveToken, String wechatOpenId, LocalDateTime createdAt,
                            LocalDateTime finishedAt, DownloadRequest request, String file, List<String> items) {}

    public record Restored(DownloadJob job, DownloadRequest request) {}

    public void enqueue(DownloadJob job, DownloadRequest request) {
        write(job, new Snapshot(job.getUserId(), job.getVisitorUid(), job.getSaveToken(), job.getWechatOpenId(), job.getCreatedAt(),
                null, request, null, List.of()));
    }

    public void finish(DownloadJob job) {
        List<String> items = job.getCompletedFiles().stream().map(this::relative).toList();
        LocalDateTime now = LocalDateTime.now();
        write(job, new Snapshot(job.getUserId(), job.getVisitorUid(), job.getSaveToken(), job.getWechatOpenId(), job.getCreatedAt(),
                now, null, relative(job.getFilePath()), items));
        job.setFinishedAt(now);
    }

    private void write(DownloadJob job, Snapshot snapshot) {
        try {
            // 缓存命中也创建空任务目录，它同时是本机恢复索引，不复制媒体文件。
            Files.createDirectories(root.resolve(job.getJobId()));
            String key = PREFIX + job.getJobId();
            Long result = redis.execute(WRITE, List.of(key),
                    snapshot.request() == null ? "finished" : "pending", mapper.writeValueAsString(snapshot),
                    Long.toString(retention.toMillis()));
            if (!Long.valueOf(1).equals(result)) throw new IllegalStateException("任务已完成，不能重复提交");
        } catch (IOException e) {
            throw new IllegalStateException("无法持久化下载任务", e);
        }
    }

    public void selectMode(String id, boolean separate) {
        Long result = redis.execute(MODE, List.of(PREFIX + id), Boolean.toString(separate));
        if (!Long.valueOf(1).equals(result)) throw new IllegalStateException("任务已过期或保存方式已确定");
    }

    public void delete(String id) {
        redis.delete(PREFIX + id);
    }

    public void discardPending(String id) {
        // 写完成记录后如果 Redis 的响应丢失，不能误删已经提交的完成记录。
        redis.opsForHash().delete(PREFIX + id, "pending");
    }

    public Restored read(String id) throws IOException {
        Map<Object, Object> fields = redis.opsForHash().entries(PREFIX + id);
        if (fields.isEmpty()) return null;
        boolean finished = fields.containsKey("finished");
        String json = (String) fields.get(finished ? "finished" : "pending");
        if (json == null) throw new IOException("缺少任务快照");
        Snapshot snapshot = mapper.readValue(json, Snapshot.class);
        if (snapshot == null || snapshot.createdAt() == null || snapshot.items() == null
                || snapshot.wechatOpenId() == null || snapshot.wechatOpenId().isBlank()
                || snapshot.saveToken() == null || !snapshot.saveToken().matches("[0-9a-f]{32}")
                || (finished && (snapshot.finishedAt() == null || snapshot.file() == null))) {
            throw new IOException("任务快照不完整");
        }
        DownloadJob job = new DownloadJob();
        job.setJobId(id);
        job.setUserId(snapshot.userId());
        job.setVisitorUid(snapshot.visitorUid());
        job.setSaveToken(snapshot.saveToken());
        job.setWechatOpenId(snapshot.wechatOpenId());
        job.setCreatedAt(snapshot.createdAt());
        if (finished) {
            Path file = existingFile(id, snapshot.file());
            job.setFilePath(file);
            long bytes = 0;
            for (String item : snapshot.items()) {
                Path path = existingFile(id, item);
                job.getCompletedFiles().add(path);
                bytes += Files.size(path);
            }
            if (snapshot.items().isEmpty()) bytes = Files.size(file);
            job.setDownloadedBytes(bytes);
            job.setTotalBytes(bytes);
            if (fields.containsKey("separate")) job.setSeparateFiles(Boolean.valueOf((String) fields.get("separate")));
            job.setFinishedAt(snapshot.finishedAt());
            job.setPercentHint(100.0);
            job.setStatus(JobStatus.FINISHED);
        } else if (snapshot.request() == null) {
            throw new IOException("任务请求或保存凭证缺失");
        }
        return new Restored(job, snapshot.request());
    }

    private String relative(Path file) {
        Path absolute = file.toAbsolutePath().normalize();
        if (!absolute.startsWith(root)) throw new IllegalArgumentException("文件超出下载目录");
        return root.relativize(absolute).toString();
    }

    private Path existingFile(String id, String relative) throws IOException {
        if (relative == null) throw new IOException("任务文件名缺失");
        Path file = root.resolve(relative).normalize();
        if ((!file.startsWith(root.resolve(id)) && !file.startsWith(root.resolve("_cache")))
                || !Files.isRegularFile(file) || !file.toRealPath().startsWith(root.toRealPath()) || Files.size(file) == 0) {
            throw new IOException("任务产物已清理或无效");
        }
        return file;
    }
}
