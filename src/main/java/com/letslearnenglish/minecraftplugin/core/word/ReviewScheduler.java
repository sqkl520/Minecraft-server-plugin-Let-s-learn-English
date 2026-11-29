package com.letslearnenglish.minecraftplugin.core.word;

import com.letslearnenglish.minecraftplugin.LetsLearnEnglish;
import com.letslearnenglish.minecraftplugin.data.PlayerDataStore;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

public class ReviewScheduler {

    private static final long CACHE_TTL_MS = TimeUnit.SECONDS.toMillis(30);

    /**
     * 内置默认复习档位（小时）：1h / 6h / 24h / 72h / 168h(7d)。
     *
     * <p>取值与出厂 {@code config.yml} 的 {@code word-system.review.intervals}
     * （{@code [1, 6, 24, 72, 168]}）逐字一致 —— 这不是"另一套参数"，就是出厂档位本身，
     * 只是在这里再存一份常量，以便配置读空时能继续按出厂行为工作。
     *
     * <p>为什么需要这份兜底：{@code YamlConfiguration#getIntegerList} 在<b>键缺失</b>时会回落到
     * defaults（{@code JavaPlugin#reloadConfig} 先 {@code setDefaults(getResource("config.yml"))}，
     * 出厂值把这一半兜住了）；但服主显式写 {@code intervals: []} 时 defaults 救不了 ——
     * 键存在、值就是空列表，读到的是真空表。此时若放任 {@code reviewIntervalsSize = 0}，
     * 读侧 {@code reviewCount >= reviewIntervalsSize} 对任何词都恒成立，每个词都被判为
     * "已掌握"塞进 30 天 mastered 池 —— 复习提醒事实上停摆一个月，而构造器零日志，
     * 服主完全无从察觉。故空表一律按出厂档位继续工作，并 WARNING 点名该键。
     */
    private static final int[] DEFAULT_REVIEW_INTERVALS_HOURS = {1, 6, 24, 72, 168};

    private final LetsLearnEnglish plugin;
    private final WordManagerImpl wordManager;
    private final PlayerDataStore playerDataStore;
    private final int reviewIntervalsSize;
    private final long[] reviewIntervalsMs;
    private final long masteredReviewIntervalMs;

    private final Map<UUID, CacheEntry> dueWordCache = new ConcurrentHashMap<>();
    // FIX-REVIEW-01 去重：记住每个玩家上次收到复习通知的自然日（内存态，跨天自动失效）
    private final Map<UUID, java.time.LocalDate> lastNotifiedDate = new ConcurrentHashMap<>();

    public ReviewScheduler(LetsLearnEnglish plugin, WordManagerImpl wordManager,
                           PlayerDataStore playerDataStore) {
        this.plugin = plugin;
        this.wordManager = wordManager;
        this.playerDataStore = playerDataStore;

        List<Integer> intervals = plugin.getConfigManager().getMainConfig()
                .getIntegerList("word-system.review.intervals");
        // FIX-REVIEW-EMPTY（Round 31）：显式写 `intervals: []` 时 defaults 兜不住 —— 键在、值就是
        // 空表。若放任 reviewIntervalsSize=0，读侧 `reviewCount >= reviewIntervalsSize` 对任何词
        // 恒真，全部词被塞进 30 天 mastered 池；而本类零日志，服主无从察觉。
        // 修复必须两条一起：WARNING 让服主能看见配置错误，回落出厂档位让复习照常工作。
        // 只做告警 = 功能还是坏的；只做回落 = 配置错误被掩盖。
        if (intervals.isEmpty()) {
            plugin.getLogger().warning("[Config Audit] 'word-system.review.intervals' is empty"
                    + " (it is present in config.yml but has no entries). Left as-is, every word"
                    + " would be treated as mastered and review reminders would degrade to the"
                    + " 30-day mastered cycle. Falling back to the built-in defaults "
                    + Arrays.toString(DEFAULT_REVIEW_INTERVALS_HOURS) + " (hours)."
                    + " Please check the 'word-system.review.intervals' key in config.yml.");
            List<Integer> builtInDefaults = new ArrayList<>(DEFAULT_REVIEW_INTERVALS_HOURS.length);
            for (int hours : DEFAULT_REVIEW_INTERVALS_HOURS) {
                builtInDefaults.add(hours);
            }
            intervals = builtInDefaults;
        }
        this.reviewIntervalsSize = intervals.size();
        this.reviewIntervalsMs = new long[reviewIntervalsSize];
        for (int i = 0; i < reviewIntervalsSize; i++) {
            reviewIntervalsMs[i] = TimeUnit.HOURS.toMillis(intervals.get(i));
        }

        int masteredDays = plugin.getConfigManager().getMainConfig()
                .getInt("word-system.review.mastered-review-interval-days", 30);
        this.masteredReviewIntervalMs = TimeUnit.DAYS.toMillis(masteredDays);
    }

