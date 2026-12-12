package com.letslearnenglish.minecraftplugin.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import java.util.logging.Logger;

import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.letslearnenglish.minecraftplugin.LetsLearnEnglish;
import com.letslearnenglish.minecraftplugin.config.ConfigManager;

/**
 * D6 修复的<b>一次性迁移</b>验证：金币流水从「元」改存「分」，存量元值 ×100 回填，
 * 由 {@code prefix_meta.coin_ledger_cents_v1 = done} 标记保证只跑一次。
 *
 * <h2>为什么这一组必须是真 SQLite 的行为测试</h2>
 * <p>迁移的失败面全部在 SQL 层：事务原子性（标记行与回填要么全有要么全无）、
 * 幂等（重启不重放）、防二次缩放（迁移后的增量不得被重放覆盖）。mock 连接只能证明
 * 「调用了什么」，证明不了「SQLite 真的按预期提交/回滚」。
 *
 * <h2>六个场景（与实施简报 testsToAdd 对应）</h2>
 * <ol>
 *   <li>(a) 全新库启动 → 标记 done、cents 列为 0；</li>
 *   <li>(b) 手工造老库（250 元）→ 升级后 cents 25000、元列仍 250（冻结）；</li>
 *   <li>(c) 同库二次启动幂等 → cents 仍 25000（重放不发生）；</li>
 *   <li>(d)【blocking 回归】迁移 done 后经生产路径写新行/增量 → 重开 DatabaseManager
 *       → 值<b>不被二次缩放</b>（防「重放把增量抹回元值 ×100」）；</li>
 *   <li>(e) 1.0.0 库（连元列都没有）经 addColumnIfMissing 升级路径同样收敛；</li>
 *   <li>(f) 迁移失败（手工锁表/丢表）→ SQLException 上抛（fail-closed，不静默降级）。</li>
 * </ol>
 */
@DisplayName("D6 — 金币流水分存储的一次性迁移（prefix_meta 标记）")
class CoinCentsMigrationTest {

    private static final String PREFIX = "lle_";
    private static final String DB_FILE = "coin-cents-migration.db";
    private static final UUID PLAYER = UUID.fromString("00000000-0000-0000-0000-000000ce17e5");
    private static final UUID OTHER = UUID.fromString("00000000-0000-0000-0000-000000ce17e6");

    private static LetsLearnEnglish plugin;
    private static ConfigManager configManager;

    private DatabaseManager db;

    @BeforeAll
    static void createMocks() {
        plugin = mock(LetsLearnEnglish.class);
        configManager = mock(ConfigManager.class);
        Logger quiet = Logger.getLogger("CoinCentsMigrationTest");
        quiet.setUseParentHandlers(false);
        when(plugin.getLogger()).thenReturn(quiet);
        when(configManager.getMainConfig()).thenReturn(null); // 各用例自打桩
    }

    @AfterEach
    void closeDatabase() {
        if (db != null) {
            db.shutdown();
            db = null;
        }
    }

    /** 起一次「服主的服务器」：桩数据目录 → 构造 + 真 initialize()。 */
    private DatabaseManager boot(Path dir) {
        FileConfiguration config = new YamlConfiguration();
        config.set("database.type", "sqlite");
        config.set("database.sqlite.filename", DB_FILE);
        config.set("database.mysql.table-prefix", PREFIX);
        when(configManager.getMainConfig()).thenReturn(config);
        when(plugin.getDataFolder()).thenReturn(dir.toFile());
        DatabaseManager manager = new DatabaseManager(plugin, configManager);
        manager.initialize();
        assertTrue(manager.isSQLite(), "前置条件：必须走 SQLite 分支");
        return manager;
    }

    /** 用独立连接读库（不走被测 getter —— 迁移是库的状态，测试必须自己看见）。 */
    private Connection open(Path dir) throws SQLException {
        return DriverManager.getConnection(
                "jdbc:sqlite:" + dir.resolve(DB_FILE).toAbsolutePath());
    }

    private long readColumn(Path dir, String table, String column, UUID player) throws SQLException {
        try (Connection c = open(dir);
             PreparedStatement ps = c.prepareStatement(
                     "SELECT " + column + " FROM " + PREFIX + table + " WHERE uuid = ?")) {
            ps.setString(1, player.toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : Long.MIN_VALUE;
            }
        }
    }

