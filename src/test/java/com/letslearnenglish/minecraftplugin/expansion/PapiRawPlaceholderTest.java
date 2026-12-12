package com.letslearnenglish.minecraftplugin.expansion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.bukkit.OfflinePlayer;
import org.bukkit.Server;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitScheduler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.letslearnenglish.minecraftplugin.LetsLearnEnglish;
import com.letslearnenglish.minecraftplugin.config.ConfigManager;
import com.letslearnenglish.minecraftplugin.core.achievement.Achievement;
import com.letslearnenglish.minecraftplugin.core.achievement.AchievementManager;
import com.letslearnenglish.minecraftplugin.core.word.ReviewScheduler;
import com.letslearnenglish.minecraftplugin.core.word.WordManagerImpl;
import com.letslearnenglish.minecraftplugin.data.DatabaseManager;
import com.letslearnenglish.minecraftplugin.data.PlayerDataStore;
import com.letslearnenglish.minecraftplugin.util.MessageUtil;

/**
 * R-48：PlaceholderAPI 扩展的<b>纯数字占位符</b>（{@code _raw} 别名族 + 新增占位符）。
 *
 * <h2>为什么需要单独一套用例</h2>
 * 本扩展原有的 {@code %lle_accuracy%}（{@code "75.0%"}）与 {@code %lle_achievements%}
 * （{@code "3/22"}）对<b>人</b>是可读的，对<b>机器</b>是废的：AJLeaderboards 的文档
 * 原话是「it just needs to have a PAPI placeholder that returns a number」，
 * 而 {@code Integer.parseInt("3/22")} / {@code Double.parseDouble("75.0%")} 都会抛
 * {@code NumberFormatException}。于是排行榜 / 权限组 / 条件事件这三类插件全都用不了
 * 这个插件最核心的两个成绩指标 —— 而这个缺陷在游戏内<b>完全看不出来</b>，
 * 只会在别人的插件里表现为「排行榜永远是空的」。
 *
 * <h2>本类钉住的三条不变量</h2>
 * <ol>
 *   <li><b>可解析性</b>：{@code _raw} 的输出必须能被 {@code Double.parseDouble} /
 *       {@code Integer.parseInt} 直接吃掉。这是「第三方能不能用」的唯一真实判据，
 *       不是「字符串看起来像数字」。</li>
 *   <li><b>locale 无关</b>：德语/法语默认 locale 下 {@code String.format("%.1f", 75.0)}
 *       产出 {@code "75,0"}，那个字符串在任何 locale 的 {@code parseDouble} 下都失败。
 *       故必须在 {@code Locale.GERMANY} 下跑一遍（R22-D11 在 {@code accuracy} 上踩过）。</li>
 *   <li><b>同门隐私</b>：{@code _raw} 与它的带符号原名是<b>同一份信息</b>。若只挡住
 *       {@code accuracy} 而漏掉 {@code accuracy_raw}，玩家关掉 showResults 后
 *       他人仍能从计分板读到他的正确率 —— 这是<b>绕过隐私保护</b>，不是格式问题。</li>
 * </ol>
 *
 * <h2>为什么不用「断言常量为 true」的写法</h2>
 * 本仓历史上多次出现「假绿」测试：用例自己复刻了生产代码的错误假设，于是永远绿。
 * 这里的每条断言都<b>真的调用</b> {@code onRequest} / {@code onPlaceholderRequest}
 * （即第三方插件实际走的入口），或<b>真的读</b>生产类的私有静态集合
 * （{@link #gatedSet()}），不存在「测试自己的替身对自己点头」的可能。
 *
 * <h2>调度器就地收集</h2>
 * {@code runTaskAsynchronously} 默认收进 {@link #asyncTasks} 由用例显式放行 ——
 * 真实线程池会让「第一轮是空串、补读之后才是数字」这个三态不可观测。
 */
@DisplayName("R-48：PAPI 纯数字占位符（_raw 别名 / duel_wins / review_due）")
class PapiRawPlaceholderTest {

    private static final UUID TARGET_ID = UUID.fromString("44444444-4444-4444-4444-444444444444");
    private static final UUID VIEWER_ID = UUID.fromString("55555555-5555-5555-5555-555555555555");

    /** 与 messages/zh.yml 的 {@code placeholder.private} 一致。 */
    private static final String PRIVATE = "已隐藏";

    /**
     * R-49：{@code %lle_review_due%} 的「未知」返回值。与生产常量同值，但<b>不从生产类
     * 反射读</b>：这里要钉的是「未知显示成空串」这个行为，值本身就是断言的一部分。
     */
    private static final String REVIEW_DUE_UNKNOWN = "";

    private LetsLearnEnglish plugin;
    private PlayerDataStore store;
    private DatabaseManager db;
    private ConfigManager configManager;
    private MessageUtil messages;
    private AchievementManager achievements;
    private Server server;
    private BukkitScheduler scheduler;

    private OfflinePlayer offlineTarget;
    private Player target;
    private Player viewer;

    private PlayerDataStore.ProfileSettings profileSettings;
    private PlayerDataStore.PlayerStats stats;

    private final List<Runnable> asyncTasks = new ArrayList<>();
    private boolean runInline;

    private Locale previousDefaultLocale;
    private LLEPapiExpansion expansion;

    /** E 组（PAPI 三态化）用的 JDBC 链桩：longest_streak 直查列走真实仓储。 */
    private Connection connection;
    private PreparedStatement statement;
    private ResultSet resultSet;

    @BeforeEach
    void setUp() throws Exception {
        previousDefaultLocale = Locale.getDefault();
        // 断言必须与开发机默认 locale 无关；个别用例会自己改成 GERMANY（见方言用例）。
        Locale.setDefault(Locale.ROOT);
        asyncTasks.clear();
        runInline = false;

        plugin = mock(LetsLearnEnglish.class);
        store = mock(PlayerDataStore.class);
        db = mock(DatabaseManager.class);
        configManager = mock(ConfigManager.class);
        messages = mock(MessageUtil.class);
        achievements = mock(AchievementManager.class);
        server = mock(Server.class);
        scheduler = mock(BukkitScheduler.class);

        java.util.logging.Logger quietLogger =
                java.util.logging.Logger.getLogger("PapiRawPlaceholderTest");
        quietLogger.setLevel(java.util.logging.Level.OFF);

        when(plugin.getLogger()).thenReturn(quietLogger);
        when(plugin.getDatabaseManager()).thenReturn(db);
        when(plugin.getPlayerDataStore()).thenReturn(store);
        when(plugin.getMessageUtil()).thenReturn(messages);
        when(plugin.getAchievementManager()).thenReturn(achievements);
        when(plugin.getServer()).thenReturn(server);
        when(server.getScheduler()).thenReturn(scheduler);

        when(scheduler.runTaskAsynchronously(any(Plugin.class), any(Runnable.class))).thenAnswer(inv -> {
            Runnable task = inv.getArgument(1);
            if (runInline) {
                task.run();
            } else {
                asyncTasks.add(task);
            }
            return null;
        });

        // 语言回落：mainConfig 为 null → 一律 "zh"（离线目标的既有分支）。
        when(plugin.getConfigManager()).thenReturn(configManager);
        when(configManager.getMainConfig()).thenReturn(null);
        when(plugin.getPlayerLanguage(any(Player.class))).thenReturn("zh");

        when(messages.getMessage("placeholder.private")).thenReturn(PRIVATE);
        when(messages.getPlayerMessage(any(Player.class), eq("placeholder.private")))
                .thenReturn(PRIVATE);

        // 隐私默认 = 新玩家默认值（showResults / showInSquare 均 true）。
        profileSettings = new PlayerDataStore.ProfileSettings();
        when(store.loadProfileSettingsForDisplay(any(UUID.class))).thenReturn(profileSettings);

        // 3 对 1 错 = 75.0%，与 accuracy 系列用例同一份夹具。
        stats = new PlayerDataStore.PlayerStats();
        stats.setScore(100L);
        stats.addCorrect(3);
        stats.addIncorrect(1);
        stats.setSessions(2);
        when(store.getPlayerStats(any(UUID.class))).thenReturn(stats);

        // 成就解锁数：3（与 stats 一样是基准夹具，个别用例会自己覆盖）。
        // PAPI 三态化：桩换三态 IfKnown —— 不换的话 mock 默认返回 null → 空串，
        // A3/C1 等断言会因「桩遗漏」而红（自检信号，别把期望改成空串来迁就）。
        when(achievements.getUnlockedCountIfKnown(TARGET_ID)).thenReturn(3);

        offlineTarget = offlinePlayer(TARGET_ID);
        target = onlinePlayer(TARGET_ID);
        viewer = onlinePlayer(VIEWER_ID);

        connection = mock(Connection.class);
        statement = mock(PreparedStatement.class);
        resultSet = mock(ResultSet.class);

        expansion = new LLEPapiExpansion(plugin);
    }