    public void checkAndNotifyReviews() {
        // MC-2（S-H）/ PF-MC-05：任务体内门（点读 config，reload 即时生效）——
        // 单词模块总门关闭、或复习子开关关闭时整个任务静默 no-op。
        // LetsLearnEnglish 侧的排程只在 enable 时判一次（reload 不重建任务），
        // 故这里的体内门是 reload 后"关得干净"的唯一保障，也是 word 总开关的兜底。
        if (!plugin.getConfigManager().isWordSystemEnabled()
                || !plugin.getConfigManager().getMainConfig()
                        .getBoolean("word-system.review.enabled", true)) {
            return;
        }
        java.time.LocalDate today = java.time.LocalDate.now();
        for (Player player : Bukkit.getOnlinePlayers()) {
            // R1/R4：玩家侧提醒总开关。放在去重判断之前，且**不**放进 getDueReviewWords ——
            // due 词计算是复习页/学习功能依赖，关提醒不应让复习功能失能，只该停止推送。
            if (!playerDataStore.getProfileSettingsReadOnly(player.getUniqueId()).isRemindersEnabled()) {
                continue;
            }
            // 同一玩家同一天只提醒一次（30 秒 TTL 缓存 + 5 分钟定时任务原本会反复刷屏）
            if (today.equals(lastNotifiedDate.get(player.getUniqueId()))) {
                continue;
            }
            List<String> dueWords = getDueReviewWords(player.getUniqueId());
            if (!dueWords.isEmpty()) {
                notifyPlayer(player, dueWords);
                lastNotifiedDate.put(player.getUniqueId(), today);
            }
        }
    }

    /**
     * 跨天清理复习通知去重态（由午夜任务调用）。不清理也能工作
     * （日期比对天然失效），这里顺手释放离线玩家的内存。
     */
    public void clearNotifiedDates() {
        lastNotifiedDate.clear();
    }

    /**
     * R13-M4 quit 清理钩：清玩家的 due 词缓存条目（只增不删的口径与本类其他清理
     * 同族）——quit 后 rejoin 首次 getDueReviewWords cache miss 重查 DB 重建，
     * TTL 语义不变，仅内存回收；中断玩家在途条目不再永留。由
     * PlayerJoinListener.onPlayerQuit 经 wordManager.getReviewScheduler() 调用。
     */
    public void unloadPlayer(UUID playerId) {
        dueWordCache.remove(playerId);
    }

    public List<String> getDueReviewWords(UUID playerId) {
        long now = System.currentTimeMillis();

        CacheEntry cached = dueWordCache.get(playerId);
        if (cached != null && (now - cached.timestamp) < CACHE_TTL_MS) {
            return cached.words;
        }

        Map<String, Long> lastReviewTimes = playerDataStore.getLastReviewTimes(playerId);
        Map<String, Integer> reviewCounts = playerDataStore.getReviewCounts(playerId);
        List<String> dueWords = computeDueWords(lastReviewTimes, reviewCounts, now);

        dueWordCache.put(playerId, new CacheEntry(dueWords, now));
        return dueWords;
    }

