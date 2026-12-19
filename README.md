# API-HUB

API-HUB 为微信小程序提供视频解析、下载、账号和用量管理接口，也提供 CS2 职业选手比赛数据、投票和资讯热榜。后端使用 Java 23、Spring Boot 3.4.5、MyBatis-Plus、MySQL 和 Redis，视频处理依赖 yt-dlp 和 FFmpeg。

## 接口速览 | API Overview

| 功能 | 请求 | 说明 |
| --- | --- | --- |
| 视频解析 | `POST /api/youtube/resolve` | 提交 `query`，返回视频信息、画质和条目数 |
| 创建下载 | `POST /api/youtube/download` | 返回任务 ID，缓存命中时可直接返回 `FINISHED` |
| 任务查询 | `GET /api/youtube/jobs/{jobId}` | 轮询状态、进度及文件清单 |
| 取回文件 | `GET /api/youtube/jobs/{jobId}/file` | 返回文件内容，可用 `?index=0` 取第一条 |
| 确认保存 | `POST /api/youtube/jobs/{jobId}/saved` | 手机保存成功后确认用量 |
| 取消或删除 | `DELETE /api/youtube/jobs/{jobId}` | 取消排队中或运行中的任务，删除已结束的任务记录 |
| 额度与历史 | `GET /api/usage`、`GET /api/history?limit=20` | 查询当前身份的用量、重置时间和解析记录 |
| 账号 | `POST /api/auth/register`、`POST /api/auth/login`、`GET /api/auth/me` | 邮箱注册，邮箱或存量手机号登录 |
| CS2 比赛 | `GET /getmatch/{playerName}` | 例如 `/getmatch/donk`，支持的选手见 [PlayerEnum](src/main/java/com/main/entity/enums/PlayerEnum.java) |
| 选手主页与投票 | `GET /api/pros/{name}/faceit-url`、`POST /vote`、`GET /vote/stats` | 查询 FACEIT 主页、提交投票、查看排名 |
| 资讯热榜 | `GET /hotlist/paper`、`/hotlist/juejin`、`/hotlist/doubanea`、`/hotlist/36kr` | 澎湃新闻、掘金、豆瓣欧美剧、36 氪 |

## 下载与额度

小程序通过 `X-Visitor-Id` 标识游客，登录后同时发送 `X-Auth-Token`。配置了 `YOUTUBE_API_KEY` 时，访问 `/api/youtube/**` 还需发送 `X-Api-Key`，封面代理除外。下载相关 JSON 接口通过 `status` 表示业务结果，成功时读取 `data`，失败时读取 `info`。文件接口直接返回二进制内容。

### 微信身份校验与发布顺序

**所有下载任务都必须通过微信校验。** 后端通过微信 `code2Session` 校验本小程序的临时登录凭证。小程序游客也能使用，无需注册业务账号。只有 API Key、访客 ID 或业务登录令牌无法创建任务或下载文件。

| 后端环境变量 | 配置要求 |
| --- | --- |
| `WECHAT_APP_ID` | 与小程序 `project.config.json` 的 `appid` 一致 |
| `WECHAT_APP_SECRET` | 对应的 AppSecret，仅注入服务端运行环境，不放入前端、仓库或日志 |

1. 提审前确认审核版本连接的服务已支持微信校验和保存回执。小程序创建任务时必须收到 `saveToken`，连接旧服务会提示「未获取到下载凭证」。若生产环境计划在审核通过后更新，需提前为审核版本提供配套的后端服务。
2. 后端配置 AppID 和 AppSecret，确保服务可通过 HTTPS 访问 `api.weixin.qq.com`。反向代理应透传鉴权请求头，并禁止缓存任务及文件响应。
3. 审核通过后先更新生产后端，再发布小程序。旧版客户端将无法解析或下载，未绑定微信身份的任务需重新创建。缺少微信凭证或凭证无效通常返回 HTTP 403，服务端缺少微信配置或上游不可用返回 HTTP 503。

