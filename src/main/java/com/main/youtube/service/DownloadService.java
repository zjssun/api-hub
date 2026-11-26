package com.main.youtube.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.main.exception.BusinessException;
import com.main.redis.RedisUtils;
import com.main.service.UsageService;
import com.main.youtube.config.YoutubeProperties;
import com.main.youtube.entity.DownloadJob;
import com.main.youtube.entity.dto.DownloadRequest;
import com.main.youtube.entity.dto.JobInfo;
import com.main.youtube.entity.enums.JobStatus;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

@Service
public class DownloadService {

    private static final Logger logger = LoggerFactory.getLogger(DownloadService.class);

    /** 进度输出行前缀（--progress-template 产生） */
    private static final String PROGRESS_PREFIX = "YTPROG|";

    /** 最终文件路径前缀（--print after_move 产生） */
    private static final String FILE_PREFIX = "YTFILE|";

    /** 兜底进度正则，匹配 "[download]  42.3% of ..." */
    private static final Pattern FALLBACK_PERCENT = Pattern.compile("\\[download]\\s+([\\d.]+)%");

    private static final Pattern ILLEGAL_FILENAME = Pattern.compile("[\\\\/:*?\"<>|\\p{Cntrl}]");

    private static final Set<String> ALLOWED_CONTAINERS = Set.of("mp4", "mkv", "webm");
    private static final Set<String> ALLOWED_AUDIO_FORMATS = Set.of("mp3", "m4a", "opus", "flac", "wav");

    private final YoutubeProperties properties;
    private final YtDlpCommandBuilder commandBuilder;
    private final YtDlpService ytDlpService;
    private final ProcessRunner processRunner;
    private final UsageService usageService;
    private final RedisUtils<String> redisUtils;

    private final Map<String, DownloadJob> jobs = new ConcurrentHashMap<>();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore concurrencyLimit;

    /** 共享产物缓存目录名与索引 key 前缀 */
    private static final String CACHE_DIR_NAME = "_cache";
    private static final String CACHE_INDEX_PREFIX = "dlcache:";

    public DownloadService(YoutubeProperties properties, YtDlpCommandBuilder commandBuilder,
                           YtDlpService ytDlpService, ProcessRunner processRunner,
                           UsageService usageService, RedisUtils<String> redisUtils) {
        this.properties = properties;
        this.commandBuilder = commandBuilder;
        this.ytDlpService = ytDlpService;
        this.processRunner = processRunner;
        this.usageService = usageService;
        this.redisUtils = redisUtils;
        this.concurrencyLimit = new Semaphore(Math.max(1, properties.getMaxConcurrent()));
    }

    public JobInfo submit(DownloadRequest request, Long userId, String visitorUid) {
        // 当日配额硬闸：剩余额度下发为 --max-filesize，yt-dlp 超限即中止
        long remaining = usageService.remainingBytes(userId, visitorUid);
        if (remaining <= 0) {
            throw new BusinessException("今日用量已用完");
        }

        // 播放列表/多视频：估算总量超过剩余配额直接拒（--max-filesize 只管单文件，管不了总量）
        if (request.getEntryCount() != null && request.getEntryCount() > 1
                && request.getEstimateBytes() != null && request.getEstimateBytes() > 0) {
            int planned = Math.min(request.getEntryCount(), Math.max(1, properties.getPlaylistMaxItems()));
            if (request.getEstimateBytes() * planned > remaining) {
                throw new BusinessException("该链接共 " + planned
                        + " 条，估算总量超过今日剩余配额，请选择更低画质或明天再试");
            }
        }

        String url = ytDlpService.normalizeUrl(request.getUrl());
        String cacheKey = computeCacheKey(request, url);

        // 产物缓存命中：直接返回已完成任务（命中仍计当日配额）
        JobInfo hit = tryCacheHit(cacheKey, userId, visitorUid, remaining);
        if (hit != null) {
            return hit;
        }

        request.setMaxFilesizeBytes(remaining);
        String jobId = UUID.randomUUID().toString().replace("-", "").substring(0, 12);

        // 参数校验失败直接抛异常，不注册任务
        List<String> command = buildDownloadCommand(request, url, jobId);

        DownloadJob job = new DownloadJob();
        job.setJobId(jobId);
        job.setUserId(userId);
        job.setVisitorUid(visitorUid);
        job.setCacheKey(cacheKey);
        jobs.put(jobId, job);
        executor.submit(() -> runJob(job, command, request));

        return job.toInfo();
    }

