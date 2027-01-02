package com.yichen.report.service;

import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.report.dto.SalesGrossMarginLine;
import com.yichen.report.dto.SalesGrossMarginResponse;
import com.yichen.report.dto.SalesGrossMarginRow;
import com.yichen.report.mapper.SalesGrossMarginMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 销售毛利分析（M140，设计见 {@code docs/sales-gross-margin-design.md}）。
 *
 * <p>这张表要成立，靠的是四条口径，改之前先读设计：</p>
 * <ol>
 *   <li><b>基底只算已审核出库行</b>（D1）：订单行是承诺价、未发货没有收入，混进来就与 6001 的发生额脱节。
 *       收入确认点是出库审核（{@code SalesDeliveryService} 记 {@code 贷 6001 / 借 6401}）。</li>
 *   <li><b>收入取净额、成本已净额（M145 D9）</b>：出库/退货行优先读 {@code net_amount}，历史行（NULL）
 *       兜底读 {@code amount}。M144 之后入库成本已是净额，若收入仍按含税，毛利会系统性高估一个税点；
 *       两边都净额，毛利率才能按真值解释。</li>
 *   <li><b>成本查不到要单列，不能当 0</b>（D6）：成本 0 → 毛利率 100%，用户会拿这个数去定价、去考核销售。
 *       {@code costMissingLines} / {@code costMissingRevenue} 就是把「不知道」摆出来。</li>
 *   <li><b>分母 ≤ 0 的毛利率是 null 不是 0</b>（D7）：0 元出库（赠品）与净退货为负时，比率没有定义。</li>
 *   <li><b>不含期末成本调整</b>（D8）：材料成本差异分摊、成本重估、完工/在制差异都不落在出库行上，
 *       所以本表毛利与「经营利润表」的毛利天然不相等。页面固定写一条说明，<b>不硬凑对账差</b>——
 *       凑出来的差额只会让人追着问「这 894 是什么」。</li>
 * </ol>
 *
 * <p>取数只读、不落库：报表回写 {@code cost_amount} 会让并发刷新互相覆盖（与退货服务刻意不同）。</p>
 */
@Service
@RequiredArgsConstructor
public class SalesGrossMarginService {

    private static final String CUSTOMER = "CUSTOMER";
    private static final String MATERIAL = "MATERIAL";
    private static final String SALESMAN = "SALESMAN";
    private static final String PRICE_SOURCE = "PRICE_SOURCE";

    private static final int DEFAULT_DAYS = 90;
    /** 行数上限：超了宁可让用户缩小日期区间，也不给它一份看起来对的半份数据 */
    private static final int MAX_LINES = 50_000;

    private static final BigDecimal HUNDRED = new BigDecimal("100");
    private static final BigDecimal ZERO = BigDecimal.ZERO;

    private static final Map<String, String> PRICE_SOURCE_NAMES = Map.of(
            "AGREEMENT", "协议价",
            "MATERIAL", "物料参考价",
            "MANUAL", "手工价",
            "NONE", "无价");

    private final SalesGrossMarginMapper marginMapper;

    public SalesGrossMarginResponse margin(LocalDate from, LocalDate to, String dimension, String keyword) {
        LocalDate today = LocalDate.now();
        LocalDate end = to == null ? today : to;
        if (end.isAfter(today)) {
            // 未来区间没有意义（坑 68 的同款：右端点一律 cap 到今天）
            end = today;
        }
        LocalDate start = from == null ? end.minusDays(DEFAULT_DAYS) : from;
        if (start.isAfter(end)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "开始日期不能晚于结束日期");
        }
        String dim = normalizeDimension(dimension);

        // ---------- 取数：出库行（正）+ 退货行（负），统一成同一种行形状
        List<SalesGrossMarginLine> lines = new ArrayList<>(marginMapper.outboundLines(start, end));
        lines.addAll(marginMapper.returnLines(start, end));

