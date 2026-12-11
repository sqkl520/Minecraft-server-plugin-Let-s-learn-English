package com.letslearnenglish.minecraftplugin.core.season;

import com.letslearnenglish.minecraftplugin.LetsLearnEnglish;
import com.letslearnenglish.minecraftplugin.config.ConfigManager;
import com.letslearnenglish.minecraftplugin.core.progress.Leaderboard.LeaderboardEntry;
import com.letslearnenglish.minecraftplugin.data.PlayerDataStore;
import org.bukkit.Server;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitScheduler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/**
 * PAPI 三态化（本批缺陷修复）：{@code SeasonManager.refreshCacheSync} 的三态收口 ——
 *
 * <ul>
 *   <li><b>读失败保留旧快照</b>（stale-while-revalidate）：旧榜快照优于把「读不到」
 *       发布成「全员未上榜」；</li>
 *   <li><b>冷启动 + 读失败</b>：快照本为空，渲染「未上榜」—— 这是<b>已登记的残余</b>
 *       （CHANGELOG Issues），本用例把它钉成显式行为，后续批次再治；</li>
 *   <li><b>成功刷新</b>：三态读（显式 4 参 {@code false} = 展示口径）的 entries
 *       照常进快照。</li>
 * </ul>
 *
 * <p><b>变异指向</b>：把 refreshCacheSync 的 {@code readFailed} 分支删掉
 * （无条件刷新），用例 1 变红 —— 失败的空 entries 会把旧快照覆盖成空榜。
 */
@DisplayName("SeasonManager.refreshCacheSync —— 三态读与 stale-while-revalidate")
class SeasonRefreshCacheReadFailureTest {

    private static final String PREFIX = "lle_";
    private static final UUID TOP1_ID = UUID.fromString("00000000-0000-0000-0000-00000000c701");

    @TempDir
    Path tempDir;

    private LetsLearnEnglish plugin;
    private ConfigManager configManager;
    private FileConfiguration config;
    private PlayerDataStore dataStore;
    private SeasonManager manager;
    private MockedStatic<org.bukkit.Bukkit> bukkit;

    @BeforeEach
    void setUp() {
        plugin = mock(LetsLearnEnglish.class);
        configManager = mock(ConfigManager.class);
        dataStore = mock(PlayerDataStore.class);

        config = new YamlConfiguration();
        config.set("database.type", "sqlite");
        config.set("database.sqlite.filename", "season-refresh.db");
        config.set("database.mysql.table-prefix", PREFIX);
        config.set("season.enabled", true);
        config.set("season.duration-days", 30);
        // 锚点 31 天前 → currentSeasonId=2 → isEnabled() 为真。
        config.set("season.anchor-date", LocalDate.now().minusDays(31).toString());
        config.set("season.announce", false);

        when(plugin.getConfigManager()).thenReturn(configManager);
        when(configManager.getMainConfig()).thenReturn(config);
        when(plugin.getDataFolder()).thenReturn(tempDir.toFile());
        Logger logger = Logger.getLogger("SeasonRefreshCacheReadFailureTest-" + System.nanoTime());
        logger.setUseParentHandlers(false);
        when(plugin.getLogger()).thenReturn(logger);
        when(plugin.getPlayerDataStore()).thenReturn(dataStore);
        when(plugin.getEconomy()).thenReturn(null);
        when(plugin.getProxyMessenger()).thenReturn(null);
        when(plugin.getMessageUtil())
                .thenReturn(mock(com.letslearnenglish.minecraftplugin.util.MessageUtil.class));

        Player online = mock(Player.class);
        when(online.getUniqueId()).thenReturn(TOP1_ID);
        when(online.isOnline()).thenReturn(true);

        // 调度器就地执行：refreshCacheAsync 的异步段在本线程跑完，断言时刻确定。
        Server server = mock(Server.class);
        BukkitScheduler scheduler = mock(BukkitScheduler.class);
        when(scheduler.runTaskAsynchronously(any(org.bukkit.plugin.Plugin.class), any(Runnable.class)))
                .thenAnswer(inv -> {
                    inv.<Runnable>getArgument(1).run();
                    return null;
                });
        when(scheduler.runTask(any(org.bukkit.plugin.Plugin.class), any(Runnable.class)))
                .thenAnswer(inv -> {
                    inv.<Runnable>getArgument(1).run();
                    return null;
                });
        when(scheduler.runTaskLaterAsynchronously(any(org.bukkit.plugin.Plugin.class),
                any(Runnable.class), anyLong())).thenReturn(null);
        when(server.getScheduler()).thenReturn(scheduler);
        when(plugin.getServer()).thenReturn(server);

        bukkit = mockStatic(org.bukkit.Bukkit.class);
        bukkit.when(org.bukkit.Bukkit::getOnlinePlayers).thenReturn(List.of(online));

        manager = new SeasonManager(plugin);
    }

