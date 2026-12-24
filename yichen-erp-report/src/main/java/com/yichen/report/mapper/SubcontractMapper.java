package com.yichen.report.mapper;

import com.yichen.report.dto.SubcontractLedgerRow;
import com.yichen.report.dto.SubcontractLedgerSummary;
import com.yichen.report.dto.SubcontractOutsideLine;
import com.yichen.report.dto.SubcontractOutsideRow;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDate;
import java.util.List;

/**
 * 委外台账取数（M61）：只读聚合 M60 的九张表。
 *
 * <p>四条硬约束：
 * <ul>
 *   <li>自定义 {@code @Select} 不带逻辑删除，{@code deleted = FALSE} 必须每张表手写；</li>
 *   <li>**不要手写 tenant_id**——`TenantLineInnerInterceptor` 会自动拼，写两遍条件不同时静默查空；</li>
 *   <li>聚合一律用「按 {@code subcontract_id} 分组」的派生表 LEFT JOIN，不要在 Java 里逐单查子表（N+1）；</li>
 *   <li>在外金额表达式与 {@code SubcontractService.buildView} 必须逐字一致，{@link #OUTSIDE_EXPR} 是唯一出处。</li>
 * </ul>
 */
@Mapper
public interface SubcontractMapper {

    /**
     * 在供应商处的料 = 已发料 − 已转出组件成本 − 已退料，负数归零（与 M60 {@code buildView} 同式）。
     * <p><b>必须是字面量常量</b>：{@code @Select} 只接受编译期常量，用 {@code String.format()} 拼出来的
     * 不是常量，注解会直接编译失败。
     */
    String OUTSIDE_SQL = "GREATEST(COALESCE(isu.issued_amount, 0) - COALESCE(rcv.comp_amount, 0) "
            + "- COALESCE(ret.returned_amount, 0), 0)";

    /**
     * 九张表的聚合骨架。三个派生表各自按 {@code subcontract_id} 先 GROUP BY，避免与单头 join 后行数放大。
     * <p>{@code GREATEST} 在 PostgreSQL 里忽略 NULL（全 NULL 才返 NULL），所以四个日期可以直接塞进去；
     * 委外日期是 NOT NULL，因此结果一定非空。
     */
    String AGG_JOINS = " FROM pur_subcontract s "
            + "LEFT JOIN (SELECT subcontract_id AS sid, SUM(quantity) AS ordered_qty, SUM(received_qty) AS received_qty "
            + "FROM pur_subcontract_item WHERE deleted = FALSE GROUP BY subcontract_id) it ON it.sid = s.id "
            + "LEFT JOIN (SELECT subcontract_id AS sid, SUM(total_cost_amount) AS issued_amount, "
            + "MAX(issue_date) AS last_date FROM pur_subcontract_issue WHERE deleted = FALSE "
            + "GROUP BY subcontract_id) isu ON isu.sid = s.id "
            + "LEFT JOIN (SELECT subcontract_id AS sid, SUM(component_cost_amount) AS comp_amount, "
            + "SUM(processing_amount) AS proc_amount, MAX(receipt_date) AS last_date "
            + "FROM pur_subcontract_receipt WHERE deleted = FALSE GROUP BY subcontract_id) rcv ON rcv.sid = s.id "
            + "LEFT JOIN (SELECT subcontract_id AS sid, SUM(total_cost_amount) AS returned_amount, "
            + "MAX(return_date) AS last_date FROM pur_subcontract_return WHERE deleted = FALSE "
            + "GROUP BY subcontract_id) ret ON ret.sid = s.id ";

    /** 台账公共筛选条件。 */
    String LEDGER_WHERE = " WHERE s.deleted = FALSE "
            + "<if test='keyword != null and keyword != \"\"'>"
            + "AND (s.doc_no LIKE CONCAT('%', #{keyword}, '%') OR s.remark LIKE CONCAT('%', #{keyword}, '%')) </if>"
            + "<if test='supplierId != null'>AND s.supplier_id = #{supplierId} </if>"
            + "<if test='status != null and status != \"\"'>AND s.status = #{status} </if>"
            + "<if test='from != null'>AND s.subcontract_date &gt;= #{from} </if>"
            + "<if test='to != null'>AND s.subcontract_date &lt;= #{to} </if>"
            + "<if test='onlyOpen'>AND s.status IN ('SUBMITTED', 'APPROVED') </if>"
            + "<if test='hasOutside'>AND " + OUTSIDE_SQL + " &gt; 0 </if>";

