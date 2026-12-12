package com.letslearnenglish.minecraftplugin.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.letslearnenglish.minecraftplugin.LetsLearnEnglish;
import com.letslearnenglish.minecraftplugin.config.ConfigManager;

/**
 * 决斗胜场<b>写侧幂等化</b>（{@code DatabaseManager.recordDuelResult} 改造）的真库证据。
 *
 * <h2>改造消灭的两个失败面</h2>
 * <ol>
 *   <li><b>静默丢</b>：旧版 {@code recordDuelResult} 在 {@code SQLException} 后只记 WARNING，
 *       不抛、不重试、无返回值 —— 一次瞬时故障 = 永久丢一场胜场，且调用方无从得知。</li>
 *   <li><b>重试虚增</b>：一旦有人补上重试，没有幂等键的重试会把同一场胜场记两行 ——
 *       「修丢」引入「虚增」。本改造用 {@code duel_uid} 唯一索引 + 冲突定向写入
 *       （SQLite {@code ON CONFLICT(duel_uid) DO NOTHING} / MySQL
 *       {@code ON DUPLICATE KEY UPDATE id = id}）同时钉死两个方向，外加
 *       3 次有界重试（退避 50/200ms、锁外睡、关服不空转）与 boolean 返回值。</li>
 * </ol>
 *
 * <h2>为什么全部走真库而不是 mock</h2>
 * {@code db.shutdown()} 之后 {@code getConnection()} 返回的不可用代理在
 * {@code prepareStatement} 就<b>真的抛 SQLException</b>（手法与
 * {@code DuelStatsReadFailureDirectionTest} 同源）；重试注入用两层 {@link Proxy}
 * 连接替身（手法照 {@code DailyCapCasRetryTest.wrapConnection}）—— 桩说什么就断言什么
 * 的自证桩，杀不死「把重试删了」「把退避写进锁内」这类退化。
 *
 * <h2>时间快照契约为什么单独钉</h2>
 * {@code duel_date} / {@code created_at} 必须由调用方在结算时刻快照传入；若写侧在
 * 重试里重新采样 {@code LocalDate.now()} / {@code System.currentTimeMillis()}，
 * 3 次重试跨过午夜时 {@code duel_date} 会按重试时刻分桶（连胜按日期窗查询随即错乱）、
 * {@code created_at} 漂移会让 {@code getDuelWinStreak} 的「最近一场」排序错位。
 * T1 用 2020-01-02 / 固定毫秒断言逐字节落库，任何「now() 又回来了」当场红。
 */
@DisplayName("决斗写侧幂等化 —— 静默丢与重试虚增两个方向都红")
class DuelStatsWriteRetryTest {

    private static final String PREFIX = "lle_";
    private static final UUID PLAYER = UUID.fromString("00000000-0000-0000-0000-000000d0e601");
    private static final UUID OPPONENT = UUID.fromString("00000000-0000-0000-0000-000000d0e602");

    private static LetsLearnEnglish plugin;
    private static ConfigManager configManager;
    /** @BeforeAll 关成 OFF 的全局 logger；个别用例临时放开并捕获，结束还回去。 */
    private static Logger globalLogger;

    private DatabaseManager db;

    @BeforeAll
    static void createMocks() {
        plugin = mock(LetsLearnEnglish.class);
        configManager = mock(ConfigManager.class);
        globalLogger = Logger.getLogger("DuelStatsWriteRetryTest");
        globalLogger.setUseParentHandlers(false);
        globalLogger.setLevel(Level.OFF);
        when(plugin.getLogger()).thenReturn(globalLogger);
    }

    @BeforeEach
    void initRealDatabase(@TempDir Path dir) {
        FileConfiguration config = new YamlConfiguration();
        config.set("database.type", "sqlite");
        config.set("database.sqlite.filename", "duel-stats-write-retry.db");
        config.set("database.mysql.table-prefix", PREFIX);
        when(configManager.getMainConfig()).thenReturn(config);
        when(plugin.getDataFolder()).thenReturn(dir.toFile());
        // 每个用例把 logger 还回静默基线（T3/T4 会临时换成捕获器，finally 里已还；
        // 这里再还一次，防用例断言抛异常时污染下一个用例）。
        when(plugin.getLogger()).thenReturn(globalLogger);

        db = new DatabaseManager(plugin, configManager);
        db.initialize();
        assertTrue(db.isSQLite(), "前置条件：必须走 SQLite 分支，否则本类的真库断言无意义");
    }

