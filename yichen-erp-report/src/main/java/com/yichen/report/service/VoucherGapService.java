package com.yichen.report.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.mapper.FinVoucherMapper;
import com.yichen.report.dto.VoucherGapBucket;
import com.yichen.report.dto.VoucherGapResponse;
import com.yichen.report.dto.VoucherGapRow;
import com.yichen.report.mapper.InventoryCostMapper;
import com.yichen.report.support.VoucherBizFamily;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 单据级「业务单 ↔ 存货凭证」缺口对账（M57，见 {@code docs/voucher-gap-reconcile-design.md}）。
 *
 * <p>把估值页那句「不平 896.2」落到<b>具体单据</b>上。三个刻意约束：
 * <ol>
 *   <li>对账键是 {@code (业务族, biz_id)}：裸 {@code biz_id} 跨族会撞号，真机实测把 896.2 虚增成 2,106.62（D1）；</li>
 *   <li>{@code biz_id} 为空（流水侧 NULL / 凭证侧 0）的按族汇总成「无业务单号」，不摊给具体单据（D2）；</li>
 *   <li>只读：不补账、不重记、不忽略。自动修补会把一种错账换成另一种（D7）。</li>
 * </ol>
 *
 * <p>金额方向全篇统一 {@code diff = 总账 − 库存}，与估值页 {@code bookedVariance} 同向，
 * 所以 {@code gapAmount} 应当<b>等于</b> {@code bookedVariance}；不等就当场抛 10005（D6）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VoucherGapService {

    public static final String MATCHED = "MATCHED";
    public static final String MISSING = "MISSING";
    public static final String VOIDED = "VOIDED";
    public static final String AMOUNT_DIFF = "AMOUNT_DIFF";
    public static final String ORPHAN = "ORPHAN";
    public static final String UNKEYED = "UNKEYED";

    /** 判「金额一致」的容差：按界面显示精度取 1 分（AGENTS.md 坑 42） */
    private static final BigDecimal TOLERANCE = new BigDecimal("0.01");
    private static final int DEFAULT_LIMIT = 200;
    private static final int MAX_LIMIT = 1000;
    private static final String VOUCHER_VOID = "VOID";

    private static final Map<String, String> STATUS_NAMES = new LinkedHashMap<>();

    static {
        STATUS_NAMES.put(MISSING, "缺凭证");
        STATUS_NAMES.put(VOIDED, "凭证已作废");
        STATUS_NAMES.put(AMOUNT_DIFF, "金额不一致");
        STATUS_NAMES.put(ORPHAN, "无库存流水");
        STATUS_NAMES.put(UNKEYED, "无业务单号");
        STATUS_NAMES.put(MATCHED, "一致");
    }

    private final InventoryCostMapper costMapper;
    private final InventoryCostService inventoryCostService;
    private final FinVoucherMapper voucherMapper;

    /**
     * @param asOf   截止日（含当天），默认今天
     * @param family 业务族过滤，可空
     * @param limit  明细上限（1..1000），汇总不受影响
     */
    public VoucherGapResponse reconcile(LocalDate asOf, String family, Integer limit) {
        LocalDate date = asOf == null ? LocalDate.now() : asOf;
        String fam = StringUtils.hasText(family) ? family.trim() : null;
        int cap = limit == null || limit <= 0 ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT);

        Map<DocKey, InvAcc> invKeyed = new LinkedHashMap<>();
        Map<String, BigDecimal> invNoDoc = new LinkedHashMap<>();
        Map<String, Long> invNoDocLines = new LinkedHashMap<>();
        for (InventoryCostMapper.InvDocAggRow agg : costMapper.selectInvDocAgg(date.plusDays(1).atStartOfDay())) {
            // 成本重估的流水挂在业务单上、凭证挂在重估单上，族必须单独成组（见 VoucherBizFamily）
            String f = Boolean.TRUE.equals(agg.getCostAdj())
                    ? VoucherBizFamily.COST_ADJUST
                    : VoucherBizFamily.familyOf(agg.getBizType());
            if (fam != null && !fam.equals(f)) {
                continue;
            }
            if (!VoucherBizFamily.keyedByDoc(f) || VoucherBizFamily.hasNoDoc(agg.getBizId())) {
                invNoDoc.merge(f, nz(agg.getAmount()), BigDecimal::add);
                invNoDocLines.merge(f, agg.getLineCount() == null ? 0L : agg.getLineCount(), Long::sum);
                continue;
            }
            // 同一业务单在流水侧可能有多个 biz_type（工单的领料 MES_OUT + 完工 MES_IN），
            // 归族后必须<b>累加</b>，不能 put 覆盖——覆盖会让先来的那一半静默消失（M57 首版实测差 100）
            invKeyed.computeIfAbsent(new DocKey(f, agg.getBizId()), k -> new InvAcc())
                    .add(agg);
        }

        Map<DocKey, GlAcc> glKeyed = new LinkedHashMap<>();
        Map<String, BigDecimal> glNoDoc = new LinkedHashMap<>();
        Map<String, Long> glNoDocVouchers = new LinkedHashMap<>();
        for (InventoryCostMapper.VoucherDocAggRow agg : costMapper.selectVoucherDocAgg(date)) {
            String f = VoucherBizFamily.familyOf(agg.getBizType());
            if (fam != null && !fam.equals(f)) {
                continue;
            }
            if (!VoucherBizFamily.keyedByDoc(f) || VoucherBizFamily.hasNoDoc(agg.getBizId())) {
                glNoDoc.merge(f, nz(agg.getPostedAmount()), BigDecimal::add);
                glNoDocVouchers.merge(f, agg.getVoucherCount() == null ? 0L : agg.getVoucherCount(), Long::sum);
                continue;
            }
            // 同理：工单的领料凭证（PROD_ISSUE）与完工凭证（PROD_RECEIPT）归到同一张单，必须累加
            glKeyed.computeIfAbsent(new DocKey(f, agg.getBizId()), k -> new GlAcc())
                    .add(agg);
        }

        List<VoucherGapRow> all = new ArrayList<>(invKeyed.size() + glKeyed.size());
        Set<DocKey> keys = new LinkedHashSet<>();
        keys.addAll(invKeyed.keySet());
        keys.addAll(glKeyed.keySet());
        for (DocKey key : keys) {
            InvAcc inv = invKeyed.get(key);
            GlAcc gl = glKeyed.get(key);
            VoucherGapRow row = new VoucherGapRow();
            row.setFamily(key.family());
            row.setFamilyName(VoucherBizFamily.labelOf(key.family()));
            row.setBizId(key.bizId());
            row.setBizType(inv != null ? inv.bizType : Objects.requireNonNull(gl).bizType);
            row.setBizNo(inv != null && StringUtils.hasText(inv.bizNo) ? inv.bizNo
                    : gl == null ? null : gl.bizNo);
            row.setInvAmount(scale(inv == null ? BigDecimal.ZERO : inv.amount));
            row.setInvLineCount(inv == null ? 0L : inv.lines);
            row.setGlAmount(scale(gl == null ? BigDecimal.ZERO : gl.posted));
            row.setDiff(scale(row.getGlAmount().subtract(row.getInvAmount())));
            row.setVoucherNos(gl == null ? null : gl.voucherNos());
            row.setVoucherStatus(gl == null ? null : gl.statusText());

            String status;
            if (inv != null && gl == null && isZero(inv.amount)) {
                // 金额为 0 的流水（无成本价的赠品入库等）不需要凭证，报了只是噪声（同坑 45/60）
                continue;
            }
            if (inv != null && gl == null) {
                status = MISSING;
            } else if (inv != null && gl.voidOnly()) {
                // 凭证全部作废、库存没回滚：这是真错账，不能混进「历史没记账」
                status = VOIDED;
            } else if (inv != null && isSame(row.getDiff())) {
                status = MATCHED;
            } else if (inv != null) {
                status = AMOUNT_DIFF;
            } else {
                // 凭证有、库存没有（如制造费用重估）。金额为 0 的孤儿没有对账意义，直接跳过
                if (isZero(gl.posted)) {
                    continue;
                }
                status = ORPHAN;
            }
            row.setStatus(status);
            row.setStatusName(STATUS_NAMES.get(status));
            all.add(row);
        }

        // 无业务单号：按族汇总成一行，不摊给具体单据
        Set<String> noDocFamilies = new LinkedHashSet<>(invNoDoc.keySet());
        noDocFamilies.addAll(glNoDoc.keySet());
        for (String f : noDocFamilies) {
            // 该族完全没有库存流水、只有凭证 → 仍然是「无库存流水」；两侧都有才是「无业务单号」
            boolean hasInv = invNoDoc.containsKey(f);
            BigDecimal inv = nz(invNoDoc.get(f));
            BigDecimal gl = nz(glNoDoc.get(f));
            if (!hasInv && isZero(gl)) {
                continue;
            }
            String noDocStatus = hasInv ? UNKEYED : ORPHAN;
            VoucherGapRow row = new VoucherGapRow();
            row.setStatus(noDocStatus);
            row.setStatusName(STATUS_NAMES.get(noDocStatus));
            row.setFamily(f);
            row.setFamilyName(VoucherBizFamily.labelOf(f));
            row.setInvAmount(scale(inv));
            row.setGlAmount(scale(gl));
            row.setDiff(scale(gl.subtract(inv)));
            row.setInvLineCount(invNoDocLines.getOrDefault(f, 0L));
            row.setVoucherNos(null);
            all.add(row);
        }

        // 分档汇总：全量（明细截断不影响，坑 41/64 的有外部账侧口径）
        List<VoucherGapBucket> buckets = new ArrayList<>();
        BigDecimal gapAmount = BigDecimal.ZERO;
        long matched = 0;
        long mismatched = 0;
        for (String status : STATUS_NAMES.keySet()) {
            List<VoucherGapRow> bucketRows = all.stream().filter(r -> status.equals(r.getStatus())).toList();
            if (bucketRows.isEmpty()) {
                continue;
            }
            VoucherGapBucket bucket = new VoucherGapBucket();
            bucket.setStatus(status);
            bucket.setStatusName(STATUS_NAMES.get(status));
            bucket.setDocCount(bucketRows.size());
            bucket.setInvAmount(scale(sum(bucketRows, VoucherGapRow::getInvAmount)));
            bucket.setGlAmount(scale(sum(bucketRows, VoucherGapRow::getGlAmount)));
            bucket.setDiff(scale(bucket.getGlAmount().subtract(bucket.getInvAmount())));
            buckets.add(bucket);
            gapAmount = gapAmount.add(bucket.getDiff());
        }
        for (VoucherGapRow row : all) {
            if (MATCHED.equals(row.getStatus())) {
                matched++;
            } else if (!isSame(row.getDiff())) {
                mismatched++;
            }
        }

        // D6：单据清单与估值表必须互相证明。不平说明上面某处漏了一类单据/凭证，必须当场炸。
        // 按族过滤时缺口只覆盖一个族，与全账套的估值差异本来就不该相等，此时不做断言（bookedVariance 给 null）
        BigDecimal gap = scale(gapAmount);
        BigDecimal bookedVariance = null;
        boolean reconciled = false;
        if (fam == null) {
            bookedVariance = scale(nz(inventoryCostService.valuation(date, null, null).getBookedVariance()));
            reconciled = gap.subtract(bookedVariance).abs().compareTo(TOLERANCE) <= 0;
            if (!reconciled) {
                StringBuilder detail = new StringBuilder();
                for (VoucherGapBucket b : buckets) {
                    detail.append(' ').append(b.getStatus()).append('=').append(b.getDiff().toPlainString());
                }
                log.error("单据级缺口不平：gap={} bookedVariance={} 分档={}", gap, bookedVariance, detail);
                for (VoucherGapRow r : all) {
                    log.error("  {} {} {} inv={} gl={} diff={} vstatus={} vers={}",
                            r.getStatus(), r.getFamily(), r.getBizNo(), r.getInvAmount(), r.getGlAmount(),
                            r.getDiff(), r.getVoucherStatus(), r.getVoucherNos());
                }
                throw new BusinessException(ErrorCode.SYSTEM_ERROR,
                        "单据级缺口 " + gap.toPlainString() + " 与估值差异 " + bookedVariance.toPlainString()
                                + " 不一致，说明有单据/凭证未被纳入对账（请检查业务族映射 VoucherBizFamily）"
                                + "；分档：" + detail);
            }
        }

        List<VoucherGapRow> detail = all.stream()
                .filter(r -> !MATCHED.equals(r.getStatus()))
                .sorted(Comparator.comparing((VoucherGapRow r) -> r.getDiff().abs()).reversed()
                        .thenComparing(VoucherGapRow::getFamily)
                        .thenComparing(r -> r.getBizNo() == null ? "" : r.getBizNo()))
                .toList();
        boolean truncated = detail.size() > cap;

        VoucherGapResponse resp = new VoucherGapResponse();
        resp.setAsOf(date);
        resp.setFamily(fam);
        resp.setRows(truncated ? new ArrayList<>(detail.subList(0, cap)) : new ArrayList<>(detail));
        resp.setBuckets(buckets);
        resp.setDocCount(all.size());
        resp.setMatchedCount(matched);
        resp.setMismatchedCount(mismatched);
        resp.setGapAmount(gap);
        resp.setBookedVariance(bookedVariance);
        resp.setReconciled(reconciled);
        resp.setTruncated(truncated);
        resp.setNote(note(fam));
        fillRepairable(resp.getRows(), date);
        return resp;
    }

    /**
     * M131：标出「缺凭证 / 凭证已作废」两类里<b>能自动修</b>的那些，并把重记账过的凭证号带出来。
     *
     * <p>可修 = 状态属于这两类 + 有业务单号 + 金额不为 0（0 金额不写凭证，坑 45）
     * + （{@code VOIDED} 不挑族 / {@code MISSING} 的「族 + 流水类型」组合已登记模板）。
     * 前端据此决定按钮亮不亮，后端重记账自己也再判一次——页面判断只影响体验，不能当校验。</p>
     *
     * <p>M132 起判据多了一维「这张单的流水类型」：模板是按（族 + 流水类型）登记的，生产族的
     * {@code MES_OUT} / {@code MES_IN} 要出两张不同科目的凭证，所以这里必须先知道类型才能判。
     * 一次批量查询（按 {@code biz_type + biz_id} 分组），不逐行查库。</p>
     */
    private void fillRepairable(List<VoucherGapRow> rows, LocalDate asOf) {
        // 重记账过的凭证：单号形如「原单号-REBOOK-<凭证bizType>」，一次捞回来在内存里按前缀匹配
        Map<String, String> rebookedByPrefix = new LinkedHashMap<>();
        List<FinVoucher> rebooked = voucherMapper.selectList(new LambdaQueryWrapper<FinVoucher>()
                .select(FinVoucher::getBizNo, FinVoucher::getDocNo)
                .like(FinVoucher::getBizNo, StockGapRebookService.REBOOK_SUFFIX)
                .orderByAsc(FinVoucher::getId)
                .last("LIMIT 500"));
        for (FinVoucher voucher : rebooked) {
            String bizNo = voucher.getBizNo();
            if (StringUtils.hasText(bizNo)) {
                int idx = bizNo.indexOf(StockGapRebookService.REBOOK_SUFFIX);
                rebookedByPrefix.putIfAbsent(bizNo.substring(0, idx), voucher.getDocNo());
            }
        }

        // 这张单涉及哪些流水类型：模板按（族 + 流水类型）登记，判可修必须知道类型（M132）
        Map<String, Set<String>> transTypes = new LinkedHashMap<>();
        for (InventoryCostMapper.DocTransTypeRow agg : costMapper.selectDocTransTypes(asOf.plusDays(1).atStartOfDay())) {
            if (agg.getBizType() == null || agg.getBizId() == null || agg.getTransType() == null) {
                continue;
            }
            transTypes.computeIfAbsent(agg.getBizType() + "#" + agg.getBizId(),
                    k -> new LinkedHashSet<>()).add(agg.getTransType());
        }

        for (VoucherGapRow row : rows) {
            Set<String> types = row.getBizType() == null || row.getBizId() == null
                    ? Set.of()
                    : transTypes.getOrDefault(row.getBizType() + "#" + row.getBizId(), Set.of());
            // 先带出重记账凭证号，再判可修：isRepairable 要看「是否已跨期修过」（M133）
            if (StringUtils.hasText(row.getBizNo())) {
                row.setRebookedVoucherNo(rebookedByPrefix.get(row.getBizNo()));
            }
            row.setRepairable(StockGapRebookService.isRepairable(row, types));
        }
    }

    private String note(String family) {
        StringBuilder sb = new StringBuilder();
        sb.append("口径：只对「已记账」流水（采购入/退、销售出/退、成本重估、生产领退料、盘点、库存修正）；"
                + "调拨与库存状态转移本来不出凭证，不参与对账。差额方向是「总账 − 库存」，与估值页的差异同向。");
        sb.append("「凭证已作废」表示单据在账上被冲掉了、库存却没回滚，属于真错账，需走单据作废/红冲纠正。");
        sb.append("「无业务单号」是两侧根本对不上号的业务族：库存修正的流水不记单号（凭证带 BACKFILL-<id>）、"
                + "成本重估的流水挂在工单上而凭证挂在重估单上，只能按族汇总核对，不摊给具体单据。"
                + "这一档有差额时，说明该族确实存在未记账或金额不一致，需到明细账按族翻流水。");
        sb.append("「缺凭证」与「凭证已作废」两类里，带单号且金额不为 0 的可一键重记账（M131）——"
                + "作废的照抄原凭证分录重出、缺失的按业务族模板重出，原作废凭证留档不动。"
                + "「金额不一致」「无库存流水」要人去核，不自动改。");
        if (family != null) {
            sb.append("当前只看业务族 ").append(family).append("，缺口合计与该族的估值差异比对。");
        }
        return sb.toString();
    }

    private static boolean isSame(BigDecimal diff) {
        return diff.abs().compareTo(TOLERANCE) <= 0;
    }

    private static boolean isZero(BigDecimal value) {
        return value == null || value.abs().compareTo(TOLERANCE) <= 0;
    }

    private static BigDecimal sum(List<VoucherGapRow> rows, java.util.function.Function<VoucherGapRow, BigDecimal> getter) {
        BigDecimal total = BigDecimal.ZERO;
        for (VoucherGapRow row : rows) {
            total = total.add(nz(getter.apply(row)));
        }
        return total;
    }

    private static BigDecimal nz(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private static BigDecimal scale(BigDecimal value) {
        return nz(value).setScale(4, RoundingMode.HALF_UP);
    }

    /** 对账键：业务族 + 单据 id（裸 id 会跨族撞号） */
    private record DocKey(String family, Long bizId) {
    }

    /** 流水侧累加器：同一张单的多条流水（多个 biz_type）合并 */
    private static final class InvAcc {
        private String bizType;
        private String bizNo;
        private BigDecimal amount = BigDecimal.ZERO;
        private long lines;

        void add(InventoryCostMapper.InvDocAggRow agg) {
            if (bizType == null) {
                bizType = agg.getBizType();
            }
            if (bizNo == null && StringUtils.hasText(agg.getBizNo())) {
                bizNo = agg.getBizNo();
            }
            amount = amount.add(nz(agg.getAmount()));
            lines += agg.getLineCount() == null ? 0L : agg.getLineCount();
        }
    }

    /** 凭证侧累加器：同一张单的多张凭证（PROD_ISSUE + PROD_RECEIPT）合并 */
    private static final class GlAcc {
        private String bizType;
        private String bizNo;
        private final Set<String> statuses = new LinkedHashSet<>();
        private final Set<String> vouchers = new LinkedHashSet<>();
        private BigDecimal posted = BigDecimal.ZERO;
        private long postedVouchers;
        private long voidVouchers;

        void add(InventoryCostMapper.VoucherDocAggRow agg) {
            if (bizType == null) {
                bizType = agg.getBizType();
            }
            if (bizNo == null && StringUtils.hasText(agg.getBizNo())) {
                bizNo = agg.getBizNo();
            }
            posted = posted.add(nz(agg.getPostedAmount()));
            statuses.add(agg.getStatus());
            if (VOUCHER_VOID.equals(agg.getStatus())) {
                voidVouchers += agg.getVoucherCount() == null ? 1L : agg.getVoucherCount();
            } else {
                postedVouchers += agg.getVoucherCount() == null ? 1L : agg.getVoucherCount();
            }
            if (StringUtils.hasText(agg.getVoucherNos())) {
                for (String no : agg.getVoucherNos().split(",")) {
                    if (StringUtils.hasText(no)) {
                        vouchers.add(no.trim());
                    }
                }
            }
        }

        /** 全部凭证都已作废（没有任何 POSTED）：此时库存还在就是「作废了没回滚」 */
        boolean voidOnly() {
            return postedVouchers == 0 && voidVouchers > 0;
        }

        String statusText() {
            return statuses.isEmpty() ? null : String.join(",", statuses);
        }

        String voucherNos() {
            return vouchers.isEmpty() ? null : String.join(",", vouchers);
        }
    }
}