    /**
     * 台账分页取数。
     * <p>排序两层：**已关单但还挂着在外料的顶到最前**（这类最需要人工处理，D7），
     * 其余按委外日期倒序。不依赖 SELECT 别名参与排序（PG 只在裸列名时认别名）。
     */
    @Select("<script>"
            + "SELECT s.id AS id, s.doc_no AS doc_no, s.supplier_id AS supplier_id, "
            + "s.subcontract_date AS subcontract_date, s.status AS status, "
            + "s.total_processing_amount AS total_processing_amount, "
            + "COALESCE(it.ordered_qty, 0) AS ordered_qty, COALESCE(it.received_qty, 0) AS received_qty, "
            + "COALESCE(isu.issued_amount, 0) AS issued_amount, "
            + "COALESCE(rcv.comp_amount, 0) AS received_component_amount, "
            + "COALESCE(rcv.proc_amount, 0) AS accrued_processing_amount, "
            + "COALESCE(ret.returned_amount, 0) AS returned_amount, "
            + OUTSIDE_SQL + " AS outside_amount, "
            + "GREATEST(isu.last_date, rcv.last_date, ret.last_date, s.subcontract_date) AS last_move_date "
            + AGG_JOINS + LEDGER_WHERE
            + "ORDER BY CASE WHEN s.status = 'CLOSED' AND " + OUTSIDE_SQL + " &gt; 0 THEN 0 ELSE 1 END, "
            + "s.subcontract_date DESC, s.doc_no DESC "
            + "LIMIT #{limit} OFFSET #{offset}"
            + "</script>")
    List<SubcontractLedgerRow> selectLedgerRows(@Param("keyword") String keyword,
                                                @Param("supplierId") Long supplierId,
                                                @Param("status") String status,
                                                @Param("from") LocalDate from,
                                                @Param("to") LocalDate to,
                                                @Param("onlyOpen") boolean onlyOpen,
                                                @Param("hasOutside") boolean hasOutside,
                                                @Param("limit") int limit,
                                                @Param("offset") int offset);

    @Select("<script>"
            + "SELECT COUNT(*) FROM pur_subcontract s "
            + "LEFT JOIN (SELECT subcontract_id AS sid, SUM(total_cost_amount) AS issued_amount "
            + "FROM pur_subcontract_issue WHERE deleted = FALSE GROUP BY subcontract_id) isu ON isu.sid = s.id "
            + "LEFT JOIN (SELECT subcontract_id AS sid, SUM(component_cost_amount) AS comp_amount "
            + "FROM pur_subcontract_receipt WHERE deleted = FALSE GROUP BY subcontract_id) rcv ON rcv.sid = s.id "
            + "LEFT JOIN (SELECT subcontract_id AS sid, SUM(total_cost_amount) AS returned_amount "
            + "FROM pur_subcontract_return WHERE deleted = FALSE GROUP BY subcontract_id) ret ON ret.sid = s.id "
            + LEDGER_WHERE
            + "</script>")
    long countLedger(@Param("keyword") String keyword,
                     @Param("supplierId") Long supplierId,
                     @Param("status") String status,
                     @Param("from") LocalDate from,
                     @Param("to") LocalDate to,
                     @Param("onlyOpen") boolean onlyOpen,
                     @Param("hasOutside") boolean hasOutside);

