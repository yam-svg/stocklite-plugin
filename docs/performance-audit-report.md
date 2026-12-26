# StockLite 插件导致 IDE 运行缓慢的风险排查报告

- **排查对象**：`stocklite-plugin` v1.28.0（`plugin.xml` / `build.gradle.kts`）
- **排查方式**：静态源码审计（入口、生命周期、定时任务、网络层、状态持久化、EDT 渲染、资源释放），未运行 IDE Profiler、未修改任何源码
- **排查日期**：2026-12-26
- **结论速览**：**有可能**，且属于「持续后台负载型」而非「单次启动卡死型」。插件在 **IDE 启动后即使从未打开 StockLite 工具窗口** 也会激活 6 个常驻轮询服务 + 3 个周期调度任务 + 1.5 秒/12 秒状态同步器；默认配置下交易时段约每 5 秒触发多组行情请求，且行情层缺少跨调用短期缓存与部分在途保护，网络慢时会出现请求/EDT 回包堆积。整体风险等级：**中～高（后台 CPU / 网络 / 磁盘 I/O）**，**低（启动期 EDT 冻结、内存泄漏）**。

---

## 一、结论分级

| 等级 | 风险点 | 主要影响 |
|---|---|---|
| P1-高 | 常驻后台轮询与面板开关解耦，启动即激活 | 不开面板也持续占 CPU / 带宽 / 电量 |
| P1-高 | 行情接口无短期共享缓存，多路重复请求 | 请求数成倍放大，慢网时线程池与回包堆积 |
| P1-高 | 股票/基金/期货/加密面板无在途保护 + 10s 超时 | 超时期间定时器继续叠请求，EDT 被多次全量表格刷新冲击 |
| P1-高 | 每 12 秒全量状态 XML 同步 + 切标签同步调用 | 周期性 CPU/磁盘尖峰，状态文件越大越明显 |
| P2-中 | 启动期集中激活 + 12 秒后预热 20+ 类 | 启动阶段与 IDE 自身索引/扫描争抢磁盘 I/O |
| P2-中 | 约 20+ 个 `javax.swing.Timer` 运行在 EDT | 与 IDE 编辑/重绘竞争 EDT 时间片 |
| P2-中 | 网络不可达时重试、多级降级、无连接复用 | 单轮可放大到 30 秒以上的阻塞网络调用 |
| P3-低 | 个别缓存集合无上限、多窗口/多进程叠加 | 长期运行或特定使用方式下缓慢累积 |

---

## 二、P1 关键证据

### 1. 启动即激活常驻轮询，工具窗口不开也持续运行

`StockliteStartupActivity.kt:29-66`（`StartupActivity.DumbAware`，`plugin.xml:113` 注册为 `postStartupActivity`）在首个项目打开时主动访问 6 个 `ApplicationService`，触发其 `init` 启动定时器，并额外启动 3 个周期调度器：

| 后台任务 | 触发位置 | 默认周期 | 默认是否发请求 |
|---|---|---|---|
| `StockAlertWatcherService` | `StockAlertWatcherService.kt:19-26, 68-72` | `refreshIntervalStock` = **5s** | 是：`enableSealShrinkAlert=true`（`:145`）且内置 3 只示例 A 股 → 每 5s 拉一次 `getStockQuotes`（`:35-65`）；另有未触发价格提醒时同样拉取 |
| `PortfolioWatcherService` | `PortfolioWatcherService.kt:34-59, 359-372` | 5s（全休市且无期货/全球轮播项时降为 10min） | 有持仓或轮播项时拉取；全休市降频（`:369-371`） |
| `FundNavWatcherService` | `FundNavWatcherService.kt:31-36, 91-95` | `refreshIntervalFund` = **30s** | 是：`enableFundNavAlert=true` + `enableFundPanel=true` + 内置 2 只示例基金（`FundPanel.kt:167-176`） |
| `FxWatcherService` | `FxWatcherService.kt:17-22, 42-47` | 60s / 300s | 仅存在非人民币持仓时 |
| `BreadthWatcherService` | `BreadthWatcherService.kt:32-41, 59-69` | 工作日 14:50–15:10 每 30s、15:10–16:30 每 2min、16:30–21:00 每 10min，其余 1h 空转 | 窗口内 `getMarketBreadth()` |
| `ForecastWatcherService` | `ForecastWatcherService.kt:27-38, 66-77` | 盘前 1min / 盘中 5min / 收盘 2min / 晚间 15min / 其余 1h | 窗口内多次请求并写快照 |
| `UpdateChecker` | `UpdateChecker.kt:29-35` | **initialDelay=0** 立即请求 Marketplace，之后 4h | 是（10s 超时） |
| `FeedbackReplyWatcher` | `FeedbackReplyWatcher.kt:26-32` | 1min 后启动，10min | 仅配置过反馈时 |
| `ChatMessageWatcher` | `ChatMessageWatcher.kt:30-36` | 3s 后启动，15s | 默认 `enableChatMessageNotify=false`，开启后生效 |
| `UsageStatsService` | `UsageStatsService.kt:27-35, 110-112` | 15s 首报，5min 心跳 | 是：`enableUsageStats=true`（`StockliteState.kt:169`），超时 10s |

