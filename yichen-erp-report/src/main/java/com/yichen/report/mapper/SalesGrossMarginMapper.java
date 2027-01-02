package com.yichen.report.mapper;

import com.yichen.report.dto.SalesGrossMarginLine;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDate;
import java.util.List;

/**
 * 销售毛利取数（M140，设计见 {@code docs/sales-gross-margin-design.md}）。
 *
 * <p>手写 SQL 不写 tenant_id：租户拦截器会给 {@code @Select} 自动补条件（与
 * {@code SalesPriceAgreementMapper}、{@code SalesCloseCheckMapper} 同口径）。</p>
 *
 * <p><b>出库行与退货行分成两条 SQL，不 UNION</b>：两条各自的主表不同，拦截器解析表名补租户条件时
 * 一条 UNION 里的多张表容易只补到第一张——分开写既有语义，也避免这个陷阱。</p>
 */
@Mapper
public interface SalesGrossMarginMapper {

    String COLS = "       d.delivery_id AS docId, h.doc_no AS docNo, h.delivery_date AS bizDate, "
            + "       h.customer_id AS customerId, c.code AS customerCode, c.name AS customerName, "
            + "       d.material_id AS materialId, m.code AS materialCode, m.name AS materialName, "
            + "       fr.salesman_id AS salesmanId, COALESCE(u.real_name, u.username) AS salesmanName, "
            + "       oi.price_source AS priceSource, ";

    /**
     * 已审核销售出库行（收入确认点，设计 D1）。
     *
     * <p>{@code cost} 的三段取值是这张表的关键（D2）：</p>
     * <ol>
     *   <li>{@code cost_amount} 有值 → 直接用（M44 起出库审核时回写，跨批出库是各批成本之和）</li>
     *   <li>为 NULL（M44 之前的历史行）→ 按库存流水同单据同物料的 {@code SALE_OUT} 成本合计兜底</li>
     *   <li>兜底也查不到 → 保持 NULL = 「不知道」，由 Service 计入 {@code costMissing}，<b>不当 0</b></li>
     * </ol>
     *
     * <p>{@code COALESCE} 是短路的：只有第一参为 NULL 的行才执行子查询，正常数据不付这个代价。</p>
     *
     * <p>业务员取 {@code fin_receivable.salesman_id}（M84 D4「报表唯一口径」），不 join 订单头——
     * 否则同一笔出库在账龄表与毛利表里会归到两个人。</p>
     *
     * <p><b>本查询只读，绝不在 GET 里回写 {@code cost_amount}</b>：{@code SalesReturnService} 兜底后会回写
     * （退货要留痕），报表回写会让并发刷新互相覆盖、{@code updated_time} 被刷新刷脏。</p>
     */
    @Select("SELECT " + COLS
            + "       d.quantity AS qty, COALESCE(d.net_amount, d.amount, 0) AS revenue, "
            + "       COALESCE(d.cost_amount, ("
            + "           SELECT SUM(t.cost_amount) FROM inv_transaction t "
            + "            WHERE t.deleted = FALSE AND t.trans_type = 'SALE_OUT' "
            + "              AND t.biz_type = 'SALES_DELIVERY' AND t.biz_id = d.delivery_id "
            + "              AND t.material_id = d.material_id)) AS cost "
            + "  FROM sales_delivery_item d "
            + "  JOIN sales_delivery h ON h.id = d.delivery_id AND h.deleted = FALSE AND h.status = 'APPROVED' "
            + "  LEFT JOIN base_customer c ON c.id = h.customer_id AND c.deleted = FALSE "
            + "  LEFT JOIN base_material m ON m.id = d.material_id AND m.deleted = FALSE "
            + "  LEFT JOIN sales_order_item oi ON oi.id = d.order_item_id AND oi.deleted = FALSE "
            + "  LEFT JOIN fin_receivable fr ON fr.biz_type = 'SALES_DELIVERY' AND fr.biz_id = d.delivery_id "
            + "       AND fr.deleted = FALSE "
            + "  LEFT JOIN sys_user u ON u.id = fr.salesman_id "
            + " WHERE d.deleted = FALSE AND h.delivery_date BETWEEN #{from} AND #{to}")
    List<SalesGrossMarginLine> outboundLines(@Param("from") LocalDate from, @Param("to") LocalDate to);

    /**
     * 已审核销售退货行，数量/金额/成本一律取负（设计 D3）。
     *
     * <p>维度跟着**原出库单**走（客户、业务员、价格来源）：退货冲的就是那笔收入与那张应收，
     * 只冲收入不冲成本会让毛利凭空涨一截，维度飘到别处则会把某个客户的毛利冲成负数。</p>
     *
     * <p>退货行 {@code cost_amount} 是 {@code NOT NULL DEFAULT 0}，审核时已按原出库成本摊出（V53:50），
     * 所以这里不做 NULL 兜底：<b>0 就是真 0</b>，与出库行的「NULL = 不知道」是两种语义。</p>
     */
    @Select("SELECT rh.id AS docId, rh.doc_no AS docNo, rh.return_date AS bizDate, "
            + "       dh.customer_id AS customerId, c.code AS customerCode, c.name AS customerName, "
            + "       r.material_id AS materialId, m.code AS materialCode, m.name AS materialName, "
            + "       fr.salesman_id AS salesmanId, COALESCE(u.real_name, u.username) AS salesmanName, "
            + "       oi.price_source AS priceSource, "
            + "       -r.quantity AS qty, -COALESCE(r.net_amount, r.amount, 0) AS revenue, "
            + "       -COALESCE(r.cost_amount, 0) AS cost "
            + "  FROM sales_return_item r "
            + "  JOIN sales_return rh ON rh.id = r.return_id AND rh.deleted = FALSE AND rh.status = 'APPROVED' "
            + "  JOIN sales_delivery_item di ON di.id = r.delivery_item_id AND di.deleted = FALSE "
            + "  JOIN sales_delivery dh ON dh.id = di.delivery_id AND dh.deleted = FALSE "
            + "  LEFT JOIN base_customer c ON c.id = dh.customer_id AND c.deleted = FALSE "
            + "  LEFT JOIN base_material m ON m.id = r.material_id AND m.deleted = FALSE "
            + "  LEFT JOIN sales_order_item oi ON oi.id = di.order_item_id AND oi.deleted = FALSE "
            + "  LEFT JOIN fin_receivable fr ON fr.biz_type = 'SALES_DELIVERY' AND fr.biz_id = di.delivery_id "
            + "       AND fr.deleted = FALSE "
            + "  LEFT JOIN sys_user u ON u.id = fr.salesman_id "
            + " WHERE r.deleted = FALSE AND rh.return_date BETWEEN #{from} AND #{to}")
    List<SalesGrossMarginLine> returnLines(@Param("from") LocalDate from, @Param("to") LocalDate to);
}