    /**
     * 台账合计：**跟筛选的全量合计**（不含分页），与页面表格下方那行「合计」一致（坑 64）。
     * 损耗与「已关单仍有在外」两个计数在这里一起算，避免前端再发一次请求。
     */
    @Select("<script>"
            + "SELECT COUNT(*) AS doc_count, "
            + "COALESCE(SUM(COALESCE(it.ordered_qty, 0)), 0) AS ordered_qty, "
            + "COALESCE(SUM(COALESCE(it.received_qty, 0)), 0) AS received_qty, "
            + "COALESCE(SUM(s.total_processing_amount), 0) AS processing_total, "
            + "COALESCE(SUM(COALESCE(isu.issued_amount, 0)), 0) AS issued_amount, "
            + "COALESCE(SUM(COALESCE(rcv.comp_amount, 0)), 0) AS received_component_amount, "
            + "COALESCE(SUM(COALESCE(ret.returned_amount, 0)), 0) AS returned_amount, "
            + "COALESCE(SUM(" + OUTSIDE_SQL + "), 0) AS outside_amount, "
            + "COALESCE(SUM(CASE WHEN COALESCE(it.received_qty, 0) &gt;= COALESCE(it.ordered_qty, 0) "
            + "AND " + OUTSIDE_SQL + " &gt; 0 THEN " + OUTSIDE_SQL + " ELSE 0 END), 0) AS loss_amount, "
            + "COUNT(CASE WHEN s.status = 'CLOSED' AND " + OUTSIDE_SQL + " &gt; 0 THEN 1 END) AS closed_with_outside_count "
            + AGG_JOINS + LEDGER_WHERE
            + "</script>")
    SubcontractLedgerSummary selectLedgerSummary(@Param("keyword") String keyword,
                                                 @Param("supplierId") Long supplierId,
                                                 @Param("status") String status,
                                                 @Param("from") LocalDate from,
                                                 @Param("to") LocalDate to,
                                                 @Param("onlyOpen") boolean onlyOpen,
                                                 @Param("hasOutside") boolean hasOutside);

    /**
     * 按供应商汇总在外物资（截至 {@code asOf}）。
     * <p>**按 asOf 截断**：只看 {@code issue_date/receipt_date/return_date <= asOf} 的子单，
     * 这样「查上月末的在外余额」能回到当时的数（与 M50 账龄要「按流水重放」同一条线）。
     * 分组前先按单算，再按供应商聚合——账龄分档必须落在「按单的最后变动日」上，不能落在供应商聚合值上。
     */
    @Select("<script>"
            + "SELECT t.supplier_id AS supplier_id, SUM(t.outside) AS outside_amount, COUNT(*) AS doc_count, "
            + "MIN(t.subcontract_date) AS earliest_date, MIN(t.last_date) AS earliest_move_date, "
            + "MAX(t.last_date) AS last_move_date, MAX(CAST(#{asOf} AS DATE) - t.last_date) AS max_days_outside, "
            + "SUM(CASE WHEN CAST(#{asOf} AS DATE) - t.last_date &lt;= 30 THEN t.outside ELSE 0 END) AS bucket0to30, "
            + "SUM(CASE WHEN CAST(#{asOf} AS DATE) - t.last_date &gt; 30 "
            + "AND CAST(#{asOf} AS DATE) - t.last_date &lt;= 60 THEN t.outside ELSE 0 END) AS bucket31to60, "
            + "SUM(CASE WHEN CAST(#{asOf} AS DATE) - t.last_date &gt; 60 "
            + "AND CAST(#{asOf} AS DATE) - t.last_date &lt;= 90 THEN t.outside ELSE 0 END) AS bucket61to90, "
            + "SUM(CASE WHEN CAST(#{asOf} AS DATE) - t.last_date &gt; 90 THEN t.outside ELSE 0 END) AS bucket_over90 "
            + "FROM (SELECT s.id AS id, s.supplier_id AS supplier_id, s.subcontract_date AS subcontract_date, "
            + "GREATEST(isu.last_date, rcv.last_date, ret.last_date, s.subcontract_date) AS last_date, "
            + "GREATEST(COALESCE(isu.issued_amount, 0) - COALESCE(rcv.comp_amount, 0) "
            + "- COALESCE(ret.returned_amount, 0), 0) AS outside "
            + "FROM pur_subcontract s "
            + "LEFT JOIN (SELECT subcontract_id AS sid, SUM(total_cost_amount) AS issued_amount, "
            + "MAX(issue_date) AS last_date FROM pur_subcontract_issue "
            + "WHERE deleted = FALSE AND issue_date &lt;= #{asOf} GROUP BY subcontract_id) isu ON isu.sid = s.id "
            + "LEFT JOIN (SELECT subcontract_id AS sid, SUM(component_cost_amount) AS comp_amount, "
            + "MAX(receipt_date) AS last_date FROM pur_subcontract_receipt "
            + "WHERE deleted = FALSE AND receipt_date &lt;= #{asOf} GROUP BY subcontract_id) rcv ON rcv.sid = s.id "
            + "LEFT JOIN (SELECT subcontract_id AS sid, SUM(total_cost_amount) AS returned_amount, "
            + "MAX(return_date) AS last_date FROM pur_subcontract_return "
            + "WHERE deleted = FALSE AND return_date &lt;= #{asOf} GROUP BY subcontract_id) ret ON ret.sid = s.id "
            + "WHERE s.deleted = FALSE) t "
            + "WHERE t.outside &gt; 0 "
            + "GROUP BY t.supplier_id "
            + "ORDER BY SUM(t.outside) DESC"
            + "</script>")
    List<SubcontractOutsideRow> selectOutsideBySupplier(@Param("asOf") LocalDate asOf);

