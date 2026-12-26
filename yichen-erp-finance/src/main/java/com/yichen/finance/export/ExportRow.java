package com.yichen.finance.export;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 导出的一行（M92）。
 *
 * <p>为什么要包一层而不是直接 {@code List<Object>}：资负表/利润表/现金流的「一、流动资产」
 * 「减：营业成本」「其中：」这类分组标题与小计行必须能加粗、能跨列合并；把样式塞进
 * {@code List<Object>} 会让内核去猜类型，把样式留给调用方又会让每个端点各写一遍 POI。
 *
 * <p><b>{@code cells} 允许含 null</b>（「该行没有这个值」和「值是 0」是两件事）：
 * 静态工厂内部用 {@link Arrays#asList}，<b>不能用 {@code List.of}</b>——后者遇 null 直接抛 NPE。
 *
 * @param cells      单元格值，顺序与 {@link ExportSheet#getColumns()} 一致；{@code groupTitle} 行只取第一个
 * @param bold       整行加粗（小计行、合计行）
 * @param groupTitle 分组标题行：只写 {@code cells[0]}，跨全部列合并
 * @param danger     整行红字（校验不平的行）
 */
public record ExportRow(List<Object> cells, boolean bold, boolean groupTitle, boolean danger) {

    public ExportRow {
        if (cells == null) {
            cells = List.of();
        }
    }

    /** 普通数据行。 */
    public static ExportRow of(Object... cells) {
        return new ExportRow(Arrays.asList(cells), false, false, false);
    }

    /** 加粗行（小计 / 合计）。 */
    public static ExportRow bold(Object... cells) {
        return new ExportRow(Arrays.asList(cells), true, false, false);
    }

    /** 分组标题行，跨列合并并加粗。 */
    public static ExportRow group(String title) {
        List<Object> one = new ArrayList<>(1);
        one.add(title);
        return new ExportRow(one, true, true, false);
    }

    /** 红字行（校验不平、异常提示）。 */
    public static ExportRow danger(Object... cells) {
        return new ExportRow(Arrays.asList(cells), false, false, true);
    }
}