    @AfterEach
    void tearDown() {
        Locale.setDefault(previousDefaultLocale);
    }

    // ---------------------------------------------------------------- helpers

    private Player onlinePlayer(UUID id) {
        Player p = mock(Player.class);
        when(p.getUniqueId()).thenReturn(id);
        when(p.isOnline()).thenReturn(true);
        when(p.getPlayer()).thenReturn(p);
        return p;
    }

    private OfflinePlayer offlinePlayer(UUID id) {
        OfflinePlayer p = mock(OfflinePlayer.class);
        when(p.getUniqueId()).thenReturn(id);
        when(p.isOnline()).thenReturn(false);
        return p;
    }

    /** 第三方插件走的最常见入口（PAPI 只回传 target）。 */
    private String plain(String params) {
        return expansion.onRequest(offlineTarget, params);
    }

    /** 关系型入口的本人视角：{@code %rel_lle_<params>%}，viewer == target。 */
    private String self(String params) {
        return expansion.onPlaceholderRequest(target, target, params);
    }

    /** 关系型入口的他人视角：viewer != target。 */
    private String other(String params) {
        return expansion.onPlaceholderRequest(viewer, target, params);
    }

    private void drainAsync() {
        List<Runnable> pending = new ArrayList<>(asyncTasks);
        asyncTasks.clear();
        pending.forEach(Runnable::run);
    }

    /**
     * 反射读生产类的私有 {@code RESULTS_GATED}。
     *
     * <p>这里读的是<b>生产类本身的静态字段</b>（不是测试自己抄的一份名单），
     * 所以断言「某个键在集合里」检验的是真实门禁配置。字段改名会立即报错。
     */
    @SuppressWarnings("unchecked")
    private Set<String> gatedSet() throws Exception {
        Field f = LLEPapiExpansion.class.getDeclaredField("RESULTS_GATED");
        f.setAccessible(true);
        return (Set<String>) f.get(null);
    }

    // ================================================ A. _raw 的可解析性

    @Test
    @DisplayName("A1：accuracy_raw 是能 Double.parseDouble 的纯数字，且与 accuracy 同值")
    void accuracyRawIsParseableAndAgreesWithSignedForm() {
        String raw = plain("accuracy_raw");
        assertNotNull(raw, "accuracy_raw 是已知占位符 → 不该返回 null（那是「不归我管」的契约）");

        // 真实判据：第三方插件就是这么消费它的。抛 NumberFormatException 即失败。
        double parsed = Double.parseDouble(raw);
        assertEquals(75.0, parsed, 0.05,
                "3 对 1 错 = 75.0%；实际 raw = \"" + raw + "\"");

        // 与带符号原名同值 —— 防止两个分支各自漂移（一个改了公式另一个没改）。
        String signed = plain("accuracy");
        double signedValue = Double.parseDouble(signed.replace("%", ""));
        assertEquals(signedValue, parsed, 0.05,
                "accuracy_raw (" + raw + ") 与 accuracy (" + signed
                        + ") 必须是同一份数据的两种格式，不能各自算一套");
    }

    @Test
    @DisplayName("A2：零答题时 accuracy_raw 是 \"0.0\"（不是 NaN / Infinity / 空串）")
    void accuracyRawHandlesZeroAnswers() {
        PlayerDataStore.PlayerStats empty = new PlayerDataStore.PlayerStats();
        when(store.getPlayerStats(any(UUID.class))).thenReturn(empty);

        String raw = plain("accuracy_raw");
        assertEquals("0.0", raw,
                "从没答过题 = 正确率无定义。返空串会让数值型排行榜把该玩家整行丢掉；"
                        + "\"0.0\" 与 accuracy 的 \"0.0%\" 同口径");
        assertEquals(0.0, Double.parseDouble(raw), 0.0);
    }

    @Test
    @DisplayName("A3：achievements_raw 是能 Integer.parseInt 的纯整数，且与 achievements 的分子一致")
    void achievementsRawIsParseableAndMatchesNumerator() {
        // PAPI 三态化：桩换三态 IfKnown。
        when(achievements.getUnlockedCountIfKnown(TARGET_ID)).thenReturn(3);

        String raw = plain("achievements_raw");
        assertNotNull(raw, "achievements_raw 是已知占位符 → 不该返回 null");
        assertEquals(3, Integer.parseInt(raw),
                "解锁数本身；实际 raw = \"" + raw + "\"");

        // 两个占位符必须读同一个来源：分母来自 Achievement.values().length，
        // 这里只钉分子一致，免得用例把「22」硬编码成第二个真相源。
        String signed = plain("achievements");
        String numerator = signed.substring(0, signed.indexOf('/'));
        assertEquals(raw, numerator,
                "achievements_raw (" + raw + ") 必须等于 achievements (\"" + signed
                        + "\") 的分子 —— 否则两个占位符在互相矛盾");
        assertEquals(Achievement.values().length + "",
                signed.substring(signed.indexOf('/') + 1),
                "分母仍是成就总数（口径未改动）");
    }

    @Test
    @DisplayName("A5：accuracy_raw 的输出无后缀、无逗号（第三方 parse 的前提）")
    void accuracyRawHasNoSuffixOrComma() {
        // 满分边界先跑：它同时把「后缀"%"」与「逗号小数点」两种失效形态都暴露出来。
        // 注意每次换夹具后必须清外层 30s 缓存，否则第二次取值命中的是上一次的结果 ——
        // 本仓历史上正是这种「忘了清缓存」让用例变成空断言。
        PlayerDataStore.PlayerStats perfect = new PlayerDataStore.PlayerStats();
        perfect.addCorrect(10);
        when(store.getPlayerStats(any(UUID.class))).thenReturn(perfect);
        assertEquals("100.0", plain("accuracy_raw"), "10 对 0 错 = 100.0（无百分号）");

        clearOuterCache();
        when(store.getPlayerStats(any(UUID.class))).thenReturn(stats);

        String raw = plain("accuracy_raw");
        assertEquals("75.0", raw, "3 对 1 错 = 75.0");
        assertFalse(raw.contains("%"), "raw 不能带百分号 —— 那是 accuracy 的职责");
        assertFalse(raw.contains(","), "raw 不能有逗号 —— 逗号小数点会毁掉任何 locale 的解析");
        assertFalse(raw.isBlank(), "raw 不能是空/空白串 —— 数值型排行榜会丢行");
        Double.parseDouble(raw);
    }