解析、创建任务、每次取件（包括分片）都需分别调用 `wx.login()`，把新取得的一次性 code 放在 `X-WX-Code` 请求头。后端将微信返回的 OpenID 与任务绑定，取件时核对身份，重启后仍有效。轮询和取消使用 `X-Save-Token`，无需反复登录。封面代理供图片组件直接访问，保存回执使用任务凭证补报。

### 保存确认流程

1. 向 `POST /api/youtube/download` 提交下载请求。例如，下载最高 720P 的 MP4 时发送以下 JSON。

   ```json
   {
     "url": "https://www.youtube.com/watch?v=<videoId>",
     "quality": 720,
     "container": "mp4"
   }
   ```

2. 保存响应中的 `data.jobId` 和 `data.saveToken`。**只有创建任务的响应会返回保存凭证**，轮询接口不会再次返回。状态为 `QUEUED` 或 `RUNNING` 时继续轮询，收到 `FINISHED` 后取件。若创建时已完成，可直接取件。
3. 取件请求同时发送新的 `X-WX-Code` 和创建时取得的 `X-Save-Token`。单文件和合并件使用 `/file`，逐个保存使用 `/file?index=i`，索引从 0 开始。首次取件后，同一任务不能切换两种方式。
4. 手机保存成功后，向 `POST /api/youtube/jobs/{jobId}/saved` 发送以下 JSON。逐个保存时将 `index` 替换为成功文件的索引，每个文件单独确认。

   ```json
   {
     "saveToken": "<创建任务时返回的 saveToken>",
     "index": null
   }
   ```

**服务端只在收到有效的保存成功回执后扣除额度。** 创建任务、命中缓存或取回文件均不扣费。保存失败和取消时无需发送回执。逐个保存只扣已确认条目的实际字节数，合并保存按合并文件大小计量。

小程序在相册保存或本地文件写入成功后上报。音频需要写入小程序本地目录并成功打开。网络异常时，小程序最多保留回执 24 小时，恢复网络或重新进入小程序后可补报。Redis 对同一任务的同一文件只计量一次。服务端依赖客户端回执，未收到回执时无法判断手机是否已保存。

**每日额度在北京时间 00:00 重置。** 查询、下载预检和保存确认统一使用 `Asia/Shanghai`。跨日补报按首次成功确认时的北京日期计入，无需修改 JVM、服务器或 MySQL 时区。

游客、普通账号和管理员每日基础额度分别为 100 MiB、3 GiB、30 GiB。普通账号可覆盖个人基础额度，登录账号还可追加额度。提交时会预检剩余额度，取件时会再次校验。通过 `GET /api/usage` 查看 `usedBytes`、`remainingBytes` 和 `resetAtMs`。

## 服务重启与任务恢复

后端启动时从本机下载目录取得任务 ID，再读取对应的 Redis 快照 `youtube:job:v1:{jobId}`。快照保存待执行的请求或已完成的文件清单，媒体文件保存在磁盘。Redis 暂时不可用时，服务每 30 秒重试恢复。

| 重启前的状态 | 启动后的行为 |
| --- | --- |
| `QUEUED`、`RUNNING` | 重新校验额度，使用原 ID、参数和目录排队。yt-dlp 在源站支持时复用 `.part` 文件 |
| `FINISHED` | 核对文件后恢复原 ID、保存凭证、取件方式和文件顺序。恢复本身不重复扣费 |
| `FAILED`、`CANCELED`、已删除 | 不重新执行 |
| 快照过期或产物缺失 | 跳过该任务，客户端需要重新提交 |

**部署时同时保留 Redis 数据和整个下载目录**，包括空的任务目录和 `_cache`。默认路径相对于服务工作目录。更换发布目录时，建议将 `youtube.output-dir` 指向固定的持久化路径。首次升级前仅存在于内存的任务无法恢复。手机端正在进行的文件传输仍可能中断，需要重新取件。

## 配置与验证

完整配置见 [application.properties](src/main/resources/application.properties)。本次下载改动无需新增 MySQL 表。上线前请核对上方微信身份校验配置。