    /**
     * PAPI 展示路径的<b>只读</b>待复习词数 —— 本方法自身不碰 DB、不写 {@link #dueWordCache}。
     *
     * <p><b>为什么需要它（而不是直接用 {@link #getDueReviewWords}）</b>：后者在 cache miss
     * 时会调 {@code PlayerDataStore.getLastReviewTimes} / {@code getReviewCounts}，而那两个
     * 方法用的是 {@code computeIfAbsent} —— 对<b>任何</b> UUID 都会建出一张空 map。已下线
     * 玩家（{@code unloadPlayerData} 清掉了两张 map）因此会被算成「0 个待复习」：一个
     * 看起来完全可信的<b>假数</b>。所以本方法走非创建式快照
     * {@code getReviewProgressIfLoaded}，miss 直接回答「不知道」。另外它不写
     * {@link #dueWordCache} —— 展示路径不该顺手替别的模块灌条目（那会让复习会话拿到
     * 一份不是自己算的缓存）。
     *
     * <p><b>纯内存 —— 但这只覆盖本方法，不覆盖占位符整体</b>：本方法内部整条链路只读
     * {@code PlayerDataStore} 里两张 {@code ConcurrentHashMap} 的现值，零 SELECT、不抢
     * {@code connectionLock}。然而调用方（{@code LLEPapiExpansion}）在走到本方法<b>之前</b>
     * 已经先做了一次隐私门读取（{@code loadProfileSettingsForDisplay}），那一步在隐私缓存
     * miss 时是同步 SELECT。所以「{@code %lle_review_due%} 是零 SELECT 的」这句话对
     * <b>本方法</b>成立、对<b>占位符整体</b>不成立 —— 写文档时必须把这一层说清楚，
     * 否则下一个人会按「反正它不碰库」去删外层缓存，主线程上就多出一条 SELECT。
     *
     * <p><b>新鲜度（这是它的真实边界，别按别的数字规划）</b>：
     * <ul>
     *   <li>本方法<b>没有</b>自己的 TTL 缓存，读的是内存现值 —— 本层不施加任何陈旧窗口。</li>
     *   <li><b>但外层施加了</b>：{@code %lle_review_due%} 的解析结果会被
     *       {@code LLEPapiExpansion} 的外层缓存按「非空即缓存 30 秒」冻结
     *       （见其 {@code shouldCacheOuter}）。所以玩家眼里这个数字<b>最坏陈旧 30 秒</b>——
     *       那是外层缓存的语义，不是本方法的。要判断「这个数会滞后多久」必须把两层一起看，
     *       只看这一层会得出「即时准确」的错误结论。</li>
     *   <li>单服语义下<b>数据源本身</b>是即时准确的：本进程的 {@link #recordReview} /
     *       {@link #seedReview} / {@link #resetReview} 改的就是这两张 map，写完整好即可见
     *       （再叠加上面那 30 秒展示窗口）。</li>
     *   <li><b>多子服共享同一个 MySQL 时这个数字没有收敛点</b>：另一台服的写入不会回流到
     *       本服内存。{@code fillMissing} 的「只补缺失、不覆盖」只在 map 里已有该词时才成立，
     *       所以它挡不住旧时间戳留在内存里 —— 但 {@code /lea reload} 会先
     *       {@code clearCache()} 清空整张 map 再从库重建，因此<b>重载确实会</b>让它收敛到
     *       库里的值。问题在<b>重进服</b>：quit 的全量落盘会把本服内存里的旧值 UPSERT 回库
     *       （{@code word_progress} 的 {@code last_review_time} 在写入列里），于是本服把
     *       其他子服刚写进去的值覆盖掉，rejoin 读回的是自己的旧值。所以重进服是<b>发散点而
     *       不是收敛点</b>，多子服下唯一可靠的收敛方式是重载。期间数字可能偏大（别的服刚
     *       复习过的词在本服仍算到期）也可能偏小（别的服新学的词本服还不知道），方向不定。
     *       这是本占位符的已知限制，不要在单服语义下调过的口径上按多子服规划。</li>
     * </ul>
     *
     * <p><b>为什么本层不加 30s TTL（R-49 修正了这里的旧推理）</b>：旧注释说「加 TTL 会让
     * 数字在过期瞬间变空（空串 = 未知）」，<b>那条推理不成立</b> ——
     * {@code LLEPapiExpansion.resolveCache} 的条目过期后会重新跑 {@code resolveRequest}，
     * 拿到的仍是内存现值，而不是空串。本层不加 TTL 的真实理由是别的两条：
     * ① 本方法的成本就是一次内存遍历（远低于 rank 那种 O(玩家数) 查询），没有摊销收益；
     * ② 再加一层 TTL 只会凭空引入第二个陈旧窗口，而外层已经有一个了 —— 两层各自的
     * 过期时刻不一致时，读者根本无法判断「这个数到底滞后多久」。真要修跨服漂移得在库上
     * 做版本号/时间戳同步，属另一个量级的改造，不是加缓存能解决的。
     *
     * <p><b>三层「未知」判据</b>（缺一不可，见 {@code PlayerDataStore} 的说明）：
     * ① {@code null} UUID；② {@code isStatsUnloaded}（本次会话读失败，缓存是空壳）；
     * ③ 快照为 {@code null}（从未载入 / 已下线 / reload 清空后未重载 —— 由
     * {@code PlayerDataStore.reviewProgressReadComplete} 判定，不只看 map 在不在）。
     *
     * @param playerId 目标玩家；{@code null} 返回 {@code null}（未知）
     * @return 待复习词数（{@code 0} 是<b>已确认</b>的结论，可以返回）；{@code null} = 未知
     *         （数据不可信 / 本次会话读失败），调用方应据此显示空串而不是 0
     */
    public Integer getDueReviewCountReadOnly(UUID playerId) {
        if (playerId == null) {
            return null;
        }
        // 读失败后的内存是「空壳」而非「真的是 0」—— 与展示层的既有口径同源
        // （PlayerDataStore.isStatsUnloaded，DataExporter / LearnCommand 走同一个判据）。
        if (playerDataStore.isStatsUnloaded(playerId)) {
            return null;
        }
        PlayerDataStore.ReviewProgressSnapshot snapshot =
                playerDataStore.getReviewProgressIfLoaded(playerId);
        if (snapshot == null) {
            return null; // 不在内存 / 未完整读过 = 未知，绝不是「0 个」
        }
        return computeDueWords(snapshot.lastReviewTimes(), snapshot.reviewCounts(),
                System.currentTimeMillis()).size();
    }