    @Test
    @DisplayName("A4：所有纯数字占位符都能被 parse —— 这是「第三方能不能用」的唯一判据")
    void everyNumericPlaceholderParses() {
        when(db.getDuelStatsWithStatus(TARGET_ID)).thenReturn(DatabaseManager.DuelStatsRead.present(2, 1));
        // 让补读就地执行，好在同一个用例里观察到「空串 → 数字」的全过程
        // （若挂起异步任务，duel_wins 永远是空串，这条断言就失去意义）。
        runInline = true;

        // 逐个真的 parse 一遍。任何一个是 "%" / "/22" / 带逗号的小数都会在这里炸。
        Double.parseDouble(plain("accuracy_raw"));
        Integer.parseInt(plain("achievements_raw"));

        // duel_wins 是唯一带「还不知道」状态的：首轮空串，补读跑完后才是纯整数。
        assertEquals("", plain("duel_wins"), "首轮在途 → 空串（不是 0）");
        assertEquals(2, Integer.parseInt(plain("duel_wins")),
                "已确认的胜场数（含真实的 0）必须是一个纯整数");
    }

    // ================================================ B. Locale 无关

    @Test
    @DisplayName("B1：德语 locale 下 accuracy_raw 仍是 \"75.0\"（不是 \"75,0\"）")
    void accuracyRawIsLocaleIndependent() {
        // 修复前的形状：String.format("%.1f") 在 de_DE 下给出 "75,0"。
        // 那个字符串在 Double.parseDouble 下是 NumberFormatException ——
        // 也就是说漏掉 Locale.ROOT 时这个占位符会**彻底失效**，而不只是显示难看。
        Locale.setDefault(Locale.GERMANY);
        String raw = plain("accuracy_raw");
        assertEquals("75.0", raw,
                "raw 必须显式 Locale.ROOT；漏掉时德语环境给出 \"75,0\"，"
                        + "任何 locale 的 Double.parseDouble 都会抛异常");
        assertEquals(75.0, Double.parseDouble(raw), 0.0);

        Locale.setDefault(Locale.FRANCE);
        assertEquals("75.0", plain("accuracy_raw"), "法语 locale 同德语（逗号小数点）");
    }

    @Test
    @DisplayName("B2：德语 locale 下 accuracy 仍是 \"75.0%\"（R22-D11 未回退）")
    void accuracySignedFormStaysLocaleIndependent() {
        Locale.setDefault(Locale.GERMANY);
        assertEquals("75.0%", plain("accuracy"),
                "这是 R22-D11 原本就钉住的行为，本次改动不该让它回退");
    }

    // ================================================ C. 隐私门（真缺陷所在）

    @Test
    @DisplayName("C1：showResults=false 时 _raw 别名必须与带符号原名同门（否则绕过隐私）")
    void rawAliasesFollowTheResultsGate() {
        profileSettings.setShowResults(false);

        // 直接进入「目标已隐藏结果」的状态断言。不先跑一遍公开态再翻开关：
        // 那样外层 30s 缓存会留下公开值，必须靠反射清缓存才能让本用例有效 ——
        // 而「忘了清缓存 → 用例永远是绿的」正是本仓反复踩过的假绿形状。
        // 「公开态能读到真值」由 A1/A3 单独覆盖，两个方向各有各的用例。
        assertEquals(PRIVATE, other("accuracy_raw"),
                "玩家关掉 showResults 后，他人不得再通过 %lle_accuracy_raw% 读到他的正确率。"
                        + "_raw 与 accuracy 是同一份信息，只是格式不同 —— "
                        + "漏掉它就是一条真实可用的隐私旁路");
        assertEquals(PRIVATE, other("achievements_raw"),
                "同上：%lle_achievements_raw% 必须与 %lle_achievements% 同门");
        assertEquals(PRIVATE, other("duel_wins"),
                "决斗胜场是答题成绩的直接产物；产品内先例是他人主页在 hideResults 时"
                        + "整块战绩行不渲染（DuelStatsText）");
        assertEquals(PRIVATE, other("review_due"),
                "待复习词数属学习档案（同 words 一族）。R-49 之后它返回真实词数，"
                        + "这道门因此从「预防」变成「当下生效」—— 漏了就是真实旁路");

        // 对照：带符号原名同样被挡 —— 证明两个格式走的是同一道门，不是各判一遍。
        assertEquals(PRIVATE, other("accuracy"), "对照：accuracy 本来就在集合里");
        assertEquals(PRIVATE, other("achievements"), "对照：achievements 本来就在集合里");

        // 反向：把开关改回公开并清掉外层缓存后，_raw 必须立刻恢复真值。
        // 这一半证明上面那些 PRIVATE 是「门禁生效」而不是「值本来就是空的」——
        // 没有它，一个恒返回隐私文案的坏实现也能让本用例变绿。
        profileSettings.setShowResults(true);
        clearOuterCache();
        assertEquals("75.0", other("accuracy_raw"), "开关改回公开后必须恢复真值");
        assertEquals("3", other("achievements_raw"));
    }

    @Test
    @DisplayName("C2：本人视角穿过隐私门（修法不能把功能砍掉）")
    void rawAliasesAreReadableByTheOwner() {
        profileSettings.setShowResults(false);
        profileSettings.setShowInSquare(false);

        assertEquals("75.0", self("accuracy_raw"),
                "本人必须永远读得到自己的正确率；被自己挡住说明门禁接错了层");
        assertEquals("3", self("achievements_raw"));
    }

    @Test
    @DisplayName("C3：_raw 必须真的在 RESULTS_GATED 里（读生产类的静态集合，不是测试自己抄的名单）")
    void rawAliasKeysAreRegisteredInTheGateSet() throws Exception {
        Set<String> gated = gatedSet();

        assertTrue(gated.contains("accuracy_raw"),
                "accuracy_raw 不在 RESULTS_GATED 里 —— 门禁遍历的是这个集合，"
                        + "漏登记等于「代码写了隐私门，但这个键永远走不进去」。当前集合：" + gated);
        assertTrue(gated.contains("achievements_raw"),
                "achievements_raw 不在 RESULTS_GATED 里。当前集合：" + gated);
        assertTrue(gated.contains("duel_wins"),
                "duel_wins 不在 RESULTS_GATED 里。当前集合：" + gated);
        assertTrue(gated.contains("review_due"),
                "review_due 不在 RESULTS_GATED 里 —— 它现在返回真实词数（R-49）后，"
                        + "漏登记就是一条「他人能从计分板读到你看过多少词、进度到哪」的"
                        + "隐私旁路。当前集合：" + gated);

        // 反向锚点：签到连击是「活跃度」不是「学习成绩」，必须仍然不在集合里。
        // 没有这条，上面几条可以靠「无脑把所有键都塞进去」满足 —— 而那会把
        // 「有没有每天来」也遮住，属过度隐藏。
        assertFalse(gated.contains("streak"),
                "签到连击刻意不入集合（见类内注释）：它不透露任何答题对错。"
                        + "若它出现在这里，说明有人为了让本用例变绿而把整个 switch 塞进集合了");
    }

    // ================================================ D. 新占位符的取值口径

    @Test
    @DisplayName("D1：duel_wins 首轮空串、补读后是胜场数（主线程不碰 DB）")
    void duelWinsIsBackfilledAsynchronously() {
        when(db.getDuelStatsWithStatus(TARGET_ID)).thenReturn(DatabaseManager.DuelStatsRead.present(4, 2));

        assertEquals("", plain("duel_wins"),
                "未命中必须是空串，不是 \"0\" —— 0 是「确实一场没赢过」的已确认结论，"
                        + "用它冒充「还没读到」等于发布一条编造的事实");
        assertEquals(1, asyncTasks.size(), "未命中应恰好排一次异步补读");

        drainAsync();
        assertEquals("4", plain("duel_wins"), "补读完成后拿到真实胜场数（不含败场）");
    }

    @Test
    @DisplayName("D2：duel_wins 在途窗口内只排一次读（计分板每秒刷新不会堆查询）")
    void duelWinsLoadIsDeduplicated() {
        when(db.getDuelStatsWithStatus(TARGET_ID)).thenReturn(DatabaseManager.DuelStatsRead.present(1, 0));

        for (int i = 0; i < 5; i++) {
            assertEquals("", plain("duel_wins"), "在途窗口内一律空串");
        }
        assertEquals(1, asyncTasks.size(),
                "同一玩家的 5 次刷新只能排 1 次读 —— 否则挂 20 人的计分板会把"
                        + "异步池堆满 duel_stats 的 COUNT 查询");
    }

