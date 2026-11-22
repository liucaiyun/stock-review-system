# stock-review-system 架构评审报告

> 评审范围：`E:\WorkBuddy\stock-review-system`｜评审方式：只读静态审查（未修改任何文件）
> 评审日期：2025-10-12｜代码基线：`b85ae9f`
> 结论摘要：**分层基本成立，量化内核位置正确，回测与实盘共用同一套逻辑（这是本项目最大的优点，必须守住）。真正的问题集中在 4 处：根目录 85 个垃圾副本、ATR 止损倍数三处硬编码、DisciplineService 的 N+1、以及单文件体量过大。**

---

## 0. 分档结论速览

| 档位 | 数量 | 问题 |
|------|------|------|
| 🔴 **必须修** | 4 | 根目录 85 个 `.java` 副本污染 / ATR 止损倍数三处硬编码 / `DisciplineService.scan()` N+1 / 零 service 层测试下却承载全部资金口径 |
| 🟡 **建议修** | 6 | `StrategyEngine` 801 行三职责混杂 / `QuoteClient` 1310 行五数据源混杂 / `WatchlistService` 860 行 / `peekKline` 缓存键错位 / entity 当 DTO 用 / `ddl-auto=update` |
| 🟢 **可以不动** | 6 | `app.js` 2528 行 / repository 层 / Flyway 手动执行 / `MetaController` 常量出口 / dto 包 / 缓存与并发 |

---

## 1. 分层是否真的成立

### 结论：**成立，且质量高于同类自研项目。** 没有发现任何一条真正的反向依赖。

我逐文件解析了全部 87 个 Java 文件的 `import` 语句，构了完整依赖矩阵，逐条验证了你担心的四类跨层。

#### 1.1 依赖方向矩阵（实测）

```
controller  ──→ service, dto, entity, strategy(仅 MetaController)
service     ──→ repository, market, strategy, entity, dto, util
market      ──→ repository(仅 KlineStore), dto, util
strategy    ──→ dto, util          ← 零基础设施依赖 ✅
repository  ──→ entity             ← 纯接口，零 @Query ✅
entity      ──→ util               ← 仅 TradeRecord 用 Decimals
```

**关键加分项：`strategy` 包不依赖任何 Spring / JPA / HTTP 框架。**

证据 —— `strategy` 包 11 个文件的全部 import 只涉及 `dto` 与 `util`：

- `strategy/StrategyEngine.java:3-11` → 只有 9 个 `dto.*`
- `strategy/TradeSimulator.java:3-5` → 只有 3 个 `dto.*`
- `strategy/WalkForwardAnalyzer.java:3-9` → 只有 7 个 `dto.*`
- `strategy/ScenarioEngine.java:3-5`、`IndicatorEngine.java:3`、`MarketRegime.java:3`、`LotLedger.java:3`

这意味着量化内核**天然可单元测试、可被 CLI/批处理复用、可移植到 Python 对照实现**。这是本架构最值钱的设计决策。

#### 1.2 逐条核查你点名的四类跨层

**① service 直接依赖 controller 的 DTO —— 不存在。**
所有 DTO 都在独立的 `com.yan.stockreview.dto` 包（30 个文件），controller 包内**零 DTO 定义**。service 引用的全部是 `dto.*`，方向正确。

**② repository 里塞业务逻辑 —— 不存在。**
8 个 repository 文件共 88 行，全部是 `JpaRepository` 的派生方法声明，`@Query` 数量为 **0**：

- `repository/TradeRecordRepository.java`（14 行）：4 个派生查询
- `repository/TradePlanRepository.java`（13 行）：4 个派生查询
- `repository/KlineBarRepository.java`（11 行）：2 个派生查询

业务规则（如 `ReviewService.java:57-88` 的复盘保存与明细替换）正确地留在 service 层。

**③ strategy 反向依赖 service —— 不存在，且被架构性地阻止了。**
`strategy` 包 → `service` 的 import 数量为 **0**。方向是单向的 `service → strategy`。

**④ controller 跨层直取 entity —— 存在 3 处，但不严重** 🟡

```
controller/TradeController.java:5     import entity.TradeRecord
controller/TradeController.java:48    public TradeRecordView save(@RequestBody TradeRecord record)
controller/TradeController.java:53    public TradeRecordView update(@PathVariable Long id, @RequestBody TradeRecord record)
controller/TradePlanController.java:5 import entity.TradePlan
controller/TradePlanController.java:40 public TradePlanView save(@RequestBody TradePlan plan)
controller/TradePlanController.java:45 public TradePlanView update(@PathVariable Long id, @RequestBody TradePlan plan)
```

**问题**：JPA 实体直接当 `@RequestBody` 反序列化目标。
**影响**：① 请求体可以注入 `id` / `version` 字段（`TradeRecord` 有 `@Version`，见 `V2__version_columns.sql`），是 mass-assignment 隐患；② 一旦给实体加 `@JsonIgnore` 或双向关联，API 契约会静默变化。
**建议（最小改动）**：新增 `dto/TradeRecordSaveRequest.java` 与 `dto/TradePlanSaveRequest.java`，各 6 个字段，`controller` 改用它，`service` 签名换成 request 类型。**不动实体本身**，加个静态工厂即可。约 40 行改动。详见 §2.6。

**判定：🟢 分层成立 / 🟡 3 处 entity 暴露需收口。**

---

## 2. 边界侵蚀点：大文件职责拆解

