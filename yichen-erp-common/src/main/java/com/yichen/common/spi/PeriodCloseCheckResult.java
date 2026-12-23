package com.yichen.common.spi;

import lombok.Data;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * 单个关账检查项的结果（M58）。{@code passed = true} 时其余字段可以只留 {@code summary}。
 */
@Data
public class PeriodCloseCheckResult {

    /** 明细最多带这么多条：关账清单是「让人判断」的，不是台账导出 */
    public static final int MAX_ITEMS = 20;

    private boolean passed;
    /** 一句话结论，如「本期 3 张草稿凭证」/「无」 */
    private String summary;
    /** 涉及金额，口径不明的检查项（如未审单据张数）可以为 null */
    private BigDecimal amount;
    private int count;
    private List<Item> items = new ArrayList<>();
    private boolean truncated;
    /** 检查器自身异常时的消息（按 BLOCK 处理，见设计 D2）：静默跳过会掩盖它本该抓的问题 */
    private String error;

    @Data
    public static class Item {
        private String docNo;
        private BigDecimal amount;
        private String note;

        public static Item of(String docNo, BigDecimal amount, String note) {
            Item item = new Item();
            item.setDocNo(docNo);
            item.setAmount(amount);
            item.setNote(note);
            return item;
        }
    }

    public static PeriodCloseCheckResult pass(String summary) {
        PeriodCloseCheckResult r = new PeriodCloseCheckResult();
        r.setPassed(true);
        r.setSummary(summary == null || summary.isBlank() ? "无" : summary);
        return r;
    }

    public static PeriodCloseCheckResult fail(String summary, int count, BigDecimal amount, List<Item> items) {
        PeriodCloseCheckResult r = new PeriodCloseCheckResult();
        r.setPassed(false);
        r.setSummary(summary);
        r.setCount(count);
        r.setAmount(amount);
        if (items != null) {
            r.setItems(items.size() > MAX_ITEMS ? new ArrayList<>(items.subList(0, MAX_ITEMS)) : items);
            r.setTruncated(items.size() > MAX_ITEMS);
        }
        return r;
    }

    public static PeriodCloseCheckResult error(String message) {
        PeriodCloseCheckResult r = new PeriodCloseCheckResult();
        r.setPassed(false);
        r.setSummary("检查未完成");
        r.setError(message);
        return r;
    }
}