    private String readMarker(Path dir) throws SQLException {
        try (Connection c = open(dir);
             PreparedStatement ps = c.prepareStatement(
                     "SELECT v FROM " + PREFIX + "prefix_meta WHERE k = ?")) {
            ps.setString(1, DatabaseManager.COIN_CENTS_MIGRATION_KEY);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    // ==================================================================
    // (a) 全新库
    // ==================================================================

    @Test
    @DisplayName("(a) 全新库启动 → 标记 done、cents 列全 0")
    void freshDatabaseMarksMigrationDoneWithZeroCents(@TempDir Path dir) throws Exception {
        db = boot(dir);

        assertEquals(DatabaseManager.COIN_CENTS_MIGRATION_DONE, readMarker(dir),
                "全新库也要写标记（幂等重启的前提），且值为 done");
        // 全新库无玩家行：readColumn 的无行哨兵是 Long.MIN_VALUE（见方法注释）。
        // 钉「cents 列默认 0」不能靠这条 —— 真正的列默认值断言由 (e) 的 1.0.0 库
        // （有行、元值 0 → cents 0）与 (d) 的迁移后新行（OTHER）覆盖。
        assertEquals(Long.MIN_VALUE, readColumn(dir, "player_data", "total_coins_earned_cents", PLAYER),
                "全新库没有 PLAYER 行 → 读到无行哨兵 Long.MIN_VALUE（行不存在，无默认值可言）");
    }

    // ==================================================================
    // (b) 手工老库 → ×100 回填 + 元列冻结
    // ==================================================================

    @Test
    @DisplayName("(b) 老库 250 元 → 迁移后 cents 25000，元列仍 250（冻结）")
    void legacyYuanValuesAreScaledToCentsAndSourceColumnsFrozen(@TempDir Path dir) throws Exception {
        seedLegacyYuanDatabase(dir, 250L, 60L);
        db = boot(dir);

        assertEquals(DatabaseManager.COIN_CENTS_MIGRATION_DONE, readMarker(dir),
                "老库迁移完成后必须留下 done 标记");
        assertEquals(25000L, readColumn(dir, "player_data", "total_coins_earned_cents", PLAYER),
                "250 元必须换算成 25000 分（×100，一次性、无舍入）");
        assertEquals(6000L, readColumn(dir, "player_data", "total_coins_spent_cents", PLAYER),
                "spent 方向同样换算（60 元 = 6000 分）");
        // 生产读侧读 cents 列：
        assertEquals(25000L, db.getCoinsEarnedCents(PLAYER),
                "getCoinsEarnedCents 必须读到换算后的分值");
        // 元列冻结：迁移不删不改源列（数据永不删原则 + 回填源的可追溯性）。
        assertEquals(250L, readColumn(dir, "player_data", "total_coins_earned", PLAYER),
                "冻结的元列必须保持原值 250 —— 迁移只保值不补差，不删源");
        assertEquals(60L, readColumn(dir, "player_data", "total_coins_spent", PLAYER),
                "spent 元列同样冻结在原值");
    }

    // ==================================================================
    // (b2) 升级库上的金币榜索引重建（红队 finding：同名索引指旧元列时
    //      createIndexIfMissing 按名判重 no-op，cents 列索引永远建不出来）
    // ==================================================================

    /**
     * 1.0.7-r3 升级路径的行为测试：该版本的 {@code idx_player_data_coins} 建在
     * 冻结元列 {@code total_coins_earned} 上。{@code createIndexIfMissing} 的两个分支
     * 都按<b>索引名</b>判重（SQLite {@code IF NOT EXISTS} / MySQL 查
     * {@code information_schema}），升级库上同名索引已存在 → 目标列改动是 no-op，
     * {@code getTopCoins} 的 ORDER BY cents 退化成全表扫描。修复
     * （{@code rebuildPlayerCoinsIndexIfStale}）按索引<b>内容</b>检测元列残留并删旧建新。
     */
    @Test
    @DisplayName("(b2) 1.0.7-r3 升级库：指元列的同名金币榜索引 → 启动后被重建到 cents 列")
    void staleYuanCoinIndexOnUpgradedDbIsRebuiltOnCentsColumn(@TempDir Path dir) throws Exception {
        seedLegacyYuanDatabase(dir, 250L, 60L);
        // 预置 1.0.7-r3 的形状：同名索引建在元列上（当时 createIndexIfMissing 的产物）。
        try (Connection c = open(dir); Statement st = c.createStatement()) {
            st.execute("CREATE INDEX " + PREFIX + "idx_player_data_coins"
                    + " ON " + PREFIX + "player_data(total_coins_earned)");
        }

        db = boot(dir);

        String indexSql;
        try (Connection c = open(dir); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT sql FROM sqlite_master"
                     + " WHERE type = 'index' AND name = '" + PREFIX + "idx_player_data_coins'")) {
            indexSql = rs.next() ? rs.getString(1) : null;
        }
        assertNotNull(indexSql, "金币榜索引必须仍然存在（是重建，不是消失）");
        assertTrue(indexSql.contains("total_coins_earned_cents"),
                "升级后索引必须重建到 cents 列，实际 DDL：" + indexSql);
        assertTrue(!indexSql.contains("(total_coins_earned)"),
                "索引不得再指向冻结的元列（getTopCoins 已换列，元列索引是死索引），"
                        + "实际 DDL：" + indexSql);
        // 对照：迁移语义不受影响（索引重建是迁移收尾，不能破坏换算与冻结）。
        assertEquals(25000L, readColumn(dir, "player_data", "total_coins_earned_cents", PLAYER),
                "前置对照：迁移照常完成（250 元 → 25000 分）");
        assertEquals(250L, readColumn(dir, "player_data", "total_coins_earned", PLAYER),
                "前置对照：元列冻结不受索引重建影响");
    }

    // ==================================================================
    // (c) 二次启动幂等
    // ==================================================================
    @Test
    @DisplayName("(c) 同库二次启动幂等 → cents 仍 25000（重放不发生）")
    void secondStartupDoesNotReplay(@TempDir Path dir) throws Exception {
        seedLegacyYuanDatabase(dir, 250L, 60L);
        boot(dir).shutdown();
        // 赋给 db 字段让 @AfterEach 能关掉它 —— 悬空的实例会一直攥着 WAL 文件句柄，
        // Windows 上 @TempDir 清理必炸（Failed to delete temp directory）。
        db = boot(dir);

        assertEquals(25000L, readColumn(dir, "player_data", "total_coins_earned_cents", PLAYER),
                "第二次启动不得重放 ×100（否则 25000 → 2500000，全服金币凭空 ×100）");
        assertEquals(DatabaseManager.COIN_CENTS_MIGRATION_DONE, readMarker(dir));
        assertEquals(25000L, db.getCoinsEarnedCents(PLAYER));
    }

    // ==================================================================
    // (d)【blocking 回归】迁移后的增量不被二次缩放
    // ==================================================================

    @Nested
    @DisplayName("(d) 迁移 done 后的增量 —— blocking 回归")
    class PostMigrationIncrements {

        /**
         * 故障链（简报 openRisks 第 1 条的常驻守卫）：迁移完成后写侧只写 cents 列；
         * 若有人删掉标记行（非常态动作）或把 done 检查改坏，下次启动的全表
         * {@code UPDATE ... SET cents = yuan * 100} 会把「迁移后经生产路径写入的增量」
         * 连同存量一起抹回「冻结元值 ×100」。本用例经<b>生产写路径</b>
         * （recordCoinsEarnedCents 的 UPSERT）制造增量，重开 DatabaseManager 后断言
         * 增量还在 —— done 检查被禁用时这里必红（变异验收 (b) 的正主）。
         */
        @Test
        @DisplayName("迁移 done 后经生产路径写增量 → 重开 DatabaseManager 值不被二次缩放")
        void incrementsWrittenAfterMigrationSurviveReopen(@TempDir Path dir) throws Exception {
            seedLegacyYuanDatabase(dir, 250L, 0L);
            DatabaseManager first = boot(dir);
            // 迁移已完成（存量 250 元 → 25000 分）；现在经生产路径追加一笔增量 4200 分（42 元）。
            assertTrue(first.recordCoinsEarnedCents(PLAYER, 4200L),
                    "前置：生产写路径必须成功");
            assertEquals(29200L, first.getCoinsEarnedCents(PLAYER),
                    "前置：25000 + 4200 = 29200 分");
            // 再给一个「迁移后新出现」的玩家（迁移时无行）：
            assertTrue(first.recordCoinsEarnedCents(OTHER, 1000L), "前置：新行写入必须成功");

            first.shutdown();
            // 同 (c)：第二个实例必须交给 db 字段，让 @AfterEach 关闭 ——
            // 悬空实例攥着 WAL 句柄会让 @TempDir 清理在 Windows 上必炸。
            db = boot(dir);

            assertEquals(29200L, readColumn(dir, "player_data", "total_coins_earned_cents", PLAYER),
                    "重开库后增量必须原样保留 —— 若这里变回 25000（冻结元值×100）说明重放"
                            + "覆盖了迁移后的增量，done 检查失效");
            assertEquals(1000L, readColumn(dir, "player_data", "total_coins_earned_cents", OTHER),
                    "迁移后新建的行更不能被重放触碰（它没有可回填的元源）");
            assertEquals(29200L, db.getCoinsEarnedCents(PLAYER),
                    "读侧同口径：重开后的 lifetime 读数必须含增量");
        }
    }

    // ==================================================================
    // (e) 1.0.0 库（无元列）经补列升级路径收敛
    // ==================================================================

    @Test
    @DisplayName("(e) 1.0.0 形状的库（无 total_coins_* 列）→ 补列后迁移同样收敛")
    void oneZeroZeroDatabaseConvergesThroughAddColumnPath(@TempDir Path dir) throws Exception {
        // 连 total_coins_earned/spent 都没有的 1.0.0 老库（UpgradeMigrationTest 的形状）。
        try (Connection c = open(dir); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE " + PREFIX + "player_data ("
                    + " uuid VARCHAR(36) PRIMARY KEY,"
                    + " player_name VARCHAR(32),"
                    + " total_words_learned INT DEFAULT 0,"
                    + " total_sessions INT DEFAULT 0,"
                    + " total_score BIGINT DEFAULT 0,"
                    + " current_streak INT DEFAULT 0,"
                    + " longest_streak INT DEFAULT 0,"
                    + " last_login BIGINT, created_at BIGINT, updated_at BIGINT)");
            st.execute("INSERT INTO " + PREFIX + "player_data (uuid, player_name, total_score)"
                    + " VALUES ('" + PLAYER + "', 'Ancient', 500)");
        }

        db = boot(dir);

        // 1.0.0 库没有元列 → 补出来的元列默认 0 → 迁移把 0 换算成 0。关键断言是
        // 「整条链路不炸」+ 标记完成 + cents 可用（新数据从此按分记账）。
        assertEquals(DatabaseManager.COIN_CENTS_MIGRATION_DONE, readMarker(dir),
                "补列路径走完后迁移必须照常完成");
        assertEquals(0L, readColumn(dir, "player_data", "total_coins_earned_cents", PLAYER),
                "1.0.0 老玩家没有元值可换算 → cents 从 0 起步（无历史可保值）");
        assertEquals(0L, db.getCoinsEarnedCents(PLAYER));
        assertTrue(db.recordCoinsEarnedCents(PLAYER, 2500L),
                "升级后金币写入（分）必须可用");
        assertEquals(2500L, db.getCoinsEarnedCents(PLAYER));
    }

    // ==================================================================
    // (f) 迁移失败 → SQLException 上抛（fail-closed）
    // ==================================================================

    @Test
    @DisplayName("(f) 迁移失败（回填语句被拒）→ SQLException 上抛，启动失败而非静默")
    void migrationFailureFailsClosed(@TempDir Path dir) throws Exception {
        // 制造一个「player_data 存在但迁移回填必然失败」的库：把 player_data 建成
        // 没有 cents 列、又刻意不让 addColumnIfMissing 成功 —— 最直接的手段是先把
        // player_data 建成只读不了的形状不可行（SQLite 无列级权限），故退而求其次：
        // 建一个<b>同名视图</b>？SQLite 的 ALTER TABLE ADD COLUMN 对视图直接报错，
        // 而 CREATE TABLE IF NOT EXISTS 对同名视图静默跳过 —— 正好让
        // addColumnIfMissing 在一个不可 ALTER 的对象上抛 SQLException。
        try (Connection c = open(dir); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE " + PREFIX + "player_data (uuid VARCHAR(36) PRIMARY KEY,"
                    + " total_coins_earned BIGINT DEFAULT 0, total_coins_spent BIGINT DEFAULT 0,"
                    + " updated_at BIGINT)");
            st.execute("INSERT INTO " + PREFIX + "player_data (uuid, total_coins_earned, updated_at)"
                    + " VALUES ('" + PLAYER + "', 250, 0)");
            // 把表换成视图：DROP TABLE 后 CREATE VIEW 同名。CREATE TABLE IF NOT EXISTS
            // 见到同名对象（视图）会跳过；ALTER TABLE ADD COLUMN 见到视图会报错。
            st.execute("DROP TABLE " + PREFIX + "player_data");
            st.execute("CREATE VIEW " + PREFIX + "player_data AS SELECT * FROM ("
                    + " SELECT '" + PLAYER + "' AS uuid, 250 AS total_coins_earned,"
                    + " 0 AS total_coins_spent, 0 AS updated_at) WHERE 1=0");
        }

        // initialize 应在迁移回填处抛 SQLException → fail-closed。
        assertThrows(Exception.class, () -> boot(dir),
                "迁移失败必须上抛（沿 initialize 的 catch fail-closed）—— "
                        + "静默继续会让元值被读侧当分读（250 元显示成 2.50 元）");
    }

    // ==================================================================
    // 结构 lint：done 检查必须是重放的唯一闸门（防绕过）
    // ==================================================================

    @Test
    @DisplayName("结构 lint：迁移实现里有 done 检查（readMarker 短路）与事务回滚")
    void migrationSourceKeepsDoneCheckAndRollback() throws Exception {
        Path src = Path.of("src/main/java/com/letslearnenglish/minecraftplugin/data/DatabaseManager.java");
        assertTrue(java.nio.file.Files.exists(src));
        String text = java.nio.file.Files.readString(src);
        int idx = text.indexOf("private void ensureCoinCentsMigration()");
        assertTrue(idx >= 0, "找不到 ensureCoinCentsMigration —— 被改名/搬走了，请同步本 lint");
        String body = text.substring(idx, Math.min(text.length(), idx + 6000));

        assertTrue(body.contains("COIN_CENTS_MIGRATION_DONE.equals"),
                "迁移体内必须有「标记为 done → 直接返回」的短路检查（重放的唯一闸门）");
        assertTrue(body.contains("rollback()"),
                "迁移失败必须 rollback（标记行与回填要么全有要么全无）");
        assertTrue(body.contains("COIN_CENTS_MIGRATION_KEY"),
                "标记键必须用常量（禁止 magic string 散落）");
        // 全表回填必须是「无 WHERE 的元列 ×100」（简报 SQL 口径）。
        assertTrue(body.contains("COALESCE(total_coins_earned, 0) * 100"),
                "回填表达式必须是 COALESCE(total_coins_earned, 0) * 100");
    }

    // ---------------- 夹具 ----------------

    /**
     * 造一个「1.0.7 时代」的老库：player_data 只有元两列（无 cents 列）、无 prefix_meta 表，
     * 玩家带着元值。boot() 的 addColumnIfMissing 会补出 cents 列，迁移再把元值 ×100。
     */
    private void seedLegacyYuanDatabase(Path dir, long earnedYuan, long spentYuan) throws Exception {
        try (Connection c = open(dir); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE " + PREFIX + "player_data ("
                    + " uuid VARCHAR(36) PRIMARY KEY,"
                    + " player_name VARCHAR(32),"
                    + " total_words_learned INT DEFAULT 0,"
                    + " total_sessions INT DEFAULT 0,"
                    + " total_score BIGINT DEFAULT 0,"
                    + " total_coins_earned BIGINT DEFAULT 0,"
                    + " total_coins_spent BIGINT DEFAULT 0,"
                    + " conversation_count INT DEFAULT 0,"
                    + " current_streak INT DEFAULT 0,"
                    + " longest_streak INT DEFAULT 0,"
                    + " updated_at BIGINT)");
            st.execute("INSERT INTO " + PREFIX + "player_data (uuid, player_name,"
                    + " total_coins_earned, total_coins_spent, updated_at)"
                    + " VALUES ('" + PLAYER + "', 'Legacy', " + earnedYuan + ", " + spentYuan + ", 0)");
        }
    }
}
