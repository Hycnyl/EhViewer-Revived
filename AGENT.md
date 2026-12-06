# EhViewer Revived 开发约定

本文件集中维护开发规则、经维护者确认的经验及构建入口。不要散建交付记录、验证报告或临时开发文档。测试结果放在 Actions 日志、Artifact 和 Release 说明中。每轮结束清理本轮生成的临时文件、过期安装包及临时测试材料。

长程任务或包含大量子任务时，每完成一个阶段或关键节点，都须在本文件的临时进度章节记录已完成事项、当前状态、关键提交/Actions 链接和下一步，便于中断后恢复。任务全部完成后删除整个临时进度章节，仅保留本条持久规则；记录不得包含密钥或密码。

验证优先放到 GitHub Actions 或同类 CI；本地仅执行必要的开发操作、私钥签名和难以交由 CI 的定向诊断。按本轮改动选择检查范围，UI、签名和构建变更优先验证布局、构建、签名及安装，不重复运行无关功能或业务逻辑检查。历史发布验证流程不构成每轮必须重跑全部场景的要求。

- 由主代理负责核心任务。减少不必要的子代理调用，仅在分工有明确收益时使用。不得将核心任务交给能力较低的模型。
- 以任务的验收目标为准。遇阻先调查原因，尝试可行的修复或替代路径，并继续可独立推进的工作。只有确认无法独立完成剩余步骤时，才暂停并说明已尝试的方法及所需帮助，例如请维护者恢复签名密钥。

## 基线与发布

- 功能源自 `Hycnyl/EhViewer` 的 `v1.17.8`，对应清理后的提交 `92923877ef671e33aa56f69688daa46af6e59ec6`；新仓库独立起始，不继承旧 Git 历史。四种语言 README 继承旧仓库最新的用户文档与完整素材引用，保留 LICENSE、NOTICE 和源码版权说明。
- 应用名保持 `EhViewer`，正式包名保持 `moe.hycnyl.ehviewer`。当前正式版本为 `1.17.39` / `180114`，上个正式版为 `1.17.38` / `180113`，接续旧版 `1.17.8` / `180083` 和 `1.17.9` / `180084`。后续沿用版本体系，版本码递增。
- 任何实际影响用户的改动完成后，除非维护者明确禁止，都须提升 versionName/versionCode，使用 GitHub Actions 发布正式 Release；提供 universal、arm64-v8a、armeabi-v7a、x86_64、x86 五种 APK，并附简短变更说明与 SHA-256 校验和。不得使用 `[skip ci]` 绕过这条规则。
- README 保持简洁，变更通常只在“变更”章节简要记录；允许修正仓库链接、安装要求和迁移说明。不得随意重写其余内容或丢失截图、素材和致谢。
- 单轮只改一个目标不是硬性限制。缓存导出、下载恢复和归档格式继承 1.17.8 的当前行为，维护者没有将其固化为不可修改的长期规则。
- 原初始化未继承旧测试和基准模块。维护者随后明确要求恢复 Benchmark、Baseline Profile 自动生成与合并，并新增离线阅读器采集及独立 FrameTimingMetric 场景；按新需求维护这些有效检查，其他历史一次性测试材料仍不继承。

## 兼容性与组件选择

- 正式版以 Min SDK 26、Target SDK 36 为兼容基准，允许提高编译 SDK。尽可能保留低版本 Android 兼容性。
- 工具链优先采用可兼容的新版稳定组件；UI 及相关组件可以采用 Alpha/Beta/预览版。数据库、网络、缓存、编解码等功能相关组件优先稳定性。
- 组件升级若出现局部兼容问题可修复；若需大范围改变应用行为，停止该构建尝试，先回退到可兼容的最高版本并向维护者说明、询问。

- 界面新增或调整时，所有元素默认使用与当前色彩风格匹配的 Material 动态配色。有关色彩的要求默认按动态配色实现，只有维护者明确要求绝对色值时才使用固定颜色。

## 经确认继承的经验

