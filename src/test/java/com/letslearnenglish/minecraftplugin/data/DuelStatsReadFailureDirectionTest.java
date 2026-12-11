package com.letslearnenglish.minecraftplugin.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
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
 * 决斗战绩的三态读（{@link DatabaseManager#getDuelStatsWithStatus}）——<b>失败方向</b>的
 * 真库证据。
 *
 * <h2>为什么必须有这个类</h2>
 * 两态版 {@code getDuelStats} 在 {@code SQLException} 分支 {@code return new DuelStats(0, 0)}，
 * 与「查过了、确实一场没赢过」<b>逐字节同形</b>且<b>不抛异常</b>。于是上游三层缓存
 * （PAPI 的值缓存 → 外层 30 秒占位符缓存 → PAPI 求值）读到的「已确认 0 胜」全是伪造的，
 * 而且会按确认值的 TTL 冻住 —— 计分板上会持续显示一个看起来完全可信的假结论。
 *
 * <h2>为什么失败路径用真库而不是 mock</h2>
 * {@code db.shutdown()} 之后 {@code getConnection()} 返回的不可用代理，其
 * {@code prepareStatement} <b>真的抛 SQLException</b>。这是一条不打桩、不反射、走生产代码
 * 的失败注入 —— 比 {@code thenReturn(DuelStatsRead.FAILED)} 强得多：后者是<b>自证桩</b>
 * （桩说什么就断言什么），完全抓不到「把 catch 分支写回 {@code present(0,0)}」这种退化。
 * 本类第 3 条用例是唯一能杀死那种退化的注入。
 *
 * <p>同理第 2 条用 {@code recordDuelResult} 造数而不是手写 INSERT：既绕开
 * {@code duel_date} / {@code created_at} 两个 NOT NULL 列，又能顺带证明两条 COUNT
 * 没有写反（胜场数与败场数各自对得上）。造数走的是幂等化后的 7 参签名（结算时刻
 * 快照：duelUid + duelDate + createdAt 一并传入）—— S2 的两条 COUNT 判别口径不变，
 * 每次调用都是新的随机 duelUid，不会命中唯一索引去重。
 */
@DisplayName("决斗战绩三态读 —— 失败方向必须可分辨")
class DuelStatsReadFailureDirectionTest {

    private static final String PREFIX = "lle_";
    private static final UUID PLAYER = UUID.fromString("00000000-0000-0000-0000-000000d0e501");
    private static final UUID OPPONENT = UUID.fromString("00000000-0000-0000-0000-000000d0e502");

    private static LetsLearnEnglish plugin;
    private static ConfigManager configManager;

    private DatabaseManager db;

    @BeforeAll
    static void createMocks() {
        plugin = mock(LetsLearnEnglish.class);
        configManager = mock(ConfigManager.class);
        Logger quiet = Logger.getLogger("DuelStatsReadFailureDirectionTest");
        quiet.setUseParentHandlers(false);
        quiet.setLevel(Level.OFF);
        when(plugin.getLogger()).thenReturn(quiet);
    }

    @BeforeEach
    void initRealDatabase(@TempDir Path dir) {
        FileConfiguration config = new YamlConfiguration();
        config.set("database.type", "sqlite");
        config.set("database.sqlite.filename", "duel-stats-read-failure.db");
        config.set("database.mysql.table-prefix", PREFIX);
        when(configManager.getMainConfig()).thenReturn(config);
        when(plugin.getDataFolder()).thenReturn(dir.toFile());

        db = new DatabaseManager(plugin, configManager);
        db.initialize();
        assertTrue(db.isSQLite(), "前置条件：必须走 SQLite 分支，否则本类的真库断言无意义");
    }

    @AfterEach
    void closeDatabase() {
        if (db != null) {
            db.shutdown();
        }
    }

    // ==================================================================
    // 1. 成功方向：空表与造好的数据都必须「已确认」
    // ==================================================================

    /**
     * 空表随机 UUID → 已确认的 {@code (0, 0)}。
     *
     * <p>这一条同时杀死两个方向的坏实现：① 用 {@code total() == 0} 判失败
     * （那会把「确实零胜」当成读失败）；② {@code readFailed} 恒 {@code true}
     * （那样三态就退化成「永远未知」，占位符再也不会显示任何数字）。
     */
    @Test
    @DisplayName("S1：空表随机 UUID → readFailed=false 且 (0,0)（0 是真值）")
    void emptyTableIsAConfirmedZero() {
        UUID neverPlayed = UUID.fromString("00000000-0000-0000-0000-00000d0e05ff");

        DatabaseManager.DuelStatsRead read = db.getDuelStatsWithStatus(neverPlayed);

        assertNotNull(read, "三态读永不为 null");
        assertFalse(read.readFailed(), "空表不是读失败 —— 0 是查过了的真值");
        assertNotNull(read.stats(), "已确认的结论必须带载荷");
        assertEquals(0, read.stats().wins());
        assertEquals(0, read.stats().losses());
    }

    /**
     * 用 {@code recordDuelResult} 造 3 胜 2 负 → 已确认的 {@code (3, 2)}。
     *
     * <p>判别力：两条 COUNT 若被写反（winner/loser 互换），本用例立刻红；构造点若把
     * 两个数错位传给 {@code present(wins, losses)}，也会红。
     */
    @Test
    @DisplayName("S2：造 3 胜 2 负 → readFailed=false 且 (3,2)（两条 COUNT 没写反）")
    void recordedResultsAreCountedOnBothSides() {
        for (int i = 0; i < 3; i++) {
            db.recordDuelResult(UUID.randomUUID(), PLAYER, OPPONENT, 5, 1,
                    java.time.LocalDate.now().toString(), System.currentTimeMillis());
        }
        for (int i = 0; i < 2; i++) {
            db.recordDuelResult(UUID.randomUUID(), OPPONENT, PLAYER, 5, 2,
                    java.time.LocalDate.now().toString(), System.currentTimeMillis());
        }

        DatabaseManager.DuelStatsRead read = db.getDuelStatsWithStatus(PLAYER);

        assertFalse(read.readFailed(), "库好好的，不该判成读失败");
        assertNotNull(read.stats());
        assertEquals(3, read.stats().wins(), "作为 winner 的行数");
        assertEquals(2, read.stats().losses(), "作为 loser 的行数");
        assertEquals(5, read.stats().total(), "total() 仍是纯加法");
    }

    // ==================================================================
    // 2. 失败方向：关库后必须 readFailed 且载荷为 null 且不抛
    // ==================================================================

    /**
     * <b>本类最重要的一条</b>：关库之后必须回 {@code readFailed=true}、载荷 {@code null}、
     * 且<b>不抛任何异常</b>。
     *
     * <p>判别力：把 catch 分支写回 {@code return DuelStatsRead.present(0, 0)} 是本轮最可能的
     * 退化（它让所有「成功」用例继续绿），而只有这条真库注入能抓到它。
     *
     * <p>顺序注意：{@code shutdown()} 与查询都抢 {@code connectionLock}，所以必须先关库再查询
     * —— 反过来会在已关闭的连接上跑语句，症状与本用例要钉的东西不同。
     */
    @Test
    @DisplayName("F1：db.shutdown() 之后 → readFailed=true、载荷 null、不抛")
    void readAfterShutdownReportsFailureInsteadOfFakeZero() {
        db.shutdown();

        DatabaseManager.DuelStatsRead read = db.getDuelStatsWithStatus(PLAYER);

        assertNotNull(read, "失败也必须回路记录，不得返回 null");
        assertTrue(read.readFailed(),
                "关库之后必须报读失败 —— 这正是两态版折叠掉的那一态。"
                        + "若这里是 false，说明 catch 分支又写回了 present(0,0)，"
                        + "「不知道」会重新变成「确实一场没赢过」");
        assertNull(read.stats(),
                "失败态载荷必须是 null（不是 (0,0)）—— (0,0) 与「确实零胜」逐字节同形，"
                        + "任何漏判 readFailed() 的解引用都会静默复活本轮要修的缺陷");
    }

    /**
     * 失败仍必须有 WARNING 日志 —— 这是全链路唯一的第一手失败信号。
     *
     * <p>上游 {@code LLEPapiExpansion.loadDuelWinsIntoCache} 刻意不记第二份，正是因为这一条
     * 存在。删掉它等于让失败静默，那时「计分板为什么一直是空的」就无从诊断了。
     */
    @Test
    @DisplayName("F2：读失败仍在 logger 上留一条 'Failed to get duel stats for ' WARNING")
    void readFailureIsStillLogged() {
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
        // @BeforeAll 把全局 logger 关成 OFF 以免其它用例刷屏；这里必须临时放开，
        // 否则 LogRecord 根本不会走到 Handler.publish（logger.level 先于 handler 过滤）。
        Level previousLevel = logger.getLevel();
        logger.setLevel(Level.WARNING);
        logger.addHandler(capture);
        try {
            db.shutdown();
            db.getDuelStatsWithStatus(PLAYER);
        } finally {
            logger.removeHandler(capture);
            logger.setLevel(previousLevel);
        }

        assertTrue(records.stream().anyMatch(r -> r.contains("Failed to get duel stats for ")),
                "失败时没有留下 'Failed to get duel stats for ' 这条 WARNING。"
                        + "它是全链路唯一的第一手失败信号（上游刻意不记第二份），"
                        + "删掉它等于让「计分板一直是空」这件事无从诊断。实际日志：" + records);
    }

    // ==================================================================
    // 3. no-row 分支：COUNT(*) 居然没返回行 → 必须按失败处理，不许猜 0
    // ==================================================================

    /**
     * <b>两条 no-row 分支各自的判别证据</b>：{@code rs.next() == false} 时必须回
     * {@code readFailed=true}，而不是把该列猜成 {@code 0}。
     *
     * <h2>为什么必须单独造这个注入</h2>
     * 真 SQLite 的 {@code SELECT COUNT(*)} 恒返回一行，所以上面 S1/S2/F1 三条
     * <b>永远走不进</b> {@code !rs.next()} 分支；而 {@code shutdown()} 的不可用代理在
     * {@code prepareStatement} 就抛 {@code SQLException}，也到不了那里。也就是说：
     * 把这两个分支的体换成 {@code wins = 0;} / {@code losses = 0;}，在真实驱动上不会有
     * 任何用例变红 —— 而那种退化恰恰会产生 {@code present(0, losses)} +
     * {@code readFailed=false} 这种<b>部分伪造值</b>，正是本轮要消灭的那类缺陷。
     *
     * <h2>为什么断言日志文案而不是只断言返回值</h2>
     * 返回值 {@code FAILED} 有多条来源（catch 分支、另一条 COUNT 的 no-row）。逐条断言
     * 「Duel win count / Duel loss count returned no row」这句话，才能证明<b>具体是哪一个
     * 分支</b>被执行了。副作用是：把这两段日志整段删掉也会红，那正是我们要的（它是这条
     * 分支唯一的可诊断信号）。
     */
    @Test
    @DisplayName("N1：win 的 COUNT 返回无行 → readFailed、载荷 null、且记的是 win 那条文案")
    void noRowFromWinCountIsTreatedAsFailure() throws Exception {
        installNoRowInjection(true, false);

        List<String> records = startWarningCapture();

        DatabaseManager.DuelStatsRead read = db.getDuelStatsWithStatus(PLAYER);

        assertTrue(read.readFailed(), "COUNT 没返回行必须报读失败 —— 猜 0 就是这个 bug 本身");
        assertNull(read.stats(), "失败态不得带载荷（尤其不得带 present(0, ...) 这种部分伪造值）");
        assertTrue(records.stream().anyMatch(r -> r.contains("Duel win count returned no row")),
                "win 侧的 no-row 分支没有被执行到（或日志被删了）。实际日志：" + records);
        assertFalse(records.stream().anyMatch(r -> r.contains("Duel loss count returned no row")),
                "第一条 COUNT 已经 no-row，不该继续去跑第二条 —— 说明提前返回被删了");
    }

    /**
     * loss 侧的 no-row：<b>win 侧必须成功</b>，这样才排除了「整条链路都坏所以随便红」。
     *
     * <p>判别力：把 loss 分支改成 {@code losses = 0;} 会得到
     * {@code present(3, 0) + readFailed=false} —— 一个<b>看起来完全正常</b>的战绩，
     * 而玩家其实输了 2 场。只有本用例能抓到它。
     */
    @Test
    @DisplayName("N2：loss 的 COUNT 返回无行 → readFailed，且不得折成 present(3, 0)")
    void noRowFromLossCountIsTreatedAsFailure() throws Exception {
        installNoRowInjection(false, true);

        List<String> records = startWarningCapture();

        DatabaseManager.DuelStatsRead read = db.getDuelStatsWithStatus(PLAYER);

        assertTrue(read.readFailed(), "loss 侧 no-row 也必须报读失败");
        assertNull(read.stats(),
                "这里若拿到 present(3, 0)，就是一个 readFailed=false 的部分伪造战绩 —— "
                        + "玩家实际输了 2 场，却会看到 100% 胜率");
        assertTrue(records.stream().anyMatch(r -> r.contains("Duel loss count returned no row")),
                "loss 侧的 no-row 分支没有被执行到。实际日志：" + records);
    }

    /**
     * 把 {@code connection} 换成「转发一切、只对 {@code duel_stats} 的 COUNT 结果集动手脚」
     * 的代理，从而让生产代码真的走进 {@code !rs.next()}。
     *
     * <p>手法照 {@code DailyCapCasRetryTest.wrapConnection}：两层 {@link Proxy}，
     * 连接层只拦 {@code prepareStatement}，语句层只拦目标 SQL 的 {@code executeQuery}。
     * 其余方法一律委托给真连接 —— 本类其余用例照旧跑真库。
     *
     * @param swallowWinRow  {@code true} = win 的 COUNT 返回空结果集
     * @param swallowLossRow {@code true} = loss 的 COUNT 返回空结果集
     */
    private void installNoRowInjection(boolean swallowWinRow, boolean swallowLossRow)
            throws Exception {
        Connection real = db.getConnection();
        // 让 win 侧在「不吞」时返回一个真实数字，确保 loss 用例里 win 段是成功的。
        seedDuelRows();
        Connection proxied = (Connection) Proxy.newProxyInstance(
                DatabaseManager.class.getClassLoader(),
                new Class<?>[] {Connection.class},
                (proxy, method, args) -> {
                    Object result = invoke(real, method, args);
                    if (result instanceof PreparedStatement
                            && "prepareStatement".equals(method.getName())
                            && args != null && args.length > 0 && args[0] instanceof String) {
                        String sql = (String) args[0];
                        boolean isWinCount = sql.contains("duel_stats")
                                && sql.contains("winner_uuid = ?");
                        boolean isLossCount = sql.contains("duel_stats")
                                && sql.contains("loser_uuid = ?");
                        boolean swallow = (isWinCount && swallowWinRow)
                                || (isLossCount && swallowLossRow);
                        return wrapStatement((PreparedStatement) result, swallow);
                    }
                    return result;
                });
        java.lang.reflect.Field f = DatabaseManager.class.getDeclaredField("connection");
        f.setAccessible(true);
        f.set(db, proxied);
    }

    /** 造真数据（3 胜 2 负），让「不吞」的那一侧 COUNT 返回一个真实数字。 */
    private void seedDuelRows() {
        for (int i = 0; i < 3; i++) {
            db.recordDuelResult(UUID.randomUUID(), PLAYER, OPPONENT, 5, 1,
                    java.time.LocalDate.now().toString(), System.currentTimeMillis());
        }
        for (int i = 0; i < 2; i++) {
            db.recordDuelResult(UUID.randomUUID(), OPPONENT, PLAYER, 5, 2,
                    java.time.LocalDate.now().toString(), System.currentTimeMillis());
        }
    }

    private PreparedStatement wrapStatement(PreparedStatement real, boolean swallowRow) {
        return (PreparedStatement) Proxy.newProxyInstance(
                DatabaseManager.class.getClassLoader(),
                new Class<?>[] {PreparedStatement.class},
                (proxy, method, args) -> {
                    if (swallowRow && "executeQuery".equals(method.getName())) {
                        // 刻意<b>不</b>先跑真查询：目标就是让 driver 交不出行来，
                        // 而 COUNT(*) 在真库上恒返回一行，先跑再丢弃只会白开一个 ResultSet
                        // 又多一条要 close 的路径。
                        return emptyResultSet();
                    }
                    return invoke(real, method, args);
                });
    }

    /** 一个「一行都没有」的 {@code ResultSet}：{@code next()} 恒 false。 */
    private static ResultSet emptyResultSet() {
        return (ResultSet) Proxy.newProxyInstance(
                DatabaseManager.class.getClassLoader(),
                new Class<?>[] {ResultSet.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "next" -> false;
                    case "close" -> null;
                    case "isClosed" -> false;
                    case "toString" -> "EmptyResultSet";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> throw new SQLException(
                            "EmptyResultSet 不该被调用到 " + method.getName());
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

    /**
     * 开始收集 WARNING 日志；返回的列表随用例体增长，卸载由 {@link #detachLogHandlers()}
     * 在 {@code @AfterEach} 里完成（用例抛异常时也能卸干净）。
     *
     * <p>{@code @BeforeAll} 把 logger 关成 OFF 以免其它用例刷屏，而 {@code logger.level}
     * <b>先于</b> handler 过滤，所以这里必须临时放开 level，否则 {@code LogRecord} 根本
     * 走不到 {@code Handler.publish}。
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
        captureHandles.add(() -> {
            logger.removeHandler(capture);
            logger.setLevel(previousLevel);
        });
        return records;
    }

    /** 用例结束时统一卸载日志捕获器（@AfterEach 里倒序执行）。 */
    private final List<Runnable> captureHandles = new ArrayList<>();

    @AfterEach
    void detachLogHandlers() {
        for (int i = captureHandles.size() - 1; i >= 0; i--) {
            captureHandles.get(i).run();
        }
        captureHandles.clear();
    }

    // ==================================================================
    // 4. 旧符号已删除
    // ==================================================================

    /**
     * 把「旧的两态方法已删除」做成<b>可执行断言</b>，而不是一条墓碑注释。
     *
     * <p>与 {@code TwoStateLegacyLintTest} 的「编译错误比任何断言都硬」同向：反射在这里
     * 只是为了让这条事实能被测试报告出来 —— 有人把方法加回来时，本用例先红。
     */
    @Test
    @DisplayName("R1：旧的两态 getDuelStats(UUID) 已不可反射取得")
    void legacyTwoStateReadIsGone() {
        assertThrows(NoSuchMethodException.class,
                () -> DatabaseManager.class.getMethod("getDuelStats", UUID.class),
                "两态 getDuelStats(UUID) 又回来了 —— 它把读失败折成 (0,0) 且不抛异常，"
                        + "与「确实一场没赢过」逐字节同形。唯一正确用法是 "
                        + "getDuelStatsWithStatus 并显式区分 readFailed。");
    }
}