    public JobInfo get(String jobId) {
        return requireJob(jobId).toInfo();
    }

    public List<JobInfo> list() {
        return jobs.values().stream()
                .sorted(Comparator.comparing(DownloadJob::getCreatedAt).reversed())
                .map(DownloadJob::toInfo)
                .toList();
    }

    /** 返回任务产物文件路径，仅在 FINISHED 状态下可用；index 指定多视频任务中的第几个文件 */
    public Path getJobFile(String jobId, Integer index) {
        DownloadJob job = requireJob(jobId);
        if (job.getStatus() != JobStatus.FINISHED) {
            throw new BusinessException("任务尚未完成 (status=" + job.getStatus() + ")");
        }
        Path file;
        if (index != null) {
            List<Path> files = job.getCompletedFiles();
            if (index < 0 || index >= files.size()) {
                throw new BusinessException("文件序号超出范围 (index=" + index + ")");
            }
            file = files.get(index);
        } else {
            file = resolveJobFile(job);
        }
        if (file == null || !Files.exists(file)) {
            throw new BusinessException("产物文件不存在或已被清理");
        }
        return file;
    }

    public JobInfo cancelOrDelete(String jobId) {
        DownloadJob job = requireJob(jobId);
        if (job.getStatus() == JobStatus.RUNNING || job.getStatus() == JobStatus.QUEUED) {
            job.setStatus(JobStatus.CANCELED);
            job.setFinishedAt(LocalDateTime.now());
            job.killProcess();
        } else {
            jobs.remove(jobId);
            deleteQuietly(jobDir(jobId));
        }
        return job.toInfo();
    }

