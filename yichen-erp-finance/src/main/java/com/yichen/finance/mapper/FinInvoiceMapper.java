package com.yichen.finance.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.finance.dto.InvoiceNetRow;
import com.yichen.finance.entity.FinInvoice;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDate;
import java.util.Collection;
import java.util.List;

@Mapper
public interface FinInvoiceMapper extends BaseMapper<FinInvoice> {

    /**
     * 按应付单批量取「进项发票净额」，支持任意截止日（M63）。
     *
     * <p>三条口径，缺一条就会算错：
     * <ol>
     *   <li><b>只算 ISSUED</b>：草稿没开、作废（{@code VOID}）已不算；</li>
     *   <li><b>红字减</b>：{@code direction='RED'} 的金额也是正数，靠 CASE 取负；</li>
     *   <li><b>按开票日期截断</b>：{@code invoice_date} 是税局开票日（业务日期），
     *       为空时回退 {@code created_time::date}——<b>不能</b>读 {@code fin_payable.invoiced_amount}，
     *       那是当前值、没有历史（坑 63）。</li>
     * </ol>
     *
     * <p>调用方保证 {@code ids} 非空（MyBatis 的 {@code IN ()} 是语法错误）。
     */
    @Select("""
            <script>
            SELECT target_id AS targetId,
                   SUM(CASE WHEN direction = 'NORMAL' THEN amount ELSE -amount END) AS netAmount
            FROM fin_invoice
            WHERE deleted = FALSE
              AND invoice_type = 'INPUT'
              AND status = 'ISSUED'
              AND target_id IN <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
              AND COALESCE(invoice_date, created_time::date) &lt;= #{asOf}
            GROUP BY target_id
            </script>
            """)
    List<InvoiceNetRow> sumInputInvoicedByPayables(@Param("ids") Collection<Long> ids,
                                                   @Param("asOf") LocalDate asOf);
}
