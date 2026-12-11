package com.letslearnenglish.minecraftplugin.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.UUID;
import java.util.logging.Logger;
import java.util.regex.Pattern;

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
 * D6 修复的回归用例：金币流水以「分」存储（1 元 = 100 分），亚币奖励与整币奖励
 * 同粒度落账 —— Vault 实付与 lifetime 流水共用同一分值，逐分精确。
 *
 * <h2>原缺陷（已修）</h2>
 * 修复前 {@code adjustCoins} 用 {@code stmt.setLong(2, Math.round(amount))} 写元值，
 * {@code RewardEngine.clampToDailyCap} 按分截断（{@code payCents / 100.0}）后实付的
 * 亚币（如 0.20）会被四舍五入成 0 —— 钱到了玩家手上，流水记 0。日限截断产出的
 * 分布集中在 &lt; 0.5 元区间，偏差方向恒为「少」。
 *
 * <h2>修法</h2>
 * <p>列语义改为「分」：新增 {@code total_coins_earned_cents} / {@code total_coins_spent_cents}
 * 列，写侧 {@code recordCoinsEarnedCents} / {@code recordCoinsSpentCents} 直接收分值
 * （换算上移到发币点，与 Vault 实付同源）；旧元列冻结（存量值经
 * {@code prefix_meta.coin_ledger_cents_v1} 标记的一次性迁移 ×100 回填）。
 *
 * <h2>为什么用真 SQLite</h2>
 * <p>{@code Math.round} 的行为当然是纯函数，可单测；但<b>偏差的可见形态</b>是
 * 「{@code BIGINT} 列被 setLong 写入后读回来是多少」。用 mock 断言
 * {@code setLong(2, 0)} 只能证明「我们以为它写了 0」，而真库能证明
 * 「确实丢了、而且丢的方向是少」——本仓已有过「mock 通过、真库语义不同」的先例。
 */
class CoinLedgerRoundingTest {

    private static final String PREFIX = "lle_";
    private static final UUID PLAYER = UUID.fromString("00000000-0000-0000-0000-000000c01e01");

    private static LetsLearnEnglish plugin;
    private static ConfigManager configManager;

    private DatabaseManager db;

    @BeforeAll
    static void createMocks() {
        plugin = mock(LetsLearnEnglish.class);
        configManager = mock(ConfigManager.class);
        Logger quiet = Logger.getLogger("CoinLedgerRoundingTest");
        quiet.setUseParentHandlers(false);
        when(plugin.getLogger()).thenReturn(quiet);
    }

