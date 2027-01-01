package com.yichen.report.mapper;

import lombok.Data;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 存货成本报表取数（M40）。
 *
 * <p>三个注意点：
 * <ul>
 *   <li>{@code @Select} 自定义 SQL 不会自动加逻辑删除条件——{@code deleted = FALSE} 必须手写；
 *       租户条件由 {@code TenantLineInnerInterceptor} 自动拼，**不要手写 tenant_id**（写了两遍条件，值不同时静默查空）。</li>
 *   <li>时间一律 {@code COALESCE(t.trans_time, t.created_time)}：{@code trans_time} 是 V6 补的列，可空，
 *       {@code NULL < x} 求值为 NULL 会把该笔流水静默漏掉（设计文档 §6-C10）。</li>
 *   <li>金额方向靠 {@code quantity} 符号：正入负出、{@code quantity = 0} 时按 {@code cost_amount} 原样加
 *       （成本重估的差额行）。不按 {@code trans_type} 白名单判断（§6-C1）。</li>
 * </ul>
 */
@Mapper
public interface InventoryCostMapper {

    /**
     * 「未归零」的带符号金额：入 +、出 −、调金额按原符号。
     *
     * <p>只有「记账范围自检」用它——自检要回答「这一类流水本期实际发生了多少钱」，
     * 若也用归零后的表达式，{@code COST_REALIZED} 会显示 0，自检页对它就失去可观测性。
     */
    String SCOPE_AMOUNT = "CASE WHEN t.quantity &gt; 0 THEN COALESCE(t.cost_amount, 0) "
            + "WHEN t.quantity &lt; 0 THEN -COALESCE(t.cost_amount, 0) "
            + "ELSE COALESCE(t.cost_amount, 0) END";

    /**
     * 影响<b>结存</b>的带符号金额（估值表 / 明细账 / 期初 / 单据级聚合都用它）。
     *
     * <p>注意 {@code >} / {@code <} 必须写成 XML 实体——本常量会被拼进 {@code <script>} 里当作 XML 解析。
     *
     * <p><b>只进损益的类型（{@code COST_REALIZED}）一律记 0</b>（M89）：它的凭证是
     * 「借 6401 / 贷 5002」，没有 1405 分录，台账侧也没有金额载体。把它算成存货会让
     * 估值表、明细账、台账核对三处同时多出这笔钱（真机 752.1369）。
     *
     * <p><b>本表达式在仓库里有三份副本</b>（本处、{@code InvLedgerReconcileMapper}、
     * {@code ImpairmentMapper.selectMaterialStock}）。模块依赖方向决定不能直接复用，
     * 改一处必须三处同改，{@code CostRealizedFlowTest} 有用例守着。
     */
    String SIGNED_AMOUNT = "CASE WHEN t.trans_type = 'COST_REALIZED' THEN 0 ELSE (" + SCOPE_AMOUNT + ") END";

    /**
     * 当前会进总账（1405）的库存流水类型。
     *
     * <p>系统契约：采购入库、销售出库、成本重估、生产领料/完工（M41）、盘点盈亏与手工修正（M42）
     * 七类业务自动记账（M43 起含采购退货 PUR_RET，M44 起含销售退货 SALE_RET）；<b>调拨与状态转移不记账</b>——它们成对产生 ±金额、合计恒为 0，
     * 记了只是多出一堆反向凭证（设计文档 M42 §3.2）。
     *
     * <p>历史教训（AGENTS.md 坑 40）：给某类业务补记账时，如果白名单没同步加类型，
     * 补出来的凭证不会被算进 {@code bookedAmount}，报表反而更不平。
     * 同理，M41/M42 上线前的历史流水没有凭证，纳入白名单会让它们看起来「已记账」而 1405 没多，
     * 必须先跑对应补账接口：{@code POST /finance/production/backfill}（M41）、
     * {@code POST /finance/stock-adjust/backfill}（M42）。
     */
    String BOOKED_TRANS_TYPES = com.yichen.report.support.TransTypeScope.BOOKED_SQL;

    /** 不记账（中性）类型：调拨一对 + 六种状态转移，见 {@code TransTypeScope} */
    String NEUTRAL_TRANS_TYPES = com.yichen.report.support.TransTypeScope.NEUTRAL_SQL;

