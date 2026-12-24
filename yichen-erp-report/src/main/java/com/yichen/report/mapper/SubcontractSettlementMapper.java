package com.yichen.report.mapper;

import com.yichen.report.dto.SubcontractOrphanPayable;
import com.yichen.report.dto.SubcontractSettlementLine;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDate;
import java.util.List;

/**
 * 委外加工费结算取数（M62）：两张表 + 一张应付表，比 M61 那九张的台账轻得多。
 *
 * <p>三条硬约束：
 * <ul>
 *   <li>自定义 {@code @Select} 不带逻辑删除，{@code deleted = FALSE} 每张表手写；</li>
 *   <li><b>不要手写 tenant_id</b>——租户拦截器会自动拼；</li>
 *   <li>核销金额与已开票金额<b>都不在这里算</b>：分别走 {@code ArapService.settledMap} /
 *       {@code invoicedMap}（唯一实现）。本 Mapper 只负责「收货单 → 应付」这一层静态关系；
 *       {@code p.invoiced_amount} 取出来只用于体检项四（与重放值比），不参与计算。</li>
 * </ul>
 */
@Mapper
public interface SubcontractSettlementMapper {

    /**
     * 收货单 × 应付（截至 asOf）。
     *
     * <p>用 {@code LEFT JOIN} 而不是 {@code JOIN}：体检项一「有加工费没挂应付」正需要这类行出现，
     * 内连接会把「最该被看见的那一行」直接滤掉。
     * <p>{@code p.id AS payable_found_id} 与 {@code rc.payable_id} 分开选：
     * 前者为 NULL 说明应付已不存在（被删或 id 写错），后者为 NULL 说明本来就没生成——
     * 两者都是体检项一，但原因不同，页面文案要能分清。
     */
    @Select("SELECT rc.id AS receipt_id, rc.doc_no AS receipt_no, rc.receipt_date AS receipt_date, "
            + "s.id AS subcontract_id, s.doc_no AS subcontract_no, s.supplier_id AS supplier_id, "
            + "rc.processing_amount AS processing_amount, rc.payable_id AS payable_id, "
            + "p.id AS payable_found_id, p.doc_no AS payable_no, p.amount AS payable_amount, "
            + "p.due_date AS due_date, p.invoiced_amount AS payable_invoiced_amount "
            + "FROM pur_subcontract_receipt rc "
            + "JOIN pur_subcontract s ON s.id = rc.subcontract_id AND s.deleted = FALSE "
            + "LEFT JOIN fin_payable p ON p.id = rc.payable_id AND p.deleted = FALSE "
            + "WHERE rc.deleted = FALSE AND rc.receipt_date <= #{asOf} "
            + "ORDER BY rc.receipt_date, rc.doc_no")
    List<SubcontractSettlementLine> selectLines(@Param("asOf") LocalDate asOf);

    /**
     * 体检项二：委外加工费的应付指向的收货单不存在。
     *
     * <p>用 {@code NOT EXISTS} 而不是「先查应付再逐条 selectById」——后者在几千条时应付会打出几千条 SQL，
     * 而且拿不到 {@code deleted = FALSE} 这层过滤（收货单被逻辑删除时也算孤儿）。
     */
    @Select("SELECT p.id AS payable_id, p.doc_no AS payable_no, p.biz_id AS biz_id, p.amount AS amount "
            + "FROM fin_payable p "
            + "WHERE p.deleted = FALSE AND p.biz_type = 'SUBCONTRACT_RECEIPT' "
            + "AND COALESCE(p.biz_date, p.created_time::date) <= #{asOf} "
            + "AND NOT EXISTS (SELECT 1 FROM pur_subcontract_receipt rc "
            + "WHERE rc.id = p.biz_id AND rc.deleted = FALSE) "
            + "ORDER BY p.doc_no")
    List<SubcontractOrphanPayable> selectOrphanPayables(@Param("asOf") LocalDate asOf);
}
