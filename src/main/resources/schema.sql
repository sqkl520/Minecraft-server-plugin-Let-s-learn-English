-- ============================================================
--  Let's Learn English! - Database Schema
--  Minecraft 英语学习插件
-- ============================================================
--  This file documents the database schema for reference.
--  Tables are created automatically by DatabaseManager on startup.

-- Player data table (one row per player)
CREATE TABLE IF NOT EXISTS {prefix}player_data (
    uuid VARCHAR(36) PRIMARY KEY,
    player_name VARCHAR(32),
    total_words_learned INT DEFAULT 0,
    total_sessions INT DEFAULT 0,
    total_score BIGINT DEFAULT 0,
    -- 金币流水的「分」存储列（D6 修复）：发币点把 Vault 实付的同一分值写进
    -- *_cents 列（1 元 = 100 分），读写全部走新列；显示层 CoinsFormat.displayCents 换元。
    total_coins_earned_cents BIGINT DEFAULT 0,
    total_coins_spent_cents BIGINT DEFAULT 0,
    -- 旧「元」列：自一次性迁移（prefix_meta.coin_ledger_cents_v1 = done）完成起冻结，
    -- 全仓无写入者，存量值仅供迁移回填作源。保留列定义不删（数据永不删原则）。
    total_coins_earned BIGINT DEFAULT 0,
    total_coins_spent BIGINT DEFAULT 0,
    conversation_count INT DEFAULT 0,
    onboarding_step INT DEFAULT 0,
    wrong_book_cleared INT DEFAULT 0,
    -- R-48 去规范化列：该玩家「答过题的词数」= word_progress 里
    -- correct_count + incorrect_count > 0 的行数（绝对值，全量重算）。
    -- 读侧：广场 countActiveSquareEntries / getActiveSquareEntries / getAuthoritativeRank
    -- 用它替代原来的 O(N) EXISTS 相关子查询（5 万玩家实测 1594 ms → 百毫秒级）。
    -- 写侧：PlayerDataStore.savePlayerDataInternal 在写完 word_progress 之后按 uuid 重算
    -- 一次（单玩家最多 1357 词，实测 0.2 ms，且在同一事务内）。
    -- 老库由 DatabaseManager 的 addColumnIfMissing + 一次性回填补齐（新列默认 0 = 没答过题）。
    answered_count INT DEFAULT 0,
    -- 历史遗留列（unv-config-F4，round1 遗留 LOW）：零写入、恒 0，读侧已改走
    -- checkin_data.streak_count。保留不删（删列有 schema 变更风险），但不要用它做连击统计。
    current_streak INT DEFAULT 0,
    longest_streak INT DEFAULT 0,
    last_login BIGINT,             -- 历史遗留列，零读写；保留不删，需注册漏斗统计再接线（P3-16）
    created_at BIGINT,             -- 历史遗留列，零读写；保留不删，需注册漏斗统计再接线（P3-16）
    updated_at BIGINT
);

-- Word progress per player (mastery, correct/incorrect counts)
CREATE TABLE IF NOT EXISTS {prefix}word_progress (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    uuid VARCHAR(36) NOT NULL,
    word VARCHAR(64) NOT NULL,
    mastery DOUBLE DEFAULT 0.0,
    correct_count INT DEFAULT 0,
    incorrect_count INT DEFAULT 0,
    last_review_time BIGINT,
    review_count INT DEFAULT 0,
    UNIQUE(uuid, word)
);

-- Achievements unlocked by players
CREATE TABLE IF NOT EXISTS {prefix}achievements (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    uuid VARCHAR(36) NOT NULL,
    achievement_id VARCHAR(64) NOT NULL,
    unlocked_at BIGINT,
    UNIQUE(uuid, achievement_id)
);

-- Learning log (session-level records)
CREATE TABLE IF NOT EXISTS {prefix}learning_log (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    uuid VARCHAR(36) NOT NULL,
    session_type VARCHAR(32),
    difficulty VARCHAR(16),
    words_count INT,
    correct_count INT,
    score INT,
    started_at BIGINT,
    ended_at BIGINT
);

