package com.yichen.common.util;

/**
 * 价税模式（M146）：单据级「单价含税 / 不含税」的录入口径。
 *
 * <p>两种口径下的不变量是完全一致的：{@code amount} 恒为<b>价税合计</b>（含税），
 * {@code net + tax == amount}。区别只在「单价怎么解释」：</p>
 * <ul>
 *   <li>{@link #INCLUSIVE} 价内：{@code price} 是含税单价，先得 {@code amount = qty × price}，
 *       再倒算 {@code net = round(amount / (1 + r), 4)}（{@link TaxSplit#of}）</li>
 *   <li>{@link #EXCLUSIVE} 价外：{@code price} 是不含税单价，先得 {@code net = qty × price}，
 *       再算 {@code tax = round(net × r, 4)}、{@code amount = net + tax}（{@link TaxSplit#ofExclusive}）</li>
 * </ul>
 *
 * <p>为什么必须落库到行而不只存在单据头：出库/入库行继承订单行、退货行继承来源行，
 * 只存头就得每次回查上游单据，上游被改/删就断链（与 {@code tax_rate} 快照同理）。</p>
 */
public final class TaxMode {

    /** 价内：单价含税（默认，M144/M145 及全部历史数据） */
    public static final String INCLUSIVE = "INCLUSIVE";

    /** 价外：单价不含税，税额另加 */
    public static final String EXCLUSIVE = "EXCLUSIVE";

    private TaxMode() {
    }

    /**
     * 规范化用户输入：{@code null} / 空串按默认 {@link #INCLUSIVE}；
     * 大小写不敏感；其它值抛 {@link IllegalArgumentException}（由服务层翻成参数错误，不做静默兜底）。
     */
    public static String normalize(String mode) {
        if (mode == null || mode.isBlank()) {
            return INCLUSIVE;
        }
        String v = mode.trim().toUpperCase();
        if (INCLUSIVE.equals(v) || EXCLUSIVE.equals(v)) {
            return v;
        }
        throw new IllegalArgumentException("价税模式只能是含税(" + INCLUSIVE + ")或不含税(" + EXCLUSIVE + ")：" + mode);
    }

    /** 是否价外口径（{@code null} 视为价内，与 {@link #normalize} 一致） */
    public static boolean isExclusive(String mode) {
        return EXCLUSIVE.equals(normalize(mode));
    }
}
