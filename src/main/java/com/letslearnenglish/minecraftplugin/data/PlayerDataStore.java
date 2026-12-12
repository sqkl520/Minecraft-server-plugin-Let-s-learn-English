package com.letslearnenglish.minecraftplugin.data;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;

import com.letslearnenglish.minecraftplugin.data.DifficultWord;

import com.letslearnenglish.minecraftplugin.LetsLearnEnglish;
import com.letslearnenglish.minecraftplugin.core.progress.Leaderboard.LeaderboardEntry;
import com.letslearnenglish.minecraftplugin.core.word.LearningSession;
import org.bukkit.plugin.IllegalPluginAccessException;

/**
 * Player Data Store
 *
 * Manages all player-related data including:
 * - Word mastery levels
 * - Review schedules
 * - Learning statistics
 * - Session state tracking
 *
 * Uses an in-memory cache with database persistence.
 * All cache operations are thread-safe via ConcurrentHashMap.
 */
public class PlayerDataStore {

    /**
     * R9/P1-B：错题本"收录阈值"——与 {@code WordLearningManager.trackWrongAnswer}
     * 的"第 3 次答错才提示已加入错题本"文案保持单一真相。
     * {@code difficult_words} 表在首次答错即建行（计数器用途），展示侧必须按此阈值过滤。
     */
    public static final int WRONG_BOOK_MIN_WRONG_COUNT = 3;

    private final LetsLearnEnglish plugin;
    private final DatabaseManager databaseManager;

    private final Map<UUID, Map<String, Double>> wordMasteryCache;
    private final Map<UUID, Map<String, Long>> lastReviewTimeCache;
    private final Map<UUID, Map<String, Integer>> reviewCountCache;
    private final Map<UUID, Map<String, Integer>> correctCountCache;
    private final Map<UUID, Map<String, Integer>> incorrectCountCache;
    private final Map<UUID, PlayerStats> playerStatsCache;
    private final Set<UUID> activeSessionPlayers;
    private final Map<UUID, Set<String>> masteredWordsCache;
    private final Map<UUID, ProfileSettings> profileSettingsCache;
    private final Map<UUID, Map<String, DifficultWord>> difficultWordsCache;
    private final Map<UUID, Map<String, Integer>> wrongCountCache;

    /**
     * r10-s16dc-02：{@code difficultWordsCache} 里的条目是否来自<b>一次完整成功的读</b>。
     *
     * <p>为什么删除方向需要这个证据：{@link #flushDifficultWords} 的删除方向推理是
     * 「DB 有、内存没有 ⇒ 玩家删掉了这个词」。这条推理的唯一合法前提是"内存那份表
     * 完整覆盖了 DB 的内容"，而这只在"上次读成功且此后没有整表作废"时成立。
     * 两种不成立的情形都会造成误删：① 读失败（表可能是空表）；
     * ② 表只由 {@link #addDifficultWord} 的 {@code computeIfAbsent} 建出（只含刚写入的那一个词）。
     * 两者若被当成权威，flush 就会把其余 DB 行逐条 DELETE。故把"读完整过"单独记下来，
     * 而不是从"表非 null"去猜 —— 非 null 与完整是两件事。
     */
    private final Set<UUID> difficultWordsReadComplete;

    /**
     * R-49：{@code lastReviewTimeCache} / {@code reviewCountCache} 里的条目是否来自
     * <b>一次完整成功的读</b>（{@link #loadPlayerData} 的两段 fill 都跑通）。
     *
     * <p><b>为什么不能再靠「map 非 null」判「数据可信」</b>：这两张 map 有<b>六个</b>
     * 会建空表的创建点 —— {@link #updateWordProgress}（无条件）、{@link #recordReview} /
     * {@link #seedReview} / {@link #resetReview}（各词一次），以及
     * {@link #getLastReviewTimes} / {@link #getReviewCounts} 这两个创建式访问器。
     * 于是「内存里有一张空表」既可能是「这个玩家确实一个复习词都没有」，也可能是
     * 「谁刚刚 {@code computeIfAbsent} 了一下」。展示路径（{@code %lle_review_due%}）
     * 必须能区分这两者，否则发布的是编造的事实。
     *
     * <p><b>本条修的是哪条具体故障链</b>：{@code /lea reload} → {@code clearCache()} 清空
     * 两张 map（刻意不重新 load 在线玩家，见 HotReloadManager）→ 5 分钟内复习提醒任务
     * 对在线玩家调 {@code checkAndNotifyReviews → getDueReviewWords} → 两个
     * {@code computeIfAbsent} 把空表建回来 → 展示层拿到<b>非 null 的空快照</b> → 显示
     * 一个看起来完全可信的「0 个待复习」，且因非空被外层缓存冻 30 秒。同时
     * {@code /le review} 会回「没有待复习的词」——两个错误互相印证。
     *
     * <p><b>为什么用标记而不是「miss 时先 load」</b>：{@link #getReviewProgressIfLoaded}
     * 跑在 PAPI 的主线程路径上，而 {@link #loadPlayerData} 是同步 SELECT 且抢
     * {@code connectionLock} —— 那正是本次改动要消灭的东西。标记能把「不可信」与
     * 「可信的 0」分开，同时保持零 IO。
     *
     * <p><b>置位必须是「读成功」的全部后置条件</b>，见 {@link #loadPlayerData} 里那一行
     * 的注释 —— 提前置位或放进 catch，会让读失败后的空壳被当成真值，本字段就失去了
     * 存在的全部意义。
     */
    private final Set<UUID> reviewProgressReadComplete;

    /**
     * B2b（R3-b）：近期已答词窗口 —— 词（小写）→ 最后一次答题的 epoch ms。
     *
     * <p><b>刻意纯内存、不落库</b>：它只是"开局别马上重出刚答过的题"这一交互优化，
     * 窗口以分钟计（默认 30），退服 / 重启 / reload 后清空完全可接受；
     * 长期记忆由 {@code lastReviewTimeCache} 里的复习种子承担，两者互不替代。
     *
     * <p>因此本字段<b>不进</b> {@link #savePlayerDataInternal} 的写路径，也不参与
     * {@code dirtyWords} 脏标记体系 —— 它没有"待落盘"语义，把它塞进写路径只会
     * 让每轮保存多一次无意义的 SQL 绑定。
     */
    private final Map<UUID, Map<String, Long>> recentAnswerCache = new ConcurrentHashMap<>();

    // H10：玩家名缓存（join 时由主线程写入，savePlayerData 读出随 UPSERT 落盘）。
    // 不走 Bukkit API，保证异步保存线程安全；quit 时随 unload 清理。
    private final Map<UUID, String> playerNameCache;

    // ===== 今日计数器（内存懒清零，服务器时区自然日）=====
    // 每个条目记录 (日期, 计数)；读写时若日期 != 今天则视为 0 并顺手重置。
    //
    // Round 17：两者都已有 DB 真源（answer → daily_answer_counters，
    // ai round → ai_round_counters），seed / 异步落库见 incrementTodayAnswerCount /
    // incrementTodayAiRound。因此「重启/关服丢失」不再是可接受代价：内存只是缓存，
    // 真值在库，任何 miss 都会先回读再判定（原始注释「重启/关服丢失是可接受的」
    // 描述的正是被修掉的那个缺陷 —— 防刷上限被退服重进/重启重置）。
    private final Map<UUID, TodayCounter> todayAnswerCountCache;
    private final Map<UUID, TodayCounter> todayAiRoundCache;

    // R-28：AI 对话累计次数缓存（镜像 player_data.conversation_count）。
    // join 时随 loadPlayerData 载入；incrementConversationCount 先改缓存再即时落库，
    // 让 AI_CHAT_10/50 成就计数跨重启不丢。
    private final Map<UUID, Integer> conversationCountCache;

    // Phase 3 S-A（H11）：错题本累计攻克词数缓存（镜像 player_data.wrong_book_cleared）。
    // join 时随 loadPlayerData 载入；incrementWrongBookCleared 先改缓存再即时落库
    // （绝对值 UPSERT，同 R-28 pattern），让 WRONG_BOOK_CLEARED 成就计数跨重启不丢。
    private final Map<UUID, Integer> wrongBookClearedCache;

    // ===== R7-A：脏标记（增量落库）=====
    // 语义：dirtyPlayers / dirtyWords 只记录"自上次成功落盘后有哪些玩家、哪些词被改过"，
    // 用来把周期全量保存（遍历整个 wordMasteryCache，7 列全写）降成"只写变过的词"。
    //
    // 不变式（违反即数据丢失且无报错）：
    //   ① 任何写入 word_progress 相关 5 个 map（mastery / correct / incorrect /
    //      lastReviewTime / reviewCount）或 player_data 统计的公开方法都必须调用
    //      markDirty / markWordDirty 之一；
    //   ② 标记只在 commit 成功之后清理，失败保留标记供下轮重试；
    //   ③ 全量路径（savePlayerData / unloadPlayerData / onDisable）是兜底，永远保留。
    private final Set<UUID> dirtyPlayers = ConcurrentHashMap.newKeySet();
    /** 只记"哪些词脏"；值为上限型集合（ConcurrentHashMap.newKeySet）。 */
    private final Map<UUID, Set<String>> dirtyWords = new ConcurrentHashMap<>();

    /**
     * 全量兜底周期：同一玩家每 12 次增量保存后强制走一次全量。
     *
     * <p>为什么用计数器而不是"每小时"：本类没有常驻时钟源，按时间需要再存一个
     * per-player 时间戳并在每次 saveDirty 里比较 {@code System.currentTimeMillis()}
     * ——多一个可变字段、且"服务器空闲一小时"时会白跑全量。计数器无状态、可复现，
     * 且在默认 5 分钟保存间隔下 = 约 1 小时一次全量，与时间方案等价但更简单。
     *
     * <p>为什么计数<b>按玩家</b>而非全局 {@code AtomicInteger}：全局计数器时
     * 每 12 次调用只有 1 个玩家走全量，在线人数越多、单个玩家轮到全量的间隔越长
     * （100 人时约 8 小时），兜底强度随人数稀释；按玩家计数则恒定 ≈ 1 小时/人。
     *
     * <p>兜底的意义：即便某个写入点漏标 markDirty（本流最高风险），最坏也只丢
     * {@value #FULL_SAVE_EVERY_N_DIRTY_SAVES}× 保存间隔（默认约 1 小时）内的这部分数据，
     * 而不是"永不落库"。
     *
     * <p><b>R7-C（P1-2）注意</b>：本常量只管"有写入的轮次"。只对活跃轮次计数的兜底对
     * 漏标玩家结构性不可达（漏标 = 没有标记 = 与空闲不可区分），因此另设
     * {@link #IDLE_FULL_SAVE_EVERY_N_ROUNDS} 覆盖空转轮次。
     */
    private static final int FULL_SAVE_EVERY_N_DIRTY_SAVES = 12;

    /**
     * R7-C（P1-2）：空闲兜底周期 —— 同一玩家连续 36 个保存轮次<b>没有任何脏标记</b>
     * 时，强制走一次全量。
     *
     * <p>为什么必须有这一档：漏标玩家（某个写入点忘记 markDirty）在类内看起来就是
     * "完全空闲的玩家"——两者的可观察状态一模一样。任何只在"有写入的轮次"计数的兜底，
     * 对漏标玩家都<b>永不触发</b>，这正是 R7-A 兜底的原始缺陷（计数器在第一道
     * {@code if (!hasWords && !hasStats) return;} 门后，漏标玩家永远过不了那道门）。
     *
     * <p>为什么是 36 而不是 12：如果空转轮也按 12 计，完全空闲的玩家会被每小时
     * 全量重写一遍，本流"空闲玩家不再被全量重写"的收益就退化成"11/12 轮零 SQL"
     * （相对改造前仍省约 92%，但把最能省的场景吃掉了）。取 36 = 12 的 3 倍：
     * <ul>
     *   <li>空转玩家 36 轮里 35 轮零 SQL（≈ 97% 的轮次不产生任何写）；</li>
     *   <li>漏标数据的最坏滞后从"永不纠正"收敛到 36 × 保存间隔（默认 5 分钟 → 约 3 小时）。</li>
     * </ul>
     * 取值依据："漏标"与"真空闲"不可区分时只能给上界；3 小时对 total_score 这类
     * 绝对值覆写的统计可接受，且 quit / onDisable / reload 的三处全量仍会兜住下线玩家。
     * 之所以不再加"疑似漏标"探测：那要求每个写入口自证"我写过但没标脏"，
     * 等于把兜底建在漏标者身上——逻辑上不成立。
     */
    private static final int IDLE_FULL_SAVE_EVERY_N_ROUNDS = 36;

    /** 每个玩家"有写入"的增量保存次数（触发 {@link #FULL_SAVE_EVERY_N_DIRTY_SAVES}）；随 unload/clearCache 清理。 */
    private final Map<UUID, Integer> dirtySaveCount = new ConcurrentHashMap<>();

    /**
     * R7-C（P1-2）：每个玩家"连续空转"的保存轮次（触发 {@link #IDLE_FULL_SAVE_EVERY_N_ROUNDS}）。
     * 有写入的轮次会把它清零，因此它衡量的是"连续空闲了多久"，不是"总共空闲了多少轮"。
     * 随 unload/clearCache 清理。
     */
    private final Map<UUID, Integer> idleSaveCount = new ConcurrentHashMap<>();

    /**
     * 每次 {@link #markDirty}/{@link #markWordDirty} 递增的写入序号（按玩家）。
     *
     * <p>为什么需要它：保存线程在循环里逐词读值，主线程可能在"读完某词"与"commit"之间
     * 又改同一个词。此时 {@code dirtyWords} 里的 add 是 no-op（词已在集合里），commit 后
     * 若照常清标记，那次更新的值就丢了 —— 而且要等到 12 轮后的全量兜底才会被纠正。
     * 因此：保存开始时记下序号，commit 后只有当序号<b>没有变化</b>才清标记；
     * 有变化就整批保留，下一轮重写（冗余写一次，绝不多丢一次）。
     */
    private final Map<UUID, AtomicLong> playerWriteSeq = new ConcurrentHashMap<>();

    /**
     * F4 修复：每玩家"缓存世代号" —— {@link #unloadPlayerData} 使该玩家内存态整体作废时 +1，
     * 派发侧捕获当时的代际（见 {@link #runIfSameEpoch}）。
     * 与 {@link #playerWriteSeq} 语义正交：后者问"有没有新写入"，本表问"派发时那一代缓存还在不在"。
     */
    private final Map<UUID, AtomicLong> playerCacheEpoch = new ConcurrentHashMap<>();

    /** EH-02：该玩家统计列本轮<b>没读出来</b>；落盘侧据此不写 player_data 行（fail-closed）。 */
    private final Set<UUID> statsUnloaded = ConcurrentHashMap.newKeySet();

    /** CT-01：saveProfileSettings 写失败过的玩家（让 hasPendingWrites 能看见 profile 失败面）。 */
    private final Set<UUID> profileSaveFailed = ConcurrentHashMap.newKeySet();
    /**
     * F4 修复：派发异步 DB 写，任务体先校验缓存世代；世代已变则自我作废。
     *
     * <p>缺陷：三个 wrong-count 派发点的任务体只捕获 {@code playerId} / {@code wordLower}，
     * 不校验玩家是否已下线。quit 时 {@link #unloadPlayerData} 先全量落盘再清缓存，
     * <b>不等待也不取消</b>在途任务 —— 迟到的任务仍会向 {@code difficult_words} 写入/删除行，
     * 污染"已 quit 落盘"的状态，重进服时被 {@code loadDifficultWordsFromDB} 读回。
     */
    private void runIfSameEpoch(UUID playerId, Runnable task) {
        AtomicLong epoch = playerCacheEpoch.computeIfAbsent(playerId, k -> new AtomicLong());
        long at = epoch.get();
        try {
            plugin.getServer().getScheduler().runTaskAsynchronously(plugin,
                    () -> { if (epoch.get() == at) { task.run(); } });
        } catch (IllegalPluginAccessException | IllegalStateException ignored) {
            // 关服窗口调度器已关：静默弃（与同类派发点同口径 —— 停用窗口里迟到的
            // 写本来就会被 unloadPlayerData 的落盘覆盖，丢掉它是正确终态）。
        }
    }

    public PlayerDataStore(LetsLearnEnglish plugin, DatabaseManager databaseManager) {
        this.plugin = plugin;
        this.databaseManager = databaseManager;
        this.wordMasteryCache = new ConcurrentHashMap<>();
        this.lastReviewTimeCache = new ConcurrentHashMap<>();
        this.reviewCountCache = new ConcurrentHashMap<>();
        this.correctCountCache = new ConcurrentHashMap<>();
        this.incorrectCountCache = new ConcurrentHashMap<>();
        this.playerStatsCache = new ConcurrentHashMap<>();
        this.activeSessionPlayers = ConcurrentHashMap.newKeySet();
        this.masteredWordsCache = new ConcurrentHashMap<>();
        this.profileSettingsCache = new ConcurrentHashMap<>();
        this.difficultWordsCache = new ConcurrentHashMap<>();
        this.wrongCountCache = new ConcurrentHashMap<>();
        this.difficultWordsReadComplete = ConcurrentHashMap.newKeySet();
        this.reviewProgressReadComplete = ConcurrentHashMap.newKeySet();
        this.playerNameCache = new ConcurrentHashMap<>();
        this.todayAnswerCountCache = new ConcurrentHashMap<>();
        this.todayAiRoundCache = new ConcurrentHashMap<>();
        this.conversationCountCache = new ConcurrentHashMap<>();
        this.wrongBookClearedCache = new ConcurrentHashMap<>();
    }

    // ===== R7-A：脏标记写入辅助 =====

    /**
     * 标记"该玩家的 player_data 行（统计/玩家名）需要落盘"。
     *
     * <p>必须在修改 {@code playerStatsCache} / {@code playerNameCache} 之后调用。
     * 幂等、无锁、O(1)：{@code ConcurrentHashMap.newKeySet()} 的 add 是线程安全的。
     *
     * <p>R7-C（P2-2）：顺序同 {@link #markWordDirty} —— 先 add 再 bump 序号，
     * 建立"看到新序号 ⇒ 必然已看到标记"的不变式，防止保存线程按"无新写入"误清标记。
     */
    private void markDirty(UUID playerId) {
        if (playerId != null) {
            dirtyPlayers.add(playerId);
            bumpWriteSeq(playerId); // R7-C（P2-2）：必须最后
        }
    }

    /**
     * 标记"该玩家的某个词需要落盘"（word_progress 行），同时标记该玩家的 player_data 行。
     *
     * <p>必须在修改 mastery / correct / incorrect / lastReviewTime / reviewCount
     * 任一 map 的该词条目之后调用。词统一走 {@code toLowerCase()} 归一 —— 与
     * {@link #saveDirty} 的写入键同源（缓存里的键本身都已小写）。
     *
     * <p>为什么要同时 markDirty：增量保存若只写 word_progress 而漏写 player_data，
     * total_words_learned / total_sessions / total_score 就永远不会更新。
     *
     * <p><b>R7-C（P2-2）：标记顺序必须是"先 add、最后 bump 序号"</b>。
     * 目的是让"序号前进"成为"标记已就位"的充分条件：任何在取 seq 时看到新序号的保存线程，
     * 必然也已经能看到这次的标记。若反过来先 bump 再 add，保存线程可能读到已递增的序号、
     * 却读到尚未包含该词的集合，于是按"窗口内无新写入"清掉整包标记，而那条写入从未落库
     * （要等下次全量或 quit 才补上）。先 add 后 bump 消除了这个方向。
     *
     * <p>但顺序本身<b>不足以</b>封死全部窗口：同一个缺陷还有一半出在保存侧 —— 若增量路径
     * 在参数求值时就把 {@code dirtyWords} 拷贝成 ArrayList，那么"拷贝完成 → 取 seq"之间
     * 新增的词仍然会落在拷贝之外，却因 seq 已包含它们而被误判成已保存。那一半在
     * {@link #saveDirty} 改传活引用后封死，详见 {@link #savePlayerDataInternal}。
     *
     * <p>残余窗口：orphan add（add 落进已被 clearDirty 摘掉的集合）仍是纳秒级，由空闲兜底
     * （{@link #IDLE_FULL_SAVE_EVERY_N_ROUNDS}）与 quit 全量覆盖；这类窗口只造成
     * "多保留一轮"，不丢数据。
     */
    private void markWordDirty(UUID playerId, String word) {
        if (playerId == null || word == null) {
            return;
        }
        dirtyPlayers.add(playerId);
        dirtyWords.computeIfAbsent(playerId, k -> ConcurrentHashMap.newKeySet())
                .add(word.toLowerCase());
        bumpWriteSeq(playerId); // R7-C（P2-2）：必须最后 —— 让"序号前进"蕴含"标记已就位"
    }

    /** 写入序号 +1；{@link #clearDirty} 用"保存前后序号是否相同"判断保存窗口内是否有新写入。 */
    private void bumpWriteSeq(UUID playerId) {
        playerWriteSeq.computeIfAbsent(playerId, k -> new AtomicLong()).incrementAndGet();
    }

    /** 读取当前写入序号（0 = 从未写过）。 */
    private long currentWriteSeq(UUID playerId) {
        AtomicLong seq = playerWriteSeq.get(playerId);
        return seq != null ? seq.get() : 0L;
    }

    /**
     * 今日答题计数器（int 版）。
     * 内部用 AtomicInteger + volatile 日期做懒清零；并发下允许极小误差（防刷上限场景可接受）。
     */
    private static class TodayCounter {
        private volatile LocalDate date;
        private final java.util.concurrent.atomic.AtomicInteger count = new java.util.concurrent.atomic.AtomicInteger(0);

        int increment() {
            LocalDate today = LocalDate.now();
            if (!today.equals(date)) {
                synchronized (this) {
                    if (!today.equals(date)) {
                        date = today;
                        count.set(0);
                    }
                }
            }
            return count.incrementAndGet();
        }

        int get() {
            LocalDate today = LocalDate.now();
            if (!today.equals(date)) {
                return 0;
            }
            return count.get();
        }

        /**
         * P0-4 红队补丁（R-P1-1）：退还一次预扣（失败请求未产生上游计费）。
         * 下限钳 0 —— 并发重复退还最坏是少退，不会出现负数导致"多送额度"。
         */
        int decrement() {
            LocalDate today = LocalDate.now();
            if (!today.equals(date)) {
                return 0; // 跨日无当日计数可退
            }
            return count.updateAndGet(v -> v > 0 ? v - 1 : 0);
        }

        /** Block C2（R2-M2）：当前计数归属的自然日；从未 seed/increment 时为 null。 */
        LocalDate date() {
            return date;
        }

        /**
         * Block C2（R2-M2）：从持久化真源回填计数（AI 轮次表重启/quit-rejoin 后回读）。
         *
         * <p><b>F2 修复</b>：原来的"synchronized 双检"在"读 DB → seed"之间已有并发
         * {@link #increment} 把 {@code date} 推到 d 时<b>整支跳过</b>，DB 真源 v 被丢弃，
         * 内存从 0 起算 —— 当日额度可被多算 v-1 轮（远超原注释承诺的"最坏差 1"）。
         * 现改为<b>取 max</b>（{@code updateAndGet}，绝不把计数压到真源之下）：内存可能带着
         * 本会话尚未落库的新递增，DB 带着尚未回读的历史，两者较大者才是当日已用轮次的下界。
         * 退还（{@link #decrement}）与 seed 竞争时最多少退一轮，方向保守（不会多送额度）。
         */
        void seed(LocalDate d, int v) {
            synchronized (this) {
                if (!d.equals(date)) {
                    date = d;
                    count.set(v);
                } else {
                    count.updateAndGet(c -> Math.max(c, v));
                }
            }
        }
    }