        SalesGrossMarginResponse resp = new SalesGrossMarginResponse();
        resp.setFrom(start);
        resp.setTo(end);
        resp.setDimension(dim);
        resp.setKeyword(StringUtils.hasText(keyword) ? keyword.trim() : null);
        resp.setScannedLines(lines.size());
        if (lines.size() > MAX_LINES) {
            resp.setTruncated(true);
            resp.setRows(List.of());
            resp.setLineCount(0);
            resp.setTotalQty(ZERO);
            resp.setTotalRevenue(ZERO);
            resp.setTotalCost(ZERO);
            resp.setTotalGrossAmount(ZERO);
            resp.setCostMissingLines(0);
            resp.setCostMissingRevenue(ZERO);
            resp.setUnassignedLines(0);
            resp.setUnassignedRevenue(ZERO);
            resp.setZeroRevenueLines(0);
            return resp;
        }
        resp.setTruncated(false);

        // ---------- 聚合：一次遍历同时算「合计」与「各维度」
        // 关键字过滤在累加之前就生效：本表的合计**刻意跟着筛选走**（与坑 41 的存货估值相反）。
        // 理由同坑 64 的判据——这张表不与总账对账（D8 已写明），合计只回答「我现在看到的这批
        // 客户/物料一共赚多少」；若合计取全量，筛出 1 行 2558 而合计写 4160，用户会先怀疑系统坏了。
        String kw = resp.getKeyword();
        Map<String, SalesGrossMarginRow> groups = new LinkedHashMap<>();
        SalesGrossMarginRow total = blankRow(dim, "__TOTAL__", null, null);
        int unassignedLines = 0;
        BigDecimal unassignedRevenue = ZERO;
        int zeroRevenueLines = 0;

        for (SalesGrossMarginLine line : lines) {
            String name = nameOf(line, dim);
            if (kw != null && !contains(codeOf(line, dim), kw) && !contains(name, kw)) {
                continue;
            }
            String key = keyOf(line, dim);
            SalesGrossMarginRow row = groups.computeIfAbsent(key,
                    k -> blankRow(dim, k, codeOf(line, dim), name));
            accumulate(row, line);
            accumulate(total, line);
            if (line.getSalesmanId() == null) {
                unassignedLines++;
                unassignedRevenue = unassignedRevenue.add(nz(line.getRevenue()));
            }
            if (nz(line.getRevenue()).signum() == 0) {
                zeroRevenueLines++;
            }
        }

        List<SalesGrossMarginRow> rows = new ArrayList<>(groups.values());
        rows.forEach(SalesGrossMarginService::finish);
        rows.sort(Comparator.comparing(SalesGrossMarginRow::getGrossAmount, Comparator.nullsLast(Comparator.reverseOrder())));