    @AfterEach
    void closeDatabase() {
        if (db != null) {
            db.shutdown();
        }
        when(plugin.getLogger()).thenReturn(globalLogger);
    }

    // ==================================================================
    // T1：快照逐字节落库 + 幂等键唯一
    // ==================================================================

    /**
     * 首次写失败、重试成功之后：库里那一行的 {@code duel_date} / {@code created_at}
     * 必须<b>逐字节</b>等于调用方传入的快照 —— 不是重试时刻的 now()。
     *
     * <p>判别力：把 {@code recordDuelResultOnce} 里的 {@code stmt.setString(6, duelDate)}
     * 改回 {@code LocalDate.now().toString()}，T1 立即红（2020-01-02 ≠ 今天）；
     * 重试逻辑被删成「失败即吞」时，本行根本不出现，COUNT=0 也红。
     * 并用 {@code getDuelStatsWithStatus} 交叉验证同一行被读侧 COUNT 到。
     */
    @Test
    @DisplayName("T1：注入 1 次失败后重试成功 → 快照逐字节落库，读侧交叉 COUNT=1")
    void snapshotPersistsVerbatimAfterRetry() throws Exception {
        String duelDate = "2020-01-02";
        long createdAt = 1234567890L;
        UUID duelUid = UUID.randomUUID();

        AtomicInteger updateCalls = new AtomicInteger();
        try (SwallowingFailures ignored = installSwallowingInjection(1, updateCalls)) {
            List<String> records = startWarningCapture();
            boolean ok = db.recordDuelResult(duelUid, PLAYER, OPPONENT, 5, 1, duelDate, createdAt);
            assertTrue(ok, "首次失败 + 重试成功必须返回 true");
            // 自检：注入真的吞掉了第 1 次 —— 没吞的话下面的一切都是空转。
            assertTrue(updateCalls.get() >= 2,
                    "前置（自检）：注入必须真的让第 1 次 executeUpdate 失败过（否则本用例"
                            + "退化成普通写入，什么都钉不住）。实际 executeUpdate 调用数："
                            + updateCalls.get());
            assertTrue(records.stream().anyMatch(r -> r.contains("Failed to record duel result")),
                    "第 1 次失败必须留下 WARNING（attempt=1/3）。实际：" + records);
        }

        // 独立连接读库（不走被测对象）：快照逐字节等于传入值。
        try (Connection c = openRaw();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT duel_uid, duel_date, created_at, winner_uuid, loser_score"
                             + " FROM " + PREFIX + "duel_stats");
             ResultSet rs = ps.executeQuery()) {
            assertTrue(rs.next(), "重试成功后必须恰好落了一行");
            assertEquals(duelUid.toString(), rs.getString("duel_uid"), "幂等键必须落库");
            assertEquals(duelDate, rs.getString("duel_date"),
                    "duel_date 必须等于调用方快照（2020-01-02）—— 若这里是重试时刻的 "
                            + "LocalDate.now()，说明时间快照契约被改掉了：3 次重试跨午夜时 "
                            + "duel_date 会按重试时刻分桶，连胜的日期窗查询随之错乱");
            assertEquals(createdAt, rs.getLong("created_at"),
                    "created_at 必须等于调用方快照 —— 若这里重新采样了 System.currentTimeMillis()，"
                            + "getDuelWinStreak 的「最近一场」排序会因重试漂移而错乱");
            assertEquals(PLAYER.toString(), rs.getString("winner_uuid"));
            assertEquals(1, rs.getInt("loser_score"));
            assertFalse(rs.next(), "同一场只许一行（重试不得产生第二行）");
        }