- 文件导出先暂存、校验长度/CRC，再提交。SAF 不支持原子重命名时使用未完成标记。失败清理仅限本轮未提交产物，不删除源文件或已经安全提交的结果。（参考旧 `docs/CACHE_RESCUE.md`，经维护者确认）
- 优先兼容现有数据库和设置键。阅读缓存沿用 `read_cache_size_2` 的 Int MB 配置，先转 Long 再计算字节；不因改变容量而迁移或清空缓存，复用原有重启生效流程。（参考旧 `docs/DELIVERY-1.15.3.md`，经维护者确认）
- 如实区分静态检查、编译、JVM 测试、模拟器与真机/SAF 验证。未实际执行不得标记通过，构建通过不能替代功能验收。（参考旧交付记录，经维护者确认）
- 新增文案优先完整覆盖英文和简繁中文，校对格式占位符及回退；其他已有语言尽量同步。（参考旧 `docs/DELIVERY-1.15.3.md`，经维护者确认）

## 签名与迁移

- 正式证书 SHA-256：`67afb9dab5d2234ed83bc3dd8c13faaeadf4940be0a6749e0aafb9ae9e8e143f`。正式包使用这张证书的 V2 和 V3 签名；不使用旧公开私钥，不携带旧轮换链。不生成临时替代证书，密钥缺失时恢复维护者备份。
- 密钥、密码与备份不得进入 Git、日志、Artifact 或 Release。当前本地保管目录为 `/workspace/.ehviewer-revived-signing`，目录权限 0700，文件 0600；工作区或环境删除前必须由维护者保有独立备份。
- 本地 CLI 凭据失效时，可从已授权的 GitHub 连接器提交源码，将受限的远程操作交给最小权限的一次性 Actions，完成后删除临时分支和流程文件。不得打印或转存访问令牌。
- CI 为已构建的历史 SHA 创建新草稿时，可先保留一个指向该 SHA 的临时来源分支头，避免 GitHub 对非分支顶端目标的 403；发布后删除该分支，正式标签始终指向真实 APK 构建提交。
- 旧 1.17.9 已使用同一张新证书，可以直接覆盖安装。旧 1.17.8 及更早版本使用不同签名：Android 13+ 可先安装旧仓库的 1.17.9，再升级 Revived；Android 8–12 须先导出备份、卸载旧版、再安装并导入。设置/数据库备份不包含全部图片；卸载前，须把备份、下载和缓存导出文件复制到应用私有目录（如 Android/data/moe.hycnyl.ehviewer）之外，确认后再卸载。新装后重新授权下载目录并导入备份。

### 使用 Actions Secrets 签名和发布

1. 从成功的 `build.yml` 运行取得 `unsigned-release-<源码 SHA>`。核对运行所属仓库、源码提交、Artifact ID 与下载文件的 SHA-256。以该源码提交作为 `source_commit`，准备同一提交的版本草稿。
2. 在受信任的签名作业中设置 `umask 077`，在 `RUNNER_TEMP` 建立 0700 私有目录。将 **`EHVIEWER_KEYSTORE_B64`** 解码为 `release.p12`，将 **`EHVIEWER_STORE_PASSWORD`** 按 Base64 解码并解析为完整的 `credentials.json`。从 JSON 读取 `storePassword` 和 `keyPassword`，用上面的证书指纹在密钥库中确认私钥条目，将实际别名填入签名工具所读的 `keyAlias`。两个文件均为 0600。维护者在 GitHub 仓库设置中管理这两个 Secret。
3. 在实际构建提交上运行 `python3 tools/release.py sign --input <未签名目录> --output <新输出目录> --vault <私有目录>`。该命令核对证书并签出五个 V2/V3 APK。用 `python3 tools/release.py verify --input <已签名目录>` 和 Build Tools 36 的 `apksigner verify` 复核。私有目录在 `if: always()` 步骤中删除。
4. 仅打包五个 APK、`release-info.json` 和 `SHA256SUMS.txt`。将公开 ZIP 作为 Git blob 交接，需要分片时每片最多 3 MiB，并使用 `ehviewer-release-parts-v1` 清单。手动触发 `main` 的 `release.yml`，传入 `tag`、`source_commit`、`signed_blob`（ZIP 或清单的 Git SHA）和 `bundle_sha256`（完整 ZIP 的 SHA-256）。该工作流接收已签名文件，核验后上传草稿、验证安装和覆盖升级、发布并校验公开下载。