    @AfterEach
    void tearDown() {
        if (bukkit != null) {
            bukkit.close();
        }
    }

    /** 先成功刷新一次，把 topCache 填上旧快照（stale-while-revalidate 的「旧」）。 */
    private void seedStaleSnapshot() {
        when(dataStore.loadRankedPlayersForPeriod(anyInt(), any(LocalDate.class),
                any(LocalDate.class), anyBoolean()))
                .thenReturn(new PlayerDataStore.RankedPlayersLoad(
                        List.of(new LeaderboardEntry(TOP1_ID, "Alice", 1000L, 0, 0, 0, 1)), false));
        manager.refreshCacheAsync();
        assertEquals(1, rankOf(TOP1_ID),
                "前置：旧快照应已就位（本用例自检）");
    }

    private int rankOf(UUID id) {
        return manager.getRankOf(id);
    }

    @Test
    @DisplayName("读失败 → topCache 保留旧快照，getRankOf 仍返回旧名次（stale-while-revalidate）")
    void refreshCacheSyncReadFailedKeepsStaleTopCache() {
        seedStaleSnapshot();
        assertEquals(1, rankOf(TOP1_ID), "前置：旧快照里 Alice 是第 1 名");

        // 下一班车读到失败：三态 readFailed=true（entries 为空不可当真值）。
        when(dataStore.loadRankedPlayersForPeriod(anyInt(), any(LocalDate.class),
                any(LocalDate.class), anyBoolean()))
                .thenReturn(new PlayerDataStore.RankedPlayersLoad(List.of(), true));
        manager.refreshCacheAsync();

        assertEquals(1, rankOf(TOP1_ID),
                "读失败必须保留旧快照 —— 把「读不到」发布成「全员未上榜」等于在榜单上"
                        + "抹掉所有人；旧快照只是「旧」，不是「无」");
        assertEquals(1, manager.getCurrentTopCached(10).size(),
                "旧快照的行数也必须原样保留");
    }

    @Test
    @DisplayName("冷启动 + 读失败 → 快照为空渲染「未上榜」（已登记残余，显式钉住）")
    void refreshCacheSyncColdStartFailureRendersUnranked() {
        // 从未成功刷新过（冷启动），第一次刷新就失败。
        when(dataStore.loadRankedPlayersForPeriod(anyInt(), any(LocalDate.class),
                any(LocalDate.class), anyBoolean()))
                .thenReturn(new PlayerDataStore.RankedPlayersLoad(List.of(), true));
        manager.refreshCacheAsync();

        assertEquals(-1, rankOf(TOP1_ID),
                "冷启动失败时快照为空 → getRankOf 返回 -1 → 占位符渲染「未上榜」。"
                        + "这是<b>已登记的残余</b>（CHANGELOG Issues：首次成功刷新前读失败"
                        + "仍渲染未上榜），后续批次再治；本用例把它钉成显式行为，"
                        + "防止有人把它当「已修复」而实际是回归");
        assertTrue(manager.getCurrentTopCached(10).isEmpty(),
                "冷启动失败不得凭空造出榜单行");
    }

    @Test
    @DisplayName("成功刷新 → 三态读的 entries 照常进快照（正向路径不回退）")
    void refreshCacheSyncSuccessRefreshes() {
        when(dataStore.loadRankedPlayersForPeriod(anyInt(), any(LocalDate.class),
                any(LocalDate.class), anyBoolean()))
                .thenReturn(new PlayerDataStore.RankedPlayersLoad(
                        List.of(new LeaderboardEntry(TOP1_ID, "Alice", 1000L, 0, 0, 0, 1)), false));
        manager.refreshCacheAsync();

        assertEquals(1, rankOf(TOP1_ID),
                "成功刷新必须照常把新榜写进快照 —— 三态化不得把正向路径也堵死");
    }
}