### 2.1 `QuoteClient.java` — 1310 行，**5 类职责** 🔴→🟡

**实测职责（按代码区块）：**

| # | 职责 | 行号区间 | 依赖 |
|---|------|---------|------|
| 1 | HTTP 取数 + 三源降级 + 6 个外部 URL 端点 | 48-87（常量）、180-353 | `HttpClient` |
| 2 | K 线缓存（Caffeine）+ 落盘 | 92、180-244 | `klineCache`、`KlineStore` |
| 3 | 板块归属（F10/slist/行业列表三种抓法 + 名称模糊匹配） | 429-511、717-795、796-892 | HTTP |
| 4 | 相对强弱 RS 计算 + 中文文案生成 | 528-655 | `buildRsExplain` |
| 5 | 报价抓取与字段兜底 | 986-1300 | HTTP |

**问题**：① 一个类里 6 个不同东财域名 + 腾讯 + 新浪共 **9 个外部端点**，任何一个改版都要在这个 1310 行文件里定位；② `buildRsExplain`（628 行）是**中文文案生成**，属于 presentation 逻辑却藏在 IO 类里；③ `loadIndustryBoards`/`findIndustry`/`normalizeBoardName`（760-795）是**行业归类业务规则**，与"取行情"无关。

**拆分建议（按数据源切，不按方法切）：**

```
market/
  quote/
    EastMoneyQuoteSource.java     ← K线/报价/板块/F10 端点
    TencentQuoteSource.java       ← 腾讯 K线 + 报价
    SinaQuoteSource.java          ← 新浪 K线 + 报价
    QuoteSource.java              ← 接口：fetchKline/fetchQuotes，声明 supports()
    QuoteSourceRouter.java        ← 降级链编排（现在的 188-208 逻辑）
    KlineCache.java               ← Caffeine + KlineStore 读写（原 180-244）
  BoardService.java               ← 板块归属 + 行业归类（717-892）
  RelativeStrengthService.java    ← RS 计算（528-627）
  RelativeStrengthNarrator.java   ← buildRsExplain 中文文案（628-655）
  QuoteClient.java                ← 保留为 @Service 门面，~150 行，只做编排
```

**注意**：`QuoteClient` 被 **11 个类**注入，是全项目使用面最广的类。拆分时**必须保留 `QuoteClient` 作为门面**，只改内部实现，否则要改 11 个文件。

**收益**：改东财接口只需动 `EastMoneyQuoteSource`；换行情源新增一个 class 而不是改 1310 行；`buildRsExplain` 的文案可独立测试。

**优先级：🟡 建议修**（不是必须——它目前能正常工作，重构收益要用"下次改行情源省多少时间"衡量。但这是全项目最大的技术债，建议排第一位）。

---

### 2.2 `WatchlistService.java` — 860 行，**5 类职责** 🟡

| # | 职责 | 行号区间 |
|---|------|---------|
| 1 | 自选 CRUD + 持仓录入 + 字段校验 | 88-199、551-606、831-851 |
| 2 | 代码解析 / 名称模糊匹配 / 行情降级 | 301-338、804-829 |
| 3 | 持仓汇总 + 市值/盈亏 + 权重计算 | 201-291、608-710 |
| 4 | **行业集中度归类（正则匹配 11 条关键词）** | 716-772 |
| 5 | **行业树构建 + RS 聚合** | 399-549、774-802 |

**最该质疑的是 §4** 🟡：

```java
// WatchlistService.java:761-771
if (name.matches(".*(半导体|芯片|集成电路|材料设备).*")) return "电子";
if (name.matches(".*(软件|计算机|信创|互联网|数据).*")) return "计算机";
...
return "其他ETF";
```

**问题**：**业务规则用正则硬编码在 service 方法里**，靠 ETF 名称关键词猜行业。且这是**资金集中度口径**——`fillDisciplineAndConcentration`（716 行）用它算 `topSector`/`sectorWeights`，会直接影响风控判断。

**影响**：① 无法测试（正则改动等于改了风控口径，零回归保护）；② `.*数据.*` 这种关键词会把名字含"数据"的 ETF 错分到计算机；③ 新增 ETF 只能改代码。
**建议**：抽 `strategy/SectorClassifier.java`（`static String of(PositionRow)`），**先把现有 11 条正则原样搬进去**（不改行为），补一个参数化测试固化当前分类结果。这样"以后调整分类"变成安全操作。这是**零行为变更的纯搬迁**，性价比极高。

**其次是 §5 行业树**（399-549 + 774-802，约 180 行）：纯数据结构组装，与"自选"业务无关，抽 `BoardTreeBuilder` 即可。

**判定：🟡 建议修**。优先只搬 §4（正则），§5 可选。

---

### 2.3 `StrategyEngine.java` — 801 行，**3 类职责** 🟡

这是**架构上最值得肯定也最值得拆**的一个类。

| # | 职责 | 行号 | 性质 |
|---|------|------|------|
| A | 9 套策略的信号生成（核心） | 67-233 | 纯计算 ✅ |
| B | 回测统计（分期限胜率/超额/逐笔汇总） | 235-391 | 纯计算 ✅ |
| C | **中文教学文案生成** | 478-658（约 180 行） | ⚠️ **presentation** |