    /**
     * 今日答题计数 +1（每次提交答案时调用，无论对错），返回递增后的值。
     * 按服务器时区自然日懒清零。
     *
     * <p><b>Round 17：持久化版</b> —— 原实现是纯内存 {@code TodayCounter}，
     * 而它是赏金门 {@code word-system.daily-limit}（默认 50）的唯一判据源。于是
     * ① 退服重进（{@link #unloadPlayerData} 会 remove 本条目）、② 重启、
     * ③ 多子服，三条路径都能把当日答题额度刷满 —— 而 ①② 在<b>单服</b>就成立，
     * 不依赖 MySQL。三层结构照抄同文件里已经做对的 {@link #incrementTodayAiRound}：
     * <ol>
     *   <li><b>seed</b>：日期非今日（或从未 seed）→ 先同步回读 {@code daily_answer_counters}
     *       真源（读失败按 0 降级，见 {@link DatabaseManager#getDailyAnswerCount}）；</li>
     *   <li><b>内存立即生效</b>：返回值语义不变（3 个调用点消费它）；</li>
     *   <li><b>异步落库</b>：经调度器 {@code runTaskAsynchronously}，绝不直调 JDBC ——
     *       调用点 {@code WordLearningManager.submitAnswer}（:257/:297）与
     *       {@code handleTimeout}（:369）全部在<b>主线程</b>（聊天路径经
     *       {@code Bukkit.getScheduler().runTask} 回主线程、GUI 点选在
     *       {@code InventoryClickEvent} 主线程、超时在 {@code runTaskTimer} 主线程）。
     *       关服窗口调度器已关 → 静默弃（与 R2-H1 纪律一致）。</li>
     * </ol>
     *
     * <p>与 AI 轮次计数的唯一结构差异：答题计数<b>没有</b> decrement 对应物
     * （没有"预扣后退还"的业务场景），故只有 increment/seed 两条路径。
     *
     * <p><b>代价（有意接受）</b>：seed 的那一条 SELECT 跑在<b>主线程</b>（本方法调用点全在主线程），
     * 频次是"每玩家每天至多一次"（跨日首答 / 退服重进首答）。同一发币路径上
     * {@code RewardEngine.getTodayCoinsEarnedCents} 早就在主线程同步读 {@code daily_coin_counters}，
     * 量级相同（一条单行主键查询）。不做异步 seed 是因为返回值语义要求"先有真值再 +1"——
     * 异步 seed 会让当天第一题从 0 起算，等于把额度多送一次。
     *
     * <p>另：异步落库刻意<b>不</b>走 {@code runIfSameEpoch} 的世代校验。那条守卫的语义是
     * "quit 后作废在途写"，而本方法恰恰要在 quit 后把这次增量落下去 —— 用它会正好丢掉
     * 本次修复要保住的那一笔。代价是 F5-03 同类的极端竞态：{@code /lea reset} 的删行与
     * 在途增量写重叠时可能留下一条残行（毫秒窗口，重进时按当日真值覆盖）。
     */
    public int incrementTodayAnswerCount(UUID playerId) {
        LocalDate today = LocalDate.now();
        String todayStr = today.toString();
        TodayCounter counter = todayAnswerCountCache.computeIfAbsent(playerId, k -> new TodayCounter());
        if (!today.equals(counter.date())) {
            // ① 内存态无今日真值（重启/quit-rejoin/跨日）→ 先回读 DB 真源
            int db = databaseManager.getDailyAnswerCount(playerId, todayStr);
            counter.seed(today, db);
        }
        int v = counter.increment(); // ② 内存立即生效
        try {
            plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () ->
                    databaseManager.incrementDailyAnswerCount(playerId, todayStr)); // ③ 异步落库
        } catch (IllegalPluginAccessException | IllegalStateException ignored) {
            // 关服窗口调度器已关：静默弃（与 R2-H1 纪律一致）
        }
        return v;
    }

    /**
     * 读取玩家今日答题计数。跨天后自动视为 0。
     *
     * <p>Round 17：cache miss 或当日计数器未载入时，同步回读
     * {@code daily_answer_counters} 真源并 seed（与 {@link #getTodayAiRound} 同构；
     * 先例 {@link #getConversationCount} 的"miss 时同步加载再读"）。退服重进后首次
     * 调用即走此路径读回真值 —— 正是本修复要闭合的绕过路径。
     *
     * <p>读取点在线程上不设限：{@code RewardEngine.checkDailyCaps} 在发币路径（主线程）
     * 调用它，同步 DB 读持 {@code connectionLock} 可接受（一条 SELECT，且关库时
     * {@code getConnection()} 返回 UNAVAILABLE 代理 → 走 0 + WARNING 降级）。
     */
    public int getTodayAnswerCount(UUID playerId) {
        LocalDate today = LocalDate.now();
        TodayCounter counter = todayAnswerCountCache.get(playerId);
        if (counter == null || !today.equals(counter.date())) {
            counter = todayAnswerCountCache.computeIfAbsent(playerId, k -> new TodayCounter());
            if (!today.equals(counter.date())) {
                // 内存态无今日真值 → 同步回读 DB 真源（读失败按 0 降级）
                int db = databaseManager.getDailyAnswerCount(playerId, today.toString());
                counter.seed(today, db);
            }
        }
        return counter.get();
    }

    /**
     * 今日 AI 有效轮次 +1（由 AIChatManager 在一轮对话记为有效时调用），返回递增后的值。
     * 按服务器时区自然日懒清零。
     *
     * <p>Block C2（R2-M2）：持久化版 —— 内存 TodayCounter 重启/换服/quit-rejoin 即清零，
     * daily-round-limit（默认 30）唯一判据源可被无限绕过（API 成本面）。三层：
     * ① 日期非今日（或从未 seed）→ 先同步回读 DB 真源 seed（读失败按 0 降级）；
     * ② 内存 increment 立即生效（返回值语义不变，AIChatManager 消费）；
     * ③ 经调度器异步落库（调用点在 {@code supplyAsync} 的 commonPool 链内——
     * 与 R2-H1 修复纪律一致，绝不直调 JDBC；关服窗口静默弃）。
     */
    public int incrementTodayAiRound(UUID playerId) {
        LocalDate today = LocalDate.now();
        String todayStr = today.toString();
        TodayCounter counter = todayAiRoundCache.computeIfAbsent(playerId, k -> new TodayCounter());
        if (!today.equals(counter.date())) {
            // ① 内存态无今日真值（重启/quit-rejoin/跨日）→ 先回读 DB 真源
            int db = databaseManager.getAiRoundCount(playerId, todayStr);
            counter.seed(today, db);
        }
        int v = counter.increment(); // ② 内存立即生效
        try {
            plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () ->
                    databaseManager.incrementAiRound(playerId, todayStr)); // ③ 异步落库
        } catch (IllegalPluginAccessException | IllegalStateException ignored) {
            // 关服窗口调度器已关：静默弃（与 R2-H1 纪律一致）
        }
        return v;
    }

    /**
     * P0-4 红队补丁（R-P1-1）：退还一次"发请求前预扣"的今日 AI 轮次。
     *
     * <p>只用于开场白在<b>确定到达上游之前</b>就失败的场景（超时 / 连接失败 / 5xx / 429）——
     * 这类请求没有产生上游计费，必须退还，否则上游持续故障时玩家反复点场景会耗尽当天
     * daily-round-limit（且重启/重登不可恢复）。4xx 客户端错误不退：上游已受理并计费。
     *
     * <p>内存与 DB 同步递减；DB 走异步（同 increment 纪律，绝不直调 JDBC）。
     * 未 seed 过的玩家（date 为 null）直接忽略，避免凭空产生负计数。
     */
    public int decrementTodayAiRound(UUID playerId) {
        LocalDate today = LocalDate.now();
        TodayCounter counter = todayAiRoundCache.get(playerId);
        if (counter == null || !today.equals(counter.date())) {
            return 0; // 无当日计数可退
        }
        int v = counter.decrement();
        String todayStr = today.toString();
        try {
            plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () ->
                    databaseManager.decrementAiRound(playerId, todayStr));
        } catch (IllegalPluginAccessException | IllegalStateException ignored) {
            // 关服窗口调度器已关：静默弃（与 R2-H1 纪律一致）
        }
        return v;
    }

    /**
     * 读取玩家今日 AI 有效轮次。跨天后自动视为 0。
     *
     * <p>Block C2（R2-M2）：cache miss 或当日计数器未载入时，同步回读
     * {@code ai_round_counters} 真源并 seed（先例：{@link #getConversationCount}
     * "miss 时同步加载再读"模式；本处仅一条 SELECT）。quit/rejoin 后首次调用即走
     * 此路径读回真值——正是本修复要闭合的绕过路径。读取点均在异步线程
     * （AsyncPlayerChatEvent 线程 / chatAsync 异步链），同步 DB 读持 connectionLock 可接受。
     */
    public int getTodayAiRound(UUID playerId) {
        LocalDate today = LocalDate.now();
        TodayCounter counter = todayAiRoundCache.get(playerId);
        if (counter == null || !today.equals(counter.date())) {
            counter = todayAiRoundCache.computeIfAbsent(playerId, k -> new TodayCounter());
            if (!today.equals(counter.date())) {
                // 内存态无今日真值 → 同步回读 DB 真源（读失败按 0 降级）
                int db = databaseManager.getAiRoundCount(playerId, today.toString());
                counter.seed(today, db);
            }
        }
        return counter.get();
    }

    /**
     * R-28：读取玩家 AI 对话累计次数（供 AI_CHAT_10/50 成就判定）。
     * 缓存未命中时懒加载（loadPlayerData 会填入 conversation_count）。
     */
    public int getConversationCount(UUID playerId) {
        Integer v = conversationCountCache.get(playerId);
        if (v == null) {
            loadPlayerData(playerId);
            v = conversationCountCache.get(playerId);
        }
        return v != null ? v : 0;
    }

    /**
     * R-28：AI 对话累计次数 +1，返回递增后的值。
     *
     * <p>缓存为权威：先确保已从 DB 载入基数，+1 后即时经
     * {@code DatabaseManager.setConversationCount} 落库（绝对值 UPSERT）。
     * 之所以即时落库而不是等 savePlayerData，是因为 quit 时
     * {@code ChatScenarioListener.endConversationOnQuit}（触发本方法）与
     * {@code PlayerJoinListener} 的 unloadPlayerData（落盘+清缓存）是同一
     * PlayerQuitEvent 上的两个独立监听器，执行顺序不保证；若只改缓存等 save，
     * 当 unload 先跑时这次 +1 会丢。即时落库使成就计数与监听器顺序无关。
     */
    public int incrementConversationCount(UUID playerId) {
        if (!conversationCountCache.containsKey(playerId)) {
            loadPlayerData(playerId);
        }
        // R10-s16dc-01（round10 slice-16 审计，HIGH）：读失败时不得在零值种子上累加。
        //
        // 链路：loadPlayerData 的 catch 只 `statsUnloaded.add`，但仍把局部初值 0 灌进
        // conversationCountCache（见 `:707-710`）。本方法的 containsKey 因此命中、不再重载，
        // 于是 merge(+1) 得到 1，再被 setConversationCount 的**绝对值 UPSERT** 写库 ——
        // DB 里真实的 200 被永久覆写成 1，成就进度同步归零，且无回滚。
        //
        // 修法：命中「读失败」标记时不落库，只让本次 +1 计入内存并记 WARNING。
        // 选择「内存照常 +1、落库跳过」而不是「整体跳过 +1」：调用方依赖返回值推进成就
        // 判定，返回旧值会让玩家这一次会话的成就进度丢失；而不落库只是等下次成功载入后
        // 以 DB 真值为基数，代价是一次计数延迟，比永久清零小得多。
        int newVal = conversationCountCache.merge(playerId, 1, Integer::sum);
        if (statsUnloaded.contains(playerId)) {
            plugin.getLogger().warning("incrementConversationCount skipped DB write for "
                    + playerId + ": stats row failed to load, so the in-memory base (" + newVal
                    + ") is not authoritative. The counter will be rebased from DB on the next"
                    + " successful load instead of overwriting the real value with a zero seed.");
            return newVal;
        }
        databaseManager.setConversationCount(playerId, newVal);
        return newVal;
    }

    /**
     * Phase 3 S-A（H11)：错题本累计攻克词数 +1，返回递增后的值。
     *
     * <p>缓存为权威：先确保已从 DB 载入基数，+1 后即时经
     * {@code DatabaseManager.setWrongBookCleared} 落库（绝对值 UPSERT）。
     * 即时落库理由同 R-28（quit 监听器顺序不保证，绝对值写使计数与顺序无关）。
     * 仅由练习答对移出分支调用（手动删除不计数）。
     */
    public int incrementWrongBookCleared(UUID playerId) {
        if (!wrongBookClearedCache.containsKey(playerId)) {
            loadPlayerData(playerId);
        }
        // R10-s16dc-01（round10 slice-16 审计，HIGH）：同 incrementConversationCount 的零值种子
        // 陷阱 —— 读失败后零值入缓存、containsKey 阻止重载、绝对值 UPSERT 把真值覆写成 1。
        int newVal = wrongBookClearedCache.merge(playerId, 1, Integer::sum);
        if (statsUnloaded.contains(playerId)) {
            plugin.getLogger().warning("incrementWrongBookCleared skipped DB write for "
                    + playerId + ": stats row failed to load, so the in-memory base (" + newVal
                    + ") is not authoritative. The counter will be rebased from DB on the next"
                    + " successful load instead of overwriting the real value with a zero seed.");
            return newVal;
        }
        databaseManager.setWrongBookCleared(playerId, newVal);
        return newVal;
    }

    /**
     * Phase 3 S-A（H11)：读取玩家错题本累计攻克词数（供 WRONG_BOOK_CLEARED 成就判定）。
     * 缓存未命中时懒加载（loadPlayerData 会填入 wrong_book_cleared）。
     */
    public int getWrongBookCleared(UUID playerId) {
        Integer v = wrongBookClearedCache.get(playerId);
        if (v == null) {
            loadPlayerData(playerId);
            v = wrongBookClearedCache.get(playerId);
        }
        return v != null ? v : 0;
    }

    /**
     * 记录一次学习会话到 player_sessions 表。
     * 同一天多次会话会合并（UPSERT，累加 words/correct/score）。
     *
     * <p>P3-05：UPSERT 不更新 mode 列——mode 记录当日首场模式（同日合并语义）；
     * 如需统计模式分布需先定口径（P3-05；报表侧同口径见 ReportGenerator 的 PF-RPT-04）。
     *
     * <p>Phase 3 S-A（H8）：review_words 为复习会话专用列——mode=review 时累加
     * correctCount（复习答对词数），否则 0。零签名变更（mode 已是入参），供
     * REVIEW_STREAK_7 成就按"当天复习答对 ≥1 词"判定。
     */
    public void recordSession(UUID playerId, int wordsCount, int correctCount, long score, String mode) {
        String tablePrefix = databaseManager.getTablePrefix();
        java.time.LocalDate today = java.time.LocalDate.now();
        String dateStr = today.toString();
        int reviewWords = "review".equalsIgnoreCase(mode) ? correctCount : 0;

        String sql = databaseManager.isSQLite()
                ? "INSERT INTO " + tablePrefix + "player_sessions (uuid, session_date, words_count, correct_count, score, mode, review_words) VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT(uuid, session_date) DO UPDATE SET words_count = words_count + excluded.words_count, correct_count = correct_count + excluded.correct_count, score = score + excluded.score, review_words = review_words + excluded.review_words"
                : "INSERT INTO " + tablePrefix + "player_sessions (uuid, session_date, words_count, correct_count, score, mode, review_words) VALUES (?, ?, ?, ?, ?, ?, ?) ON DUPLICATE KEY UPDATE words_count = words_count + VALUES(words_count), correct_count = correct_count + VALUES(correct_count), score = score + VALUES(score), review_words = review_words + VALUES(review_words)";

        synchronized (databaseManager.getConnectionLock()) {
        // K：取连接纳入 try。DatabaseManager.getConnection() 在重连失败时抛 RuntimeException
        // （DatabaseManager 的 initialize 失败路径），旧 catch(SQLException) 接不住，
        // 会沿 WordLearningManager 的会话结算路径冒出去，把后续结算步骤整段截断。
        // 本方法 void：会话记录写失败只丢这一条统计（已由下面 WARNING 留痕），
        // 不向上抛、不伪造任何数据。
        try {
        Connection conn = databaseManager.getConnection();
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, playerId.toString());
            stmt.setString(2, dateStr);
            stmt.setInt(3, wordsCount);
            stmt.setInt(4, correctCount);
            stmt.setLong(5, score);
            stmt.setString(6, mode);
            stmt.setInt(7, reviewWords);
            stmt.executeUpdate();
        }
        } catch (Exception e) {
            plugin.getLogger().log(Level.WARNING, "Failed to record session: " + playerId, e);
        }
        }
    }

    /**
     * 获取玩家最近 N 天的学习天数列表（用于日历展示）。
     * 返回 Map<日期字符串, 当天的words_count>。
     */
    public Map<String, Integer> getSessionDays(UUID playerId, int daysBack) {
        Map<String, Integer> result = new LinkedHashMap<>();
        String tablePrefix = databaseManager.getTablePrefix();
        String sql = "SELECT session_date, words_count FROM " + tablePrefix + "player_sessions WHERE uuid = ? AND session_date >= ? ORDER BY session_date ASC";

        java.time.LocalDate since = java.time.LocalDate.now().minusDays(daysBack);
        // K：取连接纳入 try（RuntimeException 也要接住，理由同 recordSession）。
        // 返回类型 Map：失败时返回已收集到的 result（正常路径下为空 map）。空 map 的语义
        // 与「该玩家 35 天内确实没有学习记录」相同 —— 上层会画成一整片灰色日历，
        // 这是本方法在当前签名下能给出的最安全空值（绝不伪造任何 words_count）。
        // 剩余风险见报告：调用方 LearningCalendarGUI 的 catch 只能接住未被吞掉的异常，
        // 想区分「读失败」与「确实没学」需要上层加三态，不在本文件范围。
        synchronized (databaseManager.getConnectionLock()) {
        try {
        Connection conn = databaseManager.getConnection();
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, playerId.toString());
            stmt.setString(2, since.toString());
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    result.put(rs.getString("session_date"), rs.getInt("words_count"));
                }
            }
        }
        } catch (Exception e) {
            plugin.getLogger().log(Level.WARNING,
                    "Failed to load session days (calendar will render as empty): " + playerId, e);
        }
        }
        return result;
    }

    /**
     * Load a player's data from the database into cache.
     *
     * <p>R7-A 防御：本方法会<b>无条件覆盖</b> 5 个 word_progress map 与 playerStatsCache。
     * 若该玩家此刻还有未落盘的脏数据，覆盖就等于把内存里的最新值直接丢掉
     * （而脏标记随后会被下一次保存"兑现"成 DB 的旧值 —— 静默丢数据）。
     * 因此进入覆盖前，若发现有脏标记，先全量落盘一次，保证"读回来的不旧于内存"。
     * 正常路径（join 首次加载 / reload 清空后重载）此时没有脏标记，不会多一次写。
     */
    public void loadPlayerData(UUID playerId) {
        if (dirtyPlayers.contains(playerId) || dirtyWords.containsKey(playerId)) {
            savePlayerData(playerId);
        }
        String tablePrefix = databaseManager.getTablePrefix();
        String sql = "SELECT word, mastery, correct_count, incorrect_count, last_review_time, review_count FROM "
                + tablePrefix + "word_progress WHERE uuid = ?";
        boolean wordsLoadedOk = false, statsLoadedOk = false; // EH-02：两段读都必须成功

        // K：取连接纳入 try 内。连接在重连失败时抛 RuntimeException（见 DatabaseManager），
        // 旧 catch(SQLException) 接不住 → 一次 DB 抖动会从 getPlayerStats → AI/成就/GUI 的
        // 调用链上冒出去。方法 void：失败只记 WARNING，沿用原有「补空缓存」的兜底。
        synchronized (databaseManager.getConnectionLock()) {
        try {
        Connection conn = databaseManager.getConnection();
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {

            stmt.setString(1, playerId.toString());

            try (ResultSet rs = stmt.executeQuery()) {
                Map<String, Double> masteryMap = new ConcurrentHashMap<>();
                Map<String, Long> reviewTimeMap = new ConcurrentHashMap<>();
                Map<String, Integer> reviewCountMap = new ConcurrentHashMap<>();
                Map<String, Integer> correctMap = new ConcurrentHashMap<>();
                Map<String, Integer> incorrectMap = new ConcurrentHashMap<>();

                while (rs.next()) {
                    String word = rs.getString("word");
                    masteryMap.put(word, rs.getDouble("mastery"));
                    reviewTimeMap.put(word, rs.getLong("last_review_time"));
                    reviewCountMap.put(word, rs.getInt("review_count"));
                    correctMap.put(word, rs.getInt("correct_count"));
                    incorrectMap.put(word, rs.getInt("incorrect_count"));
                }

                // F1 修复：<b>不再整替换</b>这 5 张 map，改为"保实例 + 只补缺失词"，
                // 详见 fillMissing 的说明（替换窗口内落到旧 map 的写入会被永久丢弃）。
                fillMissing(wordMasteryCache, playerId, masteryMap);
                fillMissing(lastReviewTimeCache, playerId, reviewTimeMap);
                fillMissing(reviewCountCache, playerId, reviewCountMap);
                fillMissing(correctCountCache, playerId, correctMap);
                fillMissing(incorrectCountCache, playerId, incorrectMap);
                wordsLoadedOk = true;
                // R-49：两段复习 fill 都已成功 → 这两张 map 的内容才配得上「完整读过」。
                // <b>位置是本字段的全部要点</b>：必须在两次 fill 之后，且只在 try 的
                // 正常路径上 —— 放在方法开头（读还没发生）或放进下面的 catch（读失败了）
                // 都会把「空壳」认证成真值，展示层随即发布一个假的「0 个待复习」。
                reviewProgressReadComplete.add(playerId);
            }

        }
        } catch (Exception e) {
            plugin.getLogger().log(Level.WARNING, "Failed to load player data: " + playerId, e);
            statsUnloaded.add(playerId); // EH-02：这份缓存是读失败产物，落盘侧不得写 player_data
            wordMasteryCache.putIfAbsent(playerId, new ConcurrentHashMap<>());
            lastReviewTimeCache.putIfAbsent(playerId, new ConcurrentHashMap<>());
            reviewCountCache.putIfAbsent(playerId, new ConcurrentHashMap<>());
            correctCountCache.putIfAbsent(playerId, new ConcurrentHashMap<>());
            incorrectCountCache.putIfAbsent(playerId, new ConcurrentHashMap<>());
        }
        }
        // 从 word_progress 表重建玩家统计数据
        PlayerStats stats = new PlayerStats();
        Map<String, Integer> correctMap = correctCountCache.get(playerId);
        Map<String, Integer> incorrectMap = incorrectCountCache.get(playerId);
        if (correctMap != null) {
            for (int c : correctMap.values()) stats.addCorrect(c);
        }
        if (incorrectMap != null) {
            for (int c : incorrectMap.values()) stats.addIncorrect(c);
        }

        // 从 player_data 表加载 sessions 和 score
        String statsSql = "SELECT total_sessions, total_score, conversation_count, wrong_book_cleared FROM " + tablePrefix + "player_data WHERE uuid = ?";
        int conversationCount = 0;
        int wrongBookCleared = 0;
        // F1-20：本块与上方锁块之间已释放过锁——重连（initialize）可能已替换
        // Connection 引用，原实现在此处复用锁外取得的 conn。照 DatabaseManager
        // E-04 范式：上个锁块已释放，重连可能已替换引用，此处锁内重取。
        // K：重取同样纳入 try（连接获取可能抛 RuntimeException）。
        synchronized (databaseManager.getConnectionLock()) {
        try {
        Connection conn = databaseManager.getConnection();
        try (PreparedStatement stmt = conn.prepareStatement(statsSql)) {
            stmt.setString(1, playerId.toString());
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    int sessions = rs.getInt("total_sessions");
                    long score = rs.getLong("total_score");
                    stats.setSessions(sessions);
                    stats.setScore(score);
                    conversationCount = rs.getInt("conversation_count"); // R-28
                    wrongBookCleared = rs.getInt("wrong_book_cleared"); // Phase 3 S-A（H11）
                }
                statsLoadedOk = true;
            }
        }
        } catch (Exception e) {
            plugin.getLogger().log(Level.WARNING, "Failed to load player stats: " + playerId, e);
            statsUnloaded.add(playerId); // EH-02：统计列读失败同样不得被绝对 UPSERT 覆写成 0
        }
        }
        if (wordsLoadedOk && statsLoadedOk) {
            statsUnloaded.remove(playerId); // EH-02：两段读都成功 → 解除「不可落盘」标记
        }
        // R7-A：先挂脏标记钩子再入缓存 —— 入缓存后任何线程都可能立刻拿到引用去改，
        // 钩子必须已就位（挂接本身不标脏，"从 DB 读入"不需要落盘）。
        stats.setDirtyHook(() -> markDirty(playerId));
        playerStatsCache.put(playerId, stats);
        conversationCountCache.put(playerId, conversationCount); // R-28
        wrongBookClearedCache.put(playerId, wrongBookCleared); // Phase 3 S-A（H11）

        // Load difficult words / wrong book data
        loadDifficultWordsFromDB(playerId);

        masteredWordsCache.remove(playerId);
    }

    /**
     * F1 修复：把 DB 读到的 map <b>并入</b>缓存条目，而不是整替换条目。
     *
     * <p>缺陷：原实现 {@code put(playerId, 新 map)} 整替换 5 张 word 缓存。写入侧
     * （{@code updateWordProgress} / {@code recordReview} / {@code seedReview}）从不取
     * {@code connectionLock}，于是"SELECT 完成 → put 发布"之间落到<b>旧 map 实例</b>上的
     * 写入随旧 map 一起丢弃、脏标记又被 {@code clearDirty} 清掉 —— 本次写入<b>永久丢失</b>。
     * 只给 put 加锁修不了：那次写入已在锁外发生，且已写进即将被弃用的实例。
     *
     * <p>修法：条目实例稳定（{@code computeIfAbsent} 只建不换），DB 值 {@code putIfAbsent}
     * 补缺 —— 内存已有的键一律保留（入口前置 {@code savePlayerData} 已保证 DB 不旧于内存）。
     * 于是"替换窗口"被消除而非缩小。代价：不再移除"DB 无而内存有"的词；所有真实路径
     * （join 前已摘键 / reload 已整体清空）条目本就为空，与整替换逐字等价。
     */
    private static <V> void fillMissing(Map<UUID, Map<String, V>> cache, UUID playerId,
            Map<String, V> loaded) {
        Map<String, V> live = cache.computeIfAbsent(playerId, k -> new ConcurrentHashMap<>());
        loaded.forEach(live::putIfAbsent);
    }

    /**
     * Load difficult words from database into cache.
     *
     * <p><b>r10-s16dc-02：读失败不是「这本错题已经是空的」。</b>旧实现走
     * {@code getDifficultWords}（丢弃 {@code readFailed} 的薄委托），于是一次 SELECT 抖动
     * 被当成「DB 里确实没有错题」，把两张缓存整替换成非 null 的空表。后果有两层：
     * ① 内存里的真值被空表顶掉；② 这个空表在 {@link #flushDifficultWords} 里被当成
     * 「内存权威」，DB 现存行全被判成「内存里没有」而逐条 DELETE —— 整本错题被清空，
     * 且全程无报错。所以这里改读三态：{@code readFailed}（含三态载荷缺失 = 结果未知）
     * 时一律<b>不发布</b>，保留原缓存，让下一次读成功时再对齐。宁可这本册子晚一轮刷新，
     * 也不能用「假空表」冒充真值。
     */
    private void loadDifficultWordsFromDB(UUID playerId) {
        DatabaseManager.DifficultWordsLoad loaded = databaseManager.loadDifficultWords(playerId);
        if (loaded == null || loaded.readFailed()) {
            // 三态载荷为 null 只可能来自替换实现/测试替身，同样按「结果未知」处理 ——
            // 「未知」与「空」在落盘侧必须保持不可混淆，这是本次修复的全部要点。
            return;
        }
        Map<String, DifficultWord> wordMap = new ConcurrentHashMap<>();
        Map<String, Integer> countMap = new ConcurrentHashMap<>();
        for (DifficultWord dw : loaded.words()) {
            wordMap.put(dw.getWord().toLowerCase(), dw);
            countMap.put(dw.getWord().toLowerCase(), dw.getWrongCount());
        }
        // R7-A 的 fillMissing 不适用（这里必须能移除已删词），但同一个"替换窗口"顾虑成立：
        // 先建好两张新表再一次性发布，读到旧条目的线程不会看到半张表。
        difficultWordsCache.put(playerId, wordMap);
        wrongCountCache.put(playerId, countMap);
        // 只有真正读到 DB 才有资格让内存表成为删除方向的权威（见字段注释）。
        difficultWordsReadComplete.add(playerId);
    }

    /**
     * R9/P1-B 收口：错题本的"收录阈值"视图（{@code wrong_count >= 3}）。
     *
     * <p>为什么需要它：{@link #incrementWrongCount} 是 UPSERT，<b>首次答错就会在
     * {@code difficult_words} 建行</b>（wrong_count=1）——它同时承担"累计错次计数器"职责。
     * 而 GUI 侧只该展示"够格进错题本"的词（与 {@code WordLearningManager.trackWrongAnswer}
     * 的"第 3 次才提示已加入"文案一致）。旧实现直接展示全部行，导致只错 1 次的词也出现在
     * 错题本里，与玩家被告知的规则自相矛盾。
     *
     * <p>本方法只做只读过滤，不改动缓存与 DB；{@link #incrementWrongCount} 的计数语义
     * 与 {@code decrementWrongCount} 的 {@code wrong_count > 1} 边界保持不变。
     *
     * @return 已收录（错次 ≥ {@value #WRONG_BOOK_MIN_WRONG_COUNT}）的词，按错次降序
     */
    public List<Map.Entry<String, DifficultWord>> getWrongBookEntries(UUID playerId) {
        Map<String, DifficultWord> all = getDifficultWordsData(playerId);
        List<Map.Entry<String, DifficultWord>> entries = new ArrayList<>();
        for (Map.Entry<String, DifficultWord> entry : all.entrySet()) {
            DifficultWord dw = entry.getValue();
            if (dw != null && dw.getWrongCount() >= WRONG_BOOK_MIN_WRONG_COUNT) {
                entries.add(entry);
            }
        }
        entries.sort((a, b) -> Integer.compare(
                b.getValue().getWrongCount(), a.getValue().getWrongCount()));
        return entries;
    }

    /**
     * Get all difficult words for a player from cache, loading from DB if needed.
     * Returns a map of word → DifficultWord data.
     */
    public Map<String, DifficultWord> getDifficultWordsData(UUID playerId) {
        Map<String, DifficultWord> cached = difficultWordsCache.get(playerId);
        if (cached == null) {
            loadDifficultWordsFromDB(playerId);
            cached = difficultWordsCache.get(playerId);
        }
        return cached != null ? cached : new ConcurrentHashMap<>();
    }

    /**
     * Get the set of difficult word strings for a player.
     */
    public Set<String> getDifficultWords(UUID playerId) {
        return getDifficultWordsData(playerId).keySet();
    }

    /**
     * Get the wrong count for a specific word.
     */
    public int getWrongCount(UUID playerId, String word) {
        Map<String, Integer> counts = wrongCountCache.get(playerId);
        if (counts == null) {
            loadDifficultWordsFromDB(playerId);
            counts = wrongCountCache.get(playerId);
        }
        if (counts != null) {
            Integer count = counts.get(word.toLowerCase());
            if (count != null) return count;
        }
        return 0;
    }

    /**
     * 只查缓存、<b>不触发载入</b>的错次读取（R13：错题本 GUI 的数字陈旧）。
     *
     * <p><b>缺陷本体</b>：{@code WrongBookGUI} 从 {@link #getWrongBookEntries} 拿到
     * {@link DifficultWord} 列表，而 {@code DifficultWord} 是<b>不可变对象</b> ——
     * 它携带的 {@code wrongCount} 是<b>加进错题本那一刻</b>的快照。此后玩家在本次在线期间
     * 继续答错，{@link #incrementWrongCount} 只改 {@code wrongCountCache}，不会重建那个
     * 不可变对象。于是 GUI 一直显示旧数字，直到玩家重进服（重新从 DB 加载）才刷新。
     *
     * <p><b>为什么不直接用 {@link #getWrongCount}</b>：它在 cache miss 时会触发
     * {@link #loadDifficultWordsFromDB}（一次 SELECT）。GUI 渲染在主线程，而调用方
     * （{@code getWrongBookEntries}）刚刚已经载入过 —— 但依赖「此刻缓存必然命中」
     * 这个隐式前提不值得：本方法把前提显式化，未命中就用入参给的快照值兜底。
     *
     * @param playerId 玩家
     * @param word     词（大小写不敏感）
     * @param fallback 缓存未命中时用哪个值（通常是 {@code DifficultWord.getWrongCount()}）
     * @return 缓存里的最新值；缓存没有该玩家或该词时返回 {@code fallback}
     */
    public int getWrongCountIfCached(UUID playerId, String word, int fallback) {
        Map<String, Integer> counts = wrongCountCache.get(playerId);
        if (counts != null) {
            Integer count = counts.get(word.toLowerCase());
            if (count != null) {
                return count;
            }
        }
        return fallback;
    }

    /**
     * <b>A5/D5（LOW-MEDIUM）：这份错题计数/错题本是否来自一次完整成功的读？</b>
     *
     * <p>为什么必须把 {@code difficultWordsReadComplete} 暴露出去：{@link #getWrongCount}
     * 的缓存 miss 返回 {@code 0}，这在<b>展示</b>路径只是少显示一个数字，但在
     * {@code WordLearningManager.submitPracticeAnswer} 里是被当作<b>删除判据</b>消费的：
     * <pre>
     *   store.decrementWrongCount(playerId, word);
     *   int newCount = store.getWrongCount(playerId, word);   // 读失败 ⇒ 0
     *   if (newCount &lt;= 0) { store.removeDifficultWord(...); ... }   // ⇒ DB DELETE
     * </pre>
     * 于是「库读不到」被翻译成「这个词已经攻克了」，整行从 {@code difficult_words} 消失，
     * 并且 {@code incrementWrongBookCleared} 会给成就计数器 +1（同一动作被重复计入）。
     * 这条路径与已修的 {@code flushDifficultWords} 不同 —— 那里有
     * {@link #difficultWordsReadComplete} 守卫，这里没有，是同一根 {@code return 0} 的
     * <b>另一个出口</b>。
     *
     * <p>判据与 {@code flushDifficultWords} 同构：只有真的完整读到过 DB，
     * 「内存里计数 ≤ 0」才可以被当成「DB 侧该删」。读失败时调用方<b>不得</b>删行。
     *
     * @param playerId 玩家
     * @return {@code true} = 本会话内 {@code difficult_words} 被完整读到过，缓存可用于
     *         删除方向的判据；{@code false} = 从未成功读到（或已被 reload/quit 作废）
     */
    public boolean isDifficultWordsReadComplete(UUID playerId) {
        return difficultWordsReadComplete.contains(playerId);
    }

    /**
     * Increment wrong count for a word. If it reaches the threshold, adds to difficult words.
     * Runs DB increment asynchronously. Returns the new count.
     */
    public int incrementWrongCount(UUID playerId, String word) {
        String wordLower = word.toLowerCase();

        // Update in-memory wrong count cache
        Map<String, Integer> counts = wrongCountCache.computeIfAbsent(playerId,
                k -> new ConcurrentHashMap<>());
        int newCount = counts.merge(wordLower, 1, Integer::sum);

        // Async DB increment（F4：跨世代的迟到任务自我作废，见 runIfSameEpoch）
        runIfSameEpoch(playerId, () -> databaseManager.incrementWrongCount(playerId, wordLower));

        return newCount;
    }

    /**
     * Mark a word as difficult (add to wrong book cache).
     */
    public void addDifficultWord(UUID playerId, String word) {
        String wordLower = word.toLowerCase();
        Map<String, DifficultWord> words = difficultWordsCache.computeIfAbsent(playerId,
                k -> new ConcurrentHashMap<>());
        int count = getWrongCount(playerId, wordLower);
        words.put(wordLower, new DifficultWord(wordLower, Math.max(count, 3), System.currentTimeMillis()));
    }

    /**
     * Remove a word from the difficult words cache and database.
     */
    public void removeDifficultWord(UUID playerId, String word) {
        String wordLower = word.toLowerCase();
        Map<String, DifficultWord> words = difficultWordsCache.get(playerId);
        if (words != null) {
            words.remove(wordLower);
        }
        Map<String, Integer> counts = wrongCountCache.get(playerId);
        if (counts != null) {
            counts.remove(wordLower);
        }
        // F4：同 incrementWrongCount
        runIfSameEpoch(playerId, () -> databaseManager.removeDifficultWord(playerId, wordLower));
    }

    /**
     * Decrement wrong count by 1 (on practice correct). If reaches 0, remove from book.
     *
     * <p>Block C2（A3/R3-M2）：缓存 merge 后 ≤0 即 remove，缓存地板为 0；DB 侧走
     * {@code DatabaseManager.decrementWrongCount} 的原子条件 SQL（{@code wrong_count > 1}
     * 才减、否则无行可减 → 本处删行），与缓存两值逐值对齐（cache 3→2 ↔ db 3→2；
     * cache 1→0 删 ↔ db 1→删）。残余乱序窗口：同一玩家的 increment 异步任务整体晚于
     * 本 decrement 任务执行时词会留书——概率极低（跨秒提交两任务乱序），最坏结果 =
     * 词留书（可重试清除，无数据损坏）；executor 保序队列会同时改动 increment 热路径，
     * 收益/风险不成比，接受此窗口。
     *
     * <p><b>F2（MEDIUM-HIGH）：只有 {@link DatabaseManager.DecrementResult#NO_ROW_TO_DECREMENT}
     * 才删行。</b>旧实现写的是 {@code if (!databaseManager.decrementWrongCount(...))}，
     * 而这个 {@code false} 同时承载「0 行被改」与「{@code SQLException}」两种含义 ——
     * 一次瞬时写库失败（连接自愈窗口 / {@code SQLITE_BUSY} / 只读挂载）就被翻译成 DELETE：
     * 若此时连接已恢复，DELETE 成功，这个词整行从错题本消失；而缓存侧刚把计数从 N 减到 N-1
     * （N&gt;1 时词还在缓存里），于是<b>缓存说「错 3 次」、DB 里行没了</b>，
     * 下次登录该词直接从错题本消失。
     *
     * <p>现在 {@link DatabaseManager.DecrementResult#FAILED} 走<b>不删</b>分支：这次减计数没写成，
     * 词在 DB 里保持原值（缓存少 1 是已知的轻度漂移，quit 刷盘的绝对值写会把它对齐回来），
     * 下一次练习答对时重试即可。多留一轮 vs 永久丢一行，代价不对等。
     */
    public void decrementWrongCount(UUID playerId, String word) {
        String wordLower = word.toLowerCase();
        Map<String, Integer> counts = wrongCountCache.get(playerId);
        if (counts != null) {
            int newCount = counts.merge(wordLower, -1, Integer::sum);
            if (newCount <= 0) {
                counts.remove(wordLower);
                Map<String, DifficultWord> words = difficultWordsCache.get(playerId);
                if (words != null) {
                    words.remove(wordLower);
                }
            }
        }
        // F4：同 incrementWrongCount
        runIfSameEpoch(playerId, () -> {
            DatabaseManager.DecrementResult result =
                    databaseManager.decrementWrongCount(playerId, wordLower);
            // 穷尽映射（switch <b>表达式</b>：枚举新增常量会被编译器强制处理，不会静默落进
            // 某个 else）。只有「SQL 执行成功且 0 行被改」才删行；写库失败（FAILED）与
            // 已减 1（DECREMENTED）都不删 —— FAILED 是"未知"，不是"没减"。
            boolean rowGone = switch (result) {
                case NO_ROW_TO_DECREMENT -> true;
                case DECREMENTED, FAILED -> false;
            };
            if (rowGone) {
                // 计数已达 1（或行不存在）→ 移出（幂等）；原子 SQL 已消除读回分裂窗口
                databaseManager.removeDifficultWord(playerId, wordLower);
            }
        });
    }

    /**
     * 全量保存：把该玩家在缓存里的<b>全部</b>词（{@code wordMasteryCache}）7 列 UPSERT
     * 进 {@code word_progress}，再全量写 {@code player_data} 行。
     *
     * <p>Uses UPSERT (INSERT OR REPLACE for SQLite, INSERT...ON DUPLICATE KEY UPDATE for MySQL)
     * in a single transaction to eliminate the DELETE+INSERT double-operation.
     *
     * <p>F0-02: 整个事务收进 {@code synchronized (connectionLock)}——setAutoCommit(false)
     * 会改变共享连接的状态，不持锁就会污染其他线程的读写。
     *
     * <p><b>R7-A 语义裁定（刻意保持"全量"）</b>：本方法<b>不</b>改成增量。四个既有调用点
     * 的语义都是"确保落盘"——{@code LetsLearnEnglish:onDisable}（关服）、
     * {@code HotReloadManager.flushOnlinePlayerData}（reload 前）、
     * {@link #unloadPlayerData}（quit）——这些窗口之后缓存就被清空/进程就退出，
     * 任何"只写脏词"的乐观优化一旦漏标（本流最高风险）就永久丢数据。因此：
     * <ul>
     *   <li>{@code savePlayerData} = 全量兜底（语义与 R7-A 之前逐字节一致）；</li>
     *   <li>{@link #saveDirty} = 增量，供<b>周期保存任务</b>使用。</li>
     * </ul>
     * 两者共用同一段写库实现（{@link #savePlayerDataInternal}），SQL 字符串由同一个
     * {@link #buildUpsertSql} / {@link #buildPlayerDataUpsertSql} 生成 —— 不存在
     * "增量写与全量写两套语义"的分叉。
     *
     * <p>提交成功后会清掉该玩家的脏标记（标记已兑现）；失败则<b>保留</b>标记供下轮重试。
     */
    public void savePlayerData(UUID playerId) {
        savePlayerDataInternal(playerId, null);
        // DC-01：刷盘挂在"确保落盘"的统一出口 —— quit（unloadPlayerData）、reload
        // 与关服（disableAll 的 D6 只调 savePlayerData）三条路径都经过这里。
        flushDifficultWords(playerId);
    }

    /**
     * EH-02（round3）：该玩家是否仍有未兑现的写入。
     *
     * <p>{@link #savePlayerData} 提交成功后会清脏标记、失败则保留，因此"调用落盘后
     * 本方法仍返回 true"即意味着那次落盘没写成。供调用方（hot-reload / 关闭流程）
     * 判断能否安全清缓存 —— 有未兑现写入时清缓存会把待重试的标记一起冲掉。
     */
    public boolean hasPendingWrites(UUID playerId) {
        if (playerId == null) {
            return false;
        }
        Set<String> words = dirtyWords.get(playerId);
        // CT-01：profile 写失败也算"未兑现写入" —— 否则 hot-reload 的 flush 会误报全部成功。
        return (words != null && !words.isEmpty()) || dirtyPlayers.contains(playerId)
                || profileSaveFailed.contains(playerId);
    }

    /**
     * R7-A：增量保存 —— 只写 {@link #dirtyWords} 里登记过的词 + {@code player_data} 行。
     *
     * <p>供<b>周期保存任务</b>使用（R7-C 已接线：{@code LetsLearnEnglish.startScheduledTasks}
     * 的 auto-save 定时器调用本方法）。
     * 不被 {@link #unloadPlayerData} / {@code onDisable} / reload 使用 —— 那三处必须全量。
     *
     * <p>行为：
     * <ol>
     *   <li>玩家有脏标记 → 计一次"活跃轮次"；每第 {@value #FULL_SAVE_EVERY_N_DIRTY_SAVES}
     *       次成功增量保存 → 该玩家走一次全量（见 {@link #FULL_SAVE_EVERY_N_DIRTY_SAVES}）；</li>
     *   <li>玩家完全没有脏标记 → 计一次"空转轮次"，连续 {@value #IDLE_FULL_SAVE_EVERY_N_ROUNDS}
     *       轮才走一次全量（见 {@link #IDLE_FULL_SAVE_EVERY_N_ROUNDS}）；其余轮次<b>零 SQL</b>；</li>
     *   <li>否则只 UPSERT 脏词。</li>
     * </ol>
     *
     * <p>R7-C（P1-2）：原实现把"无标记"直接 {@code return}，兜底计数器只在有标记时递增 ——
     * 但"漏标"的玩家恰恰没有标记，永远走不到计数器，兜底对其结构性不可达。现在空转
     * 轮次也有独立计数（更长的周期），兜底强度从"永不"恢复到"最多滞后 36 轮"。
     *
     * <p>写库失败时不清标记：下一轮周期保存会重试同样的词（幂等 UPSERT），不会丢数据。
     */
    public void saveDirty(UUID playerId) {
        Set<String> words = dirtyWords.get(playerId);
        boolean hasWords = words != null && !words.isEmpty();
        boolean hasStats = dirtyPlayers.contains(playerId);
        if (!hasWords && !hasStats) {
            // R7-C（P1-2）：空转轮次计数 —— 有写入的轮次会把它清零，所以它衡量的是
            // "连续空闲了多久"。漏标玩家在这里与真空闲玩家不可区分，只能靠这一档兜底。
            int idle = idleSaveCount.merge(playerId, 1, Integer::sum);
            if (idle >= IDLE_FULL_SAVE_EVERY_N_ROUNDS) {
                idleSaveCount.put(playerId, 0);
                savePlayerDataInternal(playerId, null);
            }
            return;
        }
        idleSaveCount.remove(playerId); // R7-C（P1-2）：本轮回暖，重置空转计数
        // 按玩家计数（见 FULL_SAVE_EVERY_N_DIRTY_SAVES 的说明）
        int n = dirtySaveCount.merge(playerId, 1, Integer::sum);
        if (n % FULL_SAVE_EVERY_N_DIRTY_SAVES == 0) {
            // 漏标兜底：该玩家全量重写一次
            savePlayerDataInternal(playerId, null);
        } else {
            // hasWords=false（只有 player_data 脏）时传空集合：只写 player_data 行。
            // R7-C 追补（P2-2）：这里必须传<b>活引用</b> {@code words}，绝不能
            // {@code new ArrayList<>(words)} —— 参数求值发生在方法体之前，而
            // {@code seqAtSnapshot} 在方法体第一行才读，拷贝会把"拷贝完成 → 序号采集"
            // 之间新增的词挡在本次写入之外（详见 savePlayerDataInternal 的窗口说明）。
            // 活引用由该方法在 seq 采集<b>之后</b>才开始迭代，且 newKeySet() 的迭代是
            // 弱一致的（不会 CME），因此不需要先拷贝成快照。
            savePlayerDataInternal(playerId, hasWords ? words : Collections.<String>emptyList());
        }
    }

    /**
     * 保存实现（全量 / 增量共用）。
     *
     * @param wordFilter {@code null} = 全量（遍历整个 masteryMap 的 key）；
     *                   非 null = 只写这些词（增量）。增量路径传的是 {@code dirtyWords}
     *                   的<b>活引用</b>（弱一致集合），本方法在 {@code seqAtSnapshot}
     *                   采集<b>之后</b>才第一次迭代它 —— 这是封死 P2-2 窗口的前提，
     *                   见下方注释，不要改回"外层先拷贝成 ArrayList"。
     *                   player_data 快照在 {@code connectionLock} 内取（R7-C/P1-3）。
     */
    private void savePlayerDataInternal(UUID playerId, Collection<String> wordFilter) {
        // R7-C（P1-3）：写入序号必须<b>先于</b>任何取值采集。保存线程用"保存前后序号是否
        // 相同"判断窗口内有没有新写入（见 clearDirty）；若先取值再记序号，取值之后、
        // 记序号之前的那次写入会被误判成"已包含在快照里"，commit 后标记被清而新值丢失。
        //
        // R7-C 追补（P2-2）：本行与下面"第一次迭代 wordFilter"的先后顺序是正确性前提。
        // 反例（改传活引用之前的真实窗口）：saveDirty 在<b>参数求值</b>时先执行
        // {@code new ArrayList<>(words)}（t0），随后主线程 markWordDirty(W) 完成 add+bump
        // 序号 4→5（t1），本方法才读 seqAtSnapshot 得到 <b>5</b>（t2）—— 序号已经包含
        // 那次写入，但拷贝里没有 W，本次只写下旧词（t3）；commit 后 clearDirty 比较
        // currentWriteSeq()==5 == seqAtSnapshot==5，判定"窗口内无新写入"而整包清空（t4）。
        // 结果是 W 的标记被清、数据也从未落库，只能等 12 个活跃轮次 / 36 个空闲轮次的
        // 全量，或玩家 quit 的 unloadPlayerData 才补上。注意这不是"多保留一轮"，
        // 而是<b>标记丢失 + 数据滞后</b>。
        //
        // 封死方式：增量路径传 newKeySet() 的活引用，本方法在 seq 采集<b>之后</b>才开始
        // 迭代（弱一致，不会 CME）。于是 seq 之后发生的写入要么被本次迭代看到并写入，
        // 要么没被看到但序号已变、clearDirty 整包保留 —— 两种分支都不会"清标记却没写值"。
        final long seqAtSnapshot = currentWriteSeq(playerId);

        String tablePrefix = databaseManager.getTablePrefix();
        String upsertSql = buildUpsertSql(tablePrefix);

        synchronized (databaseManager.getConnectionLock()) {
        // K：取连接单独设 try/catch(Exception)。不能把整个事务体一起扩到 catch(Exception)：
        // 那会把事务体内真正的编程错误（NPE/越界）也吞成一条 WARNING，让"没保存"看起来
        // 像"保存了"。这里只兜住 getConnection 的 RuntimeException，失败时<b>不清脏标记</b>
        // 直接 return —— 下一轮 saveDirty 会用同样的词重试（UPSERT 幂等），数据不丢。
        Connection conn;
        try {
            conn = databaseManager.getConnection();
        } catch (Exception e) {
            plugin.getLogger().log(Level.WARNING,
                    "Failed to acquire connection while saving player data (dirty flags kept, will retry): "
                            + playerId, e);
            return;
        }
        // R7-C（P1-3）：<b>所有取值都必须在这里、持锁之后做</b>。
        // 原实现把 masteryMap 与 player_data 快照都在锁外读，等于在"取值"与"抢锁写库"
        // 之间留了一个任意长的排队窗口：
        //   ① player_data 路径：异步保存取完旧快照后排队 → 玩家结算一局并 quit，
        //      主线程的 savePlayerData 抢到锁先写入新值并清缓存 → 本线程获锁后用旧快照
        //      覆盖，total_score / total_sessions 永久少一局。这两个值只存在于 player_data，
        //      下次 join 不会从 word_progress 重建 —— 不可自愈的数据损坏（本次回归）。
        //   ② word_progress 路径：锁外读到非 null 的 masteryMap（旧引用仍带着词表），
        //      但 quit 已清空 correct/incorrect/review 四个 map → 循环里 getIntValue 回落 0，
        //      用"正确 mastery + 全 0 计数"覆盖刚由 quit 全量写好的行。
        // 进锁后取值的额外好处：masteryMap == null && snap == null 的早退判断（清已下线
        // 玩家的 dirty 残留）看到的是"清缓存之后"的真实状态，而不是排队前的旧状态。
        final Map<String, Double> masteryMap = wordMasteryCache.get(playerId);
        final PlayerDataSnapshot snap = snapshotPlayerData(playerId);
        if (masteryMap == null && snap == null) {
            // 缓存已彻底清空（quit/reload 后）：内存里没有任何可落盘的东西。
            // 清掉标记，避免 dirty 集合为已下线玩家无限积累。
            dirtyPlayers.remove(playerId);
            dirtyWords.remove(playerId);
            return;
        }
        // 写库用的词集合（全量 = 整个 masteryMap 的 key；增量 = 调用方传入的脏词集合）。
        // 增量路径这里是 dirtyWords 的<b>活引用</b>，迭代发生在下方 for 循环 —— 即 seq
        // 采集之后，正是 R7-C 追补要的顺序。newKeySet() 迭代弱一致，遍历期间新增的词
        // 可能被看到也可能不被看到，两种结果都安全（见方法头注释）。
        // masteryMap 为 null（只剩统计/玩家名可写）时按"无词可写"处理 —— 仍要落
        // player_data 行，否则 total_score 这类只由 PlayerStats 承载的数据会永远滞后。
        final Collection<String> writtenWords;
        if (wordFilter != null) {
            writtenWords = wordFilter;
        } else if (masteryMap != null) {
            // 全量路径必须拷贝 keySet：迭代期间 masteryMap 仍可能被主线程写入，
            // 而全量的语义是"一个确定的时刻"，不能把并发新增的词算进这一轮。
            writtenWords = new ArrayList<>(masteryMap.keySet());
        } else {
            writtenWords = Collections.emptyList();
        }
        try {
            conn.setAutoCommit(false);

            try (PreparedStatement upsertStmt = conn.prepareStatement(upsertSql)) {

                int staged = 0;
                for (String word : writtenWords) {
                    if (masteryMap == null) {
                        break; // 无词可写（只剩 player_data 行）
                    }
                    Double mastery = masteryMap.get(word);
                    if (mastery == null) {
                        // 全量路径不会出现（keySet 来自同一 map）；增量路径可能是
                        // "只有 recordReview / resetReview 标记、但该词从未进过 masteryMap"的
                        // 词 —— 没有 mastery 就没有可写的行（该列是行的主体），跳过；
                        // 绝不拿 0.0 覆盖 DB 真值。
                        //
                        // R7-C（P2-1）：这里<b>不</b>把词重新加回 dirtyWords。理由：
                        // 重新加回只会让它永远满足 hasWords，每轮周期保存都白起一次事务
                        // （只能写 player_data 行），却仍然写不出这个词，直到 updateWordProgress
                        // 建出 mastery —— 而那一步本身就会 markWordDirty。也就是说"重新加回"
                        // 既不加速落盘，也不比"等 updateWordProgress 再标"多保住任何数据，
                        // 只会把"11/12 轮零 SQL"的收益持续吃掉。故：丢弃标记 + 留痕。
                        // 正常调用方（ReviewScheduler / WordLearningManager）都先走
                        // updateWordProgress，此分支只在未来新调用方误用时出现。
                        plugin.getLogger().log(Level.FINE,
                                "Skip persisting review state for word without mastery "
                                        + "(will be written once updateWordProgress creates it): "
                                        + playerId + " / " + word);
                        continue;
                    }

                    upsertStmt.setString(1, playerId.toString());
                    upsertStmt.setString(2, word);
                    upsertStmt.setDouble(3, mastery);
                    upsertStmt.setInt(4, getIntValue(correctCountCache.get(playerId), word));
                    upsertStmt.setInt(5, getIntValue(incorrectCountCache.get(playerId), word));
                    upsertStmt.setLong(6, getLongValue(lastReviewTimeCache.get(playerId), word));
                    upsertStmt.setInt(7, getIntValue(reviewCountCache.get(playerId), word));

                    upsertStmt.addBatch();
                    staged++;
                }

                // 空 batch 不调 executeBatch：部分驱动对空 batch 的行为未定义；
                // "只有 player_data 脏"的增量保存会走到这里（staged == 0）。
                if (staged > 0) {
                    upsertStmt.executeBatch();
                }

                // 保存玩家统计数据到 player_data 表
                // R7-A：全量与增量都写这一行（只有一行，增量写它没有任何额外代价；
                // 不写就会让 total_words_learned / total_sessions / total_score 永久滞后）。
                // R-48：这一行现在同时携带去规范化的 answered_count —— 由 SQL 内的
                // 相关子查询按 uuid 重算，因此必须在 executeBatch() <b>之后</b>执行
                // （语句按调用顺序生效，此时本轮词行已落库，子查询才看得到新值）。
                // 见 buildPlayerDataUpsertSql 的长注释（含"为什么不用内存 map 数"）。
                if (snap != null) {
                    String statsSql = buildPlayerDataUpsertSql(tablePrefix);
                    try (PreparedStatement statsStmt = conn.prepareStatement(statsSql)) {
                        statsStmt.setString(1, playerId.toString());
                        statsStmt.setString(2, snap.name);
                        statsStmt.setInt(3, snap.words);
                        statsStmt.setInt(4, snap.sessions);
                        statsStmt.setLong(5, snap.score);
                        statsStmt.setLong(6, System.currentTimeMillis());
                        // 第 7 位是 answered_count 子查询里的 uuid 谓词（同一个人）
                        statsStmt.setString(7, playerId.toString());
                        statsStmt.executeUpdate();
                    }
                }

                conn.commit();
            } catch (SQLException e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(true);
            }
        } catch (SQLException e) {
            // 失败：不清标记 —— 下一轮 saveDirty 会用同样的词重试（UPSERT 幂等）。
            plugin.getLogger().log(Level.WARNING, "Failed to save player data: " + playerId, e);
            return;
        }
        }

        // 只有 commit 成功才会走到这里。
        clearDirty(playerId, seqAtSnapshot);
    }

    /** R7-A：取 player_data 行的写库快照；{@code playerStatsCache} 无该玩家时返回 null（不写行）。 */
    private PlayerDataSnapshot snapshotPlayerData(UUID playerId) {
        // EH-02：本次会话统计从未成功读出 → 快照全是零值假象，返回 null = 不写这一行。
        if (statsUnloaded.contains(playerId)) {
            return null;
        }
        PlayerStats stats = playerStatsCache.get(playerId);
        if (stats == null) {
            return null;
        }
        return new PlayerDataSnapshot(playerNameCache.get(playerId),
                stats.getTotalWords(), stats.getTotalSessions(), stats.getTotalScore());
    }

    /**
     * commit 成功之后清脏标记。**全有或全无**：只有当保存窗口内没有任何新写入时才清。
     *
     * <p>为什么不做"按词精细清理"（只移除本次写过的词）：那样会漏掉一种情况 ——
     * 保存线程读到 {@code apple=0.4} 后、commit 前，主线程把它改成 0.6。此时
     * "apple" 本来就在 dirty 集合里，主线程的 add 是 no-op，但这是<b>一次新写入</b>；
     * 若 commit 后按词移除 apple，0.6 就只存在于内存里，直到 12 轮后的全量兜底才落盘。
     *
     * <p>所以判断依据是 {@link #playerWriteSeq} 的序号，而不是"哪些词被写过"：
     * 序号没变 = 保存的这些值仍然是最新值 = 可以整批清；序号变了 = 一律保留，
     * 下一轮重写（重复写几个词只是几次幂等 UPSERT，代价远小于丢一次更新）。
     *
     * <p><b>R7-C 追补（P2-2）：本方法的判断只在"seq 采集之后才开始读数据"时才成立。</b>
     * 它把"序号没变"当作"本次写出的值已覆盖所有写入"的证明，而这个证明要求：seq 采集
     * 点之后发生的任何写入，要么被本次读到，要么让序号改变。若增量路径在 seq 采集<b>之前</b>
     * 就把词集合拷贝走（{@code new ArrayList<>(words)} 在参数求值时执行），这个前提被打破：
     * 拷贝之后、seq 采集之前新增的词两头落空 —— 不在拷贝里，序号却已计入它 ——
     * {@code clearDirty} 于是清掉了它的标记，而它从未落库。修复在 {@link #saveDirty}
     * （传活引用）：本方法无需改动，但它的正确性依赖那一点，勿单独回退。
     *
     * @param playerId     玩家
     * @param seqAtSnapshot 采集写入序号那一刻（方法体第一行，先于任何取值/迭代）
     */
    private void clearDirty(UUID playerId, long seqAtSnapshot) {
        if (currentWriteSeq(playerId) != seqAtSnapshot) {
            // 保存窗口内有新写入：整批保留，下轮重写
            return;
        }
        dirtyWords.remove(playerId);
        dirtyPlayers.remove(playerId);
    }

    /**
     * R7-A：写 {@code player_data} 行时使用的不可变快照。
     *
     * <p>为什么需要它（同时也是 {@link PlayerStats} 并发修复的第二道保险）：
     * {@link PlayerStats} 有 4 个字段，保存线程若逐个 {@code get} 读取，主线程可能在
     * 两次读之间完成一次结算，写出"新 total_words + 旧 total_sessions"这种跨字段
     * 不一致的行。这里一次取全，配合字段的 {@code volatile}，保证这一行写出去的
     * 4 个值来自同一个观察点（逐字段可见性由 volatile 保证；4 个字段之间仍然不是原子的，
     * 但那只是"某次结算的部分统计晚一轮落库"，下轮全量/增量保存会以绝对值覆盖，
     * 不会累积错误）。
     *
     * <p><b>R7-C（P1-3）：取快照的位置必须在 {@code synchronized (connectionLock)} 之内。</b>
     * 锁外取会把"取快照"与"抢锁写库"之间隔开一个任意长的排队窗口，异步保存任务可能
     * 拿着排在锁外的旧值覆盖掉主线程（quit 全量）刚写进去的新值；进锁后取快照则
     * 保证"读到的值"与"写出的值"之间没有任何其他落盘路径插入。注意这不改变本类
     * "快照一次取全"的初衷，只是把观察点挪进临界区。
     */
    private static final class PlayerDataSnapshot {
        final String name;
        final int words;
        final int sessions;
        final long score;

        PlayerDataSnapshot(String name, int words, int sessions, long score) {
            this.name = name;
            this.words = words;
            this.sessions = sessions;
            this.score = score;
        }
    }

    private String buildUpsertSql(String tablePrefix) {
        if (databaseManager.isSQLite()) {
            return "INSERT OR REPLACE INTO " + tablePrefix
                    + "word_progress (uuid, word, mastery, correct_count, incorrect_count, last_review_time, review_count) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?)";
        } else {
            return "INSERT INTO " + tablePrefix
                    + "word_progress (uuid, word, mastery, correct_count, incorrect_count, last_review_time, review_count) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?) "
                    + "ON DUPLICATE KEY UPDATE mastery=VALUES(mastery), correct_count=VALUES(correct_count), "
                    + "incorrect_count=VALUES(incorrect_count), last_review_time=VALUES(last_review_time), "
                    + "review_count=VALUES(review_count)";
        }
    }

    /**
     * R7-A：{@code player_data} 行 UPSERT SQL —— 从原 {@code savePlayerData} 内联串
     * 原样抽出，全量路径与增量路径共用同一字符串（避免两套语义分叉）。
     * H10：UPSERT 携带 player_name；COALESCE 保证缓存缺失（null）时不覆盖已有名字。
     *
     * <p><b>R-48：{@code answered_count} 就地重算，不另起语句。</b>第 7 个占位符是
     * {@code answered_count}，绑的是<b>同一条 SQL 里的相关子查询</b>
     * （{@code SELECT COUNT(*) FROM word_progress WHERE uuid = ? AND correct+incorrect > 0}），
     * 第 8 个占位符就是这个子查询的 uuid。
     *
     * <p><b>为什么是"重算"而不是"内存 map 数一数"</b>（两种算法都评估过）：
     * <ul>
     *   <li><b>重算（选中）</b>：真源是 DB，天然无漂移。增量保存只写
     *       {@code dirtyWords} 里的词，而内存 map 里还留着<b>这一轮没写</b>的词 ——
     *       若用内存 map 数，得到的是"内存认为答过多少"，不是"库里现在答过多少"；
     *       两者在 {@code loadPlayerData} 读失败（{@code statsUnloaded}）、
     *       {@code evictOfflinePlayerCaches} 摘过缓存、或某轮只写了部分词时都会分叉，
     *       而分叉的后果是"广场上多一个/少一个人"，没有任何日志。代价已实测：
     *       单玩家全量 COUNT 走 {@code UNIQUE(uuid,word)} 的 uuid 前缀索引，
     *       1M 行库、30 词/人的玩家 <b>0.2 ms</b>（最坏 1357 词也仍在亚毫秒级）。</li>
     *   <li><b>内存计数（否决）</b>：零查询，但正确性依赖"5 张 map 恒为 DB 的超集且
     *       恒一致"。本类恰恰有多处会打破这个前提（见上）——本仓反复裁过"不拿内存镜像
     *       当真源"（F3 裁决：广场数据源 = DB 真值，非内存统计镜像）。</li>
     * </ul>
     *
     * <p><b>为什么塞进同一条语句（而不是 executeBatch 之后再发一条 UPDATE）</b>：
     * <ol>
     *   <li>同一事务内可见：子查询在 {@code executeBatch()} <b>之后</b>才执行（语句按
     *       调用顺序执行），所以它算的是"本轮词行已落"之后的值，不是旧值。
     *       （已实证：同事务先 UPSERT 词行再跑本语句，读到的就是新词。）</li>
     *   <li>不新增往返：每个保存轮次本来就是"1 次 executeBatch + 1 次 executeUpdate"，
     *       塞进去不改变条数（{@code PlayerStatsDirtyHookTest} 的
     *       "应恰好准备一条 player_data 写入语句" 仍然成立）。</li>
     *   <li>原子：两者在同一事务里，不会出现"词行写了、计数没写"的中间态。</li>
     * </ol>
     *
     * <p><b>方言</b>：SQLite 与 MySQL 的 INSERT 头部完全相同（含子查询），只有冲突子句
     * 不同；{@code excluded.answered_count} / {@code VALUES(answered_count)} 都指向
     * "本该插入的那一行"的值，即上面子查询的结果。两方言各自实证过（重跑幂等、
     * 新玩家首行正确）。刻意不用 {@code ON CONFLICT ... DO UPDATE ... WHERE} 之类
     * 只有单方言认的写法。
     *
     * <p><b>已知残余窗口（不是缺陷，是既有 fail-closed 语义的自然结果）</b>：
     * {@code snapshotPlayerData} 返回 null（该玩家统计读失败 / 缓存已清）时本语句整条
     * 不执行，于是 {@code answered_count} 也不会刷新 —— 与 {@code total_score} 等列
     * 的处理完全一致（本类从不拿零值假象覆写真值，见 EH-02）。下一次成功保存会补上。
     */
    private String buildPlayerDataUpsertSql(String tablePrefix) {
        String head = "INSERT INTO " + tablePrefix + "player_data (uuid, player_name, "
                + "total_words_learned, total_sessions, total_score, updated_at, answered_count) "
                + "VALUES (?, ?, ?, ?, ?, ?, (SELECT COUNT(*) FROM " + tablePrefix
                + "word_progress wp WHERE wp.uuid = ? "
                + "AND wp.correct_count + wp.incorrect_count > 0)) ";
        return databaseManager.isSQLite()
                ? head + "ON CONFLICT(uuid) DO UPDATE SET player_name=COALESCE(excluded.player_name, player_name), total_words_learned=excluded.total_words_learned, total_sessions=excluded.total_sessions, total_score=excluded.total_score, updated_at=excluded.updated_at, answered_count=excluded.answered_count"
                : head + "ON DUPLICATE KEY UPDATE player_name=COALESCE(VALUES(player_name), player_name), total_words_learned=VALUES(total_words_learned), total_sessions=VALUES(total_sessions), total_score=VALUES(total_score), updated_at=VALUES(updated_at), answered_count=VALUES(answered_count)";
    }

    private int getIntValue(Map<String, Integer> map, String key) {
        if (map == null) return 0;
        Integer val = map.get(key);
        return val != null ? val : 0;
    }

    private long getLongValue(Map<String, Long> map, String key) {
        if (map == null) return 0L;
        Long val = map.get(key);
        return val != null ? val : 0L;
    }

    /**
     * Get the set of words a player has mastered.
     * Results are cached and invalidated automatically when mastery data changes.
     */
    public Set<String> getMasteredWords(UUID playerId) {
        Set<String> cached = masteredWordsCache.get(playerId);
        if (cached != null) {
            return cached;
        }

        Map<String, Double> masteryMap = wordMasteryCache.get(playerId);
        if (masteryMap == null) {
            loadPlayerData(playerId);
            masteryMap = wordMasteryCache.get(playerId);
        }

        double threshold = masteryThreshold();

        Set<String> mastered = new HashSet<>();
        if (masteryMap != null) {
            for (Map.Entry<String, Double> entry : masteryMap.entrySet()) {
                if (entry.getValue() >= threshold) {
                    mastered.add(entry.getKey());
                }
            }
        }

        Set<String> unmodifiable = Collections.unmodifiableSet(mastered);
        masteredWordsCache.put(playerId, unmodifiable);
        return unmodifiable;
    }

    /**
     * B2b（R3-b）：取「最近 {@code windowMillis} 毫秒内答过的词」。
     *
     * <p>读时顺手<b>剪枝</b>：窗口外的条目在本次读取时删掉，避免只增不删的内存泄漏
     * （窗口默认 30 分钟，玩家在线数小时也不该把历史全留在 map 里）。剪枝后若该玩家
     * 的 map 空了，把外层条目一并摘掉。
     *
     * <p>{@code windowMillis <= 0} = 功能关闭，直接返回空集（调用方据此把
     * {@code recent-word-exclusion-minutes: 0} 当作「不排除」）。
     *
     * <p>返回的是<b>防御拷贝</b>：调用方（{@code WordBank.selectWordsForSession}）只读，
     * 但把它包成不可变视图会让每次开局都多一层包装，而拷贝本身只有窗口内的词（≤ 每会话题数），
     * 代价可忽略，且彻底断掉"误改缓存"的可能。
     *
     * @param playerId     玩家
     * @param windowMillis 有效窗口（毫秒）；{@code <= 0} 表示关闭
     * @return 窗口内答过的词（小写）；永不为 {@code null}
     */
    public Set<String> getRecentlyAnsweredWords(UUID playerId, long windowMillis) {
        if (playerId == null || windowMillis <= 0) {
            return Collections.emptySet();
        }

        Map<String, Long> answers = recentAnswerCache.get(playerId);
        if (answers == null || answers.isEmpty()) {
            return Collections.emptySet();
        }

        long cutoff = System.currentTimeMillis() - windowMillis;
        Set<String> recent = new HashSet<>();
        for (Map.Entry<String, Long> entry : answers.entrySet()) {
            Long at = entry.getValue();
            if (at != null && at >= cutoff) {
                recent.add(entry.getKey());
            } else if (at == null) {
                // ConcurrentHashMap 不允许 null 值，理论上不可达；留着防止后人改写入点时
                // 用 remove(key, null) 触发 NPE（该重载的值参数不可为 null）。
                answers.remove(entry.getKey());
            } else {
                // 窗口外：顺手剪掉。remove(key, value) 两参形式避免误删并发写入的新时间戳。
                answers.remove(entry.getKey(), at);
            }
        }
        if (answers.isEmpty()) {
            // 外层条目也摘掉（否则在线玩家的 UUID 会一直堆在 recentAnswerCache 里）。
            // 残余窗口：isEmpty 判断与本次 remove 之间若有并发写入，那条新词会连带被摘 ——
            // 后果是"该词这次没被排除"，窗口只持续 30 分钟且不影响任何落盘数据，可接受。
            recentAnswerCache.remove(playerId, answers);
        }
        return recent;
    }

    /**
     * Update word progress after a learning session.
     * Invalidates the mastered words cache for the player.
     *
     * <p>Block C2（A4/R3-M3）：补全 5 个 map 的 computeIfAbsent —— savePlayerData 按
     * masteryMap 全量遍历、7 列全写，review 两 map 缺失时 getLongValue/getIntValue
     * 回落 0 会覆盖 DB 非零值（复习调度被清零）。masteryMap 的创建点仅本方法与
     * loadPlayerData 两处（后者五 map 全填），故补两行后"凡 savePlayerData 可被触达
     * （masteryMap 非 null）的状态下 5 map 必同存"，覆盖窗口封死。
     *
     * <p><b>返回值：本次结算里「跨过掌握阈值」的词</b>（英文原词 → 中文释义）。
     * 掌握度的<b>唯一</b>写入点是本方法的 {@code masteryMap.put}，而「是否已掌握」的
     * 唯一读侧判据是 {@link #getMasteredWords}（{@code >= mastery-threshold}）——
     * 于是「跨阈」这件事只有本方法算得出来。这里只负责<b>算出并返回</b>，事件由上层
     * （{@code WordManagerImpl.endSession}）派发：数据层不该反向依赖对外事件总线。
     *
     * <p>跨阈判据是「结算前 &lt; 阈值 且 结算后 &gt;= 阈值」，不是「结算后 &gt;= 阈值」——
     * 否则每次答对已掌握的词都要重复报一次（掌握度上限 1.0，后半边永远成立）。
     * 掉下阈值、之后又跨回来会再报一次：语义上确实是「重新掌握」，故意保留。
     *
     * @return 跨阈词（保序：按 {@code results} 的迭代序）；无跨阈时为空 map，永不为 null
     */
    public Map<String, String> updateWordProgress(UUID playerId,
                                                  Map<String, LearningSession.WordResult> results) {
        Map<String, Double> masteryMap = wordMasteryCache.computeIfAbsent(
                playerId, k -> new ConcurrentHashMap<>());
        Map<String, Integer> correctMap = correctCountCache.computeIfAbsent(
                playerId, k -> new ConcurrentHashMap<>());
        Map<String, Integer> incorrectMap = incorrectCountCache.computeIfAbsent(
                playerId, k -> new ConcurrentHashMap<>());
        lastReviewTimeCache.computeIfAbsent(playerId, k -> new ConcurrentHashMap<>());
        reviewCountCache.computeIfAbsent(playerId, k -> new ConcurrentHashMap<>());

        int sessionCorrect = 0;
        int sessionIncorrect = 0;

        Map<String, String> newlyMastered = new LinkedHashMap<>();
        double masteryThreshold = masteryThreshold();

        for (Map.Entry<String, LearningSession.WordResult> entry : results.entrySet()) {
            String word = entry.getKey().toLowerCase();
            LearningSession.WordResult result = entry.getValue();

            int wordCorrect = result.getCorrectCount();
            int wordIncorrect = result.getIncorrectCount();
            correctMap.merge(word, wordCorrect, Integer::sum);
            incorrectMap.merge(word, wordIncorrect, Integer::sum);
            sessionCorrect += wordCorrect;
            sessionIncorrect += wordIncorrect;

            double currentMastery = masteryMap.getOrDefault(word, 0.0);
            double newMastery;

            if (result.isMastered()) {
                newMastery = Math.min(1.0, currentMastery + 0.2);
            } else {
                newMastery = Math.max(0.0, currentMastery - (wordIncorrect * 0.1));
            }

            masteryMap.put(word, newMastery);
            // 跨阈检测：本次结算前在阈值下、结算后到达阈值 → 「学会了一个词」。
            // 用「< 阈值 → >= 阈值」而不是只看 newMastery >= threshold：否则每次答对已掌握的词
            // 都要重复广播一次（掌握度上限 1.0，会永远满足后半边）。
            // 掉下阈值再由后续会话跨回来会再触发一次 —— 语义上确实是「重新掌握」，故意保留。
            if (currentMastery < masteryThreshold && newMastery >= masteryThreshold) {
                String chinese = result.getWord() != null ? result.getWord().getChinese() : null;
                newlyMastered.put(result.getWord() != null
                        ? result.getWord().getEnglish() : word, chinese);
            }
            // R7-A markWordDirty 点 1/7 + 2/7（同一处覆盖两个写入点）：
            //   1/7 = masteryMap.put(word, newMastery)（掌握度）
            //   2/7 = correctMap.merge / incorrectMap.merge（正确/错误计数）
            // 三个 map 的同一词一次标记即可（dirtyWords 是词级粒度，不区分 map）。
            // 必须放在三个 map 的写入<b>之后</b>：标记会推进写入序号，保存线程据此判断
            // "窗口内是否有新写入"；先标后写会让"读到旧值 + 序号未变 → 误清标记"成立。
            // 不按"是否答过"过滤 —— 未作答的词 mastery 也可能被写，凡进循环即标。
            markWordDirty(playerId, word);

            // B2b（R3-b）：近期已答词窗口写入点。
            // 为什么<b>放在这里</b>：所有答题结算（学习会话 / 复习会话 / 下线结算 /
            // AI 纠错闭环）都必须经过 updateWordProgress —— 它是 word_progress 的唯一
            // 结算入口。因此放在这个循环里，"答对"与"答错"都会自动记账，不需要在每个
            // 调用方各写一遍（那样一定会漏掉某条路径）。时间戳取 settle 时刻而非逐题时刻：
            // 窗口语义是"最近 N 分钟内答过的词"，整局共用同一时刻的误差不超过一局时长。
            // 纯内存操作，不标脏 —— 本 map 不落库（见字段注释）。
            //
            // 只记"实际作答过"的词：results 里也包含中途 stop 残留的未作答词
            // （correct + incorrect == 0，与 endSession / review 分支的 continue 判据同源）。
            // 把没答过的词算进"近期已答"，会让"开局即停"的玩家把整局词表冻结 30 分钟。
            if (wordCorrect + wordIncorrect > 0) {
                recentAnswerCache.computeIfAbsent(playerId, k -> new ConcurrentHashMap<>())
                        .put(word, System.currentTimeMillis());
            }
        }

        masteredWordsCache.remove(playerId);

        updatePlayerStats(playerId, sessionCorrect, sessionIncorrect);

        return newlyMastered;
    }

    /**
     * 掌握阈值（{@code word-system.review.mastery-threshold}，默认 0.85）。
     *
     * <p><b>为什么抽成一个方法</b>：这个值与 {@link #getMasteredWords} 里判定「已掌握」
     * 用的是同一个键。<b>两处各读一次</b>而不是某一处缓存 —— 让「事件判据」与「抽词排除
     * 判据」在<b>同一个时刻</b>读同一个键，reload 改阈值后两侧同 tick 生效；若缓存成字段，
     * 两侧会在 reload 后短暂用不同阈值，事件说"学会了"而抽词仍把它算未掌握。</p>
     *
     * <p>配置或配置管理器缺失时回落默认 0.85（与 {@code getMasteredWords} 同口径）；
     * {@code plugin} 为 null 只可能出现在测试替身场景，同样回落而不抛。</p>
     */
    private double masteryThreshold() {
        if (plugin == null || plugin.getConfigManager() == null
                || plugin.getConfigManager().getMainConfig() == null) {
            return 0.85;
        }
        return plugin.getConfigManager().getMainConfig()
                .getDouble("word-system.review.mastery-threshold", 0.85);
    }

    /**
     * Block C2（A5/R3-M4）：会话结算入口 —— total_sessions 按"局数口径"累加
     * （每次会话结束 +1，同日多局累计）。与 player_sessions 表"每人每日一行"的
     * 学习天数口径**不同源**（后者另有 DatabaseManager.getTotalSessions 消费）；
     * 成就判定（AchievementManager 按 total_sessions 涨幅）以本口径为准，属既定语义。
     */
    private void updatePlayerStats(UUID playerId, int correct, int incorrect) {
        PlayerStats stats = statsFor(playerId);
        stats.addCorrect(correct);
        stats.addIncorrect(incorrect);
        stats.incrementSessions();
        // R7-A markDirty 点 3/7：player_data 行（total_words_learned / total_sessions）。
        // addXxx / incrementXxx 的 dirtyHook 已标记过一次；这里显式再标一次是为了让
        // "本方法的写入点"在代码里可见（幂等，无额外代价）。
        markDirty(playerId);
    }

    /**
     * R7-A：取（必要时创建）玩家统计实例，并保证它挂着脏标记钩子。
     *
     * <p>{@link PlayerStats} 的变更方法会回调 {@code markDirty}，所以任何外部调用方
     * （如 {@code WordManagerImpl} 的 {@code getPlayerStats(id).addScore(...)}）都自动标脏，
     * 不依赖"枚举所有写入点"。
     */
    private PlayerStats statsFor(UUID playerId) {
        return playerStatsCache.computeIfAbsent(playerId, k -> {
            PlayerStats s = new PlayerStats();
            s.setDirtyHook(() -> markDirty(k));
            return s;
        });
    }

    /**
     * Get last review times for a player's words.
     *
     * <p><b>R7-C（P2-3）：返回不可修改视图</b>。原实现直接返回缓存内部的活引用，
     * 任何调用方都能绕过 {@link #markWordDirty} 直接写 —— 写进去的值既不进脏标记，
     * 也就永远不会落库（直到 12 轮全量兜底，甚至因缓存被清而丢失）。当前唯一调用方
     * {@code ReviewScheduler.getDueReviewWords} 只遍历不写，{@code unmodifiableMap}
     * 零拷贝且遍历语义不变；改为抛出 {@code UnsupportedOperationException} 反而能
     * 在第一次误写时立即暴露问题，而不是静默丢数据。
     *
     * <p>{@code computeIfAbsent} 仍保留：cache miss 时需要建出空 map，否则调用方的
     * 遍历会拿到 NPE（且 review 调度需要该玩家条目存在）。
     */
    public Map<String, Long> getLastReviewTimes(UUID playerId) {
        return Collections.unmodifiableMap(
                lastReviewTimeCache.computeIfAbsent(playerId, k -> new ConcurrentHashMap<>()));
    }

    /**
     * Get review counts for a player's words.
     *
     * <p><b>R7-C（P2-3）：返回不可修改视图</b>，理由同 {@link #getLastReviewTimes}。
     */
    public Map<String, Integer> getReviewCounts(UUID playerId) {
        return Collections.unmodifiableMap(
                reviewCountCache.computeIfAbsent(playerId, k -> new ConcurrentHashMap<>()));
    }

    /**
     * 复习排程的<b>非创建式</b>只读快照：两张复习 map 一起取，任一不在内存就整体算「未知」。
     *
     * <p><b>与 {@link #getLastReviewTimes} / {@link #getReviewCounts} 的唯一差别是
     * miss 语义：本方法绝不建条目</b>。那两个方法用 {@code computeIfAbsent}，于是
     * 「从未载入」与「刚刚 quit 被 {@link #unloadPlayerData} 清掉」的玩家都会得到一张
     * 刚建出来的空表 —— 调用方遍历它只会得到「0 个词」，一个<b>看起来完全可信的假数</b>。
     * 展示路径（{@code %lle_review_due%}）宁可空着也不能发这种数，故必须能区分
     * 「确实是 0」与「根本不知道」。
     *
     * <p><b>两张 map 必须一起给</b>：到期判定要同时读 {@code lastReviewTime} 与
     * {@code reviewCount}，只给其中一张会让调用方不得不回去调上面两个创建式方法补另一张 ——
     * 那等于把两次 {@code computeIfAbsent} 又请回来了。故这里要么两张都给，要么都不给。
     *
     * <p><b>谁负责判「读失败」</b>：{@link #isStatsUnloaded} 由<b>调用方</b>判，本方法只回答
     * 「数据在不在内存」。理由：两个判据的失效来源不同（一个是没有数据，一个是数据不可信），
     * 而调用方还要把 isStatsUnloaded 用于别的占位符族；把两者混进本方法的返回值，
     * 会让「不在内存」与「在内存但不可信」在调用方那里被压成同一种状态，将来想区分时
     * 无处可退。{@code null} 返回值的含义<b>只有</b>「不在内存」。
     *
     * <p><b>不可写</b>：两张 map 都是既有缓存内部实例的 {@code unmodifiableMap} 视图，
     * 与 {@link #getLastReviewTimes} 同口径 —— 本方法<b>不</b>为它们复制/创建任何 map
     * （无拷贝、无分配，PAPI 高频路径可直接调用）。写路径只允许走
     * {@link #recordReview} / {@link #seedReview} / {@link #resetReview}（它们会标脏）。
     *
     * <p><b>三态，而不是两态（R-49 修正）</b>：只判「map 在不在」是不够的。这两张 map
     * 有<b>六个</b>会建空表的创建点（{@link #updateWordProgress} 无条件建、
     * {@link #recordReview} / {@link #seedReview} / {@link #resetReview} 各建一次、
     * 以及 {@link #getLastReviewTimes} / {@link #getReviewCounts} 这两个创建式访问器），
     * 于是「内存里有一张空表」与「这个玩家确实一个复习词都没有」在内存里<b>同构</b>。
     * 具体故障链：{@code /lea reload} → {@link #clearCache()} 清空两张 map（同时清掉
     * {@link #reviewProgressReadComplete}）→ 5 分钟内复习提醒任务对在线玩家调
     * {@code ReviewScheduler.checkAndNotifyReviews → getDueReviewWords} → 两个
     * {@code computeIfAbsent} 把空表建回来 → 本方法若只看「map 在不在」就会返回一张
     * <b>非 null 的空快照</b> → 展示层算出 0 并因非空缓存 30 秒。
     * 所以「map 存在」之外还必须要求 {@link #reviewProgressReadComplete}：
     * 该玩家这两张 map 的内容来自一次<b>完整成功的</b> {@link #loadPlayerData}。
     *
     * <p><b>这条判据与 {@link #isStatsUnloaded} 不重复</b>：后者管「读失败」，本字段管
     * 「<b>没读过</b>」（reload 清空后从未重载 / 空表由写路径建出）。两个失效来源不同，
     * 必须各有一条判据 —— 只有 isStatsUnloaded 时，本条故障链（读成功过、但随后被清空
     * 又由写路径建表）完全不在它的射程内。
     *
     * <p><b>已知的残余窗口</b>：join 预热的 {@code loadPlayerData} 是异步的，在它跑完之前
     * 本方法返回 {@code null}（未知），展示层显示空串而不是 0。这个窗口是毫秒级，
     * 且此时库里的进度本来也还没进内存 —— 显示「不知道」是对的。
     *
     * @param playerId 玩家 UUID；{@code null} 返回 {@code null}（不抛）
     * @return 两张 map 的只读快照；{@code null} = 该玩家的复习数据不可信
     *         （从未载入 / 已下线 / reload 后未重载 / 空表由写路径建出 —— 一律「未知」，
     *         调用方不得当成 0）
     */
    public ReviewProgressSnapshot getReviewProgressIfLoaded(UUID playerId) {
        if (playerId == null) {
            return null;
        }
        // 无 computeIfAbsent：miss 必须返回 null 而不是建一张空表（见 javadoc）。
        Map<String, Long> lastReviewTimes = lastReviewTimeCache.get(playerId);
        if (lastReviewTimes == null) {
            return null;
        }
        Map<String, Integer> reviewCounts = reviewCountCache.get(playerId);
        if (reviewCounts == null) {
            // 半加载状态（两段 fill 不是原子的）：任一缺失都算未知，不用另一张的空表凑数。
            return null;
        }
        // R-49：map 存在 ≠ 内容可信 —— 空表可能刚由 computeIfAbsent 建出（见 javadoc 的
        // 故障链）。只有 loadPlayerData 的两段 fill 都成功过，这两张表才配被当成真值。
        if (!reviewProgressReadComplete.contains(playerId)) {
            return null;
        }
        return new ReviewProgressSnapshot(Collections.unmodifiableMap(lastReviewTimes),
                Collections.unmodifiableMap(reviewCounts));
    }

    /**
     * {@link #getReviewProgressIfLoaded(UUID)} 的返回值：复习排程要用的两张只读 map。
     *
     * <p>只做承载，不含任何到期判定 —— 判据的唯一实现在
     * {@code ReviewScheduler}，本类不理解艾宾浩斯间隔（否则「复习会话拿到的词」与
     * 「占位符数到的个数」会各有各的算法并慢慢漂移）。
     *
     * @param lastReviewTimes 词（小写）→ 上次复习时间戳；{@code <= 0} 是「从未排程」哨兵
     * @param reviewCounts    词（小写）→ 已完成的复习次数
     */
    public record ReviewProgressSnapshot(Map<String, Long> lastReviewTimes,
                                        Map<String, Integer> reviewCounts) {
    }

    /**
     * Record a completed review for a word.
     */
    public void recordReview(UUID playerId, String word) {
        String wordLower = word.toLowerCase();

        Map<String, Long> reviewTimes = lastReviewTimeCache.computeIfAbsent(
                playerId, k -> new ConcurrentHashMap<>());
        reviewTimes.put(wordLower, System.currentTimeMillis());

        Map<String, Integer> reviewCounts = reviewCountCache.computeIfAbsent(
                playerId, k -> new ConcurrentHashMap<>());
        reviewCounts.merge(wordLower, 1, Integer::sum);

        // R7-A markWordDirty 点 5/7：reviewCountCache.merge(wordLower, +1)（lastReviewTime 同词）。
        markWordDirty(playerId, wordLower);
    }

    /**
     * H5：普通学习结算时写入复习种子。
     * 仅当词条没有任何复习进度（无 lastReviewTime 且无 reviewCount）时才写：
     * lastReviewTime=now、reviewCount=0。已有种子或已进入复习流程的词不动，
     * 避免覆盖真实的复习间隔进度。
     */
    public void seedReview(UUID playerId, String word) {
        String wordLower = word.toLowerCase();

        Map<String, Long> reviewTimes = lastReviewTimeCache.computeIfAbsent(
                playerId, k -> new ConcurrentHashMap<>());
        if (reviewTimes.containsKey(wordLower)) {
            return;
        }
        Map<String, Integer> reviewCounts = reviewCountCache.computeIfAbsent(
                playerId, k -> new ConcurrentHashMap<>());
        if (reviewCounts.containsKey(wordLower)) {
            return;
        }

        reviewTimes.put(wordLower, System.currentTimeMillis());
        reviewCounts.put(wordLower, 0);

        // P1-RT-3：把词挂进 masteryMap 才能落库。savePlayerData 只遍历 wordMasteryCache
        // （即"走过会话结算"的词），而 seedReview 的调用方包括 AI 纠错闭环
        // （ChatFeedbackManager）——那条路径的词可能从未出现在 word_progress 里，
        // 只写两个内存 map 会导致"本次在线可见、重启即消失"。
        // putIfAbsent(0.0) 不改变已有词的掌握度（0 = 未掌握），只是补一行让 UPSERT 带上
        // 刚写入的 lastReviewTime / reviewCount；真实掌握度仍由 updateWordProgress 维护。
        wordMasteryCache.computeIfAbsent(playerId, k -> new ConcurrentHashMap<>())
                .putIfAbsent(wordLower, 0.0);

        // R7-A markWordDirty 点 6/7：seedReview 写 lastReviewTime + reviewCount，
        // 且可能补建 masteryMap 条目（putIfAbsent 0.0）—— 三者同属一个词，一次标记。
        markWordDirty(playerId, wordLower);
    }

    /**
     * H5：复习答错时重置该词的间隔进度。
     * reviewCount 归零 + lastReviewTime=now，下次 due = now + intervals[0]
     * （默认 1h 后再次提醒），而不是直接晋级到更长的间隔。
     */
    public void resetReview(UUID playerId, String word) {
        String wordLower = word.toLowerCase();

        Map<String, Long> reviewTimes = lastReviewTimeCache.computeIfAbsent(
                playerId, k -> new ConcurrentHashMap<>());
        reviewTimes.put(wordLower, System.currentTimeMillis());

        Map<String, Integer> reviewCounts = reviewCountCache.computeIfAbsent(
                playerId, k -> new ConcurrentHashMap<>());
        reviewCounts.put(wordLower, 0);

        // R7-A markWordDirty 点 7/7：resetReview 写 lastReviewTime + reviewCount（mastery 不动）。
        markWordDirty(playerId, wordLower);
    }

    /**
     * Check if a player is currently in a learning session.
     */
    public boolean isPlayerInSession(UUID playerId) {
        return activeSessionPlayers.contains(playerId);
    }

    /**
     * Mark a player as being in a session.
     */
    public void setPlayerInSession(UUID playerId, boolean inSession) {
        if (inSession) {
            activeSessionPlayers.add(playerId);
        } else {
            activeSessionPlayers.remove(playerId);
        }
    }

    /**
     * DC-01：按内存真值双向同步 difficult_words。只写不删留反方向漏洞：删除走
     * runIfSameEpoch，quit 世代推进使其作废 → DB 残行重进时被读回（词复活）。
     * 错题本未整册加载时 counts 可能是 incrementWrongCount 建的空表，此时只写不删。
     *
     * <p><b>r10-s16dc-02：删除方向必须有「这本册子被完整读到过」的证据。</b>
     * 删除方向的推理是「DB 有、内存没有 ⇒ 玩家删掉了这个词」，它的前提是内存那份表
     * 完整覆盖了 DB 里该玩家的行。这个前提**不**等价于「表非 null」——两种情形下
     * 表都非 null 却只含零到几个词，把它们当权威就会把 DB 里其余行逐条 DELETE：
     * <ul>
     *   <li>加载时 SELECT 抖动：一度被写进一份空表（旧实现，见 loadDifficultWordsFromDB）；</li>
     *   <li>加载失败之后由 {@link #addDifficultWord} / {@link #incrementWrongCount} 的
     *       {@code computeIfAbsent} 现场建出的表 —— 只含刚写入的那一个词。</li>
     * </ul>
     * 两种情形在同一处收口：只有 {@link #loadDifficultWordsFromDB} 真的读到 DB 才会
     * 登记 {@link #difficultWordsReadComplete}，本方法据此决定删除方向是否开放。
     *
     * <p>为什么宁可少删也不多删：DB 里的行是权威，多留一行最多让那个词多显示一轮
     * （下一次成功加载时自然对齐），错删一行即刻永久丢失且无报错 —— 两个方向的代价不对等。
     *
     * <p><b>r10-s16dc-02 同族第 2 条（HIGH）：写入方向同样需要这份证据。</b>
     * {@link DatabaseManager#setDifficultWordCount} 是<b>绝对值</b> UPSERT，它成立的隐含前提是
     * 「内存里的 count 是<b>从 DB 读来的基数</b>加上本地增量」。读失败时这个前提不成立：
     * {@code wrongCountCache} 保持 null，玩家答错一个词时 {@link #incrementWrongCount} 的
     * {@code computeIfAbsent} 现场建出空表、{@code merge(+1)} 从 <b>1</b> 起算；而
     * {@code databaseManager.incrementWrongCount} 走的是<b>相对</b>累加
     * （{@code wrong_count = wrong_count + 1}），DB 里真实的 7 先被正确地加成 8，
     * 随后本方法的绝对值刷盘用内存的 1 把它覆写回去 —— 7 次错题计数永久丢失，
     * 与 s16dc-01 的 {@code conversation_count} 归零完全同形，只是入口不同。
     *
     * <p><b>为什么「整册跳过写入」在这里是完全正确的、而不是妥协</b>：读失败期间的每一次答错
     * 都已经由相对累加即时写进 DB 了（增量本身就是「给 DB 加 1」，不需要知道基数），
     * 所以跳过的只是「用一份没有基数可言的绝对值和 DB 里已经正确的相对结果对账」这一步 ——
     * 这一步没有一次能改进数据，只有概率破坏它。反过来，一旦跳过相对累加那一步就是真丢数据。
     *
     * <p><b>为什么粒度取「按玩家」而不是「只跳过读失败后新建的那些词」</b>：
     * 读失败时整张 {@code wrongCountCache} 都从未与 DB 对齐过（要么是 null 被
     * {@code computeIfAbsent} 新建，要么根本不存在），因此「按玩家」与「按词」在故障态下
     * 逐词等价，前者不需要额外的逐词来源记录。而「读到过 + 之后又读失败」时缓存保留的是
     * <b>上一次成功读到的完整快照</b>（读失败不发布，见 {@link #loadDifficultWordsFromDB}），
     * 基数仍然可信，此时标志仍为 true、双向照常工作 —— 不存在「该跳的没跳」。
     *
     * <p>跳过时记 WARNING 而不是静默 return：这条日志是线上区分「相对累加已兜住」与
     * 「相对累加也没成功」的唯一线索，也是本守卫<b>真的被执行过</b>的可观测证据。
     */
    private void flushDifficultWords(UUID playerId) {
        Map<String, Integer> counts = wrongCountCache.get(playerId);
        if (counts == null) {
            return;
        }
        // 写入方向与删除方向共用同一个前提「这本册子完整读到过」：写入方向需要的是
        // 「内存 count 以 DB 为基数」（否则绝对值 UPSERT 会把真实值改成 1），
        // 删除方向需要的是「内存表覆盖了 DB 的行」（否则会逐条误删）。
        if (!difficultWordsReadComplete.contains(playerId)) {
            plugin.getLogger().warning("flushDifficultWords skipped absolute write for "
                    + playerId + ": difficult_words was never fully loaded in this session, so the "
                    + counts.size() + " in-memory count(s) have no DB baseline. Each wrong answer was"
                    + " already persisted by the relative increment, so writing the absolute values"
                    + " now could only overwrite them with a zero-baseline number.");
            return;
        }
        counts.forEach((word, count) -> databaseManager.setDifficultWordCount(playerId, word, count));
        // 读完整过 ⇒ difficultWordsCache 与 wrongCountCache 是同一方法同一时刻发布的
        // （见 loadDifficultWordsFromDB），故此处必非 null；保留判空只为不让删除方向
        // 建在「另一个 map 一定在」的隐式约定上。
        if (difficultWordsCache.get(playerId) == null) {
            return;
        }
        for (DifficultWord dw : databaseManager.getDifficultWords(playerId)) {
            String word = dw.getWord().toLowerCase();
            if (!counts.containsKey(word)) {
                databaseManager.removeDifficultWord(playerId, word);
            }
        }
    }

    /**
     * Unload a player's data from cache (called on player quit).
     *
     * <p>R-03：补清两套今日计数器 —— 原实现只清持久化缓存，防刷上限（今日答题/AI 轮次）
     * 的内存态被漏掉，reset 后不重进服上限不归零。
     *
     * <p>S5 裁决：本方法只清自己持有的 map（含 R-28 的 conversationCountCache）。
     * 其余服务的 quit 级清理（GuiNavigationManager 返回栈 / CheckInManager 签到锁 /
     * RewardEngine 经济提示去重）<strong>不</strong>在这里反向调用 —— RewardEngine 已依赖
     * PlayerDataStore（getTodayAnswerCount 等），由此反向调用会引入双向依赖。
     * 统一收口在 {@code PlayerJoinListener.onPlayerQuit}（Listener → 服务单向，
     * 无环）。{@link #clearCache()}（reload 路径）刻意不清两套今日计数器：
     * reload 不重置防刷是既定语义（F5-04/T0-02 裁决）。
     */
    public void unloadPlayerData(UUID playerId) {
        // DC-01：错题本刷盘已收进 savePlayerData（quit / reload / 关服共同出口），
        // 本行先执行 —— 仍在下面推进世代号之前。
        savePlayerData(playerId);
        // F4 修复：全量落盘<b>之后</b>才让世代前进（反过来会把自己这次落盘判成跨世代），
        // 此后任何仍持旧世代号的在途异步任务都会自我作废。
        AtomicLong epoch = playerCacheEpoch.get(playerId);
        if (epoch != null) {
            epoch.incrementAndGet();
        }
        statsUnloaded.remove(playerId); // EH-02：玩家已下线，读失败标记随缓存一起作废
        profileSaveFailed.remove(playerId); // CT-01：同上
        wordMasteryCache.remove(playerId);
        lastReviewTimeCache.remove(playerId);
        reviewCountCache.remove(playerId);
        correctCountCache.remove(playerId);
        incorrectCountCache.remove(playerId);
        playerStatsCache.remove(playerId);
        activeSessionPlayers.remove(playerId);
        masteredWordsCache.remove(playerId);
        difficultWordsCache.remove(playerId);
        wrongCountCache.remove(playerId);
        difficultWordsReadComplete.remove(playerId); // r10-s16dc-02：随缓存一起作废
        reviewProgressReadComplete.remove(playerId); // R-49：同理 —— 两张复习 map 已被清空
        playerNameCache.remove(playerId);
        // Round 17：这两行的 remove 是<b>安全</b>的 —— 两套计数器现在都有 DB 真源
        // （{@code daily_answer_counters} / {@code ai_round_counters}），下次
        // getTodayAnswerCount / getTodayAiRound 遇到「日期非今日」会先从库 seed 回
        // 真值（见 {@link #getTodayAnswerCount} 与 {@link #getTodayAiRound} 的 javadoc）。
        // 在引入 seed 之前，本行的 remove 就是「退服重进 = 当日答额/轮次额度归零」这条
        // 绕过路径的<b>实现处</b>；现在 remove 只丢缓存、不再丢额度。
        // 另：remove 仍然必要 —— 不清会让离线玩家的 UUID 条目无界增长
        // （{@link #evictOfflinePlayerCaches} 的同款考量）。
        todayAnswerCountCache.remove(playerId);
        todayAiRoundCache.remove(playerId);
        conversationCountCache.remove(playerId); // R-28
        wrongBookClearedCache.remove(playerId); // Phase 3 S-A（H11）
        recentAnswerCache.remove(playerId); // B2b（R3-b）：纯内存窗口，下线即清
        // R7-A：全量 savePlayerData 已兑现所有标记；此处清残留防止为已下线玩家积累。
        // 注意：若上面的 savePlayerData 失败（SQLException），缓存随后仍被清空 ——
        // 这次 quit 的数据就真的丢了。这是 R7-A 之前既有的行为（全量保存失败 + 清缓存），
        // 本流不改变它；保留标记反而会让已下线玩家的 dirty 集合无限增长。
        dirtyPlayers.remove(playerId);
        dirtyWords.remove(playerId);
        dirtySaveCount.remove(playerId);
        idleSaveCount.remove(playerId); // R7-C（P1-2）：空转计数随下线清理，避免为已下线玩家积累
        playerWriteSeq.remove(playerId);
    }

    /**
     * 回收「不在线玩家」的缓存条目（R13：离线展示读的无界增长）。
     *
     * <p><b>缺陷本体</b>：成就墙 / 导出 / 报表这些<b>展示路径</b>可以对<b>离线玩家</b>调
     * {@link #getPlayerStats}（{@code AchievementManager.getProgressSnapshot(targetId)}
     * 的 javadoc 自己写着「targetId 可离线」）。cache miss → {@link #loadPlayerData} 把这玩家的
     * 十几张表全灌进内存。而清理只发生在 {@link #unloadPlayerData}（quit）——
     * <b>离线玩家不会 quit</b>，于是每看一个离线玩家的主页就永久多一份缓存，
     * 整服玩家池越大增长越快，直到 `/lea reload` 或重启。
     *
     * <p><b>为什么可以直接丢弃而不写库</b>：展示读是<b>只读</b>路径 —— 它把 DB 的值读进内存后
     * 没有任何写回。可能带脏数据的路径（答题 / 复习 / 签到 / AI 结算）都要求玩家在线
     * （它们由 listener 或会话驱动），所以「不在线的玩家」其缓存按定义不含未落盘的改动。
     * 保险起见本方法仍然<b>跳过有脏标记的玩家</b>：宁可少回收一个，也不丢一次写入。
     *
     * <p><b>为什么不改 getPlayerStats 走只读快照</b>：{@code WordManagerImpl:177} 的
     * {@code getPlayerStats(id).addScore(...)} 依赖返回的是<b>活对象</b>（改了要标脏落盘）。
     * 改成只读快照会静默丢掉所有得分累加。
     *
     * @param onlineIds 当前在线玩家（这些不回收）
     * @return 本次回收的玩家数
     */
    public int evictOfflinePlayerCaches(Collection<UUID> onlineIds) {
        Set<UUID> keep = onlineIds == null ? Set.of() : new HashSet<>(onlineIds);
        Set<UUID> candidates = new HashSet<>();
        candidates.addAll(playerStatsCache.keySet());
        candidates.addAll(wordMasteryCache.keySet());
        candidates.addAll(conversationCountCache.keySet());
        candidates.addAll(todayAnswerCountCache.keySet());
        candidates.addAll(todayAiRoundCache.keySet());

        int evicted = 0;
        for (UUID id : candidates) {
            if (keep.contains(id)) {
                continue;
            }
            // 有脏标记 = 有未落盘的改动，跳过（见方法 javadoc 的"保险起见"）。
            if (dirtyPlayers.contains(id) || dirtyWords.containsKey(id)) {
                continue;
            }
            statsUnloaded.remove(id);
            profileSaveFailed.remove(id);
            wordMasteryCache.remove(id);
            lastReviewTimeCache.remove(id);
            reviewCountCache.remove(id);
            correctCountCache.remove(id);
            incorrectCountCache.remove(id);
            playerStatsCache.remove(id);
            masteredWordsCache.remove(id);
            difficultWordsCache.remove(id);
            wrongCountCache.remove(id);
            difficultWordsReadComplete.remove(id);
            reviewProgressReadComplete.remove(id); // R-49：两张复习 map 同时被摘掉
            playerNameCache.remove(id);
            todayAnswerCountCache.remove(id);
            todayAiRoundCache.remove(id);
            conversationCountCache.remove(id);
            wrongBookClearedCache.remove(id);
            recentAnswerCache.remove(id);
            playerWriteSeq.remove(id);
            evicted++;
        }
        return evicted;
    }

    /**
     * Clear all in-memory caches.
     * Called during /lea reload to ensure fresh data from disk.
     *
     * <p>R7-A：<b>本方法不落盘</b>（既有的 {@code HotReloadManager.flushOnlinePlayerData}
     * 已在此之前对全部在线玩家走过全量 {@link #savePlayerData}，语义不能在此重复加锁）。
     * 这里同时清掉脏标记与兜底计数 —— 全量落盘已经兑现了所有标记；若不清，
     * 下一次 {@link #saveDirty} 会拿着"已落盘且缓存已清"的过期标记空跑。
     */
    public void clearCache() {
        wordMasteryCache.clear();
        lastReviewTimeCache.clear();
        reviewCountCache.clear();
        correctCountCache.clear();
        incorrectCountCache.clear();
        playerStatsCache.clear();
        activeSessionPlayers.clear();
        masteredWordsCache.clear();
        difficultWordsCache.clear();
        wrongCountCache.clear();
        difficultWordsReadComplete.clear(); // r10-s16dc-02：reload 后须重新读到 DB 才准开删除方向
        reviewProgressReadComplete.clear(); // R-49：同上 —— clearCache 之后谁也没再读过 DB
        playerNameCache.clear();
        conversationCountCache.clear(); // R-28
        wrongBookClearedCache.clear(); // Phase 3 S-A（H11）
        recentAnswerCache.clear(); // B2b（R3-b）：reload 时窗口整体作废（纯内存态，无落盘语义）
        dirtyPlayers.clear(); // R7-A
        dirtyWords.clear(); // R7-A
        dirtySaveCount.clear(); // R7-A
        idleSaveCount.clear(); // R7-C（P1-2）
        playerWriteSeq.clear(); // R7-A
        statsUnloaded.clear(); // EH-02
        profileSaveFailed.clear(); // CT-01
        // F4 修复：reload 同样让所有已知玩家的世代前进（不是清空这张表 —— 清空会让
        // 在途任务捕获的旧世代号与"归零后"的值意外相符，守卫失效）。只在已存在的键上自增。
        for (AtomicLong e : playerCacheEpoch.values()) {
            e.incrementAndGet();
        }
    }

    /**
     * Get a player's aggregate learning statistics.
     */
    public PlayerStats getPlayerStats(UUID playerId) {
        PlayerStats stats = playerStatsCache.get(playerId);
        if (stats == null) {
            loadPlayerData(playerId);
            stats = statsFor(playerId);
        }
        return stats;
    }

    /**
     * DC-01：该玩家的统计值是否处于「本轮未读出」状态。
     *
     * <p><b>为什么需要它</b>：{@link #statsUnloaded} 的语义此前完全封闭在本类内部
     * （唯一用途是 {@link #snapshotPlayerData} 的 fail-closed 不写行），于是所有
     * <b>对外发布统计值</b>的出口都无法知道手里那份 {@link PlayerStats} 其实是读失败后
     * 补的空壳 —— 它们把四字段全 0 当成真值发了出去。{@code /lea export} 的 CSV 就是
     * 其中之一：一行 {@code Total Words=0,Total Sessions=0,…} 混在真数据里且没有任何
     * 标记，比报错更糟（它看起来是可信的）。
     *
     * <p><b>语义严格对齐落盘侧</b>：与 {@link #snapshotPlayerData} 内的判断读同一个
     * 集合、同一时刻，因此"不落库"与"不可信"在两条路径上不会分叉。调用方应在拿到
     * stats 之后<b>立即</b>调用，让判定与读值尽量同源。
     *
     * <p><b>只读、无副作用</b>：不读库、不重试、不写缓存，也不改变
     * {@link #getPlayerStats} 的既有缓存/重试语义。集合本身仍是 {@code private}
     * 且外部无法写入 —— 这里只暴露"某个 UUID 在不在其中"的布尔查询，不交出集合引用，
     * 也不提供 add/remove。
     *
     * @param playerId 玩家 UUID；{@code null} 返回 {@code false}（不抛）
     * @return {@code true} = 本次会话该玩家的统计列读取失败，任何统计值都不可信
     */
    public boolean isStatsUnloaded(UUID playerId) {
        return playerId != null && statsUnloaded.contains(playerId);
    }

    /**
     * Player aggregate statistics for data export and display.
     *
     * <p><b>R7-A 并发修复</b>：四个字段原本是裸 {@code int}/{@code long}，而写入
     * （{@link #updatePlayerStats}、{@code GameWorld} 侧 {@code addScore}）发生在
     * <b>主线程</b>、读取（{@code savePlayerData} 的 player_data 行）发生在
     * <b>异步保存线程</b> —— 没有任何 happens-before 边，保存线程可能永远读不到
     * 主线程的更新（JMM 允许缓存该字段）或读到撕裂值（32 位 JVM 上 long 尤其）。
     *
     * <p>修复方式：字段加 {@code volatile}。
     * <ul>
     *   <li>为什么 volatile 足够：每次操作都是<b>单个字段</b>的读或写；{@code +=} 虽非原子，
     *       但写入方只有主线程一条（会话结算）——不存在写写竞争，只需保证"写入对
     *       其他线程可见 + 不发生字撕裂"，这正是 volatile 的语义；</li>
     *   <li>为什么不用 AtomicInteger/LongAdder：会把 4 个字段的读放大成 4 次原子读，
     *       且 {@code getTotalWords()} 等对外 API 的返回类型/语义要跟着改（波及
     *       AchievementManager/PAPI/各 GUI），收益为零；</li>
     *   <li>跨字段一致性：保存侧用 {@link PlayerDataSnapshot} 一次取全 4 个值
     *       （见 {@link #snapshotPlayerData}），保证写出去的是"同一个观察点"的快照。
     *       4 个字段之间仍非原子，但绝对值覆写 + 下轮全量兜底使误差只可能是
     *       "某次结算的统计晚一轮落库"，不会累积。</li>
     *   <li>没有引入任何新锁：volatile 只是内存屏障，不阻塞、不加锁。</li>
     * </ul>
     */
    public static class PlayerStats {
        private volatile int totalCorrect;
        private volatile int totalIncorrect;
        private volatile int totalSessions;
        private volatile long totalScore;

        /**
         * R7-A：所有<b>变更型</b>方法（addXxx / incrementXxx / setXxx）结束时调用的回调。
         *
         * <p>为什么需要它：{@code WordManagerImpl.endSession} 直接用
         * {@code playerDataStore.getPlayerStats(id).addScore(session.getScore())}
         * 改 {@code totalScore} —— 这条路径<b>不经过</b>本类的任何方法，漏标 markDirty
         * 就等于 {@code total_score} 永不落库（榜单/统计全错）。把标记挂在实例上，
         * 无论谁拿着引用去改都能标脏，比"穷举所有外部写入点"可靠。
         *
         * <p>为 null 时表示该实例只用于读（如 {@link #loadPlayerData} 重建期间的临时对象），
         * 此时不做任何事。
         */
        private Runnable dirtyHook;

        /** 包私有：只允许 {@link PlayerDataStore} 挂接/摘除。 */
        void setDirtyHook(Runnable hook) { this.dirtyHook = hook; }

        private void onMutated() {
            Runnable hook = dirtyHook;
            if (hook != null) {
                hook.run();
            }
        }

        public void addCorrect(int count) { totalCorrect += count; onMutated(); }
        public void addIncorrect(int count) { totalIncorrect += count; onMutated(); }
        /**
         * Block C2（A5/R3-M4）：total_sessions = 学习局数（每次会话结束 +1，同日多局
         * 累计）——与 player_sessions 表"每人每日一行"的天数口径**不同源**；
         * 成就判定（AchievementManager）以本口径为准。
         */
        public void incrementSessions() { totalSessions++; onMutated(); }
        public void addScore(long score) { totalScore += score; onMutated(); }
        public void setSessions(int sessions) { totalSessions = sessions; onMutated(); }
        public void setScore(long score) { totalScore = score; onMutated(); }

        public int getTotalCorrect() { return totalCorrect; }
        public int getTotalIncorrect() { return totalIncorrect; }
        public int getTotalSessions() { return totalSessions; }
        public long getTotalScore() { return totalScore; }

        // M10："已学单词"只计答对（答错进错题本，不算学会）。
        // load 重建与 save 落盘两侧都经此方法，口径天然一致。
        public int getTotalWords() {
            return totalCorrect;
        }
    }

    public static class ProfileSettings {
        /** R-39：年龄合法上限（岁）。超过此值视为脏数据，读侧回 0、写侧钳制。 */
        public static final int MAX_VALID_AGE = 150;

        // R15（wave3 后继审计 · 并发专场）：字段全部 volatile。
        //
        // 为什么必须：本类的实例被放进 profileSettingsCache（一个 ConcurrentHashMap），
        // 而该缓存同时被**主线程**（GUI 渲染、命令）与**异步线程**（赛季结算、报表、
        // 成就判定读 showResults/showInSquare）访问。ConcurrentHashMap 只保证
        // 「map 自身操作的原子性与可见性」，**不保证 value 对象内部字段的可见性** ——
        // 主线程 setShowInSquare(false) 之后，异步线程完全可能继续读到旧的 true
        // （无 happens-before 边，字段可长期停留在 CPU 缓存里）。
        //
        // 具体后果：隐私开关被关掉后，异步的广场/报表路径仍可能把该玩家展示出去 ——
        // 这正是 D2「隐私优先」要防的事，而它只在并发下偶发，单测永远抓不到。
        //
        // 用 volatile 而不是加锁：这里的字段都是原始类型、彼此独立，没有需要整体原子性的
        // 不变量组合；volatile 的可见性保证已足够，且零锁开销（这些 getter 在渲染热路径上）。
        private volatile int age;
        // D2 隐私优先：新玩家默认不公开答案
        private volatile boolean showAnswers = false;
        private volatile boolean showResults = true;
        private volatile boolean showInSquare = true;
        // Phase 3 S-A：per-player 音效开关，默认开（fail-open，见 SoundManager 门）
        private volatile boolean soundsEnabled = true;
        // R1/R4 教育骚扰治理：玩家侧提醒总开关，默认开（不打扰既有玩家 —— 保持上线行为不变）。
        // 关闭后不再收到每日学习提醒 / 进服提醒 / 复习提醒；服务器级 config
        // （daily-reminder.* / word-system.review.*）仍是总闸，本开关只能再收紧不能越权放开。
        private volatile boolean remindersEnabled = true;

        /**
         * R-39 读侧校验：年龄 0 = 未设置（正常态，GUI 显示"未设置"）；
         * 负数或 &gt; MAX_VALID_AGE 视为脏数据，回 0。
         */
        public int getAge() {
            if (age < 0 || age > MAX_VALID_AGE) {
                return 0;
            }
            return age;
        }
        public void setAge(int age) { this.age = age; }
        public boolean isShowAnswers() { return showAnswers; }
        public void setShowAnswers(boolean showAnswers) { this.showAnswers = showAnswers; }
        public boolean isShowResults() { return showResults; }
        public void setShowResults(boolean showResults) { this.showResults = showResults; }
        public boolean isShowInSquare() { return showInSquare; }
        public void setShowInSquare(boolean showInSquare) { this.showInSquare = showInSquare; }
        // Phase 3 S-A：音效开关（SoundManager per-player 门读侧走 getProfileSettingsReadOnly）
        public boolean isSoundsEnabled() { return soundsEnabled; }
        public void setSoundsEnabled(boolean soundsEnabled) { this.soundsEnabled = soundsEnabled; }
        // R1/R4：提醒总开关（发送侧读侧统一走 getProfileSettingsReadOnly，不建缓存条目）
        public boolean isRemindersEnabled() { return remindersEnabled; }
        public void setRemindersEnabled(boolean remindersEnabled) { this.remindersEnabled = remindersEnabled; }

        /**
         * L22：缓存未知（离线玩家 / reload 清缓存后尚未重新载入）时的「隐私最严」回落。
         *
         * <p><b>为什么不能再用 {@code new ProfileSettings()} 兜底</b>：该构造函数给出的是
         * 「新玩家默认值」（showResults / showInSquare 均为 true）。离线玩家的设置根本不在
         * {@code profileSettingsCache} 里（quit 时 {@code unloadProfileSettings} 会删键），
         * 于是「离线」被读成「公开」—— 玩家关掉的隐身/结果开关在榜单头像点击、广场渲染、
         * PAPI 占位符三处同时失效，直接违反 R-38 / R4-M2 的四层隐私模型。缓存 miss 的
         * 唯一诚实语义是「不知道」，而不知道就不能假设公开。
         *
         * <p><b>为什么隐私位一律收紧、偏好位却保持默认</b>：
         * <ul>
         *   <li>showAnswers / showResults / showInSquare 关的是「他人能不能看到我」，
         *       错判为公开 = 不可撤销的信息泄露，故 miss 一律按最严（false）处理；</li>
         *   <li>soundsEnabled / remindersEnabled 是「我要不要被提醒/放音效」的个人偏好，
         *       不泄露任何信息。miss 时若按最严（false）处理，热重载清空 profile 缓存后
         *       全体在线玩家会静默失去提醒与音效（见 {@code HotReloadManager.reloadAll}
         *       先 saveProfileSettings 再 clearProfileCache，并未重新载入）——那是功能
         *       故障，不是隐私收益。故保持 fail-open（true），与 SoundManager /
         *       ReviewScheduler 既有口径一致。</li>
         * </ul>
         *
         * <p>每次调用返回<b>新实例</b>：调用方改它不会污染缓存，也不会有跨调用方的共享
         * 可变状态（与 {@link #getProfileSettingsReadOnly(UUID)} 的「调用方私有」契约一致）。
         */
        public static ProfileSettings unresolvedFallback() {
            ProfileSettings settings = new ProfileSettings();
            settings.showResults = false;
            settings.showInSquare = false;
            // showAnswers 构造期默认已是 false（D2 隐私优先），这里显式重申，防未来改默认值。
            settings.showAnswers = false;
            return settings;
        }
    }

    public ProfileSettings getProfileSettings(UUID playerId) {
        return profileSettingsCache.computeIfAbsent(playerId, k -> new ProfileSettings());
    }

    /**
     * L-05 只读版：展示路径（ProfileGUI / EnglishSquareGUI / Leaderboard 查榜 /
     * PAPI 占位符）用此方法读隐私开关。
     * 绝不写入 {@code profileSettingsCache}，避免只读展示在缓存里建条目、污染
     * {@link #getActivePlayerIds()}。返回的实例是调用方私有的，改它不会影响缓存；
     * 写路径请走 {@link #getProfileSettings(UUID)}。
     *
     * <p><b>L22（隐私优先）：缓存 miss 不再回落到「新玩家默认值」。</b>
     * 旧实现 miss 时返回 {@code new ProfileSettings()}（showResults / showInSquare
     * 均为 true）。但 {@code profileSettingsCache} 只覆盖<b>在线</b>玩家 ——
     * {@code PlayerJoinListener:29} 进服预热、{@code :124} 退出时
     * {@code unloadProfileSettings} 删键。于是「离线」被静默读成「公开」：玩家关掉的
     * 隐身/结果开关，在榜单头像点击（{@code SocialListener:718}）、广场渲染
     * （{@code EnglishSquareGUI:446}）、PAPI 占位符、动态流点击四处同时失效，
     * 直接违反 R-38 / R4-M2 的四层隐私模型。缓存 miss 的诚实语义是「不知道」，
     * 而「不知道」不能当成「公开」。
     *
     * <p><b>为什么返回最严副本而不是 null</b>：{{@code null}} 会让全仓 10+ 个直读调用点
     * （{@code .isShowInSquare()} / {@code .isSoundsEnabled()} / {@code .isRemindersEnabled()}）
     * 立即 NPE，其中若干调用点在本次改动范围之外的文件里；而「失败即最严」的对象
     * 让所有调用点<b>无需改动</b>就自动 fail-closed，新增调用点也天然安全。
     * 需要区分「未知」与「明确关闭」的调用方（如未来要做「加载中」文案）应改用
     * {@link #getCachedProfileSettings(UUID)} 判 null。
     *
     * <p>隐私位（showAnswers / showResults / showInSquare）miss → false；
     * 个人偏好位（soundsEnabled / remindersEnabled）miss 保持 true（fail-open）——
     * 详见 {@link ProfileSettings#unresolvedFallback()} 的理由说明。
     *
     * <p><b>本人路径不受影响</b>：本人主页（{@code isOwn}）的 {@code hideResults}
     * 在 {@code ProfileGUI} 里就已按 {@code !isOwn} 短路，这里返回的最严副本只影响
     * 年龄展示（miss 时 age=0 → 「未设置」，与 L22 之前的展示完全一致，无回归）；
     * 设置页走写路径 {@link #getProfileSettings(UUID)}，不受本方法影响。
     *
     * @param playerId 目标玩家（非 null；调用方全部传真实 UUID）
     * @return 缓存中的真实设置；缓存 miss 时为「隐私最严」的新副本（调用方私有）
     */
    public ProfileSettings getProfileSettingsReadOnly(UUID playerId) {
        ProfileSettings cached = profileSettingsCache.get(playerId);
        return cached != null ? cached : ProfileSettings.unresolvedFallback();
    }

    /**
     * L22：只读窥视 —— 缓存命中返回真实设置，miss 返回 {@code null}（语义 = 「未知」）。
     *
     * <p>与 {@link #getProfileSettingsReadOnly(UUID)} 的区别只在 miss 语义：前者把
     * 「未知」折叠成「最严」，本方法保留「未知」这一信息，供需要区分三态
     * （公开 / 明确关闭 / 尚未载入）的调用方使用（例如未来给主页展示
     * 「隐私设置加载中」占位）。<b>当前生产代码零调用点</b>（{@code ProfileGUI} 的
     * 异步回填读的是 {@link #getProfileSettingsReadOnly(UUID)} 的最严副本，不再区分三态）；
     * 仅测试使用，保留为三态 API，供未来需要「未知」语义的展示路径复用。
     *
     * <p>同样<b>绝不写缓存</b>；返回的是缓存里的真实实例（只读契约，调用方不得改）。
     *
     * @param playerId 目标玩家
     * @return 缓存中的真实设置，或 {@code null} 表示尚未载入
     */
    public ProfileSettings getCachedProfileSettings(UUID playerId) {
        return profileSettingsCache.get(playerId);
    }

    public void saveProfileSettings(UUID playerId) {
        ProfileSettings settings = profileSettingsCache.get(playerId);
        if (settings == null) return;

        String tablePrefix = databaseManager.getTablePrefix();
        String sql = databaseManager.isSQLite()
                ? "INSERT OR REPLACE INTO " + tablePrefix + "player_profiles (uuid, age, show_answers, show_results, show_in_square, sounds_enabled, reminders_enabled) VALUES (?, ?, ?, ?, ?, ?, ?)"
                : "INSERT INTO " + tablePrefix + "player_profiles (uuid, age, show_answers, show_results, show_in_square, sounds_enabled, reminders_enabled) VALUES (?, ?, ?, ?, ?, ?, ?) ON DUPLICATE KEY UPDATE age=VALUES(age), show_answers=VALUES(show_answers), show_results=VALUES(show_results), show_in_square=VALUES(show_in_square), sounds_enabled=VALUES(sounds_enabled), reminders_enabled=VALUES(reminders_enabled)";

        synchronized (databaseManager.getConnectionLock()) {
        // C-P1-1（红队 C）：{@code getConnection()} 原先在 try 之外。它在重连失败时抛的是
        // {@code RuntimeException}，不是 {@code SQLException} —— 于是那一次异常会直接冒出
        // 本方法，把调用方（unloadProfileSettings → quit / reloadAll）的后续步骤整段截断。
        // 现在把取连接也纳入 try，并把 catch 扩到 Exception：写失败只是丢一次落盘，
        // 绝不该让调用方的生命周期流程中途失效。
        try {
        Connection conn = databaseManager.getConnection();
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, playerId.toString());
            stmt.setInt(2, settings.getAge());
            stmt.setBoolean(3, settings.isShowAnswers());
            stmt.setBoolean(4, settings.isShowResults());
            stmt.setBoolean(5, settings.isShowInSquare());
            stmt.setBoolean(6, settings.isSoundsEnabled());
            stmt.setBoolean(7, settings.isRemindersEnabled()); // R1/R4：提醒总开关
            stmt.executeUpdate();
            profileSaveFailed.remove(playerId); // CT-01：本次写成功，清掉历史失败标记
        }
        } catch (Exception e) {
            plugin.getLogger().log(Level.WARNING, "Failed to save profile settings: " + playerId, e);
            // CT-01：把失败暴露给 hasPendingWrites。
            profileSaveFailed.add(playerId);
        }
        }
    }

    /**
     * 载入（或刷新）该玩家的隐私设置缓存。
     *
     * <p><b>永不抛</b>：DB 故障只记 WARNING 并返回 {@code false}（C-P1-1）。调用方
     * （join 预热 / quit 前落盘 / 热重载重建）都不该因为一次 DB 抖动而中断自身流程。
     *
     * @return true = 读到（或确认无行后建了默认条目）；false = 读失败，缓存<b>未</b>写入
     *         （读侧因此走 fail-closed，表现为「隐私最严」）
     */
    public boolean loadProfileSettings(UUID playerId) {
        String tablePrefix = databaseManager.getTablePrefix();
        String sql = "SELECT age, show_answers, show_results, show_in_square, sounds_enabled, reminders_enabled FROM " + tablePrefix + "player_profiles WHERE uuid = ?";

        synchronized (databaseManager.getConnectionLock()) {
        // C-P1-1（红队 C）：取连接必须在 try 内。{@code DatabaseManager.getConnection()}
        // 在重连失败时抛的是 {@code RuntimeException("Failed to get database connection")}，
        // **不**是 {@code SQLException} —— 留在 try 外面时，一次 DB 故障冒泡出本方法，
        // 沿 clearProfileCache（逐玩家循环）→ HotReloadManager.reloadAll（AdminCommand:65
        // 无 try）一路截断：reloadAll 后半段（成就缓存 / 音效缓存 / 统计服务重启）全被跳过。
        // 因此这里把 catch 扩到 Exception：读失败只记一条 WARNING，方法正常返回。
        try {
        Connection conn = databaseManager.getConnection();
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, playerId.toString());
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    ProfileSettings settings = new ProfileSettings();
                    settings.setAge(rs.getInt("age"));
                    settings.setShowAnswers(rs.getBoolean("show_answers"));
                    settings.setShowResults(rs.getBoolean("show_results"));
                    settings.setShowInSquare(rs.getBoolean("show_in_square"));
                    settings.setSoundsEnabled(rs.getBoolean("sounds_enabled")); // Phase 3 S-A
                    settings.setRemindersEnabled(rs.getBoolean("reminders_enabled")); // R1/R4：提醒总开关
                    profileSettingsCache.put(playerId, settings);
                } else {
                    profileSettingsCache.putIfAbsent(playerId, new ProfileSettings());
                }
            }
        }
        return true;
        } catch (Exception e) {
            plugin.getLogger().log(Level.WARNING, "Failed to load profile settings: " + playerId, e);
            // P1-2（红队验收）：这里<b>刻意不 put 任何东西</b>。
            // 读库失败 = 「不知道」，不是「新玩家」。旧实现在此 putIfAbsent 一份
            // new ProfileSettings()（showResults/showInSquare=true），等于把「不知道」
            // 写成「公开」并长期缓存：
            //   ① 该玩家整个在线期间，EnglishSquareGUI / SocialListener 三处 /
            //      LLEPapiExpansion 全部读成「公开」，即使 DB 里 show_in_square=0；
            //   ② MiscGUIListener 设置页读同一份缓存再 saveProfileSettings（整对象
            //      UPSERT），玩家随手点一个开关就把 show_in_square=true 永久写回 DB ——
            //      隐私设置不可撤销地丢失。
            // 留空后读侧自动走 getProfileSettingsReadOnly → unresolvedFallback()
            // （隐私位全部 false，fail-closed），每次调用重新尝试读库。
            // 注意：上面 else 分支的 putIfAbsent 不要动 —— 那是「DB 里确实没有该玩家的行」，
            // 代表新玩家，默认公开是正确语义。
            return false;
        }
        }
    }

    public void unloadProfileSettings(UUID playerId) {
        saveProfileSettings(playerId);
        profileSettingsCache.remove(playerId);
    }

    /**
     * P1-3（红队验收）：<b>展示侧</b>的持久读取 —— 缓存 miss 时同步查库补一次，不写缓存。
     *
     * <p><b>为什么需要它</b>：{@link #getProfileSettingsReadOnly(UUID)} 的 miss 语义是
     * 「隐私最严」（fail-closed），这对「不知道对方是否隐身」是正确的，但对
     * {@code LLEPapiExpansion} 是明显回归：PAPI 的 {@code isSelfView} 只在目标<b>在线</b>
     * 时为 true，目标离线 → 永远按「非本人」处理 → miss 的 fail-closed 让
     * {@code %lle_score%} / {@code %lle_words%} / {@code %lle_rank%} / {@code %lle_streak%}
     * 全部返回「已隐藏」。班级服的榜单全息字、计分板、别的插件 {@code /papi parse}
     * 只要玩家不在线就整块变「已隐藏」；而这些玩家本就是从
     * {@code COALESCE(show_in_square,1)<>0} 的 SQL 里筛出来的 —— SQL 已确认公开，
     * 占位符却反口。
     *
     * <p><b>与只读版的区别</b>：
     * <ul>
     *   <li>缓存命中 → 直接返回缓存实例（在线玩家 join 时已预热，零 IO，与只读版一致）；</li>
     *   <li>缓存 miss → <b>同步查一行</b> {@code player_profiles}，查到就按真实值返回；</li>
     *   <li>查不到行 → 该玩家确实没有隐私设置（新玩家），返回默认值（公开），语义正确；</li>
     *   <li>查询失败 → {@link ProfileSettings#unresolvedFallback()}（fail-closed）。</li>
     * </ul>
     *
     * <p><b>绝不写 {@code profileSettingsCache}</b>：本方法服务的是展示路径
     * （PAPI 可被任意线程/任意插件高频调用，含离线目标），写缓存会重新引入
     * L-05/P1-1 那类「展示读把条目灌进 getActivePlayerIds() 候选集」的污染。
     * 返回实例是调用方私有的：命中缓存时返回缓存实例（只读契约，调用方不得改）。
     *
     * <p><b>线程契约</b>：同步阻塞在调用线程，DB 读取经
     * {@link DatabaseManager#withConnection} 走 {@code connectionLock}（与
     * {@code getPlayerStats} / {@code getCoinsEarnedCents} 同级成本）。PAPI 的 30s 值缓存
     * 使这里每 (玩家, 占位符, 视角) 最多每 30s 触发一次。
     *
     * @param playerId 目标玩家（非 null）
     * @return 真实设置；未知/失败时为隐私最严副本（调用方私有）
     */
    public ProfileSettings loadProfileSettingsForDisplay(UUID playerId) {
        ProfileSettings cached = profileSettingsCache.get(playerId);
        if (cached != null) {
            return cached;
        }
        if (databaseManager == null || playerId == null) {
            // 数据层尚未就绪（初始化前/未注入）：诚实语义是「不知道」→ 最严。
            return ProfileSettings.unresolvedFallback();
        }

        String sql = "SELECT age, show_answers, show_results, show_in_square, sounds_enabled, reminders_enabled FROM "
                + databaseManager.getTablePrefix() + "player_profiles WHERE uuid = ?";
        ProfileSettings loaded;
        try {
            // 显式类型见证：lambda 是隐式类型的块体，避免返回类型推断歧义。
            loaded = databaseManager.<ProfileSettings>withConnection(conn -> {
                try (PreparedStatement stmt = conn.prepareStatement(sql)) {
                    stmt.setString(1, playerId.toString());
                    try (ResultSet rs = stmt.executeQuery()) {
                        if (!rs.next()) {
                            // 无行 = 新玩家，默认值（公开）是正确语义，与 loadProfileSettings 的
                            // else 分支同口径。返回非 null 以区别于「查询失败」。
                            return new ProfileSettings();
                        }
                        ProfileSettings settings = new ProfileSettings();
                        settings.setAge(rs.getInt("age"));
                        settings.setShowAnswers(rs.getBoolean("show_answers"));
                        settings.setShowResults(rs.getBoolean("show_results"));
                        settings.setShowInSquare(rs.getBoolean("show_in_square"));
                        settings.setSoundsEnabled(rs.getBoolean("sounds_enabled"));
                        settings.setRemindersEnabled(rs.getBoolean("reminders_enabled"));
                        return settings;
                    }
                }
            }, null);
        } catch (RuntimeException e) {
            // 连接自愈失败等「数据库整体不可用」：withConnection 只兜 SQLException，
            // 这里再兜一层 —— 占位符解析绝不能因为一行隐私设置把整块计分板打崩。
            // 隐私口径同失败分支：最严。
            return ProfileSettings.unresolvedFallback();
        }

        // 查询失败（withConnection 已记 WARNING 并回 null）→ 隐私最严，绝不假设公开。
        return loaded != null ? loaded : ProfileSettings.unresolvedFallback();
    }

    /**
     * R-39 写侧钳制 + **只写 age 列**的持久化。
     *
     * <p><b>为什么不能再用 {@link #getProfileSettings(UUID)}（R5-DC-01 二次修复）</b>：
     * 那个方法是 {@code computeIfAbsent}。第三方插件调 {@code LetsLearnEnglishAPI
     * .setPlayerAge} 传一个<b>离线</b> UUID 时，缓存里会凭空多出一条「新玩家默认值」条目
     * （{@code showAnswers=false / showResults=true / showInSquare=true}，
     * 见 {@link ProfileSettings} 字段初值）。该 UUID 随即进入
     * {@link #getActivePlayerIds()}（候选集 = 缓存键 ∪ 在线），而 quit / reload / 关服
     * 的补差集落盘会对它调 {@link #saveProfileSettings} —— 那是 <b>7 列整对象 UPSERT</b>。
     * 净效果：一个已经把 {@code show_in_square} 关成 0 的玩家，被一次 {@code setAge}
     * <b>永久翻回公开</b>（连带 {@code show_results}）。丢年龄是原缺陷，泄隐私是新缺陷，
     * 后者更严重。
     *
     * <p><b>修法</b>（三条同时成立才叫修好）：
     * <ol>
     *   <li>缓存<b>命中</b>时就地改 {@code age}，并走窄列 {@link #saveAge} 落盘 ——
     *       这条路径的其余 6 列本来就在缓存里，与真值一致，不需要（也不该）重写；</li>
     *   <li>缓存<b>未命中</b>时<b>不建缓存条目</b>（这正是不产生隐私翻转的结构性原因：
     *       UUID 不进 {@link #getActivePlayerIds()} 候选集，两段补差集落盘对它空转），
     *       直接窄列落盘年龄；</li>
     *   <li>窄列落盘用「<b>列级</b> UPSERT」而非 {@code INSERT OR REPLACE} ——
     *       后者是先 DELETE 再 INSERT，会把未提供的列重置成表默认值，等于同一个隐私翻转
     *       换了个入口。</li>
     * </ol>
     *
     * <p><b>不改 {@link #saveProfileSettings} 的 7 列整对象语义</b>：{@code MiscGUIListener}
     * 设置页那条路径依赖「读一份完整设置 → 改一列 → 整对象写回」，收窄它会漏写其余列。
     * 本方法只是新增一条窄路径，不动旧路径。
     *
     * @param playerId 目标玩家（含离线 UUID；非 null 由调用方保证）
     * @param age      原始年龄，超出 {@code 0~MAX_VALID_AGE} 会被钳制并记 WARNING
     */
    public void setAge(UUID playerId, int age) {
        // 第三方 API（LetsLearnEnglishAPI.setPlayerAge）完全可能传 null。必须在任何
        // ConcurrentHashMap 访问之前挡住：`profileSettingsCache.get(null)` 抛 NPE，
        // 而它在旧实现里表现为一次「读设置就炸」的莫名其妙失败。
        if (playerId == null) {
            plugin.getLogger().warning("setAge called with null playerId; age "
                    + age + " discarded.");
            return;
        }
        int clamped = age;
        if (clamped < 0) {
            clamped = 0;
        } else if (clamped > ProfileSettings.MAX_VALID_AGE) {
            clamped = ProfileSettings.MAX_VALID_AGE;
        }
        if (clamped != age) {
            plugin.getLogger().warning("clamped invalid age " + age
                    + " to " + clamped + " for " + playerId);
        }
        // 只窥视，绝不 computeIfAbsent：未命中时"不存在"本身就是要保住的信息
        // （否则该 UUID 会被 getActivePlayerIds() 当成广场候选）。
        ProfileSettings cached = profileSettingsCache.get(playerId);
        if (cached != null) {
            cached.setAge(clamped);
        }
        saveAge(playerId, clamped);
    }

    /**
     * 窄列写：<b>只</b>写 {@code player_profiles.age}，其余 6 列一概不碰。
     *
     * <p>SQL 契约（两条都必须是"列级 UPSERT"，不能退化成整行覆盖）：
     * <ul>
     *   <li>SQLite：{@code ON CONFLICT(uuid) DO UPDATE SET age = excluded.age}。
     *       要求 SQLite ≥ 3.24（UPSERT 语法）。本项目运行期由 Paper 自带 sqlite-jdbc
     *       （3.45.x 级），测试侧 {@code org.xerial:sqlite-jdbc:3.45.1.0}，均满足；
     *       同仓 {@link #persistLongestStreak} 已在用同一语法，说明该基线是可依赖的。</li>
     *   <li>MySQL：{@code ON DUPLICATE KEY UPDATE age = VALUES(age)}。</li>
     * </ul>
     * 行不存在时按 schema 默认值插入其余列（{@code show_answers=0 / show_results=1 /
     * show_in_square=1}）—— 这正是"新玩家"的正确语义，与
     * {@link #loadProfileSettings} 的 {@code else} 分支同口径。
     *
     * <p><b>失败口径与 {@link #saveProfileSettings} 一致</b>（C-P1-1）：取连接与执行
     * 全在 try 内、catch 到 {@code Exception}，失败只记 WARNING 并登记
     * {@code profileSaveFailed}（让 {@link #hasPendingWrites} 能看见），<b>绝不抛</b> ——
     * 一次第三方 API 调用不该让调用方的生命周期流程中断。
     *
     * <p><b>为什么失败也要登记 profileSaveFailed</b>：否则 reload 的 flush 会误报
     * "全部落盘成功"，而年龄其实没写进库。
     */
    public void saveAge(UUID playerId, int age) {
        // 第三方 API 完全可能传 null。这里显式挡住而不是让它在 try 里炸：
        // catch 块会往 profileSaveFailed（ConcurrentHashMap.newKeySet）里 add(playerId)，
        // 而那个集合不接受 null 键 —— 于是原始 NPE 被"吞掉又重抛"，失败点从一眼可见的
        // 「参数非法」变成捉摸不透的「集合不接受 null」。警告比栈更深一层更好用。
        if (playerId == null) {
            plugin.getLogger().warning("setAge called with null playerId; age " + age
                    + " discarded.");
            return;
        }
        String tablePrefix = databaseManager.getTablePrefix();
        String sql = databaseManager.isSQLite()
                ? "INSERT INTO " + tablePrefix + "player_profiles (uuid, age) VALUES (?, ?)"
                        + " ON CONFLICT(uuid) DO UPDATE SET age = excluded.age"
                : "INSERT INTO " + tablePrefix + "player_profiles (uuid, age) VALUES (?, ?)"
                        + " ON DUPLICATE KEY UPDATE age = VALUES(age)";

        synchronized (databaseManager.getConnectionLock()) {
        // 取连接也在 try 内：DatabaseManager.getConnection() 重连失败抛的是
        // RuntimeException（不是 SQLException），留在 try 外会冒泡到调用方。
        try {
        Connection conn = databaseManager.getConnection();
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, playerId.toString());
            stmt.setInt(2, age);
            stmt.executeUpdate();
            profileSaveFailed.remove(playerId); // 本次写成功，清掉历史失败标记
        }
        } catch (Exception e) {
            plugin.getLogger().log(Level.WARNING, "Failed to save age: " + playerId, e);
            profileSaveFailed.add(playerId); // 让 hasPendingWrites 看见这次失败
        }
        }
    }

    /**
     * L-05：候选集 = profileSettingsCache 键 ∪ 当前在线玩家。
     * 原先只取 profile 缓存键：受只读展示的 computeIfAbsent 建条目污染、
     * 且档案未加载的在线玩家（刚上线/异常路径）会被广场漏掉。
     * 展示路径已改走 {@link #getProfileSettingsReadOnly}，本方法不再被写副作用污染。
     * quit 清理语义不变（unloadProfileSettings 照常删缓存键）。
     */
    public List<UUID> getActivePlayerIds() {
        java.util.LinkedHashSet<UUID> ids = new java.util.LinkedHashSet<>(profileSettingsCache.keySet());
        try {
            for (org.bukkit.entity.Player online : plugin.getServer().getOnlinePlayers()) {
                ids.add(online.getUniqueId());
            }
        } catch (Exception e) {
            // 异步可达路径（如启动期 Leaderboard 预热）拿不到在线列表时，
            // 回落到 profile 缓存键，保证永不抛异常。
        }
        return new ArrayList<>(ids);
    }

    /**
     * 读取玩家名（展示用）。
     *
     * <p>F1-21 防御：优先读 join 时缓存的名（{@link #cachePlayerName}，H10）——
     * 缓存命中完全不触 Bukkit API。缓存未命中（离线玩家 / reload 后未重登 /
     * 未来的异步调用窗）时，仅主线程回落名册查询（{@code getOfflinePlayer}
     * 为阻塞式查询，异步调用不安全）；非主线程直接回落 uuid 字符串。
     *
     * <p>已核实既有四个消费点（ProfileGUI / EnglishSquareGUI / Leaderboard /
     * SocialListener）当前全在主线程——主线程行为与旧实现一致（离线玩家名
     * 仍走名册解析，不因缓存只覆盖在线而降级）；{@code isPrimaryThread}
     * 守卫是未来异步调用的防线（届时安全回落 uuid）。
     */
    public String getPlayerName(UUID playerId) {
        String cached = playerNameCache.get(playerId);
        if (cached != null) {
            return cached;
        }
        if (org.bukkit.Bukkit.isPrimaryThread()) {
            org.bukkit.OfflinePlayer offlinePlayer = plugin.getServer().getOfflinePlayer(playerId);
            if (offlinePlayer != null && offlinePlayer.getName() != null) {
                return offlinePlayer.getName();
            }
        }
        return playerId.toString();
    }

    /**
     * H10：缓存玩家名（供 savePlayerData 落盘 player_name 列）。
     * 由 PlayerJoinListener 在主线程写入；列宽 VARCHAR(32)，超长截断。
     */
    public void cachePlayerName(UUID playerId, String name) {
        if (playerId == null || name == null || name.isEmpty()) {
            return;
        }
        String trimmed = name.length() > 32 ? name.substring(0, 32) : name;
        playerNameCache.put(playerId, trimmed);
        // R7-A markDirty 点 4/7：player_data.player_name 列。
        markDirty(playerId);
    }

    /**
     * M9：将会话连击峰值落盘到 longest_streak（只增不减）。
     *
     * <p>R7-B ①：原实现「INSERT 保行 + 条件 UPDATE 取 max」两条 SQL 合并为单条 UPSERT
     * （答对路径每次连击结算省 1 次同步往返）。语义逐条对齐：</p>
     * <ul>
     *   <li>行不存在 → 插入 {@code longest_streak = streak}（原 INSERT OR IGNORE 分支）；</li>
     *   <li>行存在 → {@code longest_streak = max(旧值, 新值)}，只增不减；</li>
     *   <li>{@code longest_streak} 为 NULL 时按 0 参与比较（原 UPDATE 的
     *       {@code longest_streak IS NULL OR longest_streak < ?} 分支）。</li>
     * </ul>
     *
     * <p><strong>NULL 语义</strong>：SQLite 标量 {@code MAX(a, b)} 与 MySQL {@code GREATEST(a, b)}
     * 都是"任一参数为 NULL 则返回 NULL"，故两侧都必须用 {@code COALESCE(..., 0)} 包住旧值
     * （MySQL 尤其致命：不包的话 {@code longest_streak} 为 NULL 时整列会被写成 NULL）。</p>
     *
     * <p><strong>不冲突核实</strong>：{@code savePlayerData} 的 player_data UPSERT
     * （{@link #buildPlayerDataUpsertSql}）列清单只有
     * uuid / player_name / total_words_learned / total_sessions / total_score / updated_at，
     * <strong>不含 longest_streak</strong>；{@code DatabaseManager.adjustCoins} 只写
     * total_coins_* 两列。故本方法与该两条写路径互不覆盖，可独立合并。</p>
     *
     * <p>唯一可观察差异：{@code updated_at} 现在无论是否刷新最大值都会更新（原实现只在
     * "确实变大"时更新）。player_data.updated_at 全仓无任何读取点（仅 social_feed 有自己的
     * updated_at 排序列），故无影响。</p>
     *
     * <p>调用方（AchievementManager.checkStreakAchievement）跑在主线程，单条 SQL 很快，
     * 直接同步执行即可。</p>
     */
    public void persistLongestStreak(UUID playerId, int streak) {
        if (streak <= 0) {
            return;
        }
        String tablePrefix = databaseManager.getTablePrefix();
        String sql;
        if (databaseManager.isSQLite()) {
            sql = "INSERT INTO " + tablePrefix
                    + "player_data (uuid, longest_streak, updated_at) VALUES (?, ?, ?) "
                    + "ON CONFLICT(uuid) DO UPDATE SET "
                    + "longest_streak = MAX(COALESCE(longest_streak, 0), excluded.longest_streak), "
                    + "updated_at = excluded.updated_at";
        } else {
            sql = "INSERT INTO " + tablePrefix
                    + "player_data (uuid, longest_streak, updated_at) VALUES (?, ?, ?) "
                    + "ON DUPLICATE KEY UPDATE "
                    + "longest_streak = GREATEST(COALESCE(longest_streak, 0), VALUES(longest_streak)), "
                    + "updated_at = VALUES(updated_at)";
        }

        synchronized (databaseManager.getConnectionLock()) {
            // K：此处 getConnection() 已写在 try-with-resources 的资源初始化位置 ——
            // 资源初始化抛出的异常<b>会</b>被本语句的 catch 接住（JLS 14.20.3.1），
            // 所以"位置"本身没问题；真正的问题是 catch 只声明了 SQLException，而
            // DatabaseManager.getConnection() 重连失败抛的是 RuntimeException —— 接不住。
            // 因此只把 catch 扩到 Exception，不动结构（内联形式本身是受保护的）。
            // 方法 void：streak 落盘失败只丢这一次最大值更新，不向上抛。
            try (PreparedStatement stmt = databaseManager.getConnection().prepareStatement(sql)) {
                stmt.setString(1, playerId.toString());
                stmt.setInt(2, streak);
                stmt.setLong(3, System.currentTimeMillis());
                stmt.executeUpdate();
            } catch (Exception e) {
                plugin.getLogger().log(Level.WARNING, "Failed to persist longest_streak: " + playerId, e);
            }
        }
    }

    /**
     * 清空隐私设置缓存，并立刻为在线玩家重建。
     *
     * <p><b>L22 联动</b>：{@link #getProfileSettingsReadOnly(UUID)} 在缓存 miss 时已改为
     * 返回「隐私最严」副本（不再假设公开）。若本方法只 clear 不重建，那么唯一调用点
     * {@code HotReloadManager.reloadAll} 执行后，<b>全体在线玩家</b>会一直处于「设置未知」
     * 状态直到重新进服 —— 表现是动态流事件静默不再产生、广场/榜单点击自己以外的人
     * 全部进隐身页、自己的年龄显示回落到「未设置」。那是本方法造成的功能故障，不是
     * 隐私收益。
     *
     * <p>因此这里在 clear 之后对当前在线玩家逐个 {@link #loadProfileSettings(UUID)}：
     * 与进服预热同一条读路径（主线程、同步；{@code reloadAll} 本就在主线程，且
     * {@code flushOnlinePlayerData} 刚对同一批玩家做过同步落盘，成本同级）。
     * 重建失败（非主线程 / 服务端已关闭）时静默跳过 —— 与
     * {@link #getActivePlayerIds()} 的兜底口径一致，最坏退化为「最严」而非崩溃。
     *
     * <p><b>顺序纪律：先取快照、再清、再重建。</b>旧写法「先 clear 再枚举在线玩家」在
     * 枚举阶段抛异常时（非主线程 / 服务端关闭中）会留下一个<b>空缓存</b>，全体玩家降级为
     * 「最严」——隐私上是安全方向，功能上是故障（对着自己的主页也看不到年龄、动态流静默）。
     * 现在改为：先枚举出一份 UUID 快照，枚举失败就<b>原样保留旧缓存</b>（不清），
     * 只有枚举成功才执行 clear + 重建。宁可保留一份可能过期的设置，也不制造一次全量降级。
     */
    public void clearProfileCache() {
        java.util.List<UUID> onlineIds = new java.util.ArrayList<>();
        try {
            for (org.bukkit.entity.Player online : plugin.getServer().getOnlinePlayers()) {
                onlineIds.add(online.getUniqueId());
            }
        } catch (Exception e) {
            // 枚举不到在线玩家（非主线程 / 服务端关闭中）：不动缓存，保持现状。
            // 清空只会让所有人降级为「最严」，那是有代价的假修复。
            return;
        }
        profileSettingsCache.clear();
        // C-P1-2（红队 C）：逐玩家兜底。重建循环原来没有任何 try —— 只要有一个玩家
        // 的重建抛出非 SQL 异常（典型：DB 重连失败时的 RuntimeException，或 shutdown 中的
        // IllegalStateException），它就会穿透本方法，把 reloadAll 的后续步骤整段跳过。
        // 这里用 Throwable 与 onDisable 同姿态：单个玩家失败只影响他自己（读侧走
        // fail-closed，表现为「隐身」而非崩溃），其余玩家与 reload 的其余阶段照常执行。
        int failed = 0;
        for (UUID id : onlineIds) {
            try {
                // C-P1-2：loadProfileSettings 自身已改为「永不抛、失败返回 false」。
                // 这里仍保留 try/Throwable 作为<b>纵深</b>：将来若有人在该方法里加了一段
                // 不经过它内部 catch 的代码（或换成别的实现），逐个玩家的兜底仍在。
                if (!loadProfileSettings(id)) {
                    failed++;
                }
            } catch (Throwable t) {
                failed++;
                java.util.logging.Logger logger = plugin.getLogger();
                if (logger != null) {
                    logger.log(Level.WARNING, "Failed to reload profile settings for " + id, t);
                }
            }
        }
        if (failed > 0) {
            java.util.logging.Logger logger = plugin.getLogger();
            if (logger != null) {
                logger.warning("Profile settings reload: " + failed + "/" + onlineIds.size()
                        + " player(s) failed; they will render as private until next join.");
            }
        }
    }

    /**
     * Get the top N players ranked by total_score from the player_data table.
    /**
     * slice-09-F-09-03/04/05（round1 遗留 MEDIUM，round10 裁决实施）：
     * **权威**的玩家名次查询，直接从 DB 算，与广场榜同一套 WHERE。
     *
     * <p><b>为什么需要它</b>：原来有两个「名次」真相源，口径不同——
     * <ul>
     *   <li>{@code Leaderboard.getPlayerRank} 读内存 {@code scores}（启动快照 1000 行 +
     *       本服增量，5 分钟刷一次），WHERE 里<b>只有隐身门</b>；</li>
     *   <li>广场 {@link #getActiveSquareEntries} 走**实时 SQL**，WHERE 里除了隐身门
     *       还有 {@code EXISTS(... word_progress ... correct+incorrect > 0)} 的**答题门**。</li>
     * </ul>
     * 于是「刚进服、还没答过题」的玩家在内存榜上有一个名次（`%lle_rank%` 读它），
     * 在广场榜上却**不在**——同一个玩家两个结果。
     *
     * <p><b>本方法怎么算</b>：不取全表、不排序，只算「比我高的人数 + 1」。WHERE 与
     * 广场侧**逐字相同**（含答题门），tie-break 也与广场/O RDER BY 一致
     * （{@code total_score DESC, uuid ASC}）：
     * <pre>
     *   1 + COUNT(*) WHERE (门条件) AND (score &gt; mine OR (score = mine AND uuid &lt; mine))
     * </pre>
     * 该式与「按 score DESC, uuid ASC 排序后取下标 + 1」**数学等价**，但只扫一遍、不排序。
     *
     * <p><b>成本</b>：本方法只在 {@code LLEPapiExpansion} 的 {@code %lle_rank%} 分支被调用
     * （全仓唯一调用点），而该分支上一行已经在同步查库取 stats；PAPI 侧另有 30s 值缓存
     * 吸收并发。因此**不引入新的 IO 压力**。
     *
     * <p>R-47 之后上述成本论证只适用于「非 PAPI 调用方」：{@code %lle_rank%} 已改为
     * <b>异步补读</b>（见 {@code LLEPapiExpansion.getRankCached}），它调的是三态版
     * {@link #getAuthoritativeRankWithStatus(UUID)} 且只从异步线程发起。本方法保留原签名与
     * 原语义（{@code -1} = 不在榜上，也是读失败时的退化值），并委托给三态版实现 ——
     * 两条路径的 SQL 与门条件只有一份。
     *
     * @return 1-based 名次；玩家不在榜上（未答题 / 隐身 / 无行）返回 {@code -1}
     */
    public int getAuthoritativeRank(UUID playerId) {
        return getAuthoritativeRankWithStatus(playerId).rank();
    }

    /**
     * R-47：{@link #getAuthoritativeRank(UUID)} 的<b>三态</b>版 —— 「读失败」不再与
     * 「确实不在榜上」同形（照 {@link RankedPlayersLoad} / {@code CoinsCentsRead} 范式）。
     *
     * <h2>为什么必须三态</h2>
     * 两态版把两种完全不同的结论折成同一个 {@code -1}：
     * <ul>
     *   <li><b>已确认不在榜上</b>（查过，没答题 / 隐身 / 无行）—— 这是一个<b>结论</b>，
     *       展示层应当输出「未上榜」；</li>
     *   <li><b>读失败</b>（SQLException / 连接不可用）—— 这是<b>还不知道</b>，
     *       展示层输出「未上榜」就是一条编造的结论：玩家会以为自己的名次掉了，
     *       而真相是这次查询根本没成功。</li>
     * </ul>
     * {@code %lle_rank%} 改成异步补读后，第一次失败会被写进 PAPI 侧缓存并持续一个窗口 ——
     * 把「不知道」冻成「未上榜」正是本仓反复修过的那类缺陷（见
     * {@code CoinsEarnedFailureDirectionTest} 对 {@code getCoinsEarnedCents} 的同类裁定）。
     *
     * <h2>异常口径</h2>
     * {@code SQLException} 由 {@link DatabaseManager#withConnection} 记 WARNING 后返回
     * {@code fallback} —— 这里传 {@link AuthoritativeRankLoad#failed()}，于是失败可被调用方
     * 识别，而不会退化成 {@code -1}。连接层<b>运行期</b>异常（重连失败等，{@code getConnection}
     * 抛出）保持原行为原样上抛：本方法不吞，由调用方决定降级。
     *
     * @param playerId 目标玩家；{@code null} 按「不在榜上」处理（与两态版逐字一致）
     * @return 三态结果，非 null
     */
    public AuthoritativeRankLoad getAuthoritativeRankWithStatus(UUID playerId) {
        if (playerId == null) {
            return AuthoritativeRankLoad.notRanked();
        }
        String tablePrefix = databaseManager.getTablePrefix();
        // 先把「我的分数」取出来（同一套门条件），拿不到就说明不在榜上。
        // R-48：答题门从 EXISTS(word_progress) 改为读去规范化列 d.answered_count。
        // 判据逐行等价：answered_count = 「该玩家 correct+incorrect > 0 的词行数」，
        // 所以 answered_count > 0 ⟺ 原来那个 EXISTS 成立（写侧与回填都按这个口径算）。
        String myScoreSql = "SELECT d.total_score FROM " + tablePrefix + "player_data d "
                + "LEFT JOIN " + tablePrefix + "player_profiles p ON p.uuid = d.uuid "
                + "WHERE d.uuid = ? AND COALESCE(p.show_in_square, 1) <> 0 "
                + "AND d.answered_count > 0";
        String rankSql = "SELECT COUNT(*) FROM " + tablePrefix + "player_data d "
                + "LEFT JOIN " + tablePrefix + "player_profiles p ON p.uuid = d.uuid "
                + "WHERE COALESCE(p.show_in_square, 1) <> 0 "
                + "AND d.answered_count > 0 "
                + "AND (d.total_score > ? OR (d.total_score = ? AND d.uuid < ?))";
        String id = playerId.toString();
        AuthoritativeRankLoad load = databaseManager.withConnection(conn -> {
            long myScore;
            try (PreparedStatement stmt = conn.prepareStatement(myScoreSql)) {
                stmt.setString(1, id);
                try (ResultSet rs = stmt.executeQuery()) {
                    if (!rs.next()) {
                        // 不在榜上（未答题 / 隐身 / 无行）—— 这是<b>结论</b>，不是失败。
                        return AuthoritativeRankLoad.notRanked();
                    }
                    myScore = rs.getLong(1);
                }
            }
            try (PreparedStatement stmt = conn.prepareStatement(rankSql)) {
                stmt.setLong(1, myScore);
                stmt.setLong(2, myScore);
                stmt.setString(3, id);
                try (ResultSet rs = stmt.executeQuery()) {
                    return rs.next()
                            ? AuthoritativeRankLoad.ranked((int) (rs.getLong(1) + 1))
                            : AuthoritativeRankLoad.notRanked();
                }
            }
        }, AuthoritativeRankLoad.failed());
        // withConnection 在 fn==null 或 SQLException 时返回 fallback；两条路径都是「失败」。
        return load == null ? AuthoritativeRankLoad.failed() : load;
    }

    /**
     * R-47：{@link #getAuthoritativeRankWithStatus(UUID)} 的三态结果。
     *
     * <p>形状照 {@link RankedPlayersLoad}(entries, readFailed) 与
     * {@code DatabaseManager.CoinsCentsRead}(result, value)：<b>读失败时 {@code rank}
     * 不可信</b>，调用方必须先看 {@link #readFailed()} 再看 {@link #rank()}，不得把它
     * 当成「不在榜上」使用。
     *
     * @param rank       1-based 名次；{@code <=0} = 已确认不在榜上。{@code readFailed=true}
     *                   时该值恒定 {@code -1}，<b>只</b>是可观察的占位，不构成结论
     * @param readFailed {@code true} = 查询/连接失败，结果未知
     */
    public record AuthoritativeRankLoad(int rank, boolean readFailed) {

        /** 读失败的共享实例（PAPI 侧可能每秒读多次，失败时不必每次新建对象）。 */
        private static final AuthoritativeRankLoad FAILED = new AuthoritativeRankLoad(-1, true);

        /** 已确认上榜。 */
        public static AuthoritativeRankLoad ranked(int rank) {
            return new AuthoritativeRankLoad(rank, false);
        }

        /** 已确认<b>不在榜上</b>（查过，确实没有）。 */
        public static AuthoritativeRankLoad notRanked() {
            return new AuthoritativeRankLoad(-1, false);
        }

        /** 读失败（结果未知，不得当成「不在榜上」）。 */
        public static AuthoritativeRankLoad failed() {
            return FAILED;
        }
    }

    /**
     * Used for all-time leaderboard display.
     */
    public List<LeaderboardEntry> getRankedPlayers(int count) {
        List<LeaderboardEntry> entries = new ArrayList<>();
        String tablePrefix = databaseManager.getTablePrefix();
        String sql = "SELECT d.uuid, d.player_name, d.total_words_learned, d.total_sessions, d.total_score "
                + "FROM " + tablePrefix + "player_data d "
                + "LEFT JOIN " + tablePrefix + "player_profiles p ON p.uuid = d.uuid "
                + "WHERE COALESCE(p.show_in_square, 1) <> 0 "
                // R4-09-logic-F-R4L-01：tie-break 必须在 SQL 里 —— rank 直接换算奖励档位，
                // 只在 Java 侧排（LIMIT 之后）无法决定 top-N 的<b>成员</b>，同分时获奖名单会整体换人。
                + "ORDER BY d.total_score DESC, d.uuid ASC LIMIT ?";

        // Step 1: collect raw rows while ResultSet is open — no nested queries
        List<Object[]> rawRows = new ArrayList<>();
        // K：取连接纳入 try（DatabaseManager 重连失败抛 RuntimeException）。
        // 返回 List：失败时返回空列表 —— 榜单最坏显示为空，绝不编造名次/分数。
        // 注意这是"失败"与"确实没人上榜"的同一可观察值（见报告「发现但没修的问题」）。
        synchronized (databaseManager.getConnectionLock()) {
        try {
        Connection conn = databaseManager.getConnection();
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setInt(1, count);
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    rawRows.add(new Object[]{
                        rs.getString("uuid"),
                        rs.getString("player_name"),
                        rs.getLong("total_score"),
                        rs.getInt("total_sessions")
                    });
                }
            }
        }
        } catch (Exception e) {
            plugin.getLogger().log(Level.WARNING, "Failed to load ranked players", e);
            return entries;
        }
        }

        // Step 2: ResultSet closed — now safe to call getPlayerStats (opens new Statement)
        // 注意：此处不能调用任何 Bukkit API（如 getPlayerName），因为本方法会在插件启动的异步任务里被调用。
        // 因此 player_name 为空时直接回落到 uuid.toString()。
        int rank = 1;
        for (Object[] row : rawRows) {
            UUID uuid = UUID.fromString((String) row[0]);
            PlayerStats stats = getPlayerStats(uuid);
            String name = (String) row[1];
            if (name == null || name.isEmpty()) {
                name = uuid.toString();
            }
            entries.add(new LeaderboardEntry(uuid, name, (Long) row[2],
                    stats.getTotalCorrect(), stats.getTotalIncorrect(),
                    (Integer) row[3], rank++));
        }
        return entries;
    }

    /**
     * F3（R13-M3）：广场"全部玩家"聚合查询 —— 单条 SQL 取代
     * {@code getActivePlayerIds + 逐人 getPlayerStats/隐身过滤} 的 N+1 装配
     *（旧路径每 cache-miss 玩家一次 loadPlayerData 全量查库）。
     *
     * <p>SQL 口径：{@code player_data} LEFT JOIN {@code player_profiles}
     *（COALESCE 隐身过滤，同 {@link #getRankedPlayers(int)}）+ LEFT JOIN
     * {@code word_progress} 按 uuid 聚合子查询（correct/incorrect 顺带 SUM，
     * 不再对每行补读——两处消费侧一次查询拿全）。"答过题"判定 = 聚合
     * correct+incorrect &gt; 0（等价旧 {@code getTotalCorrect()+getTotalIncorrect() > 0}）。
     * ORDER BY total_score DESC, uuid ASC LIMIT ? OFFSET ?（与 getRankedPlayers 同式）。
     * word_progress 聚合走 UNIQUE(uuid, word) 的 uuid 前缀索引。
     *
     * <p><b>P-SQ-PAGE（主线程冻结修复）</b>：旧实现由 GUI 传 {@link Integer#MAX_VALUE}
     * 全量取行，10k 玩家 / 1M word_progress 行实测 1331.6 ms ≈ 26.6 tick —— 玩家点一下
     * 广场按钮，全服卡 1.3 s。广场每页只渲染 {@code PLAYERS_PER_PAGE}(28) 行，全量取行
     * 纯属浪费：现在由 {@link #getActiveSquareEntries(int, int)} 只取当前页，本单参重载
     * 等价于 offset 0，既有调用方（{@code Leaderboard.getTopPlayers} 的 ALL_PLAYERS 分支）
     * 语义零变化。
     *
     * <p><b>排序必须确定</b>：只按 {@code total_score DESC} 在同分时次序由后端自由决定
     * （MySQL 不保证 ORDER BY 稳定），翻页会漏人/重人（同一玩家两页各出现一次）。
     * 追加 {@code d.uuid ASC} 作 tie-break 得到全序 —— uuid 是定长小写主键，排序结果
     * 与排序规则无关。这一条是分页正确性的前提，不是"顺手优化"。
     *
     * <p>数据源 = DB 真值（非内存统计镜像）：在线玩家在自动保存间隔（默认 5 分钟）
     * 内尚未落盘的最新答题会延迟可见——这是本方法替换装配口径的既定语义
     *（fix-plan-c2 F3 裁决：同步单查已达标，不加快照层）。
     *
     * @param limit 行数上限（LIMIT ? 双后端兼容）
     */
    public List<LeaderboardEntry> getActiveSquareEntries(int limit) {
        return getActiveSquareEntries(limit, 0);
    }

    /**
     * P-SQ-PAGE：{@link #getActiveSquareEntries(int)} 的分页版 —— 广场一页一次只取
     * {@code limit} 行（GUI 传 28），不再把全库聚合结果搬进内存。
     *
     * <p>{@code LIMIT ? OFFSET ?} 是 MySQL 与 SQLite 唯一共同支持的写法
     *（逗号式 {@code LIMIT n, m} 只有 SQLite 认，禁用）。OFFSET 语义要求排序全序，
     * 见单参重载的"排序必须确定"说明。
     *
     * <p>失败语义与单参版逐字一致：<b>返回空列表</b> —— 广场最坏显示"暂无玩家"，
     * 不伪造任何行（与"确实无人答过题"不可区分，见报告）。
     *
     * @param limit  行数上限；负数/0 按 0 处理（后端 LIMIT 0 返回空集，不抛）
     * @param offset 跳过行数；负数按 0 处理
     */
    public List<LeaderboardEntry> getActiveSquareEntries(int limit, int offset) {
        List<LeaderboardEntry> entries = new ArrayList<>();
        String tablePrefix = databaseManager.getTablePrefix();

        // ===== 阶段 1：只用「廉价谓词」取本页 28 个 uuid =====
        //
        // 【为什么不能一条 SQL 带聚合子查询】最初的分页实现（v1）保留了原来的
        // LEFT JOIN (SELECT uuid, SUM(...) FROM word_progress GROUP BY uuid) 聚合子查询，
        // 只把 LIMIT 从 MAX_VALUE 改成 28。**这是错的**：过滤条件
        // （correct_sum + incorrect_sum > 0）作用在聚合后的值上，SQLite 必须先把整张
        // word_progress 表聚合完，才知道哪些行满足条件，LIMIT 只能限制"返回几行"，
        // 限制不了"算多少行"（EXPLAIN 里的 MATERIALIZE w + SCAN word_progress 就是它）。
        // 而广场打开要 COUNT + 取页两条语句 → 全表聚合算两遍，实测**比修复前还慢**：
        //   200 玩家/4 万行：63.0 ms → 102.1 ms（+62%）
        //   1000 玩家/20 万行：276.8 ms → 465.1 ms（+68%）
        // 换句话说 v1 是一次彻头彻尾的性能倒退，只是刚好没人量过。
        //
        // 【现在的形状】用 EXISTS 把"答过题吗"变成一个**相关子查询**，只要在
        // word_progress 上按 uuid 前缀索引查到**第一行**满足 correct+incorrect > 0 就
        // 短路返回（SQLite 的 EXISTS 语义即"存在即停"，不会聚合整张表）。
        // EXPLAIN 实测：SEARCH wp USING INDEX idx_wp_uuid (uuid=?) —— 每行一次索引 seek。
        //
        // 【为什么 EXISTS 与原来的聚合判据等价】原判据是
        // SUM(correct_count) + SUM(incorrect_count) > 0（该玩家所有词行之和 > 0）。
        // 各列都是非负计数，所以"和 > 0" ⟺ "存在至少一行其 correct+incorrect > 0"。
        // 两者在非负数据上完全等价；若将来出现负值（不该有），EXISTS 会与聚合分叉——
        // 这正是 ActiveSquarePagingTest 用真库钉住"计数 == 全量行数"的原因。
        //
        // 【R-48：答题门改为去规范化列】EXISTS 那一步虽然能短路，但它仍然是"每个候选行
        // 一次 word_progress seek"：5 万玩家实测 COUNT 1594 ms（MySQL 实测 3.4 s），
        // 而广场每次打开都要跑 COUNT + 取页两条，全程独占全局 connectionLock。
        // 加任何索引都消不掉它（见 schema.sql 的索引测量）。
        // 现在改成读 player_data.answered_count（同一行内的列，零额外 seek）。
        // 判据等价性：answered_count 的定义就是「correct+incorrect > 0 的词行数」，
        // 由写侧 savePlayerDataInternal 每次写完词行后按 uuid 重算、老库由
        // DatabaseManager.backfillAnsweredCount 一次性回填。因此
        // answered_count > 0 ⟺ 原来的 EXISTS 成立，逐行一致。
        // （守护网：ActiveSquarePagingTest 用真库同时断言"计数 == 全量行数"与实际成员集合。）
        String pageSql = "SELECT d.uuid AS uuid, d.player_name AS player_name, "
                + "d.total_score AS total_score, d.total_sessions AS total_sessions "
                + "FROM " + tablePrefix + "player_data d "
                + "LEFT JOIN " + tablePrefix + "player_profiles p ON p.uuid = d.uuid "
                + "WHERE COALESCE(p.show_in_square, 1) <> 0 "
                + "AND d.answered_count > 0 "
                // uuid tie-break：分页正确性前提（同分跨页漂移 = 漏人/重人），见方法 javadoc
                + "ORDER BY d.total_score DESC, d.uuid ASC LIMIT ? OFFSET ?";

        int safeLimit = Math.max(0, limit);
        int safeOffset = Math.max(0, offset);
        // K：取连接纳入 try（重连失败会抛 RuntimeException，旧 catch(SQLException) 接不住）。
        // 返回 List：失败时空列表 —— 广场最坏显示"暂无玩家"，不伪造任何行。
        // 同 getRankedPlayers：与"确实无人答过题"不可区分，见报告。
        synchronized (databaseManager.getConnectionLock()) {
        try {
        Connection conn = databaseManager.getConnection();

        // 先取本页的 uuid/名字/分数/场次；统计列（correct/incorrect）留到阶段 2 补
        List<LeaderboardEntry> page = new ArrayList<>(Math.min(safeLimit, 128));
        try (PreparedStatement stmt = conn.prepareStatement(pageSql)) {
            stmt.setInt(1, safeLimit);
            stmt.setInt(2, safeOffset);
            try (ResultSet rs = stmt.executeQuery()) {
                int rank = 1;
                while (rs.next()) {
                    UUID uuid = UUID.fromString(rs.getString("uuid"));
                    String name = rs.getString("player_name");
                    if (name == null || name.isEmpty()) {
                        name = uuid.toString();
                    }
                    // correct/incorrect 先填 0，阶段 2 按 uuid 覆盖（见下）
                    page.add(new LeaderboardEntry(uuid, name,
                            rs.getLong("total_score"), 0, 0,
                            rs.getInt("total_sessions"), rank++));
                }
            }
        }
        if (page.isEmpty()) {
            return entries; // 空页：不必为 0 个 uuid 再发一条 IN ()（那是语法错误）
        }

        // ===== 阶段 2：只为这 28 个 uuid 聚合 =====
        //
        // 这是两阶段的关键：聚合范围从「整张 word_progress」缩到「28 个 uuid」，
        // 走 UNIQUE(uuid, word) 的 uuid 前缀索引，实测 1000 玩家库上 5.5 ms。
        // 占位符按实际行数拼（每页最多 28 个），不拼用户输入，无注入面。
        StringBuilder marks = new StringBuilder();
        for (int i = 0; i < page.size(); i++) {
            if (i > 0) marks.append(',');
            marks.append('?');
        }
        String statsSql = "SELECT uuid, SUM(correct_count) AS correct_sum, "
                + "SUM(incorrect_count) AS incorrect_sum FROM " + tablePrefix + "word_progress "
                + "WHERE uuid IN (" + marks + ") GROUP BY uuid";
        java.util.Map<UUID, int[]> stats = new java.util.HashMap<>(page.size() * 2);
        try (PreparedStatement stmt = conn.prepareStatement(statsSql)) {
            for (int i = 0; i < page.size(); i++) {
                stmt.setString(i + 1, page.get(i).playerId.toString());
            }
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    stats.put(UUID.fromString(rs.getString("uuid")),
                            new int[] {rs.getInt("correct_sum"), rs.getInt("incorrect_sum")});
                }
            }
        }
        for (LeaderboardEntry e : page) {
            int[] s = stats.get(e.playerId);
            entries.add(s == null
                    ? e // 阶段 1 与阶段 2 之间该玩家进度被删：保留 0/0，不丢行（与"答过题"判据不矛盾）
                    : new LeaderboardEntry(e.playerId, e.playerName, e.score,
                            s[0], s[1], e.sessions, e.rank));
        }
        } catch (Exception e) {
            plugin.getLogger().log(Level.WARNING, "Failed to load active square entries", e);
            return entries;
        }
        }
        return entries;
    }

    /**
     * P-SQ-PAGE：广场"全部玩家"总行数 —— 供 GUI 算总页数（分页后行数不再等于总数）。
     *
     * <p><b>WHERE 必须与 {@link #getActiveSquareEntries(int, int)} 阶段 1 逐字一致</b>
     *（{@code show_in_square} 隐身门 + {@code answered_count > 0} 答题门）。两处若漂移，
     * 页数会比实际内容多（尾页空白、下一页按钮指向空页）或少（最后几页永远翻不到）。
     * 测试 {@code ActiveSquarePagingTest} 用真 SQLite 钉住"计数 == 全量取行的行数"。
     *
     * <p><b>为什么用 EXISTS 而不是聚合子查询</b>：与取页同一个理由（见
     * {@code getActiveSquareEntries} 的长注释）。用聚合子查询做 COUNT 会在每次打开
     * 广场时把整张 {@code word_progress} 物化一遍（EXPLAIN 的 {@code MATERIALIZE w}），
     * 实测 1000 玩家/20 万行要 249 ms；换成 EXISTS 后降到 57 ms，且页数语义不变。
     *
     * <p><b>R-48：EXISTS 又换成了去规范化列</b>。EXISTS 仍需为每个候选行做一次
     * {@code word_progress} seek（5 万玩家实测 1594 ms），而 {@code answered_count > 0}
     * 是同一行内的列，零额外 seek。判据等价性与写侧维护见
     * {@code getActiveSquareEntries(int, int)} 阶段 1 的注释。
     * <b>注意 COUNT 的剩余成本不是索引能解决的</b>：它要把所有"答过题且未隐身"的行数出来，
     * 索引省掉的只是 seek，不是计数本身（实测加索引前后都在几十毫秒量级）。
     *
     * <p>失败返回 0（与取行方法"失败返回空列表"同款：广场最坏显示"暂无玩家"，
     * 不伪造行）。0 页由调用方 {@code Math.max(1, ...)} 兜成 1 页。
     */
    public int countActiveSquareEntries() {
        String tablePrefix = databaseManager.getTablePrefix();
        String sql = "SELECT COUNT(*) AS total "
                + "FROM " + tablePrefix + "player_data d "
                + "LEFT JOIN " + tablePrefix + "player_profiles p ON p.uuid = d.uuid "
                + "WHERE COALESCE(p.show_in_square, 1) <> 0 "
                + "AND d.answered_count > 0";

        // 同取行方法：连接获取纳入 try（重连失败是 RuntimeException），catch Exception。
        synchronized (databaseManager.getConnectionLock()) {
        try {
        Connection conn = databaseManager.getConnection();
        try (PreparedStatement stmt = conn.prepareStatement(sql);
             ResultSet rs = stmt.executeQuery()) {
            if (!rs.next()) {
                return 0; // 理论上 COUNT 恒有一行；防御"驱动返回空结果"时不 NPE
            }
            long total = rs.getLong("total");
            // 分页只用于算页数，超 int 的规模（>21 亿玩家）无现实意义，饱和即可
            return (int) Math.min(Integer.MAX_VALUE, Math.max(0L, total));
        }
        } catch (Exception e) {
            plugin.getLogger().log(Level.WARNING, "Failed to count active square entries", e);
            return 0;
        }
        }
    }

    /**
     * F1（R12-B）：读面三态（照 {@link DatabaseManager.CheckInLoad} /
     * {@code DifficultWordsLoad} 范式）——「读失败」不得与「该周期确实无人学习」同形。
     *
     * <p><b>为什么必须三态</b>：赛季结算用本查询的 TOP10 写奖励台账。原实现读失败
     * 返回空列表，与「整季无人答题」完全同形，结算方据此写出空台账并把它当成成功
     * （{@code settled_at} 已写、游标前进、该季永不回访）→ <b>整季奖励永久丢失且
     * 无任何失败信号</b>。{@code getSessionParticipants} 的同款缺陷叠加后，连参与奖
     * 也一起消失。
     *
     * @param entries    聚合结果（{@code readFailed=false} 时可信；失败时为空列表）
     * @param readFailed {@code true} = 查询/连接失败，<b>结果不可作为「没有数据」使用</b>
     */
    public record RankedPlayersLoad(List<LeaderboardEntry> entries, boolean readFailed) {}

    /**
     * Get the top N players ranked by score within a date range from player_sessions.
     * Used for weekly/monthly leaderboard display.
     *
     * <p>展示路径（周/月榜）用这个两态版本：读失败回落空榜只是短暂的显示降级，
     * 可回退、无资产后果。<b>结算等不可回退路径必须用
     * {@link #loadRankedPlayersForPeriod(int, LocalDate, LocalDate)}。</b>
     */
    public List<LeaderboardEntry> getRankedPlayersForPeriod(int count, LocalDate since, LocalDate until) {
        return loadRankedPlayersForPeriod(count, since, until).entries();
    }

    /**
     * F1（R12-B）：{@link #getRankedPlayersForPeriod(int, LocalDate, LocalDate)} 的三态版
     * （聚合逻辑完全相同，只多一个「读失败」标志）。
     *
     * <p><b>隐私过滤在这里，这是刻意的</b>：本方法的默认行为排除
     * {@code show_in_square = 0} 的玩家，因为它是<b>榜单展示</b>用的。
     * 但赛季结算不能用这个口径 —— 见 {@link #loadRankedPlayersForPeriod(int, LocalDate, LocalDate, boolean)}。
     */
    public RankedPlayersLoad loadRankedPlayersForPeriod(int count, LocalDate since, LocalDate until) {
        return loadRankedPlayersForPeriod(count, since, until, false);
    }

    /**
     * R15（wave3 后继审计 F5）：三态榜单查询，<b>可选包含隐身玩家</b>。
     *
     * <h2>为什么赛季结算必须传 {@code includeHidden = true}</h2>
     * <p>原实现只提供了带隐私过滤的版本，而赛季结算复用了它。后果有两条，
     * 都是静默的（没有日志、没有台账痕迹）：
     * <ol>
     *   <li>把自己在广场隐身的玩家<b>整笔名次奖励丢掉</b>（默认 top1 是 5000 金币）；</li>
     *   <li>因为名次是<b>过滤后列表</b>的稠密序号，隐身者下面所有人都被<b>提升一名</b>、
     *       拿更高档的奖励 —— 于是「改一个隐私开关」会改变全服的总发放金额。</li>
     * </ol>
     * 对比：参与奖走的是 {@code loadSessionParticipants}，那里<b>没有</b>隐私过滤
     * （{@code SeasonManager} 的注释也明说"含隐身者"）。同一个赛季的两档奖励用了两套
     * 人口口径，这才是问题所在 —— 不是"哪一套对"，而是"两套不一致且无提示"。
     *
     * <p>结算口径取「含隐身者」：隐私开关的语义是"别把我<b>展示</b>在广场/榜单上"，
     * 不是"放弃我的比赛奖励"。而且这样做与参与奖的人口口径一致。
     * 展示路径（{@code Leaderboard.getTopPlayers}）继续用带过滤的默认版本，行为不变。
     *
     * @param includeHidden {@code true} = 不过滤 {@code show_in_square}（结算口径）；
     *                      {@code false} = 排除隐身者（展示口径，默认）
     */
    public RankedPlayersLoad loadRankedPlayersForPeriod(int count, LocalDate since, LocalDate until,
                                                       boolean includeHidden) {
        List<LeaderboardEntry> entries = new ArrayList<>();
        String tablePrefix = databaseManager.getTablePrefix();
        // LEFT JOIN player_data 直接取 player_name，避免回落到 Bukkit API（本方法可能在异步线程被调用）。
        // player_name 用 MAX() 包住以兼容 MySQL 的 ONLY_FULL_GROUP_BY。
        String sql = "SELECT s.uuid AS uuid, MAX(p.player_name) AS player_name, "
                + "SUM(s.score) as period_score, "
                + "SUM(s.correct_count) as total_correct, SUM(s.words_count) as total_words "
                + "FROM " + tablePrefix + "player_sessions s "
                + "LEFT JOIN " + tablePrefix + "player_data p ON p.uuid = s.uuid "
                + "LEFT JOIN " + tablePrefix + "player_profiles pf ON pf.uuid = s.uuid "
                + "WHERE s.session_date >= ? AND s.session_date <= ? "
                // R15（F5）：展示口径排除隐身者，结算口径包含（见方法 javadoc）。
                + (includeHidden ? "" : "AND COALESCE(pf.show_in_square, 1) <> 0 ")
                + "GROUP BY s.uuid ORDER BY period_score DESC, s.uuid ASC LIMIT ?";

        // Step 1: collect raw rows while ResultSet is open — no nested queries
        List<Object[]> rawRows = new ArrayList<>();
        // K：取连接纳入 try（重连失败抛 RuntimeException）。周/月榜失败返回空列表，
        // 不编造名次。F1（R12-B）：三态版把「读失败」显式交出去 —— 展示路径仍按空榜
        // 降级，但结算路径必须据此中止（空榜 = 整季奖励永久丢失，见 record javadoc）。
        synchronized (databaseManager.getConnectionLock()) {
        try {
        Connection conn = databaseManager.getConnection();
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, since.toString());
            stmt.setString(2, until.toString());
            stmt.setInt(3, count);
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    rawRows.add(new Object[]{
                        rs.getString("uuid"),
                        rs.getString("player_name"),
                        rs.getLong("period_score"),
                        rs.getInt("total_correct"),
                        rs.getInt("total_words")
                    });
                }
            }
        }
        } catch (Exception e) {
            plugin.getLogger().log(Level.WARNING, "Failed to load ranked players for period", e);
            return new RankedPlayersLoad(entries, true);
        }
        }

        // Step 2: ResultSet closed — 此处不能调用任何 Bukkit API（如 getPlayerName），
        // 因为本方法会在插件启动的异步任务里被调用；player_name 为空时回落到 uuid.toString()。
        int rank = 1;
        for (Object[] row : rawRows) {
            UUID uuid = UUID.fromString((String) row[0]);
            String name = (String) row[1];
            if (name == null || name.isEmpty()) {
                name = uuid.toString();
            }
            long periodScore = (Long) row[2];
            int periodCorrect = (Integer) row[3];
            int periodWords = (Integer) row[4];
            int periodIncorrect = Math.max(0, periodWords - periodCorrect);
            int sessions = 0; // Not easily available from aggregated query
            entries.add(new LeaderboardEntry(uuid, name, periodScore,
                    periodCorrect, periodIncorrect, sessions, rank++));
        }
        // F1（R12-B）：三态出口 —— 成功路径 readFailed=false（此处 entries 可信）。
        return new RankedPlayersLoad(entries, false);
    }

    /**
     * Get the top N players ranked by score within a date range, restricted to a
     * specific set of member UUIDs (class leaderboard, US-CLS-2).
     * Same aggregation as {@link #getRankedPlayersForPeriod(int, LocalDate, LocalDate)}
     * with an extra "uuid IN (?)" filter.
     *
     * @param members members of the class; an empty collection short-circuits to an empty list
     */
    public List<LeaderboardEntry> getRankedPlayersForPeriodFiltered(int count, LocalDate since, LocalDate until,
            Collection<UUID> members) {
        List<LeaderboardEntry> entries = new ArrayList<>();
        if (members == null || members.isEmpty()) {
            return entries;
        }
        String tablePrefix = databaseManager.getTablePrefix();
        // 与 getRankedPlayersForPeriod 同款聚合，只多了 uuid IN 过滤。
        // player_name 用 MAX() 包住以兼容 MySQL 的 ONLY_FULL_GROUP_BY。
        StringBuilder inClause = new StringBuilder();
        for (int i = 0; i < members.size(); i++) {
            if (i > 0) {
                inClause.append(", ");
            }
            inClause.append("?");
        }
        String sql = "SELECT s.uuid AS uuid, MAX(p.player_name) AS player_name, "
                + "SUM(s.score) as period_score, "
                + "SUM(s.correct_count) as total_correct, SUM(s.words_count) as total_words "
                + "FROM " + tablePrefix + "player_sessions s "
                + "LEFT JOIN " + tablePrefix + "player_data p ON p.uuid = s.uuid "
                + "LEFT JOIN " + tablePrefix + "player_profiles pf ON pf.uuid = s.uuid "
                + "WHERE s.session_date >= ? AND s.session_date <= ? "
                + "AND COALESCE(pf.show_in_square, 1) <> 0 "
                + "AND s.uuid IN (" + inClause + ") "
                + "GROUP BY s.uuid ORDER BY period_score DESC, s.uuid ASC LIMIT ?";

        // Step 1: collect raw rows while ResultSet is open — no nested queries
        List<Object[]> rawRows = new ArrayList<>();
        // K：取连接纳入 try（重连失败抛 RuntimeException）。班级榜失败同样返回空列表。
        synchronized (databaseManager.getConnectionLock()) {
        try {
        Connection conn = databaseManager.getConnection();
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            int idx = 1;
            stmt.setString(idx++, since.toString());
            stmt.setString(idx++, until.toString());
            for (UUID member : members) {
                stmt.setString(idx++, member.toString());
            }
            stmt.setInt(idx, count);
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    rawRows.add(new Object[]{
                        rs.getString("uuid"),
                        rs.getString("player_name"),
                        rs.getLong("period_score"),
                        rs.getInt("total_correct"),
                        rs.getInt("total_words")
                    });
                }
            }
        }
        } catch (Exception e) {
            plugin.getLogger().log(Level.WARNING, "Failed to load ranked class players for period", e);
            return entries;
        }
        }

        // Step 2: ResultSet closed — no Bukkit API here (may run async); falls back to uuid.toString().
        int rank = 1;
        for (Object[] row : rawRows) {
            UUID uuid = UUID.fromString((String) row[0]);
            String name = (String) row[1];
            if (name == null || name.isEmpty()) {
                name = uuid.toString();
            }
            long periodScore = (Long) row[2];
            int periodCorrect = (Integer) row[3];
            int periodWords = (Integer) row[4];
            int periodIncorrect = Math.max(0, periodWords - periodCorrect);
            int sessions = 0; // Not easily available from aggregated query
            entries.add(new LeaderboardEntry(uuid, name, periodScore,
                    periodCorrect, periodIncorrect, sessions, rank++));
        }
        return entries;
    }
}