    @Test
    @DisplayName("D3：duel_wins 确认 0 胜时输出 \"0\" 而不是空串（0 是结论，未知才是空串）")
    void confirmedZeroWinsRendersZero() {
        // runInline 必须先设：首个取值本身就是「未命中 → 排任务」，排的那个任务
        // 就地跑完才能让第二轮看到结论。顺序反过来会让首轮的空串被外层缓存冻住。
        runInline = true;
        when(db.getDuelStatsWithStatus(TARGET_ID)).thenReturn(DatabaseManager.DuelStatsRead.present(0, 0));

        assertEquals("", plain("duel_wins"), "首轮在途 → 空串");
        assertEquals("0", plain("duel_wins"),
                "查过了、确实一场没赢 —— 这是确定性结论，必须显示 0。"
                        + "返空串会让「零胜玩家」在排行榜上一直缺行");

        // 确认值的 TTL 必须落在 30 秒那一档 —— 这是 D4 的退避 TTL 断言的镜像。
        // 没有这一条的话，把 finally 里的三元式写成无条件用退避 TTL（成功也走 15 秒）
        // 不会有任何测试变红：D4 只断言失败方向落在 15 秒区间，两条 COUNT 从每人 30 秒
        // 一次变成 15 秒一次这件事对测试完全不可见。计分板刷新是主要触发源，正是
        // loadDuelWinsIntoCache 注释里点名要防的那件事。
        Object confirmedEntry = duelWinsCacheEntries().get(TARGET_ID);
        assertNotNull(confirmedEntry, "确认值必须留在内层缓存里");
        assertEquals(0, readField(confirmedEntry, "value"), "缓存里必须是已确认的 0（不是 null）");
        long confirmedTtl = ((Long) readField(confirmedEntry, "expiresAt")) - System.currentTimeMillis();
        assertTrue(confirmedTtl > 15_000L && confirmedTtl <= 30_000L,
                "已确认值的 TTL 必须是 30 秒那一档，实际剩余 " + confirmedTtl + "ms。"
                        + "落在 15 秒那一档说明 finally 的三元式被写成了无条件退避 —— "
                        + "表现是 duel_stats 的两条 COUNT 查询量翻倍，而所有用例仍全绿");
    }

    @Test
    @DisplayName("D4：duel_wins 读失败时输出空串、落退避 TTL —— 三态真的能分辨失败")
    void failedDuelWinsReadStaysEmptyInsteadOfFakeZero() {
        // 本用例是 D1/D3/A4 的「不可分割的另一半」：那三条钉「读到值就显示值」，
        // 这一条钉「读失败不显示值」。任何一方被放宽，失败方向就会一起坏掉。
        runInline = true;
        when(db.getDuelStatsWithStatus(TARGET_ID))
                .thenReturn(DatabaseManager.DuelStatsRead.FAILED);

        assertEquals("", plain("duel_wins"), "首轮在途 → 空串");
        // 假如实现把 readFailed 折成 0，这里会是 "0" —— 那正是本用例要消灭的形状。
        assertEquals("", plain("duel_wins"),
                "读失败必须一直是空串。返 \"0\" 等于把「不知道」发布成「确实一场没赢过」，"
                        + "而那个假 0 还会按确认值的 30 秒 TTL 冻住");

        // 内层缓存条目：值必须是 null（不是 0），且 TTL 落在退避区间。
        Map<?, ?> duelCache = duelWinsCacheEntries();
        assertEquals(1, duelCache.size(), "应恰好为该玩家留 1 条缓存条目");
        Object entry = duelCache.get(TARGET_ID);
        assertNotNull(entry, "缓存条目的键必须是目标玩家 UUID");
        assertEquals(null, readField(entry, "value"),
                "失败条目必须落 value = null（未知）。落 0 就是把失败折成了已确认的结论");
        long ttl = ((Long) readField(entry, "expiresAt")) - System.currentTimeMillis();
        // 下界不可省：在途哨兵的 TTL 恰好是 10 秒，只写上界的话「补读根本没写回
        // （条目还停在哨兵）」的实现也会全绿 —— 那是自证桩。
        assertTrue(ttl > 10_000L && ttl <= 15_000L,
                "失败必须落退避 TTL（约 15 秒），实际剩余 " + ttl + "ms。"
                        + "落在 30 秒那一档说明失败被当成了确认值；"
                        + "落在 10 秒那一档说明补读没有写回，条目还停在在途哨兵");

        // 证明这一轮真的去读了，而不是从头到尾只命中了哨兵条目。
        verify(db, org.mockito.Mockito.times(1)).getDuelStatsWithStatus(TARGET_ID);

        // 外层 30 秒缓存不得持有这个失败结果（空串不缓存），否则恢复后还要多等一个 TTL。
        assertNull(outerCacheValue("duel_wins"),
                "读失败的空串被写进了外层缓存 —— shouldCacheOuter 的「空串不缓存」判据失效，"
                        + "库恢复后玩家还要多等 30 秒才看到真实胜场");
    }

    /** 反射读私有 {@code duelWinsCache}（与 {@code installExpiredRankEntry} 同一套两层手法）。 */
    @SuppressWarnings("unchecked")
    private Map<UUID, Object> duelWinsCacheEntries() {
        try {
            Field f = LLEPapiExpansion.class.getDeclaredField("duelWinsCache");
            f.setAccessible(true);
            return (Map<UUID, Object>) f.get(expansion);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("读不到私有 duelWinsCache（字段被改名了？请同步本用例）", e);
        }
    }

    /** 反射读任意对象的私有字段（{@code DuelWinsEntry} 的字段是 final）。 */
    private static Object readField(Object target, String name) {
        try {
            Field f = target.getClass().getDeclaredField(name);
            f.setAccessible(true);
            return f.get(target);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("读不到 " + target.getClass().getSimpleName() + "." + name
                    + "（字段被改名了？请同步本用例）", e);
        }
    }

    /** 外层 30 秒缓存里该 params 的条目值（null = 未缓存）。 */
    private Object outerCacheValue(String params) {
        try {
            Field f = LLEPapiExpansion.class.getDeclaredField("cache");
            f.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<String, Object> map = (Map<String, Object>) f.get(expansion);
            for (Map.Entry<String, Object> e : map.entrySet()) {
                if (e.getKey().contains("|" + params + "|")) {
                    return readField(e.getValue(), "value");
                }
            }
            return null;
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("读不到外层 cache（字段被改名了？请同步本用例）", e);
        }
    }

    /**
     * R-49：{@code review_due} 是一个<b>真实取值</b>的占位符，走
     * {@code ReviewScheduler.getDueReviewCountReadOnly}（纯内存），三态：
     * 未知 → 空串、已确认 0 → {@code "0"}、已确认非 0 → 数字。
     *
     * <p><b>故意不 mock ReviewScheduler</b>：用<b>真实例</b> + mock 的
     * {@code PlayerDataStore}（它的两张复习 map 是纯内存读）。若这里 mock 掉
     * Scheduler，"只读计数被真的调用了"就退化成对桩的自我点头；而真实例能同时证明
     * 「占位符 → Scheduler → PlayerDataStore 内存」这条链上确实零 DB 访问。
     */
    private ReviewScheduler reviewScheduler;

