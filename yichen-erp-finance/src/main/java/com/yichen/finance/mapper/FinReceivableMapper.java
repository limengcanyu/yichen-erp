package com.yichen.finance.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.finance.dto.ReceivableCreditSnapshot;
import com.yichen.finance.entity.FinReceivable;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDate;
import java.util.List;

@Mapper
public interface FinReceivableMapper extends BaseMapper<FinReceivable> {

    /**
     * 按客户聚合「未结 + 逾期」快照（M47 信用视图与预检用）。
     *
     * <p>口径：只算 {@code status <> 'SETTLED'} 且未删除的行；未结金额 = {@code amount − settled_amount}
     * （销售退货走 {@code reduceReceivable} 回减 amount，所以退货后敞口自然变小，无需额外补偿）。
     * {@code due_date IS NULL} 的历史行（V48 之前没有账期）按不逾期待之，否则升级当天全库爆红。</p>
     *
     * <p>{@code #{today}::date} 显式转 date：PG 对「date − date」才返回 integer，
     * 参数若被推断成 timestamp 会变成 interval，映射到 Integer 直接抛类型错。</p>
     *
     * <p>自定义 @Select 不手写 tenant_id——租户拦截器会自动补（与项目其它自定义 SQL 一致）。</p>
     */
    @Select("""
            <script>
            SELECT customer_id,
                   COALESCE(SUM(amount - COALESCE(settled_amount, 0)), 0) AS unsettled_amount,
                   COALESCE(SUM(CASE WHEN due_date IS NOT NULL AND due_date &lt; #{today}
                                     THEN amount - COALESCE(settled_amount, 0) ELSE 0 END), 0) AS overdue_amount,
                   COALESCE(SUM(CASE WHEN due_date IS NOT NULL AND due_date &lt; #{today}
                                     THEN 1 ELSE 0 END), 0) AS overdue_count,
                   COALESCE(MAX(CASE WHEN due_date IS NOT NULL AND due_date &lt; #{today}
                                     THEN #{today}::date - due_date ELSE 0 END), 0) AS max_overdue_days,
                   COUNT(*) AS open_count
            FROM fin_receivable
            WHERE deleted = FALSE
              AND status &lt;&gt; 'SETTLED'
              AND customer_id IN
              <foreach collection="customerIds" item="id" open="(" separator="," close=")">#{id}</foreach>
            GROUP BY customer_id
            </script>
            """)
    List<ReceivableCreditSnapshot> creditByCustomers(@Param("customerIds") List<Long> customerIds,
                                                     @Param("today") LocalDate today);

    /**
     * 价税分离不一致的应收行（M145 关账检查 {@code TAX_SPLIT_INCONSISTENT}，WARN）。
     *
     * <p>只查 net/tax <b>都非空</b>的行：V109 之前的历史行两列是 NULL，那属于「未拆分」而不是「拆错」
     * （读取侧按税 0 兜底，见 {@code TaxSplit.ofRow}）。容差 0.01 按界面显示精度取（坑 42）。
     */
    @Select("""
            SELECT id, doc_no, biz_no, amount, net_amount, tax_amount
            FROM fin_receivable
            WHERE deleted = FALSE AND net_amount IS NOT NULL AND tax_amount IS NOT NULL
              AND ABS(net_amount + tax_amount - amount) > 0.01
            ORDER BY id
            """)
    List<java.util.Map<String, Object>> selectTaxSplitInconsistent();
}
