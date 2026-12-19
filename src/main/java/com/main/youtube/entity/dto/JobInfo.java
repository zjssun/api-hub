package com.main.youtube.entity.dto;

import com.main.youtube.entity.enums.JobStatus;
import lombok.Data;

import java.util.List;

@Data
public class JobInfo {

    private String jobId;
    /** 仅创建任务时发给提交者，轮询时不再返回。 */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String saveToken;
    private JobStatus status;

    /** 0-100，总大小未知时为 -1 */
    private Double percent;

    private Long downloadedBytes;
    private Long totalBytes;

    /** 字节/秒 */
    private Long speedBps;

    /** 秒 */
    private Long etaSeconds;

    private String fileName;
    private Long fileSize;

    /** 多视频/播放列表任务的全部产物文件名（按下载顺序）；单文件为 null，走 /file?index=i 逐个取 */
    private List<String> fileNames;

    /** 与 fileNames 按索引平行的逐文件字节数（读取失败为 null 元素）；单文件任务为 null，用 fileSize */
    private List<Long> fileSizes;

    private String errorMessage;

    private String createdAt;
    private String finishedAt;
}
