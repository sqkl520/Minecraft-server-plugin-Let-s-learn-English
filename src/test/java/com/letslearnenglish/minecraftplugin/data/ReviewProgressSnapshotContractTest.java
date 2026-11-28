package com.letslearnenglish.minecraftplugin.data;

import com.letslearnenglish.minecraftplugin.LetsLearnEnglish;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Map;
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
 * <p><b>夹具口径</b>：真实 {@link PlayerDataStore} 实例（不走 mock，否则又测不到实现），
 * 但<b>不初始化 DB</b> —— {@code getReviewProgressIfLoaded} 的契约就是纯内存读，
 * 一旦它开始碰库，本文件会以 NPE/连接失败的形式立刻暴露，而不是悄悄通过。
 * 内存态用反射写进两张私有 map，因为 {@code recordReview} 会标脏并触发落库。
 */
@DisplayName("PlayerDataStore.getReviewProgressIfLoaded：miss 不建表、内存态原样返回")
class ReviewProgressSnapshotContractTest {

    private static final UUID PLAYER = UUID.fromString("00000000-0000-0000-0000-00000000049a");

    private PlayerDataStore store;
    private Map<UUID, Map<String, Long>> lastReviewTimeCache;
    private Map<UUID, Map<String, Integer>> reviewCountCache;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        // databaseManager 传 null：本类契约与 DB 无关，任何一次误触都会立刻炸出来。
        store = new PlayerDataStore(mock(LetsLearnEnglish.class), null);
        lastReviewTimeCache = (Map<UUID, Map<String, Long>>) readField("lastReviewTimeCache");
        reviewCountCache = (Map<UUID, Map<String, Integer>>) readField("reviewCountCache");
    }

    @SuppressWarnings("unchecked")
    private Object readField(String name) throws Exception {
        Field f = PlayerDataStore.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(store);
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
        lastReviewTimeCache.put(PLAYER, new ConcurrentHashMap<>(Map.of("apple", 1L)));
        // reviewCountCache 故意不建 —— 复刻两段 fill 之间的半加载窗口。
        assertNull(store.getReviewProgressIfLoaded(PLAYER),
                "只有一半数据时必须算未知：用另一张的空表凑数会漏算掉全部到期词");

        reviewCountCache.put(PLAYER, new ConcurrentHashMap<>(Map.of("apple", 0)));
        assertNotNull(store.getReviewProgressIfLoaded(PLAYER));
    }

    @Test
    @DisplayName("两张都在内存时原样返回内容，且是只读视图")
    void bothPresentReturnsReadOnlyView() {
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
    @DisplayName("空表在内存 = 已确认「零复习词」，不是未知")
    void emptyButPresentIsConfirmedEmpty() {
        lastReviewTimeCache.put(PLAYER, new ConcurrentHashMap<>());
        reviewCountCache.put(PLAYER, new ConcurrentHashMap<>());

        PlayerDataStore.ReviewProgressSnapshot snap = store.getReviewProgressIfLoaded(PLAYER);
        assertNotNull(snap, "空表在内存是已确认状态（新玩家 / 全清），不能当成未知");
        assertTrue(snap.lastReviewTimes().isEmpty());
        assertTrue(snap.reviewCounts().isEmpty());
    }
}