    /**
     * 库存期初的流水类型（与 {@code StockOpeningService.TRANS_TYPE} 同值）。
     *
     * <p><b>它不在 {@link #BOOKED_TRANS_TYPES} 里，而且不能加进去</b>：期初库存单不出凭证，
     * 总账那侧的存货期初由期初凭证承担，{@code openingGlBalance} 已经把它扣掉；
     * 若再把期初流水算成「已记账」，同一笔钱会被计两次（AGENTS.md 坑 40/47）。
     */
    String OPENING_TRANS_TYPE = "'OPENING_IN'";

    /**
     * 存货科目编码的 SQL 字面量（M57 缺口对账用；{@code @Select} 只接受编译期常量）。
     *
     * <p>业务口径的唯一出处是 {@code StockOpeningGlAdapter.STOCK_SUBJECTS}（1403 原材料 + 1405 库存商品），
     * 这里是它的字面量副本，由 {@code VoucherGapTest} 断言两者一致——改了一处而忘了另一处会当场红。
     */
    String STOCK_SUBJECT_SQL = "'1403','1405'";

    /**
     * 期初累计：[最早的流水, beforeTime) 区间的数量与带符号金额。
     * 不从台账倒推——移动加权每步都做过 4 位舍入，历史单价不可复现。
     */
    @Select("<script>"
            + "SELECT COALESCE(SUM(t.quantity), 0) AS qty, "
            + "COALESCE(SUM(" + SIGNED_AMOUNT + "), 0) AS amount, "
            + "COALESCE(SUM(CASE WHEN t.trans_type IN (" + BOOKED_TRANS_TYPES + ") "
            + "THEN " + SIGNED_AMOUNT + " ELSE 0 END), 0) AS booked_amount "
            + "FROM inv_transaction t "
            + "WHERE t.deleted = FALSE AND t.material_id = #{materialId} "
            + "AND COALESCE(t.trans_time, t.created_time) &lt; #{beforeTime} "
            + "<if test='warehouseId != null'>AND t.warehouse_id = #{warehouseId} </if>"
            + "<if test='batchNo != null'>AND t.batch_no = #{batchNo} </if>"
            + "</script>")
    OpeningRow selectOpening(@Param("materialId") Long materialId,
                             @Param("warehouseId") Long warehouseId,
                             @Param("batchNo") String batchNo,
                             @Param("beforeTime") LocalDateTime beforeTime);

    /**
     * 区间内流水（半开区间 [fromTime, toTime)），按业务时间 + id 升序。
     * 多取一行用于判断是否超过上限，调用方据此提示缩小日期范围。
     */
    @Select("<script>"
            + "SELECT t.id AS id, "
            + "COALESCE(t.trans_time, t.created_time) AS trans_time, "
            + "t.doc_no AS doc_no, t.trans_type AS trans_type, t.biz_type AS biz_type, "
            + "t.biz_no AS biz_no, t.quantity AS quantity, COALESCE(t.cost_amount, 0) AS cost_amount, "
            + "t.stock_status AS stock_status, t.quality_status AS quality_status, t.remark AS remark "
            + "FROM inv_transaction t "
            + "WHERE t.deleted = FALSE AND t.material_id = #{materialId} "
            + "AND COALESCE(t.trans_time, t.created_time) &gt;= #{fromTime} "
            + "AND COALESCE(t.trans_time, t.created_time) &lt; #{toTime} "
            + "<if test='warehouseId != null'>AND t.warehouse_id = #{warehouseId} </if>"
            + "<if test='batchNo != null'>AND t.batch_no = #{batchNo} </if>"
            + "ORDER BY COALESCE(t.trans_time, t.created_time), t.id "
            + "LIMIT #{limit}"
            + "</script>")
    List<TxRow> selectLines(@Param("materialId") Long materialId,
                            @Param("warehouseId") Long warehouseId,
                            @Param("batchNo") String batchNo,
                            @Param("fromTime") LocalDateTime fromTime,
                            @Param("toTime") LocalDateTime toTime,
                            @Param("limit") int limit);

