# UC-005 实施计划与结果

| 项目 | 内容 |
| --- | --- |
| 日期 | 2026-12-01 |
| 规格 | [已确认范围](2026-12-01-01-overall-spec.md) |
| 状态 | 实现及离线/回环验证完成；无真实云端效果结论 |
| 分支 | main；不提交、不推送 |

## 1. 保护与执行

实际项目位于 D:\BYS\RAG\RAG\RAG。16项本机配置/用户脚本/资料基线存于私有.local/uc005-baseline.json。两份现有API Key不得打印或覆盖；本轮只新增YAML配置块。保留setup修改、修复脚本、test、嵌套RAG和UC-004离线运行。

## 2. 子任务

| 任务 | 写入边界 | 依赖 | 验证 |
| --- | --- | --- | --- |
| T-01 关键词BM25索引 | KeywordIndex.java、KeywordIndexTest.java、pom.xml | Source记录 | 真实Lucene、中文/编号/数值、懒加载/失效/并发/关闭 |
| T-02 百炼排序适配 | RerankProperties.java、DashScopeReranker.java、RerankerProtocolTest.java | Reranker共享契约 | 本机HTTP协议及坏响应、预算/超时/脱敏 |
| T-03 混合检索与集成 | RetrievalProperties/Service、RagService/Repository、ModelGateway/LangChainGateway、新集成测试 | T01/T02契约 | RRF、候选扩充、状态门禁、降级、幂等与上下文 |
| T-04 主agent集成验收 | 共享契约、YAML、说明、定向离线验证、安全扫描、文档 | 全部 | 后端全量测试、两端构建、保护摘要、链接与diff |

共享工作区，文件边界不重叠；主agent负责共享契约、配置、编排、审查和最终集成，不并发覆盖各实现文件。API和两个前端不变，不执行迁移或真实模型调用。

## 3. 实际结果

已完成全部四个任务。生产Spring调用新的七参数构造器；旧五/六参数构造器仍明确保留VECTOR，用于UC-004冻结基线与旧测试。ModelGateway增加有界候选数重载；真实LangChainGateway已验证线协议n_results=20与默认5、原minScore过滤仍有效。新增RagRepository.readySources只读加载READY/未删除正文。

KeywordIndex使用Lucene9.12.3、SmartChineseAnalyzer和BM25，额外为完整ASCII编号/数值增加权重；内存懒加载、同代只重建一次、读/失效/关闭同步。坏构建不发布快照，失效后失败不使用旧快照；下次可重试。

RetrievalService按块ID去重、状态复核、等权RRF、融合最多30、完整排序后最多5块；不可变trace区分两路、融合分数、排序与实际上下文。Reranker专用native HTTP协议，独立endpoint/Key，响应索引与分数严格检查，整次失败退回完整融合序列；安全Failure代码保留，未知异常只写通用代码。

RagService在导入READY、请求删除与启动恢复时持写锁失效缓存；问答仍持读锁到最终引用复核。HTTP形状和两个前端代码不变，无新增数据库迁移，不重切/重向量化旧资料。

## 4. 运行配置与安全准备

已在application.yml仅新增retrieval/rerank配置块；解析后移除新增块，全部旧配置与修改前相等，两个旧Key保持不变。排序Key与endpoint留空，不擅自复用或调用云端。更新安全扫描器识别嵌套排序Key、RERANK_API_KEY并覆盖UC005报告；自测9项通过。

发现启动脚本原环境清理未涵盖RAG_RETRIEVAL/RAG_RERANK，因此同步扩充scripts/Common.ps1的模型环境清理规则，app.env仍仅允许基础设施项，不引入新模型凭据加载来源。tests/cloud-startup.ps1新增这些变量的隔离断言，实际74项通过；使用临时副本及命令替身，没有读真实app.env或启动服务。

执行代理：T01 Harvey、T02 Lorentz、T03 Linnaeus。主agent负责共享Reranker契约及上述配置、脚本、安全检查、文档和后续集成审查。现有用户setup修改未覆盖。

## 5. 主agent实际验证

| 检查 | 命令与范围 | 实际结果 |
| --- | --- | --- |
| 后端全量打包 | backend目录，清除REAL_API_TEST_URL后 `mvn -q package` | 退出0；369项，368通过、1项真实服务测试显式跳过；JAR生成 |
| 中文BM25 | KeywordIndexTest | 16通过：中文、编号/日期/费用、真实BM25、同文多块、并发、失效及失败重试 |
| 排序HTTP | RerankerProtocolTest | 114通过：Bearer/native JSON、覆盖/索引/分数、重复键/尾随数据、超时含慢body、响应限额、无重定向/重试、IPv6回环、错误脱敏 |
| 融合与降级 | RetrievalServiceTest | 27通过：RRF公式/去重/平分、候选上限与30→5、状态过滤、单路/双路故障、空候选、完整排序与坏响应整体回退、安全原因 |
| 生产流程集成 | HybridRetrievalIntegrationTest | 12通过：Spring实际构造器、H2/Flyway、真实Lucene、改写问题传递、导入/删除/恢复失效、读写锁、预算、引用复核、会话重放、真实SDK回环Chroma20/5 |
| YAML绑定 | RetrievalConfigurationTest | 2通过；隔离全部真实Key，仅验证新配置绑定、独立排序配置与未配置不发请求 |
| 问答前端 | npm test、npm run build | 34项通过、生产构建通过 |
| 文档前端 | npm test、npm run build | 19项通过、生产构建通过 |
| 启动隔离 | pwsh -NoProfile -File tests/cloud-startup.ps1 | 74断言通过，未启动真实服务 |
| 泄漏扫描器 | python tests/security-check.py --self-test | 9项通过，含嵌套排序Key与环境Key |
| 冻结数据 | python evaluation/validate_dataset.py | 原UC-004全部冻结文件、证据及哈希未变 |
| 独立只读审查 | Goodall审阅规格与9个核心源文件 | 未发现可操作缺陷；静态审查，不代替执行验证 |