    /** 与 {@code ReviewSchedulerBehaviorTest} 同一套出厂档位（1h / 6h / 24h / 72h / 168h，mastered 30d）。 */
    private void installRealReviewScheduler() {
        FileConfiguration reviewConfig = new YamlConfiguration();
        reviewConfig.set("word-system.review.intervals",
                new java.util.ArrayList<>(List.of(1, 6, 24, 72, 168)));
        reviewConfig.set("word-system.review.mastered-review-interval-days", 30);
        reviewConfig.set("word-system.review.enabled", true);
        when(configManager.getMainConfig()).thenReturn(reviewConfig);

        WordManagerImpl wordManager = mock(WordManagerImpl.class);
        reviewScheduler = new ReviewScheduler(plugin, wordManager, store);
        when(wordManager.getReviewScheduler()).thenReturn(reviewScheduler);
        when(plugin.getWordManager()).thenReturn(wordManager);
    }

    /** 复刻生产 quit：{@code unloadPlayerData} 清掉两张 map → 非创建式快照返回 null。 */
    private void reviewDataNotInMemory() {
        when(store.getReviewProgressIfLoaded(any(UUID.class))).thenReturn(null);
    }

    private void reviewDataInMemory(Map<String, Long> times, Map<String, Integer> counts) {
        when(store.getReviewProgressIfLoaded(any(UUID.class)))
                .thenReturn(new PlayerDataStore.ReviewProgressSnapshot(times, counts));
    }

    private static long hoursAgo(double hours) {
        return System.currentTimeMillis() - (long) (hours * 3_600_000L);
    }

    @Test
    @DisplayName("D4：review_due 真实取值 —— 未知→空串、确认 0→\"0\"、确认非 0→精确个数")
    void reviewDueResolvesFromInMemoryReviewData() {
        installRealReviewScheduler();
        Map<String, Long> times = new java.util.HashMap<>();
        Map<String, Integer> counts = new java.util.HashMap<>();
        reviewDataInMemory(times, counts);

        // ① 未知：复习数据不在内存（已下线 / 从未载入）。这必须<b>先</b>测 ——
        //    外层 30s 缓存一旦写入真值，后续断言就都在读缓存而不是在读实现。
        reviewDataNotInMemory();
        assertEquals(REVIEW_DUE_UNKNOWN, plain("review_due"),
                "数据不在内存必须给空串：computeIfAbsent 式的实现在这里会给出一个假 0");

        // ② 未知：本次会话读失败（内存是空壳）。与 ① 是两个独立失效来源。
        reviewDataInMemory(times, counts);
        times.put("apple", hoursAgo(2));
        counts.put("apple", 0);
        when(store.isStatsUnloaded(TARGET_ID)).thenReturn(true);
        assertEquals(REVIEW_DUE_UNKNOWN, plain("review_due"),
                "isStatsUnloaded=true 时必须给空串（同一判据见 DataExporter / LearnCommand）");

        // ③ 已确认 0：数据在内存、没有到期词 → 必须显示 "0"（不是空串）。
        when(store.isStatsUnloaded(TARGET_ID)).thenReturn(false);
        times.put("apple", hoursAgo(0.5)); // 档位 0 = 1h，30 分钟前还没到期
        assertEquals("0", plain("review_due"),
                "已确认的 0 必须显示 0 —— 返空串会让零待复习玩家在排行榜上缺行");

        // ④ 已确认非 0：精确个数。换夹具后必须清外层缓存，否则读到的是上一条的 "0"
        //    （本仓反复踩过的「忘了清缓存 → 用例永远绿」）。
        times.put("apple", hoursAgo(2));   // intervals[0] = 1h → 已到期
        times.put("pear", hoursAgo(30));   // reviewCount=3 → next = intervals[3] = 72h → 未到期
        counts.put("pear", 3);
        times.put("plum", hoursAgo(200));  // 已过全部档位 → mastered 池（30d）→ 未到期
        counts.put("plum", 5);
        times.put("melon", 0L);            // 从未排程哨兵 → 永不到期
        counts.put("melon", 0);
        times.put("kiwi", hoursAgo(100));  // reviewCount 缺键 → 跳过
        clearOuterCache();
        assertEquals("1", plain("review_due"),
                "只有 apple 到期。数字不对说明判据与复习会话不同源，或哨兵/缺键分支漏了");

        // ⑤ 不漂移：PAPI 的数字必须等于复习会话实际会拿到的词数。
        //    getDueReviewWords 走的是**创建式**访问器（getLastReviewTimes / getReviewCounts），
        //    与只读路径不是同一个入口，所以这里必须单独桩它们 —— 否则对照读到的是 mock
        //    默认的空表，「等于 0」会让本断言永远绿。
        when(store.getLastReviewTimes(TARGET_ID)).thenReturn(times);
        when(store.getReviewCounts(TARGET_ID)).thenReturn(counts);
        assertEquals(reviewScheduler.getDueReviewWords(TARGET_ID).size(),
                Integer.parseInt(plain("review_due")),
                "占位符数字与复习会话词表不一致 —— 到期判据被写成了两份");
    }

    @Test
    @DisplayName("D4b：review_due 的 PAPI 路径零 DB 访问、不写复习缓存")
    void reviewDueTouchesNoDatabase() {
        installRealReviewScheduler();
        Map<String, Long> times = new java.util.HashMap<>();
        Map<String, Integer> counts = new java.util.HashMap<>();
        times.put("apple", hoursAgo(2));
        counts.put("apple", 0);
        reviewDataInMemory(times, counts);
        when(store.isStatsUnloaded(TARGET_ID)).thenReturn(false);

        assertEquals("1", plain("review_due"));

        // 「不碰 DB」的可执行形态：主线程路径上一次读取都不该经由 PlayerDataStore
        // 的加载入口（getPlayerStats miss 会同步 loadPlayerData，两条 SELECT + 抢
        // connectionLock，正是本类要避免的形状）。
        verify(store, never()).getPlayerStats(any(UUID.class));
        // 也不该走创建式复习访问器（computIfAbsent 会建空表，把「不在内存」判成 0）。
        verify(store, never()).getLastReviewTimes(any(UUID.class));
        verify(store, never()).getReviewCounts(any(UUID.class));
        assertTrue(asyncTasks.isEmpty(), "review_due 不需要任何异步任务（它没有数据源要读）");

        // 不写 dueWordCache：把内存改成「不到期」后，复习会话必须自己重算（= 拿到空表）。
        // 若只读路径写过缓存，这里会命中旧条目并仍返回 apple。
        times.put("apple", System.currentTimeMillis());
        clearOuterCache();
        assertTrue(reviewScheduler.getDueReviewWords(TARGET_ID).isEmpty(),
                "PAPI 路径把结果写进了 dueWordCache —— 展示路径替复习模块灌了条目");
    }

    @Test
    @DisplayName("D4c：DI 半初始化（WordManager / ReviewScheduler 为 null）→ 空串，不 NPE")
    void reviewDueToleratesPartiallyWiredPlugin() {
        // 生产窗口：/lea reload 拆解中，wordManager 已置空而 PAPI 仍被计分板刷新。
        when(plugin.getWordManager()).thenReturn(null);
        assertEquals(REVIEW_DUE_UNKNOWN, plain("review_due"),
                "wordManager 为 null 时必须空串 —— 抛 NPE 会穿透 PAPI 调用方（本类明确禁止）");

        WordManagerImpl halfWired = mock(WordManagerImpl.class);
        when(plugin.getWordManager()).thenReturn(halfWired);
        when(halfWired.getReviewScheduler()).thenReturn(null);
        clearOuterCache();
        assertEquals(REVIEW_DUE_UNKNOWN, plain("review_due"),
                "getReviewScheduler() 为 null 时同理");
    }

