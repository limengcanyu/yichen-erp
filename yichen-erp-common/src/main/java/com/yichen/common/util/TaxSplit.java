package com.yichen.common.util;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 价税分离（M144，增值税一期）。
 *
 * <p>全系统金额是「价税合计」口径（{@code amount} = 供应商/客户开的含税总额），所以拆分是
 * <b>价内拆分</b>：先倒算不含税金额 {@code net = round(amount / (1 + rate), 4)}，再用
 * {@code tax = amount − net} 得到税额。这样 {@code net + tax} 恒等于 {@code amount}——
 * 若改用 {@code tax = round(amount × rate)}，会留下 1 分尾差，凭证借贷不平（与坑 35 同源：
 * 金额必须先能对上，再谈记哪一侧）。</p>
 *
 * <p>历史行为 {@code null}（V108 之前的入库、应付）必须走 {@link #ofRow} 兜底：
 * 「税 0、净额 = 合计」，不能当 0 元处理，也不能让 {@code null} 漏到报表里。</p>
 *
 * <p>本类只做算术，不查库、不校验业务合法性——税率是否允许由调用的服务决定
 * （同坑 245：共用组件只放纯计算）。</p>
 */
public final class TaxSplit {

    /** 金额列精度：全库金额统一 DECIMAL(18,4) */
    private static final int SCALE = 4;
    private static final BigDecimal ONE = BigDecimal.ONE;
    /** 税率上限：100%（超过视为参数错误，不做静默夹取） */
    private static final BigDecimal MAX_RATE = BigDecimal.ONE;

    private TaxSplit() {
    }

    /**
     * 价内拆分：{@code amount} 是含税总额。
     *
     * @param amount 含税金额（null 视为 0）
     * @param rate   税率（null 视为 0；0.1300 = 13%）
     * @return 净额与税额，两者之和恒等于规范化后的 {@code amount}
     */
    public static Split of(BigDecimal amount, BigDecimal rate) {
        BigDecimal gross = nz(amount).setScale(SCALE, RoundingMode.HALF_UP);
        BigDecimal r = nz(rate);
        if (r.signum() < 0 || r.compareTo(MAX_RATE) > 0) {
            throw new IllegalArgumentException("税率必须在 0~1 之间：" + r.toPlainString());
        }
        if (r.signum() == 0 || gross.signum() == 0) {
            return new Split(gross, BigDecimal.ZERO.setScale(SCALE, RoundingMode.HALF_UP));
        }
        BigDecimal net = gross.divide(ONE.add(r), SCALE, RoundingMode.HALF_UP);
        return new Split(net, gross.subtract(net));
    }

    /**
     * 历史行兜底：{@code net}/{@code tax} 任一为 null（V108 之前的数据）时返回「税 0、净额 = 合计」。
     * <p>两个都非空时照原值返回，但会校验 {@code net + tax == amount}——对不上说明写入点自己拆错了（D10 的数据面）。
     */
    public static Split ofRow(BigDecimal amount, BigDecimal net, BigDecimal tax) {
        BigDecimal gross = nz(amount).setScale(SCALE, RoundingMode.HALF_UP);
        if (net == null || tax == null) {
            return new Split(gross, BigDecimal.ZERO.setScale(SCALE, RoundingMode.HALF_UP));
        }
        BigDecimal n = net.setScale(SCALE, RoundingMode.HALF_UP);
        BigDecimal t = tax.setScale(SCALE, RoundingMode.HALF_UP);
        if (n.add(t).compareTo(gross) != 0) {
            throw new IllegalStateException("价税分离不一致：净额 " + n.toPlainString()
                    + " + 税额 " + t.toPlainString() + " ≠ 合计 " + gross.toPlainString());
        }
        return new Split(n, t);
    }

    /** 税率取值：null / 负数 → 0（物料未维护税率 = 不征税，不拦业务） */
    public static BigDecimal rateOf(BigDecimal rate) {
        BigDecimal r = nz(rate);
        return r.signum() < 0 ? BigDecimal.ZERO : r;
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    /**
     * 价外拆分（M146）：{@code net} 是<b>不含税</b>金额，税额另加。
     *
     * <p>{@code tax = round(net × rate, 4)}，调用方把合计写成 {@code net + tax}，
     * 于是 {@code net + tax == amount} 仍然恒成立（与价内同一条不变量，坑 35/42）。</p>
     *
     * <p>与 {@link #of} 的分工由 {@link TaxMode} 决定：价内是「已知含税总额倒算净额」（带一次除法），
     * 价外是「已知净额正算税额」（不带除法，因此 {@code net} 与 {@code qty × price} 精确相等）。</p>
     *
     * @param net  不含税金额（null 视为 0）
     * @param rate 税率（null 视为 0；0.1300 = 13%）
     * @return 净额与税额，净额原样返回，税额按 4 位四舍五入
     */
    public static Split ofExclusive(BigDecimal net, BigDecimal rate) {
        BigDecimal n = nz(net).setScale(SCALE, RoundingMode.HALF_UP);
        BigDecimal r = nz(rate);
        if (r.signum() < 0 || r.compareTo(MAX_RATE) > 0) {
            throw new IllegalArgumentException("税率必须在 0~1 之间：" + r.toPlainString());
        }
        if (r.signum() == 0 || n.signum() == 0) {
            return new Split(n, BigDecimal.ZERO.setScale(SCALE, RoundingMode.HALF_UP));
        }
        return new Split(n, n.multiply(r).setScale(SCALE, RoundingMode.HALF_UP));
    }

    /** 拆分结果：不含税金额 + 税额 */
    public record Split(BigDecimal net, BigDecimal tax) {
        public boolean hasTax() {
            return tax != null && tax.signum() > 0;
        }
    }
}