    /**
     * 截至 toTime 的结存聚合（物料 × 仓库 × 批次）。
     * 不加 {@code HAVING}：已发完的批次（{@code total_qty=0}）也要返回，由调用方挡在表格外但计入汇总。
     * 否则「已发完批次里只有出库凭证、没有入库」这类历史差异会让 totalAmount 与 bookedAmount 口径错位。
     */
    @Select("<script>"
            + "SELECT t.material_id AS material_id, t.warehouse_id AS warehouse_id, t.batch_no AS batch_no, "
            + "COALESCE(SUM(CASE WHEN t.stock_status IS NULL OR t.stock_status = 'UNRESTRICTED' "
            + "THEN t.quantity ELSE 0 END), 0) AS qty, "
            + "COALESCE(SUM(CASE WHEN t.stock_status = 'QC' THEN t.quantity ELSE 0 END), 0) AS qc_qty, "
            + "COALESCE(SUM(CASE WHEN t.stock_status = 'BLOCKED' THEN t.quantity ELSE 0 END), 0) AS blocked_qty, "
            + "COALESCE(SUM(t.quantity), 0) AS total_qty, "
            + "COALESCE(SUM(COALESCE(t.cost_amount, 0)), 0) AS amount_raw, "
            + "COALESCE(SUM(" + SIGNED_AMOUNT + "), 0) AS amount, "
            + "COALESCE(SUM(CASE WHEN t.trans_type IN (" + BOOKED_TRANS_TYPES + ") "
            + "THEN " + SIGNED_AMOUNT + " ELSE 0 END), 0) AS booked_amount, "
            + "COALESCE(SUM(CASE WHEN t.trans_type IN (" + NEUTRAL_TRANS_TYPES + ") "
            + "THEN " + SIGNED_AMOUNT + " ELSE 0 END), 0) AS neutral_amount, "
            + "COALESCE(SUM(CASE WHEN t.trans_type NOT IN (" + BOOKED_TRANS_TYPES + ") "
            + "AND t.trans_type NOT IN (" + NEUTRAL_TRANS_TYPES + ") "
            + "AND t.trans_type &lt;&gt; " + OPENING_TRANS_TYPE + " "
            + "THEN " + SIGNED_AMOUNT + " ELSE 0 END), 0) AS unbooked_amount, "
            // M54：期初库存单独成列。它既不是「本期入库」（不进白名单）、也不该算「未记账」——
            // 期初凭证已经承担了总账那一侧，混进 unbooked 会让报表长期显示「期初那笔没记账」
            + "COALESCE(SUM(CASE WHEN t.trans_type = " + OPENING_TRANS_TYPE + " "
            + "THEN " + SIGNED_AMOUNT + " ELSE 0 END), 0) AS opening_amount "
            + "FROM inv_transaction t "
            + "WHERE t.deleted = FALSE "
            + "AND COALESCE(t.trans_time, t.created_time) &lt; #{toTime} "
            + "<if test='warehouseId != null'>AND t.warehouse_id = #{warehouseId} </if>"
            + "<if test='materialId != null'>AND t.material_id = #{materialId} </if>"
            + "GROUP BY t.material_id, t.warehouse_id, t.batch_no "
            + "ORDER BY SUM(" + SIGNED_AMOUNT + ") DESC, t.material_id"
            + "</script>")
    List<ValuationAggRow> selectValuation(@Param("toTime") LocalDateTime toTime,
                                          @Param("warehouseId") Long warehouseId,
                                          @Param("materialId") Long materialId);

    /**
     * 记账范围自检（M56 D5）：按 {@code trans_type} 聚合区间内的笔数/数量/带符号金额。
     * 口径是<b>流量</b>（[from, to)），与估值表的时点口径刻意不同参数（避免一个字段两个口径）。
     *
     * <p>金额用 {@link #SCOPE_AMOUNT} 而<b>不是</b> {@link #SIGNED_AMOUNT}：自检要看见
     * 「只进损益」那类流水实际发生了多少钱（M89），归零后它会显示 0，自检对它失去意义。
     */
    @Select("<script>"
            + "SELECT t.trans_type AS trans_type, COUNT(*) AS line_count, "
            + "COALESCE(SUM(t.quantity), 0) AS qty, "
            + "COALESCE(SUM(" + SCOPE_AMOUNT + "), 0) AS amount "
            + "FROM inv_transaction t "
            + "WHERE t.deleted = FALSE "
            + "AND COALESCE(t.trans_time, t.created_time) &gt;= #{fromTime} "
            + "AND COALESCE(t.trans_time, t.created_time) &lt; #{toTime} "
            + "<if test='warehouseId != null'>AND t.warehouse_id = #{warehouseId} </if>"
            + "GROUP BY t.trans_type "
            + "ORDER BY t.trans_type"
            + "</script>")
    List<TransScopeAggRow> selectTransScope(@Param("fromTime") LocalDateTime fromTime,
                                            @Param("toTime") LocalDateTime toTime,
                                            @Param("warehouseId") Long warehouseId);