1.17.19 的签名作业在一次性分支运行。下次用 Secrets 签名时，可参照固定提交中的实现，替换版本、构建运行、Artifact、摘要和草稿等本次发布参数。主分支的常设入口是 `build.yml` 和 `release.yml`。本地私有目录可用时，也可用同一签名命令交接七个公开文件。[签名实现](https://github.com/Hycnyl/EhViewer-Revived/blob/f4921448e9c8c6b44eb34b50c6ffe4932e268b26/.github/workflows/recover-release-1.17.19.yml) · [签名运行](https://github.com/Hycnyl/EhViewer-Revived/actions/runs/44671841242) · [正式发布运行](https://github.com/Hycnyl/EhViewer-Revived/actions/runs/44671922847)

## 构建入口

- 构建：`./gradlew :app:assembleDefaultRelease --max-workers=2 -Pkotlin.compiler.execution.strategy=in-process`。正式构建没有 Gradle signingConfig，不需要签名凭据。
- 打包：`python3 tools/release.py package --input app/build/outputs/apk/default/release --output delivery`。
- 本地签名：`python3 tools/release.py sign --input <Actions未签名产物目录> --output <新输出目录> --vault /workspace/.ehviewer-revived-signing`。设置 ANDROID_HOME；使用已安装的固定版 Build Tools。
- 公开产物复核：`python3 tools/release.py verify --input <已签名产物目录>`。来源提交、版本、包名、SDK、原生 ABI、ZIP CRC、16 KiB ZIP 对齐、证书及 V2/V3 均须匹配。
- Release CI 使用 API 35 离线场景执行 `:app:generateBaselineProfile -PbuildAbis=x86_64`，检查两套阅读器覆盖后再组装全部正式 ABI。生成文本存于 Git 忽略的 `app/src/main/generated/baselineProfiles/`，正式包须包含非空 `assets/dexopt/baseline.prof` 和 `.profm`。开发构建默认不启动模拟器，需要自动采集时显式 `-PgenerateBaselineProfile=true`。
- 维护者明确要求快速发布、工具链及核心阅读路径未变时，可通过 build.yml 的 `reuse_profile_run` 复用最新正式版成功构建中的 Profile 文本；CI 核对来源、构建配置和 Artifact 摘要后，按当前 DEX 重新编译。release.yml 的 `quick_release=true` 将设备检查缩为 API 33 安装/升级并省略可选 UI 套件，保留五包构建、来源、签名及公开下载完整性验证；默认流程仍自动重新采集并使用常规检查范围。
- Baseline Profile 1.5 会在 finalizeDsl 中复制原 Release manifest；benchmark/nonMinified 变体的专用 overlay 必须在其后配置。测试内容只进入独立 `.benchmark` 包，正式 APK 不含夹具入口。采集端 `Rule.collect` 的 `filterPredicate` 必须排除整个夹具包，不能仅依赖 consumer filter：Startup 规则可能在后续合并时重新进入 Baseline。
- 帧测试按六个独立矩阵作业执行，每场景使用全新 AVD、关闭 Wi-Fi/移动网络并加载固定本地内容，以 CompilationMode.Full 各测量三次；版本/依赖/内容/构建配置一致后再对比。runtime-tracing 1.13 使用 Tracing 2.0/tracing-wire；仅在 benchmarkRelease 显式 -PtraceCompose=true 时引入（performance.yml 的 trace_compose 选项）。Macrobenchmark 1.5 会自动连接此依赖，但其写出在软件模拟器中复现偶发 60 秒超时，默认 Frame 测量仅用标准系统 Perfetto，详细 Compose 追踪按需开启。不要启用仅对应旧 tracing-perfetto 的 perfettoSdkTracing 开关。高开销的重组状态读写追踪只用于必要定向诊断。
- ProfileInstaller 保持官方最新稳定版 1.4.1（V015_S 向前兼容）；发布设备检查实际调用安装 receiver，并要求成功转码/写入 Profile。帧数据附原始 JSON/Perfetto，软件渲染模拟器不得被描述为真机 FPS 或硬件 GPU 验证。
- APK 根目录的标准 Kotlin 工具元数据由 `GenerateKotlinToolingMetadataTask` 从实际 KGP、Gradle 和 Java 编译配置生成，通过 `ScopedArtifact.JAVA_RES` 随每个变体打包，供 LibChecker 等工具识别。Java 字段表示 compileOptions 的源码/字节码兼容级别。


## 当前工具链与升级取舍

版本经官方 Maven 元数据、SDK 仓库及上游 Release 核对后固定，禁止使用动态版本。工具链和 UI 的升级不作为修改数据库、网络协议或用户文件格式的理由。

| 组件 | 1.17.8 基线 → Revived | 取舍 |
| --- | --- | --- |
| JDK | 本环境 21.0.9 → 21.0.13+9 | 使用有安全修复的 JDK 21；保持 JVM 目标和 Android 脱糖兼容 |
| Gradle / AGP | 9.2.1 / 8.13.2 → 9.8.2 / 9.5.0 | 稳定版；同步迁移 AGP 内建 Kotlin 和 KMP DSL，固定 Wrapper SHA-256 |
| Kotlin / KSP | 2.3.0 / 2.3.4 → 2.4.21 / 2.3.13 | 稳定版；Compose 编译插件与 Kotlin 同版本 |
| 编译 SDK / Build Tools | 36 / 36.0.0 → 37.2 / 37.0.0 | 采用新版构建能力；应用 Min 26、Target 36，避免额外 Target 行为迁移 |
| NDK / CMake | 29.0.14206865 / 3.22.1 → 30.0.16248370 / 3.31.6 | 稳定原生工具链；CMake 使用最新 3.x，避免 4.x 移除旧策略导致的额外依赖迁移 |
| Rust | nightly-2025-11-15 → nightly-2026-11-03 | 保留项目需要的 nightly 功能，固定日期、四种 Android target 及 rust-src |
| Compose Multiplatform / BOM alpha | 1.9.3 / 2025.12.00 → 1.13.0-beta02 / 2026.10.01 | UI 采用成套预览版本；Material 3 对应 Jetpack 1.5.0-beta02 |
| Adaptive / Activity / Biometric | 1.2.0 / 1.12.1 / 1.4.0-alpha04 → 1.4.0-alpha01 / 1.14.0-alpha03 / 1.4.0-alpha07 | 按维护者偏好使用 UI 预览能力 |
| Compose Preference / MaterialKolor / Telephoto | 2.1.0 / 4.0.5 / 0.18.0 → 2.2.0 / 5.0.1 / 0.19.0 | 更新设置、色彩和缩放组件；MaterialKolor 6 改模块与色彩引擎，本轮选兼容旧接口的 5.x；Telephoto Maven 最高版本号不代表当前发布线；上游最新正式 Release 为 0.19.0。1.0 Alpha 接口不匹配，已停止该尝试，经维护者确认采用 0.19.0，不重构阅读器 |
| AppCompat / Core / Browser / WebKit | 1.7.1 / 1.17.0 / 1.9.0 / 1.14.0 → 1.8.0 / 1.19.1 / 1.10.0 / 1.18.0 | 稳定版 Android 支持组件 |
| Room / DataStore / Work / Paging / Lifecycle | 2.8.4 / 1.2.0 / 2.11.0 / 3.3.6 / 2.10.0 → 2.8.5 / 1.2.1 / 2.12.0 / 3.5.3 / 2.11.0 | 功能组件采用稳定版，保持应用 schema 与设置键；DataStore 1.3.0 在 Android 16 首次读取设置时出现等待，回退至相邻稳定维护版 1.2.1，通过 API 26/33/36 启动验证及 API 33 覆盖升级、设置保留检查 |
| Coil / OkHttp / Okio / Ktor | 3.3.0 / 5.3.2 / 3.16.4 / 3.3.3 → 3.6.3 / 5.5.1 / 3.18.2 / 3.6.1 | 同主版本稳定更新 |
| Coroutines / Serialization / Datetime / IO | 1.10.2 / 1.9.0 / 0.7.1 / 0.8.2 → 1.11.0 / 1.12.0 / 0.8.0 / 0.9.2 | 固定稳定版本；不采用兼容旧日期类型的特殊分支 |
| Arrow / moko-resources / AboutLibraries / Spotless | 2.2.1.1 / 0.25.2 / 13.1.0 / 8.1.0 → 2.3.0 / 0.27.1 / 15.3.0 / 8.11.0 | 采用支持新版 Kotlin/AGP 的稳定组件 |
| libarchive / XZ / Corrosion | 3.8.4 / 5.8.1 / 0.6 → 3.8.11 / 5.8.4 / 0.6.1 | 原生稳定修复版，保留项目原有补丁 |
| Baseline Profile / Macrobenchmark / UI Automator | 恢复 → 1.5.0 / 1.5.0 / 2.4.1 | 固定稳定版；Release 自动采集，阅读器使用本地内容，帧测量和追踪按场景独立执行 |
| 保留的依赖 | XMLUtil 0.91.3、WebP 1.6.0、Nettle 3.10.2、Rust 运行依赖锁文件 | XMLUtil 1.x 涉及编解码 API 迁移；其余保持原生 FFI 与解析格式兼容；TL 例外固定至同一 FooIbar fork 的 `051705e41fcc140bcb6affcca687589333976296`，上游提交仅同步 3 处 SIMD 方法名以适配新 nightly，未改变解析逻辑 |

核对入口：[AGP 9.5](https://developer.android.com/build/releases/agp-9-5-0-release-notes)、[Kotlin 发布](https://kotlinlang.org/docs/releases.html)、[Compose 兼容性](https://kotlinlang.org/docs/multiplatform/compose-compatibility-and-versioning.html)、[Material 3 发布](https://developer.android.com/jetpack/androidx/releases/compose-material3)、[libarchive](https://github.com/libarchive/libarchive/releases/tag/v3.8.11)、[XZ](https://github.com/tukaani-project/xz/releases/tag/v5.8.4)。

UI 模块保留 `allWarningsAsErrors`，仅用 `-Xwarning-level=DEPRECATION:warning` 将仍受支持的旧 API 弃用提示保留为日志警告，不隐藏它们；类型、ABI、其他编译警告仍阻止构建。预测返回、搜索和输入等兼容层保留现有交互语义，后续迁移新 API 时独立验证手势与输入行为。

发布验证按本轮改动选择场景。UI、签名和构建默认使用 API 26、33、36；Target 37 的候选将现代设备检查切换至 API 37.2。使用包含 WebView 的 google_apis 镜像，现代设备使用 google_apis_ps16k 并检查真实页大小；每次新建 AVD，分配 4096M RAM / 512M heap。验证设备端 APK SHA-256、文件式 universal/匹配 ABI 安装、上个正式版本覆盖安装和启动。UI 按改动选用 archive-ui、interaction-ui、reading-cache 或 combined-search 工作流渲染实际组件，支持指定 APK 源码与更新验证夹具，避免测试修正触发重复原生构建。只有涉及相关业务功能的改动，才增加离线 CBZ、设置迁移等对应检查。临时数据不进入源码或 Release。

本托管环境先执行 `source /workspace/.ehviewer-env/activate.sh`，其中设置已固定的 JDK、SDK、Gradle/Cargo 缓存与本地 GNU m4 1.4.20。m4 是 Nettle 汇编的构建依赖；CI 检查并安装它。本地无 sudo，m4 安装于私有工具目录。Nettle 的源码包含预生成文件，CMake 必须保留其解包时间戳（DOWNLOAD_EXTRACT_TIMESTAMP TRUE）。

## 本轮临时进度

- 原生归档、SAF 和交互回归已通过。320 页同机对照与实际强行停止的额外验收并行执行。正式发布以此两项验收通过为条件。正式源码为 `b61b7feffc183ed1506ff4233020390b40e12389`，正在生成新的 Profile 并构建五种 APK。[同机性能及中断验收](https://github.com/Hycnyl/EhViewer-Revived/actions/runs/47680596306) · [定向回归](https://github.com/Hycnyl/EhViewer-Revived/actions/runs/47681003304)。
- 已提交 Spotless 在验收作业中自动应用的两处格式调整。当前正式构建 SHA 为 `22d2dd0848e7b227cf0757ca4b10365bfe9317a8`，设备验收使用等效应用代码；同机测速与模拟器进程中断验收仍在运行。
- 首轮同机测量完成旧版，候选仪器测试长时间未结束，已停用该运行。大型样本继续排查，发布保留性能门禁。已启动带超时的同机对照及候选分段定位。[首轮运行](https://github.com/Hycnyl/EhViewer-Revived/actions/runs/47680596306) · [重试](https://github.com/Hycnyl/EhViewer-Revived/actions/runs/47682498035) · [分段定位](https://github.com/Hycnyl/EhViewer-Revived/actions/runs/47682863826)。
- Android API 35 同一模拟器上，320 页 / 209.1 MiB 原生 CBZ 每版预热后测三轮。应用专属目录复制中位耗时 2.739 → 1.342 秒，SAF 散图 9.927 → 8.728 秒，SAF 查询 5162 → 4202，文件打开读取 968 → 648。旧标记阻拦两种续传的行为已复现，模拟器在验证完暂存文件时强行停止应用，重启后成功保留原页并补齐。正式源码仅含验收等效的格式修正，正在生成 Profile。[同机与强行停止验收](https://github.com/Hycnyl/EhViewer-Revived/actions/runs/47682498035) · [十项设备与交互回归](https://github.com/Hycnyl/EhViewer-Revived/actions/runs/47681003304) · [正式构建](https://github.com/Hycnyl/EhViewer-Revived/actions/runs/47682597856)。
- 有分段日志的独立冷启动运行已连续完成三轮 320 页样本，专属目录与 SAF 两路均完成普通下载器跳页和收尾。为定位此前的两次早期停滞，进一步验证清空测试数据后的四次冷启动，遇到停滞时取线程栈。[独立冷启动](https://github.com/Hycnyl/EhViewer-Revived/actions/runs/47684236821) · [多次冷启动](https://github.com/Hycnyl/EhViewer-Revived/actions/runs/47685077544)。
- 冷启动探针已确定停在测试夹具异步切换「下载为 CBZ」后的 Flow 等待处。该轮第二个目标尚未登记，也未启动增量任务。将夹具改为直接等待 DataStore 写入完成并核对持久化值，继续冷启动验收。应用发布源码保持不变。[定位日志](https://github.com/Hycnyl/EhViewer-Revived/actions/runs/47685077544)。
- 本次正式构建已重新采集 Baseline Profile 和 Startup Profile，并通过两套阅读器的覆盖检查。当前正在构建五种 APK。冷启动夹具已改用等候持久化写入的版本。[正式构建](https://github.com/Hycnyl/EhViewer-Revived/actions/runs/47682597856) · [冷启动验收](https://github.com/Hycnyl/EhViewer-Revived/actions/runs/47685923383)。
- 修正测量夹具的异步等待后，连续四次重置测试数据并冷启动，两种目标共八轮成功复用 320 页、入队并完成。五种正式 APK 已构建，已固定未签名 Artifact `16003033932` 和 SHA-256，开始签名与正式发布验证。[冷启动验收](https://github.com/Hycnyl/EhViewer-Revived/actions/runs/47685923383) · [签名](https://github.com/Hycnyl/EhViewer-Revived/actions/runs/47686797907)。
- 原发布证书已核对，五种 APK 全部完成签名和交接。发布作业在校验 Android 8、13、16 安装和 1.17.38 覆盖升级，通过后重新下载并核对公开摘要。[正式签名](https://github.com/Hycnyl/EhViewer-Revived/actions/runs/47686797907) · [发布验收](https://github.com/Hycnyl/EhViewer-Revived/actions/runs/47686880055)。
- 1.17.39 已正式发布，五种 APK 的 V2/V3、API 26/33/36 安装、API 33 由 1.17.38 覆盖及公开下载 SHA-256 均已通过。现在清理本轮一次性分支、诊断输出和本节内容。[发布](https://github.com/Hycnyl/EhViewer-Revived/releases/tag/v1.17.39) · [发布验收](https://github.com/Hycnyl/EhViewer-Revived/actions/runs/47686880055)。