    @Test
    @DisplayName("D4d：shouldCacheOuter 对 review_due 是「空串不缓存、非空缓存」")
    void reviewDueIsCachedOnlyWhenConfirmed() {
        installRealReviewScheduler();
        Map<String, Long> times = new java.util.HashMap<>();
        Map<String, Integer> counts = new java.util.HashMap<>();
        counts.put("apple", 0);

        // 未知（不在内存）→ 空串 → 不缓存。判据：把数据放回内存后，**不清外层缓存**
        // 也必须立刻读到真值；若未知的空串被冻了 30 秒，这里仍然是空串。
        reviewDataNotInMemory();
        assertEquals(REVIEW_DUE_UNKNOWN, plain("review_due"));
        times.put("apple", hoursAgo(2));
        reviewDataInMemory(times, counts);
        when(store.isStatsUnloaded(TARGET_ID)).thenReturn(false);
        assertEquals("1", plain("review_due"),
                "未知的空串被写进了外层 30s 缓存 —— 玩家进服预热完成后还要空半分钟");

        // 非空 → 缓存。判据：把数据改成「不到期」后**不清缓存**，读到的仍应是旧值 "1"；
        // 这一半证明非空结论确实进了缓存（否则每次都重算，也就没必要缓存了）。
        times.put("apple", System.currentTimeMillis());
        assertEquals("1", plain("review_due"),
                "已确认的数字没有进外层缓存 —— 每次刷新都会重走 resolveRequest");

        // 反向锚点：清掉缓存后必须看到新真值，证明上面那条读的确实是缓存而不是巧合。
        clearOuterCache();
        assertEquals("0", plain("review_due"));
    }

    /**
     * <b>D4e：离线目标的 review_due 必须仍然给真实数字</b> —— 隐私门<b>不能</b>改成
     * fail-closed 的 {@code getProfileSettingsReadOnly}。
     *
     * <p>这条不是「顺手钉一下」，而是一次<b>被考虑过并否决</b>的改动留下的证据。
     * 那个想法是：{@code ReviewScheduler.checkAndNotifyReviews} 读隐私位用的是
     * {@code getProfileSettingsReadOnly}（纯内存、miss 即最严），而本类用的是
     * {@code loadProfileSettingsForDisplay}（miss 时同步查一行）—— 把 review_due 也
     * 统一过去似乎能顺手省掉那次 SELECT。
     *
     * <p><b>但两处的语境不等价</b>：{@code checkAndNotifyReviews} 遍历的是
     * {@code Bukkit.getOnlinePlayers()}，在线玩家的 profile 缓存一定是热的；而 PAPI 的
     * 目标可以是<b>离线</b>玩家（榜单全息字、别的插件 /papi parse），而
     * {@code profileSettingsCache} 在 quit 时就被 {@code unloadProfileSettings} 删键 ——
     * 离线目标必然 miss。fail-closed 会让「挂 20 个离线玩家的全息字」整块变成
     * {@code placeholder.private}，而这正是 {@code loadProfileSettingsForDisplay} 存在的
     * 理由（见它的 javadoc：P1-3 修的就是这个回归）。省一次主键查询换「离线全变已隐藏」
     * 是错误的方向。
     *
     * <p><b>变异指向</b>：把 {@code resolveRequest} 开头那行改成
     * {@code getProfileSettingsReadOnly}，本用例变红（mock 返回 null → 隐私门 NPE →
     * resolveCached 的 catch 返回 null，即「不归本扩展管」）。
     */
    @Test
    @DisplayName("D4e：离线目标的 review_due 仍走 loadProfileSettingsForDisplay（不得改成 fail-closed）")
    void reviewDueKeepsDisplayPrivacyReadForOfflineTargets() {
        installRealReviewScheduler();
        Map<String, Long> times = new java.util.HashMap<>();
        Map<String, Integer> counts = new java.util.HashMap<>();
        times.put("apple", hoursAgo(2)); // 档位 0 = 1h → 到期
        counts.put("apple", 0);
        reviewDataInMemory(times, counts);
        when(store.isStatsUnloaded(TARGET_ID)).thenReturn(false);

        // 关键夹具：让「只读版」返回生产上它<b>真的</b>会返回的东西 ——
        // 离线目标必然 miss 时的隐私最严副本（showInSquare/showResults 全 false）。
        // 不桩的话 mock 返回 null，变异验证只会得到一条 NPE，看不出真正的症结；桩上之后
        // 「换成 getProfileSettingsReadOnly」会得到隐私文案（错误的产品行为），
        // 与本用例期望的 "1" 形成清晰对照。
        when(store.getProfileSettingsReadOnly(TARGET_ID))
                .thenReturn(PlayerDataStore.ProfileSettings.unresolvedFallback());

        // plain() 走的就是「目标离线」的入口（offlineTarget，isOnline=false）。
        assertEquals("1", plain("review_due"),
                "离线目标的待复习词数变成了「已隐藏」或 null —— 说明隐私门被换成了 "
                        + "getProfileSettingsReadOnly（缓存只在在线时存在，离线必然 miss → "
                        + "fail-closed）。这会让榜单全息字整块变隐私文案，是 P1-3 修过的回归");

        // 同时把这个占位符的真实成本钉在注释级事实上：整条路径确实有<b>一次</b>隐私读，
        // 而外层 30s 缓存把它的频率限制在「每个 (目标, 视角, 语言) 每 30 秒一次」。
        // 所以「review_due 零 SELECT」这句话只对 ReviewScheduler 那一层成立。
        verify(store, org.mockito.Mockito.atLeastOnce()).loadProfileSettingsForDisplay(TARGET_ID);
        // 反向锚点：不得走只读版（走了就说明有人把门换掉了，本用例上一条会先红，
        // 这一条让失败信息更直接）。
        verify(store, never()).getProfileSettingsReadOnly(TARGET_ID);
    }

    /**
     * <b>D4f：隐私翻转的 30 秒窗口是已知边界，必须被显式钉住而不是靠人记住。</b>
     *
     * <p>{@link #cache} 的键是 {@code playerId|params|self/other|lang}，<b>不含目标的
     * 隐私位</b>。于是玩家把 {@code showResults} 从 true 翻成 false 之后，之前算好并缓存
     * 的那个数字还会被继续供应最多 30 秒。改前 {@code review_due} 是「一律不缓存」，
     * 所以这个窗口是 R-49 新引入的 —— 必须写进注释与 CHANGELOG，并且有用例证明
     * 「它确实存在、确实只有 30 秒、且不需要人去猜」。
     *
     * <p>为什么接受而不是消灭：① 30 秒且需要窗口内刚好有他人解析过；② 它只延迟隐私
     * <b>收窄</b>，不是永久旁路；③ {@code score} / {@code words} / {@code accuracy} /
     * {@code duel_wins} 等同一个 {@link #cache} 里的全部占位符本来就是这个语义，
     * review_due 没有引入新东西。消灭它要把「目标隐私位」纳入缓存键，那是全类量级的改造。
     *
     * <p><b>变异指向</b>：若将来有人给 {@link #cache} 的键加上隐私位，第二条断言会变红 ——
     * 那时应把本用例改成断言「翻转后立刻生效」，并同步更新注释与 CHANGELOG。
     */
    @Test
    @DisplayName("D4f：隐私翻转后最长 30 秒内旧数字仍可见（已知边界，显式钉住）")
    void reviewDueKeepsAThirtySecondPrivacyFlipWindow() {
        installRealReviewScheduler();
        Map<String, Long> times = new java.util.HashMap<>();
        Map<String, Integer> counts = new java.util.HashMap<>();
        times.put("apple", hoursAgo(2));
        counts.put("apple", 0);
        reviewDataInMemory(times, counts);
        when(store.isStatsUnloaded(TARGET_ID)).thenReturn(false);

        // ① 公开态：他人读到真实数字（无头 PlayerDataStore.ProfileSettings 默认公开）。
        assertEquals("1", other("review_due"), "前置：公开态应读到真实数字");

        // ② 翻转隐私位、<b>不清缓存</b> —— 旧数字仍在（这就是那 30 秒窗口）。
        profileSettings.setShowResults(false);
        assertEquals("1", other("review_due"),
                "隐私翻转后旧数字立刻消失了 —— 说明缓存键里已经含隐私位。若这是有意的改造，"
                        + "请同步改本用例的断言、该 case 的注释与 CHANGELOG 的已知边界条目");

        // ③ TTL 到期（等价于清缓存）后必须变成隐私文案 —— 证明窗口确实有界。
        clearOuterCache();
        assertEquals(PRIVATE, other("review_due"),
                "清掉外层缓存后必须立刻走隐私门 —— 否则就不是「30 秒延迟」而是永久旁路");
    }