**问题**：`buildLessons`(427) / `snapshotOf`(478) / `explainOf`(532) / `explainCross`(555) / `explainTrend`(570) / `explainRsi`(583) / `explainKdj`(596) / `explainBoll`(605) / `explainVol`(618) / `explainResonance`(632) / `r`(660) —— **11 个方法、约 180 行纯粹在拼中文句子**。

```
// StrategyEngine.java:594
"当前 RSI=" + r(rsi[i]) + "，在 30~70 的中性区，今天没有进入或离开超买超卖，所以没有新信号。"
// StrategyEngine.java:580
"三条均线缠绕，没有排成多头或空头。这是震荡特征，趋势策略通常应该少动手。"
```

**影响**：
1. **与 §3 的量化内核结论直接相关**——`strategy` 包零框架依赖这个优点，被这 180 行文案部分抵消（文案里没有任何 IO，其实**完全可以搬走**而不破坏该优点）。
2. 改一句文案要动一个 801 行的量化核心文件，review 时量化逻辑的 diff 被文案淹没。
3. 文案无法独立测试。

**拆分建议（按职责切，保留量化零依赖）**：

```
strategy/
  StrategyEngine.java      ← 只留 A（信号生成）+ B（回测统计），~550 行
  LessonComposer.java      ← 搬走 C：buildLessons/snapshotOf/explainOf + 11 个 explain*
```

**搬走 C 后 `strategy` 包依然零框架依赖**（文案只用 `String`/`StringBuilder`），核心优点完整保留。

**判定：🟡 建议修**，且这是 §3 里我认为最值得做的拆分——**它让量化内核的 diff 变干净，而不是让架构变复杂**。

---

### 2.4 `StrategyService.java` — 755 行，**4 类职责** 🟡

| # | 职责 | 行号 |
|---|------|------|
| A | 单股分析编排 + 响应组装（`analyze`，38 个 `map.put`） | 82-169 |
| B | 自选行情汇总 + 共识判定 | 234-289、308-347、641-674 |
| C | 全局统计总览 + 跨股票加权聚合（内部类 `Agg`） | 453-540、694-754 |
| D | Walk-forward 编排 + 缓存 | 542-639 |
| E | 做T参考位计算（`ttLevels` 内自己算 MA5/10/20） | 403-447 |

**问题**：
- **E 是量化逻辑重复实现** 🔴：`ttLevels` 在 service 里**重新算了一遍 MA**：
  ```java
  // StrategyService.java:414-416, 440-447
  double ma5 = avg(close, last, 5);   // ← 自己写 avg()
  double ma10 = avg(close, last, 10);
  double ma20 = avg(close, last, 20);
  ```
  而 `IndicatorEngine.sma(close, 5)`（`IndicatorEngine.java:12`）早就存在。虽然"最近 5 根的简单均值"和 `sma` 在此结果等价，但**这是本项目唯一一处 service 层重算指标**，是 §3 分叉风险的新增点。见 §3.3。
- A 里 38 个 `map.put` 组装 `Map<String,Object>`（无类型契约），前端字段名一旦写错只能靠运行时报错发现。

**建议**：A/C/D 是三个独立的 user story，建议拆 `StockAnalysisFacade` / `OverviewService` / `WalkForwardService`；**E 必须改用 `IndicatorEngine.sma`**（一行替换，消除分叉点）。C 的内部类 `Agg`（694-754）可原样保留。

**判定：E 部分 🟡 建议修（必做，因为它触碰 §3 红线）；A/C/D 拆分 🟢 可以不动**（755 行虽长但内聚尚可，Map 组装是风格问题不是架构问题）。

---

## 3. 量化内核的架构位置（**本次评审重点**）

### 3.1 依赖方向：**完全正确** ✅

`strategy`（纯计算）← `service`（IO/事务）。实测 `strategy` → `service` 的 import 数为 **0**。

`strategy` 包 11 个文件全部 import 列表只含 `dto`/`util`，无 `org.springframework.*`、无 `jakarta.persistence.*`、无 `java.net.*`。

### 3.2 回测与实盘是否共用同一套逻辑：**共用，且没有分叉** ✅

这是我逐个方法追踪后的结论，**证据链如下**：

| 环节 | 回测路径 | 实盘/服务路径 | 是否分叉 |
|------|---------|--------------|---------|
| 信号生成 | `StrategyEngine.analyze()` | `StrategyService:90 / 249 / 483 / 611` **全部调用同一个 `analyze()`** | ❌ 无 |
| 逐笔成交 | `TradeSimulator.simulate()` | 同上（回测产物即实盘口径） | ❌ 无 |
| 样本外验证 | `WalkForwardAnalyzer:94` 调 `TradeSimulator.simulate(...)` | **复用同一 simulator** | ❌ 无 |
| 参数敏感性 | `WalkForwardAnalyzer:213` 调 `TradeSimulator.simulate(...)` | **复用同一 simulator** | ❌ 无 |
| 止损规则 | `TradeSimulator:42` `STOP_ATR` | `StopRules:24` `of()` 被 `WatchlistService:664`、`DisciplineService:205` 调用 | ❌ 无 |
| ATR 计算 | `TradeSimulator:81` `IndicatorEngine.atr` | `WatchlistService:826`、`DisciplineService:197`、`RiskService` | ❌ 无 |
| 无条件基线 | `StrategyEngine:264` 调 `TradeSimulator.simulate` | 同源 | ❌ 无 |

**三个关键证据说明这不是"看起来共用"而是真共用：**