    @BeforeEach
    void initRealDatabase(@TempDir Path dir) {
        FileConfiguration config = new YamlConfiguration();
        config.set("database.type", "sqlite");
        config.set("database.sqlite.filename", "coin-ledger-rounding.db");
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
    // 绿：默认整币族（10/15/20/25/30）→ 流水与实发额逐分相符
    // ==================================================================

    /**
     * 默认配置实发额全是整币（答对 10 / 会话 50+25 / 挑战 30-100 / 签到 10-100 /
     * 赛季 500-5000）。D6 改造<b>不得劣化</b>这一族：五笔整币各 ×100 落分，
     * lifetime 流水必须精确等于 10000 分（= 100 元）。
     */
    @Test
    @DisplayName("默认整币奖励（10/15/20/25/30）→ lifetime 流水逐分相等（10000 分）")
    void wholeCoinRewardsAreRecordedExactly() {
        double[] each = {10.0, 15.0, 20.0, 25.0, 30.0};
        long realPaidCents = 0;
        for (double amount : each) {
            long cents = Math.round(amount * 100.0);
            realPaidCents += cents;
            assertTrue(db.recordCoinsEarnedCents(PLAYER, cents), "整币写入必须成功");
        }

        assertEquals(realPaidCents, db.getCoinsEarnedCents(PLAYER),
                "整币奖励的 lifetime 流水必须与 Vault 实发额（分）完全一致喵 —— 若有偏差，"
                        + "说明分存储改造引入了新的换算误差");
        assertEquals(10000L, db.getCoinsEarnedCents(PLAYER),
                "10+15+20+25+30 = 100 元 = 10000 分（每笔 ×100，无任何舍入）");
    }

    // ==================================================================
    // 绿：原缺陷的回归 —— 亚币奖励不再从流水里消失
    // ==================================================================

    /**
     * <b>回归用例（原缺陷记录，D6 修复后翻绿）</b>：日限截断产出的亚币奖励，
     * 钱进了 Vault 也必须进 lifetime 流水。
     *
     * <h2>原缺陷为什么是真实可达的（不是构造出来的边缘值）</h2>
     * <p>{@code money.daily-cap} 默认 500，{@code RewardEngine.clampToDailyCap} 按分
     * 计算剩余额度并返回 {@code payCents / 100.0}。玩家今天已得 499.80 时再答对一题，
     * 实发额就是 {@code 0.20}。这不是手滑配置，是**默认配置下的正常结局**。
     *
     * <h2>修复后的口径</h2>
     * <ul>
     *   <li>三次 {@code 0.20}：Vault 实付 0.60 元 = 60 分，流水精确记 60 分；</li>
     *   <li>发币点把 Vault 实付的同一分值传给 {@code recordCoinsEarnedCents}，
     *       实发 == 流水，不再有独立取整点。</li>
     * </ul>
     */
    @Test
    @DisplayName("三次 0.20 元（20 分）实付 0.60 元 → lifetime 流水精确记 60 分")
    void subCoinRewardsAreLostFromTheLifetimeLedger() {
        // 日限只剩 0.60 时的三次答对：每次实发 0.20（clampToDailyCap 的分级截断产物）。
        double[] partialPayouts = {0.20, 0.20, 0.20};
        long realPaidToVaultCents = 0;
        for (double amount : partialPayouts) {
            long cents = Math.round(amount * 100.0);
            realPaidToVaultCents += cents;
            assertTrue(db.recordCoinsEarnedCents(PLAYER, cents), "前置：写库本身必须成功");
        }

        // 期望：流水精确等于真正付出去的钱（分）。
        assertEquals(60L, db.getCoinsEarnedCents(PLAYER),
                "lifetime 流水必须与 Vault 实发额一致喵。修复前实发 0.60 元却记 0 —— "
                        + "整整三笔钱从统计里消失。修复后按分记账，0.20 元 = 20 分 × 3 = 60 分。");
        assertEquals(60L, db.getCoinsEarnedCents(PLAYER) % 100,
                "亚币落账后余额可以不是整元 —— 本断言钉的是「分粒度」本身："
                        + "若哪天有人把流水改回整元取整，60 会变回 0。");
    }

    // ==================================================================
    // 结构 lint（简报 testsToAdd 的可选加固）：冻结列不得被写侧白名单复活
    // ==================================================================

    /**
     * <b>防未来的某一次编辑</b>：{@code adjustCoins} 的列白名单必须只认两个 cents 列。
     * 把白名单改回旧元列名会让「迁移后冻结」的前提失效 —— 旧列再次被写入，
     * 重启时迁移重放会把元值 ×100 盖回 cents 列（增量丢失）。这条由编译器抓不到，
     * 只能读源码钉住。
     */
    @Test
    @DisplayName("结构 lint：adjustCoins 白名单只含 cents 列名，不含冻结的旧元列名")
    void adjustCoinsWhitelistOnlyAcceptsCentsColumns() throws Exception {
        Path src = Paths.get("src/main/java/com/letslearnenglish/minecraftplugin/data/DatabaseManager.java");
        assertTrue(Files.exists(src), "应能找到 DatabaseManager: " + src.toAbsolutePath());
        String text = Files.readString(src);
        // 取 adjustCoins 方法体（从签名到方法末尾的第一个白名单 if）
        int methodIdx = text.indexOf("private boolean adjustCoins(");
        assertTrue(methodIdx >= 0, "找不到 adjustCoins 方法 —— 它被改名/搬走了，请同步本 lint");
        String body = text.substring(methodIdx, Math.min(text.length(), methodIdx + 2000));

        assertTrue(body.contains("\"total_coins_earned_cents\""),
                "adjustCoins 白名单必须包含 total_coins_earned_cents（分存储的唯一 earned 写列）");
        assertTrue(body.contains("\"total_coins_spent_cents\""),
                "adjustCoins 白名单必须包含 total_coins_spent_cents（分存储的唯一 spent 写列）");
        // 白名单片段里不得再认旧元列名（javadoc 里的提及不算 —— 只查方法体内前段的
        // 白名单 if 条件行）。
        int guardIdx = body.indexOf("if (cents <= 0");
        assertTrue(guardIdx >= 0, "找不到 cents <= 0 早退条件 —— 早退语义（参数被拒返回 true）被改动了");
        String guard = body.substring(guardIdx, Math.min(body.length(), guardIdx + 400));
        assertTrue(guard.contains("total_coins_earned_cents") && guard.contains("total_coins_spent_cents"),
                "早退条件的白名单里必须认 cents 列名");
        assertTrue(!Pattern.compile("total_coins_(earned|spent)\",?\\s*\\)").matcher(guard).find()
                        && !guard.contains("equals(\"total_coins_earned\")")
                        && !guard.contains("equals(\"total_coins_spent\")"),
                "白名单不得再认冻结的旧元列名 —— 那会让迁移后的旧列复活，"
                        + "增量在下次重放时被 ×100 的元值覆盖。实际片段：\n" + guard);
    }
}