> 关键点：上述定时器几乎都是 `javax.swing.Timer`，回调在 **EDT** 触发（耗时操作再转 `executeOnPooledThread`），因此每 5 秒至少数次 EDT 事件 + 后台请求。默认新装（3 只 A 股 + 2 只基金、无持仓）在交易时段即便**不打开插件面板**，也会持续产生「股票 5s + 基金 30s + 使用统计 5min + 更新检查 4h」的请求。

### 2. 行情接口无短期共享缓存，多路重复请求

`MarketDataService.getStockQuotes()`（`MarketDataService.kt:674-769`）每次调用都直接发 HTTP，没有跨调用的秒级行情快照缓存：

- 股票面板（`StockPanel.kt:1316-1342`）+ `StockAlertWatcherService`（`:51-56`）+ `PortfolioWatcherService`（`:175-190`）三路各自调用 `getStockQuotes()`，盘中每 5 秒对同一批标的重复请求 2～3 次（多窗口时再乘以窗口数）。
- `PortfolioWatcherService` 对面板推送做了「新鲜窗口」去重（`stockPushedAt` / `futurePushedAt` / `globalPushedAt`，`:42-45, 157-165`），但**只对轮播标的生效**，`holdingSymbols`（持仓）始终无条件加入请求列表（`:149, 157`）；且 `:187` 传入的是 `carouselGlobalSymbols.toSet()` 而非筛出的 `globalSymbols`，只要有一只轮播指数过期就会拉取全部轮播指数。
- 港股按只循环请求（`MarketDataService.kt:744-751`），N 只港股 = N 次 HTTPS；美股按 30 只/批。
- `getGlobalIndexQuotes()`（`:2113-2242`）单次调用固定包含腾讯港股指数 2 次 + 新浪批量 1 次 + 东财批量（20s 缓存，`:1855, 1863`）+ 台湾加权/同花顺/VIX/Yahoo 兜底，**单轮 4～10 个请求**。
- `FundPanel.fetchQuotesAsync()`（`FundPanel.kt:662-674`）与 `FundNavWatcherService.doPoll()`（`FundNavWatcherService.kt:49-54`）同样重复调用 `getFundQuotes()`。

### 3. 重复定时器缺少在途保护，慢网时请求与 EDT 回包堆积

- `StockPanel.scheduleRefresh()`（`StockPanel.kt:1495-1502`）、`startBookPoller()`（`:1623-1629`）均为 `isRepeats = true`，`fetchQuotesAsync()`（`:1316-1342`）**无 in-flight 标志**。
- `FundPanel`（`:662-674`）、`FuturePanel`（`:563-576`）、`CryptoPanel`（`:451-...`）同样无在途保护。
- 对比：`GlobalPanel.fetchAsync()`（`GlobalPanel.kt:627-663`）有 `fetchInFlight` 单飞保护，质量更好。
- `HttpUtil` 连接/读取超时均为 **10s**（`HttpUtil.kt:19, 38-39`）；当刷新间隔 5s 而单次请求耗时 >5s（弱网、代理、源站限流）时，每 5s 都会叠加新的在途请求；每个回包又在 EDT 上执行 `fireTableDataChanged()` + `applyRenderers()` + `adjustRowHeights()` + `updateSummary()` + `aiPanel.updateContext(buildAiContext())`（`StockPanel.kt:1321-1336`），可造成明显的编辑器卡顿。

### 4. 每 12 秒全量状态同步事务（文件锁 + 全量 XML 序列化）

`StockliteDataStore`（`StockliteDataStore.kt:48-50, 124, 168-186`）：

