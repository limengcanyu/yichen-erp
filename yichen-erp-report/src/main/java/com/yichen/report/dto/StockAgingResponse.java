package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 存货库龄报表响应（M72）——一次内存回放出全部，不拆第二个接口（拆了就要回放两遍）。
 *
 * <p><b>两个「合计」必须分清</b>（设计 D7）：</p>
 * <ul>
 *   <li>{@code ledgerTotal*}：当前<b>范围</b>（仓库 + 关键字）的全量，不随分档/呆滞/分页变——对账用；</li>
 *   <li>{@code filtered*}：范围 + 视图（分档 + 呆滞 + 排序 + 分页）——页面自证用；
 *       <b>它是「命中行的整行数量」，不是档位数量</b>，跨档行会让它大于 {@code buckets[].qty}（D16）。</li>
 * </ul>
 */
@Data
public class StockAgingResponse {
    private LocalDate asOf;
    private int pageNum;
    private int pageSize;
    private long total;
    private List<StockAgingRow> rows = new ArrayList<>();

    /** 六档汇总（随视图；卡片只读这个，不读 filtered*） */
    private List<AgingBucket> buckets = new ArrayList<>();

    private BigDecimal ledgerTotalQty = BigDecimal.ZERO;
    private BigDecimal ledgerTotalAmount = BigDecimal.ZERO;
    private BigDecimal filteredQty = BigDecimal.ZERO;
    private BigDecimal filteredAmount = BigDecimal.ZERO;

    /** 全部行的回放差额与出超量合计 */
    private BigDecimal reconQty = BigDecimal.ZERO;
    private BigDecimal overIssuedQty = BigDecimal.ZERO;

    /** 只读：三个受限桶的合计（不进库龄、不进金额） */
    private BigDecimal qcQty = BigDecimal.ZERO;
    private BigDecimal blockedQty = BigDecimal.ZERO;
    private BigDecimal lockedQty = BigDecimal.ZERO;

    /** 按呆滞标记的汇总（随视图） */
    private BigDecimal slowQty = BigDecimal.ZERO;
    private BigDecimal slowAmount = BigDecimal.ZERO;
    private long slowRowCount;
    private BigDecimal deadQty = BigDecimal.ZERO;
    private BigDecimal deadAmount = BigDecimal.ZERO;
    private long deadRowCount;
    private BigDecimal unknownQty = BigDecimal.ZERO;
    private BigDecimal unknownAmount = BigDecimal.ZERO;
    private long unknownRowCount;

    /** 实际回放的流水条数 */
    private long txCount;
    /** 流水超过上限被拒（true 时接口已抛 10001，此字段仅在日志/诊断上有意义） */
    private boolean txLimitExceeded;
}
