package com.main.youtube.controller;

import com.main.controller.ABaseController;
import com.main.entity.vo.ResponseVO;
import com.main.exception.BusinessException;
import com.main.service.AuthService;
import com.main.service.ParseHistoryService;
import com.main.youtube.entity.dto.DownloadRequest;
import com.main.youtube.entity.dto.ResolveRequest;
import com.main.youtube.entity.dto.VideoInfo;
import com.main.youtube.service.DownloadService;
import com.main.youtube.service.WechatVerifier;
import com.main.youtube.service.YtDlpService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.ResourceRegion;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRange;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

@RestController
@RequestMapping("/api/youtube")
public class YoutubeController extends ABaseController {

    private static final Logger logger = LoggerFactory.getLogger(YoutubeController.class);

    private final YtDlpService ytDlpService;
    private final DownloadService downloadService;
    private final WechatVerifier wechat;
    private final AuthService authService;
    private final com.main.service.ParseHistoryService historyService;

    /** 服务总开关：service.closed=true 时解析/下载通道关闭（管理员除外） */
    @org.springframework.beans.factory.annotation.Value("${service.closed:false}")
    private boolean serviceClosed;

    public YoutubeController(YtDlpService ytDlpService, DownloadService downloadService,
                             AuthService authService, com.main.service.ParseHistoryService historyService,
                             WechatVerifier wechat) {
        this.wechat = wechat;
        this.ytDlpService = ytDlpService;
        this.downloadService = downloadService;
        this.authService = authService;
        this.historyService = historyService;
    }

    @ExceptionHandler(WechatVerifier.AccessError.class)
    public ResponseEntity<?> accessError(WechatVerifier.AccessError e) {
        return ResponseEntity.status(e.status).body(java.util.Map.of(
                "status", "error", "code", e.status.value(), "info", e.getMessage()));
    }

    /** 服务关闭时仅管理员放行 */
    private void checkServiceOpen(Long userId) {
        if (serviceClosed && !authService.isAdmin(userId)) {
            throw new BusinessException("服务器流量已用完，请稍后再试");
        }
    }

    /** 解析视频信息（标题/时长/封面/可用格式），成功后录入解析历史 */
    @PostMapping("/resolve")
    public ResponseVO resolve(@RequestBody ResolveRequest request,
                              jakarta.servlet.http.HttpServletRequest httpRequest) {
        Long userId = authService.resolveToken(httpRequest.getHeader("X-Auth-Token"));
        checkServiceOpen(userId);
        wechat.verify(httpRequest.getHeader("X-WX-Code"));
        VideoInfo info = ytDlpService.resolve(request.getQuery());
        com.main.entity.po.User operator = userId != null ? authService.findUser(userId) : null;
        historyService.record(ParseHistoryService.subject(userId, httpRequest.getHeader("X-Visitor-Id")),
                operator != null ? operator.accountKey() : null, info);
        return getSuccessResponseVO(info);
    }