| 配置项 | 默认值 | 用途 |
| --- | --- | --- |
| `youtube.output-dir` | `./downloads` | 任务目录和共享缓存的根路径 |
| `youtube.retention-hours` | `24` | 任务快照保留时间，完成时重新计算。磁盘每小时清理一次 |
| `youtube.max-concurrent` | `3` | 普通下载和恢复任务共用的并发上限 |
| `youtube.playlist-max-items` | `10` | 单次播放列表下载条目上限 |
| `youtube.cache-enabled` | `true` | 是否复用下载产物 |
| `youtube.cache-max-mb` | `20480` | 缓存容量上限，超限时优先清理较早的文件，可能早于快照过期 |

在项目根目录使用 JDK 23 和 Maven 执行测试。第二条命令需要在本机对应端口运行**独立测试 Redis**，测试会写入临时任务和用量数据。未指定端口时，回执与重启集成测试会跳过。

```powershell
mvn test
mvn "-Dtest.redis.port=6379" test
```

重启后可在日志中搜索 `下载任务恢复完成`，核对可取件和重新排队的数量。若某个任务未恢复，先检查 Redis 快照是否过期，再检查原任务目录和媒体文件是否仍存在。

## 📝 更新日志 | Changelog

### 2026-12-19

- 解析、创建任务及取件强制校验微信临时凭证，任务绑定微信身份。移除全局任务列表，查询及取消任务需提供任务凭证。
- 下载额度统一在保存成功后扣除，支持按文件计量、断网补报和重复确认去重。
- 新增 Redis 任务快照，服务重启后恢复已完成任务，未完成任务重新排队。
- 修复多视频合并失败时第一条文件从缓存清单中丢失的问题。

### 2026-12-14
- GB 级大文件保存链路加固（配合前端）：`/jobs/{id}/file` 新增 `offset`/`length` 字节切片参数——服务端截取指定区段并以 200 全量响应返回（wx.downloadFile 对 Range 头透传无保证，故由服务端切片）；`JobInfo` 新增 `fileSizes`（与 `fileNames` 按索引平行的逐文件字节数）。注：前端分块拼接方案经查证在微信平台不可行——本地用户文件与缓存文件共计上限 200MB，大文件只能以临时文件形态存在且临时文件不允许程序手动写入/拼接，该切片能力暂作保留的增量 API。
- 前端大文件保存体验（纯前端，无需部署）：保存超时 10min→30min（服务器出口 ~1MB/s 时 1.2GB 约 20 分钟）；保存期间 `wx.setKeepScreenOn(true)` 防自动锁屏断传（锁屏=切后台，微信数秒后挂起网络）；>400MB 画质下载前弹窗预估保存时长并提示保持前台；`interrupted` 类错误单独翻译为可操作提示。

### 2026-12-13
- 日志降噪：全局异常处理器对客户端断连（`AsyncRequestNotUsableException`/`ClientAbortException`，沿 cause 链识别）降级为一行 WARN 不打堆栈；`BusinessException`（任务不存在/参数错误/配额不足等客户端错误）同样改为一行 WARN——ERROR+完整堆栈只留给真正的服务器故障，Broken pipe 与死任务轮询刷屏不再淹没有效日志。
- 前端健壮性（纯前端）：resolve 请求超时 30s→60s 对齐后端 `resolve-timeout-seconds`（wx.request 真机封顶 60s），慢解析不再被前端提前判死；下载进度轮询新增失败退出机制——"任务不存在"（后端重启/任务过期，终态）立即停轮并重置界面，其余错误连续 5 次才判定失效，修复后端重启后前端卡死"下载中"并每秒刷爆后端日志的问题。