- 后台 `StockliteStateSync` 线程每 **1.5s** 做一次文件元数据 `readMeta()`；
- 每 8 个 tick（约 **12s**）或 `dirty` 时强制 `invokeLater { current.syncExternalChanges() }` → `StockliteState.mutation {}`（`StockliteState.kt:395-408, 411`）→ `withFileLock`（进程 `ReentrantLock` + 文件 `FileChannel.lock()`，`:253-279`）→
  `syncLocked()`：读全文 + `JDOMUtil.load` + `XmlSerializer.deserialize` + 两次 `serializeRoot` + 遍历所有 option 做 `JDOMUtil.write` 比对（`:188-211, 291-307`）→ `writeLocked()`：全量序列化 + 写临时文件 + `ATOMIC_MOVE`（`:213-251`）。
- `StocklitePanel.kt:99` 与 `:118` 在**每次切换标签页 / 工具窗口显示**时也会同步调用 `state.syncExternalChanges()`，等于一次完整的上述事务在主线程执行。
- 状态文件 `~/.stocklite/stocklite-state.xml` 包含 `breadthSnapshotJson`、`forecastHistory`（最多 130 条）、`tradeRecords`、`columnWidths`、`fxRatesJson`、`turnoverHistoryJson` 等，`MarketDataService.persistBreadthSnapshot()`（`:3643-3670`）每次大盘刷新都会更新并 `markDirty()`，`GlobalPanel` 的 20s 定时器与 `BreadthWatcherService` 都会触发它。状态文件增大后，12s 一次的 XML 解析/序列化会形成周期性 CPU 与磁盘 I/O 尖峰，且多 IDE 进程共用一个锁文件会互相等待。

---

## 三、P2/P3 其他风险

### 5. 启动期 I/O 与类预热

- `StockliteStartupActivity` 在 `postStartupActivity` 中同步执行 `autoEnableChatTabOnce()` 和 `showOnboardingHintOnceForNewUsers()`（`:68-96`），首次启动会走文件锁 + 全量 XML 写回；`StealthTitleService.applyTo(project)`（`:44`）在平台启动期查询 ToolWindowManager。
- `UpdateChecker.start()`（`:31`）`initialDelay = 0`，启动即访问 JetBrains Marketplace。
- `SettingsPreloader.scheduleAsync(delayMs = 12_000)`（`SettingsPreloader.kt:23-52, 71-82`）在启动 12 秒后在后台 `Class.forName` 20+ 个类（含 `StockliteConfigurable`、`MarketDataService`、多个对话框）。注释说明这是为了把首次打开设置页的 EDT 冷加载磁盘 I/O 移出 EDT——设计合理，但**仍然是真实磁盘 I/O**，会与 IDE 启动索引/扫描争抢磁盘带宽，慢盘机器上可能表现为启动后十余秒内 IDE 偶发卡顿。
- `StocklitePanel` 构造时一次性创建全部 11 个标签页面板（`StocklitePanel.kt:18-28, 92-95`），首次打开工具窗口有一次集中构造开销；`InlineChartPanel` 的 JCEF 浏览器是**懒创建**（`InlineChartPanel.kt:961-968`），这点没有额外开销。

### 6. EDT 上的定时器密度

主要 `javax.swing.Timer` 汇总（均在 EDT 触发）：

| 间隔 | 定时器位置 |
|---|---|
| 500ms | `ChatPanel.uiTimer`（`ChatPanel.kt:261`，仅聊天可见时启动）、`ApiLogPanel.renderTimer`（`ApiLogPanel.kt:65`，一次性合并）、`StockliteConfigurable.modelDebounceTimer`（`:983`） |
| 3s | `StockPanel.bookTimer`（`StockPanel.kt:1626`）、`InlineChartPanel.liveTimer`（`InlineChartPanel.kt:403`，图表打开时）、`ChatToolWindowFlasher.timer`（`ChatToolWindowFlasher.kt:58`） |
| 5s | `StockPanel.refreshTimer`、`GlobalPanel.refreshTimer`、`CryptoPanel.refreshTimer`、`PortfolioStatusWidget.carouselTimer`（`PortfolioStatusWidget.kt:98`）、`ChatPanel.pollTimer`（仅聊天可见时） |
| 15s / 20s | `ChatMessageWatcher`（平台调度线程池，非 EDT）、`GlobalPanel.breadthTimer`（`GlobalPanel.kt:1026`） |
| 30s / 60s | `FundPanel.refreshTimer`、`IpoPanel` / `SectorPanel` / `ShortTermPanel` / `UsMarketPanel.refreshTimer` |

