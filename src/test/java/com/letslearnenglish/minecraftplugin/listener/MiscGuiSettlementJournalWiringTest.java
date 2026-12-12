package com.letslearnenglish.minecraftplugin.listener;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * N9（行为挑战同构缺陷）的接线 lint：{@code MiscGUIListener} 的三处 journal 接线与
 * {@code AdminCommandHandler} 的一行清理必须存在、且位置正确。
 *
 * <p>仿 {@code DailyChallengeLedgerFailureTest.joinAlsoRetries} / N10 lint 的源码断言模式
 * （读 {@code src/main} 真文件、锚点定位）。行为侧由
 * {@code InMemoryStateDurabilityTest.N9PendingClaimLedger} 与
 * {@code ClaimSettlementJournalTest} 覆盖；本类钉的是<b>接线形状</b>：
 *
 * <p><b>变异判别</b>：删掉任意一处接线（闸门析取 / WRITE_FAILED 的 record / prune 的
 * discardIf / reset 链的 resetSettlementDebt）→ 对应断言红。
 */
@DisplayName("N9 接线：行为挑战 journal 的四处接线（源码 lint）")
class MiscGuiSettlementJournalWiringTest {

    /** 定位 src/main/java（cwd 漂移安全，与既有 lint 同款上溯）。 */
    private static Path srcRoot() {
        Path direct = Paths.get("src", "main", "java");
        if (Files.isDirectory(direct)) {
            return direct;
        }
        Path p = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        while (p != null) {
            Path candidate = p.resolve("src").resolve("main").resolve("java");
            if (Files.isDirectory(candidate)) {
                return candidate;
            }
            p = p.getParent();
        }
        return fail("找不到 src/main/java —— lint 无法读源码");
    }

