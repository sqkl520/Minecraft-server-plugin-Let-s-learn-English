package com.letslearnenglish.minecraftplugin.data.repository;

import com.letslearnenglish.minecraftplugin.data.DatabaseManager;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * player_data 的轻量读侧仓储：名字 ↔ UUID 目录查询，以及单列统计读取。
 *
 * <p>本类只搬 SQL 与参数绑定；日期边界/时区换算、业务判定、异常语义仍留在调用方。
 * 名字回落的业务规则（如报告里"在线名 → 库内名 → uuid 前 8 位"的优先级）、
 * 三级查找中的 Bukkit 在线/名册分支、tab 补全的缓存策略均不在本类。
 *
 * <p>锁纪律（E-04 正确范式）：所有方法在 {@code synchronized (connectionLock)} 内
 * 取连接并执行语句，连接引用不跨出锁。方法内部不调用 {@code setAutoCommit}
 * （连接级状态，会破坏外层事务）。
 *
 * <p>异常语义按调用方分别保留：
 * <ul>
 *   <li>{@link #resolveUuidByName} / {@link #findNamesByPrefix}：读失败记 WARNING
 *       并返回 {@code null} / 空列表（AdminCommandHandler 的既有契约，
 *       "找不到"仍以 null 表达，不改成 Optional）。</li>
 *   <li>{@link #findLongestStreakIfKnown}：读失败记 WARNING 并返回 {@code null}
 *       （三态「未知」——调用方 LLEPapiExpansion 据此发空串并靠 15s 负缓存限频，
 *       不再把「读不到」伪装成「确实为 0」。本条即原 {@code findLongestStreak}
 *       静默 0 语义的墓碑：那个静默 0 正是 PAPI 连击峰值假数的产地，已删除，
 *       唯一调用点同批切换到三态版）。</li>
 * </ul>
 *
 * <p>线程模型：方法同步阻塞在调用线程；调用方各自决定线程（AdminCommandHandler
 * 在命令主线程，LLEPapiExpansion 在任意线程），本类不新增线程切换。
 *
 * <p>生命周期（R6-E）：表前缀<b>不</b>在构造时快照，而是每次拼 SQL 时现读
 * {@link DatabaseManager#getTablePrefix()}。理由见
 * {@code ReportRepository} 类 javadoc 的"生命周期"段：{@code tablePrefix} 是可变字段，
 * 重连时 {@code initialize()} 会按当前配置重写，构造期快照会导致本类与
 * {@code DatabaseManager} 指向两套不同的表。调用方仍须在 {@code initialize()} 之后
 * 构造本类。
 */
public class PlayerDirectoryRepository {

    private final DatabaseManager db;
    private final Logger logger;

    /**
     * @param db     数据库管理器（连接、连接锁、表前缀的唯一来源）
     * @param logger 插件日志器（失败降级时记 WARNING；调用方传 {@code plugin.getLogger()}）
     */
    public PlayerDirectoryRepository(DatabaseManager db, Logger logger) {
        this.db = db;
        this.logger = logger;
    }

    /**
     * R6-E：现读表前缀，不在构造期快照（见类 javadoc 的"生命周期"段）。
     */
    private String prefix() {
        return db.getTablePrefix();
    }

    /**
     * 按 player_name 精确查 player_data.uuid（不含 Bukkit 在线/名册回落——
     * 那是调用方的三级查找）。
     *
     * @param playerName 玩家名（精确匹配，大小写按库内排序规则）
     * @return 查到的 UUID；无行、SQL 失败或库内 uuid 非法均返回 {@code null}
     */
    public UUID resolveUuidByName(String playerName) {
        String sql = "SELECT uuid FROM " + prefix()
                + "player_data WHERE player_name = ?";
        synchronized (db.getConnectionLock()) {
            try (PreparedStatement stmt = db.getConnection().prepareStatement(sql)) {
                stmt.setString(1, playerName);
                try (ResultSet rs = stmt.executeQuery()) {
                    if (rs.next()) {
                        return UUID.fromString(rs.getString("uuid"));
                    }
                }
            } catch (SQLException | IllegalArgumentException e) {
                logger.log(Level.WARNING,
                        "Failed to lookup player UUID: " + playerName, e);
            }
        }
        return null;
    }

    /**
     * 按前缀查 player_data.player_name（DISTINCT，最多 {@code limit} 条）。
     * 空行/空白名字在结果侧过滤（与原实现一致）。
     *
     * @param prefix 已输入前缀（空串 = 全量前缀）
     * @param limit  最大返回条数
     * @return 名字列表（无命中或读失败返回空列表，永不为 null）
     */
    /**
     * Tab 补全用：按玩家名前缀查。
     *
     * <p><b>R13-T2：前缀里的 LIKE 元字符必须转义。</b>Minecraft 用户名允许下划线
     * （`_` 是 LIKE 的单字符通配符），星号虽不合法但命令层未必拦。原实现直接
     * {@code prefix + "%"}，于是玩家输入 {@code a_} 会匹配到 {@code ab} / {@code a1} /
     * {@code ac} —— 补全列表里冒出一堆与输入无关的名字，而操作者以为是插件坏了。
     * 现按 {@code ESCAPE '!'} 转义 {@code ! % _} 三个字符。
     *
     * <p><b>R-16（数据层审计 F-D6）：转义符从反斜杠改成 {@code !}，这是双后端可移植性的
     * 硬要求，不是风格选择。</b>原写法 {@code ESCAPE '\\'}（Java 源码两个反斜杠 → 运行时
     * SQL 文本 {@code ESCAPE '\'}，<b>一个</b>反斜杠）只在 SQLite 上成立：
     * <ul>
     *   <li><b>SQLite</b> 不处理字符串字面量里的反斜杠，{@code '\'} 就是一个单字符，合法；</li>
     *   <li><b>MySQL</b>（默认 {@code sql_mode}）把反斜杠当<i>字面量转义符</i>，
     *       {@code '\'} 里那个反斜杠把收尾引号转义掉了 → 字面量没有闭合 → <b>整条语句
     *       解析失败</b>。异常被本方法末尾的 {@code catch (SQLException)} 吞成空列表，
     *       于是 MySQL 后端的 {@code /lea <tab>} 玩家名补全<b>永远返回空</b>且没有报错。</li>
     * </ul>
     *
     * <p><b>为什么不是把反斜杠写成 SQL 文本里两个</b>（即 Java 源码四个）：实测
     * sqlite-jdbc 3.45.1.0 直接拒绝 —— {@code ESCAPE expression must be a single
     * character}。SQLite 要求 ESCAPE 表达式<b>恰好一个字符</b>，两字符反斜杠在 SQLite 上
     * 是硬错误；而它在 MySQL 的 {@code NO_BACKSLASH_ESCAPES} 模式下又会退回"两字符"而同样
     * 非法。<b>没有任何反斜杠写法能同时满足两个后端</b>。
     *
     * <p>换成 {@code !} 后两边都无反斜杠字面量歧义（{@code !} 在 SQL 字符串字面量里没有
     * 特殊含义，也不受 {@code NO_BACKSLASH_ESCAPES} 影响），Minecraft 用户名
     * （{@code [A-Za-z0-9_]}）本身不含 {@code !}，所以前缀里出现 {@code !} 只可能来自
     * 非法的命令行输入，仍旧按字面处理即可。
     *
     * @param prefix 已输入前缀（空串 = 全量前缀）
     * @param limit  最大返回条数
     * @return 名字列表（无命中或读失败返回空列表，永不为 null）
     */
    public List<String> findNamesByPrefix(String prefix, int limit) {
        List<String> names = new ArrayList<>();
        // R-16：ESCAPE '!' 与 escapeLike() 是成对契约，改一个必须改另一个。
        String sql = "SELECT DISTINCT player_name FROM " + prefix()
                + "player_data WHERE player_name IS NOT NULL"
                + " AND player_name LIKE ? ESCAPE '!' LIMIT ?";
        synchronized (db.getConnectionLock()) {
            try (PreparedStatement stmt = db.getConnection().prepareStatement(sql)) {
                stmt.setString(1, escapeLike(prefix) + "%");
                stmt.setInt(2, limit);
                try (ResultSet rs = stmt.executeQuery()) {
                    while (rs.next()) {
                        String name = rs.getString("player_name");
                        if (name != null && !name.isBlank()) {
                            names.add(name);
                        }
                    }
                }
            } catch (SQLException e) {
                logger.log(Level.WARNING,
                        "Failed to query known player names for tab completion", e);
            }
        }
        return names;
    }

    /**
     * 转义 LIKE 模式里的元字符（配合 SQL 里的 {@code ESCAPE '!'}）。
     *
     * <p><b>R-16：转义符是 {@code !}，不是反斜杠。</b>原因见
     * {@link #findNamesByPrefix(String, int)} 的 javadoc —— 反斜杠在 MySQL 默认
     * {@code sql_mode} 下是字面量转义符，{@code ESCAPE '\'} 会让整条语句解析失败，
     * 而 SQLite 又只接受恰好一个字符的 ESCAPE，两边没有交集。{@code !} 在双方言里都
     * 无反斜杠歧义。
     *
     * <p><b>转义符本身必须最先转义</b>，否则 {@code "!_"} 会被二次转义成
     * {@code "!!_"} 而把下划线又放出来（顺序写反是这个函数唯一容易错的地方）。
     * 三条 {@code replace} 的先后顺序是契约：{@code !} → {@code !!} 必须最先做，
     * 否则后两步新产生的 {@code !} 会被它再翻倍一次。
     */
    private static String escapeLike(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        return raw.replace("!", "!!")
                .replace("%", "!%")
                .replace("_", "!_");
    }

    /**
     * 读 player_data.longest_streak（答题会话连击峰值，只增不减）——三态版。
     *
     * <p><b>为什么必须是三态</b>：本方法取代已删除的两态版
     * {@code findLongestStreak}（静默 SQLException 返回 0）。原版把「读失败」与
     * 「确实为 0」折叠成同一个值，PAPI 的 {@code %lle_longest_streak%} 据此在
     * 计分板上发布「看起来可信的假 0」。现在：有行 → {@code rs.getInt}；
     * 无行 → {@code 0}（<b>已确认</b>没有记录，是结论不是猜测）；
     * {@code SQLException} → 记 WARNING（消息含限频依据）后返回 {@code null}，
     * 调用方发「未知」信号（空串）并落 15s 负缓存 —— 每桶至多 15 秒重读一次，
     * 不会因 PAPI 每秒被调多次而刷屏。
     *
     * <p>SQL / 锁纪律与被删除的两态版逐字一致：同一条
     * {@code player_data.longest_streak} 单列 SELECT，
     * {@code synchronized (db.getConnectionLock())} 内取连接，连接引用不跨出锁，
     * 表前缀现读（见类 javadoc 生命周期段）。
     *
     * @param playerId 玩家 UUID
     * @return 已确认的库内连击峰值（无行 = 0）；读失败返回 {@code null}（未知）
     */
    public Integer findLongestStreakIfKnown(UUID playerId) {
        String column = "longest_streak";
        String sql = "SELECT " + column + " FROM " + prefix() + "player_data WHERE uuid = ?";
        synchronized (db.getConnectionLock()) {
            try (PreparedStatement stmt = db.getConnection().prepareStatement(sql)) {
                stmt.setString(1, playerId.toString());
                try (ResultSet rs = stmt.executeQuery()) {
                    if (rs.next()) {
                        return rs.getInt(column);
                    }
                }
            } catch (SQLException e) {
                logger.log(Level.WARNING,
                        "Failed to read longest_streak for " + playerId
                                + " — PAPI side treats this as unknown (empty string);"
                                + " the 15s negative cache keeps this read at most once per"
                                + " bucket per 15 seconds",
                        e);
                return null;
            }
        }
        return 0;
    }
}