### 2026-12-11
- 账号体系回切邮箱注册，完全移除阿里云短信服务：注册/找回密码恢复 163 SMTP 邮件验证码（恢复 2026-11-11 `1ffb9e3` 实现，发件人"管油阿特"，验证码 5 分钟有效、60 秒重发限频，Redis `vc:reg:`/`vc:reset:`/`vc:rate:` 键不变）；pom 移除 `alibabacloud-dysmsapi20170525`、恢复 `spring-boot-starter-mail`，`SmsService` 删除。
- 登录双通道：`POST /api/auth/login` 接受 `account`（手机号或邮箱）——含 `@` 按邮箱查、匹配 `1[3-9]\d{9}` 按手机号查（存量手机账号继续可用），统一报"账号或密码错误"防枚举；Controller 宽容解析 `account`/`phone`/`email` 键，已发布旧版小程序的 `{phone, password}` 请求体照常登录。手机号账号不能自助重置密码（短信已下线），忘记密码需联系运营。
- users 表新增 email 列（唯一索引）、phone 放宽为可空，email/phone 互斥存一；visitors 与 parse_history 的 user_phone 列加宽至 VARCHAR(100)（语义扩展为"账号标识"，列名不变），访客绑定与解析历史记录改用 `User.accountKey()`（email 优先）。表结构变更脚本：[doc/sql/20261211-users-email.sql](doc/sql/20261211-users-email.sql)。
- 前端 auth-panel：注册/找回密码仅邮箱（验证码邮件），登录接受手机号或邮箱，昵称自动填充恢复邮箱前缀；mine 页账号展示 `email || phone`。
- **部署注意**：服务器需配置 `MAIL_USERNAME`/`MAIL_PASSWORD`（163 邮箱授权码而非登录密码）环境变量并先执行上述 SQL 迁移；`ALIBABA_CLOUD_ACCESS_KEY_*`、`SMS_*` 环境变量可清理。

### 2026-11-26
- 修复 GIF 任务产物取回失败（"产物文件不存在或已被清理"）：GIF 转码删除源 mp4 后 completedFiles 残留失效路径，缓存迁移（moveToCache）搬迁该不存在文件时异常中断——中断点恰在 gif 已迁入 _cache、filePath 尚未更新指向新位置之间，导致 /file 取件时路径失效。修复：转码成功后 completedFiles 内 mp4 路径同步替换为 gif；缓存迁移只收磁盘真实存在的文件，任何失效路径不再中断整体迁移（防御同类"产物被替换/删除"场景）。
- X/Twitter GIF 链接解析下载能力确认（无需改动）：X 的"GIF"实为静音循环 mp4（API 类型 animated_gif），yt-dlp 按普通视频处理，裸 /status/xxx 链接解析、下载、GIF 转码全链路可用。已知边界（yt-dlp 自身限制）：带 /video/N 索引后缀的 GIF 链接在 --no-playlist 下报 "Media #N is not a video"（索引分支类型校验写死 type=video），用户去掉索引后缀重新解析即可。

### 2026-11-24
- 访客与用户关联：visitors 表新增 user_phone 列，访客拦截器在记录访问时同步解析 X-Auth-Token，登录请求把该访客 uid 绑定到最近登录的手机号（异步线程内查库，不阻塞请求；游客请求不抹除既有绑定，NULL 即纯访客）。
- 解析历史记录操作者：parse_history 表新增 user_phone 列，resolve 入库时写入当前登录用户手机号（访客为 NULL），subject 字段保留不变，可按手机号过滤某用户全部解析记录。表结构变更脚本：[doc/sql/20261123-visitor-parse-history-phone.sql](doc/sql/20261123-visitor-parse-history-phone.sql)。

### 2026-11-19
- 修复下载视频微信无法分享（"不能分享这种格式视频"）：yt-dlp 默认格式排序偏好 hvc1/vp9，mp4 容器内实为 HEVC/VP9+Opus。格式选择器按画质分层——≤1080P 与"最佳画质"档走 avc1+m4a 优先链产出可分享的 h264+aac；>1080P 档维持最优编码（YouTube 4K 无 h264 流，用户自选画质换取不可分享）；全链保留无编码约束兜底，零 avc1 视频降级原编码不影响下载。

