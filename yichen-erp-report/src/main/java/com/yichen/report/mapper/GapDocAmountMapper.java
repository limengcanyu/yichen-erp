package com.yichen.report.mapper;

import lombok.Data;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 多行族重记账的「单据侧金额」取值口（M134，见 {@code docs/stock-gap-rebook-multiline-design.md} D6）。
 *
 * <p>为什么 report 自己查、不走 sales / purchase 的 Service：AGENTS §3 规定业务模块之间不互相依赖，
 * report 只能靠 SQL 读。这两张表是纯只读取值，与 {@link InventoryCostMapper} 的跨表 SQL 同一套路。</p>
 *
 * <p>为什么金额必须从单据取、不能按流水重算：流水侧只有<b>一个</b>带符号金额，
 * 销售退货拆不出收入冲减、委外收货拆不出组件/加工费——重算等于让两套口径去打同一笔账。</p>
 *
 * <p>注意：{@code @Select} 不自动加逻辑删除条件（必须手写），租户条件由拦截器自动拼（<b>不要手写 tenant_id</b>）。</p>
 */
@Mapper
public interface GapDocAmountMapper {

    /** 销售退货单的金额与状态（四行凭证口金） */
    @Select("SELECT id, doc_no, status, return_date AS biz_date, total_cost, total_amount "
            + "FROM sales_return WHERE id = #{bizId} AND deleted = FALSE")
    SalesReturnAmount selectSalesReturn(@Param("bizId") Long bizId);

    /** 委外收货单的金额与状态（三行凭证口径） */
    @Select("SELECT id, doc_no, status, receipt_date AS biz_date, "
            + "component_cost_amount, processing_amount, total_amount "
            + "FROM pur_subcontract_receipt WHERE id = #{bizId} AND deleted = FALSE")
    SubcontractReceiptAmount selectSubcontractReceipt(@Param("bizId") Long bizId);

    @Data
    class SalesReturnAmount {
        private Long id;
        private String docNo;
        private String status;
        private LocalDate bizDate;
        /** 退货成本合计（凭证：借 1405 / 贷 6401） */
        private BigDecimal totalCost;
        /** 退货收入合计（凭证：借 6001 / 贷 1122） */
        private BigDecimal totalAmount;
    }

    @Data
    class SubcontractReceiptAmount {
        private Long id;
        private String docNo;
        private String status;
        private LocalDate bizDate;
        /** 组件成本（凭证：贷 1408，料是我方的） */
        private BigDecimal componentCostAmount;
        /** 加工费（凭证：贷 2202，这才欠供应商） */
        private BigDecimal processingAmount;
        /** 成品入库成本 = 组件 + 加工费（凭证：借 1405） */
        private BigDecimal totalAmount;
    }
}