    private void runJob(DownloadJob job, List<String> command, DownloadRequest request) {
        boolean acquired = false;
        try {
            concurrencyLimit.acquire();
            acquired = true;

            if (job.getStatus() == JobStatus.CANCELED) {
                return;
            }
            job.setStatus(JobStatus.RUNNING);

            Path dir = jobDir(job.getJobId());
            Files.createDirectories(dir);

            int exitCode = processRunner.runStreaming(
                    command,
                    Duration.ofMinutes(properties.getDownloadTimeoutMinutes()),
                    line -> handleOutputLine(job, line),
                    job.getProcessRef()
            );

            if (job.getStatus() == JobStatus.CANCELED) {
                return;
            }

            if (exitCode == 0) {
                if (job.getFilePath() == null) {
                    job.setFilePath(findNewestFile(dir));
                }
                // 多视频条目多于一个：ffmpeg concat 无损拼接为单个视频交付（前端零改动）；
                // 失败时 filePath 保留第一个文件。GIF 转码仅适用单文件场景跳过
                if (job.getCompletedFiles().size() > 1) {
                    job.setFilePath(job.getCompletedFiles().get(0));
                    concatArtifacts(job, dir, request.getFileName());
                } else if (Boolean.TRUE.equals(request.getGif()) && job.getFilePath() != null) {
                    // GIF 提取：X/Twitter 的"GIF"实为静音 mp4，下载后转 .gif
                    convertToGif(job);
                }
                // 完成才计当日用量（多视频按全部条目总字节）
                if (job.getFilePath() != null && Files.exists(job.getFilePath())) {
                    long chargeBytes = artifactBytes(job);
                    moveToCache(job);
                    usageService.charge(job.getUserId(), job.getVisitorUid(), chargeBytes);
                }
                job.setStatus(JobStatus.FINISHED);
                job.setPercentHint(100.0);
            } else {
                job.setStatus(JobStatus.FAILED);
                job.setErrorMessage("yt-dlp 退出码 " + exitCode + ": " + job.tailAsString());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            job.setStatus(JobStatus.CANCELED);
        } catch (Exception e) {
            if (job.getStatus() != JobStatus.CANCELED) {
                job.setStatus(JobStatus.FAILED);
                job.setErrorMessage(e.getMessage());
                logger.error("下载任务 {} 失败", job.getJobId(), e);
            }
        } finally {
            if (job.getStatus() == JobStatus.RUNNING || job.getStatus() == JobStatus.QUEUED) {
                job.setStatus(JobStatus.FAILED);
            }
            if (job.getFinishedAt() == null) {
                job.setFinishedAt(LocalDateTime.now());
            }
            if (acquired) {
                concurrencyLimit.release();
            }
        }
    }

    /** ffmpeg 将已下载视频转码为循环 gif；失败时保留原 mp4 */
    private void convertToGif(DownloadJob job) {
        Path src = job.getFilePath();
        String name = src.getFileName().toString();
        int dot = name.lastIndexOf('.');
        Path gifFile = src.resolveSibling((dot > 0 ? name.substring(0, dot) : name) + ".gif");

        List<String> cmd = new ArrayList<>();
        cmd.add(ffmpegBinary());
        cmd.add("-y");
        cmd.add("-i");
        cmd.add(src.toString());
        cmd.add("-vf");
        cmd.add("fps=15,scale=480:-1:flags=lanczos");
        cmd.add("-loop");
        cmd.add("0");
        cmd.add(gifFile.toString());
        try {
            processRunner.run(cmd, Duration.ofMinutes(5));
            if (Files.exists(gifFile)) {
                Files.deleteIfExists(src);
                job.setFilePath(gifFile);
                // mp4 已删除，completedFiles 里的失效路径同步替换为 gif，
                // 否则 moveToCache 搬迁不存在的 mp4 会中断整个缓存迁移
                List<Path> cf = job.getCompletedFiles();
                for (int i = 0; i < cf.size(); i++) {
                    if (cf.get(i).equals(src)) {
                        cf.set(i, gifFile);
                    }
                }
            }
        } catch (Exception e) {
            logger.warn("gif 转码失败 jobId={}，保留原视频: {}", job.getJobId(), e.getMessage());
        }
    }

    /**
     * 多视频条目按下载顺序拼接为单个视频（ffmpeg concat demuxer，-c copy 不转码）。
     * 成功：merged 写入 filePath 作为 /file 默认交付（兼容只取单文件的旧前端），
     * 单条文件保留在 completedFiles 供 ?index=i 逐个取回；失败 filePath 回退首个文件。
     */
    private void concatArtifacts(DownloadJob job, Path dir, String fileName) {
        List<Path> files = job.getCompletedFiles().stream().filter(Files::exists).toList();
        if (files.size() < 2) {
            return;
        }
        String base;
        if (StringUtils.hasText(fileName)) {
            base = ILLEGAL_FILENAME.matcher(fileName.trim()).replaceAll("_");
        } else {
            String n = files.get(0).getFileName().toString();
            int dot = n.lastIndexOf('.');
            base = dot > 0 ? n.substring(0, dot) : n;
        }
        String firstName = files.get(0).getFileName().toString();
        int dot = firstName.lastIndexOf('.');
        String ext = dot > 0 ? firstName.substring(dot + 1) : "mp4";

        Path listFile = dir.resolve("concat-list.txt");
        Path merged = dir.resolve(base + "-x" + files.size() + "." + ext);
        try {
            StringBuilder sb = new StringBuilder();
            for (Path f : files) {
                sb.append("file '").append(f.toAbsolutePath().toString()
                        .replace("'", "'\\''")).append("'\n");
            }
            Files.writeString(listFile, sb.toString());

            List<String> cmd = new ArrayList<>();
            cmd.add(ffmpegBinary());
            cmd.add("-y");
            cmd.add("-f");
            cmd.add("concat");
            cmd.add("-safe");
            cmd.add("0");
            cmd.add("-i");
            cmd.add(listFile.toString());
            cmd.add("-c");
            cmd.add("copy");
            cmd.add(merged.toString());
            processRunner.run(cmd, Duration.ofMinutes(10));

            if (Files.exists(merged) && Files.size(merged) > 0) {
                job.setFilePath(merged);
            }
        } catch (Exception e) {
            logger.warn("多视频拼接失败 jobId={}，回退为第一个文件: {}", job.getJobId(), e.getMessage());
        } finally {
            try {
                Files.deleteIfExists(listFile);
            } catch (Exception ignored) {
            }
        }
    }

    /** 任务实际产物总字节：多视频为全部条目之和，单文件为 filePath 大小 */
    private long artifactBytes(DownloadJob job) throws IOException {
        List<Path> files = job.getCompletedFiles();
        if (files.size() > 1) {
            long sum = 0;
            for (Path f : files) {
                if (Files.exists(f)) {
                    sum += Files.size(f);
                }
            }
            return sum;
        }
        Path p = job.getFilePath();
        return p != null && Files.exists(p) ? Files.size(p) : 0;
    }

    /** ffmpeg 可执行文件路径：配置为目录时拼接平台可执行名，留空走 PATH */
    private String ffmpegBinary() {
        String configured = properties.getFfmpegPath();
        if (StringUtils.hasText(configured)) {
            Path p = Path.of(configured);
            if (Files.isDirectory(p)) {
                String exe = System.getProperty("os.name", "").toLowerCase().contains("win")
                        ? "ffmpeg.exe" : "ffmpeg";
                return p.resolve(exe).toString();
            }
            return configured;
        }
        return "ffmpeg";
    }

    private void handleOutputLine(DownloadJob job, String line) {
        job.appendOutput(line);

        if (line.startsWith(PROGRESS_PREFIX)) {
            // YTPROG|status|downloaded|total|total_est|speed|eta
            String[] parts = line.substring(PROGRESS_PREFIX.length()).split("\\|", -1);
            if (parts.length >= 6) {
                job.setDownloadedBytes(parseLong(parts[1]));
                Long total = parseLong(parts[2]);
                job.setTotalBytes(total != null ? total : parseLong(parts[3]));
                job.setSpeedBps(parseLong(parts[4]));
                job.setEtaSeconds(parseLong(parts[5]));
                if ("finished".equals(parts[0])) {
                    job.setPercentHint(100.0);
                }
            }
            return;
        }

        if (line.startsWith(FILE_PREFIX)) {
            Path f = Path.of(line.substring(FILE_PREFIX.length()).trim());
            job.getCompletedFiles().add(f);
            job.setFilePath(f);
            return;
        }

        Matcher m = FALLBACK_PERCENT.matcher(line);
        if (m.find()) {
            job.setPercentHint(Double.parseDouble(m.group(1)));
        }
    }

    private List<String> buildDownloadCommand(DownloadRequest request, String url, String jobId) {
        List<String> cmd = new ArrayList<>(commandBuilder.base());
        Path dir = jobDir(jobId);

        // 覆盖 base 的 --no-playlist：多视频/播放列表全下（封顶 playlist-max-items 条），
        // 产物多于一个时结束后打包 zip（见 runJob）
        cmd.add("--yes-playlist");
        cmd.add("--playlist-end");
        cmd.add(String.valueOf(Math.max(1, properties.getPlaylistMaxItems())));

        // 进度模板：状态|已下载|总大小|估算总大小|速度|ETA
        cmd.add("--newline");
        cmd.add("--progress-template");
        cmd.add("download:" + PROGRESS_PREFIX
                + "%(progress.status)s|%(progress.downloaded_bytes)s|%(progress.total_bytes)s"
                + "|%(progress.total_bytes_estimate)s|%(progress.speed)s|%(progress.eta)s");

        // 完成后输出最终文件路径
        cmd.add("--print");
        cmd.add("after_move:" + FILE_PREFIX + "%(filepath)s");

        cmd.add("--windows-filenames");

        // 下载大小硬上限按当日剩余配额动态下发（在 submit 中计算）
        if (request.getMaxFilesizeBytes() != null && request.getMaxFilesizeBytes() > 0) {
            cmd.add("--max-filesize");
            cmd.add(String.valueOf(request.getMaxFilesizeBytes()));
        }

        if (Boolean.TRUE.equals(request.getAudioOnly())) {
            String audioFormat = StringUtils.hasText(request.getAudioFormat())
                    ? request.getAudioFormat().toLowerCase()
                    : properties.getAudioFormat();
            if (!ALLOWED_AUDIO_FORMATS.contains(audioFormat)) {
                throw new BusinessException("不支持的音频格式: " + audioFormat);
            }
            cmd.add("-f");
            cmd.add(StringUtils.hasText(request.getFormatSelector()) ? request.getFormatSelector() : "ba/b");
            cmd.add("-x");
            cmd.add("--audio-format");
            cmd.add(audioFormat);
        } else {
            cmd.add("-f");
            cmd.add(resolveFormatSelector(request));
            String container = StringUtils.hasText(request.getContainer())
                    ? request.getContainer().toLowerCase()
                    : "mp4";
            if (ALLOWED_CONTAINERS.contains(container)) {
                cmd.add("--merge-output-format");
                cmd.add(container);
            }
            if (Boolean.TRUE.equals(request.getEmbedSubs())) {
                cmd.add("--write-subs");
                cmd.add("--write-auto-subs");
                cmd.add("--sub-langs");
                cmd.add("all");
                cmd.add("--embed-subs");
            }
        }

        if (!Boolean.FALSE.equals(request.getEmbedMetadata())) {
            cmd.add("--embed-metadata");
        }
        if (!Boolean.FALSE.equals(request.getEmbedThumbnail())) {
            cmd.add("--embed-thumbnail");
        }

        cmd.add("-o");
        cmd.add(buildOutputTemplate(dir, request.getFileName()));
        cmd.add(url);
        return cmd;
    }

    private String resolveFormatSelector(DownloadRequest request) {
        if (StringUtils.hasText(request.getFormatSelector())) {
            return request.getFormatSelector();
        }
        Integer quality = request.getQuality();
        if (quality != null && quality > 0 && quality <= 1080) {
            // ≤1080P：avc1+m4a 优先产出微信可分享的 h264+aac mp4，逐级兜底；零 avc1 时降级原编码
            return "bv*[vcodec^=avc1][height<=" + quality + "]+ba[acodec^=mp4a]/"
                    + "bv*[vcodec^=avc1][height<=" + quality + "]+ba/"
                    + "b[vcodec^=avc1][height<=" + quality + "]/"
                    + "bv*[height<=" + quality + "]+ba/b[height<=" + quality + "]/bv*+ba/b";
        }
        if (quality != null && quality > 0) {
            // >1080P：真 4K 最优编码（YouTube 高画质仅 vp9/av01/hvc1，不可微信分享为用户自选取舍）
            // 逐层兜底：分离流按画质封顶 → 单文件按画质封顶 → 无封顶任意最优
            // YouTube 部分视频/client 不返回 muxed 或无 audio-only 流时避免整个选择器归零
            return "bv*[height<=" + quality + "]+ba/b[height<=" + quality
                    + "]/bv*[height<=" + quality + "]/bv*+ba/b";
        }
        return properties.getDefaultFormatSelector();
    }

    private String buildOutputTemplate(Path dir, String fileName) {
        if (StringUtils.hasText(fileName)) {
            String safe = ILLEGAL_FILENAME.matcher(fileName.trim()).replaceAll("_");
            return dir.resolve(safe + ".%(ext)s").toString();
        }
        return dir.resolve("%(title).150B [%(id)s].%(ext)s").toString();
    }

    private Path jobDir(String jobId) {
        return Path.of(properties.getOutputDir()).resolve(jobId);
    }

    /* ---------- 产物缓存 ---------- */

    private Path cacheDir(String cacheKey) {
        return Path.of(properties.getOutputDir()).resolve(CACHE_DIR_NAME).resolve(cacheKey);
    }

    /**
     * 缓存键：规范化 URL + 决定产物字节的全部参数（选择器已归一化）。
     * fileName 只影响文件名不影响内容，maxFilesizeBytes 是配额闸，均不参与。
     */
    private String computeCacheKey(DownloadRequest request, String normalizedUrl) {
        StringBuilder sb = new StringBuilder(normalizedUrl);
        if (Boolean.TRUE.equals(request.getAudioOnly())) {
            String audioFormat = StringUtils.hasText(request.getAudioFormat())
                    ? request.getAudioFormat().toLowerCase() : properties.getAudioFormat();
            String selector = StringUtils.hasText(request.getFormatSelector())
                    ? request.getFormatSelector() : "ba/b";
            sb.append("|ao=1|f=").append(selector).append("|af=").append(audioFormat);
        } else {
            String container = StringUtils.hasText(request.getContainer())
                    ? request.getContainer().toLowerCase() : "mp4";
            sb.append("|f=").append(resolveFormatSelector(request))
                    .append("|c=").append(container)
                    .append("|gif=").append(Boolean.TRUE.equals(request.getGif()) ? 1 : 0)
                    .append("|subs=").append(Boolean.TRUE.equals(request.getEmbedSubs()) ? 1 : 0);
        }
        sb.append("|meta=").append(Boolean.FALSE.equals(request.getEmbedMetadata()) ? 0 : 1)
                .append("|thumb=").append(Boolean.FALSE.equals(request.getEmbedThumbnail()) ? 0 : 1);
        return sha256Hex(sb.toString()).substring(0, 24);
    }

    /** 缓存命中则构造即时完成态任务并计费返回；未命中返回 null（含索引脏/文件缺失的自愈清理） */
    private JobInfo tryCacheHit(String cacheKey, Long userId, String visitorUid, long remaining) {
        if (!properties.isCacheEnabled()) {
            return null;
        }
        String indexKey = CACHE_INDEX_PREFIX + cacheKey;
        JSONObject entry;
        try {
            String raw = redisUtils.get(indexKey);
            if (!StringUtils.hasText(raw)) {
                return null;
            }
            entry = JSON.parseObject(raw);
        } catch (Exception e) {
            logger.warn("下载缓存索引读取失败 key={}: {}", indexKey, e.getMessage());
            return null;
        }
        // 多文件索引（files[]）优先，单文件旧格式（fileName+sizeBytes）兜底；任一文件缺失即整体失效回退重下
        List<Path> files = new ArrayList<>();
        long total = 0;
        Path mergedFile = null;
        com.alibaba.fastjson.JSONArray arr = entry.getJSONArray("files");
        if (arr != null && !arr.isEmpty()) {
            for (int i = 0; i < arr.size(); i++) {
                String fn = arr.getJSONObject(i).getString("fileName");
                Path f = StringUtils.hasText(fn) ? cacheDir(cacheKey).resolve(fn) : null;
                if (f == null || !Files.exists(f)) {
                    redisUtils.delete(indexKey);
                    return null;
                }
                files.add(f);
                try {
                    total += Files.size(f);
                } catch (IOException e) {
                    redisUtils.delete(indexKey);
                    return null;
                }
            }
            String merged = entry.getString("merged");
            if (StringUtils.hasText(merged)) {
                mergedFile = cacheDir(cacheKey).resolve(merged);
                if (!Files.exists(mergedFile)) {
                    redisUtils.delete(indexKey);
                    return null;
                }
            }
        } else {
            String fileName = entry.getString("fileName");
            Long sizeBytes = entry.getLong("sizeBytes");
            Path file = StringUtils.hasText(fileName) ? cacheDir(cacheKey).resolve(fileName) : null;
            if (file == null || sizeBytes == null || sizeBytes <= 0 || !Files.exists(file)) {
                // 文件被清理（过期/手动删）：索引自愈，回退正常下载
                redisUtils.delete(indexKey);
                return null;
            }
            files.add(file);
            total = sizeBytes;
        }
        if (total > remaining) {
            throw new BusinessException("今日剩余额度不足（该文件需约 " + (total / 1048576 + 1) + " MB）");
        }

        // 命中照常计当日配额（多文件按总字节）
        usageService.charge(userId, visitorUid, total);

        DownloadJob job = new DownloadJob();
        job.setJobId(UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        job.setUserId(userId);
        job.setVisitorUid(visitorUid);
        job.setStatus(JobStatus.FINISHED);
        job.setPercentHint(100.0);
        if (files.size() > 1) {
            job.getCompletedFiles().addAll(files);
        }
        job.setFilePath(mergedFile != null ? mergedFile : files.get(0));
        job.setDownloadedBytes(total);
        job.setTotalBytes(total);
        job.setFinishedAt(LocalDateTime.now());
        jobs.put(job.getJobId(), job);
        logger.info("下载缓存命中 jobId={} files={} sizeBytes={}", job.getJobId(), files.size(), total);
        return job.toInfo();
    }

    /** 全部产物迁入共享缓存目录并写索引（files[]+totalBytes）；迁移失败保留 jobDir 原文件，不影响本次取件 */
    private void moveToCache(DownloadJob job) {
        if (!properties.isCacheEnabled() || !StringUtils.hasText(job.getCacheKey())) {
            return;
        }
        try {
            Path dir = cacheDir(job.getCacheKey());
            Files.createDirectories(dir);

            // 源集合：默认交付文件(filePath，多视频为合并件) + 全部单条文件(completedFiles)
            // 只收磁盘上真实存在的文件——任一失效路径中断迁移会让 filePath 停留在已搬走的旧位置
            boolean multi = job.getCompletedFiles().size() > 1;
            List<Path> sources = new ArrayList<>();
            if (job.getFilePath() != null && Files.exists(job.getFilePath())) {
                sources.add(job.getFilePath());
            }
            for (Path f : job.getCompletedFiles()) {
                if (!f.equals(job.getFilePath()) && Files.exists(f)) {
                    sources.add(f);
                }
            }
            if (sources.isEmpty()) {
                return;
            }
            List<Path> moved = new ArrayList<>();
            com.alibaba.fastjson.JSONArray filesMeta = new com.alibaba.fastjson.JSONArray();
            long total = 0;
            for (Path src : sources) {
                Path dest = dir.resolve(src.getFileName().toString());
                Files.move(src, dest, StandardCopyOption.REPLACE_EXISTING);
                moved.add(dest);
                if (multi && !src.equals(job.getFilePath())) {
                    JSONObject fm = new JSONObject();
                    fm.put("fileName", dest.getFileName().toString());
                    filesMeta.add(fm);
                }
                // 计费口径=单条文件之和；单文件任务即 filePath 自身
                if (!multi || !src.equals(job.getFilePath())) {
                    total += Files.size(dest);
                }
            }
            job.setFilePath(moved.get(0));
            if (multi) {
                job.getCompletedFiles().clear();
                job.getCompletedFiles().addAll(moved.subList(1, moved.size()));
            }

            JSONObject entry = new JSONObject();
            entry.put("files", filesMeta);
            entry.put("merged", moved.get(0).getFileName().toString());
            entry.put("totalBytes", total);
            entry.put("fileName", moved.get(0).getFileName().toString());
            entry.put("sizeBytes", total);
            entry.put("createdAtMs", System.currentTimeMillis());
            redisUtils.setex(CACHE_INDEX_PREFIX + job.getCacheKey(), entry.toJSONString(),
                    properties.getRetentionHours() * 3600_000L);
        } catch (Exception e) {
            logger.warn("写入下载缓存失败 jobId={}: {}", job.getJobId(), e.getMessage());
        }
    }

    private static String sha256Hex(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(text.hashCode());
        }
    }

    private DownloadJob requireJob(String jobId) {
        DownloadJob job = jobs.get(jobId);
        if (job == null) {
            throw new BusinessException("任务不存在: " + jobId);
        }
        return job;
    }

    private Path resolveJobFile(DownloadJob job) {
        Path file = job.getFilePath();
        if (file != null && Files.exists(file)) {
            return file;
        }
        return findNewestFile(jobDir(job.getJobId()));
    }

    private Path findNewestFile(Path dir) {
        if (!Files.isDirectory(dir)) {
            return null;
        }
        try (Stream<Path> stream = Files.list(dir)) {
            return stream
                    .filter(Files::isRegularFile)
                    .max(Comparator.comparing(p -> p.toFile().lastModified()))
                    .orElse(null);
        } catch (IOException e) {
            return null;
        }
    }

    private Long parseLong(String value) {
        if (value == null || value.isBlank() || "NA".equalsIgnoreCase(value)) {
            return null;
        }
        try {
            return (long) Double.parseDouble(value);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private void deleteQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<Path> stream = Files.walk(dir)) {
            stream.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException e) {
            logger.warn("清理目录失败 {}: {}", dir, e.getMessage());
        }
    }

    /** 定时清理过期任务目录和任务记录 */
    @Scheduled(fixedDelay = 3600_000)
    public void cleanupExpired() {
        LocalDateTime deadline = LocalDateTime.now().minusHours(properties.getRetentionHours());
        Path baseDir = Path.of(properties.getOutputDir());
        if (!Files.isDirectory(baseDir)) {
            return;
        }

        int removed = 0;
        for (DownloadJob job : jobs.values()) {
            boolean expired = job.getFinishedAt() != null && job.getFinishedAt().isBefore(deadline);
            boolean stale = job.getCreatedAt().isBefore(deadline)
                    && job.getStatus() != JobStatus.RUNNING && job.getStatus() != JobStatus.QUEUED;
            if (expired || stale) {
                jobs.remove(job.getJobId());
                deleteQuietly(jobDir(job.getJobId()));
                removed++;
            }
        }

        // 清理 map 中已无记录但磁盘上残留的目录（服务重启后）
        try (Stream<Path> stream = Files.list(baseDir)) {
            for (Path dir : stream.filter(Files::isDirectory).toList()) {
                String name = dir.getFileName().toString();
                if ("_thumbs".equals(name) || CACHE_DIR_NAME.equals(name)) {
                    continue;
                }
                boolean known = jobs.containsKey(name);
                boolean old = Files.getLastModifiedTime(dir).toInstant()
                        .isBefore(java.time.Instant.now().minus(Duration.ofHours(properties.getRetentionHours())));
                if (!known && old) {
                    deleteQuietly(dir);
                    removed++;
                }
            }
        } catch (IOException e) {
            logger.warn("清理过期下载目录失败: {}", e.getMessage());
        }

        // 共享产物缓存：按龄期过期 + 总量上限兜底
        removed += sweepCacheDir();

        if (removed > 0) {
            logger.info("清理了 {} 个过期下载任务目录/缓存", removed);
        }
    }

    /** _cache/* 清扫：超过保留期的删除，总量超 cache-max-mb 时按最旧先删；返回删除数 */
    private int sweepCacheDir() {
        Path cacheRoot = Path.of(properties.getOutputDir()).resolve(CACHE_DIR_NAME);
        if (!Files.isDirectory(cacheRoot)) {
            return 0;
        }
        Instant expireBefore = Instant.now().minus(Duration.ofHours(properties.getRetentionHours()));
        long maxBytes = properties.getCacheMaxMb() * 1024L * 1024L;
        int removed = 0;
        try (Stream<Path> stream = Files.list(cacheRoot)) {
            // 按最旧优先排序，先过期清理再按总量上限逐出
            List<Path> dirs = stream.filter(Files::isDirectory)
                    .sorted(Comparator.comparing(this::dirModifiedMs))
                    .toList();
            long totalBytes = 0;
            for (Path d : dirs) {
                totalBytes += dirSizeBytes(d);
            }
            for (Path d : dirs) {
                boolean expired = dirModifiedMs(d) < expireBefore.toEpochMilli();
                boolean overCap = totalBytes > maxBytes;
                if (!expired && !overCap) {
                    continue;
                }
                redisUtils.delete(CACHE_INDEX_PREFIX + d.getFileName().toString());
                totalBytes -= dirSizeBytes(d);
                deleteQuietly(d);
                removed++;
            }
        } catch (Exception e) {
            logger.warn("清理下载缓存失败: {}", e.getMessage());
        }
        return removed;
    }

    private long dirModifiedMs(Path dir) {
        try {
            return Files.getLastModifiedTime(dir).toMillis();
        } catch (IOException e) {
            return 0;
        }
    }

    private long dirSizeBytes(Path dir) {
        try (Stream<Path> stream = Files.walk(dir)) {
            return stream.filter(Files::isRegularFile).mapToLong(p -> {
                try {
                    return Files.size(p);
                } catch (IOException e) {
                    return 0;
                }
            }).sum();
        } catch (IOException e) {
            return 0;
        }
    }

    @PreDestroy
    public void shutdown() {
        for (DownloadJob job : jobs.values()) {
            if (job.getStatus() == JobStatus.RUNNING || job.getStatus() == JobStatus.QUEUED) {
                job.killProcess();
            }
        }
        executor.shutdown();
    }
}