单次的 EDT 回调本身很轻，但叠加所有行情回包的表格全量刷新、行高计算、渲染器重挂与 AI 上下文构建，会与 IDE 自身的编辑、补全、代码高亮争抢 EDT。

### 7. 网络不可达时的放大效应

- `HttpUtil.kt` 无 HTTP 连接池复用，每次 `URL(...).openConnection()` 新建连接并完成 TLS 握手；超时 10s。
- 东财失败：`fetchEmGlobalQuotes()`（`MarketDataService.kt:1868-1872`）连续 3 次重试（间隔 sleep 300/600/900ms），每次 `HttpUtil.get` 失败后还会走 IPv6 直连兜底（`HttpUtil.kt:26, 65-116`，又一次最长 10s 连接 + 10s 读取）。
- 新浪 A 股失败：`https://hq.sinajs.cn` 超时 → `http://hq.sinajs.cn` 再超时 → `https://qt.gtimg.cn` 再超时（`MarketDataService.kt:710-729`），单轮最坏可达约 30s。
- 已有较好短路：`Yahoo` 有 `sourceReachable` 失败退避（`:2223`）、`emQuoteFailUntil` 退避、多数 `StaleCache` 失败沿用旧值；但上面的主源链路仍会在网络受限环境放大耗时。

### 8. 内存与长期运行（低风险）

- `FundNavWatcherService.notifiedKeys`（`FundNavWatcherService.kt:25`）按 `code:日期` 持续累积且从不清理；`limitPoolCaches`（`MarketDataService.kt:3566-3567`）按日期 key 不清理；两者增长缓慢，数月连续运行才可能显现。
- `ApiLogger` 限制 500 条、单条响应体截断 4096 字符（`ApiLogger.kt:23-24, 66`），日志内存有界。
- 所有临时 `Executors.newFixedThreadPool` 均在 `finally` 中 `shutdown/shutdownNow`（`ChartDataService.kt:1304`、`DataSourceHealthService.kt:285`、`MarketDataService.kt:3141, 4558, 4580`、`ShortTermService.kt:184`、`StockDeviationService.kt:71`），未发现线程池泄漏。

---

## 四、已具备的良好防护（避免误判）

1. **工具窗口生命周期**：`StockliteToolWindowFactory.kt:34` 注册 `Disposer`，`StocklitePanel.dispose()`（`:178-188`）级联停止全部面板定时器、移除全部监听器并释放 JCEF 浏览器；重开工具窗口不会堆积僵尸监听器/定时器。
2. **面板隐藏降载**：`StockPanel.panelActive`、`GlobalPanel.windowVisible` 等可见性检查，隐藏时不发请求。
3. **API 日志护栏**：不可见不渲染、500ms 合并节流、详情懒构建、500 条有界（`ApiLogPanel.kt:59-94`、`ApiLogger.kt:23-24, 82-89`）。
4. **缓存与退避**：`StaleCache` 体系、全球指数限流退避（`GlobalPanel.kt:637-644`）、`fetchInFlight` 单飞、休市降频、后台缓存字段静默广播（`StockliteDataStore.kt:58-65, 209-210`）。
5. **JCEF 懒创建与按需释放**（`InlineChartPanel.kt:961-968, 336`）。
6. **无阻塞 EDT 的网络调用**：所有 HTTP 均通过 `executeOnPooledThread` 或平台 `AppExecutorUtil` 执行；无 `invokeAndWait` + 网络组合。

---

## 五、什么情况下会明显慢 / 什么情况下几乎无感

| 场景 | 预期表现 |
|---|---|
| 交易时段、多只自选/持仓/港股/轮播项、刷新间隔 5s、开启封单提醒 | **最容易变慢**：后台持续请求 + 面板重复请求 + EDT 周期性全量刷新 |
| 公司代理/防火墙拦截行情源、东财 IPv4 不通 | **明显变慢**：10s 超时 × 多级回退 × 重试，请求堆积 |
| 长时间运行、状态文件较大、多个 IDE 进程同时打开 | **周期性卡顿**：12s 全量 XML 同步 + 文件锁竞争 |
| 非交易时段、无持仓/轮播、关闭面板 | 较轻：主要剩每 12s 状态同步、5min 统计心跳、4h 更新检查 |
| 仅写代码、不打开 StockLite 面板 | 仍有后台轮询（见第二节 1），并非零开销 |

---