    /**
     * 流水的单据级聚合（M57）：已记账流水按 {@code (biz_type, biz_id)} 汇总带符号金额。
     *
     * <p>只用 {@link #BOOKED_TRANS_TYPES}——中性（调拨/状态转移）与期初本来就不出凭证，
     * 放进来会造出批量假缺口（M56 §8、本设计 D3）。
     *
     * <p>族映射<b>不在这里做</b>：SQL 里再写一份「MES_WORK_ORDER 属于生产」就会有两份规则。
     * 这里按原样分组，由 {@code VoucherBizFamily} 在 Java 侧归并。
     */
    @Select("<script>"
            + "SELECT t.biz_type AS biz_type, t.biz_id AS biz_id, "
            + "BOOL_OR(t.trans_type = 'COST_ADJ') AS cost_adj, "
            + "MAX(t.biz_no) AS biz_no, COUNT(*) AS line_count, "
            + "COALESCE(SUM(" + SIGNED_AMOUNT + "), 0) AS amount "
            + "FROM inv_transaction t "
            + "WHERE t.deleted = FALSE "
            + "AND t.trans_type IN (" + BOOKED_TRANS_TYPES + ") "
            + "AND COALESCE(t.trans_time, t.created_time) &lt; #{toTime} "
            // 成本重估必须单独成组：它在流水侧挂在工单/物料上（biz_type 是业务单类型），
            // 凭证侧却挂在「成本重估单」上（COST_ADJUST + 重估单 id）。两组 id 永不相交，
            // 混在业务单里会同时造出「缺凭证」与「无库存流水」一对假缺口（真机 −3.7 那笔）
            + "GROUP BY t.biz_type, t.biz_id, CASE WHEN t.trans_type = 'COST_ADJ' THEN TRUE ELSE FALSE END"
            + "</script>")
    List<InvDocAggRow> selectInvDocAgg(@Param("toTime") LocalDateTime toTime);

    /**
     * 凭证的单据级聚合（M57）：只取存货科目的行，按 {@code (biz_type, biz_id)} 汇总。
     *
     * <p>三个口径点：
     * <ul>
     *   <li>{@code status = 'POSTED'} 才计入 {@code posted_amount}，{@code VOID} 单独成列——
     *       「凭证作废了、库存没回滚」是真错账，必须能看见（真机 7 张 514.5）；</li>
     *   <li>排除期初凭证 {@code OPENING}：它的存货金额由 {@code openingGlBalance} 单独承担，
     *       混进来会让缺口多出整整一个期初（AGENTS.md 坑 75）；</li>
     *   <li>自定义 SQL 不带逻辑删除，{@code v.deleted} 与 {@code l.deleted} 都要手写。</li>
     *   <li>跳过 {@code biz_id < 0} 的<b>墓碑凭证</b>（M131 重记账时把已作废的原凭证腾坑到负数段）：它是
     *       同一张单的旧凭证，算进来会与重记账后的新凭证凑成「作废 −120 + 无库存流水 +120」一对假缺口。</li>
     * </ul>
     */
    @Select("<script>"
            + "SELECT v.biz_type AS biz_type, v.biz_id AS biz_id, "
            + "MAX(v.biz_no) AS biz_no, MAX(v.status) AS status, "
            + "COUNT(DISTINCT v.id) AS voucher_count, "
            + "STRING_AGG(DISTINCT v.doc_no, ',') AS voucher_nos, "
            + "COALESCE(SUM(CASE WHEN v.status = 'POSTED' "
            + "THEN l.debit_amount - l.credit_amount ELSE 0 END), 0) AS posted_amount, "
            + "COALESCE(SUM(CASE WHEN v.status = 'VOID' "
            + "THEN l.debit_amount - l.credit_amount ELSE 0 END), 0) AS void_amount "
            + "FROM fin_voucher v JOIN fin_voucher_line l ON l.voucher_id = v.id "
            + "WHERE v.deleted = FALSE AND l.deleted = FALSE "
            + "AND l.subject_code IN (" + STOCK_SUBJECT_SQL + ") "
            + "AND v.biz_type &lt;&gt; 'OPENING' "
            // biz_id = 0 是「无业务单号」族（手工修正凭证），要保留；只有负数才是墓碑
            + "AND v.biz_id &gt;= 0 "
            + "AND v.voucher_date &lt;= #{asOf} "
            + "GROUP BY v.biz_type, v.biz_id"
            + "</script>")
    List<VoucherDocAggRow> selectVoucherDocAgg(@Param("asOf") LocalDate asOf);