1. **`WalkForwardAnalyzer` 没有复制 simulator**——`WalkForwardAnalyzer.java:94`：
   ```java
   all.addAll(TradeSimulator.simulate(s.bars(), s.signals(), id, benchCloses, p));
   ```
   它甚至接受 `TradeParams` 参数，这**正是为了复用同一套出场逻辑做样本外验证**。很多项目的 walk-forward 会另写一套模拟器——这里没有。

2. **`unconditionalBaseline` 复用同一 simulator**——`StrategyEngine.java:264`：
   ```java
   return TradeSimulator.simulate(bars, signals, BASELINE_ID, benchCloses);
   ```
   注释（252-255 行）明确说明目的是"用**完全相同**的 ATR 出场规则跑一遍"当对照组。这是防止"高估 edge"的刻意设计。

3. **`TradeParams` 被抽成 record 正是为了消除硬编码**——`TradeParams.java:14-17` 注释直言：
   > 原来这些数字（2×ATR、1R 保本、2R 跟踪、20 日）是写死在代码里的，于是「回测结果好」这件事根本没法检验…抽成参数之后才能做**样本外验证**和**参数敏感性**。

**评价：这是本项目架构上最正确、最有价值的决策。** 作者显然清楚量化系统最常见的自欺方式，并在架构层面做了防御。

### 3.3 🔴 但发现 3 处**潜在分叉点**（当前值恰好一致，未来会漂移）

这是本报告唯一的 🔴 **必须修**项。问题不是"现在错了"，而是**同一个业务常量散落在三个文件里，靠人工保持同步**：

```java
// ① strategy/StopRules.java:9          —— 实盘纪律线
public static final double ATR_MULT = 2.0;
public static final int ATR_PERIOD = 14;

// ② strategy/TradeParams.java:23      —— 回测 1R 定义
public static final TradeParams DEFAULT = new TradeParams(2.0, 1.0, 2.0, 20);

// ③ service/RiskService.java:41-42    —— 风控"单笔风险"口径  ⚠️ 跨层重复！
public static final double STOP_ATR = 2.0;
public static final int ATR_PERIOD = 14;
```

**第 ③ 处最危险**：`RiskService` 在 `service` 层重新声明了 `STOP_ATR = 2.0`，并在 `145 / 356` 行用它算"单笔风险金额"，注释还写着"**与逐笔回测里的 1R 定义保持一致**"。

**问题**：回测 `TradeParams.grid()`（`TradeParams.java:35`）的止损候选是 `{1.5, 2.0, 2.5, 3.0}`——**walk-forward 可能选出 1.5 或 3.0 作为最优参数**，此时前端展示的"实盘单笔风险"仍按 `RiskService.STOP_ATR = 2.0` 算。**回测说"2.5×ATR 最优"，实盘工具却按 2.0 报风险** —— 这正是"回测与实盘口径不一致"。

**影响**：walk-forward 的结论无法直接用于实盘决策；用户看到的最优参数与系统展示的风险值对不上。
**建议（最小改动，3 行）**：`RiskService.java:41-42` 改为引用内核常量——
```java
public static final double STOP_ATR = TradeParams.DEFAULT.stopAtr();
public static final int ATR_PERIOD = TradeSimulator.ATR_PERIOD;
```
加 1 行 import。`145 / 241 / 255 / 356` 四处引用**无需改动**。同时在 `StrategyService.tradeModel()`（`StrategyService.java:682-692`）已输出的 `stopAtr` 基础上，前端即可对齐。

**第 4 处（新发现）**：`StrategyService.ttLevels` 自算 MA（见 §2.4 E），应改用 `IndicatorEngine.sma`。

### 3.4 附带发现：`strategy` 包的可测性缺口

`strategy` 11 个类，测试只有 6 个类、436 行：

| 类 | 行数 | 测试方法数 | 覆盖评价 |
|---|------|-----------|---------|
| `TradeSimulator` | 265 | **11** | ✅ 最好（`TradeSimulatorTest` 156 行） |
| `IndicatorEngine` | ~190 | 2 | 🟡 偏少（14 个 public 方法只测 2 个） |
| `StopRules` | 59 | 5 | ✅ 好 |
| `MarketRegime` | ? | 6 | ✅ 好 |
| `LotLedger` | ? | 4 | ✅ 好 |
| **`StrategyEngine`（801 行）** | 801 | **1** | 🔴 **严重不足** |
| **`WalkForwardAnalyzer`（249 行）** | 249 | **0** | 🔴 **零测试** |
| **`ScenarioEngine`** | ? | **0** | 🔴 **零测试** |
| **`TradeCost`** | ? | 间接 | 🟡 |

**`StrategyEngineTest.java` 只有 23 行 / 1 个方法**，测的还只是 `unconditionalBaseline` 这一个辅助方法——**801 行核心信号生成逻辑中，9 套策略的信号规则零断言**。

**影响**：本项目最有价值的资产（量化内核）缺少回归保护。任何人改动 166-203 行的共振逻辑（`MY_STEADY`/`MY_ULTRA`），没有任何测试会失败。

**建议（按性价比排序，3 个测试能覆盖最高风险）**：
1. **`StrategyEngine` 信号契约测试**：给定一段构造 K 线，断言各策略产生的信号**日期与方向**（golden test）。约 40 行，保护 801 行核心。
2. **`WalkForwardAnalyzer` 样本外不变性测试**：断言"用训练段选出的参数"与"测试段结果"未被混淆（防未来函数）。约 30 行。
3. `IndicatorEngine` 补 `ema/kdj/atr/macd` 断言（对照手算值）。约 50 行。