        finish(total);
        resp.setRows(rows);
        resp.setLineCount(nzInt(total.getLineCount()));
        resp.setTotalQty(total.getQty());
        resp.setTotalRevenue(total.getRevenue());
        resp.setTotalCost(total.getCost());
        resp.setTotalGrossAmount(total.getGrossAmount());
        resp.setTotalGrossMarginRate(total.getGrossMarginRate());
        resp.setCostMissingLines(nzInt(total.getCostMissingLines()));
        resp.setCostMissingRevenue(total.getCostMissingRevenue());
        resp.setUnassignedLines(unassignedLines);
        resp.setUnassignedRevenue(unassignedRevenue);
        resp.setZeroRevenueLines(zeroRevenueLines);
        return resp;
    }

    private static String normalizeDimension(String dimension) {
        if (!StringUtils.hasText(dimension)) {
            return CUSTOMER;
        }
        String dim = dimension.trim().toUpperCase();
        if (CUSTOMER.equals(dim) || MATERIAL.equals(dim) || SALESMAN.equals(dim) || PRICE_SOURCE.equals(dim)) {
            return dim;
        }
        // 白名单硬校验：维度只在本类内拼 key，绝不进 SQL
        throw new BusinessException(ErrorCode.PARAM_ERROR,
                "不支持的统计维度: " + dimension + "（可选 " + CUSTOMER + " / " + MATERIAL + " / "
                        + SALESMAN + " / " + PRICE_SOURCE + "）");
    }

    private static String keyOf(SalesGrossMarginLine line, String dim) {
        return switch (dim) {
            case MATERIAL -> line.getMaterialId() == null ? "__NULL__" : String.valueOf(line.getMaterialId());
            case SALESMAN -> line.getSalesmanId() == null ? "__NULL__" : String.valueOf(line.getSalesmanId());
            case PRICE_SOURCE -> line.getPriceSource() == null ? "__NULL__" : line.getPriceSource();
            default -> line.getCustomerId() == null ? "__NULL__" : String.valueOf(line.getCustomerId());
        };
    }

    private static String codeOf(SalesGrossMarginLine line, String dim) {
        return switch (dim) {
            case MATERIAL -> line.getMaterialCode();
            case SALESMAN -> line.getSalesmanName();
            case PRICE_SOURCE -> line.getPriceSource();
            default -> line.getCustomerCode();
        };
    }

    private static String nameOf(SalesGrossMarginLine line, String dim) {
        return switch (dim) {
            case MATERIAL -> line.getMaterialName();
            // 未分派给一个名字，别让页面只显示一个「—」：用户看到空白无法判断是「没人」还是「没数据」
            case SALESMAN -> line.getSalesmanName() == null ? "未分派" : line.getSalesmanName();
            // Map.of 的 get(null) 会抛 NPE（不可变 Map 不接受 null 键），历史行的 price_source 正是 NULL，
            // 必须显式判空——真机点这个维度就 10005，测试造数补不齐就抓不到
            case PRICE_SOURCE -> line.getPriceSource() == null
                    ? "未记录" : PRICE_SOURCE_NAMES.getOrDefault(line.getPriceSource(), "未记录");
            default -> line.getCustomerName();
        };
    }

    private static SalesGrossMarginRow blankRow(String dim, String key, String code, String name) {
        SalesGrossMarginRow row = new SalesGrossMarginRow();
        row.setDimension(dim);
        row.setDimKey(key);
        row.setDimCode(code);
        row.setDimName(name);
        row.setLineCount(0);
        row.setQty(ZERO);
        row.setRevenue(ZERO);
        row.setCost(ZERO);
        row.setCostMissingLines(0);
        row.setCostMissingRevenue(ZERO);
        row.setUnassignedLines(0);
        row.setZeroRevenueLines(0);
        return row;
    }

    /**
     * 累加一行。{@code cost == null} 的行按 0 计入成本，同时把「缺成本」的痕迹留下（D6）——
     * 这一步是这张表能不能被信任的分水岭：静默按 0 算，毛利率就是 100%。
     */
    private static void accumulate(SalesGrossMarginRow row, SalesGrossMarginLine line) {
        row.setLineCount(row.getLineCount() + 1);
        row.setQty(row.getQty().add(nz(line.getQty())));
        row.setRevenue(row.getRevenue().add(nz(line.getRevenue())));
        String key = keyOf(line, row.getDimension());
        if (line.getCost() == null) {
            row.setCostMissingLines(row.getCostMissingLines() + 1);
            row.setCostMissingRevenue(row.getCostMissingRevenue().add(nz(line.getRevenue())));
        } else {
            row.setCost(row.getCost().add(line.getCost()));
        }
        if ("__NULL__".equals(key)) {
            row.setUnassignedLines(row.getUnassignedLines() + 1);
        }
    }

    /**
     * 收尾：算毛利与毛利率。毛利率分母 ≤ 0 → null（D7）——编一个 0.00% 出来比留空更糟。
     */
    private static void finish(SalesGrossMarginRow row) {
        row.setGrossAmount(row.getRevenue().subtract(row.getCost()).setScale(4, RoundingMode.HALF_UP));
        if (row.getRevenue().signum() <= 0) {
            row.setGrossMarginRate(null);
        } else {
            row.setGrossMarginRate(row.getGrossAmount().multiply(HUNDRED)
                    .divide(row.getRevenue(), 2, RoundingMode.HALF_UP));
        }
        row.setRevenue(scale(row.getRevenue()));
        row.setCost(scale(row.getCost()));
        row.setQty(scale(row.getQty()));
        row.setCostMissingRevenue(scale(row.getCostMissingRevenue()));
    }

    private static BigDecimal scale(BigDecimal value) {
        return value == null ? null : value.setScale(4, RoundingMode.HALF_UP);
    }

    private static BigDecimal nz(BigDecimal value) {
        return value == null ? ZERO : value;
    }

    private static int nzInt(Integer value) {
        return value == null ? 0 : value;
    }

    private static boolean contains(String text, String keyword) {
        return text != null && text.toLowerCase().contains(keyword.toLowerCase());
    }
}