    /**
     * 代理视频封面（大陆小程序无法直连 i.ytimg.com）。
     * res: maxres | sd | hq | mq | default，默认 hq
     */
    @GetMapping("/thumbnail/{videoId}")
    public ResponseEntity<byte[]> thumbnail(@PathVariable String videoId,
                                            @RequestParam(defaultValue = "hq") String res) {
        byte[] image = ytDlpService.fetchThumbnail(videoId, res);
        if (image == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok()
                .contentType(MediaType.IMAGE_JPEG)
                .cacheControl(org.springframework.http.CacheControl.maxAge(
                        java.time.Duration.ofDays(7)).cachePublic())
                .body(image);
    }

    /**
     * 通用封面代理：仅放行后端白名单域名（ytimg/twimg/hdslb 等），供小程序 image 直接展示。
     */
    @GetMapping("/thumbnail")
    public ResponseEntity<byte[]> thumbnailByUrl(@RequestParam String url) {
        YtDlpService.Thumbnail thumb = ytDlpService.fetchThumbnailByUrl(url);
        if (thumb == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(thumb.contentType()))
                .cacheControl(org.springframework.http.CacheControl.maxAge(
                        java.time.Duration.ofDays(7)).cachePublic())
                .body(thumb.data());
    }

    /** 创建下载任务，返回 jobId 供轮询 */
    @PostMapping("/download")
    public ResponseVO download(@RequestBody DownloadRequest request,
                               jakarta.servlet.http.HttpServletRequest httpRequest) {
        Long userId = authService.resolveToken(httpRequest.getHeader("X-Auth-Token"));
        checkServiceOpen(userId);
        String visitorUid = httpRequest.getHeader("X-Visitor-Id");
        String openId = wechat.verify(httpRequest.getHeader("X-WX-Code"));
        return getSuccessResponseVO(downloadService.submit(request, userId, visitorUid, openId));
    }

    public record SaveConfirmation(String saveToken, Integer index) {}

    /** 手机保存成功后提交。凭证绑定原任务和计量主体，重试时不依赖当前登录状态。 */
    @PostMapping("/jobs/{jobId}/saved")
    public ResponseVO saved(@PathVariable String jobId, @RequestBody SaveConfirmation confirmation) {
        downloadService.confirmSaved(jobId, confirmation.saveToken(), confirmation.index());
        return getSuccessResponseVO(true);
    }

    /** 任务进度轮询 */
    @GetMapping("/jobs/{jobId}")
    public ResponseVO job(@PathVariable String jobId,
                          @RequestHeader(value = "X-Save-Token", required = false) String token) {
        return getSuccessResponseVO(downloadService.get(jobId, token));
    }

    /** 取回下载产物，支持 Range（小程序 video 组件拖动进度条需要）；
     *  offset/length 字节切片参数：服务端截取指定区段并以 200 全量响应返回，
     *  供前端分块续传下载（wx.downloadFile 对 Range 头透传无保证，故由服务端切片） */
    @GetMapping("/jobs/{jobId}/file")
    public ResponseEntity<?> file(@PathVariable String jobId,
                                  @RequestParam(value = "index", required = false) Integer index,
                                  @RequestParam(value = "offset", required = false) Long offset,
                                  @RequestParam(value = "length", required = false) Long length,
                                  @RequestHeader(value = HttpHeaders.RANGE, required = false) String rangeHeader,
                                  @RequestHeader(value = "X-WX-Code", required = false) String code,
                                  @RequestHeader(value = "X-Save-Token", required = false) String saveToken) {
        String openId = wechat.verify(code);
        Path file;
        try {
            file = downloadService.getJobFile(jobId, index, saveToken, openId);
        } catch (WechatVerifier.AccessError e) {
            throw e;
        } catch (BusinessException e) {
            // downloadFile 以 HTTP 状态识别失败，不能把业务错误 JSON 作为文件保存。
            return ResponseEntity.badRequest().body(getBusinessErrorResponseVO(e, null));
        } catch (Exception e) {
            logger.error("准备任务文件失败 jobId={}", jobId, e);
            return ResponseEntity.internalServerError().build();
        }
        Resource resource = new FileSystemResource(file);
        String fileName = file.getFileName().toString();

        try {
            long contentLength = Files.size(file);
            String disposition = "attachment; filename*=UTF-8''"
                    + URLEncoder.encode(fileName, StandardCharsets.UTF_8);

            MediaType mediaType = guessMediaType(fileName);

            // 字节切片模式：200 + 区段字节，客户端无需依赖 Range 头
            if (offset != null) {
                long off = Math.max(0, offset);
                long remaining = Math.max(0, contentLength - off);
                long len = length != null ? Math.min(Math.max(0, length), remaining) : remaining;
                ResourceRegion region = new ResourceRegion(resource, off, len);
                return ResponseEntity.ok()
                        .contentType(mediaType)
                        .header(HttpHeaders.CONTENT_DISPOSITION, disposition)
                        .body(region);
            }

            if (StringUtils.hasText(rangeHeader)) {
                List<HttpRange> ranges = HttpRange.parseRanges(rangeHeader);
                if (!ranges.isEmpty()) {
                    ResourceRegion region = ranges.get(0).toResourceRegion(resource);
                    return ResponseEntity.status(HttpStatus.PARTIAL_CONTENT)
                            .contentType(mediaType)
                            .header(HttpHeaders.CONTENT_DISPOSITION, disposition)
                            .body(region);
                }
            }

            return ResponseEntity.ok()
                    .contentType(mediaType)
                    .contentLength(contentLength)
                    .header(HttpHeaders.CONTENT_DISPOSITION, disposition)
                    .body(resource);
        } catch (Exception e) {
            logger.error("读取任务文件失败 jobId={}", jobId, e);
            return ResponseEntity.internalServerError().build();
        }
    }

    /** 运行中任务 = 取消；已完成任务 = 删除记录和文件 */
    @DeleteMapping("/jobs/{jobId}")
    public ResponseVO delete(@PathVariable String jobId,
                             @RequestHeader(value = "X-Save-Token", required = false) String token) {
        return getSuccessResponseVO(downloadService.cancelOrDelete(jobId, token));
    }

    private MediaType guessMediaType(String fileName) {
        String lower = fileName.toLowerCase();
        if (lower.endsWith(".mp4") || lower.endsWith(".m4a")) {
            return MediaType.parseMediaType("video/mp4");
        }
        if (lower.endsWith(".webm")) {
            return MediaType.parseMediaType("video/webm");
        }
        if (lower.endsWith(".mkv")) {
            return MediaType.parseMediaType("video/x-matroska");
        }
        if (lower.endsWith(".mp3")) {
            return MediaType.parseMediaType("audio/mpeg");
        }
        if (lower.endsWith(".gif")) {
            return MediaType.IMAGE_GIF;
        }
        if (lower.endsWith(".opus") || lower.endsWith(".ogg")) {
            return MediaType.parseMediaType("audio/ogg");
        }
        return MediaType.APPLICATION_OCTET_STREAM;
    }
}