    @Test
    @DisplayName("D5：新占位符未被误判为未知键（回归：isKnownParams 是唯一真相源）")
    void newKeysAreNotTreatedAsUnknown() {
        // 未知键的契约是 null（让别的 expansion 试）。这里逐个确认四个新键都已被认领，
        // 且与「真的未知」形成对照 —— 没有对照的话，「全是 null」也能让本用例变绿。
        //
        // review_due 断言「非 null」而不关心取值：它的取值口径由 D4 族覆盖，本用例只管
        // 「归不归本扩展管」。这个断言在它接上真实数据源前后都成立（原实现是为了这个
        // 不变量才把它写在这里，不是为了钉住"恒为空串"）。
        assertNotNull(plain("accuracy_raw"));
        assertNotNull(plain("achievements_raw"));
        assertNotNull(plain("duel_wins"));
        assertNotNull(plain("review_due"));
        assertNull(plain("accuracy_raw_typo"),
                "对照：拼错的键必须仍是 null（不归我管），否则「已知」这个判定就是恒真的");
    }

    @Test
    @DisplayName("D6：combo_max 语义已有等价占位符 —— longest_streak 才是唯一真相源")
    void comboPeakIsServedByLongestStreak() {
        // 本用例钉的是「不新增重复占位符」这个决定：连击峰值的唯一入口是
        // %lle_longest_streak%（读 player_data.longest_streak，由
        // AchievementManager.checkStreakAchievement → persistLongestStreak 写入）。
        // 若将来有人为 AJLeaderboards 另开一个 %lle_combo_max%，这里会红 —— 那时应当
        // 复用本键（或加 _raw 别名），而不是再造一个读同一列的第二条路径。
        assertNull(plain("combo_max"),
                "combo_max 不应存在：连击峰值的真相源已经是 %lle_longest_streak%。"
                        + "两个占位符读同一列只会在将来某次改动里漂移成两个不同的数字");
    }

    /** 清空私有 {@code cache}（外层 30s 字符串缓存），让下一次取值必然重走 resolveRequest。 */
    @SuppressWarnings("unchecked")
    private void clearOuterCache() {
        try {
            Field f = LLEPapiExpansion.class.getDeclaredField("cache");
            f.setAccessible(true);
            ((java.util.Map<String, ?>) f.get(expansion)).clear();
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("清不掉外层缓存（cache 被改名了？请同步本用例）", e);
        }
    }

    // ================================================ E. PAPI 三态化（本批缺陷修复）