        DatabaseManager.DuelStatsRead read = db.getDuelStatsWithStatus(PLAYER);
        assertFalse(read.readFailed(), "库好好的，读侧不该判失败");
        assertEquals(1, read.stats().wins(), "读侧 COUNT 必须看到同一行（交叉验证）");
    }

    // ==================================================================
    // T2：幂等键语义 —— 同键重复写不产生第二行
    // ==================================================================

    /**
     * 同一把 {@code duelUid} 写两次（分数不同，模拟「重试了但第一次其实已写进去」）：
     * 两次都回 {@code true}（幂等命中 = 语义内的成功），库里只有一行。
     * 换一把键则正常第二行。
     *
     * <p>判别力：把 {@code ON CONFLICT(duel_uid) DO NOTHING} 删掉，第二个同键 INSERT
     * 会撞 UNIQUE 索引抛 {@code SQLException} → 重试 3 次全败 → 返回 false 且 COUNT 仍 1
     * —— T2 的 {@code assertTrue(secondOk)} 红。把唯一索引整个删掉（变异），冲突定向
     * 写入退化成普通写入，同键第二行直接插进去，{@code assertEquals(1, count)} 红。
     */
    @Test
    @DisplayName("T2：同 duelUid 写两次 → 两次 true 且 COUNT=1；换键 → COUNT=2")
    void sameDuelUidNeverDuplicates() throws Exception {
        UUID sameUid = UUID.randomUUID();
        String today = java.time.LocalDate.now().toString();

        assertTrue(db.recordDuelResult(sameUid, PLAYER, OPPONENT, 5, 1, today, 111L),
                "首次写入必须成功");
        assertTrue(db.recordDuelResult(sameUid, PLAYER, OPPONENT, 9, 9, today, 222L),
                "同键重复写必须仍回 true —— 冲突定向写入把 0 行受影响当幂等命中，"
                        + "不是失败。若这里 false，说明 ON CONFLICT 被删、UNIQUE 违例走了重试耗尽路径");

        assertEquals(1, countRows(),
                "同一把键写两次必须只有一行 —— 重试虚增就是靠这把键消灭的。"
                        + "若这里是 2，唯一索引或冲突子句被删了");
        try (Connection c = openRaw();
             ResultSet rs = c.createStatement().executeQuery(
                     "SELECT winner_score, created_at FROM " + PREFIX + "duel_stats")) {
            assertTrue(rs.next());
            assertEquals(5, rs.getInt("winner_score"), "幂等命中必须保留首行，不得被第二次覆盖");
            assertEquals(111L, rs.getLong("created_at"), "首行的时间戳不得被重写");
        }

        assertTrue(db.recordDuelResult(UUID.randomUUID(), OPPONENT, PLAYER, 5, 2, today, 333L),
                "不同键的另一场必须正常落库");
        assertEquals(2, countRows(), "换键后应该是两行");
    }

    // ==================================================================
    // T3：有界重试 —— 吞 1 次和吞 2 次都能自愈
    // ==================================================================

    /**
     * 前两次注入各吞 1 / 2 次 {@code executeUpdate}：都应最终成功且库里一行
     * （{@code AtomicInteger} 证明 2 / 3 次调用真实发生 —— 重试不是纸面上的）。
     *
     * <p>判别力：重试循环被删（或写成 {@code attempt <= 1}）时，吞 2 次的那条直接
     * 返回 false；退避索引写错（如恒取下标 0）不影响本条，由 T5 的结构 lint 兜住。
     */
    @Test
    @DisplayName("T3：吞第 1 次 / 吞前 2 次 → 都返回 true、COUNT=1，且真的试了 2/3 次")
    void transientFailuresHealWithinBudget() throws Exception {
        // 吞 1 次。
        UUID uid1 = UUID.randomUUID();
        AtomicInteger calls1 = new AtomicInteger();
        try (SwallowingFailures ignored = installSwallowingInjection(1, calls1)) {
            assertTrue(db.recordDuelResult(uid1, PLAYER, OPPONENT, 5, 1,
                    java.time.LocalDate.now().toString(), 1L), "吞 1 次后第 2 次必须成功");
        }
        assertEquals(2, calls1.get(), "吞 1 次 + 成功 1 次 = 恰好 2 次 executeUpdate");
        assertEquals(1, countRows(), "重试自愈后库里恰好一行");

        // 吞前 2 次（重试预算 = 3 次尝试，第 3 次是最后机会）。
        UUID uid2 = UUID.randomUUID();
        AtomicInteger calls2 = new AtomicInteger();
        try (SwallowingFailures ignored = installSwallowingInjection(2, calls2)) {
            assertTrue(db.recordDuelResult(uid2, PLAYER, OPPONENT, 5, 1,
                    java.time.LocalDate.now().toString(), 2L),
                    "吞前 2 次：第 3 次是预算内最后一次尝试，必须成功。若这里 false，"
                            + "重试预算被删小了（例如 attempt<=1 的半吊子重试）");
        }
        assertEquals(3, calls2.get(), "吞 2 次 + 成功 1 次 = 恰好 3 次 executeUpdate —— "
                + "证明 3 次有界预算真实生效（少了=没重试，多了=无界重试）");
        assertEquals(2, countRows(), "两条各一行（每次都是新键，互不去重）");
    }

    // ==================================================================
    // T4：耗尽语义 —— 3 次全败必须 false + 恰好 3 条带 attempt 的 WARNING
    // ==================================================================

    /**
     * 3 次尝试全部失败：必须回 {@code false}、0 行落库、且日志里有<b>恰好 3 条</b>
     * "Failed to record duel result"，各自带 {@code attempt 1/3} / {@code 2/3} / {@code 3/3}。
     *
     * <p>判别力：只记 1 条总 WARNING（旧形态）会让 attempt 行数断言红；去掉返回值
     * （或恒 true）会让 {@code assertFalse(ok)} 红；重试无界则「恰好 3 条」红。
     */
    @Test
    @DisplayName("T4：3 次全败 → false、0 行、恰好 3 条 attempt i/3 WARNING")
    void exhaustedRetriesReturnFalseWithThreeWarnings() throws Exception {
        UUID duelUid = UUID.randomUUID();
        AtomicInteger calls = new AtomicInteger();
        try (SwallowingFailures ignored = installSwallowingInjection(999, calls)) {
            List<String> records = startWarningCapture();

            boolean ok = db.recordDuelResult(duelUid, PLAYER, OPPONENT, 5, 1,
                    java.time.LocalDate.now().toString(), 1L);

            assertFalse(ok, "3 次全败必须返回 false —— 调用方据此补终态 WARNING。"
                    + "若这里 true，返回值语义被改掉了");
            assertEquals(3, calls.get(), "有界重试 = 恰好 3 次 executeUpdate，多一次都不行");

            List<String> failureWarnings = records.stream()
                    .filter(r -> r.contains("Failed to record duel result"))
                    .toList();
            assertEquals(3, failureWarnings.size(),
                    "每次失败一条 WARNING，共 3 条 —— 失败全程可观测。实际：" + records);
            assertTrue(failureWarnings.get(0).contains("attempt 1/3"),
                    "第 1 条必须带 attempt 1/3：" + failureWarnings.get(0));
            assertTrue(failureWarnings.get(1).contains("attempt 2/3"),
                    "第 2 条必须带 attempt 2/3：" + failureWarnings.get(1));
            assertTrue(failureWarnings.get(2).contains("attempt 3/3"),
                    "第 3 条必须带 attempt 3/3：" + failureWarnings.get(2));
            assertTrue(failureWarnings.stream().allMatch(r -> r.contains("duelUid=" + duelUid)),
                    "每条 WARNING 都必须带 duelUid（终态排查的锚点）：" + failureWarnings);
        }
        assertEquals(0, countRows(), "全部失败后不得有半行落库");
    }

    // ==================================================================
    // T5：结构 lint —— 退避睡眠必须在锁外
    // ==================================================================

    /**
     * 读真实 {@code DatabaseManager.java} 源文件（{@code readMainSource} 手法，不剥注释
     * 也能命中 —— 代码行本身是证据）：{@code recordDuelResultOnce} 的方法体里必须有
     * {@code connectionLock}（单次尝试持锁写），且<b>不得</b>出现 {@code Thread.sleep}；
     * 外层 {@code recordDuelResult} 的方法体里必须出现 {@code Thread.sleep}。
     *
     * <p>判别力：把退避睡眠搬进 {@code recordDuelResultOnce}（锁内睡 250ms）的退化，
     * 会让「Once 无 sleep」这条红 —— 那是所有异步写共享的锁被睡眠占住，全家 DB 操作
     * 陪它等 50-200ms。行为测试测不出「睡在哪」：真库上两者结果一样，只有源码能钉。
     * 外层的反向断言（不得出现 {@code synchronized}）钉住另一条退化：把整个重试循环
     * （含退避睡眠）包进外层自带的 {@code synchronized(connectionLock)} 块，会让
     * 「Once 体内无 sleep」「外层含 sleep」两条依旧全绿 —— 睡眠仍在锁内。锁的落点
     * 一旦被重构移动，这两条锚点会静默失去判别力（同 MEMORY「lint 锚点会因重构失效」
     * 的既有教训），所以「睡眠在锁外」必须由双向断言正面钉住。
     */
    @Test
    @DisplayName("T5：结构 lint —— 单次尝试锁内无睡眠；退避睡眠在外层（锁外）")
    void backoffSleepLivesOutsideTheLock() throws Exception {
        String src = Files.readString(Path.of(
                "src/main/java/com/letslearnenglish/minecraftplugin/data/DatabaseManager.java"));

        String onceBody = methodBody(src, "private void recordDuelResultOnce(");
        assertTrue(onceBody.contains("connectionLock"),
                "recordDuelResultOnce 必须在 connectionLock 内执行 —— 单次尝试持锁是既有范式");
        assertFalse(onceBody.contains("Thread.sleep"),
                "recordDuelResultOnce（持锁路径）里不得出现 Thread.sleep —— 退避睡眠必须"
                        + "留在外层锁外（范式照 SeasonManager.releaseWithRetry）。锁内睡 50-200ms "
                        + "会让全仓所有 DB 操作陪着重试等锁。方法体：\n" + onceBody);

        String outerBody = methodBody(src, "public boolean recordDuelResult(");
        assertTrue(outerBody.contains("Thread.sleep"),
                "外层 recordDuelResult 必须有 Thread.sleep（锁外退避）—— 它被删了等于没有重试间隔，"
                        + "瞬时故障还没过去就开始下一枪。方法体：\n" + outerBody);
        assertFalse(outerBody.contains("synchronized"),
                "外层 recordDuelResult 不得自带 synchronized 块 —— 锁的落点必须在 Once（单次尝试）"
                        + "里：若整个重试循环（含退避睡眠）被包进外层的 synchronized(connectionLock)，"
                        + "上面两条断言依旧全绿而睡眠实际在锁内。方法体：\n" + outerBody);
    }

    // ==================================================================
    // T6：退化分支 —— duelStatsIdempotent=false 仍能写
    // ==================================================================

    /**
     * 反射把 {@code duelStatsIdempotent} 置 false（模拟唯一索引没建起来的退化模式）：
     * 写入必须仍成功（普通 INSERT 路径），库里仍一行。退化语义 = 「可能重复」而不是
     * 「不能写」—— 宁可虚增可见，不可静默丢失。
     *
     * <p>若反射字段名对不上（有人改了字段名），本用例会以 {@code NoSuchFieldException}
     * 失败 —— 那是刻意的：改闸门名字必须同步改这里，否则退化分支从此无测试覆盖。
     */
    @Test
    @DisplayName("T6：duelStatsIdempotent=false（退化）→ 普通 INSERT 仍写成功")
    void degradedModeStillWrites() throws Exception {
        Field gate = DatabaseManager.class.getDeclaredField("duelStatsIdempotent");
        gate.setAccessible(true);
        gate.setBoolean(db, false);
        try {
            UUID duelUid = UUID.randomUUID();
            boolean ok = db.recordDuelResult(duelUid, PLAYER, OPPONENT, 5, 1,
                    java.time.LocalDate.now().toString(), 7L);
            assertTrue(ok, "退化模式下（无唯一索引兜底）写入本身必须仍成功 —— "
                    + "退化代价是重试窗口可能重复行，不是拒写");
        } finally {
            gate.setBoolean(db, true);
        }
        assertEquals(1, countRows(), "退化模式的普通 INSERT 必须真的落了一行");
    }

    // ==================================================================
    // T7：关服窗口 —— 首手必跑（第一手 WARNING），重试不空转
    // ==================================================================

    /**
     * {@code db.shutdown()} 之后调用：必须返回 {@code false}，且<b>第一手</b>
     * "Failed to record duel result" WARNING 必须在（首次尝试先于任何关服检查执行 ——
     * 若把 {@code shuttingDown} 检查提到循环之前，首手 WARNING 消失，本条红）。
     *
     * <p>关库后的不可用代理在 {@code prepareStatement} 就真的抛 SQLException ——
     * 真实注入，非打桩。第 2 次尝试是否存在取决于写入线程与 shutdown 的竞态
     * （写完首手、sleep 前才看到闩 = 只 1 条；首手在闩落下前拿到连接 = 可能 2 条），
     * 故只断言 {@code <= 3} 与首手存在，不断言恰好几次 —— 两种都在契约内。
     */
    @Test
    @DisplayName("T7：关库后写 → false，且第一手 WARNING 必在（首手先于关服检查）")
    void writeAfterShutdownFailsWithFirstHandWarning() throws Exception {
        db.shutdown();

        List<String> records = startWarningCapture();
        boolean ok = db.recordDuelResult(UUID.randomUUID(), PLAYER, OPPONENT, 5, 1,
                java.time.LocalDate.now().toString(), 1L);

        assertFalse(ok, "关库后必须返回 false —— 连接已判死，重试不该烧完预算");
        assertTrue(records.stream().anyMatch(r -> r.contains("Failed to record duel result")),
                "关库后的首手失败必须留第一手 WARNING —— 把 shuttingDown 检查提到"
                        + "首次尝试之前会让它消失，那种「先查后写」的顺序是本轮要钉的退化。"
                        + "实际：" + records);
        long failureWarnings = records.stream()
                .filter(r -> r.contains("Failed to record duel result"))
                .count();
        assertTrue(failureWarnings <= 3,
                "重试预算上界 3 仍成立（关服只影响是否继续重试，不影响次数上界）。实际 "
                        + failureWarnings + " 条");
    }

    // ==================================================================
    // T8：存量库升级 —— 补列 + 建唯一索引 + 旧行 NULL + 新写入可用
    // ==================================================================

    /**
     * 手造一张<b>升级前形状</b>的 6 列 {@code duel_stats}（照
     * {@code UpgradeMigrationTest.legacyDdl} 的手写口径：与生产 DDL 零耦合，防自证）
     * 并塞入一条旧行，然后真 {@code initialize()}：
     * <ol>
     *   <li>{@code duel_uid} 列被补上；</li>
     *   <li>{@code uq_duel_duel_uid} 唯一索引被建出；</li>
     *   <li>旧行 {@code duel_uid} 保持 NULL（存量行无键，与唯一索引多 NULL 语义共存）；</li>
     *   <li>幂等写入在升级后的库上正常工作。</li>
     * </ol>
     * 判别力：删掉那条 {@code addColumnIfMissing(duel_stats, duel_uid, ...)}，列缺席 →
     * 幂等写入的 {@code ON CONFLICT(duel_uid)} prepare 即炸 → 本条红。
     *
     * <p>注：{@code @BeforeEach} 已经为本用例起了一个指向 {@code duel-stats-write-retry.db}
     * 的 {@code db}（@TempDir 的每个用例独立目录，两库互不干扰）；本用例再在<b>同一个</b>
     * 临时目录下另起 {@code legacy-duel.db}，只为了验证「存量库原地升级」这条路径。
     */
    @Test
    @DisplayName("T8：旧形状 duel_stats（无 duel_uid）→ 升级补列 + 唯一索引 + 旧行 NULL + 可写")
    void legacyDuelStatsTableIsUpgradedInPlace(@TempDir Path dir) throws Exception {
        File legacy = dir.resolve("legacy-duel.db").toFile();
        String ddl = "CREATE TABLE " + PREFIX + "duel_stats ("
                + " id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + " winner_uuid VARCHAR(36) NOT NULL,"
                + " loser_uuid VARCHAR(36) NOT NULL,"
                + " winner_score INT NOT NULL,"
                + " loser_score INT NOT NULL,"
                + " duel_date VARCHAR(10) NOT NULL,"
                + " created_at BIGINT NOT NULL)";
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + legacy.getAbsolutePath());
             Statement st = c.createStatement()) {
            st.execute(ddl);
            // 一条「旧版本写入的」胜场：无键（旧 JAR 从不写 duel_uid）。
            st.execute("INSERT INTO " + PREFIX + "duel_stats"
                    + " (winner_uuid, loser_uuid, winner_score, loser_score, duel_date, created_at)"
                    + " VALUES ('" + PLAYER + "', '" + OPPONENT + "', 5, 1, '2019-12-31', 1577836800000)");
        }

        // 同一数据目录、同一文件名：DatabaseManager 直接接管这张旧表。
        FileConfiguration config = new YamlConfiguration();
        config.set("database.type", "sqlite");
        config.set("database.sqlite.filename", "legacy-duel.db");
        config.set("database.mysql.table-prefix", PREFIX);
        when(configManager.getMainConfig()).thenReturn(config);
        when(plugin.getDataFolder()).thenReturn(dir.toFile());
        DatabaseManager upgraded = new DatabaseManager(plugin, configManager);
        try {
            upgraded.initialize();

            // 1+2. 列与唯一索引都在（读引擎事实，不读源码）。
            assertTrue(columnExists(legacy, PREFIX + "duel_stats", "duel_uid"),
                    "duel_uid 列必须被 addColumnIfMissing 补上 —— 缺它则幂等写入 prepare 即炸");
            assertTrue(indexExists(legacy, PREFIX + "uq_duel_duel_uid"),
                    "uq_duel_duel_uid 唯一索引必须被 createUniqueIndexIfMissing 建出 —— "
                            + "缺它则 duelStatsIdempotent=false、重试失去幂等保护");

            // 3. 旧行原样保留且 duel_uid 为 NULL（多 NULL 与唯一索引共存）。
            try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + legacy.getAbsolutePath());
                 PreparedStatement ps = c.prepareStatement(
                         "SELECT duel_uid, duel_date FROM " + PREFIX + "duel_stats WHERE created_at = 1577836800000");
                 ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next(), "旧行必须原样保留");
                assertNull2(rs.getString("duel_uid"), "存量行的 duel_uid 必须是 NULL —— 补列不回填，"
                        + "历史行没有键，UNIQUE 索引的「多 NULL 允许」语义保证它们互不冲突");
                assertEquals("2019-12-31", rs.getString("duel_date"), "旧行的日期不得被迁移改写");
            }

            // 4. 升级后的库上，幂等写入正常工作。
            String today = java.time.LocalDate.now().toString();
            UUID uid = UUID.randomUUID();
            assertTrue(upgraded.recordDuelResult(uid, PLAYER, OPPONENT, 5, 1, today, 42L),
                    "升级后的库必须能正常幂等写入");
            assertTrue(upgraded.recordDuelResult(uid, PLAYER, OPPONENT, 5, 1, today, 42L),
                    "同键重写必须幂等命中（不抛 UNIQUE 违例）");
            assertEquals(2, countRowsOn(legacy), "旧行 + 新键一行 = 两行");
        } finally {
            upgraded.shutdown();
        }
    }

    // ==================================================================
    // 注入与夹具
    // ==================================================================

    /** {@code assertNull} 的独立小包装，避免再 import 一个静态方法撞名。 */
    private static void assertNull2(String actual, String message) {
        org.junit.jupiter.api.Assertions.assertNull(actual, message);
    }

    /** AutoCloseable 句柄：try-with-resources 包住注入期，close() 是显式空操作。 */
    private interface SwallowingFailures extends AutoCloseable {
        @Override
        void close();
    }

    /**
     * 把 {@code connection} 换成「转发一切、只对 {@code duel_stats} 的 INSERT 动手脚」
     * 的代理：第 1..failFirst {@code executeUpdate} 抛 {@code SQLException("injected")}，
     * 之后放行真库（并把计数留在 {@code counter} 里供断言）。
     *
     * <p>拦截条件 = SQL 同时含 {@code INSERT INTO} 与 {@code duel_stats}：本表的 INSERT
     * 全仓唯一（核验过），其余 prepareStatement（建表/索引/COUNT 读）一律透传。
     * 手法照 {@code DailyCapCasRetryTest.wrapConnection} 与
     * {@code DuelStatsReadFailureDirectionTest.installNoRowInjection}。同用例内第二次
     * 安装会拿上一次的代理当 real 再包一层（代理套代理仍转发真库），两个计数器各自独立。
     */
    private SwallowingFailures installSwallowingInjection(int failFirst, AtomicInteger counter)
            throws Exception {
        Connection real = db.getConnection();
        Connection proxied = (Connection) Proxy.newProxyInstance(
                DatabaseManager.class.getClassLoader(),
                new Class<?>[] {Connection.class},
                (proxy, method, args) -> {
                    Object result = invoke(real, method, args);
                    if (result instanceof PreparedStatement
                            && "prepareStatement".equals(method.getName())
                            && args != null && args.length > 0 && args[0] instanceof String) {
                        String sql = (String) args[0];
                        if (sql.contains("INSERT INTO") && sql.contains("duel_stats")) {
                            return wrapInsertStatement((PreparedStatement) result, failFirst, counter);
                        }
                    }
                    return result;
                });
        Field f = DatabaseManager.class.getDeclaredField("connection");
        f.setAccessible(true);
        f.set(db, proxied);
        return () -> {
        };
    }

    /** 语句层替身：executeUpdate 计数并按 {@code failFirst} 决定是否注入失败。 */
    private static PreparedStatement wrapInsertStatement(PreparedStatement real,
                                                         int failFirst,
                                                         AtomicInteger counter) {
        return (PreparedStatement) Proxy.newProxyInstance(
                DatabaseManager.class.getClassLoader(),
                new Class<?>[] {PreparedStatement.class},
                (proxy, method, args) -> {
                    if ("executeUpdate".equals(method.getName())) {
                        int n = counter.incrementAndGet();
                        if (n <= failFirst) {
                            throw new SQLException("injected failure #" + n);
                        }
                        return invoke(real, method, args);
                    }
                    return invoke(real, method, args);
                });
    }

    private static Object invoke(Object target, java.lang.reflect.Method method, Object... args)
            throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (java.lang.reflect.InvocationTargetException e) {
            throw e.getCause() == null ? e : e.getCause();
        }
    }

    /** 独立只读连接（不走被测对象 —— 结构与行数是引擎的事实，测试必须自己看见）。 */
    private Connection openRaw() throws SQLException {
        return DriverManager.getConnection(
                "jdbc:sqlite:" + currentDbFile().toAbsolutePath());
    }

    /** 当前用例的数据目录由 @TempDir 注入到 getDataFolder 桩里；从这里反查库文件。 */
    private Path currentDbFile() {
        return plugin.getDataFolder().toPath().resolve("duel-stats-write-retry.db");
    }

    private int countRows() throws SQLException {
        return countRowsOn(currentDbFile().toFile());
    }

    private static int countRowsOn(File dbFile) throws SQLException {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dbFile.getAbsolutePath());
             ResultSet rs = c.createStatement().executeQuery(
                     "SELECT COUNT(*) FROM " + PREFIX + "duel_stats")) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private static boolean columnExists(File dbFile, String table, String column) throws SQLException {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dbFile.getAbsolutePath());
             ResultSet rs = c.createStatement().executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) {
                if (column.equals(rs.getString("name"))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean indexExists(File dbFile, String indexName) throws SQLException {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dbFile.getAbsolutePath());
             ResultSet rs = c.createStatement().executeQuery(
                     "SELECT name FROM sqlite_master WHERE type='index' AND name NOT LIKE 'sqlite_%'")) {
            while (rs.next()) {
                if (indexName.equals(rs.getString(1))) {
                    return true;
                }
            }
        }
        return false;
    }

    // ==================================================================
    // 日志捕获（照 DuelStatsReadFailureDirectionTest.startWarningCapture 的放开 level 手法）
    // ==================================================================

    /**
     * 开始收集 WARNING 日志。{@code @BeforeAll} 把 logger 关成 OFF 以免刷屏，而
     * {@code logger.level} <b>先于</b> handler 过滤，所以必须临时放开 level，
     * 否则 {@code LogRecord} 根本走不到 {@code Handler.publish}。
     */
    private List<String> startWarningCapture() {
        List<String> records = new ArrayList<>();
        Handler capture = new Handler() {
            @Override
            public void publish(LogRecord record) {
                if (record != null && record.getMessage() != null) {
                    records.add(record.getLevel() + " " + record.getMessage());
                }
            }

            @Override
            public void flush() {
                // 无需缓冲。
            }

            @Override
            public void close() {
                // 无需释放。
            }
        };
        Logger logger = plugin.getLogger();
        Level previousLevel = logger.getLevel();
        logger.setLevel(Level.WARNING);
        logger.addHandler(capture);
        // 本类每个用例只在 try/finally 或用例体内短暂捕获，这里注册到关闭钩子里
        // 由 finally 语义保证还原（T1/T4 用 try-with-resources 包裹、T7 用例内自还原）。
        Runnable restore = () -> {
            logger.removeHandler(capture);
            logger.setLevel(previousLevel);
            when(plugin.getLogger()).thenReturn(globalLogger);
        };
        restoreHandles.add(restore);
        return records;
    }

    /** 待还原的日志捕获器（@AfterEach 倒序执行，用例断言抛异常时也能卸干净）。 */
    private final List<Runnable> restoreHandles = new ArrayList<>();

    @AfterEach
    void detachLogHandlers() {
        for (int i = restoreHandles.size() - 1; i >= 0; i--) {
            restoreHandles.get(i).run();
        }
        restoreHandles.clear();
    }

    // ==================================================================
    // 源码解析小工具（与 TwoStateLegacyLintTest.methodBody 同向：括号配对，不数 "}"）
    // ==================================================================

    /** 取出以 {@code head} 开头的声明所在的方法体（到配对花括号为止）。 */
    private static String methodBody(String source, String head) {
        int start = source.indexOf(head);
        if (start < 0) {
            org.junit.jupiter.api.Assertions.fail(
                    "源码里找不到方法声明起始串：" + head + "（方法被改名时请同步本 lint）");
        }
        int brace = source.indexOf('{', start);
        if (brace < 0) {
            org.junit.jupiter.api.Assertions.fail("方法声明后找不到方法体起始 '{'：" + head);
        }
        int depth = 0;
        for (int i = brace; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return source.substring(brace, i + 1);
                }
            }
        }
        return org.junit.jupiter.api.Assertions.fail("方法体花括号未闭合：" + head);
    }
}