    /**
     * 到期判据的<b>唯一实现</b> —— {@link #getDueReviewWords} 与
     * {@link #getDueReviewCountReadOnly} 都只调这一个方法。
     *
     * <p><b>为什么必须只此一份</b>：本项目的「复习会话拿到的词列表」与「PAPI 数到的个数」
     * 是同一份事实的两个出口。如果各写一个循环，任何一次「顺手调整间隔算法」都会只改到一处，
     * 于是计分板说有 7 个待复习、点进去复习会话却只给 5 个 —— 这类漂移在测试里通常不可见
     * （两边各自都自洽），只在玩家眼里表现为「数字对不上」。
     *
     * <p>入参只有内存 map + now，不含任何 IO/缓存副作用，纯函数。（两张 map 允许来自不同
     * 快照时刻：生产上它们是同一 playerId 的两张独立缓存，判定对单侧的并发改动是弱一致的，
     * 与抽出前逐字相同。）
     *
     * @param lastReviewTimes 词 → 上次复习时间戳（{@code <= 0} = 从未排程哨兵）
     * @param reviewCounts    词 → 已完成复习次数；缺键的词跳过
     * @param now             当前时刻（毫秒），由调用方取一次，供本方法内所有比较共用
     * @return 已到期的词（新列表，调用方可自由持有/缓存）
     */
    private List<String> computeDueWords(Map<String, Long> lastReviewTimes,
                                         Map<String, Integer> reviewCounts, long now) {
        List<String> dueWords = new ArrayList<>();

        for (Map.Entry<String, Long> entry : lastReviewTimes.entrySet()) {
            String word = entry.getKey();
            long lastReview = entry.getValue();
            Integer reviewCount = reviewCounts.get(word);

            if (reviewCount == null) {
                continue;
            }

            // slice-10-logic-01：0 = 「从未排程」哨兵而非 1970 时间戳，不拦则永久 due。
            if (lastReview <= 0) {
                continue;
            }

            // R-49：档位下标必须<b>双侧</b>钳制，只判上界不够。
            //
            // 负数的来源不是应用层（{@code resetReview} 是 {@code put(0)} 而不是减一，
            // {@code recordReview} 是 {@code merge(+1)}，两者都不可能落到负数），
            // 只可能是 DB 被手工改坏 / 迁移残留 / 别的进程写了非法值。但后果不是「这个
            // 词算错」这么轻：本方法是<b>两个出口共用的唯一判据</b>（复习会话的
            // getDueReviewWords 与计分板的 getDueReviewCountReadOnly），一旦下标越界：
            //   · getDueReviewCountReadOnly 抛 → LLEPapiExpansion 的
            //     catch (RuntimeException) 接住 → 每 30 秒刷一条与真实原因无关的 WARNING；
            //   · getDueReviewWords 抛 → checkAndNotifyReviews 带着异常退出 →
            //     <b>Bukkit 的 repeating task 一旦抛出就被取消</b> → 复习提醒永久停摆，
            //     日志里只有一条堆栈，没有人会把它和「某行 review_count 是负数」联系起来。
            //
            // 0 是<b>合法</b>值（{@code intervals[0]} = 1h），不能拦。负数按<b>档位 0</b>
            // （最短间隔）处理，理由是这是唯一「自愈」的方向：该词会很快再次到期、被玩家
            // 复习一次，{@code recordReview} 的 {@code merge(wordLower, 1)} 把它从 -1
            // 抬到 0，脏数据当轮就消失。其他两种钳法都更差 —— 按 mastered 池（30 天）
            // 会让坏数据静默压制提醒一个月，与「宁可多提醒一次，不可少提醒一次」的
            // 本类既有取舍相反；直接跳过则让该词永久不再被提醒（等价于静默丢弃）。
            int intervalIndex = Math.max(reviewCount, 0);
            long nextReviewTime;
            if (intervalIndex >= reviewIntervalsSize) {
                // Word has completed all Ebbinghaus intervals — enter low-frequency
                // MASTERED review pool with a configurable long-interval cycle
                nextReviewTime = lastReview + masteredReviewIntervalMs;
            } else {
                nextReviewTime = lastReview + reviewIntervalsMs[intervalIndex];
            }

            if (now >= nextReviewTime) {
                dueWords.add(word);
            }
        }

        return dueWords;
    }

