# 更新日志

本文件记录 [mugsun-boot](https://github.com/mugsun/mugsun-boot) 的重要变更，格式参考
[Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)。

## [Unreleased]

### 新增

- 全局入站 XSS 防护（`mugsun.security.xss`，默认关闭，支持 CLEAN/ESCAPE/REJECT
  模式、路径跳过与 `@XssIgnore` 注解）
- 动态限流规则与触发日志（`/system/rate-limit`）：支持 GLOBAL/IP/USER/TENANT
  四维度与 Bucket4j+Redis 多实例计数，规则修改经 Redis Pub/Sub 集群实时同步
- 节假日与工作日日历（`/system/holiday`）：内置 2025/2026 法定节假日与调休补班，
  提供单日判定、区间工作日统计与顺延 N 个工作日接口，按年 JetCache 两级缓存
- 对象存储扩展至 7 类（新增腾讯云 COS、华为云 OBS、七牛云 Kodo 与 AWS S3/RustFS
  的 S3 兼容协议支持）；短信通道扩展至 6 家（新增华为云、七牛云、云片、天翼云）
- 后端提示语支持多语言：请求带 `Accept-Language: en` 返回英文，默认简体中文
  - 接入 mugsun-core 的 `mugsun-starter-i18n`，不用配置，业务代码不用改
  - 英文翻译在 `i18n/mugsun-boot_en.properties`，键就是代码里的中文原文
  - mugsun-boot-core 已配 1322 句，给用户看的句子按全量扫描核对过，都配了：
    整句固定的；带变量的（「已删除 3 个客户端」这类，约 190 处改成
    `I18n.get("…{0}…", 值)`）；放在返回数据里的（搜索联想的分类名、
    导入失败明细、连接和同步状态说明等，用 `I18n.translate`）
  - 开放授权的错误说明（`error_description`）跟着语言走
  - 流程里自动补的节点名（开始、结束、审批、通过等）跟着设计人的语言走
  - 英文里带数量的句子分单复数（Deleted 1 client / Deleted 3 clients），
    已改 48 句；写法见翻译文件开头的说明（`{0,choice,…}`）
  - 几句话连成一段（多条提醒、多条几何修复说明）用 `Sentences.join`：
    中文用分号连，英文每句以句号结尾、中间空一格
  - 可选模块的句子配在模块自己的 `i18n/mugsun-boot-<模块>_en.properties`，不装就不带：
    ai 416 句、track 256 句、gis 147 句；四个模块一共配了 2141 句
  - gis 模块也按全量扫描核对过，都配了：带变量的（几何校验和修复说明等）；
    放在返回数据里的（底图名称、底图连通测试的结果、分析结果和导入要素的
    默认名字、示例目录的标题和说明）。示例数据本身（地名、样例名）不翻译
  - track 模块也按全量扫描核对过，都配了：带变量的（上报被拒收的提示等）；
    放在返回数据里的（接入自检的原因说明和修复建议、「问数据」的回答和提醒）
  - 接入自检里「最近一次被拒收的原话」存的是原句和数字，谁来看按谁的语言拼
    （新增 `StoredSentence`），不跟着上报方浏览器的语言走；以前存的记录不用迁移
  - 「问数据」没配大模型时靠关键词理解问题，现在英文问法也认
    （overview of the last 7 days、funnel: view,submit,done 等）
  - ai 模块管理页面上的句子也配了：带变量的（「已删除 3 个应用」、重名提示、
    渠道发送结果、问数查询检查的提示等，约 70 处改成 `I18n.get`）；
    放在返回数据里的（连接测试、MCP 调试、知识库命中测试的结果说明）
  - 聊天流式返回里的提示跟着提问人的语言走：回答失败、断线续传的几种情况；
    默认的会话标题「新对话」也是
  - 知识库资料的失败原因存的是原句，谁来看按谁的语言拼；以前存的记录不用迁移
  - 渠道发送结果里的平台名（企业微信、钉钉、飞书）一起翻译
  - 还没配的：ai 模块里流程执行和审批预审的提示、问数的示例问题、复制出来的名字；
    导出表格的表头和文件名。没配的照旧返回中文
  - 不翻译的：写进日志和库里的记录、定时任务的执行结果、短信邮件和告警通知的正文、
    生成代码的模板、初始化数据（菜单名、角色名）、启动时的配置检查
  - 译文用词跟管理台英文界面一致（Approval Center、Started by Me、Bind、Flow、Stop 等）
  - 应用要改某句译文，在自己的 `i18n/messages_en.properties` 写同一个键
  - 过滤器、拦截器里自己写的响应也跟着语言走，共 8 处（新增 `DirectResponse`）
  - 开放接口返回的提示跟着语言走，留痕日志仍记中文
  - 前端不用改：mugsun-pc 每个请求已经带着当前界面语言
  - 各模块的 `*I18nBundleTest`：翻译文件里的原文必须还在本模块代码里，改了提示语忘改翻译会失败
  - 全套镜像里的 mugsun-core 钉到 a7456a7（占位里的数字不再自动加千分位）

- AI 模块接入 Spring AI：业务代码注入 `ChatClient.Builder` 就能调模型
  - 调的是「大模型配置」里配好的模型，按租户取，不用另外配地址和密钥
  - 不指定模型用租户的默认对话模型；`options` 里写模型名称可以指定
  - 支持工具调用（`@Tool`）、结构化结果、流式、图片附件；向量用
    `EmbeddingModel`；思考过程和用量从返回结果里取
  - 请求和平台自己的对话走同一个出站客户端，模型地址照样过出站校验
  - 流式里工具在别的线程执行：租户带过去了，登录身份没带，
    要用操作人时用 `toolContext` 传
  - 只有一项配置 `mugsun.ai.spring-ai.timeout`（默认 5 分钟），不配也能用；
    `spring.ai.*` 不起作用
  - 只放行四个基础包（2.0.3）：`spring-ai-model`、`spring-ai-client-chat`
    和它们依赖的 `spring-ai-commons`、`spring-ai-template-st`。其余
    Spring AI 包和 MCP SDK 仍由 enforcer 规则拦下，内置 MCP Server 仍然下线
  - 随之新增的第三方包：ST4、antlr-runtime、antlr4-runtime、jtokkit、
    ethlo 的 itu、networknt 的 json-schema-validator、
    victools 的 jsonschema-generator 和它的两个模块包
  - 接口文档的注解包 `swagger-annotations-jakarta` 仍跟着 springdoc 的版本：
    Spring AI 两个包都声明了一个旧版本，两处都排除了
  - `NoSpringAiGuardTest` 改名 `SpringAiSurfaceGuardTest`，改为核对放行清单；
    `scripts/check-banned-dependencies.sh` 加了放行包和被拦包的探针
  - 用法和注意事项见 `docs/Spring-AI接入.md`

- 埋点新增「访问路径」分析：`GET /system/track/journey`
  - 选一个页面当起点，看这些会话下一步去了哪些页面、有多少到这里就没有下一步；
    再选一个去向当下一步接着看，最多 5 步
  - 按会话算，不按人算；页面用路由模板，没有就用原始路径；
    连着重复的同一个页面（刷新）只算一次
  - 步骤之间要紧挨着，这和漏斗不一样（漏斗允许中间穿插别的事件）
  - 每次会话只从起点页面第一次出现的地方往后看，在每一步只算一次，所以：
    列出来的各去向 + 没有下一步的 + 排不进列表的 = 最后一步的会话数；
    把某个去向选成下一步，这一步的会话数就是刚才那一项的数
  - 参数：`steps` 是页面地址的 JSON 数组，不传就列出可以当起点的页面；
    `start=entry` 只看从入口页开始的；`days` 1 到 30，默认 7；
    `limit` 默认 10，最多 50
  - 权限 `sys:track-journey:list`，菜单「访问路径」排在留存分析后面；
    已有数据概览权限的角色自动带上。三套库的基线都加了这一段，改完重建库
  - 租户隔离和漏斗是同一套做法；直接查事件明细，没有加表和索引

- 埋点的页面排行新增「入口页」和「退出页」：`GET /system/track/pages?type=`
  - `type=entry` 入口页：从这个页面进来的会话数 `sessions`、
    其中只看了这一页就走的 `bounces`、跳出率 `bounceRate`
  - `type=exit` 退出页：在这个页面结束的会话数 `sessions`、
    这个页面被浏览的次数 `pv`、退出率 `exitRate`（分母是浏览次数）
  - 不传 `type` 或传 `top` 和以前一样，返回访问最多的页面，字段没变
  - 按会话算：每次会话的页面浏览按发生时间排，
    第一个是入口页，最后一个是退出页；没有页面地址的浏览不算
  - 两个比率是 0 到 1 的小数，保留 4 位；只看了一页的会话算跳出，
    刷新算两次浏览，不算跳出
  - 入口页、退出页的 `days` 是 1 到 30，默认 7；`limit` 默认 10
  - 权限还是数据概览的那一个，没有加菜单、表和索引

- AiFlow foreach/parallel 控制节点（P0 契约落地）
  - `foreach`：数组串行迭代；maxIterations 20/100；timeout 120s/300s
  - 截断成功+truncated；禁嵌套；body 步硬顶 50；AI_* 错误码
  - `parallel`：waitAll；分支失败 continue→success+partial
  - 可观测 iterations/branches；body 合成 node_id 落 ai_app_node_run
  - lab 种子：数组迭代/两路并行/迭代预审（seed-fronttest）
  - 文档 `docs/ai-flow-foreach-parallel.md`；pc palette 另刀


- AI×审批流：warm-flow 内嵌 AI 节点（P0）
  - 设计器 type=`ai` → BETWEEN + create 监听 `AiApprovalNodeListener`
  - 绑定已发布 AiApp（workflow|chatflow）；变量写回 ai_summary/pass/reason
  - 硬禁 db/http/mcp/code/**notice**（及 notify/notification/channel/webhook 同义）
  - 失败码 AI_*；onFailure=rejectLast|stay|transfer
  - history 可选 `aiTrace`；lab 种子 `ai-preaudit`（随 seed-fronttest）
  - **安全收紧（相对初版契约）**
  - 强制 `inputMap`（空/缺省=无输入，不再浅拷贝全量流程变量）
  - `outputMap` 目标键仅 `ai_summary|ai_pass|ai_reason|ai_run_id` 或 `ai_ext_*`
  - `timeoutMs` 硬顶 ≤300000；`app.tenantId` 空 fail-closed
  - 工作线程 `TenantContext.execute(instance.tenantId)`
  - `AiAppRun.tenantId` 显式写实例租户
  - `inputSummary` 对 password/token/secret/authorization 等键脱敏

- 埋点空间行为分析 `GET /system/track/spatial`（P0）
  - 权限 `sys:track-spatial:list`（V20）；默认 mode=agg
  - agg 格心 round+count；points 带跳转 id；不回 IP/geo_acc
  - days 上限 30（与漏斗对齐）；硬顶 cells≤5000/points≤2000；限流键 `mugsun:track:rls:{userId}`
  - 旧 `/system/track/geo` 不动；实验室 geo 种子随 fronttest 开关

- 知识库资料 Tika 解析：PDF/DOCX/PPTX 抽正文进既有分段
  - multipart `POST /system/ai/knowledge/asset/upload-file`（20MB 可配）
  - JSON upload 的 fileUrl 改下载字节后走 Tika，禁当 UTF-8 整串读
  - 解析失败留 `vectorStatus=failed`+`failReason`，不写假分段
  - 依赖 `tika-parsers-standard-package`（排除 OCR）；AI 模块约 +30MB
  - multipart 白名单追加本口；权限仍 `ai:kb-asset:upload`

### 变更

- 依赖的 mugsun-core 改用 Maven Central 上的发布版 `0.3.0`，不用再先装 core
  - 拉下代码直接 `./mvnw package` 就能构建，说明文档里去掉了「先装 core」那一步
  - 全套镜像（`docker/full/boot.Dockerfile`）不再从源码构建 core，构建更快
  - 根目录 `Dockerfile` 不再要求旁边放着 mugsun-core；构建上下文仍是上一级目录，
    mugsun-pc 的 `docker/compose.pc.yml` 照旧能用
- 分布式锁改用 mugsun-core 的 `mugsun-starter-lock`，不再各处手写
  - 换掉 6 处：租户配额、通知重试、日志清理、文件待清理、流程发起、埋点调度
  - Redis 里的键名不变（`mugsun.lock.key-prefix` 默认 `mugsun:`），可以滚动升级
  - 锁在执行期间自动续期，不再有「跑得比锁的有效期长，锁先过期」的情况
  - 进程崩溃后锁在 30 秒内放开，原来要等 10 秒到 10 分钟不等
  - 开发态连不上 Redis 时锁也降级成单机锁：发起流程、给租户建账号不再报错
  - 埋点 UV 回填任务保留自己的锁：它每处理完一段都要当场确认锁还在
  - 常量 `RETRY_LOCK_KEY`、`CLEAN_LOCK_KEY` 改名 `*_LOCK_NAME`，值去掉 `mugsun:`
  - `TrackConstants.LOCK_*` 的值同样去掉 `mugsun:`，现在是锁名不是完整的键
  - 删除常量 `RETRY_LOCK_SECONDS`、`CLEAN_LOCK_SECONDS`、`JOB_LOCK_SECONDS`
  - 新增常量 `NotifyConstants.RETRY_ROUND_BUDGET_MS`：通知重试一轮最多跑 100 秒
- 手机端「我是谁」分成单独的一个类，微服务版据此把登录拆成单独的服务
  - 新增 `AppUserReader`：读当前用户的编号、账号、显示名，只查用户表
  - `/app/auth/me` 和手机端首页都改成用它，`AppHomeService` 不再直接查用户表
  - 接口地址、权限、返回内容都没有变，登录校验没有动
- 手机端公告和全局搜索找公告各分出一层，微服务版据此把工作台拆成单独的服务
  - 新增 `NoticeReadService`：按「谁在看」读公告，不读登录态
  - 手机端公告的接口从 `AppInboxController` 分到 `AppNoticeController`
  - 新增接口 `AppNoticeReader`、`NoticeTitleFinder`：首页和全局搜索只认接口
  - `AppNoticeSupport` 并进 `NoticeReadService`，少一处跨模块直接查表
  - 接口地址、权限、返回内容都没有变
- 手机端首页取待办分出一层接口，微服务版据此把审批流拆成单独的服务
  - 新增接口 `AppTodoReader`：首页只认接口，`AppTodoService` 实现它
  - `FlowService` 新增 `todoOf`：按用户编号取待办，「我的待办」改为调它
  - 接口地址、权限、返回内容都没有变
- 短信、改头像、反馈附件各分出一层，微服务版据此把文件和短信拆成单独的服务
  - 新增接口 `SmsGateway`：登录、双因子、短信通知只认接口，`SmsService` 实现它
  - 改头像的绑定从 `AvatarUploadService` 分到 `AvatarBinder`，只读写数据库
  - 读反馈附件的接口从 `FeedbackController` 分到 `FeedbackAttachmentController`
  - 接口地址、权限、返回内容都没有变
- README 中英文重写，源码目录里的六份说明一并重写
  - 首屏给出 Docker 试用命令和截图，补功能表、模块图和限制说明
  - 迁移脚本清单补全 V13、V14、V15、V19，按版本号排序
  - 修正 `db/migration/dm` 说明里失效的链接
- full compose 钉升 mugsun-pc 构建 tip（零配置收口）
  - `4d6d018…` → `8b123c5db7b75fa48c1c2f2d5f2736d911278df1`
  - 含 npm @mugsun/track-web；仍勿用 additional_contexts.track
  - 不改 GHCR 默认镜像与 secrets 生成

- ICON_CLICK 每题 seed-warped 网格形变，提示条同 seed（#77）
  - 公开库 PNG 经确定性位移后再贴画布，模板匹配更难
  - `mugsun.captcha.click.seed-warp-strength` 默认 0.14；0=关；钳 [0,0.35]
  - 不做 R7-1 高对比渐变/杂波；ICON_CLICK 仍辅助、勿单独启用
  - `IconTemplateSolverTest` 约 0–1/200 full；门禁仍 ≤20%

### 修复

- 短信登录：请求里没有验证码时，校验直接不通过
  - `SmsService.verifyCode` 先判断手机号和验证码不为空，再查库
- 修照着文档打包却打不出来、或者打出来的包不对的四处问题
  - 只打一部分模块（`-Pbasic,'!full'` 和三个 `*-only`）编译报错：
    装配模块里有测试用到了埋点模块的类。这四种装配现在只管打包，
    不再编译装配模块自己的测试（它们按全量装配写，只在 `full` 下跑）
  - 只加国产库驱动（`-Pkingbase`、`-Pdameng`）时 gis、track、ai 被悄悄去掉，
    从干净目录打还会编译报错。现在驱动是追加在所选装配上的，默认全量
  - 不 `clean` 重新打包拿到旧包：只改了别的模块、或只换了 Profile 时，
    `mugsun-boot.jar` 不会重打。现在每次都重打，不用先 `clean`
  - 全新环境里 `package -Dmaven.test.skip=true` 报
    「找不到 mugsun-boot-core:tests」。现在这样打包也能过
  - 升级：以前只写 `-Pbasic` 或 `-Pgis-only`、不写 `'!full'` 也能得到精简包；
    现在要按 README 写上 `'!full'`，不写打出来的是全量
- 修一键全栈重启顺序不对时管理台一直 502、停止时后端被强杀
  - 全部停掉后管理台先起来时，`boot` 这个名字被交给宿主机 DNS 去查；
    Nginx 只在启动时查一次，之后的请求一直发到查到的地址，重启管理台才恢复
  - 管理台、后端、数据库、Redis 改用固定地址互连（.10、.12、.13、.14），
    demo 叠加文件同步；默认网段不变
  - 四个常驻容器写明 `stop_grace_period`（60s、40s、30s、10s）；
    Docker 默认只等 1 秒的环境里，停止时后端退出码 137
  - 新增 `MUGSUN_NET_PREFIX` 换网段（写前三段，默认 `172.30.88`）
  - `compose-full-smoke.sh` 加三项：地址固定、停止时没被强杀、
    全部停掉后乱序重启能自己恢复
  - 升级：原地 `up -d` 即可，数据和密钥不变。用 `MUGSUN_COMPOSE_SUBNET`、
    `MUGSUN_PC_IP` 改过网段的，要再把 `MUGSUN_NET_PREFIX` 设成同一网段，
    不设时 `up` 直接报错 `no configured subnet contains IP address`

- 修 demo 叠加文件在没有旧镜像的机器上起不来
  - `demo-accounts` 用的 `mugsun-full-postgres:local`，数据库改用 GHCR
    镜像以后已经没有地方构建，只有留着旧镜像的机器不报错
  - 改成和 postgres 服务同一个镜像，跟随 `MUGSUN_PG_IMAGE`

- 修 JetCache 远程缓存写得进、读不出（no decoder for identity number）
  - 2.7.9 默认解码表没登记 Fastjson2；改用不带编号的 JSON 编解码
  - 多实例缓存失效广播恢复可解；不再按编号落到 JDK 反序列化
  - 测试 `JetCacheJsonCodecConfigTest`，`ParamCacheSyncApiTest` 加断言

- 修 tika-parsers 污染 x-file-storage 探测致埋点上传 500
  - ContentTypeDetect 固定 MimeTypes，不加载 parsers Detector SPI
  - 知识库 AutoDetectParser 抽文不变；Track gzip 落储不再 ArchiveException

- 修 TrackAskApiTest 子类 @Import 另起上下文撞 warm-flow（CI loginAdmin 500）
  - 可控 LLM 网关改挂 AbstractIntegrationTest 共享 @Import
  - 与 MultipartResolverRecorder 同 key，避免 Redis 被销毁污染

- GIS 包极点面 area/buffer/距离/入库不再误拒或静默丢极冠（#63）
  - 沿环累计经度 ≈ ±360° 判包极点（对齐 GeographicLib PolygonArea）
  - 面积直接 PolygonArea；缓冲/距离用极点原点 AEQD，结果按 RFC 7946 极地切口写出
  - 绕极环入库改写为 ±180 接极点；PostGIS 图层缓冲对极冠回落 Java，不再 skip

- 2026-12-14 逻辑审查清仓（单体批）：细节见审查文档回写
  - 登录双因子收口到账密/短信/社交三条通道；社交自动开户只认注册闸门；
    短信登录带租户时按 tenant+phone 定位；生产初始口令空串与 123456 拒绝启动
  - 缓存管理只放行 mugsun: 普通业务键（登录令牌与 OAuth 令牌键列/看/删全禁）；
    短信/代码生成/任务服务口令改 SM4 密文落库并登记换密钥工具（列宽 512）
  - 审批签收改同事务删插 + 任务行锁；通过/退回按任务加分布式锁；
    候选人只收启用账号且按发起人租户收口；节点变量覆盖只认显式 WRITE；
    请假单号查重按租户、终态可重提
  - AI：配额闸落到模型客户端入口（对话/工作流/生成/织入全覆盖）并记金额 consumed；
    并行分支失败整运行失败；http 节点只放 GET；应用保存不认编排与分享字段；
    停用应用/问数/MCP 不运行；知识库删除级联资料分段；问数表配置补 tenant_id；
    向量库连接串 userinfo 拆进账号与加密口令；模型默认标记只走设默认接口；
    代码生成 javaType 白名单（保存校验 + 渲染回落 String）
  - 短信：华为云补通道地址与发送方、七牛/云片/天翼补模板变量名（sys_sms 新三列）；
    对象存储华为 OBS/腾讯 COS 按端点地域走虚拟主机风格并预建带 region 客户端
  - GIS：要素对账只对当前租户；gcjLon/gcjLat 入站转 WGS84；停用图层/场景读路径拒绝；
    副本行数对不上正文时空间查询回落正文计算；KML 按 Placemark 取名与几何类型、
    GPX 按 trkseg 分段、WKT 跳块进响应警告
  - 埋点：5m 时间轴按 UTC 取纪元 + 总览会话数按桶去重；消费落库改单事务四写
    + track_event_dedup 跨接收窗去重；队列满释放幂等键回 503；token 与应用租户
    不一致整批拒收；响应体对象键按事件接收月；错误单计数按成员集去重；
    分区维护锁故障跳过、DETACH/DROP 同事务并扫孤儿表；回放删不干净不标删
  - 租户套餐：停用/空菜单套餐请求期拒绝（不再当不限）；租户数据源列表收紧到
    平台超管；在线表单编辑不认 tenant_id/is_deleted/审计列且更新带租户范围
  - 其余：限流安全类规则 Redis 故障拒绝；客户端列表补 sys:client:list 权限；
    公告接收范围只给管理人员；清空字段写空串落库；邮件 465 走 SSL/587 STARTTLS；
    审计补列逐列判断；审计与登录日志的 IP 走可信代理解析；App 验证码绑定 IP+UA；
    OAuth 客户端查看全部时拒建；反馈删除只删独占附件且先删存储对象；
    动态限流/节假日启动建表删除（只留基线一份定义，达梦补唯一索引）

- 0.4.0 前冻结两个 core starter（规划第 9 项）：根 pom enforcer 新增
  freeze-starter-xss-holidays 执行，构建期拦下 mugsun-starter-xss 与
  mugsun-starter-holidays 的直接/传递引入；探针脚本补两例负向验证

- XSS 跳过 /inner 核定补测试证据（规划第 7 项）：开关打开时内部接口整段原样透传，
  默认关闭且默认跳过清单含 /inner/** 不变

- 权限快照未加载态不再放行（规划第 6 项）：接口权限与数据权限索引新增「已加载」标记，
  加载完成前守卫拒绝已登录请求、数据引擎注入 1 = 0；加载器没取到快照时不再用空清单覆盖

- 审计日志满载不再丢弃（规划第 5 项）：未登录审计排队满时改由调用线程同步落库兜底，
  业务不失败；同步落库也失败才计数告警。进程在落库前崩溃的瞬间条目仍可能丢失，为内存队列硬边界

- 2026-12-14 逻辑审查清仓（单体批·第二轮）：细节见审查文档回写
  - GIS：瓦片跨界要素三副本裁剪 + URL 版本参数破缓存；视野/半径/最近邻经度
    归一（190 与 -170 同地）；图层目录列表不再截断 200；质心改椭球面 AEQD；
    谷歌地理编码带中心 bounds 偏置；极地缓冲弃等纬极冠改真实边界切口；
    MVT 缓存加 private；谷歌/百度检索维持现状（百度瓦片编号待真实 AK 实测）
  - 埋点：漏斗与路径定序改服务端接收时序 (received_at,id)，ts 不再参与定序
    （离线补发同批仍保持因果）；会话时长超 INT 上限饱和不整批失败；
    存储配额与回放体积记账的 Redis 故障改 503 故障关闭，分钟窗限流维持放行
  - 安全与健壮性：操作日志清理按锚点 ID 收敛删除、全量验签游标分批不整表载入；
    XSS 单一开关收口（误配 mugsun.xss 启动告警）且 multipart 文本字段纳入扫描；
    七牛对象存储按端点地域签名（不再 us-east-1 探测）；AI 数据源/向量库 JDBC
    连接串与租户数据源同一校验；知识库抽文含 DOCTYPE 的文档直接拒解析；
    CSV 导出防公式注入；圈选令牌只拼 http(s) 地址；超管全租户会话落默认租户
  - 审批与 AI：引擎动作（通过/退回/撤回/作废）补事务边界；AI 预审 ai_pass=false
    按失败策略处置不再静默放行；单号生成末值缺失不再空指针

### 新增

- 埋点问数据 `POST /system/track/ask`（自然语言只读查自家埋点）
  - 入口权 `sys:track-ask:list`（V19）；意图二次校验分析读权
  - 跨租户同「应用不存在」；unsupported 仍 200 引导换问
  - 数字只编排 TrackAnalysis/Funnel/Retention；LLM 仅抽意图
  - 失败降级规则解析，禁止半截编造数
  - `replays`≤5 有错优先；无回放权 → replayDenied；带 appKey
  - demo 只读白名单放行本 POST；`TrackAskApiTest` 覆盖鉴权/租户

- 埋点错误问题单 API `/system/track/error-issues`（指纹聚合工作流）
  - T5 `track_error_issue`：状态 OPEN/ASSIGNED/RESOLVED，指派/解决/复发
  - 摄入 `$error` 按 appKey+fingerprint upsert；RESOLVED 再来 →
    regressed + reopen 并清 resolvedAt
  - 列表可筛 release/status/assignee/regressedOnly；筛 release 时带
    releaseFlag（NEW/REGRESSED/ONGOING）
  - 读权复用 `sys:track-error:list`；写权 `sys:track-error-issue:edit`（V18）
  - 安全硬拦：page/detail 要 list；assign/resolve/reopen 要 edit；按租户+appKey
    校验 id（禁仅凭 id）

- GIS `gis_feature.wraps_antimeridian` 生成列与部分 GiST（#76）
  - 判定同 #73：平面包络宽于 180° 且 `ST_ShiftLongitude` 后 ≤180°
    （IMMUTABLE → `GENERATED ALWAYS AS STORED`，免应用侧维护）
  - V16 加列（无 PostGIS / 无表跳过）；V17 `CREATE INDEX CONCURRENTLY`
    `idx_gis_feature_wrap`（会话级 Flyway 锁，同埋点 T4）
  - 查询跨 180° 支走 `ST_ShiftLongitude(geom) &&` + wraps；
    非跨支 `NOT wraps_antimeridian`；Java 回落不变

- AI 聊天 `POST /system/ai/chat/regenerate`（#71）
  - 复用上一条用户提问，不重复落库；原地覆盖助手消息
  - 第一版仅允许本人会话内最后一条助手回复；SSE 与 stream 同形
  - 鉴权权限同 stream（`ai:assistant:chat`）；会话归属校验同现有 chat

### 安全

- 入口统一默认登录 + 显式公开白名单 + 守门测（#93）
  - LoginAuthInterceptor：UrlPathHelper 归一后 checkLogin；白名单集中 LoginPublicPaths
  - 覆盖登录/验证码/头像 raw/actuator health·info/open/v1/track/file/oauth2 等现网公开口
  - LoginEntryGuardApiTest 枚举 HandlerMapping，匿名非 401/403 且不在白名单即失败
  - 仅拦 HandlerMethod；未映射仍 404；/file 仍走 LocalFileAccessFilter
  - MonitorApiTest 慢接口探针改带 adminToken（测源不进公开白名单）

- ActuatorAuthFilter 按 UrlPathHelper 归一后再鉴权（#94）
  - 查找路径解码、去分号、剥 context-path，并跟随容器 servletPath
  - 段感知匹配 /actuator；health/info 仍公开；防路径变体漏拦

- TraceIdFilter 客户端 X-Trace-Id 白名单（#98）
  - 仅接受 `[A-Za-z0-9-]{1,64}`；换行/控制字符/非 ASCII/超长丢弃重生
  - 防任意字符写入 MDC 与响应头造成日志注入；合法 id 仍原样沿用

- 删除旁路口 `POST /auth/sms/send`（原 SmsController）
  - 该口无 CaptchaGate / IP burst / 日时配额，可绕过验证码发短信
  - 正规发送口仍为 `POST /auth/sms-code`（完整闸）；OpenAPI 随控制器删除
  - 单测断言无 captcha 调旧口得 404；demo 写端点清单同步去掉该映射

- CSP 违规报告收集端 `POST /csp-report`（经 Nginx 即 `/api/csp-report`）
  - 仅 demo 装配；匿名可报；consumes 两种类型；错类型回 415（非 500）
  - URL 去 query/fragment；blocked/source 只留 origin；路径令牌段脱敏；不入库，单独滚动日志
  - 按 IP 限流（默认 30/分钟，`MUGSUN_DEMO_CSP_PER_IP_PER_MINUTE`）；超限 429，超大 body 413
  - demo 叠加 `docker-compose.demo.yml`：CSP enforce + `report-uri=/api/csp-report`

- 旋转验证码可配置挖孔偏移 `mugsun.captcha.rotate.hole-offset-px`（#72）
  - 同图挖圆、不透明孔、piece 独立伪装与边缘羽化（已在 main）上叠加
  - 孔相对取圆中心随机偏移（默认 0 关闭）；对抗测双攻击
  - 目标命中率仍 <20%（KNOWN GAP）；双攻击守卫 ≤70%、n=200，避免偶发红

- gitleaks：#80 测试假值 `shareToken` 触发 generic-api-key
  - 用例改为 `share-demo-token-001`；历史假值按文件+规则+精确值 allowlist
- 访问日志改记路由模板，去掉路径启发式脱敏（#80）
  - `uri=` 取 `HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE`
    （如 `/share/{token}`），不再写原始路径
  - 无匹配（404/静态等）记 `(unmatched)`，不回退 RequestURI
  - 删除 `redactPath` 与令牌段启发式

- 初始口令不再长期复用 `MUGSUN_INIT_PASSWORD`（#81）
  - 重置/新建租户管理员/导入默认口令改为各自随机一次性口令
  - 首次登录强制改密；改密前仅允许改密/登出/身份相关接口
  - `MUGSUN_INIT_PASSWORD` 仍只用于平台种子 admin 与 init show
  - 建租户/建用户/重置响应返回 `initialPassword`（勿落日志明文）
  - 编辑用户忽略 `mustChangePassword`，防客户端清强制改密标记
  - `ApiParamMask` 同步遮罩 `initialPassword` 等一次性口令字段

### 变更

- 访问日志 AsyncAppender 队列满不再无限阻塞请求（#79）
  - 自定义 AccessLogAsyncAppender：offer 等待默认 50ms，超时丢弃并计数
  - 丢弃限频 WARN（默认每分钟最多一条，带累计丢弃数）
  - Micrometer：`mugsun.demo.access_log.dropped`
  - 可配 offer-timeout-ms / drop-warn-interval-ms
  - 极端流量优先不堵请求，可能丢少量访问日志

- #79 合后跟：注释钉 logback 1.5.x `blockingQueue` 反射契约
  - 升级改字段名则 AccessLogAsyncAppender refuse to start
  - logback-spring.xml 文件头补极端流量可丢 tradeoff
  - AccessLogDropMetrics 注册单测（SimpleMeterRegistry）

- 系统参数缓存改两级并广播本地失效（#90）
  - ParamService `@Cached`：LOCAL → BOTH + syncLocal=true
  - `jetcache.remote.default.broadcastChannel: mugsun`
    （空 channel 时 JetCache 静默不装广播）
  - 写/删仍 `@CacheInvalidate`；多机关模块不再等本地 1h

- #103 合后跟：JetCache EPP / compose / 注释约定（#70 后）
  - 空白口令归一；LabSeed 跳过合成日志 WARN→debug
  - 显式 `jetcache.remote.default.uri` 旁路仍回解析核对（P2）
  - port/db 可选注释；覆盖 `remote.default` 须同级保留 type
  - full compose 去掉 `additional_contexts.track`（pc tip 已 npm track-web）

- 一键全栈默认钉新版 mugsun-pc / mugsun-track tip（合集截图对齐行为验证码）
  - pc → `4d6d018f09c9687047c3805bb534d151a5f8a4ef`（#19 行为验证码、去数字码、CSP #63）
  - track → `78a008c26737a832e594eca2e958e7d17dfb215d`（happy-dom 安全升级）
  - 登录页为 CaptchaDialog 行为验证弹层，不再是旧图形数字码
  - boot prod：`mugsun.captcha.enabled=true`，五种 default-types 随机；无 IMAGE

- 数据库默认拉取 GHCR 多架构 PostGIS+pgvector 镜像
  - 镜像 `ghcr.io/mugsun/postgis-pgvector:16-3.4`（linux/amd64 + arm64）
  - compose 不再要求本机构建或设置 `MUGSUN_PG_*`
  - 可用 `MUGSUN_PG_IMAGE=...@sha256:...` 钉 digest；改 Dockerfile 仍可本地 build
- Actions 可发布多架构 PostGIS+pgvector 至 GHCR
  - workflow `publish-postgis-pgvector`：buildx amd64+arm64 推
    `ghcr.io/mugsun/postgis-pgvector:16-3.4`（另打 `:16`，不打 latest）
  - 触发：`workflow_dispatch`；main 上改 postgres/compose/本 workflow 也可
  - `docker/postgres/Dockerfile` 两 base 钉 `@sha256`：amd64 官方
    `postgis/postgis:16-3.4`；arm64 用 `imresamu/postgis:16-3.4`（官方仅
    amd64）。更新：`docker buildx imagetools inspect <image:tag>`，官方取
    Digest，imresamu 取 Manifests 中 `linux/arm64` 的 Digest，改 FROM 后
    本地 `docker compose build postgres`

- 仓库根目录新增 Maven Wrapper（`./mvnw` / `mvnw.cmd`，Maven 3.9.16）
  - README 构建与 `spring-boot:run` 示例改为 `./mvnw`；本机 Maven 3.9+ 仍可用
  - 离线回退安装 mugsun-core 仍用本机 `mvn`（core 无 Wrapper）
- 开发态缺 Redis 可启动并登录：探测失败则自动降级并打 WARN
  - Sa-Token / 验证码 / 登录锁 → memory；WebSocket → local；单号 → db
  - JetCache remote → mock；生产不降级；`mugsun.redis.mode=redis|fallback`
  - 降级判定与启动守卫共用 `config.DeployProfiles`（否决 prod/production/prd/staging）
  - 降级属性插在 systemEnvironment 之后，不压过命令行/环境变量；Captcha memory 路径不强制装配 Redis bean
- 零配置：README 快速开始改为 full compose 一条命令
  - 去掉复制 `application-local.yml` 步骤；local 仅为可选覆盖
  - 写明登录地址与 `init show` 查口令；口令不进 README
  - compose 增加 ready 一次性提示服务（不打印口令）
  - 弱化首屏 `MUGSUN_PG_*`；多架构预构建改由 GHCR workflow 推进
  - 本地开发补未注入口令说明：非 prod 有内置缺省；prod 必须注入

### 修复

- track：建月分区前撤离 default 同月残留，避免 CI 约束冲突
  - `ensureMonthPartitions` 先搬出再 CREATE，再写回父表
  - 回归 `ensureMonthPartitionsEvacuatesDefaultBeforeCreate`
  - 修复 `TrackJobTest.eventCleanPerAppRetention` 跨月预建红

- compose-full smoke：`up --wait` 不再因 oneshot `ready` 误失败（#104）
  - `ready` 横幅 exit 0 会让 Compose 把整次 `--wait` 判失败
  - 验收脚本只 wait postgres/redis/boot/pc；失败先 dump 再 cleanup
  - smoke.py 先改密并重新登录再查埋点（#81 强制改密）

- prod/demo 空 `jetcache.remote.default` 冲掉 type，JetCacheCondition 崩
  - 删掉两处注释空 map；继承 application.yml 的 `type: redis.lettuce`
  - 裸键 `jetcache.remote.default=` 会让 Condition 对无点号键做
    `substring(0, indexOf('.'))` → StringIndexOutOfBounds Range [0,-1)
  - 回归测覆盖 prod/demo 继承 type，并复现裸键崩溃；修 CI DemoAccounts /
    compose-full boot unhealthy

- JetCache Redis uri 口令 URL 编码，避免特殊字符连错（#70）
  - lettuce 只认 uri：按 spring.data.redis host/port/password/database 合成
  - 口令百分号编码（含 `@` `%` `/` 等）；回解析不一致则启动失败
  - 一键部署 gen-secrets 口令仍为 A-Za-z0-9；自建部署不受控须编码

- openGauss-lite 灌库：gsql 专用说明 + V8 lite 脚本 + 禁 IF NOT EXISTS（#102）
  - 明确 og 不用社区 Flyway（SET ROLE denied）；关 spring.flyway，gsql 顺序灌
  - 新增 `scripts/og/V8_oper_log_chain_guard_lite.sql`（DO 块替代）
  - `pg_to_opengauss.py` 将 `ADD COLUMN IF NOT EXISTS`
    改写为 information_schema DO 块
  - 静态测禁止 `migration-og` 再出现该语法

- 登录锁失败计数与索引原子化（#68 / #69）
  - Redis：INCR+PEXPIRE 与达阈落锁走 Lua，避免无 TTL 永久计数
  - 索引改 ZSET（score=到期毫秒），读写清过期并封顶 10000
  - Memory 存储语义对齐；旧 SET 索引首次访问迁移删除

- 角色授权保存校验 menuIds，防越权授出不可见菜单（#86）
  - 提交 id 须存在且未删除；超管可授全量（减停用模块），其他人仅自身角色菜单
  - 套餐外菜单拒绝（与 TenantGuard 同口径）；不静默丢弃
  - 保留 #85：停用模块上既有授权保存后仍保留

- 删/停租户后开放凭据仍可用（#101）
  - `/oauth2/token` 与 OpenAPI 验签经 `loadEnabledClient` 校验租户；`/open/**` 与 AI
    `authenticate` 请求路径 `TenantValidator.validate`
  - 删租户同事务级联 OAuth 客户端、API Key、AI 密钥（SPI）；提交后 SCAN 撤销 Redis
    租户令牌
  - 测覆盖停用与删除；MCP（`ai_mcp_token`）恢复时按 SPI 注释对齐


- 埋点明细清理按复合主键分批，避免分区表 ctid 误删
  - `TrackEventCleanJob` 改为 `(id, received_at) IN (...)`，不再用 ctid
  - 分区表 ctid 仅分区内唯一，按 ctid 删父表会误伤未到期行
  - 保留清理测预建 old/fresh 所在月分区，避免落入 default

- 超限上传稳定返回 400，不再在请求体未读完时断开连接
  - 新增 `server.tomcat.max-swallow-size: 32MB`（Tomcat 默认 2MB）
  - 容器拒绝超限上传时，剩余请求体超过 Tomcat 默认 2MB 吞吐上限会断连
    （spring-boot#41581），提到 32MB 覆盖 21MB 请求上限
  - 超过 32MB 的请求仍会断连，属有意的带宽保护

- openGauss V8 改为兼容 openGauss-lite 5.1 的写法
  - lite 5.1 不支持 `ADD COLUMN IF NOT EXISTS`，原 V8 在 lite 上会中止
  - 改为 DO 块加 information_schema 判断，和 V2、V9、V10 写法一致
  - 企业版上跑过旧 V8 的库校验和会变，升级前执行一次 flyway repair
  - lite 上 V8 失败过的库直接升级；若 history 留有失败记录，先 repair

### 安全

- 自助注册改为可配置，生产默认关闭（不兼容变更）
  - 主配置 `mugsun.auth.register.mode`：OFF、OPEN、APPROVAL
  - 简写 `mugsun.auth.register.enabled=true/false`，等于 OPEN/OFF
  - 两者都设且含义冲突，或设成 APPROVAL（尚未实现），拒绝启动
  - 默认：生产 OFF；显式 active 含 dev/test/local 且不含 prod 才是 OPEN
  - 关闭时 `POST /auth/register` 返回 404
  - 生产要开放注册，请设 `mugsun.auth.register.enabled=true`
  - `GET /auth/captcha/config` 新增 `registerMode`，前端据此隐藏注册入口
  - 注册按 IP（默认 10 次/时）、账号和手机号（各 5 次/时）限流，超限 429
  - 反代后面须设 `MUGSUN_OPENAPI_TRUSTED_PROXIES`，否则全站算一个 IP
  - 新参数 `security.register.register-role-code`（V14 播种为 user）
- V14 播种内置 user 角色，并给注册角色补授 `sys:file:upload`
- 直传签名有效期由 60 分钟降到 15 分钟
- 未登录的 multipart 请求在解析之前被拒，不解析、不写磁盘（不兼容变更）
  - 新增 `MultipartAuthFilter`，排在所有过滤器最前（HIGHEST_PRECEDENCE）
  - 只有白名单路径收 multipart，其它路径一律 415
  - 白名单路径要求有效 token，否则 401；具体权限仍看接口注解
  - 默认白名单：附件、头像、用户导入、行政区导入、sourcemap 共 5 个上传接口
  - 按规范化 servletPath 精确比对，末尾斜杠、;参数、编码、双斜杠、大小写都不放行
  - token 只认请求头和 Cookie；用请求参数传 token 的 multipart 会被 401
  - 拒绝时带 `Connection: close`；不解析 multipart、不写临时文件
  - max-swallow-size 以内，容器仍可能读完请求体再丢弃
  - 部署时务必在反代设请求体上限（约 21MB）
  - 新增上传接口要把路径加进 `mugsun.security.multipart.allowed-paths`
  - 该列表在 yml 里是整体替换，要连默认 5 条一起写
  - 启动时对照接收文件的接口：漏配打 WARN，多配打 INFO
  - 识别文件参数、`@RequestPart`、`consumes=multipart/*` 三种写法
  - 方法里直接调 `getParts()` 的接口识别不了，须手工加进白名单
  - 上传接口不能带路径变量；带变量的上传接口启动时打 ERROR
  - 条目为空、不以 / 开头、含 * 或 **、含 .. 或 ; 时拒绝启动
  - 条目含 `{` 或 `}`（路径变量）同样拒绝启动
  - 未登录上传大文件时，客户端可能看到连接被关闭而不是 401
  - 被踢下线、被顶下线或已过期的 token 在白名单路径上同样 401
  - 调用方：控制台 mugsun-pc 用 `Authorization` 请求头传 token，不受影响
  - mugsun-app 暂无 `uni.uploadFile` 头像上传代码，接入时须用请求头传 token
  - mugsun-track 与 boot/scripts 暂无 sourcemap 上传 CLI，接入时同样用请求头
  - `CaptchaBodyLimitFilter` 顺序由 HIGHEST_PRECEDENCE 改为 +10
- 直传登记前回查对象：大小、类型或文件头不符就删对象并拒绝
- 直传只签到私有暂存前缀 tmp/，登记时先复制到新 key 再对新 key 回验
  - 不通过则新旧 key 都删；登记失败新 key 进待清理队列
  - 暂存 key 复制后立即删，签名过期后再删一次
  - 部署须保证 tmp/ 不公开、不走 CDN，并配 1 天过期的 lifecycle
- 删不掉的存储对象进 Redis 待清理队列，每 10 分钟重删，失败 20 次后报错
  - 删前再校验：只删 tmp/ 下或本次新生成未登记的随机 key
  - 已登记的对象一律不删，打告警并丢弃该项
  - 升级前已在队列、不在 tmp/ 下的旧项会被丢弃，需人工清理对应对象
  - 登记表查不了时原样重排，不计失败；登记异常的新 key 延迟 60 秒复查再删
  - 登记表连续查不了超过 144 轮（约 1 天）时，当轮越线的条目汇总打一条 error，条目仍保留
- 上传上限 20MB 改由容器在接收阶段截断，超限返回 400
- 文本附件跳过开头空白后再查 HTML 标签；mp3 帧头判断收紧
- 操作日志脱敏补上 api_key、secretKey、appSecret 及字符串里嵌的 JSON

- 导出导入改用独立权限码，只有列表读权不能导出
  - `GET /system/user/export` 由 `sys:user:list` 改为 `sys:user:export`
  - 用户导入及导入模板由 `sys:user:add` 改为 `sys:user:import`
  - `GET /system/region/export` 改为 `sys:region:export`
  - V13 新增两个用户按钮权限，按旧码给已有角色补授，升级不掉权限
  - 导出导入接口写操作日志；用户导出仍按数据权限过滤，手机号按字段权限脱敏
  - 前端按钮需改用新码（pc 用户页导出、导入按钮）

- 附件上传需要 `sys:file:upload`，并收紧文件类型
  - `upload`、`presigned-put`、`create` 三个上传入口都校验新码
  - V13 把 `sys:file:upload` 补授给全部现有角色；之后新建的角色要手动勾选
  - 扩展名白名单 + 文件头校验 + 20MB 上限，拒绝 html、svg、js 等
  - 存储文件名、Content-Type 由服务端定，不用客户端上报值
  - 直传签发须带 `size`，签名绑定大小、类型和 `attachment`
  - 本地直出与授权下载一律 `attachment` + `nosniff`

- 表单、流程、规则、租户写接口加方法级权限校验
  - 表单 `sys:form:save/remove`，流程 `sys:flow:deploy/design/design-graph`
  - 流程发布、下线 `sys:flow:definition`；V13 补授给各租户 admin 角色
  - `/system/rule/tenant-init` 只允许平台超管（`sys:rule:tenant-init`）
  - 租户、套餐、租户数据源写接口加注解，并在方法内再校验平台超管

- 启动守卫改为「非 dev/test/local 一律按生产」，生产误开联调账号时拒绝启动
  - **行为变更**：没配 profile 也按生产处理，自测请显式加 `--spring.profiles.active=dev`
  - 只看显式 active：非空、含 dev/test/local 之一且不含生产名才放行
  - profile 名先 trim 再转小写；含 prod、production、prd、staging 即按生产，
    即使同时带 dev
  - 不看 `spring.profiles.default`：只配 `default=dev`、active 为空也按生产
  - 新增 `DeployProfiles`，`InitPasswordHardeningGuard` 与新守卫共用这套判定
  - 新增 `LabSeedProdGuard`：生产开启 `mugsun.lab.seed-fronttest` 即拒绝启动
  - 该开关会播种弱口令联调账号，仅供开发和 e2e
  - 集成测试统一激活 `test` profile，`spring-boot:run` 默认激活 `dev`
- 生产关闭开放接口签名或国密时拒绝启动，各留一个显眼的豁免开关
  - `mugsun.open-api.sign-required=false` 需同时设
    `mugsun.open-api.i-understand-unsigned-requests-are-insecure=true`
  - `mugsun.crypto.gm-enabled=false` 需同时设
    `mugsun.crypto.i-understand-plaintext-passwords-rely-on-tls=true`
  - 豁免时启动打 WARN；关闭国密后密码明文提交，完全靠 TLS 保护
  - 国密关闭时生产的登录、注册、改密请求必须 `isSecure()`，否则拒绝
  - 反向代理后需配 `server.forward-headers-strategy=native`

### 不兼容变更

- 升级到 Spring Boot 4.1.3，mugsun-core 换成 `0.3.0-SNAPSHOT`
  - 随之升级：Spring Framework 7、Spring Security 7.1、Tomcat 11、Flyway 12
  - 还有 Lettuce 7、Testcontainers 2、JUnit 6；JDK 仍是 21
  - 构建前先装 mugsun-core `0.3.0-SNAPSHOT`；`0.2.x` 是 Spring Boot 3.5 版
  - JSON 这一步仍用 Jackson 2（mugsun-core 设的默认值），接口返回不变
  - 本仓库用到的 Spring 配置项名字都没变，`application*.yml` 没改
  - 二次开发的工程要跟着改 Boot 4 的启动包名和类的包名，常见的几处：
  - `spring-boot-starter-aop` → `spring-boot-starter-aspectj`
  - 只引 `flyway-core` 不再自动跑迁移，要引 `spring-boot-starter-flyway`
  - 只用 WebClient 的模块引 `spring-boot-starter-webclient`
  - `EnvironmentPostProcessor` 搬到了 `org.springframework.boot` 包
  - 测试用 TestRestTemplate 要引 `spring-boot-resttestclient`
  - 并在测试类上标 `@AutoConfigureTestRestTemplate`
  - Testcontainers 2 的构件名加了 `testcontainers-` 前缀，类的包名也变了
  - warm-flow、LiteFlow 换成各自的 Boot 4 版构件

- Flyway 迁移并成每套库一个基线，旧库不能原地升级，要重建
  - 主库三套各一个 `V1__baseline_0_2.sql`，埋点库 `T1__baseline_0_2.sql`
  - 由 0.1.0 基线和之后的脚本按版本号原样拼成，语句未改，段前标原文件名
  - Java 迁移 V17、T4 保留；全新库的迁移历史主库两条、埋点库两条
  - 0.2 发布前改库直接改基线（三套一起改），改完重建库
  - 发布后只新增脚本，主库从 V18、埋点库从 T5 起
  - 合并前建的库（含 0.1.0、演示库）迁移历史对不上，启动校验失败
  - 拉到本次改动后先 `mvn clean`，否则 target 里的旧脚本报版本重复
  - 达梦、openGauss 基线只核对过内容，未在实例上整体执行
  - openGauss 手工灌库改为只执行基线一个文件，整个文件一个事务
  - 升级回归测试换成全新安装测试 `FlywayFreshInstallTest`
  - 合并工具 `scripts/squash_flyway_baseline.py`，规则见迁移目录 README

- 接口密钥和审计签名密钥开箱即用：没配不再拒绝启动，配了照旧优先
  - 没配 `MUGSUN_API_KEY` 时自动生成，存 `~/.mugsun/api-transport.key`
  - 没配签名密钥时自动生成 SM2 对，存 `~/.mugsun/audit-sign-sm2.key`
  - 两个文件分开存，600 / 700，原子写入，重启复用；日志只写路径
  - 目录可用 `mugsun.home` / `MUGSUN_HOME` 覆盖
  - prod 的 `strict-keys=true` 不再因缺这两把钥拒绝启动，改为打 WARN
  - SM4 字段密钥、SM2 传输密钥的 strict-keys 规则不变
  - Docker 不挂卷或多实例部署必须配密钥或挂共享卷，容器内未配打 WARN
  - 移除 `allow-ephemeral-keys`（dev 配置里不再需要）
- 新增 `GET /crypto/bootstrap`：已登录会话运行时拿接口传输密钥
  - 不进匿名白名单；未登录 401，会话无租户 403
  - 按用户每分钟 30 次（可配），超限 429；计数与过期用 Lua 原子设置
  - 响应 `Cache-Control: no-store`；只下发传输密钥，从不下发签名密钥
  - 日志只记谁调了，不记密钥；传输加密不能替代 HTTPS
- dev/test/local 启动时把传输密钥写进 mugsun-pc 的 `.env.local`
  - profile 判定同 DeployProfiles；prod 不执行
  - pc 的 .gitignore 没忽略 .env.local 就拒绝写入
  - pc 目录用 `MUGSUN_PC_DIR` 指定，或自动找 `../mugsun-pc`

- 去掉接口加密和字段加密的内置回落密钥；非 dev 缺字段密钥拒绝启动
  - 依赖 mugsun-core `0.2.0-SNAPSHOT`（Central 没有，须先装 core；core 先合）
  - `MUGSUN_API_KEY` 可选；配了须为 32 位 hex 或带填充的 16 字节 base64
  - 接口加密改 SM4-GCM，只是传输混淆，不能代替 HTTPS；前端须同步升级
  - `Sm4CryptoConfig` 不再回落固定密钥；缺 `MUGSUN_SM4_KEY` 拒绝启动
  - 新增 dev profile：字段用 `~/.mugsun/dev-sm4.key`
  - dev 密钥文件创建即 600、目录 700，权限过宽打 WARN
  - `strict-keys` 保留，字段密钥侧只作否决：为 true 时不认本地文件
  - `gen-keys.sh` 的 `MUGSUN_API_KEY` 改为 `openssl rand -hex 16`
  - 配着旧 16 字符 `MUGSUN_API_KEY` 的部署，升级前换成新格式或删掉
  - `MUGSUN_SM4_KEY` 只认 32 位 hex、16 字节标准 base64、16 字符旧写法
  - 16 字符旧写法本版仍兼容并打 WARN，下一版只认 32 位 hex
  - 其他长度拒绝启动，不再补零、截断，没有 legacy 开关
  - **以前配 32 位 hex 或 24 位 base64 的部署也必须迁移**：旧版只取前 16 个字符，
    本版按编码解码，等于换了一把钥；设 `..._LEGACY_PADDED=true` 跑迁移
  - 启动自检：每字段最多抽 3 行密文试解，解不开拒绝启动；空库放行
  - 跳过开关 sm4-self-check=false 只在非生产生效，生产判定同 DeployProfiles
  - 新增离线迁移工具 `Sm4KeyMigrationTool`，覆盖 15 个加密字段
    - 新旧密钥只走环境变量，命令行只认 `--dry-run`、`--apply`
    - 默认 dry-run，按表和字段输出计数和解不开的主键，不输出值
    - `--apply` 单事务写库，有一条解不开就整体回滚；新旧钥相同拒绝执行
    - 旧短密钥、旧回落值加密的数据设 `..._LEGACY_PADDED=true` 还原
  - 用旧回落值、短密钥或 32 位 hex / base64 跑过的部署，升级前必须迁移：
    1. 备份数据库，停应用
    2. 先 dry-run，确认「解不开=0」，再 `--apply`
    3. 换新密钥启动，核对 error 日志「SM4 解密失败」为 0 条
    4. 这些字段里存的第三方凭据全部轮换
  - 解密失败返回 null，不会被写回库里（实体更新跳过 null 列）
  - `gen-keys.sh`、`gen-secrets.sh` 的 `MUGSUN_SM4_KEY` 改为 32 位 hex
  - `docker/full/boot.Dockerfile` 在镜像里先构建 core，不再拉 0.1.0
  - 开发者本地以前用旧回落值加密的数据，升级后会解不开
  - 接口加密不防重放、不绑定接口（暂无 AAD）

### CI

- 已发布迁移的清单换成 `db/RELEASED-0.2.sha256`，旧清单删除
  - 守卫脚本只改清单路径；`ci.yml` 未动
  - 清单暂无登记项，0.2.0 发布时登记四个基线，之后只能追加
  - 守卫自测补三条：清单新建、清单只有注释、清单被删

- CI 改为推送任意分支即运行，分支先绿再快进 main
  - `ci.yml` 触发改为 push `**`，新增 `workflow_dispatch`
  - 加 concurrency：同一分支新推送取消旧运行
  - main 上不取消正在跑的运行
  - main 按 SHA 单独分组，排队中的运行不被后来的推送顶掉
  - `'**'` 只匹配分支，不匹配 tag
  - compose-full 只在 main 按路径跑，另加手动触发和每周定时
- 已发布迁移守卫按事件取基线，拿不到基线即失败
  - 其他分支和手动触发用 merge-base(origin/main, HEAD)
  - main 用 event.before，全零或不可达即失败；PR 用 base.sha
  - 新增 `scripts/ci/test_migration_guard.py` 反例测试

- 收紧 workflow 权限并把 Actions 钉到 commit SHA
  - 每个 workflow 顶层 `permissions: contents: read`，禁用 `pull_request_target`
  - Actions 钉 40 位 SHA，行尾注释版本号
  - 新增 `scripts/ci/check-workflows.py` 和 actionlint（钉版本、校验 sha256）

- 接入 gitleaks 全历史扫描
  - gitleaks 8.30.1 钉版本、校验 sha256，`--redact` 不输出密钥值
  - 历史上的测试假值和开发默认值写进 `.gitleaks.toml` allowlist
  - allowlist 按 commit + 文件匹配，改动须安全官审

### 说明

- 许可证由 Apache-2.0 改为 MIT（见 `LICENSE`）
- 当前仓库版本号为 `0.1.0`（见根 `pom.xml`），尚未打 GitHub Release tag
- 依赖 `com.mugsun` 已可从 Maven Central 拉取（`0.1.0`）

### 升级须知

- **只读演示环境（demo profile）：操作日志能写入、连接池调小、登录页不再弹「演示环境只读」**
  - 操作日志哈希链（V8）在 demo 下改走日志账号，只读账号保持纯 SELECT：
    - 锁链头（`lock_timeout = '3s'` 后 `FOR UPDATE`）、读哈希、INSERT、刷新链头
    - 以上在日志数据源的同一独立事务（`REQUIRES_NEW`）、同一连接里完成
    - 记录的是操作尝试：写请求已被只读过滤器拒绝，与业务事务无关
    - 此前链头锁走只读账号，每条都报 `permission denied`；非 demo 不变
  - 已部署的演示库要给日志账号补授权（`docs/demo/sql/demo-accounts.sql` 已更新）：
    `GRANT SELECT ON sys_oper_log, sys_oper_log_chain TO mugsun_demo_log;`
    `GRANT UPDATE (update_time) ON sys_oper_log_chain TO mugsun_demo_log;`
  - 日志数据源必须连主库，否则 demo 启动失败：
    - `MUGSUN_DEMO_LOG_DB_URL` 与 `primary.url` 比较协议、主机（不分大小写）、端口、库名
    - 查询参数可以不同；多主机写法须完全一致；报错里两边 URL 脱敏
  - 连接池调小，给 `max_connections=30` 的演示库留出迁移和运维余量：
    - 业务只读池 5（`MUGSUN_DEMO_DB_POOL_MAX`）、日志池 4（`MUGSUN_DEMO_LOG_POOL_MAX`）
    - 埋点池 4（`MUGSUN_DEMO_TRACK_POOL_MAX`），合计 13
    - 此前三个池都是 Hikari 默认 10，会占满全部非 superuser 连接
  - 只读白名单：精确放行 `GET /auth/social/sources`，登录页不再被拒：
    - 只返回已配置的社交登录源名称
    - 只认 GET/HEAD 和原样路径；尾斜杠、矩阵参数、编码或大小写变体仍拒绝
    - 社交登录本身仍关闭
  - 锁超时：等链头锁超过 3 秒的日志被丢弃，链不受影响：
    - 打 WARN 并计数（`demoLockTimeoutDroppedCount`）
    - 链头 UPDATE 影响行数不是 1 时报错

- **租户编号永不复用**（V11，boot#100 复核 B1）。`uk_tenant_code` 在 PostgreSQL / 金仓 /
  openGauss / 达梦上都改回全量唯一（含已删除行），建租户时查重也包含已删除租户；`uk_tenant_ds_code` 仍只约束未删除行，
  租户可以删掉数据源配置后用同一编号重建。新建租户数据源时，租户编号必须对应一个未删除的租户，否则接口拒绝并提示编号不存在或已删除。
  库里已有同一编号被复用的多行时，V11 会中止并提示查重 SQL，此时还没有改任何索引；核对数据归属并处理后再重新迁移

- **破坏性变更：旧的数字图形验证码已移除，改为行为验证码**（行为验证码由 mugsun-boot#17、#35 引入，本次移除旧数字码；验证码契约
  v0.6.3）。登录、注册、忘记密码发码、发送短信验证码改用行为验证码：`GET /auth/captcha/config` 提示是否需要 →
  `POST /auth/captcha/challenge` 取题 → `POST /auth/captcha/verify` 换一次性
  `captchaToken` → 业务接口请求体带 `captchaToken`。题型 `SLIDER`（滑块拼图）、`ROTATE`（旋转）、
  `WORD_CLICK`（词语点选）、`ICON_CLICK`（图标点选）、`JIGSAW`（拼图还原），由服务端在启用集合里随机选一种。
  - 移除的接口与字段：`GET /auth/captcha`（返回 `captchaUuid`、`captchaImage`、`expireSeconds`
    、`captchaCode`）不再存在；`POST /auth/login`、`/auth/register`、`/auth/forget-code`、
    `/auth/sms-login` 不再读请求体里的 `captchaUuid`、`captchaCode`（传了也忽略）。
    `/auth/sms-login` 不再校验验证码，验证码前移到 `/auth/sms-code`（带 `captchaToken`）
  - 移除的配置：`mugsun.captcha.type=IMAGE`（`SLIDER` / `IMAGE` 切换）、
    `mugsun.captcha.expire-seconds`（旧数字码有效期，已无作用）。`mugsun.captcha.type` 只认
    `SLIDER`（不起作用，启动打 WARN，请删掉）；写 `IMAGE` 或其它值启动失败，报错写明「IMAGE 已移除」
  - 新配置 `mugsun.captcha.default-types`，平台默认
    `SLIDER,WORD_CLICK,ROTATE,ICON_CLICK,JIGSAW`（五种全开；`application-demo.yml` 相同）
    ：默认就是多题型随机，每次取题从这五种里随机出一种，`GET /auth/captcha/config` 返回 `type: RANDOM`；
    键盘模式只出 `SLIDER` / `ROTATE`。只接受上面五个题型名（不区分大小写），空值、未知值、`IMAGE` 一律启动失败，报错写出配置项、
    环境变量名（`MUGSUN_CAPTCHA_DEFAULT_TYPES`）和转义后的原值。租户可单独设置题型（
    `POST /system/tenant/captcha` 的 `types`，仅平台超管）
  - 取舍：五种题型随机时，攻击者可以反复刷新、等到最弱的题型再解，整体强度接近最弱的那一种。后续计划：
    - 同一会话或 IP 在一段时间内固定题型
    - 取了题没答或过期，也算一次失败
    - 拼图改成 3×3，并加接缝扰动
  - 总开关不变：`mugsun.captcha.enabled=false` 时所有场景都不要验证码。租户开关
    `sys_tenant.captcha_enabled` 照旧；客户端开关 `sys_client.captcha_enabled`
    不再参与判定（列与字段暂留）。`mugsun.captcha.show-code` 现在只控制双因子登录验证码回显
  - 演示环境只读白名单放行 `POST /auth/captcha/challenge`、`POST /auth/captcha/verify`（只写
    Redis 挑战记录与日志库），否则演示账号无法登录
  - 数据库：本次没有新迁移。租户开关与题型列来自已发布的 `V9__tenant_captcha.sql`、
    `V10__tenant_captcha_types.sql`（`captcha_types` 为 NULL 时用平台默认
    `mugsun.captcha.default-types`，所以默认题型改成五种随机不用改库）；旧数字码没有菜单或系统参数，不需要清理。Redis
    里旧数字码的 `mugsun:captcha:<uuid>` 键最多 5 分钟后自然过期

  迁移步骤：
  1. 前端（管理端、App、自建登录页）改走上面的行为验证码流程，请求体带 `captchaToken`，不要再调用 `GET /auth/captcha`
     。旧前端连上新后端时登录会返回 `40013`（缺少有效令牌）
  2. 在 yml、compose、`.env`、K8s 配置里删掉 `mugsun.captcha.type` /
     `MUGSUN_CAPTCHA_TYPE` 和 `mugsun.captcha.expire-seconds`；原来写 `IMAGE`
     的部署必须删掉，否则启动失败
  3. 要改启用的题型，设 `mugsun.captcha.default-types`（或 `MUGSUN_CAPTCHA_DEFAULT_TYPES`），
     例如 `SLIDER` 只留滑块
  4. 暂时不能升级前端、又必须先升级后端的，可临时设 `mugsun.captcha.enabled=false` 关闭验证码（登录失败锁定仍然生效），
     前端改完再打开
  5. 生产请把 `captcha/bg/` 等内置素材换成私有图库（见 `captcha/SOURCES.md`）

- **破坏性变更：模块开关取值收紧**（mugsun-boot#96）。GIS / 埋点 / AI 三个模块开关共用一个解析器，yml /
  环境变量与系统参数两层规则如下：
  - yml / 环境变量（`MUGSUN_GIS_ENABLED`、`MUGSUN_TRACK_ENABLED`、`MUGSUN_AI_ENABLED`，
    即 `mugsun.<模块>.enabled`）：不写按开启；只接受恰好 `true` 或 `false`（不区分大小写，前后不能有空格）；
    其它值一律启动失败，报错里写出配置项、环境变量名和原值
  - 系统参数 `gis.module.enabled`、`ai.module.enabled`：判定规则不变（去首尾空格，`true` / `false`
    不区分大小写，`1` / `0` 仍有效，空值按开启）。新增保存校验：其它值保存时拒收，`1` / `0` 能保存但提示已弃用。
    运行时读到升级前留下的非法值按关闭处理，同一键同一值每 10 分钟最多警告一次

  yml / 环境变量升级对照（其它值以前都按关闭处理，现在启动失败）：

  | 以前的写法 | 以前 | 现在 | 请改成 |
  | --- | --- | --- | --- |
  | 不设置 | 开启 | 开启 | 不用改 |
  | `true`、`TRUE` | 开启 | 开启 | 不用改 |
  | `false`、`FALSE` | 关闭 | 关闭 | 不用改 |
  | 空值（如 `MUGSUN_AI_ENABLED=`） | 关闭 | 启动失败 | 关写 `false`，开写 `true` 或删掉 |
  | `1` | 关闭 | 启动失败 | 要开启写 `true`；要关闭写 `false` |
  | `0` | 关闭 | 启动失败 | `false` |
  | 带首尾空格（如 `" true"`、`"false "`） | 关闭 | 启动失败 | 去掉空格 |
  | `yes`、`on` | 关闭 | 启动失败 | 要开启写 `true`；要关闭写 `false` |
  | `no`、`off` 及其它值 | 关闭 | 启动失败 | `false` |

  空值包括环境变量写成 `MUGSUN_AI_ENABLED=`，以及 yml 里只写 `enabled:` 不给值。

  迁移步骤：
  1. 在 compose 文件、`.env`、systemd / k8s 配置和 yml 里找出 `MUGSUN_GIS_ENABLED`、
     `MUGSUN_TRACK_ENABLED`、`MUGSUN_AI_ENABLED`（以及 `mugsun.<模块>.enabled`）
  2. 值为空、`1`、`0`、带首尾空格，或是 `yes`、`on`、`no`、`off` 的，改成 `true` 或 `false`。
     以前这些值都按关闭处理，想保持原状就写 `false`
  3. 或者删掉这个变量，按默认开启
  4. 启动时若报「配置项 … 不合法」，报错里写有变量名和原值，按第 2、3 步改完再启动

- **破坏性变更：内置 MCP Server 暂时下线，正在加鉴权后恢复**（mugsun-boot#89、#91）。原因：Spring AI 的 MCP
  Server 自动装配不经过本项目鉴权，打开即是匿名可调的端点。下线期间 Spring AI 与 MCP SDK 暂时移出依赖，`/sse`、`/mcp`、
  `/mcp/message` 在任何配置下都返回 404。AI 模块调用外部 MCP 工具（「MCP 工具箱」、工作流 MCP 节点）不受影响，
  连接配置仍在 `ai_mcp_tool` 表。
  - 下线期间不起作用的 MCP Server 配置：环境变量 `MUGSUN_AI_MCP_SERVER`，以及
    `spring.ai.mcp.server.*`（含 `enabled`、`name`、`version`、`sse-endpoint`、
    `sse-message-endpoint`、`streamable-http.mcp-endpoint`）。恢复后用什么开关、怎么配置凭据，
    以届时的更新日志为准
  - 随未使用的 Spring AI 组件一起失效的配置（与 MCP Server 恢复无关）：`MUGSUN_AI_MCP_CLIENT`、
    `MUGSUN_AI_OPENAI_API_KEY`、`MUGSUN_AI_OPENAI_BASE_URL`，以及
    `spring.ai.openai.*`、`spring.ai.vectorstore.pgvector.*`、
    `spring.ai.mcp.client.*`。模型地址与密钥一直以 `ai_model` 表为准，不受影响
  - 下线期间的处理：转发 `/sse`、`/mcp`、`/mcp/message` 的反向代理路由会收到 404，健康检查 / 探活不要指向这些路径
  - 旧版本曾设置 `MUGSUN_AI_MCP_SERVER=true`（或 `spring.ai.mcp.server.enabled=true`）
    运行过的部署：这些端点当时无需登录即可调用，请检查反向代理与应用访问日志里对 `/sse`、`/mcp`、`/mcp/message` 的请求，
    确认没有异常调用
  - 依赖检查：下线期间根 pom 的 maven-enforcer `bannedDependencies` 拦下
    `org.springframework.ai`、`io.modelcontextprotocol*`（含传递依赖），恢复时按鉴权方案调整这条规则；
    `scripts/check-banned-dependencies.sh` 在 CI 中证明规则会触发；
    `NoEnforcerSkipGuardTest` 禁止在 pom、`.mvn` 配置、CI 工作流与脚本里跳过 enforcer
- openGauss / 达梦：迁移 `V7__unique_index_delete_flag` 把 6 个唯一索引（`uk_tenant_code`、
  `uk_user_tenant_username`、`uk_user_role`、`uk_role_menu`、`uk_role_dept`、
  `uk_tenant_ds_code`）改为只约束未删除的行，逻辑删除后的行不再占着键：删除租户后可以再建同编号租户，撤销菜单后可以再授权，
  同一个键可以反复删除（#95）。做法是表达式 / 函数唯一索引，每个键列写成 `CASE WHEN is_deleted = 0 THEN 列 END`，
  与 PG 的部分唯一索引同口径。PostgreSQL / 金仓本来就是部分唯一索引，V7 在 PG 上不改动
  - **手机号改为同租户唯一（openGauss / 达梦）**：`uk_user_tenant_phone` 原来在这两种库上只是普通索引，V7 改成与
    PG 相同的唯一索引（未删除、手机号非空非空串的用户，同一租户内手机号不能重复；手机号为空的用户不受影响）。库里已有同租户重复手机号时 V7
    会报「V7 升级中止」并停下，此时还没有改任何索引。查重 SQL 与处理步骤见
    [升级指南 · 同租户重复手机号](https://docs.mugsun.com/boot/upgrade)。达梦上失败的 V7 会在
    `flyway_schema_history` 留一条 `success = 0` 的记录，处理完重复数据后要先删掉这条记录再启动
  - 版本号用 V7，当时跳过了未合并 PR 占用的 V4–V6。V7 已在 main 上，且未开启 Flyway `outOfOrder`。
    审计链加固因此用 V8（不再占用 V6），已升到 V7 的库会按顺序执行 V8。验证码迁移合并时同样后移到 V8 之后
- 删除租户：除用户、用户-角色、部门、岗位、角色外，现在也会逻辑删除该租户角色的角色-菜单、角色-部门关联和租户独立数据源配置；整个删除在同一个事务里，
  任何一步失败整体回滚。已注册的独立数据源在事务提交后注销。用户的岗位是 `sys_user.post_id` 列，没有单独的关联表，随用户一起删
- 埋点错误堆栈：顶层 `props.stack` 的保留长度从 1024 放宽到 4096 字符，与 SDK error 插件一致；其它字符串属性仍是
  1024，单事件 props 总量仍是 16KB。需配合 `@mugsun/track-web` 的同名修复，旧版 SDK 在客户端已截到 1024。
  props 超过 16KB 时先缩短 `stack`（按 UTF-8 字节、不拆字符），再从尾部摘键；堆栈帧 URL 的 query / hash
  去掉（防 token 落库）；所有截断不再拆开代理对。错误指纹（服务端计算的 `error_fingerprint`）改为先去掉帧 URL 的 query
  / hash 再计算：升级后错误指纹会变化，已有的错误分组会断开一次（升级前后的同一错误分属新旧两组），之后不再因 URL 参数不同而拆组
- 埋点来源域名：Web SDK 只上报完整 `referrer` URL，此前服务端只读 `referrer_domain`，导致来源维度恒为空。现在没有
  `referrer_domain` 时从 `referrer` 取主机名（小写，不剥 `www.`）；会话的来源域名和 `utm_source`
  跟随最早的事件，同一会话的事件分批到达时也能回填，只对升级后接收的新事件生效，历史数据不回填。来源域名统一小写（含自定义上报端直接给的
  `referrer_domain`）；`referrer` 解析失败（如 query 里有空格、`|`）时用宽松规则取主机名；**同站来源不再计入**：
  与页面主机（上报请求的 `Origin`，缺省取 `Referer` 头）相同的 referrer 记为空，站内跳转不会让来源维度全是自己的域名，
  子域不算同站

- 埋点日表历史 UV 回填：新增迁移 `T2`（备份表 `track_stats_day_uv_backup`）和可重复执行的回填任务，把
  `track_stats_day` 历史 UV 改成 `distinct_id` 口径，默认最近 90 天。单个「应用 × 天」超时只跳过该天、
  不卡住其它应用，可按应用放宽超时；PowerJob 结果仅在全部完成时为成功。步骤见
  [docs/upgrade/track-uv-backfill.md](docs/upgrade/track-uv-backfill.md)
- 埋点看板按租户时区切日（默认 `Asia/Shanghai`，配置 `mugsun.track.timezone.default-zone` /
  `MUGSUN_TRACK_TIMEZONE`，按租户编号覆盖 `mugsun.track.timezone.tenants`）：趋势图、错误列表、
  概览卡片、页面、性能、漏斗、留存、事件分析事件列表、地域地图的「今天」都从当地 0 点开始，之前按 UTC 切日。行为变化：
  - 漏斗时间窗从「最近 days×24 小时」滚动窗口改为从首日当地 0 点算起，`days=1` 即今天 0 点至今
  - UV 口径：日趋势里每天的 UV 是该当地日内去重设备数（`distinct_id`）；维度趋势未指定维度值时不再把各维度值的 UV 相加
  - 概览「会话数」= 每个当地日的活跃会话数之和
  - 时区不是 UTC 时，日趋势/概览/性能直接按明细统计（日表按 UTC 日汇总），大库上会比读日表慢；长期方案见 PR 说明里的 15 分钟预聚合设计

- GIS 空间分析 `/gis/analyze` 的 `engine=java` 语义变更（mugsun-boot#48）：
  不再转交图层查询（tryOffload），整份入参——包括 `layerId` 指向的整层 `data_json`——全部载入 JVM 内存用 JTS
  分析。大图层会明显占内存、变慢，只建议用于诊断和对比。不带 `engine` 时行为不变（有 PostGIS 时缓冲 / 包含仍下沉数据库）
- GIS 米制计算的 Java 回落路径（mugsun-boot#48）：
  - 缓冲 / 距离 / 面积 / 长度改为按要素局部方位等距投影计算，不再在 Web Mercator 上直接按米算（旧版北京 500 m 缓冲实际约
    383 m）。升级后同一请求的结果会变化
  - 图层查询（半径、最近邻、缓冲）遇到算不出的要素不再让整次查询失败：半径 / 最近邻回落求几何最近点，缓冲跳过。（#48 时极区指 |纬度| > 85°；
    mugsun-boot#57 起极区照常计算，只有「缓冲包住极点」和跨 180° 经线的要素会跳过）响应新增 `skipped`（Java 分支总带，
    PostGIS 分支不带），并按「操作 + 图层」每分钟最多记一条 WARN
  - 空间分析转交图层查询时同样带回 `skipped`；命中结果里的极区 / 跨 180° 要素不计入面积 / 长度汇总，数量记在
    `metrics.metricsSkipped`
  - 分析单个几何（`/gis/analyze` 入参，或带 `engine=java`）遇算不出的几何报业务异常（mugsun-boot#57
    起只剩「缓冲包住极点」和跨 180° 经线两种）；半径 / 最近邻的查询点在极区不再报错（#48 时 |纬度| > 85° 报错，
    mugsun-boot#57 起照常计算）
  - 空几何：距离视为 +∞，缓冲为空，面积 / 长度为 0
- GIS PostGIS 路径图层缓冲（mugsun-boot#63）：横跨全经度、经度走向无法确定的面（如在 ±180 切开的极冠）
  不再静默返回丢了极冠的结果，改为跳过并计入 `skipped`，与 Java 路径一致
- GIS 库里存的跨 180° 要素（mugsun-boot#64）：bbox / intersects / contains 不再在 0° 附近误命中、
  也不再在 180° 附近（含西>东 bbox）漏命中；半径预筛越过 ±180° 时拆框；Java 路径半径对 180° 附近的面不再误判为 0 米。
  查询时识别（平面包络宽于 180° 且 `ST_ShiftLongitude` 后不宽于 180°），换到 [0, 360) 经度判断，不改存储、无迁移
- GIS 回落路径跨 180° 经线按 RFC 7946 §3.1.9 处理：要素逐部件展开成连续经度后计算距离 / 面积 / 长度，在 180°
  拆开的多部件要素按一个整体算；缓冲结果越过 180° 时用 JTS 与 [-180,180] 两侧框求交切成 MultiPolygon，不再报错或跳过。
  只有单个部件展开后仍宽于 180°（走向无法确定）时才报错 / 计入 `skipped`。视野查询 `/gis/spatial/bbox` 支持
  minLon > maxLon（RFC 7946 §5.2，跨 180° 的范围，拆成两个框查询）
- GIS 回落路径的投影与面积（mugsun-boot#57）：缓冲 / 量距改用由 GeographicLib 正反算定义的椭球方位等距投影（|纬度| ≥
  88° 以极点为原点），去掉 85° 极区限制；面积改用 GeographicLib `PolygonArea`，长度逐段测地距离求和，边都按测地线（与
  PostGIS `geography` 一致）。高纬长边要素的面积、长度、距离会与旧版（按经纬度直边）明显不同
- GIS 测地距离改用 GeographicLib-Java 2.1（MIT，Karney 算法，与 PostGIS 2.2+ `geography` 同源）
  ，替换自写的 Vincenty 和大圆回落；近对蹠点也收敛。新增第三方依赖
  `net.sf.geographiclib:GeographicLib-Java`，见 NOTICE
- 只读演示模式（`demo` profile）数据库分账号：业务库用只读账号、登录/访问/操作日志用只插入的日志账号、埋点库账号只有
  INSERT/SELECT；demo 下关闭 Flyway 与写库启动任务/定时任务，启动时校验迁移版本一致，迁移改由 owner 账号以
  `--mugsun.demo.migrate-only=true` 执行（建账号脚本见 `docs/demo/sql/demo-accounts.sql`）
  。demo 下埋点 upsert 降级为 `ON CONFLICT DO NOTHING`，会话统计只记首批，普通模式不变。demo
  下登录按「账号+IP」锁定、登录与埋点按 IP 限流（Bucket4j + Redis）、导出/SSE 并发上限（Resilience4j
  Bulkhead），关闭两步验证、短信/邮件发送、社交登录与 AI 通道，Redis 用独立 db。新增第三方依赖 Bucket4j、
  Resilience4j，见 NOTICE
- 一键全栈（`docker-compose.full.yml`）：
  `docker compose -f docker-compose.full.yml run --rm init show` 在 admin
  改过口令后只提示「初始密码已失效」，不再打印初始口令。判断方式是用初始口令校验库里 admin 当前的口令哈希；连不上库时照常显示并提示无法确认。
  secrets 卷里的 `MUGSUN_INIT_PASSWORD` 保留（后端启动守卫与重置口令仍要用）。init 镜像新增
  `postgresql16-client`、`py3-bcrypt`

### 计划

- （暂无已定条目）

## [0.1.0] - 开发中

### 新增

- 只读演示模式访问日志（B4）：`AccessLogFilter` 每个请求一行（IP、方法、路径、状态、耗时、用户、traceId；不记 query 和
  body），demo profile 下单独写 `*-access.log`，按天滚动 gzip，默认保留 200 天、
  不设总量上限（`mugsun.demo.access-log.path/max-history`），日志盘剩余空间低于
  `mugsun.demo.access-log.min-free-space`（默认 10GB，单位写 `GB` 或 `G`（也认 `GiB`、`K/KB`
  、无单位即字节，1024 进位），可带小数并向下取整到整字节，如 `10GB`/`10 G`/`1.5GB`/`512M`；只去首尾空白，`1 0GB`
  无效；超出 long 视为无法解析，解析失败回落 10GB 并 WARN，≤0 关闭告警并 WARN）时 WARN，每小时检查、只在状态变化时记录；
  `max-history` 低于 180 或无法解析时启动改用 180 并 WARN，≥180 的小数（如 `200.5`）向下取整、不会改为 180，
  超过 int 上限（含 `1E+999999999`）取 Integer.MAX_VALUE，解析或取整出错回落 180 并 WARN；
  读磁盘余量抛运行时异常（如 SecurityException）时同样进入「读不到」状态、只 WARN 一次（WARN 带上异常信息），不受
  LogCleanJob 影响；demo 下日志库清理保留期不低于 180 天。普通模式不装配、不改变
- 模块化 Spring Boot 后端：`mugsun-boot-core` / `gis` / `track` / `ai` / `server`
- Docker Compose 仅启动 PostgreSQL、Redis 等依赖；应用由 Maven 启动
- 与 `mugsun-pc`、`mugsun-track` 联调路径见 README 与文档站

[Unreleased]: https://github.com/mugsun/mugsun-boot/commits/main
[0.1.0]: https://github.com/mugsun/mugsun-boot/tree/main