    /**
     * 单据级「这张单涉及哪些流水类型」（M132）：缺口重记账的模板按（族 + 流水类型）匹配。
     *
     * <p>为什么不在 {@code selectInvDocAgg} 里带出来：那个查询已经把「成本重估」单独成组，
     * 再按 trans_type 分组会把同组金额拆散，破坏 M57 的对账口径。这里只读类型、不算金额。</p>
     *
     * <p>{@code biz_id <> 0} 是硬条件：{@code biz_id} 为空的流水（手工修正）摊不回单据，
     * 模板匹配对它们没有意义。</p>
     */
    @Select("<script>"
            + "SELECT t.biz_type AS biz_type, t.biz_id AS biz_id, t.trans_type AS trans_type "
            + "FROM inv_transaction t "
            + "WHERE t.deleted = FALSE "
            + "AND t.trans_type IN (" + BOOKED_TRANS_TYPES + ") "
            + "AND t.biz_id IS NOT NULL AND t.biz_id &lt;&gt; 0 "
            + "AND COALESCE(t.trans_time, t.created_time) &lt; #{toTime} "
            + "GROUP BY t.biz_type, t.biz_id, t.trans_type"
            + "</script>")
    List<DocTransTypeRow> selectDocTransTypes(@Param("toTime") LocalDateTime toTime);

    @Data
    class DocTransTypeRow {
        private String bizType;
        private Long bizId;
        private String transType;
    }

    @Data
    class InvDocAggRow {
        private String bizType;
        private Long bizId;
        /** 该组是否「成本重估」流水（trans_type = COST_ADJ），见 selectInvDocAgg 注释 */
        private Boolean costAdj;
        private String bizNo;
        private Long lineCount;
        private BigDecimal amount;
    }

    @Data
    class VoucherDocAggRow {
        private String bizType;
        private Long bizId;
        private String bizNo;
        private String status;
        private Long voucherCount;
        private String voucherNos;
        private BigDecimal postedAmount;
        private BigDecimal voidAmount;
    }

    @Data
    class TransScopeAggRow {
        private String transType;
        private Long lineCount;
        private BigDecimal qty;
        private BigDecimal amount;
    }

    @Data
    class OpeningRow {
        private BigDecimal qty;
        private BigDecimal amount;
    }

    @Data
    class TxRow {
        private Long id;
        private LocalDateTime transTime;
        private String docNo;
        private String transType;
        private String bizType;
        private String bizNo;
        private BigDecimal quantity;
        private BigDecimal costAmount;
        private String stockStatus;
        private String qualityStatus;
        private String remark;
    }

    @Data
    class ValuationAggRow {
        private Long materialId;
        private Long warehouseId;
        private String batchNo;
        private BigDecimal qty;
        private BigDecimal qcQty;
        private BigDecimal blockedQty;
        private BigDecimal totalQty;
        /** 无方向的金额累加（仅供参考，比方向累加更容易看出「出库金额被重复计」这类错误） */
        private BigDecimal amountRaw;
        /** 带符号金额累加 = 结存金额 */
        private BigDecimal amount;
        /** 其中已经进总账的部分（采购入库 / 销售出库 / 成本重估） */
        private BigDecimal bookedAmount;
        /** 其中不记账（中性）的部分：调拨 + 状态转移，成对出现、净额恒 0（M56） */
        private BigDecimal neutralAmount;
        /** 其中应记未记的部分：未登记的新类型也在这里（M56，保守口径） */
        private BigDecimal unbookedAmount;
        /** 其中属于库存期初的部分（M54；既不进 booked，也不算未记账） */
        private BigDecimal openingAmount;
    }
}
