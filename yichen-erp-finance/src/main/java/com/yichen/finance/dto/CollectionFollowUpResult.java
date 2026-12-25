package com.yichen.finance.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 待跟进清单（M85）。
 *
 * <p>{@link #total} 是三类合计的真实条数，{@link #rows} 可能被 {@code limit} 截断——
 * 页面上的「待跟进 N」必须用 {@code total}，用 {@code rows.size()} 在数据多时会给错数。
 */
@Data
public class CollectionFollowUpResult {

    /** 排序：BROKEN → DUE_SOON → NEVER */
    private List<CollectionFollowUpRow> rows = new ArrayList<>();

    /** 三类合计真实条数（不受 limit 影响） */
    private int total;

    /** 各类条数（与 rows 无关，始终是全量） */
    private int brokenCount;
    private int dueSoonCount;
    private int neverCount;

    private boolean truncated;
}