    /** 装上 JDBC 链桩（longest_streak 直查列会走 PlayerDirectoryRepository）。 */
    private void installJdbcChain() throws SQLException {
        when(db.getConnectionLock()).thenReturn(new Object());
        when(db.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(resultSet);
    }

    /**
     * 反射读外层 {@code cache} 里该 params 条目的 {@code expiresAt}（null = 未缓存）。
     *
     * <p>负缓存 TTL 三档（0/15s/30s）在公开 API 上不可观测 —— 空串与数字在返回值上
     * 都是字符串，唯一能分辨「失败结果被冻多久」的就是条目的过期时刻。字段改名
     * 立即报「请同步本用例」。
     */
    private Long outerCacheExpiresAt(String params) {
        try {
            Field f = LLEPapiExpansion.class.getDeclaredField("cache");
            f.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<String, ?> map = (Map<String, ?>) f.get(expansion);
            for (Map.Entry<String, ?> e : map.entrySet()) {
                if (e.getKey().contains("|" + params + "|")) {
                    Field ex = e.getValue().getClass().getDeclaredField("expiresAt");
                    ex.setAccessible(true);
                    return (Long) ex.get(e.getValue());
                }
            }
            return null;
        } catch (ReflectiveOperationException ex) {
            throw new AssertionError("读不到外层 cache 条目（字段被改名了？请同步本用例）", ex);
        }
    }

    @Test
    @DisplayName("E1：streak 读失败 → 空串 + 外层负缓存条目（15s 窗口内不重发数据源读）")
    void streakReadFailedYieldsEmptyWithNegativeCache() throws SQLException {
        installJdbcChain();
        when(db.loadCheckInData(TARGET_ID))
                .thenReturn(new DatabaseManager.CheckInLoad(null, true));

        assertEquals("", plain("streak"),
                "读失败必须发空串（未知）—— 折成 \"0\" 是在计分板上发布编造的连击数");

        // 负缓存三证：① 空串确实进了外层缓存；② 剩余 TTL 落在 (10s, 15s] 区间
        //（下界不可省：写 30s 确认值档的实现也会满足「条目存在」，只有区间能钉住档位）；
        // ③ 窗口内二次解析不再重发 loadCheckInData。
        Long expiresAt = outerCacheExpiresAt("streak");
        assertNotNull(expiresAt, "同步 DB 读键的失败空串必须落负缓存条目");
        long ttl = expiresAt - System.currentTimeMillis();
        assertTrue(ttl > 10_000L && ttl <= 15_000L,
                "负缓存 TTL 必须是 15s 档（区间 (10s,15s]），实际剩余 " + ttl + "ms。"
                        + "落 30s 档说明失败被当成了确认值；没有条目说明负缓存缺失，"
                        + "故障期每次计分板刷新都会重发一次签到表 SELECT + 一条 WARNING");
        assertEquals("", plain("streak"), "窗口内二次解析仍应命中负缓存空串");
        verify(db, times(1)).loadCheckInData(TARGET_ID);
    }

    @Test
    @DisplayName("E2：streak 已确认 0（签到表无行）→ \"0\" + 外层 30s 确认值档")
    void streakConfirmedZeroCacheTier() throws SQLException {
        installJdbcChain();
        when(db.loadCheckInData(TARGET_ID))
                .thenReturn(new DatabaseManager.CheckInLoad(null, false));

        assertEquals("0", plain("streak"),
                "无行 = 已确认 0（结论），必须显示 \"0\" —— 与「读失败空串」是两件事");

        // 确认值档必须落 (15s, 30s] 区间 —— 镜像 D3 的双向区间纪律：只写上界的话，
        // 「失败也走 30s」的实现会全绿（负缓存与确认值两档混掉）。
        Long expiresAt = outerCacheExpiresAt("streak");
        assertNotNull(expiresAt, "确认值必须进外层缓存");
        long ttl = expiresAt - System.currentTimeMillis();
        assertTrue(ttl > 15_000L && ttl <= 30_000L,
                "已确认值的 TTL 必须是 30s 档（区间 (15s,30s]），实际剩余 " + ttl + "ms。"
                        + "落在 15s 档说明负缓存档与确认值档被混成了同一档 —— "
                        + "签到表无行玩家的读取量会翻倍，而所有断言仍绿");
    }

    @Test
    @DisplayName("E3：longest_streak JDBC 读失败（SQLException）→ 空串 + 负缓存条目")
    void longestStreakReadFailureYieldsEmptyWithNegativeCache() throws SQLException {
        installJdbcChain();
        // 让仓储真的走到 catch SQLException → return null（三态「未知」）。
        try {
            when(statement.executeQuery()).thenThrow(new SQLException("db exploded"));
        } catch (SQLException e) {
            throw new AssertionError("桩 SQLException 失败（Mockito thenThrow 声明异常）", e);
        }

        assertEquals("", plain("longest_streak"),
                "读失败必须发空串 —— 旧两态版在这里静默返回 0，正是本批要消灭的假数");
        verify(db, times(1)).getConnection();

        Long expiresAt = outerCacheExpiresAt("longest_streak");
        assertNotNull(expiresAt, "同步 DB 读键的失败空串必须落负缓存条目");
        long ttl = expiresAt - System.currentTimeMillis();
        assertTrue(ttl > 10_000L && ttl <= 15_000L,
                "负缓存 TTL 必须是 15s 档，实际剩余 " + ttl + "ms");
    }

    @Test
    @DisplayName("E4：achievements 读失败 → achievements 与 achievements_raw 同发空串（同源同值）")
    void achievementsUnknownBothKeysEmptySameSource() {
        // mock 默认返回 null = IfKnown 的「未知」→ 两键都必须空串。
        // 绝不允许「计数空串、raw 是 0」这种自相矛盾（A3 的分子一致契约的失败方向）。
        when(achievements.getUnlockedCountIfKnown(TARGET_ID)).thenReturn(null);
        assertEquals("", plain("achievements"));
        assertEquals("", plain("achievements_raw"));
    }

    @Test
    @DisplayName("E5：achievements 已确认 0 → \"0/22\" 与 \"0\"（raw 可 Integer.parseInt）")
    void achievementsConfirmedZero() {
        when(achievements.getUnlockedCountIfKnown(TARGET_ID)).thenReturn(0);
        String signed = plain("achievements");
        assertEquals("0/" + Achievement.values().length, signed,
                "已确认的 0 是结论，必须照常渲染 —— 空串会让零成就玩家缺行");
        String raw = plain("achievements_raw");
        assertEquals(0, Integer.parseInt(raw),
                "raw 必须仍是能被第三方 parse 的纯整数（确认 0 ≠ 未知空串）");
    }

    @Test
    @DisplayName("E6：动态成就位读失败 → 空串（不是假 ✗）")
    void dynamicSlotUnknownYieldsEmpty() {
        // mock 默认 null = hasAchievementIfKnown 的「未知」→ 空串。
        // 旧实现把读失败折成 false → ✗，一条编造的「未解锁」结论。
        when(achievements.hasAchievementIfKnown(eq(TARGET_ID), any(Achievement.class)))
                .thenReturn(null);
        assertEquals("", plain("achievement_first_word"),
                "读失败必须发空串 —— ✗ 是「已确认未解锁」，把「不知道」渲染成它就是编造事实");
    }

    @Test
    @DisplayName("E7：PlayerStats 空壳（isStatsUnloaded）→ 七键全空串")
    void playerStatsUnloadedAllSevenKeysEmpty() {
        when(store.isStatsUnloaded(TARGET_ID)).thenReturn(true);
        for (String params : List.of("score", "words", "accuracy", "accuracy_raw",
                "sessions", "correct", "incorrect")) {
            assertEquals("", plain(params),
                    "%lle_" + params + "% 在统计读失败（空壳四字段全 0）时必须发空串 —— "
                            + "把「不知道」发布成 0/0.0% 是本批要消灭的假数");
        }
    }

    @Test
    @DisplayName("E8：PlayerStats 判定顺序不变式 —— getPlayerStats 必须先于 isStatsUnloaded")
    void playerStatsOrderInvariant() {
        when(store.isStatsUnloaded(TARGET_ID)).thenReturn(false);
        plain("score");
        // 顺序镜像 DataExporter 既有范式：cache miss 的 loadPlayerData 在 getPlayerStats
        // 里落失败标记，先读 isStatsUnloaded 会漏判 —— 顺序反了空壳就发布成真值。
        org.mockito.InOrder inOrder = org.mockito.Mockito.inOrder(store);
        inOrder.verify(store).getPlayerStats(TARGET_ID);
        inOrder.verify(store).isStatsUnloaded(TARGET_ID);
    }

    @Test
    @DisplayName("E9：outerCacheTtlMillis 四档直测（package-private，不走占位符解析）")
    void outerCacheTtlMillisFourTiers() {
        // ① coins_earned → 0（R-16：不入外层缓存，无论值是什么）。
        assertEquals(0L, LLEPapiExpansion.outerCacheTtlMillis("coins_earned", ""),
                "coins_earned 空串不入外层缓存（暂态空串冻 30s 是 B9 要防的形状）");
        assertEquals(0L, LLEPapiExpansion.outerCacheTtlMillis("coins_earned", "42"));

        // ② 异步键（rank / duel_wins / review_due）空串 → 0；非空 → 30s（现状语义，
        //    D1-D4f 锚点不动；异步键的失败退避已在各自内层缓存里）。
        assertEquals(0L, LLEPapiExpansion.outerCacheTtlMillis("rank", ""));
        assertEquals(0L, LLEPapiExpansion.outerCacheTtlMillis("duel_wins", ""));
        assertEquals(0L, LLEPapiExpansion.outerCacheTtlMillis("review_due", ""));
        assertEquals(30_000L, LLEPapiExpansion.outerCacheTtlMillis("rank", "#5"));
        assertEquals(30_000L, LLEPapiExpansion.outerCacheTtlMillis("duel_wins", "0"));
        assertEquals(30_000L, LLEPapiExpansion.outerCacheTtlMillis("review_due", "0"));

        // ③ 同步 DB 读键空串 → 15s 负缓存；非空 → 30s。
        assertEquals(15_000L, LLEPapiExpansion.outerCacheTtlMillis("streak", ""));
        assertEquals(15_000L, LLEPapiExpansion.outerCacheTtlMillis("longest_streak", ""));
        assertEquals(15_000L, LLEPapiExpansion.outerCacheTtlMillis("achievements", ""));
        assertEquals(15_000L, LLEPapiExpansion.outerCacheTtlMillis("achievements_raw", ""));
        assertEquals(15_000L, LLEPapiExpansion.outerCacheTtlMillis("achievement_first_word", ""));
        assertEquals(30_000L, LLEPapiExpansion.outerCacheTtlMillis("streak", "5"));
        assertEquals(30_000L, LLEPapiExpansion.outerCacheTtlMillis("achievements", "3/22"));

        // ④ PlayerStats 七键空串 → 0（纯内存判定，重解析零 IO，负缓存无收益）；
        //    非空 → 30s。
        assertEquals(0L, LLEPapiExpansion.outerCacheTtlMillis("score", ""));
        assertEquals(0L, LLEPapiExpansion.outerCacheTtlMillis("accuracy_raw", ""));
        assertEquals(30_000L, LLEPapiExpansion.outerCacheTtlMillis("score", "100"));
    }

    @Test
    @DisplayName("E10：隐私门先于取数 —— 隐身门挡在读失败取数之前，不得先发空串")
    void privacyGatePrecedesUnknown() throws SQLException {
        installJdbcChain();
        // 门禁 1（showInSquare=false 非本人）：streak 刻意不在 RESULTS_GATED（C3 反向锚点，
        // 它是活跃度不是成绩），但隐身门照样拦。读失败桩全程就位：若有人把「取数」挪到
        // 门禁之前，失败的空串会先被算出来并（经负缓存）固化，隐私文案就被绕过了 ——
        // 本用例是唯一能钉住「门禁被移到取数之后」类变异的形状（既有 C1 桩全是成功读）。
        profileSettings.setShowInSquare(false);
        when(db.loadCheckInData(TARGET_ID))
                .thenReturn(new DatabaseManager.CheckInLoad(null, true));
        assertEquals(PRIVATE, other("streak"),
                "门禁 1 必须先于取数：目标隐身时，他人连「读失败空串」都不该拿到，只能拿隐私文案");

        // 反向锚点：showResults=false 对 streak 不生效（streak 是活跃度，C3 同口径）——
        // 证明上面的 PRIVATE 确实来自门禁 1，而不是误把 streak 塞进了成绩门。
        profileSettings.setShowInSquare(true);
        profileSettings.setShowResults(false);
        clearOuterCache();
        assertEquals("", other("streak"),
                "showResults=false 不得拦 streak（活跃度门禁只走隐身门）—— 读失败照发空串");
    }
}