### 2026-11-17
- 评论功能软下架（小程序合规）：`GET /api/comments` 固定返回空列表（存量数据不再下发），`POST /api/comments` 抛 `BusinessException("评论功能已下架")` 供旧版客户端原样提示；comments 表与 CommentService 保留，随时可恢复。
- 播放列表配额预检：DownloadRequest 新增客户端可选上报的 estimateBytes（选中档位估算单文件大小）与 entryCount；submit 对多条目任务校验"估算总量（estimateBytes × min(entryCount, playlistMaxItems)）≤ 当日剩余配额"，超出即拒并提示改低画质，避免播放列表任务烧穿整日配额；旧客户端不传则跳过校验，完全兼容。
- 多视频保存方式开关：新版前端在解析到多视频/播放列表（entryCount>1）时显示"逐个保存 / 合并为一个"切换，逐个模式经 `/jobs/{id}/file?index=i` 循环存相册、合并模式取 `/file` 合并件；老版小程序走合并件路径零改动兼容。
- 小程序主动更新提示：app.js onLaunch 挂 wx.getUpdateManager 监听，新版下载完成弹"重启应用更新"模态框，确认 applyUpdate。
- 前端请求兜底文案"请求失败"改为"服务器正在维护"。
- **部署依赖更新**：YouTube 强推 n-challenge 后，yt-dlp 需要外部 JS 运行时解签，否则 formats 只剩 storyboard 并报 `Requested format is not available`——服务器须安装 deno 并置于服务进程 PATH（建议 `/usr/local/bin/deno`），必要时配 yt-dlp-ejs 求解器（pipx 全局：`PIPX_HOME=/opt/pipx PIPX_BIN_DIR=/usr/local/bin pipx install 'yt-dlp[default]'`）。

### 2026-11-16
- 短信验证码由 PNS（号码认证服务）改回 Dysmsapi（短信服务）：服务端自生成 6 位码经 SendSms 下发（`templateParam {"code":"..."}`），Redis 存 5 分钟本地核验（原 `vc:sms:` 键）；签名/模板/凭据配置不变，发送失败按错误码映射友好提示，网络类异常自动重试一次。
- 多视频/播放列表链接支持（双模交付）：resolve 对 `_type != video`（如 X 推文多视频）不再直接拒绝，取 entries[0] 映射展示、条目缺字段回退根节点，VideoInfo 新增 entryCount 告知总条数；下载侧 `--yes-playlist` 覆盖 `--no-playlist` 并按 `youtube.playlist-max-items`（默认 10，--playlist-end）封顶全下，多条目产物同时保留为独立文件 + ffmpeg concat 无损拼接（-c copy）单视频：`/jobs/{id}/file` 默认返回合并件（已发布小程序兼容零改动），`?index=i` 按序取单条（JobInfo.fileNames[]）；配额按全部条目实际总字节计费；缓存索引升级 files[]+merged 元数据（兼容旧格式），任一文件缺失整体回退重下；新版前端逐个下载保存到相册并显示"共N个视频"提示。
- 新增选手 FACEIT 主页查询接口 `GET /api/pros/{name}/faceit-url`：按展示名从注册表反查 uuid，拼接 `https://www.faceit.com/users/{uuid}` 返回，供前端点击职业哥标签跳转主页；`ProPlayerRegistry` 增加 name→uuid 反查。
- 修复 API Key 鉴权范围过宽：拦截器由全部 `/api/**` 收窄为 `/api/youtube/**`，解除对 /api/auth、/api/comments、/api/history、/api/usage、/api/pros 等非 youtube 接口的误拦。
- 投票接入敏感词过滤：`POST /vote` 复用评论同款 `SensitiveWordBs` 引擎（内置词库 + 自定义 banword.txt 链式合并、白名单豁免、60s 热更新），投票名字规范化后命中敏感词抛 `BusinessException("投票内容不宜发布")`，经全局异常处理器返回 error VO 供前端展示原因。