    private void notifyPlayer(Player player, List<String> dueWords) {
        String message = plugin.getMessageUtil().getPlayerMessage(player,
                "review.notification", "count", String.valueOf(dueWords.size()));
        player.sendMessage(message);
    }

    public void recordReview(UUID playerId, String word) {
        playerDataStore.recordReview(playerId, word);
        dueWordCache.remove(playerId);
    }

    /**
     * H5：普通学习结算时为答过的词写入复习种子。
     * 种子语义：lastReviewTime=now、reviewCount=0 → 读侧 getDueReviewWords
     * 算出 nextReview = now + intervals[0]，未到期前不会立即 due。
     */
    public void seedReview(UUID playerId, String word) {
        // slice-10-dc-01：读侧把 lastReview <= 0 当「从未排程」（本类 :255），但
        // PlayerDataStore.seedReview 的 guard 是 containsKey —— DB 里未作答词的空行
        // last_review_time 恰为 0，键存在即空转，词被永久锁在复习池外。写侧补同一口径：
        // 0 值按未排程处理，走 resetReview（无条件写 now/0），已有真实种子仍是幂等覆盖。
        Long lastReview = playerDataStore.getLastReviewTimes(playerId).get(word.toLowerCase());
        playerDataStore.seedReview(playerId, word);   // 仍先走：补 mastery 行，否则种子落不了盘
        if (lastReview != null && lastReview <= 0L) {
            playerDataStore.resetReview(playerId, word);
        }
        dueWordCache.remove(playerId);
    }

    /**
     * H5：复习答错时重置该词的间隔（reviewCount→0、lastReviewTime=now）。
     * 下次 due = now + intervals[0]（默认 1h），很快会再提醒。
     */
    public void resetReview(UUID playerId, String word) {
        playerDataStore.resetReview(playerId, word);
        dueWordCache.remove(playerId);
    }

    private static class CacheEntry {
        final List<String> words;
        final long timestamp;

        CacheEntry(List<String> words, long timestamp) {
            this.words = words;
            this.timestamp = timestamp;
        }
    }
}