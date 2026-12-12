package com.letslearnenglish.minecraftplugin.data;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ClaimSettlementJournal}（N9 修复载体）的单元契约。
 *
 * <p><b>红队变异判别面</b>（与本类用例的对应）：
 * <ul>
 *   <li>「禁用 load（构造器恒空表）」→ {@code #crossInstancePersistence} 红（第二实例读不到
 *       第一实例的条目）；</li>
 *   <li>「去掉 ioLock」→ {@code #concurrentRecordsDoNotDeadlockOrLose} 红（多次重跑取稳态：
 *       丢条目 / 死锁 / 文件与内存分叉）；</li>
 *   <li>「discardIf 前缀误实现为 clearAll」→
 *       {@code InMemoryStateDurabilityTest.N9PendingClaimLedger.journalResetIsPerPlayerScoped}
 *       红（他玩家条目被误清）；本类 {@code #discardIfPrefixIsScoped} 从载体侧再钉一次。</li>
 * </ul>
 *
 * <p>纯 JVM：真临时目录 + 真 Logger（写盘路径要真跑），无 Bukkit 依赖。
 */
@DisplayName("ClaimSettlementJournal：N9 欠账墓碑载体的单元契约")
class ClaimSettlementJournalTest {

    private static final Logger LOG = Logger.getLogger(ClaimSettlementJournalTest.class.getName());

    @TempDir
    Path tempDir;

    private ClaimSettlementJournal newJournal(String fileName) {
        return new ClaimSettlementJournal(tempDir, fileName, LOG);
    }

    private String fileNameOf(ClaimSettlementJournal journal) throws Exception {
        var field = ClaimSettlementJournal.class.getDeclaredField("file");
        field.setAccessible(true);
        Path file = (Path) field.get(journal);
        return file.getFileName().toString();
    }

    private String readJournal(ClaimSettlementJournal journal) throws Exception {
        Path file = tempDir.resolve(fileNameOf(journal));
        return Files.readString(file, StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("record → 文件含该行 + isSettled 命中；幂等不重复写行")
    void recordPersistsLineAndIsIdempotent() throws Exception {
        ClaimSettlementJournal journal = newJournal("j1.txt");
        String key = UUID.randomUUID() + "|2026-11-10";

        assertTrue(journal.record(key), "启用模式下 record 必须报告已持久化喵");
        assertTrue(journal.isSettled(key), "record 后 isSettled 必须命中喵");
        String content = readJournal(journal);
        assertTrue(content.contains(key), "journal 文件必须含该条目喵。实测：\n" + content);

        // 幂等：同键再 record 不产生第二行。
        assertTrue(journal.record(key));
        assertEquals(1,
                readJournal(journal).lines().filter(line -> line.equals(key)).count(),
                "同一墓碑不得在文件里出现两行喵（幂等）");
    }

    @Test
    @DisplayName("discard → 该行从文件移除、isSettled 落空")
    void discardRemovesLine() throws Exception {
        ClaimSettlementJournal journal = newJournal("j2.txt");
        String key = UUID.randomUUID() + "|2026-11-10";
        String other = UUID.randomUUID() + "|2026-11-10";
        journal.record(key);
        journal.record(other);

        journal.discard(key);

        assertFalse(journal.isSettled(key), "discard 后 isSettled 必须落空喵");
        assertTrue(journal.isSettled(other), "discard 只动目标条目喵");
        String content = readJournal(journal);
        assertFalse(content.contains(key), "被 discard 的条目必须从文件里消失喵（墓碑比台账"
                + "长寿 = 假「已付」永久拒付）。实测：\n" + content);
        assertTrue(content.contains(other), "无关条目必须保留喵。实测：\n" + content);
    }

    @Test
    @DisplayName("discardIf 按前缀裁剪：同前缀条目清掉、异前缀条目保留")
    void discardIfPrefixIsScoped() throws Exception {
        ClaimSettlementJournal journal = newJournal("j3.txt");
        String playerA = UUID.randomUUID().toString();
        String playerB = UUID.randomUUID().toString();
        journal.record(playerA + "|2026-11-10");
        journal.record(playerA + "|2026-11-11");
        journal.record(playerB + "|2026-11-10");

        journal.discardIf(playerA + "|");

        assertFalse(journal.isSettled(playerA + "|2026-11-10"));
        assertFalse(journal.isSettled(playerA + "|2026-11-11"));
        assertTrue(journal.isSettled(playerB + "|2026-11-10"),
                "前缀裁剪绝不能越界到别的玩家喵（误清 = 他玩家欠账丢失 → 重启双发）");
        String content = readJournal(journal);
        assertTrue(content.contains(playerB), "文件里必须仍有 B 的条目喵。实测：\n" + content);
        assertFalse(content.contains(playerA), "文件里 A 的条目必须已清喵。实测：\n" + content);
    }

    @Test
    @DisplayName("discardIf 按谓词裁剪：谓词命中的清掉、未命中的保留")
    void discardIfPredicateIsRespected() throws Exception {
        ClaimSettlementJournal journal = newJournal("j4.txt");
        String keep = UUID.randomUUID() + "|2026-11-10";
        String drop = UUID.randomUUID() + "|2026-11-09";
        journal.record(keep);
        journal.record(drop);

        journal.discardIf(key -> key.endsWith("|2026-11-09"));

        assertTrue(journal.isSettled(keep));
        assertFalse(journal.isSettled(drop), "谓词命中的条目必须被裁掉喵");
    }

    @Test
    @DisplayName("clearAll → 内存与文件同时清空；isSettled 恒 false")
    void clearAllEmptiesMemoryAndFile() throws Exception {
        ClaimSettlementJournal journal = newJournal("j5.txt");
        journal.record(UUID.randomUUID() + "|2026-11-10");
        journal.record(UUID.randomUUID() + "|2026-11-11");

        journal.clearAll();

        String content = readJournal(journal);
        assertTrue(content.isBlank(),
                "clearAll 后文件必须重写为空喵 —— 只清内存不重写文件，重启会把墓碑装回来。"
                        + "实测：\n" + content);
        // 空文件加载回内存后没有条目可命中。
        ClaimSettlementJournal reloaded = newJournal("j5.txt");
        assertFalse(reloaded.isSettled(UUID.randomUUID() + "|2026-11-10"));
    }

    @Test
    @DisplayName("跨实例持久：同目录第二个 journal 实例读到第一个写的条目（重启等价物）")
    void crossInstancePersistence() throws Exception {
        String fileName = "j6.txt";
        ClaimSettlementJournal first = newJournal(fileName);
        String key = UUID.randomUUID() + "|2026-11-10";
        first.record(key);

        // 第二个实例 = 重启后的进程（同目录、新内存镜像）。
        ClaimSettlementJournal second = newJournal(fileName);
        assertTrue(second.isSettled(key),
                "重启等价物失败喵 —— 构造器没有从磁盘加载条目（禁用 load 的变异在此变红）");
    }

    @Test
    @DisplayName("畸形行（空行）跳过 + 有效行保留；正常条目间的空行不致命")
    void blankLinesAreSkippedAndValidLinesSurvive() throws Exception {
        String fileName = "j7.txt";
        String valid = UUID.randomUUID() + "|2026-11-10";
        // 直接预写一个含空行的文件（模拟掉电残页 / 半行写入的形态）。
        Files.writeString(tempDir.resolve(fileName), valid + "\n\n   \n",
                StandardCharsets.UTF_8);

        ClaimSettlementJournal journal = newJournal(fileName);

        assertTrue(journal.isSettled(valid), "有效行必须被加载喵");
        // 空行没有产生假条目：任何一个未记录的键都不命中。
        assertFalse(journal.isSettled(UUID.randomUUID() + "|2026-11-10"));
    }

    @Test
    @DisplayName("dataFolder=null 禁用模式：isSettled 恒 miss（对陌生键）、零文件产生")
    void nullDataFolderIsDisabledMode() throws Exception {
        ClaimSettlementJournal journal = new ClaimSettlementJournal(null, "never.txt", LOG);
        String key = UUID.randomUUID() + "|2026-11-10";

        assertFalse(journal.record(key), "禁用模式无文件可写，record 必须报告降级喵");
        assertTrue(journal.isSettled(key), "降级后条目仍在内存（本进程闸门有效）喵");
        assertFalse(journal.isSettled(UUID.randomUUID() + "|2026-11-10"));
        journal.discard(key);
        journal.discardIf(key);
        journal.clearAll();
        assertFalse(journal.isSettled(key), "清理出口在禁用模式下必须照常工作喵");
    }

    @Test
    @DisplayName("写失败降级：dataFolder 指向普通文件 → record 返回降级语义、不抛出、内存仍记")
    void writeFailureDegradesToMemoryWithoutThrowing() throws Exception {
        // dataFolder 是一个普通文件：resolve(fileName) 后父目录 createDirectories 必败。
        Path notADirectory = tempDir.resolve("not-a-directory");
        Files.writeString(notADirectory, "x", StandardCharsets.UTF_8);

        ClaimSettlementJournal journal = new ClaimSettlementJournal(notADirectory, "j8.txt", LOG);
        String key = UUID.randomUUID() + "|2026-11-10";

        assertFalse(journal.record(key),
                "落盘失败必须返回 false（降级语义），绝不抛出喵 —— 调用方是发钱路径");
        assertTrue(journal.isSettled(key),
                "降级后条目必须仍在内存镜像里（本进程内闸门继续拦截重复发钱）喵");
    }

    /**
     * 并发 record：多线程同录不同键/同键，断言零丢失、零死锁。
     *
     * <p><b>红队变异判别</b>：去掉 ioLock 后本例可能丢条目（快照重写互相覆盖）或文件与
     * 内存分叉。多次重跑取稳态（CI 单跑 + 本地 10 轮）。
     */
    @Test
    @DisplayName("并发 record 多线程无丢失、无死锁（红队「去掉 ioLock」的探测面）")
    void concurrentRecordsDoNotDeadlockOrLose() throws Exception {
        ClaimSettlementJournal journal = newJournal("j9.txt");
        int threads = 8;
        int perThread = 25;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicBoolean allRecorded = new AtomicBoolean(true);
        List<String> keys = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            for (int i = 0; i < perThread; i++) {
                keys.add(UUID.randomUUID() + "|2026-11-10");
            }
        }
        try {
            for (int t = 0; t < threads; t++) {
                List<String> slice = keys.subList(t * perThread, (t + 1) * perThread);
                pool.submit(() -> {
                    try {
                        start.await();
                        for (String key : slice) {
                            if (!journal.record(key)) {
                                allRecorded.set(false);
                            }
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        allRecorded.set(false);
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            assertTrue(done.await(30, TimeUnit.SECONDS),
                    "并发 record 死锁喵（30 秒未完成）—— ioLock 纪律被破坏");
        } finally {
            pool.shutdownNow();
        }

        assertTrue(allRecorded.get(), "有 record 返回了降级（false）喵 —— 启用模式下不应发生");
        for (String key : keys) {
            assertTrue(journal.isSettled(key), "并发下丢失条目：" + key + " 喵");
        }
        String content = readJournal(journal);
        long lines = content.lines().filter(line -> !line.isBlank()).count();
        assertEquals(keys.size(), lines,
                "文件行数与条目数不符喵 —— 快照重写被并发撕裂（ioLock 失效的形状）。"
                        + "期望 " + keys.size() + "，实测 " + lines);
    }
}