**判定：🔴 必须修**——不是为了覆盖率数字，而是**量化内核是本项目的核心资产，必须有回归保护**。这 3 个测试合计约 120 行，能把核心逻辑锁死。

---

## 4. 根目录残留文件

### 4.1 事实确认

```
根目录 .java 文件数：85 个    ← 比预估的 40 个更多
.dump/rebuilt.java   47KB    Sep 21（已在 .gitignore）
tools/ 下 5 个 .java  BacktestAudit(45KB) / RsiPoolTest(23KB) / DiffCheck / MergeDump / SplitDump
.laji/               临时目录（scratch/ tool-results/）
```

### 4.2 是否被 Maven 编译：**否，已确认** ✅

**证据 1** —— `pom.xml` 全文（我已完整读取）**没有 `<sourceDirectory>` 覆盖**，只有 `<build>` 下的 `finalName` 和两个 plugin。Maven 默认 `sourceDirectory = src/main/java`，因此根目录 `.java` **不参与编译**。

**证据 2** —— `ls *.class` 在根目录**无任何输出**。若曾被编译，必然留下 `.class`。

**证据 3** —— `target/classes/com/yan/stockreview/` 下只有 `config/ controller/ dto/ entity/ job/ market/ repository/ service/ strategy/ util/` 十个包，**无根级 class 文件**（如无 `StrategyEngine.class` 位于包根）。

### 4.3 是否与 src 下重复：**是，且已过时（stale）** 🔴

抽查对比（同包同名声明）：

| 文件 | 根目录 | src 下 | 差异 |
|------|-------|-------|------|
| `StrategyEngine.java` | 39,362 B / **Sep 26 15:52** | 40,998 B / **Oct 10 21:03** | src 更新，**差 1.6KB** |
| `QuoteClient.java` | 50,794 B / Oct 3 10:41 | 52,511 B / **Oct 11 11:00** | src 更新，**差 1.7KB** |

两者 `package` 声明完全相同（如根 `StrategyEngine.java:1` = `package com.yan.stockreview.strategy;`）。

**且未被 git 跟踪**：
```
$ git ls-files --error-unmatch StrategyEngine.java
error: pathspec 'StrategyEngine.java' did not match any file(s) known to git
```

### 4.4 危害评估 🔴

| 风险 | 说明 |
|------|------|
| **IDE 误编辑** | IntelliJ 会把根目录 `.java` 当作独立源文件（虽不在 source root，但同包声明会引发"duplicate class"提示） |
| **搜索结果污染** | 全局搜索 `class StrategyEngine` 得 2 个结果，**改错文件的概率显著**；根目录版本是旧的，改了不生效但看起来改了 |
| **copy-paste 回退** | 从搜索结果复制根目录旧版 → 覆盖 src 最新版 → **静默丢失 Oct 10 的 1.6KB 改动**。这是最实际的损失风险 |
| **`git add .` 误提交** | 未被跟踪 ≠ 被忽略。`.gitignore` **不含根目录 `*.java`**（我已完整读取），一次 `git add .` 就会把 85 个垃圾文件提交进仓库 |

**建议（一次性清理，5 分钟）**：
1. 删除根目录 85 个 `.java`、`.dump/`、`tools/*.java`、根目录 `*.log` / `*.txt` / `subj.txt`
2. `.gitignore` 追加：`*.class`、`tools/`、`.laji/`、`compile_out.txt`、`full_compile.txt`、`build*.log`
3. **删除前先确认**：`.dump/s/` 目录内容我未逐一核对；`tools/backtest-audit-data`、`tools/pool-data` 已在 `.gitignore` 中，安全。

**判定：🔴 必须修。** 这是唯一一处"零技术含量但真实会造成损失"的问题——`.dump/rebuilt.java` 的存在说明项目经历过一次源码丢失恢复，这类事故的教训不该留在原地。

---

## 5. 数据层：H2 + Flyway

### 5.1 Flyway 设计：**思路正确，方案可行** ✅

`spring.flyway.enabled=false` + `FlywayMigrationRunner` 手动执行，这个反常配置**有充分理由**且注释写得很清楚：

```java
// FlywayMigrationRunner.java:16-19
// Flyway 默认在 Hibernate 建表之前跑，而 ddl-auto=update 是把表建出来的那一方；
// 迁移里若 CREATE INDEX 引用了还不存在的表会直接失败。
```

`baselineOnMigrate(true)` + `baselineVersion("0")` 处理老库，`try-catch` 只告警不阻断启动（`49-51`）——对单机工具是正确取舍。

`applyWatchCodeUnique()`（56-67）建唯一索引失败时**降级为普通索引并告警**，而不是让应用起不来——这个容错设计很务实（对应 `WatchlistService.java:111-113` 的重复录入校验）。

### 5.2 KlineBar 表设计：🔴 **缺索引**

```java
// entity/KlineBarEntity.java:13
@Table(name = "kline_bar", uniqueConstraints = @UniqueConstraint(columnNames = {"secid", "bar_date"}))
```

**问题 1：`bar_date` 是 `String` 而非 `LocalDate`** 🟡

```java
// entity/KlineBarEntity.java:23-24
@Column(name = "bar_date", nullable = false, length = 16)
private String barDate;
```

