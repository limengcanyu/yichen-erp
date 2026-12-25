package com.yichen.finance.dto;

import lombok.AllArgsConstructor;
import lombok.Data;

/**
 * 科目下拉选项（M74 D18）：明细账要能选任意科目，含 5xxx 成本类与 6xxx 损益类，
 * 所以不能复用只返回资产/负债/权益的 {@code /finance/opening/subjects}。
 *
 * <p>停用科目（{@code status='DISABLED'}）也返回——历史凭证里有它的分录，财务查旧账是刚需。</p>
 */
@Data
@AllArgsConstructor
public class SubjectOptionView {
    private String code;
    private String name;
    private String category;
    private String status;
}
