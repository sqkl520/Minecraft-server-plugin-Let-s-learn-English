package com.letslearnenglish.minecraftplugin.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link AtomicFileWriter#writeDurable}（N9 载体的落盘原语）的三条契约。
 *
 * <p>与 {@code write} 的共通契约（目标逐字节一致、失败目标原样、无 .tmp 残留）由
 * {@code AdminWordBankPersistFailureTest} 一族的既有用例对 {@code write} 覆盖；本类只钉
 * {@code writeDurable} 自身的形状（force 版本走 FileChannel 分支，失败路径是独立代码）。
 */
@DisplayName("AtomicFileWriter.writeDurable：force 版原子写的三条契约")
class AtomicFileWriterDurableTest {

    private static final Logger LOG = Logger.getLogger(AtomicFileWriterDurableTest.class.getName());

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("写读回逐字节一致，且无 .tmp 残留")
    void writeDurableRoundTripsAndLeavesNoTmp() throws Exception {
        Path target = tempDir.resolve("journal.txt");
        String content = "uuid-a|2026-11-10\nuuid-b|2026-11-11\n";

        assertTrue(AtomicFileWriter.writeDurable(target, () -> content, LOG),
                "writeDurable 必须成功喵");

        assertEquals(content, Files.readString(target, StandardCharsets.UTF_8),
                "落盘内容与传入内容必须逐字节一致喵");
        assertFalse(Files.exists(tempDir.resolve("journal.txt.tmp")),
                "成功路径不得残留 .tmp 喵");
    }

    @Test
    @DisplayName("content supplier 抛异常 → 返回 false、目标原样、无 .tmp 残留")
    void supplierFailureKeepsTargetIntact() throws Exception {
        Path target = tempDir.resolve("journal.txt");
        Files.writeString(target, "previous", StandardCharsets.UTF_8);

        boolean ok = AtomicFileWriter.writeDurable(target, () -> {
            throw new IllegalStateException("serialization exploded");
        }, LOG);

        assertFalse(ok, "supplier 抛异常必须判整体失败喵");
        assertEquals("previous", Files.readString(target, StandardCharsets.UTF_8),
                "失败时目标文件必须一个字节不动喵");
        assertFalse(Files.exists(tempDir.resolve("journal.txt.tmp")),
                "失败路径必须清理 .tmp 喵");
    }

    @Test
    @DisplayName("幂等覆写两轮：第二遍覆写第一遍，内容以后者为准")
    void idempotentOverwrite() throws Exception {
        Path target = tempDir.resolve("journal.txt");
        String first = "uuid-a|2026-11-10\n";
        String second = "uuid-a|2026-11-10\nuuid-b|2026-11-11\n";

        assertTrue(AtomicFileWriter.writeDurable(target, () -> first, LOG));
        assertTrue(AtomicFileWriter.writeDurable(target, () -> second, LOG));

        assertEquals(second, Files.readString(target, StandardCharsets.UTF_8),
                "覆写必须以后一轮内容为准喵");
        // 再写回第一轮（journal 全量重写的往返形状）：内容回到 first，无累积损坏。
        assertTrue(AtomicFileWriter.writeDurable(target, () -> first, LOG));
        assertEquals(first, Files.readString(target, StandardCharsets.UTF_8),
                "全量重写往返后内容必须精确还原喵 —— 追加式残留或编码损坏都会在此暴露");
        assertFalse(Files.exists(tempDir.resolve("journal.txt.tmp")));
    }
}