对比：`TradeRecord` 用的是 `LocalDate`（`TradeRecordRepository.java:9` 的 `findByTradeDateBetween`）。`kline_bar` 用字符串导致：
- 排序依赖字符串字典序（`"2024-01-09" < "2024-01-10"` 恰好正确，但这是**巧合**，非类型保证）
- 无法做日期范围查询（`BETWEEN '2024-01-01' AND '2024-12-31'` 只能靠字典序）
- 无法用 H2 的日期函数

**影响**：当前**尚可**（`StrategyEngine`/`WalkForwardAnalyzer` 全部在内存里用字符串比较，`WalkForwardAnalyzer.java:226` 的 `d.compareTo(...)`）。但未来加"按日期增量同步"会立刻卡住。

**问题 2：`kline_bar` 没有显式索引** 🔴

`V1__indexes.sql` 建了 4 个索引，**全部是 `trade_record` / `discipline_event` / `trade_plan`**：
```sql
-- V1__indexes.sql:3-6 全文
CREATE INDEX IF NOT EXISTS idx_trade_code_date  ON trade_record (code, trade_date);
CREATE INDEX IF NOT EXISTS idx_trade_date       ON trade_record (trade_date);
CREATE INDEX IF NOT EXISTS idx_discipline_code_status ON discipline_event (code, status);
CREATE INDEX IF NOT EXISTS idx_trade_plan_code_status ON trade_plan (code, status);
```
**`kline_bar` 一个索引都没有。** `KlineStore.load()`（`KlineStore.java:27`）的 `findBySecidOrderByBarDateAsc(secid)` 是**全表扫描 + 排序**。

**缓解因素**：唯一约束 `(secid, bar_date)` 会隐式产生一个唯一索引，所以查询能走上该索引。**所以当前不算严重**——但这是"依赖 JPA 隐式行为"的脆弱设计，且 `MODE=MySQL` 下隐式索引行为不应假设。

**问题 3：`KlineStore.save()` 的读写模式** 🟡

```java
// market/KlineStore.java:44
for (KlineBarEntity row : repository.findBySecidOrderByBarDateAsc(secid)) {  // 全量读
    existing.put(row.getBarDate(), row);
}
// ... 48-64: 逐条比对，只 saveAll 变化的
```

每写一次先全量读回该 secid 全部行，在内存里比对。数据量小（单股 250-500 行）时没问题，但这是 **read-modify-write**，并发写同一 secid 会丢更新。

**判定：🟡 建议修。最小改动**：
1. `V3__kline_index.sql` 显式补 `CREATE INDEX IF NOT EXISTS idx_kline_secid_date ON kline_bar (secid, bar_date);`（1 行，消除对隐式索引的依赖）
2. `bar_date` 改 `LocalDate` 需要数据迁移，**建议暂缓**，在 `KlineBarEntity` 加注释说明当前依赖字典序的事实，避免后人误改。

### 5.3 N+1 查询：**发现 1 处明确 + 1 处隐含** 🔴

**① `DisciplineService.scan()` — 循环内查库** 🔴

```java
// service/DisciplineService.java:86-105
for (WatchStock s : holdings) {
    ...
    var open = repository.findFirstByCodeAndStatusOrderByIdDesc(s.getCode(), "OPEN")   // ← 第88行：每次循环一次查询
         .orElse(null);
    ...
    if (price < stopLine && open == null) {
        var last = repository.findFirstByCodeOrderByIdDesc(s.getCode())                  // ← 第94行：可能再查一次
             .orElse(null);
        ...
        repository.save(ev);                                                            // ← 第105行：INSERT
    }
}
```

**问题**：持仓 N 只 → **至少 N 次 SELECT**，破线时再多 1 次 SELECT + 1 次 INSERT。

**影响**：H2 本地文件库单连接很快（`hikari.maximum-pool-size=8`），当前几十只自选体感不明显。但 `scan()` 是纪律扫描，写入是**有业务含义的事件**（破线记录），随自选股增长会线性变慢；且这个方法由定时任务调用（`WatchPriceRefreshJob`），阻塞会拖累整批刷新。

**建议（最小改动，约 8 行）**：循环外一次性把 OPEN 事件和"每只票最后一条事件"读进 Map：
```java
Map<String, DisciplineEvent> openByCode = repository.findByStatusOrderByTriggerDateDesc("OPEN")
        .stream().collect(Collectors.toMap(DisciplineEvent::getCode, e -> e, (a,b)->a, LinkedHashMap::new));
```
循环内改为查 Map。**只读操作，不改变任何业务语义。**

**② `WatchlistService.toRow()` — 循环内查 plan** 🟡

```java
// service/WatchlistService.java:687
tradePlanRepository.findFirstByCodeAndStatusOrderByIdDesc(s.getCode(), "OPEN").ifPresent(plan -> {...});
```
在 `toRow()` 内，而 `toRow()` 被 `positionOverview()` 的循环（244 行）逐个调用 → **N+1**。同样 1 次查询/持仓。

**建议**：`positionOverview` 循环外 `findByStatusOrderByPlanDateDescIdDesc("OPEN")` 建 Map，一次读完。

**③ 隐含 N+1（非数据库）** 🟡
`WatchlistService.toRow()` 每行调 `lastAtr()`（`818-829`）→ `quoteClient.peekKline()`。虽然 `peekKline` 走 Caffeine，但**首次冷缓存时每只票一次落库查询**。`QuoteClient.java:101` 有 `Semaphore(4)` 限流保护，可接受。

