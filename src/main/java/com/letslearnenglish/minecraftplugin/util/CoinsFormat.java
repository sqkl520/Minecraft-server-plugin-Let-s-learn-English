package com.letslearnenglish.minecraftplugin.util;

import java.util.Locale;

/**
 * 金币流水的「分 → 显示」唯一换算点（D6 修复）。
 *
 * <p>金币流水自 D6 改为以<b>分</b>存储（1 元 = 100 分），全仓所有显示层
 * （GUI 榜单、PAPI 占位符、统计面板之外的游戏内文本）都从这里取渲染值，
 * 不允许各消费点自己写 {@code / 100} 或字符串拼接 —— 换算口径散落必然漂移。
 *
 * <h2>格式规则</h2>
 * <ul>
 *   <li>整元（{@code cents % 100 == 0}）→ 无小数点：{@code 4200 → "42"}。
 *       与旧版（存元时代）的整元输出<b>逐字节一致</b>，默认配置下玩家的
 *       计分板/榜单宽度零变化；</li>
 *   <li>亚元 → {@code Locale.ROOT} 下定宽两位小数：{@code 60 → "0.60"}、
 *       {@code 4250 → "42.50"}。两位小数恒定（不用 {@code stripTrailingZeros}——
 *       那会让 "42.50" 与 "42.5" 宽度抖动，计分板会跳）。</li>
 * </ul>
 *
 * <h2>单位契约</h2>
 * <p>入参是<b>非负分值</b>。写侧 {@code adjustCoins} 对 {@code <= 0} 早退不落库，
 * 故库内值恒非负；读侧失败折 0 的调用方传 {@code 0} 也合法（返回 {@code "0"}）。
 * 本方法不接受负数语义的渲染（负数金额没有显示场景），传负数属调用方 bug，
 * 不做防御性翻转——掩盖比抛出更糟。
 */
public final class CoinsFormat {

    private CoinsFormat() {
        // 纯静态工具类，禁止实例化
    }

    /**
     * 把库内的分值渲染成玩家可读的金币字符串。
     *
     * @param cents 库内累计金币（<b>非负分</b>，1 元 = 100 分）
     * @return 整元无小数（{@code "42"}），亚元定宽两位小数（{@code "0.60"}、{@code "42.50"}）
     */
    public static String displayCents(long cents) {
        if (cents < 0) {
            // 契约：库内值恒非负（写侧 cents <= 0 早退不落库、迁移回填 COALESCE ×100
            // 也非负）。出现负数是调用方 bug —— 按 javadoc 的承诺让它可见，
            // 绝不静默渲染 "0.-1" 这类破碎文本（掩盖比抛出更糟）。
            throw new IllegalArgumentException("negative cents: " + cents);
        }
        if (cents % 100 == 0) {
            // 整元：与旧版存元时代的输出逐字节一致（4200 → "42"）。
            return String.valueOf(cents / 100);
        }
        // 亚元：定宽两位小数。Locale.ROOT 保证小数点恒为 '.'（默认 Locale 在
        // 德语/法语环境会输出逗号，第三方插件解析会静默得 0——R22-D11 的教训）。
        return String.format(Locale.ROOT, "%d.%02d", cents / 100, cents % 100);
    }
}