-- Player daily sessions (one per day)
CREATE TABLE IF NOT EXISTS {prefix}player_sessions (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    uuid VARCHAR(36) NOT NULL,
    session_date DATE NOT NULL,
    words_count INT DEFAULT 0,
    correct_count INT DEFAULT 0,
    score BIGINT DEFAULT 0,
    mode VARCHAR(32),
    review_words INT DEFAULT 0,
    UNIQUE(uuid, session_date)
);

-- Player profile settings (privacy, age)
CREATE TABLE IF NOT EXISTS {prefix}player_profiles (
    uuid VARCHAR(36) PRIMARY KEY,
    age INT DEFAULT 0,
    show_answers BOOLEAN DEFAULT 0,
    show_results BOOLEAN DEFAULT 1,
    show_in_square BOOLEAN DEFAULT 1,
    sounds_enabled BOOLEAN DEFAULT 1,
    reminders_enabled BOOLEAN DEFAULT 1
);

-- PF-SEA-03 索引（一致性审计 C-8 回写补录）：周/月/赛季/streak/日历大量按日期范围查
-- player_sessions——运行时由 DatabaseManager.createIndexIfMissing 兼容建（MySQL 8
-- 不支持 IF NOT EXISTS），此处为文档镜像。
CREATE INDEX IF NOT EXISTS {prefix}idx_sessions_uuid_date ON {prefix}player_sessions(uuid, session_date);
CREATE INDEX IF NOT EXISTS {prefix}idx_sessions_date ON {prefix}player_sessions(session_date);

-- Player achievements (separate from old achievements table)
CREATE TABLE IF NOT EXISTS {prefix}player_achievements (
    uuid VARCHAR(36) NOT NULL,
    achievement_id VARCHAR(64) NOT NULL,
    unlocked_at BIGINT NOT NULL,
    PRIMARY KEY (uuid, achievement_id)
);

-- Daily behavioral challenges (task-based, e.g. "answer 10 words")
CREATE TABLE IF NOT EXISTS {prefix}daily_challenges (
    uuid VARCHAR(36) NOT NULL,
    challenge_date DATE NOT NULL,
    challenge_id VARCHAR(32) NOT NULL,
    progress INT DEFAULT 0,
    completed BOOLEAN DEFAULT 0,
    claimed BOOLEAN DEFAULT 0,
    -- 1 = 系统自动放弃（degradeStale 写入 completed=1/claimed=1 的同时置 1）。
    -- 报表 Q8 的分子据此剔除：否则「玩家没做完、跨天被降级」与「玩家真完成」同形，
    -- 家长看到的「本期完成挑战数」系统性偏高。用 INT 而非 BOOLEAN：MySQL/SQLite 双后端
    -- 默认值口径统一，且与 seasons.ledger_pending 等标记列同款。
    abandoned INT DEFAULT 0,
    PRIMARY KEY (uuid, challenge_date, challenge_id)
);

-- Daily word challenges (word-bank-based, N random words per day)
CREATE TABLE IF NOT EXISTS {prefix}daily_challenge_words (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    player_uuid VARCHAR(36) NOT NULL,
    challenge_date DATE NOT NULL,
    word_id VARCHAR(64) NOT NULL,
    completed BOOLEAN DEFAULT FALSE,
    completed_at TIMESTAMP NULL,
    UNIQUE(player_uuid, challenge_date, word_id)
);

-- R10-H1：单词挑战奖励"已付"台账（重启防重复发放的真源；内存 Set 重启即空）。
-- 幂等写入（INSERT OR IGNORE / INSERT IGNORE），UNIQUE 兜底每人每日至多一行。
CREATE TABLE IF NOT EXISTS {prefix}daily_word_reward_claims (
    player_uuid VARCHAR(36) NOT NULL,
    challenge_date DATE NOT NULL,
    claimed_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    UNIQUE(player_uuid, challenge_date)
);

