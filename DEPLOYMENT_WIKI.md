# Let's Learn English! — 服务器管理员部署 Wiki

> **适用版本**: 1.0.7+（含 Phase 3 全部功能批次）
> **最后更新**: 2026-10-16
> **作者**: sqkl520
> **GitHub**: https://github.com/sqkl520/Minecraft-server-plugin-Let-s-learn-English

---

## 目录

1. [插件概述与功能说明](#1-插件概述与功能说明)
2. [系统环境要求](#2-系统环境要求)
3. [前置依赖组件](#3-前置依赖组件)
4. [详细安装步骤](#4-详细安装步骤)
5. [服务端配置指南](#5-服务端配置指南)
   - [5.9 多子服时区一致性（硬性前提）](#59-多子服时区一致性硬性前提)
6. [常见问题排查与解决方案](#6-常见问题排查与解决方案)
7. [更新与维护流程](#7-更新与维护流程)
8. [命令行指令参考](#8-命令行指令参考)

---

## 1. 插件概述与功能说明

### 1.1 简介

**Let's Learn English!** 是一款面向 Minecraft 服务器的游戏化英语学习插件。它将英语学习与 Minecraft 的游戏机制深度结合，让玩家在游戏过程中自然地学习和巩固英语词汇、练习情景对话。

### 1.2 核心功能模块

| 模块 | 说明 |
|------|------|
| **单词学习系统** | 三种答题模式（拼写 / 选择 / 填空），支持连击 Combo 系统，基于艾宾浩斯遗忘曲线智能复习；`word-system.enabled` 模块开关 + 各模式独立开关 |
| **错题本** | 答错 3 次自动收录的困难单词列表，支持独立练习与移除（属 `word-system` 域） |
| **AI 情景对话系统** | 6 个内置场景（餐厅、机场、购物、酒店、医院、自由对话）+ 3 个难度档（简单/中等/困难），基于 DeepSeek API，支持历史回顾、会话小结与 AI 点评（`ai-chat.feedback`） |
| **个人场景管理** | 玩家可用分享码导入/导出 AI 场景为「个人场景」（每人上限 30 个），场景选择页内置管理 GUI（查看/删除、行内二次确认） |
| **单词对决** | 双人实时抢答对决，先得 5 分者胜，支持掉线宽限与 BossBar 倒计时 |
| **每日挑战与签到** | 每日行为挑战（答题/会话/连击/AI 对话）+ 每日单词挑战；每日签到按连续天数递增金币 |
| **赛季系统**（默认关闭） | 固定周期赛季（时长与首季开始日可配）：榜单第 4 tab、`/le season` 聊天快览、`%lle_season%` 系列占位符、按名次自动结算金币（top1/top3/top10/参与奖） |
| **进度与奖励系统** | 排行榜（金币/单词/连击/赛季榜）、成就系统（22 个）、金币奖励（Vault） |
| **英语广场与动态流** | 玩家列表 + 周/月/总榜 + 「动态」模式（学习动态流 + 鼓励按钮 + 进服摘要） |
| **个人主页** | 学习统计（已学单词、正确率、学习次数、金币、成就），隐私设置，过往学习日历 |
| **成就墙** | 54 格界面按 5 类（学习/复习/坚持/社交/财富）分组展示 22 个成就，含解锁日期、进度行、前置提示与限时倒计时 |
| **家长/老师报告** | `/lea report <玩家\|all> [week\|lastweek\|<N>d]` 生成纯文本 TXT 学习报告（独立权限 `letslearnenglish.report`） |
| **新手引导** | 首次 3 步引导线（选词库 → 3 词迷你会话 → 查看成就），发放《新手引导手册》，`/le guide` 可查进度 |
| **中英双语界面** | 全界面 100% 双语覆盖，玩家可在主菜单一键切换语言 |
| **模块级开关（9 个）** | word-system / ai-chat / duel / checkin / daily-challenges / leaderboard / achievements / rewards 与 progress-system 伞开关，统一「入口隐藏 + 事件静默 + 数据保留」三层语义，`/lea reload` 即时生效 |
| **班级系统**（默认关闭） | 管理型班级：管理员用 `/lea class` 建班/加人（一人一班），玩家 `/le class` 查看班级与班级榜 |
| **配置全自定义** | 所有 GUI 物品材质和位置可配置，语言文件全可控 |

### 1.3 技术架构概览

```
┌─────────────────────────────────────────────────────┐
│                 Let's Learn English!                 │
├─────────────────────────────────────────────────────┤
│  Commands   │  /le (玩家)  │  /lea (管理员)          │
├─────────────────────────────────────────────────────┤
│  GUI Layer  │  MainMenu / WordLearning / Profile    │
│             │  EnglishSquare / AchievementWall / etc│
├─────────────────────────────────────────────────────┤
│  Core       │  WordManager / WordLearningManager    │
│             │  AIChatManager / DuelManager          │
│             │  DailyChallengeManager / SeasonManager│
│             │  SocialManager / OnboardingManager    │
│             │  ProgressManager / AchievementManager │
├─────────────────────────────────────────────────────┤
│  Data       │  SQLite / MySQL  (via DatabaseManager) │
├─────────────────────────────────────────────────────┤
│  Listeners  │  ChatAnswer / GUIMenu / Chat / Join   │
├─────────────────────────────────────────────────────┤
│  API        │  LetsLearnEnglishAPI (供其他插件调用)  │
└─────────────────────────────────────────────────────┘
```

---

## 2. 系统环境要求

### 2.1 服务端要求

| 项目 | 最低要求 | 推荐配置 |
|------|---------|---------|
| **服务端核心** | Paper 1.21.4（不保证 Spigot 兼容） | Paper 1.21.4 – 1.21.11 或 26.1+，见下方选包表 |
| **API 版本** | 1.21（`-mc26` 包为 26.1） | 同上 |
| **Java 版本** | Java 21（`-mc26` 包需 Java 25） | 同上 |

### 两个产物，按服务端版本选一个

本项目发布**两个 JAR**，源码相同、只是编译目标不同：

| 产物 | 支持的服务端 | 需要的 Java | 说明 |
|---|---|---|---|
| `Let's Learn English!-<版本>.jar` | **MC 1.21.4 – 1.21.11** | **Java 21+** | 用 paper-api 1.21.4 编译。普适包，绝大多数服主用这个 |
| `Let's Learn English!-<版本>-mc26.jar` | **MC 26.1+**（含 26.2 / 26.3 / 26.4…） | **Java 25+** | 用 paper-api 26.3 编译。**26.x 服务端必须用这个包** |

**为什么必须分成两个**：Paper 的 API 是编译期绑定的。用 1.21.4 的 API 编出来的代码，
虽然能在 26.x 的 JVM 上加载运行（实测：1.21.4 编出的 JAR 放进 26.3 的 classpath，
插件主类 78 个方法全部解析成功），但它**用不到 26.x 新增的 API**；反过来，用 26.x 的
API 编译又要求构建机装 JDK 25。

**装错包的典型症状**：
- 在 26.x 服务端装普通包 → 大概率能启动，但若插件某处触发 26.x 才修正的行为，可能报错
- 在 1.21.x 服务端装 `-mc26` 包 → 服务端直接拒绝加载（`api-version: 26.1` 高于服务端版本）

> `plugin.yml` 中 `api-version` 由构建 profile 注入：普通包 `"1.21"`、`-mc26` 包 `"26.1"`。
> `VersionAdapter` 的运行期判定范围为 **1.21.4 – 1.21.11**；在 26.x 上它会把版本识别为
> 「年份式」，并提示「需 Java 25 / 请确认使用了 -mc26 包」。
>
> **未经实测的部分**：`-mc26` 包的 `api-version` 定在 `26.1` 是根据「26.1–26.3 属同一代
> API、只做加法」推断的，手上只有 26.3 的 jar 可核对，没有 26.1 的真实服务端可跑。
> 若在 26.1 上遇到问题，请反馈。
>
> **为什么只保证 Paper**：代码直接使用了 Paper 专属 API——Adventure 的 `net.kyori.adventure.text.Component` / `Title` / `LegacyComponentSerializer`（`AchievementManager.java`、`OnboardingManager.java`、`VersionAdapter.java:58`）与 Paper 的 `Server#getMinecraftVersion()`（`LetsLearnEnglish.java:143`、`VersionAdapter.java:25`）。这些在 Spigot 上不存在，加载即 NoSuchMethodError / NoClassDefFoundError，因此不能用 Spigot 1.21 运行。

### 2.2 硬件资源占用

| 指标 | 预估值 |
|------|--------|
| **内存占用** | ~15-30 MB |
| **CPU 占用** | 极低（仅定时保存和复习通知有微量调度开销） |
| **磁盘占用** | ~5 MB（插件 JAR 约 3 MB = 本体约 0.7 MB + 内置 MySQL JDBC 驱动约 2.5 MB + 数据库 + 配置文件；词库扩充后随数据目录增长） |

> 插件所有定时任务（自动保存、复习通知、备份）均为异步执行，不会阻塞主线程影响服务器 TPS。

---

## 3. 前置依赖组件

### 3.1 必需依赖

**无硬性必需依赖。** 插件可独立运行。

### 3.2 软依赖（可选，增强功能）

| 插件 | 用途 | 下载 |
|------|------|------|
| **PlaceholderAPI** | 提供 `%lle_*%` 占位符变量，供其他插件（如计分板）显示学习数据 | [SpigotMC](https://www.spigotmc.org/resources/placeholderapi.6245/) |
| **Vault** | 经济系统对接，答题获得金币奖励 | [SpigotMC](https://www.spigotmc.org/resources/vault.34315/) |

> 历史版本的 Citizens NPC 交互已移除（当前代码无任何 Citizens / NPC 引用），不再需要安装 Citizens。

### 3.3 依赖加载顺序

```
Plugins 目录加载顺序（由 Bukkit 自动处理）:
  1. Vault（如有）
  2. PlaceholderAPI（如有）
  3. LetsLearnEnglish ← 本插件
```

> 插件的 `plugin.yml` 中已声明 `softdepend`，Bukkit 会自动确保软依赖插件先于本插件加载。

---

## 4. 详细安装步骤

### 4.1 首次安装

#### 步骤 1：获取插件 JAR 文件

从以下渠道获取最新版本的 JAR 文件：
- GitHub Releases: `https://github.com/sqkl520/Minecraft-server-plugin-Let-s-learn-English/releases`
- 自行编译: `mvn clean verify`（源码仓库中；含测试与 JaCoCo 覆盖率门禁。仅想快速打包可用 `mvn clean package -DskipTests`，但不要用它验证改动）

文件名为: `Let's Learn English!-{版本号}.jar`（如 `Let's Learn English!-1.0.7.jar`）

#### 步骤 2：放置 JAR 文件

将 JAR 文件复制到服务器的 `plugins/` 目录中：

```
服务器根目录/
├── plugins/
│   ├── Let's Learn English!-1.0.7.jar  ← 放这里
│   ├── Vault.jar (可选)
│   ├── PlaceholderAPI.jar (可选)
│   └── ...
├── server.properties
└── ...
```

#### 步骤 3：重启服务器或热加载

**方法 A — 重启服务器（推荐）**:
```bash
# 在服务器控制台中
stop
# 然后重新启动服务器
```

**方法 B — 热加载（仅适用于已安装旧版本、正在升级的情况）**:
```
plugman load LetsLearnEnglish
```
> 不推荐使用 PlugMan 进行首次安装，部分功能可能无法正确初始化。

#### 步骤 4：验证安装

服务器启动后，在控制台中应能看到以下日志输出：

```
[LetsLearnEnglish] ============================================
[LetsLearnEnglish]   Let's Learn English! v1.0.7
[LetsLearnEnglish]   Plugin enabled successfully! (Time: XXXms)
[LetsLearnEnglish] ============================================
[LetsLearnEnglish] Vault economy integration enabled.         (如果安装了 Vault)
[LetsLearnEnglish] Loaded 0 player language preferences.
[LetsLearnEnglish] Daily study reminder scheduled at hours: [9, 14, 20]
[LetsLearnEnglish] Database auto-backup scheduled every 1440 minutes, keeping up to 7 backups.
```

在游戏中用管理员身份执行:
```
/lea info
```

应看到:
```
===== 英语学习 信息 =====
版本: 1.0.7
服务端版本: 1.21.4
版本兼容性: true
数据库: sqlite
======================================
```

#### 步骤 5：首次生成的目录结构

插件首次启动后，会在 `plugins/LetsLearnEnglish/` 下自动生成以下文件（目录名取自 `plugin.yml` 的插件名 `LetsLearnEnglish`，不是中文名）:

```
plugins/LetsLearnEnglish/
├── config.yml                    ← 主配置文件
├── ai_config.yml                 ← AI 对话：DeepSeek API 密钥（需手动创建，见下）
├── ai_scenarios.yml              ← AI 场景与难度提示词配置
├── achievements-config.yml       ← 成就开关/时间限制配置（唯一生效的成就配置文件）
├── achievements.yml              ← 旧版成就定义（已废弃，仅供参考，勿编辑）
├── playerdata.db                 ← SQLite 数据库
├── player_lang.yml               ← 玩家语言偏好（自动维护）
├── messages/
│   ├── zh.yml                    ← 中文语言文件
│   └── en.yml                    ← 英文语言文件
├── words/
│   ├── beginner.yml              ← 初级词库（487 词）
│   ├── intermediate.yml          ← 中级词库（355 词）
│   └── advanced.yml              ← 高级词库（515 词）
├── words-version.txt             ← 内置词库已安装版本（WORD_BANK_VERSION 闸门，勿手改）
├── words-backup-v<旧版本>-<时间戳>/  ← 词库升级前的自动备份（只在升级触发时生成）
├── player_scenarios/             ← 玩家个人 AI 场景（按 UUID 落盘，导入分享码时生成）
│   └── <uuid>.yml
├── exports/                      ← 导出目录（管理员导出/报告落盘）
│   └── reports/                  ← /lea report 生成的报告 TXT
├── audio/                        ← TTS 音频缓存目录（总是创建；配 VoiceRSS 密钥后仅在后台缓存 .wav，当前版本不播放，见 5.8.13）
└── backups/                      ← 数据库自动备份目录
    ├── playerdata.db.20260601-143022.bak
    └── ...
```

> `dialogues/` 目录为旧版功能残留，当前代码零加载点，已废弃——目录结构里不再列出。

**配置 AI 对话（可选）**：首次启动不会自动生成 `ai_config.yml`，需手动在 `plugins/LetsLearnEnglish/` 下创建并填入 DeepSeek API 密钥:

```yaml
# plugins/LetsLearnEnglish/ai_config.yml
api-key: "你的DeepSeek_API密钥"
```

未配置时控制台会告警 `ai_config.yml not found!`，AI 对话不可用（其余功能不受影响）；改好后可执行 `/lea reload` 或点击场景选择页的「刷新 API 密钥」按钮热加载。

### 4.2 配置文件权限建议

```bash
# Linux 上建议设置
chown -R minecraft:minecraft plugins/LetsLearnEnglish/
chmod 755 plugins/LetsLearnEnglish/
chmod 644 plugins/LetsLearnEnglish/*.yml
chmod 644 plugins/LetsLearnEnglish/*.db
```

---

## 5. 服务端配置指南

### 5.1 主配置文件: `config.yml`

配置文件使用 YAML 格式，修改后执行 `/lea reload` 即可热重载大部分键，无需重启服务器。**少数启动快照键例外**（见 5.7 节「需重启生效的键」清单）。

#### 5.1.1 通用设置 (general)

```yaml
general:
  language: "zh"              # 默认语言: zh(中文) / en(英文)
  check-updates: true         # 启动时检查更新
  auto-save-interval: 5       # 自动保存间隔(分钟), 范围 1-60
  backup:
    enabled: true             # 启用数据库自动备份
    interval: 1440            # 备份间隔(分钟), 0 禁用
    max-backups: 7            # 最大保留备份数
```

> **调试开关说明**: `general.debug` 是历史遗留死键（代码零读取点），出厂 config.yml 中仍可能保留此行但调整无任何效果；如需 AI 对话的调试日志请用 `ai-chat.debug: true`。
>
> `check-updates: false` 时跳过启动联网检查（含玩家进服的更新提示），适合无网络的内网服务器。

#### 5.1.2 消息前缀 (prefix)

```yaml
prefix:
  zh: "&8[&b英语学习&8] &f"
  en: "&8[&bEnglish&8] &f"
```

> 颜色代码使用 `&` 符号:
> - `&0` 黑色, `&1` 深蓝, `&2` 深绿, `&3` 湖蓝, `&4` 深红
> - `&5` 紫色, `&6` 金色, `&7` 灰色, `&8` 深灰, `&9` 蓝色
> - `&a` 绿色, `&b` 天蓝, `&c` 红色, `&d` 粉色, `&e` 黄色, `&f` 白色
> - `&l` 粗体, `&o` 斜体, `&n` 下划线, `&k` 乱码, `&m` 删除线, `&r` 重置

#### 5.1.3 数据库设置 (database)

**SQLite 模式（默认，适合小型服务器）**:

```yaml
database:
  type: "sqlite"
  sqlite:
    filename: "playerdata.db"
```

**MySQL 模式（适合大型服务器/跨服互通）**:

```yaml
database:
  type: "mysql"
  mysql:
    host: "localhost"
    port: 3306
    database: "letslearnenglish"
    username: "root"
    password: "your_password_here"
    table-prefix: "lle_"
```

> **说明**: 出厂 config.yml 中 `pool-size` 一行已移除（历史遗留死键）——插件使用单连接 + synchronized 双检锁、无连接池，即使手工加回也无实际效果。
>
> **MySQL 驱动**: `mysql-connector-j` 已通过 maven-shade-plugin 打包进 JAR（`pom.xml` 的 `shade-mysql-driver` execution，仅打入该驱动，paper-api / VaultAPI / placeholderapi 仍是 provided），使用 MySQL 后端无需额外放置驱动。若你使用自行构建的 JAR 而报 `ClassNotFoundException: com.mysql.cj.jdbc.Driver`，请确认构建时该 execution 执行过（产物约 3MB，`unzip -l` 能看到 `com/mysql/`），或直接使用官方 JAR。
>
> **MySQL 连接失败的后果**: `DatabaseManager.initialize()` 捕获 `SQLException` 后先记一条 `SEVERE`（"Database initialization failed! Plugin may not function correctly."），随后 `throw new RuntimeException(...)`；该异常从 `onEnable` 抛出，Paper 会把插件标记为启用失败并禁用（控制台显示本插件报错，依赖其 API 的功能不可用）。排查后修正配置需**重启服务器**（`database.*` 不在 `/lea reload` 覆盖范围内）。
>
> **MySQL 前置条件**: 需先手动创建数据库:
> ```sql
> CREATE DATABASE letslearnenglish DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
> ```

**表清单与自动迁移**

运行期共 **24** 张表：`src/main/resources/schema.sql` 定义了 **23** 张，第 24 张
`daily_coin_counters` 由 `RewardEngine.ensureDailyCoinsTable()` 在首次发币时懒建，
所以 `schema.sql` 不是完整权威。**表与列全部由插件自动创建/补齐**，你不需要手工执行任何
`CREATE TABLE` 或 `ALTER TABLE`：

- `createTables()` 在 `databaseManager.initialize()` 里执行（`onEnable` 阶段），建表一律 `CREATE TABLE IF NOT EXISTS`，SQLite/MySQL 共用同一份 DDL，仅 `AUTOINCREMENT`/`AUTO_INCREMENT` 与个别类型按后端分支；
- 存量库缺列时走 `addColumnIfMissing()`：先查元数据（SQLite `PRAGMA table_info`、MySQL `information_schema.columns`）再决定是否 `ALTER TABLE ... ADD COLUMN`，因此重复启动幂等；
- 索引走 `createIndexIfMissing()`（MySQL 8 不支持 `CREATE INDEX IF NOT EXISTS`，`schema.sql` 里的同名语句只是文档镜像）。

最新一轮新增的列是 `daily_challenges.abandoned`（`INT DEFAULT 0`）。语义：`degradeStale`
把因 AI 不可用而作废的挑战写成 `completed=1/claimed=1` 时一并置 1；学习报告的
"每日挑战完成度"分子改为 `completed = 1 AND COALESCE(abandoned, 0) = 0`，剔除这些
系统自动放弃的行（否则"玩家没做完被降级"与"玩家真完成"在列值上同形，完成数会系统性偏高）。
分母刻意不变——降级行代表"当天系统确实给过他这张挑战"，从分母剔除会把 1/3 粉饰成 1/1。
`COALESCE` 是给存量行兜底的：旧库 `ADD COLUMN` 补列后老行可能为 `NULL`。

> 因此**升级插件会就地改写现有库文件**。若你需要保留升级前的可比对快照，请停服后连
> `-wal` / `-shm` 副文件一起复制，而不是只拷 `.db`（见 6.6 节）。

> **金币分存储迁移（一次性，含升级/回滚约束）**：本版起金币流水在数据库里改存「分」（`total_coins_earned_cents` / `total_coins_spent_cents`），首次启动时由 `prefix_meta` 表的 `coin_ledger_cents_v1` 标记做一次性事务迁移（存量元值 ×100 换算，失败整体回滚且插件拒绝启动，修复后下次启动自动重试）。**约束**：① 停服换 JAR，不要热替换；② 多服共享同一 MySQL 时全部子服同批升级，禁止与旧 JAR 混跑（旧版写元列、新版写分列，互相看不见）；③ 禁止回滚旧 JAR——迁移后元列冻结，回滚会丢升级后的新账（确需回滚要手工 `UPDATE 元列 = cents列/100` 并自担风险）；④ 首启看日志：出现 `Coin ledger migrated to cents for N players` 的 INFO 即成功（N=0 也正常），`Coin cents migration FAILED and was rolled back` 的 SEVERE 属预期失败路径，按提示修库重启即可；⑤ `prefix_meta` 里的 `coin_ledger_cents_v1 = done` 行**不可手工删除**，删了下次启动会全表重放 ×100（数据灾难级）。

#### 5.1.4 单词学习系统 (word-system)

```yaml
word-system:
  enabled: true               # 模块总开关（三层语义：入口隐藏 / 事件静默 / 数据保留）
  daily-limit: 50             # 每日答题计数的发币上限, 0/负数不限制（超限后仍可答题, 仅停发金币）
  words-per-session: 10       # 每会话单词数, 范围 5-30
  answer-timeout: 30          # 答题超时(秒), 范围 10-120
  review:
    enabled: true
    intervals: [1, 6, 24, 72, 168]  # 复习间隔(小时): 1h, 6h, 1天, 3天, 7天
    mastery-threshold: 0.85         # 掌握阈值(0.0-1.0), 达到后退出复习
    mastered-review-interval-days: 30  # 已掌握单词的低频复习周期(天)
  modes:
    spelling:
      enabled: true
      case-sensitive: false   # 仅影响全词文本比较（choice 的 A/B/C/D 字母选择恒不敏感）
    choice:
      enabled: true
      option-count: 4         # 选项数量，读取时钳位 [2, 4]
      time-limit: 0           # 单题倒计时(秒): 0 = 跟随全局 answer-timeout；仅 choice 有此键
    fill_blank:
      enabled: true
      show-first-letter: true # false: 挖空卡不渲染首字母提示行
```

**要点（Phase 3 Wave 2 起已真接线，`/lea reload` 即时生效）**:

- `word-system.enabled: false` 时：主菜单【单词学习】【错题本】隐藏，`/le word`、`/le review`、`/le wrong` 拒绝；复习提醒停止、不再分配新单词挑战；已进行中的答题会话不打断，数据全保留。
- 三模式 `enabled` 开关：`/le word` 指定被关闭的模式会收到 `word.mode-disabled` 提示；三模式全关时无参 `/le word` 直接拒绝（不开死界面）；`/le word` 无参默认模式优先 `choice`（新手默认），choice 被关时按 `spelling → fill_blank` 回落。
- 判分参数（大小写 / 选项数 / 倒计时）在**开局时快照**，改动对下一局生效；提示显隐实时生效。
- 填空模式 canonical 键名为 `fill_blank`（下划线），旧名 `fill-blank`（连字符）仍被兼容读取（新名存在时优先）。
- 历史上曾存在过的 `modes.*.max-attempts`（每词尝试次数）键**已被删除**——从未被代码读取，配置文件中不再包含。

#### 5.1.5 每日金币上限 (money)

```yaml
money:
  daily-cap: 500              # 每人每天金币发放总额上限, 0 不限制; 次日自动清零
```

> 金币总闸的实际生效条件是三键叠加（内部 AND）：`progress-system.enabled` && `progress-system.rewards.enabled` && `progress-system.rewards.types.money.enabled`（默认 false，需 Vault）。超过每日上限后当天不再发币（答题可继续，只是不发奖励）。

#### 5.1.6 经济奖励系统 (progress-system.rewards.money)

```yaml
progress-system:
  enabled: true               # 进度系统伞开关（关闭后排行榜/成就/奖励三个子开关随之关闭）
  rewards:
    enabled: true             # 奖励总门（等效金币总闸）
    types:
      item:
        enabled: true         # 物品奖励开关（历史遗留键，当前无实际发放链）
      command:
        enabled: true         # 指令奖励开关（同上）
      exp:
        enabled: true         # 经验奖励开关（同上）
      money:
        enabled: false        # 需要 Vault 插件 + 经济插件
        vault-required: true
        base-amount: 10.0           # 每答对一题基础金币
        combo-bonus: true           # Combo 倍率是否影响金币
        session-complete-bonus: 50.0  # 会话完成额外奖励
        max-combo-bonus: 25.0        # 最高连击额外奖励
        review-multiplier: 1.2       # 复习金币倍率（复习比首学更值得鼓励，正向加成）
        review-penalty: false        # 复习答错是否扣钱（默认不扣，错题本已在纠错）
        review-penalty-amount: 5.0   # 复习答错扣多少
```

> 升版注意：`review-multiplier` 默认值已由旧版 `0.5`（惩罚复习）反转为 `1.2`；`review-penalty` 默认值已由 `true` 反转为 `false`。存量配置文件建议手动同步这两个默认值。
>
> `types.item` / `types.command` / `types.exp` 三键当前无实际发放链（历史遗留），仅 `types.money` 被实际读取。

#### 5.1.7 GUI 布局自定义 (gui-layout)

所有 GUI 界面的物品材质（Material）和位置（slot）都可在 `gui-layout` 段中自定义。

**slot 编号对照图**:

```
27 格箱子 (主菜单、个人主页等):
┌───┬───┬───┬───┬───┬───┬───┬───┬───┐
│ 0 │ 1 │ 2 │ 3 │ 4 │ 5 │ 6 │ 7 │ 8 │
├───┼───┼───┼───┼───┼───┼───┼───┼───┤
│ 9 │10 │11 │12 │13 │14 │15 │16 │17 │
├───┼───┼───┼───┼───┼───┼───┼───┼───┤
│18 │19 │20 │21 │22 │23 │24 │25 │26 │
└───┴───┴───┴───┴───┴───┴───┴───┴───┘

54 格箱子 (成就墙、英语广场):
┌───┬───┬───┬───┬───┬───┬───┬───┬───┐
│ 0 │ 1 │ 2 │ 3 │ 4 │ 5 │ 6 │ 7 │ 8 │  ← 第一行
├───┼───┼───┼───┼───┼───┼───┼───┼───┤
│ 9 │10 │11 │12 │13 │14 │15 │16 │17 │  ← 第二行
├───┼───┼───┼───┼───┼───┼───┼───┼───┤
│18 │19 │20 │21 │22 │23 │24 │25 │26 │  ← 第三行
├───┼───┼───┼───┼───┼───┼───┼───┼───┤
│27 │28 │29 │30 │31 │32 │33 │34 │35 │  ← 第四行
├───┼───┼───┼───┼───┼───┼───┼───┼───┤
│36 │37 │38 │39 │40 │41 │42 │43 │44 │  ← 第五行
├───┼───┼───┼───┼───┼───┼───┼───┼───┤
│45 │46 │47 │48 │49 │50 │51 │52 │53 │  ← 第六行
└───┴───┴───┴───┴───┴───┴───┴───┴───┘
```

**主菜单示例配置**（9 个按钮，Phase 3 起为完整布局）:

```yaml
gui-layout:
  main-menu:
    word-learning:
      slot: 11
      material: "BOOK"
    dialogue-practice:
      slot: 13
      material: "PAPER"
    personal-profile:
      slot: 15
      material: "DIAMOND"
    english-square:
      slot: 17
      material: "PLAYER_HEAD"
    language-toggle:
      slot: 18
      material: "RED_BED"
    daily-challenge:
      slot: 10
      material: "WRITABLE_BOOK"
    duel:                        # Phase 3 新增：单词对决
      slot: 12
      material: "DIAMOND_SWORD"
    checkin:                     # Phase 3 新增：每日签到
      slot: 16
      material: "SUNFLOWER"
  # 另有 word-learning / english-square / leaderboard / profile / achievement-wall 等段
  # 可自定义对应界面物品的 slot 与 material（见 config.yml 注释）
```

> **注意**:
> - 主菜单按钮布局占用槽位 10-18，因此 `gui.menu-size` 最小为 27（非法值一律回落 27 并记 WARNING）。
> - 模块关闭时（`duel.enabled` / `checkin.enabled` 为 false）对应按钮不渲染，该槽回落灰玻璃占位。
> - 错题本按钮的槽位/材质（`main-menu.wrong-book`，默认 slot 14 / BOOKSHELF）也走本段配置，但 config.yml 出厂文件中未显式写出（走内置默认值）。
> - 可用 Material 完整列表: https://hub.spigotmc.org/javadocs/bukkit/org/bukkit/Material.html
>
> 注意: 必须是 1.21+ 版本中存在的材质名称（如 `RED_STAINED_GLASS_PANE`，而非旧版 `STAINED_GLASS_PANE:14`）

### 5.2 成就配置文件: `achievements-config.yml`

每个成就可独立启用/禁用，并可设置限时获取窗口（**这是唯一生效的成就开关文件**）：

```yaml
achievements:
  first_word:
    enabled: true           # false: 无法获得也不显示
    time-limit:
      enabled: true         # 开启限时获取
      start: "2026-06-01 00:00"
      end: "2026-06-30 23:59"

  words_500:
    enabled: true
    time-limit:
      enabled: false        # 不限时
```

> 时间格式为 `yyyy-MM-dd HH:mm`，插件会在成就物品上自动显示倒计时/过期状态。
>
> 运行期真正生效的成就配置文件是 `achievements-config.yml`（由 `AchievementManager` 与成就墙 GUI 直读，文件名硬编码）。config.yml 中的 `progress-system.achievements.config-file` 键**无读取点（死键）**，改它不会切换配置文件——自定义文件名需改源码。

### 5.3 旧版成就定义文件: `achievements.yml`（已废弃）

`achievements.yml` 文件自带 `NOTE: This file is deprecated.` 头注，**仅作参考，请勿编辑**。成就定义（ID、中英文名称、描述、类别、目标）已硬编码在 `core/achievement/Achievement.java` 枚举中，奖励链已移除。管理员要调整的只有两类：

1. **启用/禁用与限时窗口** → 改 `achievements-config.yml`（见 5.2）。
2. **成就名称/描述** → 属于代码内枚举，需改源码（提交 Issue 或自行编译）。

当前共有 **22 个成就**（详见附录 A），按 5 类分组在成就墙展示：学习 / 复习 / 坚持 / 社交 / 财富。

### 5.4 语言文件: `messages/zh.yml` 和 `messages/en.yml`

语言文件支持 PlaceholderAPI 变量和颜色代码。版本标识为 `config-version: 28`（两份官方文件当前都是 28，叶子键共 **788** 个；`zh.yml` 与 `en.yml` 键集必须完全一致，由 `I18nVersionGateTest` 的版本→数量映射表钉死）。

> 版本升级机制：启动时若检测到本地语言文件的 `config-version` 低于插件内置版本，会执行**合并式升级**（不会覆盖你的自定义内容）：
> - 你已存在的键：**保留你的取值**（改过的措辞、颜色码、占位符都优先于官方默认值）；
> - 官方新增的键：自动补进你的文件；
> - 官方已废弃的键：**保留在文件里**（插件不再读取，但不替你删除，以免误删你自加的备注或其他插件的占位符引用）；
> - 键的类型冲突（例如你把一个分组写成了单行字符串）：以官方结构为准，你的旧值完整保留在升级前的 `.bak` 快照里；
> - 升级前会自动生成单槽备份 `messages/zh.yml.bak`（只保留最近一次升级前的版本，每次升级覆盖）。
>
> 注意：写回后会变成 Bukkit 的标准 YAML 序列化格式——**你手写的注释与键顺序不会保留**（原文在 `.bak` 里）。若你重度依赖注释，升级后可从 `.bak` 手工比对。合并只在版本落后时触发一次，版本已是最新的文件不会被改写。
>
> **存量服升级时会自动迁移，不需要你手工加键。** 上一轮从 27 升到 28 时新增了两个键：`word.usage`（`/le word` 的用法行）与 `word.extra-arguments`（参数多敲时的拒绝提示，内部把 `word.usage` 作为 `{usage}` 实参嵌入）。这两条就是 786 → 788 的全部差异；服主改过的其余取值保持不变。`word.usage` 刻意不带 `{prefix}`——带上会出现两个前缀。

**新增英文翻译**（以 `en.yml` 为例）：

```yaml
general:
  no-permission: "{prefix}&cYou don't have permission to use this command!"

word:
  session-start: "{prefix}&aStarting new learning session! Difficulty: &e{difficulty}&a, Mode: &e{mode}"
```

> 占位符使用 `{key}` 格式，在插件内部动态替换。可用占位符取决于具体的消息键。

### 5.5 词库文件: `words/*.yml`

词库文件命名即词库名称。例如 `words/beginner.yml` 对应的词库名为 `beginner`。

```yaml
difficulty: "beginner"
description: "Beginner English Word Bank"

words:
  - english: "apple"
    chinese: "苹果"
    part_of_speech: "noun"
    phonetic: "/ˈæp.əl/"
    example_sentence: "I eat an apple every day."
    synonyms: ["fruit"]
    antonyms: []
    difficulty_level: 1
    reward: 15                  # 可选, 单独覆盖该单词的金币奖励（>0 时生效；内置三词库均未使用此字段）
```

> 词条必填字段只有 `english` 与 `chinese`（非空）；`part_of_speech` / `phonetic` / `example_sentence` / `difficulty_level` 等为模板约定字段（loader 可选）。

**添加自定义词库**:

1. 在 `plugins/LetsLearnEnglish/words/` 下新建一个 `.yml` 文件（如 `animals.yml`）
2. 按上述格式编写词汇列表
3. 执行 `/lea reload` 热加载
4. 玩家即可在词库选择 GUI 中看到新词库

> 词库显示名优先查语言文件 `word-bank.difficulty-<词库名>` 键；缺失时回落为「首字母大写化」的词库名。JAR 内置自动释放的只有 `beginner.yml` / `intermediate.yml` / `advanced.yml` 三个固定名，其余词库文件按 `*.yml` 自动发现。
>
> **改过内置三份词库的服主请读 7.1 步骤 3。** 这三个固定名受 `WORD_BANK_VERSION` 闸门管理：插件启动时若 `words-version.txt` 记录的版本低于 JAR 内的 `WORD_BANK_VERSION`，它们会被**整份覆盖**（覆盖前自动备份到 `words-backup-v<旧版本>-<时间戳>/`）。判据只看这一个版本号，与插件版本号无关。自定义命名的词库文件不受影响。当前内置词库版本为 `1`。

### 5.6 对话文件: `dialogues/*.yml`（已废弃）

> **此功能已废弃**：`dialogues/` 目录为旧版（非 AI）对话系统的残留，当前代码零加载点，AI 情景对话已完全改由 `ai_scenarios.yml`（全局场景）+ `player_scenarios/`（玩家个人场景）驱动。请勿再新增 `dialogues/*.yml` 文件。

### 5.7 `/lea reload` 热重载范围

执行 `/lea reload` 会重新加载:
- `config.yml`（大部分配置段，含模块开关 `enabled` 键——均为点读式，reload 即时生效）
- `ai_config.yml` 的 `api-key`、`ai-chat.*`、`scenario.max-prompt-length` 与 `ai_scenarios.yml`（`HotReloadManager.reloadAll` 会调用 `AIChatManager.reload()`，改完 Key 无需重启）
- `achievements-config.yml`（成就开关与时间窗口；reload 会清空成就缓存，下次判定时重新读盘）
- `messages/zh.yml` 和 `messages/en.yml`（含语言版本落后时的**合并式**自动升级：保留自定义取值、补齐新键、保留废弃键、升级前生成 `.bak`）
- `words/` 下所有词库文件
- `gui-layout` 与 GUI 音效缓存（`gui.sounds.*`）
- 玩家数据缓存（reload 前会先对在线玩家落盘，防止缓存丢失）与档案缓存
- 每日金币累计缓存（`money.daily-cap` 计数清零重算）
- 统计仪表盘服务（`statistics-server.*`：reload 时按新配置重启，端口/认证改动生效）

> **不再重载/不再读取的部分**: `achievements.yml`（废弃文件，不参与运行）；`dialogues/*.yml`（幽灵目录，代码零加载点）。
>
> **AI 场景热加载**：场景选择 GUI 的「刷新 API 密钥」按钮同样走 `AIChatManager.reload()`，与 `/lea reload` 的 AI 段效果一致。**权限门是 `letslearnenglish.ai.reload`**（独立节点）：该动作重读的是全局 `ai_config.yml` + `ai_scenarios.yml`，与命令侧 `/lea reload` 的 AI 段同量级，但不含 reset / broadcast / 其他配置管理能力。`admin` 与 `ai.reload` 互不蕴含——只给 `admin` 的运营点不动这个按钮。
>
> **赛季/社交/报告等新段**：无独立 reload 钩子，但均为点读式（每次使用时直读 `config.yml`），`/lea reload` 后改动立即生效（如 `season.enabled`、`social.feed.retention-days`、`report.period` 等）。

#### 5.7.1 需重启服务器才生效的键（启动快照 / 周期任务）

以下键在**启动时**被读取一次并用于创建周期任务或构造常驻对象，`/lea reload` **不会**重排任务或重建对象，改完必须重启服务器：

| 配置键 | 代码依据 | 原因 |
|--------|---------|------|
| `general.auto-save-interval` | `LetsLearnEnglish.java:382`（`startScheduledTasks` 内 `runTaskTimer` 周期参数） | 保存任务的周期在排程时固定，reload 不重排 |
| `general.backup.enabled` / `general.backup.interval` / `general.backup.max-backups` | `LetsLearnEnglish.java:412`、`:514`、`:520`（`scheduleDatabaseBackup`） | 备份任务由 `onEnable` 排程；三个键只在启动时读一次，`max-backups` 还被快照进任务体 |
| `general.check-updates` | `LetsLearnEnglish.java:250`（`onEnable` 内唯一读取点） | 只在启动时决定是否发起联网检查，reload 不会再检查 |
| `daily-reminder.reminder-hours` | `LetsLearnEnglish.java:433`（`scheduleDailyReminders` 内 `effectiveHours` 快照） | 小时集合在排程时固化为 `final Set`，reload 不重建 |
| `tts.enabled` / `tts.cache-days` / `tts.voicerss-api-key` | `TtsManager.java:55-57`（构造函数读取） | `TtsManager` 只在 `onEnable` 构造一次（`LetsLearnEnglish.java:202`），reload 不重建 |
| `progress-system.leaderboard.update-interval` | `LetsLearnEnglish.java:420-421`（`startScheduledTasks` 内 `runTaskTimerAsynchronously` 周期参数） | 榜单刷新任务的周期在排程时固定，reload 不重排 |
| `word-system.review.intervals` / `word-system.review.mastered-review-interval-days` | `ReviewScheduler.java:33-43`（构造函数快照），实例在 `WordManagerImpl.java:49` 只构造一次 | 复习间隔数组在 `ReviewScheduler` 构造时固化；reload 只重载词库（`HotReloadManager.java:54`），不重建 scheduler |
| `database.*`（`type` / `sqlite.*` / `mysql.*`） | `DatabaseManager.java:57-91`（`initialize()` 内读取），只在 `LetsLearnEnglish.java:161` 调用一次 | 连接在 onEnable 建立，reload 不重建连接池/后端 |

> **"关得掉、开不回来"的任务类开关**：`daily-reminder.enabled`（`LetsLearnEnglish.java:405` 排程门 + `:444` 任务体内点读）与 `word-system.review.enabled`（`:399` 排程门 + `ReviewScheduler.java:51-53` 任务体内点读）在**启动时已排程**的前提下，改为 `false` 能经 reload 立即静默；但如果启动时就是 `false`（任务根本没排程），改回 `true` 必须重启。`general.backup.enabled` 更严格——只在 `:412` 读一次，reload 改 `false` 也不会停掉已排程的备份任务，必须重启。
>
> `tts.enabled` 是例外中的例外——它只被 `TtsManager` 构造函数读取，reload 完全不生效（两个方向都要重启）。
>
> **可 reload 生效的对照项**：`statistics-server.*`（reload 会重启 HTTP 服务，两个方向都生效）、`tts.pronounce-cooldown-seconds`（每次点击点读）、所有模块门 `enabled`（`ConfigManager` 点读门方法）、`ai-chat.*`（`AIChatManager.reload()`）。

### 5.8 Phase 3 新增配置段

#### 5.8.1 AI 对话 (ai-chat) 与会话小结 (ai-chat.feedback)

```yaml
ai-chat:
  enabled: true               # 模块门：false 时主菜单【AI 对话】隐藏、/le dialogue 拒绝；
                              # 进行中的对话在收到下一条消息时自动退出（不吞消息）
  api-url: "https://api.deepseek.com/v1/chat/completions"
  model: "deepseek-chat"
  max-context-pairs: 6        # 携带的最近对话轮数上限
  max-context-tokens: 2000    # 上下文 token 估算上限（System Prompt 永不裁剪）
  timeout-seconds: 15
  rate-limit-seconds: 3       # 玩家发消息频率限制
  max-input-length: 200
  debug: false                # AI 请求/响应详情日志（排查问题用）
  daily-round-limit: 30       # 每人每日 AI 请求总上限（玩家消息 + 开场白都计入）, 0 或负数 = 不限
  opening-daily-cap: 30       # 每人每日 AI 开场白次数上限（与上者同时生效）, 0 或负数 = 不限
  max-tokens: 128             # 单次回复最大 token
  count-min-rounds: 3         # 记一次"有效对话"所需的最少玩家消息数（成就/挑战计数用）
  feedback:                   # 对话小结 / AI 学习反馈（US-FB）
    enabled: true             # 对话结束时显示学习小结（本地统计，零 API 成本）
    ai-summary: true          # 追加一次 AI 总结调用（总评/纠错/推荐词），仅"达标会话"触发
    ai-timeout-seconds: 15    # AI 总结请求独立超时，超时降级为仅本地统计
    ai-max-tokens: 400        # AI 总结的 max_tokens（需容纳 JSON 结构化输出）
    transcript-max-chars: 4000  # 传给 AI 总结的对话文本上限
    max-corrections-display: 3  # 聊天栏最多展示的纠错条数（完整数据入库，历史详情页可见全部）
```

> 想彻底禁用 AI 对话请用 `ai-chat.enabled: false`（语义清晰）；`daily-round-limit: 0` 是不限而非禁用。
>
> AI 总结不计每日轮次、不占玩家冷却；`/le history` 详情页可回看完整小结与 AI 点评。

#### 5.8.2 场景分享 (scenario)

```yaml
scenario:
  max-prompt-length: 2000     # 场景 Prompt 最大长度（字符），超出拒绝保存/导入
```

#### 5.8.3 单词对决 (duel)

```yaml
duel:
  enabled: true               # 模块门：false 时主菜单按钮隐藏、发起/接受拒绝；
                              # 进行中的对局不打断，quit/gui 仍可用（自然收尾）；
                              # /lea duel cancel（管理员解散）保留可用
```

> 对决先得 5 分者胜；每题倒计时复用 `word-system.answer-timeout`（钳位 [5, 300] 秒）；BossBar 倒计时条由 `feedback.countdown.duel-bossbar` 控制。

#### 5.8.4 每日挑战 (daily-challenges)

```yaml
daily-challenges:
  enabled: true               # 模块门
  challenges-per-day: 3       # 每天分配的行为挑战数, 读取时钳位 [1, 4]（可用类型不足时按可用数分配）
  word-count: 5               # 每日单词挑战数量（从词库随机）
  word-challenge-reward: 100.0  # 完成所有单词挑战后奖励金币
  rewards:                    # 各行为挑战的奖励金币（缺键/非法/≤0 回落内置默认）
    answer_10: 30             # 答对 10 题
    session_3: 50             # 完成 3 次会话
    combo_5: 25               # 达成 5 连击
    ai_chat_5: 40             # 完成 5 轮 AI 对话
```

> 挑战奖励走 `money.daily-cap` 与金币总闸（无经济时不发币，界面提示 economy-disabled）。
>
> **自动放弃语义**：`ai-chat` 不可用时（未配 `api-key`、Key 失效，或 `ai-chat.enabled: false`），
> 已分配给玩家的 `ai_chat_5` 挑战会被 `degradeStale` 标记为「已完成 + 已领取」且**不发任何奖励**，
> 以免一个打不了的任务卡死当天整组挑战。这类行在 `daily_challenges.abandoned` 上记 `1`，学习报告的
> "每日挑战完成度"分子会剔除它们——所以报告里的完成数反映的是玩家真正做完的挑战，
> 不含系统代放弃的。AI 恢复后不再降级，次日随跨天重抽恢复正常。
> 注：`isChallengeAvailable` 据此把 `ai_chat_5` 从新一日的分配池里剔除，所以没有 Key 的服务器
> 根本抽不到它，上面的降级只影响「先有 Key、后失效」的存量行。

#### 5.8.5 每日签到 (checkin)

```yaml
checkin:
  enabled: true               # 模块门：false 时主菜单按钮隐藏、/le checkin 拒绝；
                              # 签到记录保留（停用期间连续签到自然断签属预期语义）
```

> 签到金币按连续天数递增（第 1-7 天：10 / 20 / 30 / 50 / 70 / 85 / 100；超过 7 天按 7 天循环）。奖励金额为代码内置，不受 config 配置。断签后重新从第 1 天计。

#### 5.8.6 新手引导 (onboarding)

```yaml
onboarding:
  enabled: true               # 引导线总开关（false 时不给引导书、拦截不生效、无任何提醒）
  session-words: 3            # 迷你会话单词数（复用选择题模式；答错原地重试，不判错不推进）
  give-guide-book: true       # 首次进服发放《新手引导手册》(WRITTEN_BOOK)
  require-profile-step: true  # 第 3 步（打开个人主页）是否必需；false = 迷你会话完成即整段完成
  remove-book-on-complete: true  # 引导完成时收回手册；false = 留作纪念（翻页显示毕业页）
  reminder-on-join: true      # 未完成引导的玩家进服提醒（同一玩家同一自然日至多一条）
```

> 引导 3 步：选词库 → 3 词迷你会话 → 查看成就（`/le guide` 可查看进度或补领手册）。

#### 5.8.7 广场社交 (social) 与英语广场 (english-square)

```yaml
social:
  enabled: true               # 广场社交总门：false 时不产生动态、动态按钮隐藏、鼓励无效、
                              # 进服摘要不发
  feed:
    retention-days: 7         # 动态保留天数，过期动态连同其鼓励记录一并清理；0 = 永久保留（不推荐）
  cheer:
    enabled: true             # 鼓励按钮开关
    click-debounce-ms: 750    # 连点防抖（毫秒），防宏连点
  notify-on-join: true        # 进服提示"离线期间收到的鼓励"

english-square:
  default-mode: "feed"        # 广场打开时的默认模式: feed（动态流，推荐）/ all（玩家列表）
                              # 非法值回落 feed
```

> 动态每人每日上限 3 条（重复事件按天合并），鼓励一人对一条动态仅一次；鼓励零经济收益（杜绝刷币旁路）。

#### 5.8.8 学习报告 (report)

```yaml
report:
  enabled: true               # /lea report 功能开关；false 时命令明确提示（非静默无操作）
  period: "week"              # 默认统计周期: week(本周一~今天) / lastweek(上一完整周)
  language: "zh"              # 报告文件语言（给家长看，独立于玩家与执行者语言）
  minutes-per-question: 0.5   # 时长估算系数（每题折合分钟数）
  keep-days: 30               # 报告文件保留天数（exports/reports/ 清理阈值），0 = 不清理
  respect-privacy: false      # 是否尊重玩家隐私开关（showInSquare）。
                              # false（默认）= 报告属管理/监护通道，不受玩家展示开关约束；
                              # true = 隐身玩家不出现在批量报告、单报拒发
  batch:
    max-players: 50           # /lea report all 的单次最大玩家数（超出截断并标注）
  weak-words-limit: 5         # 错题列表截断长度
```

> 报告文件为纯文本 TXT（UTF-8 + BOM + CRLF），落 `plugins/LetsLearnEnglish/exports/reports/`，由老师/服主自行转发给家长。命令：`/lea report <玩家|all> [week|lastweek|<N>d]`。
>
> **报告里的「每日挑战完成度」不含系统自动放弃的行。** 因 AI 不可用被 `degradeStale` 代放弃的挑战（`daily_challenges.abandoned = 1`）会从分子里剔除，但**仍计入分母**——降级行代表"当天系统确实给过他这张挑战"，从分母剔除会把 1/3 粉饰成 1/1。所以完成率不会因某个模块关掉而虚高。

#### 5.8.9 赛季系统 (season)

```yaml
season:
  enabled: false              # 默认关（运营属性功能，先让用户确认再开）
  duration-days: 30           # 单季时长（天）
  anchor-date: "2026-11-02"   # 首季开始日（服务器本地时区，yyyy-MM-dd）。
                              # 修改本键 = 重定义全局赛季轴，慎改；
                              # 锚点在未来时全系统视为"赛季未开启"，所有赛季功能休眠
  rewards:                    # 结算奖励分层（金币；需 Vault，无 Vault 只公告不发钱）
    enabled: true
    top1: 5000.0
    top3: 2000.0              # 第 2-3 名
    top10: 500.0              # 第 4-10 名
    participated: 0.0         # 参与奖（>0 时窗口内有过会话即发；含隐身者）
  announce: true              # 开始/结束是否全服广播（跨服经 proxy.server-name 子通道）
```

> 赛季奖励不走 `money.daily-cap`（一次性、有排名门槛、台账幂等防重），直发 Vault + lifetime 记账。多子服连同一数据库时，各子服必须完全同时区（赛季轴由 `anchor-date` 纯函数按日界推导，对日界偏差尤其敏感）——这是硬性部署前提，见 [5.9 多子服时区一致性](#59-多子服时区一致性硬性前提)。

#### 5.8.10 班级系统 (class-system)

```yaml
class-system:
  enabled: false              # 默认关；启用后管理员可用 /lea class 建班并在班级榜展示
  max-name-length: 32         # 班级名最大长度
  max-members: 50             # 单班成员上限
```

> 管理命令：`/lea class create|delete|add|remove|list`（管理型，需 `letslearnenglish.admin`）；玩家命令：`/le class` 查看自己的班级与班级榜（当前赛季窗内成员学习分，尊重成员隐身设置）。

#### 5.8.11 跨服代理 (proxy)

```yaml
proxy:
  cross-server-announcements: true  # 是否启用跨服公告（成就解锁时广播到全服）
  cross-server-messages: true       # 是否启用跨服全局消息接收（接收来自其他子服的公告）
  server-name: ""                   # 本子服在代理网络中的服务器名（与 BungeeCord/Velocity 配置一致）。
                                    # 用于跨服广播回环去重（赛季结算/开始子通道）；留空 = 单服模式
```

> `cross-server-announcements` / `cross-server-messages` 检查代码后确认**当前无读取点**（通道注册后无条件广播/接收），改动无实际效果——如需彻底关闭跨服请移除代理端通道注册或让本服不装代理。`server-name` 是被实际读取的键（赛季广播去重），多子服建议显式配置。

#### 5.8.12 每日学习提醒 (daily-reminder)

```yaml
daily-reminder:
  enabled: true               # 总开关；false 时定时提醒与进服提醒都不再发送
  on-join: true               # 玩家进服时发送提醒（每自然日首次进服，次日去重）
  reminder-hours: [9, 14, 20] # 提醒时间（24 小时制小时数），可设多个
  message: "{prefix}&6是时候学英语了！输入 &e/le menu &6开始学习吧！"
                              # 支持 {player} 玩家名 / {prefix} 前缀占位符
```

#### 5.8.13 其他配置段（既有段落补全）

- **进度系统 (progress-system)**：
```yaml
progress-system:
  enabled: true               # 伞开关：false 时排行榜/成就/奖励三个子开关全部随之关闭（内部 AND）
  leaderboard:
    enabled: true             # 排行榜门：false 时 /le leaderboard、榜单 GUI、广场三榜按钮隐藏；
                              # 内存榜继续更新作"热备"，重开无需重启即恢复排名
    display-count: 10         # 排行榜显示人数（英语广场榜单模式一次拉取的条数）
    update-interval: 300      # 榜单刷新间隔（秒，钳位 [30, 3600]，默认 300=5 分钟）。
                              # 已真接线；周期改动需重启生效（reload 不重排任务）
  achievements:
    enabled: true             # 成就门：false 时不再解锁新成就（无播报/音效/跨服广播）；
                              # 已解锁记录保留，重开后立即回归
    config-file: "achievements-config.yml"  # （死键：文件名硬编码，改动无效）
```
- **GUI 设置 (gui)**：`main-menu-title`（config.yml 中为死键，实际标题读语言文件同键 `gui.main-menu-title`）、`menu-size`（27/36/45/54，非法值回落 27）、`custom-textures`（历史键，无读取点）、`sounds.*`（含 `combo-milestone` / `countdown-tick` / `timeout`；配为 `none` 或空串表示该事件故意静音）。
- **反馈层 (feedback)**：`countdown.urgent-seconds`（紧急档阈值，默认 5）、`countdown.tick-sound-seconds`（最后 N 秒 tick 音，0 = 不播）、`countdown.duel-bossbar`（对决 BossBar 倒计时条）、`combo.pitch-enabled` / `combo.pitch-step` / `combo.pitch-max`（连击音高）、`combo.milestone-enabled`（连击里程碑提示）。
- **成就系统 (achievement-system)**：`unlock-sound`（解锁音效，留空/"none" 静音）。
- **TTS 发音 (tts)**：`enabled`、`cache-days`（音频缓存保留天数）、`voicerss-api-key`（留空仅显示音标不下载音频）、`pronounce-cooldown-seconds`（发音按钮冷却）。音频缓存落 `audio/` 目录。**`enabled` / `cache-days` / `voicerss-api-key` 为启动快照（`TtsManager` 构造函数读取），改动需重启**；`pronounce-cooldown-seconds` 每次点击点读，reload 即时生效。
- **难度等级 (difficulty-settings)**：当前无读取点——难度列表由 `words/` 目录自动发现，显示名走语言文件 `word-bank.difficulty-*` 键，改动本段无实际效果。
- **统计仪表盘 (statistics-server)**：`enabled`（默认 false）、`bind-address`、`port`（默认 8080）、`ip-whitelist`（支持 CIDR）、`auth.username` / `auth.password`（HTTP Basic Auth，默认 admin/changeme，务必修改）、`cache-seconds`（面板统计结果的缓存时长，秒，默认 **120**，夹在 60~3600）。

  `cache-seconds` 是性能键，不是显示偏好：面板每次刷新要跑 5 条全表聚合（其中 `COUNT(DISTINCT word)` 在 5 万玩家库上实测约 4.8 s，5 条合计约 5.5 s），且这 5 条**全程持**数据库唯一连接锁 —— 浏览器每 60 秒自动拉一次，不缓存就等于每 60 秒让全服所有数据库操作排队。缓存把「每 60 秒算一次」变成「每 `cache-seconds` 算一次」。行为：① 首次计算在面板启动时于 `lle-stats-refresh-dashboard` 后台线程预热，**不占主线程也不占 HTTP 工作线程**；② 缓存过期**不会让请求卡住**，先返回上一次的结果、后台重算；③ 重算失败保留旧结果并记 WARNING，不清空缓存；④ `/lea reload` 会重建统计服务，缓存随新实例重来（所以 reload 后不会读到旧数字）。面板显示的是累计量，缓存越久越与游戏内实时数值有差距 —— 想尽量实时就设 60，玩家量大（10 万行以上）且只看趋势可设 300。
- **数据库版本 (config-version)**：主 config 当前为 `2`；插件对缺失的新键采用「读取时回落默认值」策略，无需迁移。

> **发音功能的真实行为**：仓库内没有 `sounds.json` / `pack.mcmeta`，也没有任何资源包；点击发音按钮实际播放的是 `BLOCK_NOTE_BLOCK_PLING`（回落 `ENTITY_EXPERIENCE_ORB_PICKUP`）音符盒提示音（`TtsManager.playPronunciationCue`，`TtsManager.java:210-220`），**不会播放下载的 `.wav` 语音**。配置 VoiceRSS 密钥后，插件只在后台把音频下载到 `audio/` 作缓存（为未来资源包预留），当前版本无任何播放路径；不配密钥时只显示音标。

---

### 5.9 多子服时区一致性（硬性前提）

> **这是部署前提，不是插件缺陷。** 两台子服共享同一个数据库时，**所有子服的 JVM 时区必须一致**。不一致会直接导致重复发钱，见下面 5.9.2。
>
> **插件本身没有 `timezone` 配置项**（全仓 `config.yml` 无此键），因此**无法在插件内强制统一**——统一只能在启动参数或操作系统层面完成。这正是它必须写成部署前提的原因：没有配置项可以补救。

#### 5.9.1 硬要求

插件存储的"每日"是 `yyyy-MM-dd` 格式的**纯日期字符串**（`DATE` 列），不是时间戳。「今天」由各服 JVM 的 `systemDefault` 时区在 `LocalDate.now()` 处决定，全仓共 **71 处** `LocalDate.now()` 调用（`src/main/java` 净代码行，剥掉注释后的口径；含注释行的粗略 grep 是 77 处，两个数都不是 74 —— 那个数字已经过期）。

因此硬要求是：**所有连接到同一数据库的子服，其 JVM 时区必须彼此完全一致。** 只要两台子服对"今天"给出不同的 `yyyy-MM-dd`，下面的问题就会发生。

受影响的「每日台账」（全部按各服自己算出的日历日归集）：

| 台账 | 配置键 | 表 / 列 |
|------|--------|---------|
| 每日签到 | `checkin.enabled` | `checkin_data.last_checkin_date` |
| 每日行为挑战 | `daily-challenges` | `daily_challenges.challenge_date`（含 `abandoned` 标记） |
| 每日单词挑战 | `daily-challenges` | `daily_challenge_words.challenge_date`、`daily_word_reward_claims.challenge_date` |
| 答题日限 | `word-system.daily-limit` | `daily_answer_counters.answer_date` |
| 金币日限 | `money.daily-cap` | `daily_coin_counters.coin_date` |
| AI 轮次门 | `ai-chat.daily-round-limit` | `ai_round_counters.round_date` |
| 广场动态合并 | `social` / `english-square` | `social_feed.feed_date` |

#### 5.9.2 不一致会发生什么

**各服按各自日历记账**——同一玩家在服 A 眼里"今天"是 3 月 1 日，在服 B 眼里可能是 2 月 28 日。轻则额度被多算（日限翻倍、AI 轮次翻倍、动态重复合并），重则重复发真钱。

**最严重的一条：签到可以在"同一天"领两次。**

签到权的抢占判据是「本次传入的日期与库里存的日期**不相等**」。两服日期差一天时，两次调用传入的日期值不同，因此**两边都判定自己抢到了签到权**，两边都发钱。真 SQLite 实测（服 A = UTC+8，服 B = UTC-5，同一玩家）：

```
服A(时区UTC+8) today=2026-03-01 -> CLAIMED(发钱)
服B(时区UTC-5) today=2026-02-28 -> CLAIMED(发钱)   ← 同一玩家、第二份钱
次日服A        today=2026-03-02 -> CLAIMED(发钱)
最终行: 2026-03-02 / streak=3
```

根因是结构性的：`checkin_data` 只存「最后一次签到日期」这一个**当前态**，表达不了「同一天两个不同的日期值」。这不是条件写入写错了，而是判据本身比不出来。同类问题也存在于其它按 `(玩家, 日期)` 去重的台账——它们靠唯一键防重，两个不同日期就是两个不同的键，同样会各记一份。

**赛季系统**：`season.anchor-date` 与各季窗口由纯函数从日期推导（`floor(DAYS.between(anchor, today) / duration) + 1`），时区不一致会让两服算出的"当前季号"错位，可能一服提前进入下一季、另一服还在上一季，结算广播与榜单窗口都对不上。`settled_at` 本身是 `System.currentTimeMillis()` 的 epoch 毫秒（与时区无关），所以**奖励不会重复发**——抢占语义保证只有一个赢家——但**结算时机与赛季边界会错**。

#### 5.9.3 怎么查

**1）看这台服的 JVM 到底有没有被钉死（唯一可靠的判据）**

Java 的时区由 `user.timezone` 系统属性决定；该属性**未显式设置时，JVM 会去问操作系统**。关键在于：这个属性是**惰性写入**的——JVM 首次碰到 `TimeZone` / `ZoneId` 时才把解析结果回填进去。实测（JDK 21）：

```
BEFORE touch: prop=null
AFTER  touch: prop=Asia/Shanghai     ← 同一进程，触发了 ZoneId.systemDefault() 之后
```

所以**不能**用 `jinfo -sysprops | grep user.timezone` 判断"有没有钉死"。实测反例：本机一个**启动参数里完全没写 `-Duser.timezone`** 的 Paper 进程（`-Xms2G -Xmx3G -XX:+UseG1GC -jar paper-1.21.4-232.jar nogui`），`jinfo` 却查得出 `user.timezone=Asia/Shanghai`——那只是它跑了一会、代码里早就碰过日期类，把系统默认值回填进去了。看到这行就以为"配好了"是**假阳性**。

判断"有没有钉死"要看**启动参数本身**：

```bash
jps -l                                          # 找 paper-*.jar 的 pid
jcmd <pid> VM.command_line                      # 看 jvm_args 一行有没有 -Duser.timezone
```

`jvm_args` 里出现 `-Duser.timezone=...` = 真钉死了；没出现 = 跟随操作系统，改系统时区就会漂。实测输出对照：

```
# 没钉死（本机真实 Paper）
jvm_args: -Xms2G -Xmx3G -XX:+UseG1GC

# 钉死了
jvm_args: -Duser.timezone=Asia/Shanghai
```

**2）看当前实际生效的时区是什么**

上面判定"没钉死"之后，实际生效值就是操作系统的时区。Linux：

```bash
timedatectl                           # 看 "Time zone:" 一行
timedatectl show -p Timezone --value  # 只要时区值，便于脚本比对
date +%z                              # 当前偏移，如 +0800
```

Windows：

```cmd
tzutil /g
```

输出 Windows 时区 ID（如 `China Standard Time`）。**注意两点**：① 在 CMD / PowerShell 里直接跑 `tzutil /g`；若你用的是 **Git Bash / MSYS**，直接把 `tzutil /g` 敲进去会报 `无效参数 G:/`（MSYS 把 `/g` 当路径转换掉了），改用 `cmd //c "tzutil /g"` 或 `tzutil.exe //g` 可正确输出。② 这个 ID **不能**直接填进 `-Duser.timezone`，原因见 5.9.4。

**3）跨服比对只比"启动参数"和"系统时区"两项**

因为 `jinfo` 会因惰性回填给出假阳性，跨服核对时请固定用这两项，逐台比对：

```bash
jcmd <pid> VM.command_line | grep jvm_args     # 或直接看你自己的启动脚本
timedatectl show -p Timezone --value           # Windows: tzutil /g
```

判定规则：
- 每台服的 `jvm_args` **都**带同一个 `-Duser.timezone=...` → 合格（最稳）
- 都没带，但各服系统时区相同 → 暂时一致，但会被 NTP / 夏令时 / 容器默认 UTC 改掉，建议按 5.9.4 补上
- 出现两种不同的时区值 → **不合格，按 5.9.2 会重复发钱**

> **不要用 `java -XshowSettings:properties -version | grep user.timezone` 去检查正在跑的服务器**——那条命令启动的是一个**全新的裸 JVM**，它当然没有你在启动脚本里给的 `-Duser.timezone`，永远输出空。它只能用来确认"我这条命令本身有没有带 `-D`"。要查服务器，只用上面第 1 条的 `jcmd <pid> VM.command_line`。

#### 5.9.4 怎么修

**推荐做法：在每台服的启动脚本里显式指定 `-Duser.timezone`**，不要依赖系统默认。

理由：系统默认会被三件事悄悄改掉——NTP 校时跳变、夏令时切换、以及容器镜像的时区默认值（常见的基础 JDK 镜像默认是 UTC，与宿主机时区无关）。（最后一条属常见做法，未在本仓库环境验证；请按下面 5.9.3 第 2 条在你自己的镜像上实测。）

Linux（`start.sh`）：

```bash
java -Xms2G -Xmx3G -Duser.timezone=Asia/Shanghai -jar paper.jar nogui
```

Windows（`start.bat`）：

```bat
java -Xms2G -Xmx3G -Duser.timezone=Asia/Shanghai -jar paper.jar nogui
```

**`-D` 参数必须写在 `-jar` 之前。** 写在 `-jar` 之后就变成了传给服务端程序的普通参数，JVM 不认，时区不会生效（实测：`java -jar x.jar -Duser.timezone=UTC` 的 `ZoneId.systemDefault()` 仍是本机时区）。

**时区值必须是 IANA 名字**（`Asia/Shanghai`、`America/New_York`、`Europe/Berlin`、`UTC`）。

> **不要用 Windows 的时区 ID 填这个参数。** `tzutil /g` 输出的 `China Standard Time`、`Pacific Standard Time` 这类名字**不能**直接填进 `-Duser.timezone`。实测 JDK 21：填 `Pacific Standard Time` 会被**静默接受但不识别**，`ZoneId.systemDefault()` 退化成 `GMT+08:00` 这个**固定偏移**（`isFixedOffset=true`，没有夏令时规则），而 `user.timezone` 属性里仍原样显示 `Pacific Standard Time`——看起来配了，实际是错的。填无意义字符串（如 `NotARealZone`）同样静默回落、不报错。**这就是必须用 IANA 名字的原因。**
>
> 反过来说：**不要靠"读回 `user.timezone`"来验证配置对不对**——它对错值也是原样回显的。要验证就用 `jcmd <pid> VM.command_line` 确认启动参数写对了（IANA 名字），并在游戏里核对实际日期/签到行为。

**如果改用容器部署**，还要单独确认容器内的时区，别假设它跟宿主机一致：

```bash
docker run --rm <你的镜像> date      # 看结尾是 UTC 还是 +0800
```

（用 `date` 而不是 `timedatectl`：精简镜像常常没有 systemd，`timedatectl` 会直接报命令不存在。）挂载宿主机的 `/etc/localtime` 与 `/etc/timezone` 也能生效，但**显式 `-Duser.timezone` 更稳定**——它不依赖镜像里有没有 tzdata 文件。

**改完之后**：每台服重启，再用 5.9.3 第 1 条复查一遍（`jcmd <pid> VM.command_line`），确认所有子服的 `jvm_args` 里是同一个 IANA 时区。

#### 5.9.5 边界说明

- 单服（含 SQLite 单机）不需要关心这一节：只有一个 JVM，自己跟自己永远一致。
- 多子服共用 **SQLite 网络盘**属于不支持的配置，不在本节讨论范围——直接用 MySQL。
- 本节的"一致"指**子服之间日界一致**。不要求你选的时区在地理上"合理"（选 `UTC` 也行，只要不跨零点太多、玩家能接受），只要求**所有子服取值相同**。
- **数据库主机时区的影响范围比子服小得多，别混淆两者**：判定"今天是几号"的日期值，全部由子服 JVM 用 `LocalDate.now()` 算好后作为字符串绑参写入（`checkin_data.last_checkin_date`、`daily_answer_counters.answer_date`、`daily_coin_counters.coin_date`、`ai_round_counters.round_date`、`daily_challenge_words.challenge_date`、`social_feed.feed_date` 都是 `setString` 绑的）。数据库只负责存这个字符串，**不参与"今天是几号"的判定**，所以库主机时区偏移**不会**造成重复发钱。它实际起作用的地方有两处，都不影响当天发钱：① **保留期清理**——`cleanupOldChatHistory` 的 `date('now', ?)`（SQLite）/ `DATE_SUB(CURDATE(), INTERVAL ? DAY)`（MySQL）用库侧时钟决定"删掉早于 N 天的台账行"；② **几个由库默认值填的时间戳列**（`claimed_at` / `completed_at` 的 `DEFAULT CURRENT_TIMESTAMP`），它们只作审计留痕、不被业务逻辑读回。
- 因此优先级是：**子服之间一致 = 必须**（否则重复发钱）；**子服与库主机一致 = 建议**（否则保留期清理边界偏一天、审计时间戳偏移，均无经济后果）。若只想改一处，先保证所有子服一致。

---

## 6. 常见问题排查与解决方案

### 6.1 插件无法加载

**症状**: 服务器启动后控制台无 `[LetsLearnEnglish]` 日志，或出现红色错误。

**排查步骤**:

1. **检查 Java 版本**
   ```bash
   java -version
   ```
   如果输出 `java version "1.8.0_xxx"` 或 `17.x`，你需要安装 **Java 21**。从 [Adoptium](https://adoptium.net/) 下载。

2. **检查服务端版本**
   服务端核心必须是 Paper 1.21+（不保证 Spigot 兼容，原因见 2.1 节）。在控制台执行:
   ```
   version
   ```

3. **检查 JAR 文件完整性**
   确认 JAR 文件大小正常（带驱动 shade 的产物约 3 MB；未 shade 的旧版约 0.7 MB），尝试重新下载。

4. **查看完整错误日志**
   检查 `logs/latest.log` 文件查找 `LetsLearnEnglish` 相关的错误堆栈。

### 6.2 GUI 界面打不开 / 点击没反应

**症状**: 输入 `/le menu` 后界面一闪而过，或完全没有反应。

**可能原因与解决**:

| 原因 | 解决方案 |
|------|---------|
| 使用了 1.20 及以下的服务端，或使用了 Spigot | 本插件要求 Paper 1.21+ 与 Java 21，请先升级服务端（见第 2 章）；代码使用 Adventure `net.kyori` 与 `Server#getMinecraftVersion` 等 Paper 专属 API，Spigot 上会直接加载失败 |
| 存在 GUI 插件冲突 | 检查 `plugins/` 目录下是否有其他 GUI 管理插件（如 DeluxeMenus），尝试临时禁用排查 |
| 玩家正在答题会话中 | 必须先完成或停止当前答题会话才能返回主菜单（模块/模式关闭提示为 `module.disabled` / `word.mode-disabled`） |
| 物品被其他插件拦截 | 检查是否有反作弊/物品保护插件拦截了 GUI 交互 |

### 6.3 答题功能异常

**症状**: 倒计时重复、答对无反馈、关闭 GUI 后无法在聊天栏答题。

**解决**:

1. **开启调试模式**：AI 对话相关设置 `ai-chat.debug: true`，执行 `/lea reload`，观察控制台输出（`general.debug` 已废弃，无效果）。
2. **确保玩家不在其他插件交互中**：某些聊天过滤插件（如 ChatControl）可能会拦截答题输入。将该插件的答题频道添加到白名单。
3. **检查每日学习上限**：达到 `daily-limit`（默认 50）后当天仍可答题，但**不再发放金币奖励**（含每日金币上限 `money.daily-cap` 同理）。
4. **检查模块/模式开关**：`word-system.enabled: false` 或某一个模式被单独关闭时，对应入口会被拒绝，提示文案为 `module.disabled` / `word.mode-disabled`。

### 6.4 成就无法解锁

**症状**: 满足条件后未收到成就解锁提示。

**排查**:

1. 检查 `achievements-config.yml` 中该成就是否 `enabled: true`
2. 检查时间限制：如果 `time-limit.enabled: true`，确认当前时间在 start/end 范围内
3. 查看控制台是否有 `[LetsLearnEnglish]` 相关的 `WARNING` 或 `SEVERE`
4. 执行 `/lea reload` 清空成就缓存后重试

### 6.5 MySQL 连接失败

**症状**: 控制台报 `CommunicationsException` / `Access denied for user`，或 `ClassNotFoundException: com.mysql.cj.jdbc.Driver`；随后插件被禁用。

> `DatabaseManager.initialize()` 在 `SQLException` 时记 `SEVERE` 并 `throw new RuntimeException`，`onEnable` 不再继续，Paper 将本插件标记为启用失败（禁用）。修正配置后必须**重启服务器**——`database.*` 不属于 `/lea reload` 覆盖范围（`DatabaseManager` 只在 `onEnable` 初始化）。

**解决**:

```yaml
# 检查 MySQL 配置
database:
  type: "mysql"
  mysql:
    host: "localhost"          # 确认 MySQL 服务器地址
    port: 3306                 # 确认端口
    database: "letslearnenglish"  # 数据库必须已手动创建
    username: "root"
    password: "correct_password"
```

1. 确保 MySQL 服务器正在运行
2. 确保用户名/密码正确
3. 确保数据库 `letslearnenglish` 已手动创建
4. 检查防火墙是否放行 3306 端口
5. 若报 `ClassNotFoundException: com.mysql.cj.jdbc.Driver`：确认使用的是官方 JAR；自行构建时检查 `maven-shade-plugin` 的 `shade-mysql-driver` execution 是否执行（产物约 3MB，`unzip -l` 应含 `com/mysql/`）

### 6.6 数据库文件损坏

**症状**: 控制台报 `database disk image is malformed`（SQLite）。

**恢复方案**:

1. 停止服务器
2. 进入 `plugins/LetsLearnEnglish/backups/` 目录
3. 找到最新的备份文件（按时间戳命名）
4. **先删掉旧的 `-wal` / `-shm` 副文件**，再覆盖主库：
   ```bash
   rm -f playerdata.db-wal playerdata.db-shm
   cp backups/playerdata.db.20260601-143022.bak playerdata.db
   ```
5. 重启服务器

> **为什么第 4 步是硬性要求（WAL 模式）**：本插件启动时会把 SQLite 切到
> `journal_mode=WAL`（写不阻塞读，性能提升数倍）。WAL 模式下**数据库不止 `.db` 一个文件**——
> 还没合并回主库的事务躺在 `playerdata.db-wal` 里。如果只覆盖 `.db` 而留下旧 `-wal`，
> 重启时 SQLite 会把那份**旧的** WAL 重放进你刚恢复的库，于是"恢复到备份点"这件事
> **静默失败**：你想回滚掉的数据会重新出现，且没有任何报错。
>
> 更稳的做法是用 SQLite 自带的备份命令（它会正确处理 WAL）：
> ```bash
> sqlite3 playerdata.db ".backup 'playerdata.db.restored'"
> ```
>
> 备份机制自带完整性校验：生成备份用 `VACUUM INTO`（WAL 安全，产出的是一份自洽快照），
> 之后执行 `PRAGMA quick_check`，校验失败会自动删除该备份文件并告警。

### 6.7 内存溢出

**症状**: 服务器崩溃报 `OutOfMemoryError`。

> 插件自身内存占用极低（~15-30MB），如遇 OOM 通常不是本插件导致，但可采取以下优化:

1. 降低 `auto-save-interval`：从默认 5 分钟改为 10-15 分钟
2. 禁用自动备份：设置 `general.backup.enabled: false`
3. 若装了 PlaceholderAPI，占位符解析结果自带 30 秒缓存，通常无需额外调整

（注：`database.mysql.pool-size` 为死键，插件使用单连接无连接池，调整该项无效果。）

### 6.8 调试日志启用

需要提交 Bug Report 时，请提供以下信息:

1. 启用调试模式：AI 对话相关设置 `ai-chat.debug: true`（`general.debug` 已废弃，无读取点）→ `/lea reload`
2. 复现问题
3. 收集日志：
   ```bash
   # 在服务器控制台
   pastebin upload logs/latest.log
   ```
4. 同时提供 `/lea info` 的输出

---

## 7. 更新与维护流程

### 7.1 更新插件

#### 步骤 1: 备份

```bash
# 停止服务器前备份
cp -r plugins/LetsLearnEnglish/ ~/lle_backup_$(date +%Y%m%d)/
```

或者在游戏中执行:
```
/lea export
```
导出当前在线玩家数据到 `plugins/LetsLearnEnglish/exports/` 目录下的（P3-07：原根目录已迁移 exports/） `export_YYYYMMDD_HHmmss.csv`（仅导出当前在线玩家的数据，CSV 格式）。

#### 步骤 2: 更新 JAR

```bash
# 删除旧 JAR
rm "plugins/Let's Learn English!"-*.jar

# 放置新 JAR
cp ~/downloads/"Let's Learn English!"-1.0.7.jar plugins/
```

#### 步骤 3: 检查配置文件

每次更新后，检查 `config.yml` 中的 `config-version` 是否与新版兼容（当前为 `2`）。主 config 采用「读取时回落默认值」策略，新增键无需手动迁移；语言文件（`messages/*.yml`）版本落后时会执行**合并式升级**（保留你的取值、补齐新增键、保留废弃键、升级前生成 `.bak`），不会覆盖你的自定义内容——但仍建议升级前自行备份。另注意部分历史键的默认值发生过反转（如 `review-multiplier` / `review-penalty`），存量文件建议手动对齐新默认。

**三类配置资产的升级行为并不相同，别混为一谈**：

| 资产 | 升级时会发生什么 | 你改过的内容 |
|---|---|---|
| `config.yml` / `ai_config.yml` | 不迁移。缺键在读取时回落默认值 | 完整保留 |
| `messages/*.yml` | 版本落后时**合并式升级**（`mergeMissing`），升级前生成单槽 `.bak` | 完整保留（注释与键顺序会丢，原文在 `.bak`） |
| `words/{beginner,intermediate,advanced}.yml` | **整份覆盖**（`WORD_BANK_VERSION` 闸门） | **会被冲掉，但有回滚点** |

**词库为什么会被覆盖**：`saveResourceIfNotExists` 只在文件**缺失**时释放内置词库，所以
新版词库对存量服永远是旧文件——玩家感知到的就是「说好的新词没了」，日志里却毫无提示。
`ConfigManager.upgradeWordBanksIfNeeded()` 因此按 `words-version.txt` 的版本号做一次
「备份 + 替换」：磁盘版本 < `WORD_BANK_VERSION`（当前为 `1`）时，先把现有三份词库复制到
`words-backup-v<旧版本>-<时间戳>/`，再整份写入新版；全部三档都成功才把
`words-version.txt` 盖章为新版本，任一档失败则保持旧版本号、下次启动重试（避免部分成功
被当成完成）。**它不做逐条合并**——"服主删掉的词要不要加回来""改过的释义以谁为准"没有
正确答案，备份 + 整体替换至少是可解释、可回滚的。

> 若你改过内置三份词库：升级后请从 `words-backup-v*/` 取回你的版本，把改动重新合并到
> 新文件里。想跳过这次覆盖，就在启动前把当前版本号写进 `words-version.txt`（例如写入
> `1`）——闸门判据是 `磁盘版本 >= WORD_BANK_VERSION`，写够版本号即早退（**删掉该文件**是
> 反效果：读不出内容按 0 处理，反而触发升级）。更省事的做法是把自定义词库另存为新文件名
> （`words/` 下任意 `*.yml` 都会被自动发现，只有 `beginner` / `intermediate` / `advanced`
> 三个固定名会被覆盖）。备份失败时插件**不会替换**（宁可升级不生效，也不让你在没有回滚点
> 的情况下丢改动），控制台会打 SEVERE，提示你手工备份后删除 `words-version.txt` 再重启：
> 删文件等于把磁盘版本按 0 处理，从而**强制升级路径重跑**（在备份能成功之后）。

#### 步骤 4: 重启服务器

```bash
stop
# 重新启动服务器
```

### 7.2 日常维护

| 任务 | 频率 | 方法 |
|------|------|------|
| 数据库备份 | 每日（自动） | 默认 1440 分钟自动备份，建议额外手动备份 |
| 日志检查 | 每周 | 查看 `logs/latest.log`，搜索 `LetsLearnEnglish` |
| 过期备份清理 | 每月 | 删除 `backups/` 中超过一个月的老备份，或降低 `max-backups` |
| 词库更新 | 按需 | 修改 `words/*.yml` 后 `/lea reload` |
| 报告文件清理 | 自动 | `exports/reports/` 下超过 `report.keep-days`（默认 30 天）的 TXT 在下次生成报告时惰性清理 |
| 动态流清理 | 自动 | `social.feed.retention-days`（默认 7 天）过期的学习动态连同鼓励记录一并清理 |
| SQLite 整理（VACUUM） | 每季度 / 库明显膨胀时 | 见下方「7.2.1 SQLite 数据库整理」 |

#### 7.2.1 SQLite 数据库整理（VACUUM）

**为什么需要**：SQLite 的 `DELETE` / `UPDATE` 只把页面标记为可复用，**不归还操作系统**。`ai_chat_history`、`social_feed`、`word_progress` 这类持续增删的表长期运行后，`playerdata.db` 只涨不缩，空闲页碎片化还会拖慢全表扫描。

**不要和自动备份混淆**：自动备份走 `VACUUM INTO`，那是**热备快照**——生成一份新的副本文件，主库一个字节都不会变，因此**不能**回收空洞。整理必须用就地 `VACUUM`。

**手动整理步骤**（推荐停机维护窗口执行）：

```bash
# 1. 停止服务器，进入数据目录
cd plugins/LetsLearnEnglish/

# 2. 先备份（VACUUM 中途磁盘满可能损坏文件，备份是硬性前置）
#    注意：WAL 模式下主库不是单个 .db 文件。停服后再做一次 checkpoint 把 WAL 合并回主库，
#    否则下面的 VACUUM 与备份只覆盖到主库的一部分内容。
sqlite3 playerdata.db "PRAGMA wal_checkpoint(TRUNCATE);"
sqlite3 playerdata.db ".backup 'playerdata.db.bak'"

# 3. 就地整理：PRAGMA optimize 刷新查询规划器统计，VACUUM 重建文件回收空闲页
sqlite3 playerdata.db "PRAGMA optimize; VACUUM;"

# 4. 校验（期望输出 ok）
sqlite3 playerdata.db "PRAGMA quick_check;"

# 5. 观察回收效果：freelist_count 应接近 0，page_count 通常明显下降
sqlite3 playerdata.db "PRAGMA freelist_count; PRAGMA page_count;"
```

确认无误后重启服务器。

**通过插件代码调用**：`DatabaseManager.runMaintenance()` 提供同样的 `PRAGMA optimize` + `VACUUM`，返回 `boolean`（MySQL 后端直接返回 `false`，失败记 WARNING 不抛异常）。该方法**当前未接入任何命令**，是给未来的 `/lea maintenance` 预备的入口。若通过命令/任务调用：

- **必须放到异步线程**（`runTaskAsynchronously` 或独立线程池）——`VACUUM` 持写锁且耗时与库体积成正比，主线程调用会卡服；
- 方法内部持 `connectionLock`，执行期间所有数据库读写都会等待，这也是必须异步的第二个理由；
- 已内置非阻塞去重：同时触发多次只有第一次会执行，其余立即返回 `false`；
- 不要放进事务：SQLite 禁止在显式事务内 `VACUUM`（方法内已做 autocommit 防御处理）。

> MySQL 后端无需此操作——MySQL 没有 `VACUUM`，空间由 `innodb_file_per_table` + `OPTIMIZE TABLE` 管理，不在本插件职责范围内。

### 7.3 安全最佳实践

1. **限制管理权限**: 仅将 `letslearnenglish.admin` 权限授予信任的管理员；家长/老师角色只需 `letslearnenglish.report`（仅可生成学习报告，不泄漏 reset/reload/broadcast 等管理能力）
2. **配置文件权限**: 确保 `config.yml` 等文件不被普通用户通过 FTP 修改
3. **数据库密码**: 使用 MySQL 时不要使用 `root` 账户，创建专用低权限账户:
   ```sql
   CREATE USER 'lle_plugin'@'localhost' IDENTIFIED BY 'secure_password';
   GRANT SELECT, INSERT, UPDATE, DELETE ON letslearnenglish.* TO 'lle_plugin'@'localhost';
   FLUSH PRIVILEGES;
   ```
4. **定期导出**: 使用 `/lea export` 定期导出玩家数据到独立文件
5. **关闭更新检查**: 内网服务器设置 `general.check-updates: false`
6. **Web 仪表盘**: 如启用 `statistics-server`，务必修改默认密码（admin/changeme）并保持 `ip-whitelist` 最小化

### 7.4 卸载插件

1. 在控制台执行: `/lea export`（导出数据备份）
2. 停止服务器
3. 删除 `plugins/Let's Learn English!-*.jar`
4. 保留 `plugins/LetsLearnEnglish/` 文件夹（含数据库和配置），或整个删除
5. 重启服务器

---

## 8. 命令行指令参考

### 8.1 玩家指令 `/le` (别名: `/learnenglish`, `/learn`, `/english`)

> **本表的「权限」列已按代码逐行核对**（口径：`grep -rn "hasPermission" src/main/java/`）。
> 结论：`/le` 一族**没有权限门**，只有**模块开关门**（`config.yml` 里的 `*.enabled`）。
> 整张表里真正由权限节点控制的只有两行：`/le load_scenario` 与 `/le duel cancel`。
> 其余行标「无（模块开关）」是**事实陈述，不是省略** —— 在 LuckPerms 里给这些命令配节点
> 不会有任何效果，想关功能请用模块开关（见 5.8 节）。
>
> 早期版本的本表曾把这些命令标注为 `letslearnenglish.use` / `.word.*` / `.dialogue.*` /
> `.progress.*`，而那四个节点在代码里**从未被检查过**（见 8.3 节沿革说明），
> 服主据此配置会得到一套完全不生效的策略。该四个节点已在 R12 从 `plugin.yml` 移除。

| 命令 | 说明 | 权限 |
|------|------|------|
| `/le menu` | 打开英语学习主菜单 | 无（模块开关） |
| `/le` | 同上，无参数默认打开主菜单 | 无（模块开关） |
| `/le word` | 打开词库选择 GUI | 无（`word-system.enabled`） |
| `/le word <词库名>` | 直接开始指定词库答题（默认模式：优先 choice） | 无（`word-system.enabled`） |
| `/le word <词库名> <模式>` | 指定词库和模式开始答题 | 无（`word-system.enabled` + 该模式 `word-system.modes.*.enabled`） |
| `/le review` | 查看待复习单词数量及开始复习 | 无（`word-system.enabled`） |
| `/le wrong` | 查看错题本（答错 3+ 次的困难单词） | 无（`word-system.enabled`） |
| `/le dialogue` | 打开 AI 情景对话场景选择菜单 | 无（`ai-chat.enabled` + AI 可用性） |
| `/le dialogue <场景名>` | 直接开始指定场景对话（再次执行可退出当前对话） | 无（`ai-chat.enabled`） |
| `/le history` | 查看 AI 对话历史（详情页含会话小结与 AI 点评） | 无权限门（`ai-chat.enabled` 只管对话入口，不管历史查看） |
| `/le save_scenario <名称>` | 将当前对话场景导出为分享码 | 无（仅导出自己的对话） |
| `/le load_scenario <编码>` | 导入分享的场景码（保存为个人场景） | **`letslearnenglish.scenario.import`** |
| `/le progress` | 查看个人主页 | 无（模块开关） |
| `/le profile` | 查看自己的个人主页 | 无（模块开关） |
| `/le profile <玩家名>` | 查看指定玩家的个人主页（仅在线玩家；隐身玩家会被拒绝）。离线玩家请用 `/le stats <玩家名>` | 无权限门；走目标玩家的 `showInSquare` 隐私开关 |
| `/le stats` | 查看学习统计（同个人主页） | 无（模块开关） |
| `/le leaderboard` | 查看排行榜（金币/单词/连击/赛季榜） | 无（`progress-system.enabled` + `leaderboard.enabled`） |
| `/le challenge` | 查看今日挑战进度（全部完成后重开庆祝页） | 无（`daily-challenges.enabled`） |
| `/le square [模式]` | 进入英语广场（模式: feed/weekly/monthly/alltime/all） | 无（`social.enabled`） |
| `/le duel <玩家名>` | 发起单词对决；`accept` 接受 / `quit` 退出 / `gui` 重开界面 | 无（`duel.enabled`） |
| `/le checkin` | 每日签到获取金币 | 无（`checkin.enabled`） |
| `/le season` | 查看当前赛季、剩余时间与你的排名 | 无（赛季可用性） |
| `/le guide` | 查看新手引导进度 / 重新领取引导手册 | 无（`onboarding.enabled`） |
| `/le class` | 查看我的班级与班级榜 | 无（`class-system.enabled` + 赛季可用性） |
| `/le help` | 查看帮助 | 无（模块开关） |

> 补充说明:
> - **本表「权限」列 = 代码里的 `hasPermission` 判定**，与 8.3 节的节点表一一对应。
>   若某行写「无」，表示 `LearnCommand` 在该子命令路径上没有任何 `hasPermission` 调用 ——
>   给玩家配置 `letslearnenglish.*` 节点不会改变这一行的可用性。
> - `/le duel cancel <玩家名>` 仅对拥有 `letslearnenglish.admin` 的玩家可见与执行
>   （管理员解散通道，功能等同 `/lea duel cancel`）。它不在上表主行内，因为它是
>   `duel` 子命令的隐藏分支，本体由 `/lea` 侧执行。
> - 所有子命令在对应模块被关闭（如 `duel.enabled: false`）时会收到统一提示「该功能已被服务器管理员关闭」。
> - 模块开关是**点读**的，`/lea reload` 后立即生效；改完不需要重启。

**答题模式参数**:

| 参数 | 模式 | 说明 |
|------|------|------|
| `spelling` | 拼写模式 | 看中文输入英文单词 |
| `choice` | 选择模式 | 看中文从选项中选出正确答案（无参默认模式） |
| `fill_blank` | 填空模式 | 看英文句子填入缺失单词（旧名 `fill-blank` 兼容） |

**可用场景参数**（全局内置 6 个，另可含个人场景 key 前缀 `personal:`）:
- `airport` — 机场值机
- `restaurant` — 餐厅点餐
- `shopping` — 购物中心
- `hotel` — 酒店入住
- `hospital` — 医院就诊
- `free_talk` — 自由对话

**示例**:
```
/le word beginner choice        # 初级词库，选择题模式
/le word intermediate spelling  # 中级词库，拼写模式
/le dialogue restaurant         # 餐厅对话
/le profile Notch               # 查看 Notch 的个人主页
/le duel Steve                  # 向 Steve 发起单词对决
/le square feed                 # 直达广场动态流
```

### 8.2 管理员指令 `/lea` (别名: `/learnadmin`)

| 命令 | 说明 | 权限 |
|------|------|------|
| `/lea reload` | 热重载配置、AI 段（`ai_config.yml` / `ai-chat.*` / 场景）、词库、语言文件、音效缓存、统计服务（少数启动快照键需重启，见 5.7.1） | `letslearnenglish.admin` |
| `/lea export` | 导出在线玩家学习数据为 CSV 文件（落 exports/ 目录） | `letslearnenglish.admin` |
| `/lea reset <玩家名>` | 重置指定玩家的学习数据（两段式确认：首执行提示，再执行 `/lea reset <玩家名> confirm` 生效） | `letslearnenglish.admin` |
| `/lea info` | 查看插件版本和运行状态信息 | `letslearnenglish.admin` |
| `/lea diagnose [save]` | 自检：打印实际生效的开关与运行时状态（`save` 另存 `exports/diagnose-<时间戳>.txt`） | `letslearnenglish.admin` |
| `/lea exportwordbank <难度>` | 导出词库为 YAML 文件（落 `exports/`） | `letslearnenglish.admin` |
| `/lea importwordbank <文件名.yml>` | 从 `exports/` 导入词库 YAML（含校验与去重） | `letslearnenglish.admin` |
| `/lea broadcast <消息>` | 通过代理向所有子服广播（需 Velocity / BungeeCord） | `letslearnenglish.admin` |
| `/lea duel cancel <玩家名>` | 强制解散该玩家的单词对决（不判胜负） | `letslearnenglish.admin` |
| `/lea report <玩家\|all> [week\|lastweek\|<N>d]` | 生成家长/老师学习报告（TXT，落 `exports/reports/`） | `letslearnenglish.report` 或 `letslearnenglish.admin` |
| `/lea class create\|delete\|add\|remove\|list` | 班级管理（需启用班级系统） | `letslearnenglish.admin` |
| `/lea ignore-update` | 忽略本次启动的更新提醒 | `letslearnenglish.admin` |
| `/lea help` | 查看管理命令帮助 | `letslearnenglish.admin` |

> **权限最小化设计**: `plugin.yml` 中 `/lea` 命令**故意不设命令级权限**，由 AdminCommand 逐子命令判定——只有 `letslearnenglish.report` 权限的老师/家长代表可执行 `/lea report`，而 reset/reload/broadcast 等仍被拒绝；tab 补全同样按权限过滤。

**示例**:
```
/lea reload                     # 修改配置后热重载（少数启动快照键需重启，见 5.7.1）
/lea export                     # 导出 CSV 格式的在线玩家数据
/lea reset Steve                # 重置玩家 Steve 的数据（首执行出确认提示）
/lea reset Steve confirm        # 二次确认后真正执行重置
/lea info                       # 查看版本、数据库类型等
/lea report Anna week           # 生成 Anna 的本周学习报告
/lea report all                 # 全服批量对比报告（上限 50 人，超出截断标注）
/lea duel cancel Steve          # 强制解散 Steve 所在的对决
```

### 8.3 权限节点完整列表

> **本表就是全部节点 —— 共 4 条，与 `plugin.yml` 的 `permissions:` 段逐行对应。** 口径：`plugin.yml` 的 `permissions:` 段与
> `grep -rn "hasPermission" src/main/java/` 逐行核对，两侧一一对应（契约由
> `PermissionContractLintTest` 双向钉死）。任何「声明了但代码不查」或「代码查了但没声明」
> 都会让该测试变红。

| 权限节点 | 说明 | 默认授予 |
|----------|------|---------|
| `letslearnenglish.admin` | 管理功能：`/lea` 全部子命令（`report` 除外）、`/le duel cancel` | OP (op) |
| `letslearnenglish.ai.reload` | 场景选择页的「刷新 API 密钥」按钮（重载 `ai_config.yml` 与场景文件，不含其他管理能力） | OP (op) |
| `letslearnenglish.scenario.import` | 导入/管理个人场景：`/le load_scenario`、场景选择页「管理我的场景」、个人场景删除 | OP (op) |
| `letslearnenglish.report` | 生成学习报告：`/lea report`（可单独授予老师/家长代表，不含其他管理能力） | OP (op) |

> **玩家功能没有权限门，这是设计而非遗漏。** `/le menu` / `word` / `dialogue` / `progress`
> 等全部子命令**默认对所有玩家开放**，要按类关闭请用**模块开关**（`config.yml` 的
> `word-system.enabled` / `ai-chat.enabled` / `social.enabled` / `duel.enabled` /
> `checkin.enabled` / `daily-challenges.enabled` / `progress-system.enabled` /
> `leaderboard.enabled` / `class-system.enabled` / `onboarding.enabled` 等，见 5.8 节），
> 不要试图用权限节点做这件事。
>
> **R12 升级提示（重要）**：早期版本在 `plugin.yml` 里声明过四个**代码从不检查**的节点
> ——`letslearnenglish.use` / `.word.*` / `.dialogue.*` / `.progress.*`。四个节点已于 R12
> **移除**。它们此前是纯装饰：
> - 代码里零 `hasPermission` 引用，撤权不会关掉任何功能；
> - 三个 `.*` 节点**没有 `children:` 段**，而 Bukkit 的通配展开只发生在有 children 的
>   父节点上（`PermissibleBase.hasPermission(String)` 是纯精确名字查表，无前缀匹配），
>   因此它们连子节点都不存在，`letslearnenglish.word.spelling` 恒为 `false`。
>
> 如果你在 LuckPerms 里给过这四个节点，**可以安全删除对应条目** —— 删与不删行为完全一致。
> 删除不会让任何玩家失去能力（它们本来就什么都没控制）。

**LuckPerms 权限配置示例**:
```
# 授予管理员（唯一的管理入口）
/lp user Admin permission set letslearnenglish.admin true

# 授予老师：只发报告权限（不含 reset/reload/broadcast/刷新 API 密钥等管理能力）
/lp user Teacher permission set letslearnenglish.report true

# 授予内容作者：导入/管理个人场景（注意：不含刷新 API 密钥，那需要 ai.reload）
/lp user Steve permission set letslearnenglish.scenario.import true

# 授予组
/lp group admin permission set letslearnenglish.admin true
/lp group teacher permission set letslearnenglish.report true
```

> **注意**：玩家功能（`/le` 一族）不需要授任何权限，默认对所有人开放。
> 早期文档示例里的 `/lp user Steve permission set letslearnenglish.use true` 已删除 ——
> 该节点不存在了，执行它只会得到一个无效条目。

### 8.4 可选 PlaceholderAPI 占位符

如果安装了 PlaceholderAPI（标识符 `lle`），可以使用以下占位符（在其他插件如计分板、TAB 中显示）:

| 占位符 | 说明 |
|--------|------|
| `%lle_score%` | 学习总分 |
| `%lle_words%` | 已学单词数（只计答对） |
| `%lle_accuracy%` | 正确率（如 `85.3%`） |
| `%lle_sessions%` | 累计学习会话数 |
| `%lle_correct%` | 累计答对题数 |
| `%lle_incorrect%` | 累计答错题数 |
| `%lle_coins_earned%` | 累计获得金币（仅本人可见，他人视角显示隐私占位）；整元不带小数（`3200`），有亚元时定宽两位小数（`0.60`） |
| `%lle_rank%` | 总榜名次（如 `#1`，未上榜显示"未上榜"/"Unranked"） |
| `%lle_streak%` | 当前连续学习天数 |
| `%lle_longest_streak%` | 历史最长连续学习天数 |
| `%lle_achievements%` | 成就进度（如 `3/22`） |
| `%lle_achievement_<id>%` | 单个成就解锁状态（`✓`/`✗`，如 `%lle_achievement_first_word%`） |
| `%lle_season%` | 当前赛季号（如 `3`；赛季未启用/未开启时为空串） |
| `%lle_season_days_left%` | 当前赛季剩余天数（赛季未启用时为空串） |
| `%lle_season_rank%` | 赛季榜名次（如 `#7`，未上榜显示"未上榜"；赛季未启用时为空串） |

> **隐私规则（R-43）**: 非本人视角查看时遵守玩家隐私开关——隐身（不展示于广场）玩家的占位符返回"已隐藏"（`rank` 例外显示"未上榜"）；未开启"展示学习结果"的玩家的分数族（score/words/accuracy/sessions/correct/incorrect）返回隐私占位。**建议计分板只对玩家本人解析 `%lle_*%`**。
>
> **性能**: 占位符结果按（玩家, 参数, 视角, 语言）缓存 30 秒，计分板高频刷新不会持续查库。
>
> 未知占位符返回 `null`（遵守 PlaceholderAPI 惯例，让其他 expansion 有机会解析）。

---

## 附录

### A. 默认配置文件完整内容

#### config.yml 完整参考

见 [5.1 节](#51-%E4%B8%BB%E9%85%8D%E7%BD%AE%E6%96%87%E4%BB%B6-configyml) 及插件生成的默认文件。建议时常对比官方最新版与本地版本的差异。

#### 内置成就列表（22 个）

成就定义硬编码在 `core/achievement/Achievement.java`；开关与限时窗口在 `achievements-config.yml` 配置（**旧 `achievements.yml` 已废弃，勿编辑**）。**成就解锁本身不再附带经验/物品/金币奖励**（旧奖励链已移除），解锁时仅播报（聊天 + Title + 音效 `achievement-system.unlock-sound` + 可选跨服广播）。

**学习类**:

| 成就 ID | 中文名 | 条件 |
|---------|--------|------|
| `first_word` | 初出茅庐 | 会话内答对第 1 个单词 |
| `words_25` | 小有所成 | 累计答对 25 个单词 |
| `words_100` | 单词达人 | 累计答对 100 个单词 |
| `words_500` | 学富五车 | 累计答对 500 个单词（前置：答题数 ≥100 且历史正确率 ≥70%） |
| `perfect_session` | 完美无缺 | 完成一次 100% 正确率的完整答题会话 |
| `streak_3` | 小试牛刀 | 一次会话中连续答对 3 题 |
| `streak_10` | 势如破竹 | 一次会话中连续答对 10 题 |
| `spelling_master` | 拼写达人 | 完成一次拼写模式的完整答题会话 |
| `sessions_10` | 坚持不懈 | 累计完成 10 次学习会话 |
| `sessions_50` | 学习标兵 | 累计完成 50 次学习会话（前置：先解锁「势如破竹」） |
| `accuracy_90` | 精准射手 | 累计答题 100 题以上且正确率 ≥90% |

**复习类**:

| 成就 ID | 中文名 | 条件 |
|---------|--------|------|
| `review_streak_7` | 温故知新 | 连续 7 天完成复习会话且每天至少答对 1 个复习单词 |
| `wrong_book_cleared` | 错题清零 | 通过错题练习累计攻克 5 个单词并清空错题本 |

**坚持类**:

| 成就 ID | 中文名 | 条件 |
|---------|--------|------|
| `daily_streak_3` | 连续三天 | 连续 3 天完成至少一次学习会话 |
| `daily_streak_7` | 一周全勤 | 连续 7 天完成至少一次学习会话 |
| `study_days_30` | 学而不厌 | 在不同的 30 天里完成过学习会话（无需连续） |

**社交类**:

| 成就 ID | 中文名 | 条件 |
|---------|--------|------|
| `ai_chat_10` | 初识 AI | 完成 10 次 AI 情景对话 |
| `ai_chat_50` | AI 伙伴 | 完成 50 次 AI 情景对话 |
| `duel_first_win` | 初战告捷 | 在一场打满的单词对决中拿下首胜（退赛/掉线不算） |
| `helpful` | 互助之星 | 鼓励 10 位不同玩家的学习动态 |

**财富类**:

| 成就 ID | 中文名 | 条件 |
|---------|--------|------|
| `coins_500` | 小有积蓄 | 累计获得 500 金币（前置：累计答题 ≥50） |
| `coins_5000` | 金库满载 | 累计获得 5000 金币（前置：先解锁「单词达人」） |

> 成就墙按 5 类分组展示（学习/复习/坚持/社交/财富），条目含解锁日期、进度行与前置提示；部分成就带进度行（如 `words_100` 显示"还差 X 个单词"）。

#### 内置 AI 场景对话列表

| 场景 key | 名称（中） | 说明 |
|----------|-----------|------|
| `airport` | 机场值机 | 护照验证 / 行李托运 / 座位安排 / 登机口 |
| `restaurant` | 餐厅点餐 | 迎宾 / 点餐 / 饮料 / 甜点 |
| `shopping` | 购物中心 | 尺码推荐 / 颜色价格 / 试衣间 |
| `hotel` | 酒店入住 | 确认预订 / 房间偏好 / 设施介绍 |
| `hospital` | 医院就诊 | 症状描述 / 就医建议 |
| `free_talk` | 自由对话 | 自由话题聊天练习 |

另有 3 个难度档（`easy` 简单 / `medium` 中等 / `hard` 困难），每个场景可用 `{scenario}` / `{difficulty}` 变量编写提示词，均可自由修改（`ai_scenarios.yml`）。

#### 内置词库列表

| 词库文件 | 等级 | 单词数 |
|---------|------|--------|
| `beginner` | 初级 | 487 词 |
| `intermediate` | 中级 | 355 词 |
| `advanced` | 高级 | 515 词 |

### B. 文件结构速查

```
plugins/LetsLearnEnglish/
├── config.yml                 ← 主配置文件 (修改后 /lea reload)
├── ai_config.yml              ← AI 对话 API 密钥 (需手动创建)
├── ai_scenarios.yml           ← AI 场景与难度提示词 (可自由修改)
├── achievements-config.yml    ← 成就开关和时间限制 (唯一生效的成就配置文件)
├── achievements.yml           ← 旧版成就定义 (已废弃，勿编辑)
├── playerdata.db              ← SQLite 数据库 (勿手动修改)
├── player_lang.yml            ← 玩家语言偏好 (自动维护)
├── messages/
│   ├── zh.yml                 ← 中文翻译
│   └── en.yml                 ← 英文翻译
├── words/
│   ├── beginner.yml           ← 初级词库 487 词 (可自定义添加新词库文件)
│   ├── intermediate.yml       ← 中级词库 355 词
│   └── advanced.yml           ← 高级词库 515 词
├── words-version.txt          ← 内置词库已安装版本 (升级闸门, 勿手改)
├── words-backup-v*            ← 词库升级前的自动备份 (仅升级时生成)
├── player_scenarios/          ← 玩家个人 AI 场景 (uuid.yml, 导入分享码时生成)
├── exports/                   ← 导出目录
│   ├── <difficulty>_export_<时间戳>.yml    ← /lea exportwordbank 词库导出
│   └── reports/               ← 报告落盘目录 (keep-days 清理)
│       ├── report_<玩家名>_<起>-<止>_<时刻>.txt   ← /lea report 单人报告
│       └── report_all_<起>-<止>_<时刻>.txt        ← /lea report all 批量报告
├── audio/                     ← TTS 音频缓存 (仅缓存 .wav，当前版本不播放；启动时按 cache-days 清理过期文件)
├── backups/                   ← SQLite 自动备份
│   └── playerdata.db.XXXXX.bak
└── export_YYYYMMDD_HHmmss.csv ← /lea export 导出的玩家数据 CSV (exports/ 目录，P3-07)
```

### C. 技术支持与反馈

- **GitHub Issues**: https://github.com/sqkl520/Minecraft-server-plugin-Let-s-learn-English/issues
- **功能请求**: 请在 Issues 中使用 `Feature Request` 标签
- **Bug 报告**: 请附上 `/lea info` 输出、`logs/latest.log` 相关片段、以及复现步骤

---

> 本文档将持续更新，建议关注 GitHub 仓库获取最新版本。