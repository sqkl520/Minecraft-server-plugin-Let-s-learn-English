package com.letslearnenglish.minecraftplugin.data;

import com.letslearnenglish.minecraftplugin.LetsLearnEnglish;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * {@link PlayerDataStore#getReviewProgressIfLoaded(UUID)} 的<b>非创建式</b>契约测试。
 *
 * <p><b>为什么必须有这个文件</b>：{@code PapiRawPlaceholderTest} 把 {@code PlayerDataStore}
 * 整个 mock 掉、直接桩 {@code getReviewProgressIfLoaded} 的返回值 —— 于是「本方法用的是
 * {@code get()} 还是 {@code computeIfAbsent}」这件事<b>从未被任何测试执行过</b>。
 * 变异验证证实了这一点：把 {@code get()} 改回 {@code computeIfAbsent}，整套测试仍然全绿，
 * 而这恰恰是本次改动最核心的一条不变量（创建式会让已下线玩家显示一个假的「0 个待复习」）。
 * 补上这个文件后该变异变红。
 *
 * <p><b>R-49 追加一条：map 存在 ≠ 内容可信</b>。两张复习 map 有六个会建空表的创建点
 * （{@code updateWordProgress} / {@code recordReview} / {@code seedReview} /
 * {@code resetReview} / 两个创建式访问器），所以只判「map 在不在」仍会把
 * 「reload 之后被复习提醒任务重新建出来的空表」当成「已确认的 0」。本文件因此同时
 * 钉住 {@code reviewProgressReadComplete} 这条判据 —— 生产上它只由一次成功的
 * {@code loadPlayerData} 置位，测试里用反射补上（这里测的是读侧判据，
 * 「置位时机」由 {@code ReviewProgressReadCompleteTest} 用真 SQLite 覆盖）。
 *
 * <p><b>夹具口径</b>：真实 {@link PlayerDataStore} 实例（不走 mock，否则又测不到实现），
 * 但<b>不初始化 DB</b> —— {@code getReviewProgressIfLoaded} 的契约就是纯内存读，
 * 一旦它开始碰库，本文件会以 NPE/连接失败的形式立刻暴露，而不是悄悄通过。
 * 内存态用反射写进两张私有 map，因为 {@code recordReview} 会标脏并触发落库。
 */
@DisplayName("PlayerDataStore.getReviewProgressIfLoaded：miss 不建表、未完整读过即未知、内存态原样返回")
class ReviewProgressSnapshotContractTest {

    private static final UUID PLAYER = UUID.fromString("00000000-0000-0000-0000-00000000049a");

    private PlayerDataStore store;
    private Map<UUID, Map<String, Long>> lastReviewTimeCache;
    private Map<UUID, Map<String, Integer>> reviewCountCache;
    private Set<UUID> reviewProgressReadComplete;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        // databaseManager 传 null：本类契约与 DB 无关，任何一次误触都会立刻炸出来。
        store = new PlayerDataStore(mock(LetsLearnEnglish.class), null);
        lastReviewTimeCache = (Map<UUID, Map<String, Long>>) readField("lastReviewTimeCache");
        reviewCountCache = (Map<UUID, Map<String, Integer>>) readField("reviewCountCache");
        reviewProgressReadComplete = (Set<UUID>) readField("reviewProgressReadComplete");
    }

    private Object readField(String name) throws Exception {
        Field f = PlayerDataStore.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(store);
    }

    /**
     * 复刻「一次成功的 {@code loadPlayerData}」的收尾状态：两张 map 有价值 + 标记已置位。
     *
     * <p>不调真的 {@code loadPlayerData}：本类刻意不接 DB（见类注释）。置位<b>时机</b>
     * 由 {@code ReviewProgressReadCompleteTest} 用真 SQLite 覆盖 —— 那里能跑出
     * 「读失败不置位」「置位挪到 catch 会变红」这两条。
     */
    private void markLoadComplete(UUID id) {
        reviewProgressReadComplete.add(id);
    }

    @Test
    @DisplayName("miss 必须返回 null，且绝不为该 UUID 建出空表")
    void missReturnsNullAndCreatesNothing() {
        assertNull(store.getReviewProgressIfLoaded(PLAYER),
                "不在内存必须返回 null —— 返回空快照会让调用方算成「0 个待复习」这个假数");

        // 核心断言：非创建式。变异（get → computeIfAbsent）在这里变红。
        assertTrue(lastReviewTimeCache.isEmpty(),
                "getReviewProgressIfLoaded 在 miss 时建了 lastReviewTimeCache 条目 —— "
                        + "创建式访问器会给任意 UUID 建空表，已下线玩家因此显示假 0。"
                        + "当前键集：" + lastReviewTimeCache.keySet());
        assertTrue(reviewCountCache.isEmpty(),
                "同理，reviewCountCache 也不得被建条目。当前键集：" + reviewCountCache.keySet());
    }

    @Test
    @DisplayName("null UUID 返回 null，不抛也不建表")
    void nullPlayerReturnsNull() {
        assertNull(store.getReviewProgressIfLoaded(null));
        assertTrue(lastReviewTimeCache.isEmpty(), "null UUID 也不该建表");
        assertTrue(reviewCountCache.isEmpty(), "null UUID 也不该建表");
    }

    @Test
    @DisplayName("两张 map 只有一张在内存时返回 null（半加载不算已知）")
    void halfLoadedIsUnknown() {
        markLoadComplete(PLAYER);
        lastReviewTimeCache.put(PLAYER, new ConcurrentHashMap<>(Map.of("apple", 1L)));
        // reviewCountCache 故意不建 —— 复刻两段 fill 之间的半加载窗口。
        assertNull(store.getReviewProgressIfLoaded(PLAYER),
                "只有一半数据时必须算未知：用另一张的空表凑数会漏算掉全部到期词");

        reviewCountCache.put(PLAYER, new ConcurrentHashMap<>(Map.of("apple", 0)));
        assertNotNull(store.getReviewProgressIfLoaded(PLAYER));
    }

    @Test
    @DisplayName("两张 map 都在内存时原样返回内容，且是只读视图")
    void bothPresentReturnsReadOnlyView() {
        markLoadComplete(PLAYER);
        lastReviewTimeCache.put(PLAYER, new ConcurrentHashMap<>(Map.of("apple", 123L)));
        reviewCountCache.put(PLAYER, new ConcurrentHashMap<>(Map.of("apple", 2)));

        PlayerDataStore.ReviewProgressSnapshot snap = store.getReviewProgressIfLoaded(PLAYER);
        assertNotNull(snap);
        assertEquals(123L, snap.lastReviewTimes().get("apple"));
        assertEquals(2, snap.reviewCounts().get("apple"));

        // 只读：调用方误写必须立即暴露，而不是静默丢数据（与 getLastReviewTimes 同口径）。
        boolean timesReadOnly = false;
        try {
            snap.lastReviewTimes().put("pear", 1L);
        } catch (UnsupportedOperationException expected) {
            timesReadOnly = true;
        }
        assertTrue(timesReadOnly, "lastReviewTimes 必须不可写 —— 否则调用方写进去的值永远不落库");

        boolean countsReadOnly = false;
        try {
            snap.reviewCounts().put("pear", 1);
        } catch (UnsupportedOperationException expected) {
            countsReadOnly = true;
        }
        assertTrue(countsReadOnly, "reviewCounts 必须不可写");
    }

    @Test
    @DisplayName("空表 + 已完整读过 → 已确认「零复习词」，返回非 null")
    void emptyButPresentIsConfirmedEmpty() {
        markLoadComplete(PLAYER);
        lastReviewTimeCache.put(PLAYER, new ConcurrentHashMap<>());
        reviewCountCache.put(PLAYER, new ConcurrentHashMap<>());

        PlayerDataStore.ReviewProgressSnapshot snap = store.getReviewProgressIfLoaded(PLAYER);
        assertNotNull(snap, "空表在内存是已确认状态（新玩家 / 全清），不能当成未知");
        assertTrue(snap.lastReviewTimes().isEmpty());
        assertTrue(snap.reviewCounts().isEmpty());
    }

    /**
     * <b>R-49 的核心回归用例</b>：两张 map 都在内存、但内容不是来自一次完整成功的读。
     *
     * <p>这正是 {@code /lea reload} 之后的真实形状 —— {@code clearCache()} 清空两张 map
     * （并清掉标记），随后 5 分钟一次的复习提醒任务经过
     * {@code getDueReviewWords → getLastReviewTimes / getReviewCounts} 的两个
     * {@code computeIfAbsent} 把空表建了回来。若本方法只看「map 在不在」，这里就会
     * 返回一张非 null 的空快照 → 展示层发出一个看起来完全可信的「0 个待复习」，
     * 并且因非空被外层缓存冻 30 秒。
     *
     * <p><b>变异指向</b>：删掉本方法里的 {@code reviewProgressReadComplete} 判据
     * （或把 {@code clearCache()} 里的 clear 去掉，此变异由
     * {@code ReviewProgressReadCompleteTest} 抓），本用例立刻变红。
     */
    @Test
    @DisplayName("map 在内存但标记未置位（reload 后由 computeIfAbsent 建出）→ null，不是 0")
    void presentButNeverFullyReadIsUnknown() {
        // 故意的：不调 markLoadComplete
        lastReviewTimeCache.put(PLAYER, new ConcurrentHashMap<>());
        reviewCountCache.put(PLAYER, new ConcurrentHashMap<>());

        assertNull(store.getReviewProgressIfLoaded(PLAYER),
                "空表在内存但从未完整读过，必须算未知 —— 否则 reload 之后（清空 + 提醒任务"
                        + "把空表建回来）计分板会显示一个假的「0 个待复习」，"
                        + "而 /le review 同时回「没有待复习的词」，两个错误互相印证");

        // 对照：同一份内存，只把标记补上就应变成「已确认的空」。证明上面那条 null
        // 确实来自标记，而不是被别的分支（比如 map 缺失）顺带满足。
        markLoadComplete(PLAYER);
        assertNotNull(store.getReviewProgressIfLoaded(PLAYER),
                "标记补上后必须恢复成「已确认的空」—— 否则本方法会永远返回 null");
    }
}