**判定：① 是 🔴 必须修**（纪律事件是业务事件，且修复零风险）；②③ 🟡 建议修。

---

## 6. 可演进性：未来加功能时的阻碍

以你给的三个约束（更多策略 / 移动端 API / 实盘自动下单）逐一评估。

### 6.1 加更多策略 —— 🟡 阻碍明确但可解

**当前耦合点**：`StrategyEngine.java:105-203` 是一个 **140 行的 `if (use.contains(XXX))` 链**，9 个策略平铺。`analyze()` 的方法签名已经用了 `Collection<String> selected` 参数（`StrategyEngine.java:71-76`），说明作者已有扩展意识。

**新增第 10 套策略要改的地方**：
1. `StrategyEngine.java:32` 加常量
2. `StrategyEngine.java:44` 加 `NAMES.put(...)`
3. `StrategyEngine.java:105-203` 的循环里加 `if` 块（**这个位置最脏**——所有策略挤在一个方法体里）
4. `StrategyEngine.java:485-528` `snapshotOf` 加 case
5. `StrategyEngine.java:540-552` `explainOf` 加 case
6. `StrategyCatalog.java` 加描述
7. `MetaController.java` 如需前端文案再加一行

**7 处、跨 3 个文件，其中 3 处是同一个方法内**。第 3 步最危险：`analyze()` 已经 167 行、嵌套 6 层 `if`。

**建议（渐进式，不必一次做完）**：
先做**接口化**（不动现有逻辑，~80 行）：
```java
// strategy/StrategyRule.java（新增接口）
public interface StrategyRule {
    String id();
    String name();
    /** 只看第 i 根及其历史，判定当日是否产生信号（禁止访问 i 之后的数据） */
    List<SignalPoint> evaluateAt(int i, IndicatorContext ctx);
}
```
把 `MY_STEADY`/`MY_ULTRA` 两个最复杂的先搬进去。**关键设计约束**：`evaluateAt(int i, ...)` 的签名从接口层就**物理禁止未来函数**——这是量化系统最容易出致命 bug 的地方（`WalkForwardAnalyzer.java:33-35` 注释已论证"信号只需算一次，按日期切交易不会引入未来信息"，接口化能把这个保证固化下来）。

第二阶段再搬 `MA_CROSS`/`MACD` 等简单策略。

**改造顺序建议：先做 §2.3 的文案拆分（`LessonComposer`）→ 再做 `StrategyRule` 接口化**。前者缩小 `analyze()` 的认知负担，后者降低新增策略成本。

### 6.2 加移动端 API —— 🟢 阻碍很小

**现状评估：几乎不需要为移动端做任何架构改动。**

✅ 已有 `@RestController` + `/api` 路径规范（`TradeController.java:23`）——移动端可直接复用
✅ 已有 `ApiExceptionHandler` 统一异常（`config/ApiExceptionHandler.java`）
✅ `api.js:1-22` 的 `getJSON` 已处理 `r.json().message` 错误提取 —— **说明后端已统一 `{message}` 错误格式**，移动端（原生 App）能直接解析
✅ DTO 层已是 record（`SignalPoint`、`SimTrade`、`TradeStats`），JSON 契约稳定

**唯一的小问题**：`TradeController.java:48,53` 用 entity 当 `@RequestBody`（§1.2）——移动端 App 构造请求体时，如果 entity 加字段会静默改变契约。**按 §1.2 改 DTO 后，这个问题自动消失**。

**建议**：为移动端做 API 时，只需**在 `/api` 下加 `/api/mobile/*` 路径前缀 + 更精简的 DTO**，不需要改架构。这三件事都不在此评审范围。

### 6.3 加实盘自动下单 —— 🔴 **这是最大阻碍，3 处**

这是三个约束里唯一需要**结构性改造**的。按阻碍严重度排序：

**阻碍 1：券商交易接口无处安放** 🔴

`market/` 包现在只有 `QuoteClient`（行情）+ `KlineStore`（存储）+ `MarketCodeUtil`（代码）。**没有任何"下单"抽象**。

问题在于 `QuoteClient` 的形态是**"一个大类里 6 个 URL 端点 + 3 个降级源 + 缓存"**，而交易接口的特征完全相反：**单端点、强事务、要幂等、要重试、要审计、绝不能降级**（行情挂了可以换源，订单不能"降级到腾讯"）。

把下单逻辑塞进 `QuoteClient` 是**架构上的降级**。

**建议**：新建独立包，**不要动 `QuoteClient`**：
```
broker/
  BrokerClient.java          ← 接口：placeOrder/cancelOrder/queryPosition
  BrokerOrder.java           ← 订单实体（含幂等键 clientOrderId）
  BrokerException.java       ← 区分「可重试」与「不可重试」
  paper/PaperBrokerClient.java ← 模拟盘（先做这个，可测试）
```

**阻碍 2：无事务边界保护的资金写入路径** 🔴

现在的"实盘"操作全是**用户手动点**：
- `WatchlistService.add/update` 有 `@Transactional`（108、117、149、191 行）
- 但 `DisciplineService.scan()`（64 行）**没有 `@Transactional`**——它在一个循环里做 SELECT + INSERT + UPDATE（88/94/105/108/117 行）。中途异常会导致**部分纪律事件已写、部分未写**（破线记录漏记 = 风控漏扫）。