### 2026-11-15
- 下载产物缓存：相同链接+有效参数（画质选择器/容器/音频/GIF/内嵌项归一化后的 sha256）复用已下文件，产物迁入 downloads/_cache/{key}/ 共享目录、Redis 索引对齐保留期 TTL；命中返回即时 FINISHED 任务并仍按实际字节计当日配额，缓存文件过期或被手动清理后自动回退重新下载；定时清理扩展为 _cache 按龄期+总量上限（cache-max-mb，默认 20GB）清扫；youtube.cache-enabled 可整体关闭。
- 账号体系切换为手机号 + 阿里云号码认证（PNS）短信验证码：SendSmsVerifyCode 发码（`##code##` 由 PNS 生成）、CheckSmsVerifyCode 核验（PASS 通过），服务端不再自存验证码，Redis 仅保留 60s 重发限频；登录改为手机号+密码；users.email 列改名 phone（[升级脚本](doc/sql/20261115-users-phone.sql)，旧数据可弃）；登录令牌格式不变，已登录用户不受影响；移除 spring-mail 依赖与 163 SMTP 配置，AK/SK 经环境变量注入。（PNS 方案已于 11-16 切换为 Dysmsapi，见当日条目）
- 服务总开关 service.closed 管理员豁免：is_admin=1 的账号在通道关闭期间仍可解析/下载，/api/usage 对其返回 closed=false，前端用量卡按正常额度展示；token 过期或无效按普通用户处理仍被拦截。
- yt-dlp 命令行加固：新增 youtube.extractor-args / YTDLP_EXTRACTOR_ARGS 配置，向所有 yt-dlp 命令透传 --extractor-args（player_client、po_token 等风控调参无需改代码）；cookies 文件改为可读性校验并输出一次性日志（启用路径 / 文件不可读告警），便于排查 cookies 未生效问题。
- 格式选择器逐层兜底：默认 bv*+ba/b 扩为 bv*+ba/bv*/b；画质封顶档追加 bv*[height<=Q] 单流与无封顶最优兜底，修复部分视频或客户端不返回 muxed/audio-only 流时 "Requested format is not available" 的报错。

### 2026-11-12
- 新增解析历史入库：resolve 成功后按身份主体（登录 u:{userId} / 游客 v:{visitorUid}）写入 parse_history 表（标题、平台、缩略图、画质标签、估算大小、链接），同一视频重复解析覆盖旧记录、每主体保留最新 50 条；新增 GET /api/history 供前端"最近解析"跨设备读取。
- 配额扩展：管理员每日配额改为配置项 quota.admin-mb（默认 30GB）；users 表新增 extra_quota_mb 加用量字段，总额度 = 基础额度（管理员/个人覆盖/档位）+ 加用量，供运营与后续付费加量使用。
- 修复 RedisUtils.setex/expire 毫秒单位误用：验证码、限频、登录令牌、用量 key 此前按秒传值导致过早过期（验证码 300ms 即失效、令牌仅存活约 10 分钟），调用方统一改为毫秒。

### 2026-11-11
- 敏感词过滤改为接入 sensitive-word 库：DFA 匹配（大小写/全半角/繁简体/变形字符自动归一），内置 6 万余条系统词库与外部自定义词库链式合并，词库变更经重建初始化实现无缝热切换；自定义词库固定读取外部文件，不再随包内置。
- 评论支持一级回复：留言可指定父评论，列表返回嵌套结构，回复同样受敏感词与限流约束；发表评论改为需登录（X-Auth-Token），作者身份关联账号。
- 封面代理泛化为通用缩略图代理：按 URL 透传任意 extractor 封面，域名白名单 + HTTPS 强制 + 图片类型/大小校验，按 URL 摘要磁盘缓存；缩略图接口豁免 API Key（小程序 image 标签无法携带请求头）。解析结果新增平台标识（extractor_key）。
- 新增 X/Twitter 视频 GIF 转换：下载请求可携带 gif 标记，任务完成后经 FFmpeg 转码为循环 GIF（失败降级保留原视频）；文件接口按扩展名返回 image/gif。
- 下载提交时校验当日剩余额度，并以动态 --max-filesize 约束 yt-dlp。完成后按实际文件字节计费，失败与取消不计费。游客默认每天 100 MB，普通账号默认每天 3 GB，可单设个人额度。管理员每天固定 30 GB，优先于个人额度。/api/usage 返回当日用量。
- 新增 `users.is_admin` 字段，默认值为 0。设为 1 后，下一次用量查询及下载校验即使用管理员额度。当前仓库未包含该字段的独立迁移脚本，升级旧库时请先核对表结构。
- 新增账号体系：邮箱验证码注册/登录/忘记密码（163 SMTP 发信、Redis 存验证码与限频、BCrypt 密码散列、UUID 令牌 7 天有效可注销）；注册昵称走敏感词校验；用户表预留套餐档位与个人配额覆盖字段，为后续付费扩容留扩展位；发件人显示名"管油阿特"。
- 新增服务总开关 service.closed：开启后解析与下载通道关闭（接口提示"服务器流量已用完"），用量接口返回 closed 标志供前端展示，其余接口不受影响。
- 新增 youtube.proxy 配置：HTTP 代理同时作用于封面拉取（HttpClient）与 yt-dlp 解析/下载命令，供受限网络环境使用。

