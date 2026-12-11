package com.letslearnenglish.minecraftplugin.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@link CoinsFormat#displayCents} 的格式契约（D6 修复的显示层收口）。
 *
 * <p>两个方向都钉死：
 * <ul>
 *   <li><b>整元输出与旧版逐字节一致</b>（{@code 4200 → "42"}）—— 默认配置下
 *       玩家计分板/榜单宽度零变化，这是「不劣化」的验收线；</li>
 *   <li><b>亚元定宽两位小数</b>（{@code 60 → "0.60"}）—— 刻意不用
 *       {@code stripTrailingZeros}：那会让 "42.50" 与 "42.5" 宽度抖动。</li>
 * </ul>
 */
@DisplayName("D6 — CoinsFormat.displayCents：分 → 显示的唯一换算点")
class CoinsFormatTest {

    @Test
    @DisplayName("整元：4200 → \"42\"（与旧版逐字节一致）")
    void wholeCoinRendersWithoutDecimals() {
        assertEquals("42", CoinsFormat.displayCents(4200L),
                "整元输出必须与旧版（存元时代）逐字节一致 —— 这是「默认配置不劣化」的验收线");
        assertEquals("100", CoinsFormat.displayCents(10000L),
                "五笔整币合计（10+15+20+25+30 元）的榜单显示");
        assertEquals("5000", CoinsFormat.displayCents(500_000L),
                "COINS_5000 目标值的整元显示");
    }

    @Test
    @DisplayName("零：0 → \"0\"")
    void zeroRendersAsPlainZero() {
        assertEquals("0", CoinsFormat.displayCents(0L),
                "读失败折 0 / 从未发币的玩家看到 \"0\"，不是 \"0.00\"");
    }

    @Test
    @DisplayName("亚元：60 → \"0.60\"（D6 的正主场景：原缺陷里丢失的那笔钱）")
    void subCoinRendersWithTwoFixedDecimals() {
        assertEquals("0.60", CoinsFormat.displayCents(60L),
                "三次 0.20 元的 lifetime 合计 —— 修复前它显示 \"0\"（钱消失了）");
        assertEquals("0.20", CoinsFormat.displayCents(20L),
                "单笔 0.20 元（日限截断产物）");
        assertEquals("0.01", CoinsFormat.displayCents(1L),
                "最小非零分值（PAPI presentCents(1L) 的期望）");
        assertEquals("0.07", CoinsFormat.displayCents(7L));
        assertEquals("0.42", CoinsFormat.displayCents(42L));
    }

    @Test
    @DisplayName("混合：4250 → \"42.50\"、9999 → \"99.99\"（定宽两位，不 strip 尾零）")
    void trailingZeroIsKept() {
        assertEquals("42.50", CoinsFormat.displayCents(4250L),
                "42.50 必须保持两位 —— stripTrailingZeros 会抖动成 \"42.5\"，计分板宽度不稳");
        assertEquals("99.99", CoinsFormat.displayCents(9999L));
        assertEquals("12.05", CoinsFormat.displayCents(1205L),
                "分位含前导零（.05 不是 .5）");
    }

    @Test
    @DisplayName("单位换算语义：1 元 = 100 分（大数不抖动）")
    void yuanCentsRatioHolds() {
        assertEquals("250", CoinsFormat.displayCents(25_000L),
                "迁移场景：老库 250 元 → 25000 分 → 显示 \"250\"");
        assertEquals("1.20", CoinsFormat.displayCents(120L),
                "默认配置的 review-multiplier 组合（10 × 1.2 = 12 元）");
    }

    @Test
    @DisplayName("负数是调用方 bug：抛 IllegalArgumentException，绝不渲染破碎文本")
    void negativeInputIsCallerBug() {
        // 负分没有显示场景；String.format("%d.%02d", -1, -2) 会产出 "-1.-2"
        // 这类破碎文本 —— 实现按 javadoc 契约抛出让它可见，而不是悄悄渲染。
        assertThrows(IllegalArgumentException.class, () -> CoinsFormat.displayCents(-1L),
                "-1 分必须抛 IllegalArgumentException（javadoc 的非负契约）");
        assertThrows(IllegalArgumentException.class, () -> CoinsFormat.displayCents(-100L),
                "整元负数同样不豁免：-100 也不得渲染成 \"-1\"");
        assertThrows(IllegalArgumentException.class, () -> CoinsFormat.displayCents(Long.MIN_VALUE),
                "极端负值也不得静默渲染（变异：删掉负数守卫后本用例红）");
    }
}