本机摘要保存在 `.local/test-results/uc005/verification.json`，包含新增suite哈希、执行范围和限制；详细日志在 `.local/uc005-package.log`、`uc005-*-test.log`、`uc005-*-build.log`、`uc005-startup.log`。这些本机运行产物不纳入Git。

曾发现新增上下文预算测试夹具单块过长，造成0块可放入预算；已把夹具调整为650码点，确保符合生产800上限且能验证“完整块保留、预算减少块数”。未放宽生产预算或跳过测试。

## 6. 定向样本与效果边界

真实Lucene测试验证中文“融资担保”、编号LQ-3与LQ-30、日期与费率等可区分。集成样本ZX-2048在向量替身不返回候选时，可由真实关键词路找到并进入回答；融合测试让两路各有独有块及共同块，检查共同块RRF加分。排序测试返回受控顺序，确认全部30候选参与排序且最终Top5来自完整重排，而不是原Top5重排。

这些是工程机制和协议正确性样本，不是真实语义模型的效果实验。未发起Qwen、DeepSeek、Reranker厂商请求，新增云端费用为0；不引用UC-004的57.42%→68.88%来证明本轮提升，不生成虚假的新准确率。下一轮若评质量，需要单独准备冻结验证集与费用授权。

## 7. 交付、保护与风险

15项原有脚本/测试资料/数据库/向量文件内容摘要一致；移除本次新增YAML块后，原始YAML字节哈希也一致，两个旧Key未改。新排序Key与endpoint为空；配置后重建/重启才会真实排序，目前运行意图是HYBRID但排序按RRF降级。未启动日常服务、未执行数据库迁移或资料重建；原有Chroma虚拟环境路径问题不在本轮修复范围。

已同步系统架构第4节及架构索引、根README、backend/README、API契约、启动指南、tests/README和.env.example说明。未改PPT、前端业务代码、原UC-004实验输出或用户setup/修复脚本。留在main，无commit/push。

主要风险：内存索引首次/失效后需完整加载READY正文，较大知识库会增加延迟与内存；不支持多实例及外部SQL改动自动失效。关键词相关不等于语义上足够支持答案，更多召回也可能增加噪声，需真实评测。RRF参数与候选数尚未做质量调参；排序字节预算保守，长中文问题可能跳过排序。单路故障降级和排序失败仅在日志/内部trace反映，公开HTTP不新增诊断字段。真实百炼业务空间地址、模型权限和效果未验证。

回滚设 `rag.retrieval.mode=VECTOR` 和 `rag.rerank.enabled=false` 后重建重启；不需删文档、向量或数据库列。包含真实Key的YAML及JAR不可分享；本次未获提交授权。

最终交付检查：安全扫描覆盖178个产物/日志/评测/本轮文档文件，无已配置凭据泄漏；5个UC文档包的结构与相对链接检查通过。git diff --check对本轮修改通过，排除含Key的YAML及用户原有setup文件；YAML改动另以原始字节摘要验证。本地main未新增提交，暂存区为空。

## 8. 后续本地启动与仓库发布

2026-12-01完成本地启动处理：重建引用旧电脑Python路径的Chroma环境；下载超时后延长等待并重试安装；备份本机MySQL配置后修正旧目录。数据库已有V1、V2业务表，但迁移记录只有失败的V1；核对表结构并完整备份数据库后，为现有结构建立V2基线并应用V3。文档与分块保留，启动后核对为2份文档、167个分块。两个前端、后端存活接口及Chroma心跳均返回HTTP 200。此处记录实际启动结果，不表示进行了新增检索或排序的真实质量评测。

上述环境、数据库配置、备份与修复工具位于本机`.local`，不进入Git。当前运行配置仍为RULE切块、HYBRID检索；排序地址和Key为空，使用RRF回退。公开问答和文档界面没有新增排序诊断面板。

用户随后授权将本次代码与配套文档直接提交到原仓库main，不新建分支，并明确排除`D:\BYS\RAG\presentation`全部内容。前文“未获提交授权”“不提交、不推送”记录的是实施交付时的状态，不限制本次授权后的发布。

发布范围为UC-005代码、配置模板、测试和项目文档。Git暂存版本的生成、向量与排序Key统一置空；本机原始`application.yml`及其真实Key保持不变。提交前核对完整暂存树，排除本机环境、数据库、日志、依赖、构建产物、三个旧离线运行、嵌套仓库、个人test资料和既有本机修复脚本。提交与推送结果以实际Git执行结果为准。
