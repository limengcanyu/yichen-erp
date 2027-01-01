package com.yichen.report.support;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 业务单据「族」与库存凭证的对齐规则（M57，见 {@code docs/voucher-gap-reconcile-design.md} D1）。
 *
 * <p>对账键是 {@code (族, biz_id)} 而不是裸 {@code biz_id}：不同单据族的 id 各自生成、会撞号。
 * 真机实测：不区分族时同一批数据对出 2,106.62，比真实差异 896.2 多出一倍多。
 *
 * <p>族的意义是「同一个业务单在流水侧与凭证侧叫什么」：
 * <ul>
 *   <li>生产：流水侧 {@code MES_WORK_ORDER}（完工/领料挂在工单上）、有时是 {@code MES_ISSUE}（领料单）；
 *       凭证侧是 {@code PROD_RECEIPT} / {@code PROD_ISSUE}。两侧名字不同，必须归到同一个
 *       {@link #PRODUCTION}；</li>
 *   <li>其余单据两侧同名，直接透传。</li>
 * </ul>
 *
 * <p><b>新增单据类型接记账时只改这里</b>（与 {@link TransTypeScope} 同一套路）。名字不一致而没归族的后果不是
 * 「对不上账」（恒等式照样成立），而是同一张单在报表里同时出现一条「缺凭证」和一条「多凭证」，
 * 看着像两笔错账。
 */
public final class VoucherBizFamily {

    /** 生产（流水侧工单/领料单 ↔ 凭证侧领料出库/完工入库） */
    public static final String PRODUCTION = "PRODUCTION";

    /** 成本重估（流水侧 trans_type = COST_ADJ、挂在业务单上；凭证侧 COST_ADJUST + 重估单） */
    public static final String COST_ADJUST = "COST_ADJUST";

    /** 无业务单号（手工库存修正）：流水侧 {@code biz_id} 为空、凭证侧写 0，两侧都按族汇总 */
    public static final String NO_DOC = "NO_DOC";

    /** 一个 bizType → 族。流水侧与凭证侧共用（同名类型不必登记） */
    private static final Map<String, String> ALIASES = new LinkedHashMap<>();

    /**
     * 「流水侧根本记不到单号」的族：对账时两侧一律按族汇总，不逐单。
     *
     * <p>真机实证：手工库存修正（{@code MANUAL_ADJUST}）的库存流水 {@code biz_id} 为空，
     * 而 M42 补账写出的凭证带 {@code biz_id}（{@code biz_no} 形如 {@code BACKFILL-<雪花id>}）。
     * 若按单号逐条对，同一笔业务会同时出现「无单号 1,214.12」与「无库存流水 1,320.00」两条假缺口——
     * 金额恰好差一个尾数，看着像真错账。
     */
    private static final Map<String, Boolean> KEYED_BY_DOC = new LinkedHashMap<>();

    /** 族 → 中文名（报表行显示用） */
    private static final Map<String, String> LABELS = new LinkedHashMap<>();

    static {
        ALIASES.put("MES_WORK_ORDER", PRODUCTION);
        ALIASES.put("MES_ISSUE", PRODUCTION);
        ALIASES.put("PROD_RECEIPT", PRODUCTION);
        ALIASES.put("PROD_ISSUE", PRODUCTION);

        LABELS.put(PRODUCTION, "生产领料/完工");
        LABELS.put("PURCHASE_RECEIVE", "采购入库");
        LABELS.put("PURCHASE_RETURN", "采购退货");
        LABELS.put("SALES_DELIVERY", "销售出库");
        LABELS.put("SALES_RETURN", "销售退货");
        LABELS.put("PURCHASE_SUBCONTRACT_RECEIPT", "委外收货");
        LABELS.put("INV_CHECK", "库存盘点");
        LABELS.put("MANUAL_ADJUST", "库存修正");
        LABELS.put("COST_ADJUST", "成本重估");
        LABELS.put(NO_DOC, "无业务单号");

        // 手工库存修正：流水侧不记单号，凭证侧的 BACKFILL-<id> 对不上任何流水
        KEYED_BY_DOC.put("MANUAL_ADJUST", Boolean.FALSE);
        // 成本重估：流水挂在工单/物料上、凭证挂在重估单上，两侧 id 永不相交
        KEYED_BY_DOC.put("COST_ADJUST", Boolean.FALSE);
    }

    private VoucherBizFamily() {
    }

    /** bizType → 族；未登记的同名类型原样返回（不为对账失败而报错） */
    public static String familyOf(String bizType) {
        if (bizType == null || bizType.isBlank()) {
            return NO_DOC;
        }
        return ALIASES.getOrDefault(bizType, bizType);
    }

    /**
     * 族 → 它在流水侧可能出现的全部 biz_type（M132）。
     *
     * <p>同一个工单的领料与完工在流水侧分别是 {@code MES_WORK_ORDER} 与 {@code MES_ISSUE}，
     * 重记账要按 {@code biz_id} 把两条都捞回来。台账行只带其中一个 biz_type，
     * 拿它当唯一条件会漏掉另一半（漏了那一半凭证补出来单据级仍不平）。</p>
     *
     * <p>族名本身也放进结果：同名族（{@code PURCHASE_RECEIVE} 这类）两侧 biz_type 与族名相同。</p>
     */
    public static java.util.Set<String> bizTypesOf(String family) {
        if (family == null || family.isBlank()) {
            return java.util.Set.of();
        }
        java.util.Set<String> types = new java.util.LinkedHashSet<>();
        types.add(family);
        ALIASES.forEach((bizType, fam) -> {
            if (family.equals(fam)) {
                types.add(bizType);
            }
        });
        return types;
    }

    /** 族中文名；未登记回落族码本身（页面显示原码，不隐藏） */
    public static String labelOf(String family) {
        if (family == null) {
            return null;
        }
        return LABELS.getOrDefault(family, family);
    }

    /**
     * 是否「无业务单号」。
     *
     * <p>两侧写法不同：库存流水的 {@code biz_id} 是 <b>NULL</b>（手工修正没有单据），
     * 凭证表的 {@code biz_id} 是 <b>NOT NULL</b>，只能填 0。真机若只认 null，
     * 这一族会被算成一条 1,214.12 的假缺口。
     */
    public static boolean hasNoDoc(Long bizId) {
        return bizId == null || bizId == 0L;
    }

    /**
     * 这个族能不能按单号逐条对。
     *
     * <p>不能的族（见 {@link #KEYED_BY_DOC}）两侧都按族汇总——宁可粗一档，也不要造出两条互相抵消的假缺口。
     */
    public static boolean keyedByDoc(String family) {
        return family != null && !Boolean.FALSE.equals(KEYED_BY_DOC.get(family));
    }
}
