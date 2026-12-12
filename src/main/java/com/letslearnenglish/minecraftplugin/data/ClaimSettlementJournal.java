package com.letslearnenglish.minecraftplugin.data;

import com.letslearnenglish.minecraftplugin.util.AtomicFileWriter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 领奖结算墓碑（tombstone）日志：「钱已发出、但 DB 台账写不进去」的欠账的
 * <b>跨进程重启</b>载体 —— N9 修复的核心件。
 *
 * <h2>它解决什么问题（N9）</h2>
 * <p>{@code DailyChallengeManager.persistWordRewardClaim} 的失败方向是「<b>多给</b>」：
 * Vault 转账已成功（或经济终态已标记），随后 {@code markDailyWordRewardClaimed} 写库失败。
 * 修复前这笔欠账只登记在 DailyChallengeManager 的一个纯内存 ConcurrentHashMap 字段里，
 * 进程重启即清空 —— 该日期在 DB 台账里没有行、DB 里挑战词仍是「全完成」，
 * 同一挑战日<b>再发一次</b>。数据库写不进去时无处可写（用同一张写不进的表记录
 * 「表写不进去了」属自指），本进程内存又扛不住重启，于是唯一的跨界载体只剩
 * 本地文件 —— 这就是本类。
 *
 * <h2>它<b>不是</b>第二真相源（为什么这不推翻 A2 否决）</h2>
 * <p>A2 当年否决的是「本地文件当第二真相源、对账复杂度不值」。本设计不构成那个否决
 * 对象：DB 台账（{@code daily_word_reward_claims}）在<b>一切健康场景</b>下仍是唯一的
 * 「已付」真相源，本类的条目只在「DB 写不进去」这个故障窗口里产生，读取侧也只在
 * 「DB 台账 miss」之后才被问。它是故障窗口里的<b>墓碑缓存</b>：DB 一旦恢复，
 * {@code retryPendingClaimLedgerWrites} 会把墓碑补写成台账行，本类在健康路径上
 * 不参与任何判定。对账只有一条单向规则：墓碑说「已付」→ 不再发（防多给）；
 * 墓碑缺失 → 照旧走 DB 台账判定（不回填、不推论）。
 *
 * <h2>线程与锁序（锁序纪律：调用方锁 → ioLock，无环）</h2>
 * <p>本类<b>不</b>回看任何调用方，也<b>不</b>在持 ioLock 时获取其它锁。约定：
 * 调用方（{@code DailyChallengeManager} 的 stripe lock、{@code MiscGUIListener} 的
 * stripe lock）先锁自己的锁，再进来调用本类；本类所有文件 IO 在自身 {@code ioLock}
 * 内串行。内存镜像 {@link ConcurrentHashMap#newKeySet()} 本身并发安全，读侧
 * （{@link #isSettled}）不进锁；写侧（{@link #record} / {@link #discard} /
 * {@link #discardIf} / {@link #clearAll}）进 ioLock 串行化文件重写。
 *
 * <h2>record 的失败降级（如实写，别把降级读成不存在）</h2>
 * <p>{@link #record} 在文件写失败时<b>绝不抛出</b>：降级为纯内存 —— 条目留在内存镜像里
 * （本进程内仍然拦截重复发钱），并打一条 SEVERE。此时「钱已发」的墓碑<b>没落盘</b>，
 * 进程重启后墓碑丢失 → 同一挑战日可能重复发钱。这正是 N9 修复后仍存在的<b>残余窗口</b>：
 * 「deposit 成功到 journal 落盘完成之间进程死亡」与「落盘本身失败」都落在这条缝里。
 * 它与修复前「重启必丢」的差别是失败面从「每次 DB 写失败」收窄到「DB 写失败 × 文件写
 * 也失败」的与条件；两条载体（DB 重试补写 + 本文件）在同一场连接级故障里通常不同时死
 * （文件系统与数据库是独立故障域），但这不是承诺，是概率论证。
 *
 * <h2>为什么不按日期裁剪加载（有界性靠 rollover）</h2>
 * <p>加载期不做任何「丢弃旧日期条目」的裁剪：旗舰用例硬编码旧日期
 * （{@code TODAY="2026-11-10"}）—— 任何按墙钟的裁剪都会在测试里把欠账裁没，让
 * 「重启后不双发」的断言在空处翻绿（假绿）。有界性由 {@code clearAllWordChallengeClaims}
 * 在午夜 rollover 的 {@link #clearAll()} 保证：条目只在 DB 写失败的窗口里产生、
 * 由补写/rollover/按玩家清理三处出口消化，正常寿命不超过一天。
 *
 * <h2>文件形状与禁用模式</h2>
 * <p>磁盘产物是 {@code <dataFolder>/<fileName>}，一行一个条目（{@code playerUuid|date}），
 * 懒创建：第一次 {@link #record} 才落盘，零欠账的服务器不会多出任何文件。每次写盘都是
 * <b>全量重写</b>内存镜像（经 {@link AtomicFileWriter#writeDurable} 原子写 + force）——
 * 不做追加：追加在半行写入时会产生被截断的行，且 discard / clearAll 的删除语义用追加
 * 表达会无界膨胀。<code>dataFolder == null</code>（或解析失败）= 禁用模式：
 * 全内存工作、零文件产生、零异常 —— 测试夹具与「dataFolder 不可用」的极端环境共用。
 *
 * <p><b>历史欠账不回填</b>：本类启用前的欠账没有载体，无从恢复 —— 运维按既有
 * SEVERE 日志人工补 INSERT（与修复前一致）。
 */
public final class ClaimSettlementJournal {

    private final Set<String> entries = ConcurrentHashMap.newKeySet();
    private final Object ioLock = new Object();
    private final Path file; // null = 禁用（纯内存）
    private final Logger logger;

    /**
     * @param dataFolder 插件数据目录；{@code null} = 禁用模式（纯内存，零文件）
     * @param fileName   journal 文件名（相对 dataFolder），一行一个条目
     * @param logger     诊断落点
     */
    public ClaimSettlementJournal(Path dataFolder, String fileName, Logger logger) {
        this.file = dataFolder == null ? null : dataFolder.resolve(fileName);
        this.logger = logger;
        if (file != null) {
            loadFromDisk();
        }
    }

    /** 该欠账键是否已有墓碑（纯内存读，零 IO，不进 ioLock）。 */
    public boolean isSettled(String key) {
        return entries.contains(key);
    }

    /**
     * 只读遍历内存镜像（snapshot 语义：消费方在回调外使用收集结果）。
     * 回调<b>不得</b>回头调用本类的写方法（会自锁/死锁）—— 与 {@link #discardIf(Predicate)}
     * 同一条纪律。供调用方实现「按玩家前缀枚举欠账日期」一类的取数（retry 补写链）。
     */
    public void forEachEntry(java.util.function.Consumer<String> action) {
        for (String key : entries) {
            action.accept(key);
        }
    }

    /**
     * 记录一个墓碑（幂等：已存在直接返回 true，不再落盘）。
     *
     * <p>失败降级：文件写失败时条目<b>仍进内存镜像</b>（本进程内继续拦截重复发钱），
     * 打一条 SEVERE，返回 false。绝不抛出 —— 调用方是发钱路径，抛异常会把
     * 「多给一次」的故障放大成玩家会话中断。
     *
     * @param key 欠账键（约定 {@code playerUuid|date} 形态；本类不解释键的语义）
     * @return true = 已持久化（含「原本就存在」的幂等命中）；false = 降级为纯内存
     *         （重启后该条目会丢；禁用模式下恒 false —— 无文件即无持久化）
     */
    public boolean record(String key) {
        if (key == null || key.isEmpty()) {
            return false;
        }
        synchronized (ioLock) {
            boolean added = entries.add(key);
            if (file == null) {
                return false; // 禁用模式：只有内存，无论是否新增
            }
            if (!added) {
                return true; // 幂等：已有墓碑，不重复落盘
            }
            return persistSnapshotLocked("record " + key);
        }
    }

    /** 移除一个墓碑（按玩家补写成功后的消化出口）。 */
    public void discard(String key) {
        if (key == null) {
            return;
        }
        synchronized (ioLock) {
            if (!entries.remove(key)) {
                return;
            }
            if (file != null) {
                persistSnapshotLocked("discard " + key);
            }
        }
    }

    /** 前缀重载：移除所有以该前缀开头的墓碑（按玩家清理，如 {@code uuid|}）。 */
    public void discardIf(String prefix) {
        discardIf(key -> key != null && key.startsWith(prefix));
    }

    /**
     * {@code /lea reset} 的墓碑清理口（按玩家）：等价 {@code discardIf(playerId + "|")}，
     * 具名以显语义 —— reset 已删 DB 台账行，墓碑若保留，闸门会用陈旧「已付」拒付，
     * 玩家当天领不到奖。调用方是 {@code AdminCommandHandler.resetPlayerData}（在
     * {@code resetPlayer} 与 {@code deletePlayerData} 之间，删表前的时序纪律）。
     */
    public void resetSettlementDebt(java.util.UUID playerId) {
        discardIf(playerId + "|");
    }

    /**
     * 按谓词移除墓碑。谓词在 ioLock 内逐条求值 —— 谓词实现方<b>不得</b>回头调用
     * 本类的写方法（会自锁）或触发其它 IO。
     */
    public void discardIf(Predicate<String> predicate) {
        if (predicate == null) {
            return;
        }
        synchronized (ioLock) {
            boolean changed = entries.removeIf(predicate);
            if (changed && file != null) {
                persistSnapshotLocked("discardIf");
            }
        }
    }

    /** 全清（午夜 rollover 的有界性出口）：内存清空 + 文件重写为空。 */
    public void clearAll() {
        synchronized (ioLock) {
            entries.clear();
            if (file != null) {
                persistSnapshotLocked("clearAll");
            }
        }
    }

    /**
     * 全量重写快照到磁盘。<b>必须已持 ioLock</b>（全部写入口 record/discard/discardIf/
     * clearAll 都在各自临界区内调用）。失败降级：内存不动、SEVERE 一条、
     * 返回 false —— 内存镜像是权威的进程内状态，文件是它的持久化投影，
     * 两者在失败时允许短暂不一致（重启后以文件为准 = 该墓碑丢失，见类 javadoc）。
     */
    private boolean persistSnapshotLocked(String what) {
        List<String> snapshot = new ArrayList<>(entries);
        boolean ok = AtomicFileWriter.writeDurable(file, () -> String.join("\n", snapshot)
                        + (snapshot.isEmpty() ? "" : "\n"),
                logger);
        if (!ok) {
            logger.log(Level.SEVERE,
                    "Claim settlement journal write FAILED (" + what + ") for " + file
                            + " — the tombstone is kept in MEMORY ONLY for this process."
                            + " If the process restarts before the DB ledger write succeeds,"
                            + " the same challenge day can pay out a SECOND time (N9 residual"
                            + " window). Filesystem and database are independent failure"
                            + " domains, but treat a persistent journal write failure as"
                            + " both gates being down and repair the ledger manually.");
        }
        return ok;
    }

    /**
     * 启动期加载：一行一个条目；空行跳过（半行 / 掉电残页的唯一合法形态），
     * 空行只在存在时汇总 SEVERE 一条。加载失败（读不了 / 目录不可用）= 禁用模式语义：
     * 进程内全内存工作，<b>不回写</b>本次会话的文件（避免把半可读状态覆写成看似健康的空）。
     * 刻意<b>不做任何按日期/墙钟的裁剪</b> —— 理由见类 javadoc「为什么不按日期裁剪」。
     */
    private void loadFromDisk() {
        List<String> lines;
        try {
            if (!Files.isRegularFile(file)) {
                return; // 懒创建：零欠账的服务器不会产生文件
            }
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            logger.log(Level.SEVERE, "Claim settlement journal " + file
                    + " could NOT be read — running WITHOUT cross-restart tombstones;"
                    + " duplicate payouts after restart are possible until fixed.", e);
            return;
        }
        int blank = 0;
        for (String line : lines) {
            if (line == null || line.isBlank()) {
                blank++;
                continue;
            }
            entries.add(line.trim());
        }
        if (blank > 0) {
            logger.log(Level.SEVERE, "Claim settlement journal " + file
                    + " contained " + blank + " blank line(s) — skipped (possible truncated"
                    + " write); valid entries are preserved. If payouts repeated, check the"
                    + " DB ledger against the SEVERE lines emitted around the corresponding"
                    + " dates.");
        }
    }
}