**影响**：这是**数据一致性**问题，不只是"加个功能"。`DisciplineService.java:76-78` 已有注释"纪律扫描拉取行情失败，本次可能漏扫"，作者意识到了漏扫风险，但没意识到**写入中途失败**也会漏扫。

**建议**：给 `scan()` 加 `@Transactional`，同时按 §5.3① 修 N+1。**这一条建议立即做，与是否加自动下单无关。**

**阻碍 3：`WatchStock` 实体是"自选+持仓+纪律线"三合一** 🟡

```java
// service/WatchlistService.java:44-52  资产类别识别逻辑写在 service 的 static 方法里
public static boolean isEtfCode(String code) {...}
// :66-71
public static double effectiveStopPct(WatchStock s) {...}
```
`effectiveStopPct` 被 `DisciplineService.java:204` 和 `WatchlistService:70` 调用。一个实盘系统需要**独立的持仓表**（可平仓、可部分卖出、有成本价调整历史），而当前持仓是 `WatchStock` 上的三个可空字段（`shares`/`costPrice`/`costAmount`）——**只能表达"现在持有多少"，无法表达"怎么变成这样的"**。

**建议**：加自动下单调试时，新建 `entity/Position.java` + `entity/TradeLot.java`（分批建仓/部分卖出）。**不要重构 `WatchStock`**（它作为自选列表是合适的），两者并存，逐步迁移。

### 6.4 改造顺序建议（按"风险/收益比"排序）

```
第 0 优先（零风险、立即做、约 1 小时）
  ├── 删除根目录 85 个 .java + .dump/ + tools/*.java
  ├── RiskService:41-42 改为引用 TradeParams/TradeSimulator 常量   ← §3.3，消除分叉
  ├── StrategyService.ttLevels 改用 IndicatorEngine.sma             ← §2.4 E
  └── DisciplineService.scan() 加 @Transactional                    ← §6.3 阻碍 2

第 1 优先（消除已知性能缺陷，约 2 小时）
  ├── DisciplineService.scan() 修 N+1                                ← §5.3①
  ├── WatchlistService.toRow() 修 N+1（plan 预加载 Map）            ← §5.3②
  └── V3__kline_index.sql 补 kline_bar 索引                          ← §5.2

第 2 优先（保护核心资产，约 3 小时）★ 最高性价比
  ├── StrategyEngine 信号契约测试（golden test）                      ← §3.4
  ├── WalkForwardAnalyzer 样本外不变性测试                            ← §3.4
  └── IndicatorEngine 补 ema/kdj/atr/macd 断言                        ← §3.4
      → 做完这一步再动任何核心逻辑才有安全网

第 3 优先（为重构铺路，量化内核减负）
  ├── StrategyEngine → 抽出 LessonComposer（文案 180 行）              ← §2.3
  ├── WatchlistService → 抽出 SectorClassifier（正则 11 条）          ← §2.2
  └── QuoteClient → 拆 QuoteSource 三件套（保留门面）                  ← §2.1

第 4 优先（架构演进，有明确需求再做）
  ├── StrategyRule 接口化（加更多策略时）                              ← §6.1
  ├── TradeRecord/TradePlan 收口 DTO（加移动端 API 时）               ← §1.2 / §6.2
  └── broker/ 包 + Position 表（加自动下单时）                        ← §6.3
```

**第 2 优先必须排在第 3 优先之前**——先有测试网，再动核心。这是唯一一条我建议**不要跳过**的顺序约束。

---

## 7. 一页总结

### 做得好的地方（建议保持）

1. **量化内核零框架依赖** —— `strategy` 包 11 个文件只 import `dto`/`util`，可单元测试、可移植
2. **回测与实盘真共用一套逻辑** —— `WalkForwardAnalyzer`/`TradeParams`/`unconditionalBaseline` 全部复用 `TradeSimulator`，作者显然清楚量化系统最常见的自欺方式
3. **`TradeParams` 参数化** —— 把 2×ATR/1R/2R/20日抽成 record，才有样本外验证和敏感性检验
4. **repository 层干净** —— 88 行、零 `@Query`、零业务逻辑
5. **Flyway 手动执行的取舍有充分理由** —— 注释解释了 `ddl-auto` 与 Flyway 的时序冲突，不是随手配置
6. **`api.js` 统一错误处理** —— 已按 `{message}` 契约设计，移动端可复用
7. **注释质量异常高** —— `TradeSimulator.java:14-37`、`WalkForwardAnalyzer.java:19-35`、`TradeParams.java:8-17` 都在解释"为什么这样设计"而非"做了什么"。这是稀缺品质。

### 最致命的一个问题

**如果只能修一件事：`StrategyEngine` 的 801 行核心信号逻辑只有 1 个测试方法，且测的不是信号本身**（§3.4）。

量化内核是本项目唯一的核心资产，也是唯一"改错了不会报错、只会悄悄让所有历史回测结论失效"的部分。**先补测试网（第 2 优先），再动任何核心逻辑。**

### 需要立刻做的（按性价比）

1. 删根目录 85 个 `.java` 副本 —— 5 分钟，消除"改错文件"的实际损失风险
2. `RiskService:41` 的 `STOP_ATR = 2.0` 改引用 —— 3 行，消除唯一的回测/实盘口径分叉点
3. 补 `StrategyEngine` 信号契约测试 —— 约 40 行

---

> **本次评审为只读，未修改任何文件。**
> 所有 `文件:行号` 证据均可通过 `Read` 直接复核。
