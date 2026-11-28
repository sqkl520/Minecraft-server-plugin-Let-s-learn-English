package com.letslearnenglish.minecraftplugin.data;

import com.letslearnenglish.minecraftplugin.LetsLearnEnglish;
import com.letslearnenglish.minecraftplugin.config.ConfigManager;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * R-49 回归测试：{@code PlayerDataStore.reviewProgressReadComplete} 的<b>置位时机</b>与
 * <b>清理点</b>。
 *
 * <h2>为什么这条判据必须存在</h2>
 * 修前 {@code getReviewProgressIfLoaded} 只判「两张 map 在不在内存」。但这两张 map 有
 * <b>六个</b>会建空表的创建点（{@code updateWordProgress} 无条件建、{@code recordReview} /
 * {@code seedReview} / {@code resetReview} 各建一次、以及两个创建式访问器），于是
 * 「内存里有一张空表」与「这个玩家确实一个复习词都没有」在内存里同构。
 *
 * <p>可达故障链（{@code /lea reload} 之后）：
 * <ol>
 *   <li>{@code HotReloadManager.reloadAll} → {@code clearCache()} 清空两张 map
 *       （<b>刻意不重新 load 在线玩家</b> —— 那里没有任何 {@code loadPlayerData} 调用）；</li>
 *   <li>5 分钟内的复习提醒任务 → {@code checkAndNotifyReviews} →
 *       {@code getDueReviewWords} → 两个 {@code computeIfAbsent} 把空表建回来；</li>
 *   <li>展示层拿到<b>非 null 的空快照</b> → 计分板显示「0 个待复习」，且因非空被外层
 *       缓存冻 30 秒。同时 {@code /le review} 回「没有待复习的词」——两个错误互相印证，
 *       看起来完全可信。</li>
 * </ol>
 *
 * <h2>四条用例各自封死的变异</h2>
 * <ol>
 *   <li>{@link #reloadClearThenReminderTaskDoesNotResurrectFakeZero()} —— 把
 *       {@code clearCache()} 里的 {@code reviewProgressReadComplete.clear()} 删掉，
 *       或删掉 {@code getReviewProgressIfLoaded} 里的判据，当场变红；</li>
 *   <li>{@link #readFailureDoesNotMarkProgressComplete()} —— 把置位挪进
 *       {@code loadPlayerData} 的 {@code catch}（或挪到方法开头），变红：读失败后的
 *       空壳被认证成真值；</li>
 *   <li>{@link #unloadDropsTheMarker()} —— 删掉 {@code unloadPlayerData} 里的 remove，
 *       变红（quit 之后一次失败的 load 会让遗留标记把空壳当成真值）；</li>
 *   <li>{@link #evictDropsTheMarker()} —— 删掉 {@code evictOfflinePlayerCaches} 里的
 *       remove，变红。</li>
 * </ol>
 *
 * <h2>夹具口径</h2>
 * <b>真 SQLite</b>（{@code databaseManager} 走真实实例）：置位时机是本条缺陷的核心，
 * mock 掉 {@code loadPlayerData} 等于把被测行为变成不可证伪的假设。读失败注入手法与
 * {@code DifficultWordsReadFailureTest} 同款 —— 把 {@code word_progress.review_count}
 * 列改名，让生产 SELECT 点名的列真的不存在；DELETE/恢复都不受影响。
 */
class ReviewProgressReadCompleteTest {

    private static final String PREFIX = "lle_";
    private static final String WORD = "apple";

    @TempDir
    Path tempDir;

    private File dbFile;
    private LetsLearnEnglish plugin;
    private DatabaseManager db;

    @BeforeEach
    void setUp() throws Exception {
        plugin = mock(LetsLearnEnglish.class);
        Logger logger = Logger.getLogger("ReviewProgressReadCompleteTest-" + System.nanoTime());
        logger.setUseParentHandlers(false);
        when(plugin.getLogger()).thenReturn(logger);
        when(plugin.getDataFolder()).thenReturn(tempDir.toFile());

        ConfigManager cm = mock(ConfigManager.class);
        FileConfiguration cfg = new YamlConfiguration();
        cfg.set("database.type", "sqlite");
        cfg.set("database.sqlite.filename", "review-progress-read-complete.db");
        cfg.set("database.mysql.table-prefix", PREFIX);
        when(cm.getMainConfig()).thenReturn(cfg);
        when(plugin.getConfigManager()).thenReturn(cm);

        db = new DatabaseManager(plugin, cm);
        db.initialize();
        when(plugin.getDatabaseManager()).thenReturn(db);

        dbFile = new File(tempDir.toFile(), "review-progress-read-complete.db");
        assertTrue(dbFile.isFile(), "前置：SQLite 文件未创建");
    }

    @AfterEach
    void tearDown() {
        // 用例中途失败时列名可能仍是改过的状态；恢复失败无所谓（临时库随 TempDir 删除）。
        try {
            renameReviewCountColumn(false);
        } catch (Exception ignored) {
            // no-op
        }
        if (db != null) {
            db.shutdown();
        }
    }

    // ==================================================================
    // 用例 1：reload（clearCache + 提醒任务的 computeIfAbsent）不得造出假 0
    // ==================================================================

    /**
     * 生产故障链的完整复刻，一步不少：
     * 成功加载（有真数据）→ {@code clearCache()}（reload）→ 复习提醒任务的
     * {@code getLastReviewTimes} / {@code getReviewCounts}（两个 {@code computeIfAbsent}
     * 把空表建回来）→ 展示层必须拿到 {@code null}（未知），而不是一张空快照。
     */
    @Test
    @DisplayName("reload 清空 + 提醒任务建回空表 → getReviewProgressIfLoaded 必须 null（不是 0）")
    void reloadClearThenReminderTaskDoesNotResurrectFakeZero() throws Exception {
        UUID id = UUID.fromString("00000000-0000-0000-0000-0000000d0e01");
        insertReviewSeed(id, WORD, 2);

        PlayerDataStore store = new PlayerDataStore(plugin, db);
        store.loadPlayerData(id);
        assertNotNull(store.getReviewProgressIfLoaded(id),
                "前置：一次成功的 loadPlayerData 之后必须可信（否则本用例测不到 reload 那一步）");
        assertEquals(Set.of(WORD), store.getReviewProgressIfLoaded(id).lastReviewTimes().keySet(),
                "前置：复习种子应已读进内存");

        // 环 2：/lea reload → HotReloadManager 调 clearCache()（不重新 load 在线玩家）。
        store.clearCache();
        assertNull(store.getReviewProgressIfLoaded(id),
                "clearCache 之后立即必须是「未知」—— 此时库里明明有 " + WORD + " 的复习种子");

        // 环 3：5 分钟内的复习提醒任务对在线玩家调 getDueReviewWords → 两个创建式访问器。
        store.getLastReviewTimes(id);
        store.getReviewCounts(id);

        assertNull(store.getReviewProgressIfLoaded(id),
                "reload 之后空表被 computeIfAbsent 建了回来，展示层却把它当成「已确认的 0」——"
                        + "计分板会显示假的「0 个待复习」，同时 /le review 回「没有待复习的词」。\n"
                        + "正确方向：map 存在 ≠ 内容可信。必须要求 reviewProgressReadComplete"
                        + "（只有一次完整成功的 loadPlayerData 才置位），且 clearCache 必须清掉它。");

        // 对照：重新 load 之后必须恢复可信 —— 证明上面那条 null 不是「永久未知」的实现。
        store.loadPlayerData(id);
        assertNotNull(store.getReviewProgressIfLoaded(id),
                "重新读库之后必须恢复成可信状态（否则修复变成了「永远显示空串」）");
        assertEquals(Set.of(WORD), store.getReviewProgressIfLoaded(id).reviewCounts().keySet(),
                "重新读库后应重新看到这个词");
    }

    // ==================================================================
    // 用例 2：读失败不得置位（置位挪进 catch / 挪到方法开头，本用例变红）
    // ==================================================================

    /**
     * 读失败时 {@code loadPlayerData} 的 catch 会 {@code putIfAbsent} 建出两张空表 ——
     * 那正是「空壳」。此时标记<b>绝不能</b>被置位，否则展示层会把空壳当成「已确认的 0」。
     *
     * <p>变异指向：把 {@code reviewProgressReadComplete.add(playerId)} 挪进 catch，
     * 或挪到方法开头（读还没发生就置位），本用例立刻红。
     */
    @Test
    @DisplayName("读失败（word_progress 的 SELECT 抛）→ 不置位，快照仍是 null")
    void readFailureDoesNotMarkProgressComplete() throws Exception {
        UUID id = UUID.fromString("00000000-0000-0000-0000-0000000d0e02");
        insertReviewSeed(id, WORD, 0);

        PlayerDataStore store = new PlayerDataStore(plugin, db);

        renameReviewCountColumn(true); // 生产 SELECT 点名的列真的不存在 → 真 SQLException
        try {
            store.loadPlayerData(id);
        } finally {
            renameReviewCountColumn(false);
        }

        assertNull(store.getReviewProgressIfLoaded(id),
                "读失败了却把空壳认证成真值 —— 展示层会发布一个假的「0 个待复习」。\n"
                        + "置位必须是「两段 fill 都成功」的后置条件，不能写在方法开头、更不能写在 catch 里。");
    }

    // ==================================================================
    // 用例 3：quit（unloadPlayerData）必须清掉标记
    // ==================================================================

    /**
     * 场景：成功加载（标记置位）→ quit（两张 map 被 remove，标记必须一起清）→
     * 之后某个展示路径触发一次<b>失败的</b> load（catch 建出空表）。
     *
     * <p>若 unload 忘了清标记，那次失败 load 留下的空壳就会因遗留标记而「可信」——
     * 一个已下线玩家显示「0 个待复习」。
     */
    @Test
    @DisplayName("unloadPlayerData 清掉标记：之后一次失败的 load 不得让空壳变可信")
    void unloadDropsTheMarker() throws Exception {
        UUID id = UUID.fromString("00000000-0000-0000-0000-0000000d0e03");
        insertReviewSeed(id, WORD, 1);

        PlayerDataStore store = new PlayerDataStore(plugin, db);
        store.loadPlayerData(id);
        assertNotNull(store.getReviewProgressIfLoaded(id), "前置：加载成功应可信");

        // 生产出口：PlayerJoinListener.onPlayerQuit → unloadPlayerData。
        store.unloadPlayerData(id);
        assertNull(store.getReviewProgressIfLoaded(id), "quit 之后两张 map 已被摘掉，必然未知");

        // 再让一次 load 失败 —— catch 会 putIfAbsent 建出空表。
        renameReviewCountColumn(true);
        try {
            store.loadPlayerData(id);
        } finally {
            renameReviewCountColumn(false);
        }

        assertNull(store.getReviewProgressIfLoaded(id),
                "unloadPlayerData 没清 reviewProgressReadComplete —— 遗留标记把读失败后的"
                        + "空壳认证成了「已确认的 0」");
    }

    // ==================================================================
    // 用例 4：evictOfflinePlayerCaches 必须清掉标记
    // ==================================================================

    /**
     * 与用例 3 同源，只是清理入口换成周期回收（{@code evictOfflinePlayerCaches}）。
     * 回收之后同样可能出现「写路径 / 失败的读路径建出空表」的形状。
     */
    @Test
    @DisplayName("evictOfflinePlayerCaches 清掉标记：回收后建回的空表不得变可信")
    void evictDropsTheMarker() throws Exception {
        UUID id = UUID.fromString("00000000-0000-0000-0000-0000000d0e04");
        insertReviewSeed(id, WORD, 1);

        PlayerDataStore store = new PlayerDataStore(plugin, db);
        store.loadPlayerData(id);
        assertNotNull(store.getReviewProgressIfLoaded(id), "前置：加载成功应可信");

        assertEquals(1, store.evictOfflinePlayerCaches(Set.of()),
                "前置：该玩家不在线且无脏标记，应被回收 1 个");

        // 回收只摘条目；写路径（recordReview / seedReview / updateWordProgress）会把空表建回来。
        store.getLastReviewTimes(id);
        store.getReviewCounts(id);

        assertNull(store.getReviewProgressIfLoaded(id),
                "evictOfflinePlayerCaches 没清 reviewProgressReadComplete —— 回收后由"
                        + "computeIfAbsent 建回的空表被当成了「已确认的 0」");
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    /**
     * 写入一条 {@code word_progress} 行（复习种子）。
     *
     * <p>{@code last_review_time} 取「2 小时前」：过了 1h 档，展示层若真去算就会算出
     * 1 个待复习 —— 于是「假 0」与「真 1」在断言里可区分。
     */
    private void insertReviewSeed(UUID playerId, String word, int reviewCount) throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dbFile.getAbsolutePath());
             PreparedStatement ps = c.prepareStatement(
                     "INSERT OR REPLACE INTO " + PREFIX + "word_progress"
                             + " (uuid, word, mastery, correct_count, incorrect_count,"
                             + " last_review_time, review_count) VALUES (?, ?, ?, ?, ?, ?, ?)")) {
            ps.setString(1, playerId.toString());
            ps.setString(2, word);
            ps.setDouble(3, 0.5);
            ps.setInt(4, 3);
            ps.setInt(5, 1);
            ps.setLong(6, System.currentTimeMillis() - 2 * 3_600_000L);
            ps.setInt(7, reviewCount);
            ps.executeUpdate();
        }
    }

    /**
     * 把 {@code review_count} 列改名 / 改回，制造真实的读失败。
     *
     * <p>{@code loadPlayerData} 的 SELECT 点名列 {@code review_count} → 改名后是真实的
     * {@code no such column}（不是替身抛的假异常）。注意<b>不能</b>用
     * {@code ALTER TABLE ... RENAME TO}：SQLite 会把改名同步进既有连接，故障根本不发生。
     */
    /** 把 {@code review_count} 列改名 / 改回，制造真实的读失败。 */
    private void renameReviewCountColumn(boolean broken) throws SQLException {
        String sql = broken
                ? "ALTER TABLE " + PREFIX + "word_progress RENAME COLUMN review_count TO review_count_hidden"
                : "ALTER TABLE " + PREFIX + "word_progress RENAME COLUMN review_count_hidden TO review_count";
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dbFile.getAbsolutePath());
             Statement s = c.createStatement()) {
            s.executeUpdate(sql);
        }
    }
}
