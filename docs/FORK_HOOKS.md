# Eta v4.0.3 二开集成说明

本分支面向系统级 Android Agent。[历史安装包与校验](../dist/README.md) · [多设备管理](REMOTE_DEVICES.md) · [第三方声明](THIRD_PARTY_NOTICES.md)

## 开始使用

1. 先备份原设备的数据。升级 Release 要求相同的包名和签名证书。调试包沿用官方的独立包名，数据目录也独立。
2. 打开设置中的「主动智能与记忆」，切到「长期记忆」页签，选择关闭、本地文件或 OpenViking。选择后立即生效。Mind 的独立开关位于「感知与通知设置」中的「主动心智」。
3. 在 OpenViking 设置中填写 HTTPS 服务根地址和 API Key。地址可以包含反代子路径，保留服务根路径即可。测试连接会检查 `/health` 和 `/api/v1/system/status`，不创建会话。保存后检查同步状态。
4. 共用账号时，每个客户端使用可区分的 Actor Peer。Eta 默认使用 `eta`。账号和用户空间由密钥决定，个人目录用 `viking://~/`，无需在地址或请求头中另填账号名。改地址、Peer 或凭据会隔离旧队列。新配置默认召回当前账户全部 Peer。升级时保留原先的选择。若旧版只检索当前设备，可在「高级调优」中展开「召回 peer 范围」，选择「当前账户全部 peer（all）」并保存。
5. 一般对话让服务端自行抽取记忆。明确要求保存某个事实时，可以说“请记住：我喝茶不加糖”。若要删除，先在 OpenViking 设置中开启「允许删除远程记忆」，明确指出要删的那篇记忆。已排队、已归档和已完成抽取是三个不同状态。

### 数据边界

| 长期记忆选择 | 主对话可用能力 | Mind 开启后 | 网络异常 |
| --- | --- | --- | --- |
| 关闭 | 不注入长期记忆，无本地和远程记忆工具 | 只用关注事项、提醒策略、探索简报与获准的信号源 | 不切换后端 |
| 本地文件 | `MEMORY.md` 快照、`memory_get`、`memory_write` | 可通过同一个文件读取、更新和提炼，遵守版本与来源校验 | 本地文件继续可用 |
| OpenViking | 远程开场资料、语义召回、会话采集和按权限开放的 `ov_*` 工具 | 仅跟进事项、管理提醒和研究，不使用本地长期记忆卷 | 可用已有的同账号窗口内容。缺少召回时继续任务，合规采集进入加密队列，禁止切回旧文件 |

关闭 Mind 会同时撤回 `mind_read`、`mind_update`、`mind_write_brief`、`mind_forget` 及对应提示，停止手动与后台巡航。长期记忆后端仍按上表独立工作。输入框 `@`、工具目录、转发调用、子智能体和 PromptStudio 预览都遵守相同的授权范围。运行中的任务不能继承新后端或新账号。撤销已使用的权限或切换账号后，旧上下文不能继续发往模型，重试、压缩和子智能体也会停止发送。已发出的请求无法撤回。只读子智能体没有记忆写权限。应用托管的 MCP 服务不发布这些私有工具。

- `FOCUS.md` 管理正在跟进的事项、近期动态和待办想法。`RAPPORT.md` 只管理提醒的时机、频率和方式。简报由独立的 slug 标识，删除单篇只匹配该标识。纯中文标题采用稳定摘要区分。
- 手动和自动巡航共用定向流程。被延后提炼的信号保留其来源水位，避免白天跳过后永久丢失。定向请求返回时重新核实授权。Pulse 深研只收到获准的课题，使用受限工具，不能读取本地长期记忆或向远端采集研究过程。原有对外操作审批继续保留。
- 选择关闭或 OpenViking 时，旧本地文件默认收起。点「手动管理 MEMORY.md」可查看、编辑和恢复旧文件，不会切换后端。`mind_read(all)`、大小写不同的文件别名和级联遗忘也受限制。通用文件工具和配方阻止直接访问应用私有记忆路径。自行授予的 Root 或任意脚本执行权限具有更大的系统访问能力，需按可信范围使用。
- 切换后端不会抹去旧对话、用户已保存的文件或远端历史。删除远端记忆后，本机清除该连接所有会话的冻结注入、开场资料和召回窗口，阻止删除前的在途结果写回。缓存失效标记是无正文的随机编号，清理不依赖载荷密钥。已确认目标消失或无法判断删除请求是否送达时，也会清除旧召回并如实报告请求结果。其他连接、静态指令、同步回执与待上传消息不受影响。删除记忆文件不等于清除历史会话、附件或服务器备份。