-- Block C2（R2-M2）：今日 AI 轮次计数器持久化（daily-round-limit 重启后真源；
-- 内存 TodayCounter 重启/quit-rejoin 即清，本表 UPSERT 回读闭合绕过路径）。
-- UNIQUE 兜底每人每日至多一行；旧行由 cleanupOldChatHistory 同窗口清理。
CREATE TABLE IF NOT EXISTS {prefix}ai_round_counters (
    player_uuid VARCHAR(36) NOT NULL,
    round_date DATE NOT NULL,
    rounds INT NOT NULL DEFAULT 0,
    UNIQUE(player_uuid, round_date)
);

-- Round 17：今日答题计数器持久化（word-system.daily-limit 的重启/退服重进真源）。
-- 与 ai_round_counters 完全同构 —— 后者早就是"重启后真源"，而本表所对应的计数
-- （PlayerDataStore.todayAnswerCountCache）此前是纯内存：quit(remove) / 重启 /
-- 换子服任一发生即可让当日答题额度无限重置，退服重进在单服即可复现。
-- answer_date 存纯日期字符串（LocalDate.now().toString()，yyyy-MM-dd），
-- UNIQUE 兜底每人每日至多一行；旧行由 cleanupOldChatHistory 同窗口清理。
CREATE TABLE IF NOT EXISTS {prefix}daily_answer_counters (
    player_uuid VARCHAR(36) NOT NULL,
    answer_date DATE NOT NULL,
    answers INT NOT NULL DEFAULT 0,
    UNIQUE(player_uuid, answer_date)
);

-- R10 战略锐评（决斗零持久化）：决斗战绩台账 —— 一场一行的追加式事实表。
-- 原实现只有内存 DuelRoom：赢家只拿一个成就（DUEL_FIRST_WIN），无战绩/胜率/
-- 连胜可查，也无"复仇"的对手关系可回溯。本表只追加，无 UPDATE/DELETE 业务路径。
-- 保留期 365 天，由 cleanupOldChatHistory 按 created_at（epoch 毫秒）清理
-- （阈值在 Java 侧算好直接绑 long —— created_at 为数值列，天然免两后端日期函数方言差）。
-- MySQL 口径类型差异：id 为 BIGINT AUTO_INCREMENT PRIMARY KEY（SQLite 为
-- INTEGER PRIMARY KEY AUTOINCREMENT），运行时按 isSQLite() 分支建表。
CREATE TABLE IF NOT EXISTS {prefix}duel_stats (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    winner_uuid VARCHAR(36) NOT NULL,
    loser_uuid VARCHAR(36) NOT NULL,
    winner_score INT NOT NULL,            -- 正常路径恒为 DuelRoom.WIN_SCORE（5）
    loser_score INT NOT NULL,
    duel_date VARCHAR(10) NOT NULL,       -- yyyy-MM-dd（结算时刻快照写入，重试不重采样）
    created_at BIGINT NOT NULL,           -- epoch 毫秒（排序/保留期阈值键，结算时刻快照）
    duel_uid VARCHAR(36)                  -- 写侧幂等键：结算时生成的 UUID，UNIQUE 索引兜重试不重复行；存量行 NULL
);

-- 战纪/胜率/连胜按"人 + 日期窗"查；玩家在两列中任一侧出现，故双侧各一复合索引。
-- 运行时由 DatabaseManager.createIndexIfMissing 兼容建立（MySQL 8 不支持
-- CREATE INDEX IF NOT EXISTS），此处为文档镜像。
CREATE INDEX IF NOT EXISTS {prefix}idx_duel_winner_date ON {prefix}duel_stats(winner_uuid, duel_date);
CREATE INDEX IF NOT EXISTS {prefix}idx_duel_loser_date ON {prefix}duel_stats(loser_uuid, duel_date);
-- 连胜扫描（ORDER BY created_at DESC, id DESC）与保留期清理（WHERE created_at < ?）
CREATE INDEX IF NOT EXISTS {prefix}idx_duel_created ON {prefix}duel_stats(created_at);
-- 写侧幂等化：duel_uid 的 UNIQUE 索引 —— 同键重复写被物理吞掉（SQLite/MySQL 均允许多个 NULL）。
-- MySQL 不支持 CREATE INDEX IF NOT EXISTS，运行时经 DatabaseManager.createUniqueIndexIfMissing
-- 兼容建立，本行为文档镜像。duel_uid 为写侧重试幂等键；duel_date/created_at 由结算时刻
-- 快照传入，重试不重采样。
CREATE UNIQUE INDEX IF NOT EXISTS {prefix}uq_duel_duel_uid ON {prefix}duel_stats(duel_uid);