## 六、不改代码的验证与缓解步骤（建议实际执行以确认）

1. **A/B 对照**：`Settings → Plugins` 禁用 StockLite 并重启 IDE，对比编辑/编译/索引时的流畅度；再启用并观察差异。
2. **CPU / 线程采样**：`Help → Diagnostic Tools → Analyze CPU / Thread Dump`，在 IDE 空闲时抓取 30 秒样本，重点查看：
   - `AWT-EventQueue-0` 中 `StockPanel.fetchQuotesAsync` 回包、`fireTableDataChanged`、`adjustRowHeights`、`StockliteDataStore.syncExternalChanges`；
   - `StockliteStateSync` 线程的 `JDOMUtil` / `XmlSerializer` / `FileChannel.lock`；
   - `ApplicationImpl pooled thread` 中的 `SocketInputStream` / `SSLSocketImpl` / `HttpUtil.get`。
3. **调低频率验证**：`Settings → Tools → StockLite` 将「股票刷新间隔」5s→30s、「全球指数」5s→30s、「盘口」3s→10s；关闭「封单锐减提醒」「基金净值通知」「匿名使用统计」「新版本提醒」与聊天标签页，观察 CPU/网络是否显著下降。
4. **区分常驻 Watcher 与面板**：完全关闭 StockLite 工具窗口后，用系统网络监控或「API 日志」标签页观察是否仍有每 5 秒的 `A股行情`/`全球指数-新浪` 请求——若有，即可确认是常驻 Watcher 造成。
5. **检查状态文件**：查看 `~/.stocklite/stocklite-state.xml` 大小与修改时间；若每隔约 12 秒被重写且文件达到数十 KB～数百 KB，可确认全量序列化开销；同时确认是否同时运行多个 IDE 进程共用该文件。

---

## 七、后续优化建议（仅建议，本次未实施）

| 优先级 | 建议 | 预期收益 |
|---|---|---|
| 1 | 建立统一的**短期行情快照缓存 + 单飞**（按 symbol/数据类型，TTL 与刷新间隔联动），`StockPanel` / `GlobalPanel` / 各 Watcher 共享 | 直接削减 2～3 倍重复请求，慢网收益最大 |
| 2 | 给 `StockPanel` / `FundPanel` / `FuturePanel` / `CryptoPanel` 的 `fetchQuotesAsync` 增加 `in-flight` 保护（复用 `GlobalPanel` 的做法） | 避免弱网下请求与 EDT 回包堆积 |
| 3 | 将常驻 Watcher 的 `javax.swing.Timer` 迁移到 `AppExecutorUtil.getAppScheduledExecutorService()`，EDT 只做最终 UI 更新；并按「工具窗口是否打开 / 是否有持仓或轮播项」按需启停 | 降低 EDT 事件密度与空转开销 |
| 4 | `StockliteDataStore` 改为按脏字段增量落盘，取消 12s 强制全量检查，并对后台缓存快照使用单独的轻量文件 | 消除周期性 CPU/磁盘尖峰与文件锁竞争 |
| 5 | `HttpUtil` 复用 `HttpClient` 连接池（含超时与 IPv6 兜底），避免每次握手 | 降低 TLS 握手与线程占用 |
| 6 | 启动期网络任务（UpdateChecker / UsageStats / FeedbackReplyWatcher）错峰延迟 30～60s 执行，错开 IDE 启动索引 | 改善启动后短时间卡顿 |
| 7 | 修正 `PortfolioWatcherService.kt:187` 使用筛选后的 `globalSymbols`；持仓已在新鲜窗口内时与面板共享行情 | 减少不必要的全球指数批量请求 |
| 8 | 为 `FundNavWatcherService.notifiedKeys` 与 `limitPoolCaches` 设置上限/按日期清理 | 消除长期运行的缓慢增长 |

---

## 八、排查范围与局限

- 已覆盖：`plugin.xml`、`build.gradle.kts`、`StockliteStartupActivity`、`StockliteToolWindowFactory`、全部 `service/`、全部 `state/`、全部 `util/`、全部 `ui/` 定时器与生命周期、以及 `settings/SettingsPreloader`。
- 局限：本次为**静态代码审计**，未采集真实 IDE 运行时的 CPU 火焰图、线程栈与网络抓包；上述结论表示「存在可导致变慢的代码路径与触发条件」，实际影响程度需结合用户机器配置、网络环境、自选/持仓规模，通过第六节的运行时验证确认。