### 2026-11-10
- 新增 YouTube 视频解析下载服务，基于 yt-dlp 子进程实现：视频信息解析、封面代理、下载任务管理（进度轮询/取消/文件取回）、定时清理，面向微信小程序提供后端接口，接口需 API Key 鉴权，支持 cookies 应对风控。
- 新增下载服务相关配置组，外部工具路径、cookies、并发数、文件保留时长等支持环境变量覆盖。
- 新增访客标识追踪：客户端请求携带 X-Visitor-Id 头，后端异步记录访客（唯一标识、首末次访问时间、最近 IP、访问次数）入库，为评论等用户功能做铺垫。
- 新增评论留言接口：留言发表与最新列表查询，作者身份关联访客标识，含昵称兜底、头像白名单、内容长度上限与同用户发言限流；API Key 鉴权范围扩展至全部 /api/** 接口。
- 新增评论敏感词过滤：内置约 1.3 万条词库（含简繁体变体），命中返回"评论内容不宜发布"；支持通过环境变量指定外部词库文件，文件变更后每分钟自动热加载，词库缺失时放行不阻断。

### 2026-10-19
- 移除选手 BOROS（`PlayerEnum`、前端导航与对应数据表同步删除）。
- 新增对局职业哥识别：新增 `pro-players.json` 职业选手注册表（67 人，含被追踪的 13 人）与 `ProPlayerRegistry` 组件；解析 FACEIT history 阵容时按 `player_id` 识别同阵营/对方阵营的职业哥，比赛记录新增 `teammates`、`opponents` 字段，各选手表同步加列（仅对新增数据生效）。
- 新增投票接口 `POST /vote` 与 `GET /vote/stats`，配套 `pro_votes` 表按规范化名字（小写）聚合票数，供前端统计展示。
- 数据库全部表字符集/排序规则统一为 `utf8mb4` / `utf8mb4_general_ci`。

### 2026-04-07

- 将 FACEIT 职业哥比赛数据源切换为官方 `open.faceit.com/data/v4` API。
- 新增 `faceit.api.token` / `FACEIT_API_TOKEN` 配置支持，便于本地与服务器环境管理鉴权信息。
- 重写 FACEIT 比赛历史、比赛详情、队伍均分的解析逻辑，提升线上可用性与数据准确性。
- 优化定时任务的超时、重试、错误日志与失败降级处理，方便排查服务器部署问题。
- 补充 FACEIT 解析相关测试，降低后续接口变更带来的维护成本。

---

## 📢 免责声明 | Disclaimer

- 本项目仅供学习与研究使用。请仅下载和处理有权使用的内容。
- 服务会保存账号、访客和解析历史等记录，并按配置缓存媒体文件。部署时请妥善管理数据库、Redis 和下载目录的访问权限。
- 若数据源变动导致接口失效，请自行适配或提交 issue。
- 若涉及版权或合法性问题，请及时联系我们处理。

> This project is for **educational and research purposes only**. Use only content you have permission to process.
> The service stores account, visitor and parsing records and may cache media files.
> Please contact us if you have a copyright or removal request.