    /** 某供应商下还挂着在外料的单（最多 200 行，最老的排前面）。 */
    @Select("<script>"
            + "SELECT t.id AS subcontract_id, t.doc_no AS doc_no, t.subcontract_date AS subcontract_date, "
            + "t.status AS status, t.issued_amount AS issued_amount, "
            + "t.received_component_amount AS received_component_amount, t.returned_amount AS returned_amount, "
            + "t.outside AS outside_amount, t.last_date AS last_move_date, "
            + "CAST(#{asOf} AS DATE) - t.last_date AS days_outside "
            + "FROM (SELECT s.id AS id, s.doc_no AS doc_no, s.supplier_id AS supplier_id, "
            + "s.subcontract_date AS subcontract_date, s.status AS status, "
            + "COALESCE(isu.issued_amount, 0) AS issued_amount, COALESCE(rcv.comp_amount, 0) AS received_component_amount, "
            + "COALESCE(ret.returned_amount, 0) AS returned_amount, "
            + "GREATEST(isu.last_date, rcv.last_date, ret.last_date, s.subcontract_date) AS last_date, "
            + "GREATEST(COALESCE(isu.issued_amount, 0) - COALESCE(rcv.comp_amount, 0) "
            + "- COALESCE(ret.returned_amount, 0), 0) AS outside "
            + "FROM pur_subcontract s "
            + "LEFT JOIN (SELECT subcontract_id AS sid, SUM(total_cost_amount) AS issued_amount, "
            + "MAX(issue_date) AS last_date FROM pur_subcontract_issue "
            + "WHERE deleted = FALSE AND issue_date &lt;= #{asOf} GROUP BY subcontract_id) isu ON isu.sid = s.id "
            + "LEFT JOIN (SELECT subcontract_id AS sid, SUM(component_cost_amount) AS comp_amount, "
            + "MAX(receipt_date) AS last_date FROM pur_subcontract_receipt "
            + "WHERE deleted = FALSE AND receipt_date &lt;= #{asOf} GROUP BY subcontract_id) rcv ON rcv.sid = s.id "
            + "LEFT JOIN (SELECT subcontract_id AS sid, SUM(total_cost_amount) AS returned_amount, "
            + "MAX(return_date) AS last_date FROM pur_subcontract_return "
            + "WHERE deleted = FALSE AND return_date &lt;= #{asOf} GROUP BY subcontract_id) ret ON ret.sid = s.id "
            + "WHERE s.deleted = FALSE AND s.supplier_id = #{supplierId}) t "
            + "WHERE t.outside &gt; 0 "
            + "ORDER BY t.last_date, t.doc_no "
            + "LIMIT 200"
            + "</script>")
    List<SubcontractOutsideLine> selectOutsideLines(@Param("supplierId") Long supplierId,
                                                    @Param("asOf") LocalDate asOf);

    /** 是否有任何委外单（区分空态与「1408 有余额却没单据」，D12）。 */
    @Select("SELECT COUNT(*) FROM pur_subcontract WHERE deleted = FALSE")
    long countAny();
}
