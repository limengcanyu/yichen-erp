package com.yichen.finance.dto;

import lombok.Data;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 关账前检查清单（M58，设计见 {@code docs/period-close-checklist-design.md}）。
 *
 * <p>{@code canClose} 只看 BLOCK；{@code needForce} 表示「有 WARN，关账必须填原因放行」。
 * {@code checked < checkable} 时 {@code missingCodes} 点名缺哪些检查项——缺项必须让人看见，
 * 否则「全绿」是假的（检查项是 SPI，模块没引进来就不会跑）。
 */
@Data
public class PeriodCloseCheckView {

    private String period;
    private LocalDate from;
    /** 下月首日（不含），与设计 D6 的开区间口径一致 */
    private LocalDate to;

    /** 系统应有的检查项数（{@code PeriodCloseCheck.ALL_CODES.size()}） */
    private int checkable;
    /** 本次真正执行到的检查项数（按 code 去重） */
    private int checked;
    private List<String> missingCodes = new ArrayList<>();

    private int blockCount;
    private int warnCount;
    private boolean canClose;
    private boolean needForce;

    private List<PeriodCloseCheckItemView> items = new ArrayList<>();
    private String note;
}