## OpenViking 0.6.0

本版走原生 HTTP API。模型代理前缀已改为 `/context`，启用 Gateway 的实例也可直接提供 `/api/v1`。Eta 自管会话，避免再让模型代理对同一对话做二次采集。如果自行另配模型代理，需自行协调两边的采集和注入范围。密钥只随目标服务的请求发送，采用 `Authorization: Bearer`，不跟随重定向。账号、服务地址、模型名称、向量维度、服务端存储和检索配置均不固化在客户端。

| 官方变更 | Eta 的处理 |
| --- | --- |
| [0.5.5](https://github.com/volcengine/OpenViking/releases/tag/v0.5.5) 静态指令与策略 | 按上下文窗口独立固定 `memories/soul.md`、`memories/identity.md`。识别原厂占位模板。新账号允许缺少 identity。读取失败的文件可单独重试。`profile.md` 和目录摘要另计预算。 |
| [0.5.6](https://github.com/volcengine/OpenViking/releases/tag/v0.5.6) 有效权限 | 列举保留 `access`。拒绝占位不注入，容器仅作遍历。遗忘从认证后的本人或当前 Peer 目录逐级核实目标，只允许单文件删除，保护画像、静态文件和索引文件。 |
| [0.5.7](https://github.com/volcengine/OpenViking/releases/tag/v0.5.7) 记忆、隐私与存储 | 沿用服务端抽取，客户端只采集有来源的输入，过滤敏感文本与工具衍生内容。存储后端和任务调度由服务端处理。 |
| [0.5.8](https://github.com/volcengine/OpenViking/releases/tag/v0.5.8) Agent 插件与 Gateway | 参考官方插件的原始查询、来源标记和结果核实。Eta 有会话生命周期回调，日常更新使用自动提交，不照搬无回调客户端的手动保存流程。 |
| [0.5.9](https://github.com/volcengine/OpenViking/releases/tag/v0.5.9) CAS、文件摘要和 grep | `with_meta=true` 从顶层 `meta.timestamp_version` 取版本。底层写入支持 `expected_timestamp_version`，包括 0。缺失或版本不匹配时的 409 不盲重试。未给模型增加任意文件写入口。文件 L0 只取自身 L2 摘要。文本读取拦截常见二进制后缀。grep 拒绝跨行模式，支持 `strict`、文件匹配和大小。 |
| [0.5.10](https://github.com/volcengine/OpenViking/releases/tag/v0.5.10) 检索结果与凭据 | 保留文件大小、分页和标签信息。采用单一鉴权头，不依赖旧版 MCP 工具集或目录 TTL。 |
| [0.6.0](https://github.com/volcengine/OpenViking/releases/tag/v0.6.0) 会话图片、上下文检索与接口移除 | 使用 `POST /api/v1/search/search` 的 `mode=context`。不调用已移除的 `search/recall`、`rules/compile`、`content/ensure_directory_index`、`stats/memories`。不发送内容写入或技能接口已弃用的 `timeout` 参数。 |

### 检索、采集与费用

- 自动召回默认 `peer_scope=all`。阈值默认为 0.10，可在 0.05 至 0.10 之间调节，旧配置读取时限制在该区间。服务端重排器仍可再次过滤。上下文检索用 `max_tokens` 控制长度，不混入路径或全文参数。尚未创建会话时不做会话扩展或历史去重。已有会话带 `session_id`，支持用途、扩展、改写和 URI 排除。优先使用服务端 digest，`no_relevant` 不注入。带路径、日期和标签的定向检索用 `search/find`，未指定路径时资源范围包含个人和共享资源。
- 开场请求并发执行，共享同一截止时间。开场资料和召回内容只在原连接与上下文窗口内使用。已完成的压缩开启新窗口。记忆内容是待核实的上下文，不能扩大工具权限。PromptStudio 预览只读现有缓存，不主动联网。页面退出或配置改变会丢弃上次预览。整段编辑模式把本地记忆、OpenViking 和 Mind 留在独立分段，避免把当前记忆内容写成永久提示词。旧整段文本中能识别的自动生成记忆块只在预览和请求时剔除。用户自定义的其他文字、原始预设和版本历史继续保留。
- 正常对话在完成时把经过来源检查和脱敏的消息入队。工具输出、唤醒截图和子智能体的独立运行不会被当作用户输入采集。助手回复可单独关闭。显式保存只取本轮用户明确要求保存的原话，使用独立的优先提交与同源回执，避免和自动采集重复。短暂网络故障自动退避重试，无人工核对队列。鉴权、协议或密钥问题需要修复配置。
- 默认按 8 个轮次、约 6,000 个令牌或 5 分钟空闲触发归档。普通提交有最短间隔。活跃会话到达阈值时可保留最近两条，手动同步、窗口关闭和显式保存可提早提交。归档成功与抽取任务分开跟踪。客户端使用以序号为准的保留方式，未默认开启会改变归档边界的 `turn_budget` 或重置上下文。加密本地队列允许使用移动网络，受 Android 后台调度限制。断线重试属于至少一次投递，无法保证服务端在断线前一定没有收到请求。
- 图片记忆默认关闭。开启自动采集并选择图片后，每轮只处理主聊天中手动附加、可重编码的图片，最多两张，JPEG 长边上限 640 像素、每张 72 KiB。服务端按 `parts.image_url` 持久化。远端图片引用只允许视觉模型按需读取规范的 `viking://buckets/user/…/memory/…` 地址，下载限制 2 MiB，拒绝临时上传路径和任意外部 URL。关闭采集不会删除此前已经提交的图片。
- 4096 维向量、重排、查询规划、输出语言、自定义提取模板、技能提炼、Agent 演进和加密存储都由 OpenViking 管理。Eta 不依赖 Watch 调度。对接生产服务前应按自己的数据授权和模型成本调整开关。

[检索 API](https://github.com/volcengine/OpenViking/blob/v0.6.0/docs/zh/reference/api/retrieval.md) · [会话 API](https://github.com/volcengine/OpenViking/blob/v0.6.0/docs/zh/reference/api/sessions.md) · [内容 API](https://github.com/volcengine/OpenViking/blob/v0.6.0/docs/zh/reference/api/content.md) · [文件系统](https://github.com/volcengine/OpenViking/blob/v0.6.0/docs/zh/reference/api/filesystem.md) · [记忆](https://github.com/volcengine/OpenViking/blob/v0.6.0/docs/zh/reference/api/memory.md) · [Gateway](https://github.com/volcengine/OpenViking/blob/v0.6.0/docs/zh/reference/api/gateway.md) · [官方记忆提示](https://github.com/volcengine/OpenViking/blob/v0.6.0/agent-plugins/skills/openviking-memory/SKILL.md) · [Python SDK](https://github.com/volcengine/OpenViking/blob/v0.6.0/sdk/python/openviking_sdk/client.py)

## 合并依据与保留项

基底为官方 [9ab14c1bd](https://github.com/Mangi-11/Eta/commit/9ab14c1bd)，包含从 `043e9e955` 以来的 29 个提交。二开参考为 [29f32b376](https://github.com/guhfvbj/Eta/commit/29f32b376)。沿用 `version.properties` 和 Release 包名 `io.github.mangi.eta`。两个版本的工作可用以下命令独立核对。

```sh
git log --oneline --reverse 043e9e955..9ab14c1bd
git diff --name-status 043e9e955 29f32b376
git diff --stat 9ab14c1bd HEAD -- app/src
```

| 范围 | 使用官方实现 | 保留的二开扩展 |
| --- | --- | --- |
| Agent 与模型 | 模型目录默认值、连接池、推理能力解析、错误分类和重试状态 | 模型级输出上限、自定义请求体合并、上下文预算和压缩冷却、旧工具输出折叠、防重复读取、稳定前缀与运行检查点、并行读结果顺序及用量统计 |
| 交互与设备 | 输入框斜杠命令和引用、对话时间线、菜单和预测性返回、语音浮层、Magpie、AppFunctions、ColorOS DMP、Root 挂载处理 | 远程设备管理、离线 GCJ-02 转换、文件分页与字节级编辑、长历史分页、后台任务消息与唤醒续接 |
| 工具与扩展 | MCP 授权与直接投影、技能安装和损坏技能隔离、系统定时任务 | 按组或搜索加载工具、MCP 延迟公开、自建工具配方和分享、仅向 GitHub API 提供已配置凭据、已配对设备的受控 SSH 工具 |
| 提示词和记忆 | Mind 关注事项、多源感知、主动深研与审批、原生本地记忆 | 三态长期记忆、OpenViking、PromptStudio 分段预览与预设、可选的脱敏请求快照、配方与提示词备份 |
| 终端与构建 | 默认 Alpine、终端跟随、`su -mm`、官方 Debug 后缀、版本及 CI | 备用屏触控滚动、长按选择复制、前台任务转后台、输出环形缓冲、连接恢复与通知回退 |

## 数据库升级与备份

新库为 Room v40。官方与旧二开的 v38 结构不同，二开的两个 v39 也有结构冲突。Android 应用版本仍为 4.0.3，数据库版本独立递增。迁移在 SQLite 事务内按表、列和索引判断缺项。现有模型上下文窗口、输出上限和普通会话数据沿用原值。新建模型使用官方目录默认值。

| 来源 | 迁移内容 |
| --- | --- |
| 官方 v6、v30 | 顺序执行尚未完成的官方步骤。大字段按段搬迁。补项目、来源、输出上限、Mind、运行状态和 OpenViking。 |
| 官方 v37、v38 | 保留已有 Mind 水位、抑制记录、主动推送与审批数据。按需建立缺少的表和字段。 |
| 旧二开 v31、v32 | 修复版本号碰撞跳过的列、项目索引与输出上限。先清理旧个人助理的从属记录，保留普通记录。 |
| 旧二开 v37、v38 | 保留运行检查点与六张 OpenViking 表，补齐 Mind 表、输出覆盖字段及清理触发器。 |
| 二开 v39 `d626f0bed` | 清理旧绑定、改写记录和已退役的表列，保留普通历史、Mind 与 OpenViking 数据。 |
| 二开 v39 `f38dfbad1` | 保留已清理的表结构和已分块的内容，修复遗漏的超长字段。 |

### 修复 4.0.3 覆盖安装后无法启动

`d626f0bed` 的 Room 标识为 `4245a735e078a4359dd7289802cbb65a`，`f38dfbad1` 为 `a797b5a18d2d956fdb665c852414233f`。两者均为 v39，用后者覆盖前者时，Room 会跳过升级并在验证标识时抛出异常。v40 注册了 `MIGRATION_39_40`，让两种旧库都经过 Room 的事务和结构校验。v40 的实体与 `f38dfbad1` 相同，因此校验成功后 Room 写入的标识仍为 `a797b5a18d2d956fdb665c852414233f`。无需手动修改 `room_master_table` 或清除应用数据。

迁移在 SQLite 内按列复制需要清理的表及其从表，保留行标识、自增序号、索引和触发器。可见对话按普通历史保留，作废旧绑定的运行前缀并记录已读水位，防止回扫。缺少迁移路径、版本超前、遇到未知列或结构校验失败时保留原库。遇到无法打开的旧库，请保留应用数据，切勿卸载或清除存储。

存量长消息、运行检查点、运行中和归档的事件、MCP 工具与子智能体字段在 SQLite 内按 UTF-8 边界分块。每段最多 8192 字节，避免长正文占满单个 CursorWindow。迁移核对分块字节总数，按 UTF-16 长度生成引用，只替换对应内联大字段留下的过期分块。

**数据库原地升级与手动导入备份的范围不同。** 原地升级保留模型、对话、消息、MCP、定时任务、Mind 以及 OpenViking 的会话、发件队列、操作记录、冻结注入、缓存和同步状态。用户导出的 JSON 延续官方备份范围并包含配方和提示词配置，可能含模型服务商 API Key 和旧本地记忆，请妥善保管。导入忽略旧扩展字段，停用当前 OpenViking 同步并清除其本机队列和缓存，不删除远端资料。有活动同步租约时拒绝清理。导入不会自动启用备份中的本地记忆，导出时停用的文件仅供手动管理。Mind 的历史会话水位在恢复后前移。

## 独立验证

除仓库单元测试外，本次还用以下历史提交各自的 Room 实体和数据库声明，经 KSP 分别生成建表 SQL。每个样本先写入旧结构，关闭文件后再交给新版正式的打开路径，避免只用新版迁移脚本构造输入。

| 版本 | 官方提交 | 二开提交 |
| --- | --- | --- |
| v6 | `bc7d31e68` | — |
| v30 | `26e98351c` | — |
| v31 | — | `9bfa9bbef` |
| v32 | — | `4c2f032d2` |
| v37 | `043e9e955` | `c78f1a84c` |
| v38 | `9ab14c1bd` | `29f32b376` |
| v39 | — | `d626f0bed`、`f38dfbad1` |

十个库均通过 Room 结构验证、SQLite 完整性与外键检查。各版本样本都有含中文和表情的 390 万字节消息。另按原版本支持范围写入大于 2 MiB 的 MCP 工具清单和运行状态、模型配置、定时任务、Mind 数据和六张 OpenViking 表记录。迁移后通过 DAO 回读长字段，核对行数和删除触发器。未知版本、异常结构回滚另有仓库内单测。

在 Android 17 系统模拟器（API 37、x86_64、SQLite 3.50.6）上，独立测试程序直接调用应用的 `EtaDatabase.openDatabase`。先用 `f38dfbad1` 复现旧版 v39 的标识冲突，确认失败后原库仍为 v39，再用修复版打开同一个文件。十份历史样本均升级至 v40，两份 v39 样本关闭后再次打开也通过了校验。该测试覆盖数据库启动路径，未安装整包或访问用户设备。

同一模拟器上，分别在两种 v39 样本的消息表中加入未知列，验证迁移中途失败和最终结构校验失败都能回滚。另将两份样本的版本号分别改为 v5 和 v41，确认拒绝打开。四次失败后取回数据库，逐表比对结构和每一行内容，原有数据、版本和 Room 标识均保持不变。

另外用 `29f32b376` 的请求模型、发件队列和缓存代码生成加密记录，分别写入四个旧二开版本的六张表。每份样本有两条处于发送中状态的消息和一条待发消息。升级后用原测试密钥解密，旧消息、会话标识、冻结内容和静态指令均可读。v31、v32、v37 用测试接收器校验顺序和条数。v38 经 HTTPS 发给 0.6.0 实例，三条消息全部确认、归档并完成抽取，另一个客户端成功读回偏好。该项验证假定设备保有原密钥，不能恢复已丢失的 Android Keystore 密钥。

本次 OpenViking 联调在隔离的本地实例完成，Kotlin 客户端经带路径前缀的 HTTPS 反代访问启用 API Key、Gateway、加密、原生队列和本地存储的 0.6.0 服务。30 项接口检查覆盖上下文召回、访问权限、时间戳冲突、文件读写、图片引用与删除等。独立的队列联调使用真实 Room 和测试用 AES-GCM 密钥。8 轮对话产生 16 条消息，自动归档 14 条并保留末尾 2 条，补交后抽取水位到 16。第二个 Actor Peer 成功读取同一偏好、检索并按图片 URI 取回原始 JPEG。

针对同一条已抽取的偏好，分别测试了正常收到删除响应和服务端已删除、客户端丢失响应两种情况。两次测试各只发送一次删除请求。第二个客户端回读目标均得到 404。该连接两个上下文窗口的冻结内容已清除，窗口内的静态指令、其他连接的缓存与会话账本均保留。丢失响应时仍向调用者报告网络异常。

模型采用模拟响应，包括 4096 维嵌入、重排、规划与抽取。该结果只验证协议与状态变化，没有对生产数据或实际模型质量作评估。

## 复验

在支持 POSIX 的主机上，使用项目 Gradle Wrapper、JDK 25、Android SDK 37.2 和项目指定的 NDK。全量测试应同时包含两个构建类型和全部 POSIX 用例。

```sh
./gradlew -Pandroid.onlyEnableUnitTestForTheTestedBuildType=false -Peta.excludePosixTests=false \
  :app:testDebugUnitTest :app:testReleaseUnitTest
./gradlew :app:lintDebug :app:lintRelease :app:assembleDebug :app:assembleRelease
```

回归重点为 `MemoryPolicyTest`、`MindSignalAndPlannerGateTest`、`ProactiveActionGateTest`、`PrivateMemoryFilesTest`、`OpenViking*Test`、`EtaBackupRepositoryTest`、`EtaDatabaseMigrationTest` 与 `UpgradePayloadTest`。测试覆盖后端和 Mind 的六种组合、关停与切换、代理请求边界、图片重试、旧备份、十条升级路径和未知版本拒绝。[dist](../dist/README.md) 中的历史安装包仍为 v39，未包含当前源码修复。