-- AI chat history
CREATE TABLE IF NOT EXISTS {prefix}ai_chat_history (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    player_uuid VARCHAR(36) NOT NULL,
    session_id VARCHAR(64) NOT NULL,
    role VARCHAR(16) NOT NULL,
    content TEXT NOT NULL,
    timestamp TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS {prefix}idx_chat_player_time ON {prefix}ai_chat_history(player_uuid, timestamp);
CREATE INDEX IF NOT EXISTS {prefix}idx_chat_session ON {prefix}ai_chat_history(session_id);
-- Round 21：保留期清理（cleanupOldChatHistory 的 sql1）是
--   DELETE FROM ai_chat_history WHERE timestamp < <30 天前>
-- 上面两个索引的前导列分别是 player_uuid 与 session_id，都不以 timestamp 开头。
-- SQLite 仍能靠「skip-scan」用上 (player_uuid, timestamp) —— 但那只在前导列
-- 去重值很少时划算。50 万行实测（7 次取中位数，真 WAL 库）：
--   40 名玩家 0.30 ms / 400 名 25.45 ms / 5000 名 205.80 ms。
-- 加本索引后三种规模一律 0.1 ms。MySQL 侧没有 skip-scan，
-- 过去是完全的索引全扫。专为时间范围清理建的索引，勿删。
CREATE INDEX IF NOT EXISTS {prefix}idx_chat_timestamp ON {prefix}ai_chat_history(timestamp);

-- US-FB §3.1（Wave 3 批次 3B）：会话级 AI 对话反馈
-- 先本地统计（source='local'）兜底落库，AI 点评到达后 UPSERT 覆写为 source='ai' + ai_payload。
-- UNIQUE(player_uuid, session_id) 兼作唯一查询形态的索引；不落"未达标"行。
CREATE TABLE IF NOT EXISTS {prefix}ai_chat_feedback (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    player_uuid VARCHAR(36) NOT NULL,
    session_id VARCHAR(64) NOT NULL,
    scenario_key VARCHAR(64),
    difficulty_key VARCHAR(32),
    user_messages INT DEFAULT 0,
    ai_messages INT DEFAULT 0,
    duration_seconds INT DEFAULT 0,
    source VARCHAR(8) NOT NULL DEFAULT 'local',
    ai_payload TEXT,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    UNIQUE(player_uuid, session_id)
);

-- Difficult words / Wrong Book (words answered incorrectly 3+ times)
CREATE TABLE IF NOT EXISTS {prefix}difficult_words (
    player_uuid VARCHAR(36) NOT NULL,
    word VARCHAR(100) NOT NULL,
    wrong_count INTEGER DEFAULT 0,
    added_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (player_uuid, word)
);

-- Daily check-in data (streak tracking)
-- P3-06：仅保存当前态（last_checkin_date + streak_count），无逐日历史行；
-- "本周签到 X 天"类需求需从 player_sessions 推导（学习日次口径）或另建历史表。
CREATE TABLE IF NOT EXISTS {prefix}checkin_data (
    player_uuid VARCHAR(36) NOT NULL PRIMARY KEY,
    last_checkin_date DATE NOT NULL,
    streak_count INTEGER DEFAULT 1
);

-- Square social: learning feed (one merged row per player x day x event type)
CREATE TABLE IF NOT EXISTS {prefix}social_feed (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    player_uuid VARCHAR(36) NOT NULL,     -- 动态作者
    feed_date DATE NOT NULL,              -- 服务器时区自然日（合并键）
    event_type VARCHAR(16) NOT NULL,      -- SESSION_DONE / ACHIEVEMENT / CHECKIN
    events_count INT DEFAULT 1,           -- 当日同类型累计次数
    sum_correct INT DEFAULT 0,            -- SESSION_DONE 累计答对
    sum_total INT DEFAULT 0,              -- SESSION_DONE 累计题数
    last_mode VARCHAR(16),                -- SESSION_DONE 最近会话模式
    last_streak INT DEFAULT 0,            -- CHECKIN 最近连续天数
    achievement_id VARCHAR(64),           -- ACHIEVEMENT 最近解锁 id
    cheer_count INT DEFAULT 0,            -- 鼓励计数（去规范化，写侧维护）
    created_at BIGINT NOT NULL,
    updated_at BIGINT NOT NULL,           -- 排序键（新事件/合并时刷新；鼓励不改它）
    UNIQUE(player_uuid, feed_date, event_type)
);

CREATE INDEX IF NOT EXISTS {prefix}idx_feed_order ON {prefix}social_feed(feed_date, updated_at);
CREATE INDEX IF NOT EXISTS {prefix}idx_feed_player ON {prefix}social_feed(player_uuid, feed_date);
-- getFeedCacheRows 的 ORDER BY updated_at DESC + LIMIT 依赖这条单列索引才能把 LIMIT 下推。
-- (feed_date, updated_at) 在 feed_date 是范围谓词时满足不了全局 updated_at 序，
-- 没有这条就会退化成全表扫 + 临时 B 树排序。
CREATE INDEX IF NOT EXISTS {prefix}idx_feed_updated ON {prefix}social_feed(updated_at);

-- Square social: cheers (one per feed row per cheerer)
CREATE TABLE IF NOT EXISTS {prefix}social_cheers (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    feed_id INTEGER NOT NULL,             -- 逻辑关联 social_feed.id（沿用"无外键直删"惯例）
    cheerer_uuid VARCHAR(36) NOT NULL,    -- 鼓励者（注意列名是 cheerer_uuid，不是 uuid/player_uuid）
    created_at BIGINT NOT NULL,
    read_by_owner BOOLEAN DEFAULT 0,      -- 作者离线摘要已读标记
    UNIQUE(feed_id, cheerer_uuid)
);

CREATE INDEX IF NOT EXISTS {prefix}idx_cheers_feed ON {prefix}social_cheers(feed_id);
CREATE INDEX IF NOT EXISTS {prefix}idx_cheers_cheerer ON {prefix}social_cheers(cheerer_uuid);

-- Season settlement ledger header (one row per season; season_id derived from
-- anchor + duration pure function, see plan-season §1.2/§3.1)
CREATE TABLE IF NOT EXISTS {prefix}seasons (
    season_id INT PRIMARY KEY,            -- 1-based, anchor+duration 纯函数推导
    start_date DATE NOT NULL,
    end_date DATE NOT NULL,               -- 闭区间（与周/月榜 getRankedPlayersForPeriod 口径一致）
    settled_at BIGINT,                    -- NULL = 未结算；结算抢占 = 条件 UPDATE 本列
    top_snapshot TEXT,                    -- 结算时 top10 JSON（回顾用，免重聚合）
    ledger_pending INT DEFAULT 0,         -- 0 = 本季不欠台账；1 = 抢占时欠一份且尚未确认落库
                                          -- （跨重启的重试判据，见 SeasonManager.rebuildPendingReleases）
    claim_owner VARCHAR(36)               -- R-16 抢占者**节点**标识（NULL = 未结算，或升级前的旧行）
                                          -- 与 settled_at 同一条 UPDATE 写入；释放的条件 UPDATE
                                          -- 必须连它一起匹配，否则会释放掉**他服**正在结算的
                                          -- live claim（settled_at 是从共享库读的，不是本服的 token）
                                          -- 存 DatabaseManager.getNodeId()（sha256 前 16 位十六进制，
                                          -- 前像为「每段 UTF-8 字节长度 + ':' + 原文」的长度前缀
                                          -- 编码，两段直接相接、无分隔符：proxy.server-name 与
                                          -- dataFolder 绝对路径。单射，见
                                          -- DatabaseManager.appendLengthPrefixed）
                                          -- 而**不是** per-process UUID：重启后它不变，
                                          -- 快速重启才能立刻认出「这是我上一次留下的脏 claim」
);

-- Season reward payout ledger (one row per player per season; doubles as the
-- cross-server / offline claim queue). reward_coins 单位"分"（对齐 RewardEngine
-- 厘级记账惯例）。rank_position 列名避开 SQL 保留字 rank。
CREATE TABLE IF NOT EXISTS {prefix}season_rewards (
    season_id INT NOT NULL,
    uuid VARCHAR(36) NOT NULL,
    rank_position INT NOT NULL,           -- 0 = 参与奖（未上榜）
    score BIGINT NOT NULL,
    reward_coins BIGINT NOT NULL,
    claimed BOOLEAN DEFAULT 0,
    claimed_at BIGINT,
    PRIMARY KEY (season_id, uuid)
);

-- 补发查询按 uuid（PK 前导 season_id 非前缀，需独立索引）；
-- 注意 MySQL 8 不支持 CREATE INDEX IF NOT EXISTS —— 运行时由
-- DatabaseManager.createIndexIfMissing 兼容建立，本文件仅为参考文档。
CREATE INDEX IF NOT EXISTS {prefix}idx_season_rewards_uuid ON {prefix}season_rewards(uuid);

-- Wave 4 US-CLS-1（班级系统）：classes = 班级头（class_name 作业务键 UNIQUE，
-- 建/删/查全走班名）；class_members = 成员关系（一人一班由调用方编排，
-- Data 层只管单班成员行；PK(class_id, uuid) 兼作唯一索引）。
CREATE TABLE IF NOT EXISTS {prefix}classes (
    class_id INTEGER PRIMARY KEY AUTOINCREMENT,
    class_name VARCHAR(32) NOT NULL UNIQUE,  -- 业务键：命令与查询一律按班名
    display_name VARCHAR(64),
    created_by VARCHAR(36) NOT NULL,         -- 创建者 UUID（管理型班级，老师=OP 开好）
    created_at BIGINT NOT NULL
);

CREATE TABLE IF NOT EXISTS {prefix}class_members (
    class_id INT NOT NULL,
    uuid VARCHAR(36) NOT NULL,
    joined_at BIGINT NOT NULL,
    PRIMARY KEY (class_id, uuid)
);

-- 一人一班反查（getPlayerClassId 按 uuid 查；PK 前导 class_id 非前缀）
CREATE INDEX IF NOT EXISTS {prefix}idx_class_members_uuid ON {prefix}class_members(uuid);

-- Block C2（A6/R9-M4）：player_data(player_name) —— getKnownPlayerNames tab 补全的
-- LIKE 前缀查走此索引，防主线程全表扫。运行时由 DatabaseManager.createIndexIfMissing
-- 兼容建立（MySQL 8 不支持 CREATE INDEX IF NOT EXISTS），此处为文档镜像。
CREATE INDEX IF NOT EXISTS {prefix}idx_player_data_name ON {prefix}player_data(player_name);

-- 性能：player_data 排行榜列索引 —— 广场/排行榜按 total_score、
-- total_coins_earned_cents、total_words_learned、longest_streak 做 ORDER BY ... DESC LIMIT n，
-- 无索引即全表扫 + 排序。升序定义即可（SQLite / MySQL 8 均反向扫描满足 DESC）。
-- idx_player_data_coins 自 D6 分存储改造起改指 cents 列（getTopCoins 的 SELECT/ORDER BY
-- 已换列；旧元列冻结后留在元列上的索引是死索引）。运行时由
-- DatabaseManager.createIndexIfMissing 兼容建立，此处为文档镜像。注意：1.0.7-r3 升级库上
-- 该索引已按旧名建在冻结元列上，createIndexIfMissing 按名判重会跳过 —— 由
-- rebuildPlayerCoinsIndexIfStale 检测「同名索引仍指元列」后删旧建新（见该方法 javadoc）。
CREATE INDEX IF NOT EXISTS {prefix}idx_player_data_score ON {prefix}player_data(total_score);
CREATE INDEX IF NOT EXISTS {prefix}idx_player_data_coins ON {prefix}player_data(total_coins_earned_cents);
CREATE INDEX IF NOT EXISTS {prefix}idx_player_data_words ON {prefix}player_data(total_words_learned);
CREATE INDEX IF NOT EXISTS {prefix}idx_player_data_streak ON {prefix}player_data(longest_streak);

-- 金币分迁移的元数据表（D6 修复）：DatabaseManager.ensureCoinCentsMigration 用
-- coin_ledger_cents_v1 = done 标记「元 → 分」一次性换算是否已完成。标记行不可手工删除
-- （删则下次启动全表重放，把迁移后的增量抹回冻结元值 ×100）。
CREATE TABLE IF NOT EXISTS {prefix}prefix_meta (
    k VARCHAR(64) PRIMARY KEY,
    v VARCHAR(255),
    updated_at BIGINT
);

-- R-48：广场/名次的过滤+排序列复合索引。三条查询（countActiveSquareEntries /
-- getActiveSquareEntries 阶段 1 / getAuthoritativeRank）形状相同：
--   WHERE COALESCE(p.show_in_square,1) <> 0 AND d.answered_count > 0
--   ORDER BY d.total_score DESC, d.uuid ASC LIMIT ? OFFSET ?
-- 列序 (total_score, answered_count) 是实测选出来的，不是顺手写的：
--   5 万玩家 / 100 万 word_progress 行 / 两类选择性（0.2% 与 67% 答过题）各 9 次取中位数：
--     · 无此索引：COUNT 28~91 ms，PAGE 0.3~1.1 ms（走既有 idx_player_data_score）
--     · (total_score, answered_count)：COUNT 32~98 ms，PAGE 0.3~0.4 ms  ← 选中
--     · (answered_count)：COUNT 27~89 ms，PAGE <b>30~123 ms</b>  ← 反而劣化 100 倍
--     · (answered_count, total_score)：与上面同病（前导列一样是 answered_count）
-- 原因：answered_count 只有两个有效值（0 / >0），选择性极低，planner 一旦改走它就必须
-- 为排序建临时 B 树（EXPLAIN 的 "USE TEMP B-TREE FOR ORDER BY"）；反过来保留
-- total_score 在前导位则排序段可以直接沿索引走（仅剩 uuid 的 "RIGHT PART OF ORDER BY"
-- 临时 B 树，那是 tie-break 列，代价恒定且极小）。所以：
--   · <b>不要</b>单独给 answered_count 建索引，也不要把它放在复合索引的第一位；
--   · COUNT 拿不到索引收益（要数 3 万行，怎么都得扫），保持现状即可 —— 它的成本形状
--     由「答过题的行数」决定，不是由索引决定。
-- MySQL 侧同一组用例的结论一致（实测 0.2 s 量级），故两方言共用这一条。
-- 跨方言注意：SQLite 不支持仅 MySQL 的 DESC 索引语法混用，这里一律升序定义 ——
-- SQLite 与 MySQL 8 都能反向扫描满足 ORDER BY ... DESC（同既有四条排行榜索引的惯例）。
-- 运行时由 DatabaseManager.createIndexIfMissing 兼容建立（MySQL 8 不支持
-- CREATE INDEX IF NOT EXISTS），此处为文档镜像。
CREATE INDEX IF NOT EXISTS {prefix}idx_player_data_score_answered ON {prefix}player_data(total_score, answered_count);