    private static String sourceOf(String... path) {
        Path file = srcRoot();
        for (String part : path) {
            file = file.resolve(part);
        }
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return fail("读取 " + file.toAbsolutePath() + " 失败喵：" + e.getMessage());
        }
    }

    /** 从 {@code open} 找配对的 {@code closeCh}，返回下标或 -1。 */
    private static int findMatching(String s, int open, char openCh, char closeCh) {
        if (open < 0 || open >= s.length() || s.charAt(open) != openCh) {
            return -1;
        }
        int depth = 0;
        for (int i = open; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == openCh) {
                depth++;
            } else if (c == closeCh) {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    /** 按签名截方法体（含花括号）；签名必须唯一。 */
    private static String methodBody(String src, String signature) {
        int sig = src.indexOf(signature);
        assertTrue(sig >= 0, "源码中找不到方法签名「" + signature + "」喵 —— 锚点漂移，"
                + "请同步本 lint。");
        assertTrue(src.indexOf(signature, sig + 1) < 0,
                "方法签名「" + signature + "」出现多次，无法唯一定位喵。");
        int brace = src.indexOf('{', sig + signature.length());
        assertTrue(brace >= 0, "方法签名之后找不到左花括号喵。");
        int end = findMatching(src, brace, '{', '}');
        assertTrue(end >= 0, "方法体没有配对结束喵。");
        return src.substring(brace, end + 1);
    }

    @Test
    @DisplayName("闸门 / WRITE_FAILED 的 record / prune 的 discardIf / reset 链的清理，四处俱在")
    void journalWiringIsComplete() {
        String listener = sourceOf("com", "letslearnenglish", "minecraftplugin", "listener",
                "MiscGUIListener.java");
        String claimBody = methodBody(listener,
                "private void claimBehavioralChallenge(Player player, int idx)");

        // 接线 1：领取闸门必须含 journal 析取（只加析取，N10 lint 的 paidButUnmarked.contains
        // 判据仍在 —— 本断言在它之上追加 journal 一路）。
        assertTrue(claimBody.contains("getBehavioralClaimJournal().isSettled(claimKey)"),
                "claimBehavioralChallenge 的领取闸门缺 journal 析取喵 —— 删掉它，进程重启后"
                        + "「钱已到账、台账未落」的格子按钮重新可点，玩家可二次领取（N9 行为挑战侧复发）。\n"
                        + "实测方法体：\n" + claimBody.strip());
        // 闸门顺序钉死：journal 析取不得取代内存判定（内存 miss 仍要被检查）。
        int memoryGate = claimBody.indexOf("paidButUnmarked.contains(claimKey)");
        int journalGate = claimBody.indexOf("getBehavioralClaimJournal().isSettled(claimKey)");
        assertTrue(memoryGate >= 0 && memoryGate < journalGate,
                "闸门里 journal 析取必须跟在 paidButUnmarked.contains 之后喵（同一 if 的析取顺序"
                        + "即短路顺序；内存判据消失会让本 lint 之前的 N10 契约先红）");

        // 接线 2：WRITE_FAILED 分支内必须 record 墓碑 —— add 与 record 必须成对（护栏与
        // 它的跨重启载体）。
        int writeFailed = claimBody.indexOf("case WRITE_FAILED");
        int addIdx = claimBody.indexOf("paidButUnmarked.add(claimKey)");
        assertTrue(writeFailed >= 0 && addIdx > writeFailed,
                "WRITE_FAILED 分支或 paidButUnmarked.add 的位置漂移喵，请同步本 lint。");
        int recordIdx = claimBody.indexOf("getBehavioralClaimJournal().record(claimKey)");
        assertTrue(recordIdx > addIdx,
                "WRITE_FAILED 分支缺 journal.record(claimKey) 喵 —— 没有墓碑落盘，"
                        + "闸门只在内存里活一个进程，重启即失效（接线 1 形同虚设）。\n"
                        + "实测方法体：\n" + claimBody.strip());

        // 接线 3：prune 清理段必须按同款判据裁 journal（跨天条目消化出口）。
        String pruneBody = methodBody(listener,
                "private void prunePaidButUnmarkedForNewDay(LocalDate today)");
        assertTrue(pruneBody.contains("getBehavioralClaimJournal()"),
                "prunePaidButUnmarkedForNewDay 缺 journal 的裁剪接线喵 —— 跨天墓碑无人消化，"
                        + "journal 文件只增不减（paidButUnmarked 的 N10 缺陷在 journal 上复刻）。"
                        + "\n实测方法体：\n" + pruneBody.strip());
        assertTrue(pruneBody.contains("endsWith(\"|\" + today)")
                        || pruneBody.contains("endsWith(\"|\"+today)"),
                "journal 的裁剪判据必须与 paidButUnmarked 同款（endsWith(\"|\" + today)）喵 —— "
                        + "判据分叉会让两侧条目的生命周期不一致。\n实测方法体：\n" + pruneBody.strip());

        // 接线 4：/lea reset 链在 resetPlayer 与 deletePlayerData 之间清该玩家墓碑。
        String admin = sourceOf("com", "letslearnenglish", "minecraftplugin", "core", "manager",
                "AdminCommandHandler.java");
        int resetCall = admin.indexOf("getDailyChallengeManager().resetPlayer(playerId)");
        int deleteCall = admin.indexOf("deletePlayerData(playerId)");
        assertTrue(resetCall > 0 && deleteCall > resetCall,
                "AdminCommandHandler 的 reset 链锚点漂移喵（resetPlayer → deletePlayerData 的"
                        + "既有顺序被改动？），请同步本 lint。");
        int debtCall = admin.indexOf("resetSettlementDebt(playerId)");
        assertTrue(debtCall > resetCall && debtCall < deleteCall,
                "reset 链缺 behavioralClaimJournal.resetSettlementDebt(playerId) 喵，"
                        + "或它不在 resetPlayer 与 deletePlayerData 之间喵 —— reset 删掉的台账行"
                        + "会被陈旧墓碑挡住（玩家当天领不到奖），时序纪律也要求内存清理先于删表。\n"
                        + "实测 resetCall=" + resetCall + "，debtCall=" + debtCall
                        + "，deleteCall=" + deleteCall);
    }

    /** 空源码守卫的镜像自检（防「在空处通过」）：锚点必须真的框到内容。 */
    @Test
    @DisplayName("自检：锚点框到的方法体非空且含宿主方法名（门禁不会静默失效）")
    void anchorsFrameRealBodies() {
        String listener = sourceOf("com", "letslearnenglish", "minecraftplugin", "listener",
                "MiscGUIListener.java");
        String claimBody = methodBody(listener,
                "private void claimBehavioralChallenge(Player player, int idx)");
        assertTrue(claimBody.contains("markClaimedOrFail"),
                "claimBehavioralChallenge 的方法体提取失效喵（不含任何已知内部符号）—— "
                        + "本类的全部断言都建立在它之上");
        String admin = sourceOf("com", "letslearnenglish", "minecraftplugin", "core", "manager",
                "AdminCommandHandler.java");
        assertTrue(admin.contains("resetPlayerData"),
                "AdminCommandHandler 源码读取失效喵");
    }
}
