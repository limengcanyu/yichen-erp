package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.OpeningPeriod;
import com.yichen.common.spi.PartnerDirectory;
import com.yichen.common.spi.PartnerRef;
import com.yichen.finance.dto.OpeningArapRequest;
import com.yichen.finance.dto.OpeningArapView;
import com.yichen.finance.entity.FinPayable;
import com.yichen.finance.entity.FinReceivable;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.entity.FinVoucherLine;
import com.yichen.finance.mapper.FinPayableMapper;
import com.yichen.finance.mapper.FinReceivableMapper;
import com.yichen.finance.mapper.FinVoucherLineMapper;
import com.yichen.finance.mapper.FinVoucherMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 期初往来明细（M55）：期初应收 / 应付落成<b>未清项</b>，不建新表。
 *
 * <p>落 {@code fin_receivable} / {@code fin_payable} 的意义（见 docs/opening-arap-design.md §2）：
 * 账龄表、核销、客户信用敞口、应收应付页四处取数零改动即认得它——
 * 建独立表要改四处，且会出现"两种未清项"给两个数字（AGENTS 坑 62）。
 *
 * <p>与 M34 期初余额的关系：往来明细是"明细侧"、科目余额是"总额侧"。
 * {@code Σ明细} 与期初凭证 {@code 1122 / 2202} 净额应当一致，差额只提示不拦截（设计 D4）。
 */
@Service
@RequiredArgsConstructor
public class OpeningArapService {

    /** 期初往来的 bizType；真实业务是 SALE_DELIVERY / PURCHASE_RECEIVE 等，三元组唯一索引不冲突 */
    public static final String BIZ_TYPE = "ARAP_OPENING";
    private static final String BIZ_NO_PREFIX = "期初-";
    /** 应收 / 应付 */
    public static final String DIR_AR = "AR";
    public static final String DIR_AP = "AP";
    /** 期初单号前缀：与业务单号（YS.../YF...）天然隔离，且不依赖 max(doc_no) 生成（坑 17） */
    private static final String DOC_AR_PREFIX = "QC-YS-";
    private static final String DOC_AP_PREFIX = "QC-YF-";
    /** 与期初凭证对账用的科目 */
    static final String SUBJECT_AR = "1122";
    static final String SUBJECT_AP = "2202";
    /** 往来单位没有账期时的缺省天数（与 M38 销售出库一致） */
    private static final int DEFAULT_CREDIT_DAYS = 30;

    private final FinReceivableMapper receivableMapper;
    private final FinPayableMapper payableMapper;
    private final FinVoucherMapper voucherMapper;
    private final FinVoucherLineMapper voucherLineMapper;
    private final ObjectProvider<PartnerDirectory> partnerDirectory;

    // ---------------------------------------------------------------- 查询

    public OpeningArapView view() {
        List<FinReceivable> receivables = openingReceivables();
        List<FinPayable> payables = openingPayables();

        OpeningArapView view = new OpeningArapView();
        view.setExists(!receivables.isEmpty() || !payables.isEmpty());

        // 期间优先由往来行自己的 biz_no 推算：先录往来、后录科目余额是常见顺序，
        // 从期初凭证取会让"期间"在科目期初还没录时凭空为空（页面显示不出期间）。
        String period = null;
        if (!receivables.isEmpty()) {
            period = periodOfBizNo(receivables.get(0).getBizNo());
        } else if (!payables.isEmpty()) {
            period = periodOfBizNo(payables.get(0).getBizNo());
        }
        FinVoucher openingVoucher = findOpeningVoucher();
        if (period == null && openingVoucher != null) {
            period = periodOfBizNo(openingVoucher.getBizNo());
        }
        view.setPeriod(period);
        if (period != null) {
            view.setOpeningDate(OpeningPeriod.openingDate(period));
        }
        glBalance(view, openingVoucher);

        Map<Long, PartnerRef> customers = partners(PartnerDirectory.TYPE_CUSTOMER, customerIds(receivables));
        Map<Long, PartnerRef> suppliers = partners(PartnerDirectory.TYPE_SUPPLIER, supplierIds(payables));

        BigDecimal receivableTotal = BigDecimal.ZERO;
        BigDecimal payableTotal = BigDecimal.ZERO;
        int settled = 0;
        for (FinReceivable ar : receivables) {
            OpeningArapView.Line line = addLine(view, DIR_AR);
            line.setPartnerId(ar.getCustomerId());
            line.setPartnerCode(code(customers, ar.getCustomerId()));
            line.setPartnerName(name(customers, ar.getCustomerId()));
            line.setDocNo(ar.getDocNo());
            line.setAmount(nz(ar.getAmount()));
            line.setSettledAmount(nz(ar.getSettledAmount()));
            line.setBizDate(ar.getBizDate());
            line.setDueDate(ar.getDueDate());
            line.setStatus(ar.getStatus());
            line.setRemark(ar.getRemark());
            receivableTotal = receivableTotal.add(nz(ar.getAmount()));
            if (nz(ar.getSettledAmount()).signum() > 0) settled++;
        }
        for (FinPayable ap : payables) {
            OpeningArapView.Line line = addLine(view, DIR_AP);
            line.setPartnerId(ap.getSupplierId());
            line.setPartnerCode(code(suppliers, ap.getSupplierId()));
            line.setPartnerName(name(suppliers, ap.getSupplierId()));
            line.setDocNo(ap.getDocNo());
            line.setAmount(nz(ap.getAmount()));
            line.setSettledAmount(nz(ap.getSettledAmount()));
            line.setBizDate(ap.getBizDate());
            line.setDueDate(ap.getDueDate());
            line.setStatus(ap.getStatus());
            line.setRemark(ap.getRemark());
            payableTotal = payableTotal.add(nz(ap.getAmount()));
            if (nz(ap.getSettledAmount()).signum() > 0) settled++;
        }
        view.setReceivableTotal(receivableTotal.setScale(4, RoundingMode.HALF_UP));
        view.setPayableTotal(payableTotal.setScale(4, RoundingMode.HALF_UP));
        view.setSettledCount(settled);
        view.setArDifference(view.getReceivableTotal().subtract(view.getGlReceivable()).setScale(4, RoundingMode.HALF_UP));
        view.setApDifference(view.getPayableTotal().subtract(view.getGlPayable()).setScale(4, RoundingMode.HALF_UP));
        return view;
    }

    // ---------------------------------------------------------------- 录入

    /**
     * 全量重建期初往来：校验 → 守卫已核销 → 逻辑删旧行 → 按请求插新行。
     *
     * <p>顺序不能反：校验与守卫必须在删除之前（删除后再发现"已核销"就晚了），
     * 而删除必须先于插入，才能让部分唯一索引 {@code uk_fin_receivable_biz (… WHERE deleted=false)} 腾出键。
     */
    @Transactional
    public OpeningArapView save(OpeningArapRequest req) {
        String period = OpeningPeriod.requireValid(req.getPeriod());
        LocalDate openingDate = OpeningPeriod.openingDate(period);
        requireSamePeriodAsBalanceSheet(period);

        List<OpeningArapRequest.Line> lines = req.getLines() == null ? List.of() : req.getLines();
        List<Prepared> prepared = validate(lines, openingDate);
        Map<Long, PartnerRef> customers = partners(PartnerDirectory.TYPE_CUSTOMER, partnerIds(prepared, DIR_AR));
        Map<Long, PartnerRef> suppliers = partners(PartnerDirectory.TYPE_SUPPLIER, partnerIds(prepared, DIR_AP));
        requirePartnersExist(prepared, customers, suppliers);

        List<FinReceivable> oldAr = openingReceivables();
        List<FinPayable> oldAp = openingPayables();
        guardSettled(oldAr, oldAp);
        for (FinReceivable ar : oldAr) receivableMapper.deleteById(ar.getId());
        for (FinPayable ap : oldAp) payableMapper.deleteById(ap.getId());

        int arSeq = 0;
        int apSeq = 0;
        for (Prepared p : prepared) {
            LocalDate dueDate = p.dueDate() != null ? p.dueDate() : defaultDueDate(p, customers, suppliers);
            if (DIR_AR.equals(p.direction())) {
                FinReceivable ar = new FinReceivable();
                long id = IdWorker.getId();
                ar.setId(id);
                // biz_id = 自身 id：期初没有来源单据，用自身 id 占位，避免同一账套多行撞唯一索引（设计 D2）
                ar.setBizId(id);
                ar.setBizType(BIZ_TYPE);
                ar.setBizNo(BIZ_NO_PREFIX + period);
                ar.setDocNo(DOC_AR_PREFIX + String.format("%03d", ++arSeq));
                ar.setCustomerId(p.partnerId());
                ar.setAmount(p.amount());
                ar.setSettledAmount(BigDecimal.ZERO);
                ar.setInvoicedAmount(BigDecimal.ZERO);
                ar.setBizDate(p.bizDate());
                ar.setDueDate(dueDate);
                ar.setStatus("OPEN");
                ar.setRemark(p.remark());
                receivableMapper.insert(ar);
            } else {
                FinPayable ap = new FinPayable();
                long id = IdWorker.getId();
                ap.setId(id);
                ap.setBizId(id);
                ap.setBizType(BIZ_TYPE);
                ap.setBizNo(BIZ_NO_PREFIX + period);
                ap.setDocNo(DOC_AP_PREFIX + String.format("%03d", ++apSeq));
                ap.setSupplierId(p.partnerId());
                ap.setAmount(p.amount());
                ap.setSettledAmount(BigDecimal.ZERO);
                ap.setInvoicedAmount(BigDecimal.ZERO);
                ap.setBizDate(p.bizDate());
                ap.setDueDate(dueDate);
                ap.setStatus("OPEN");
                ap.setRemark(p.remark());
                payableMapper.insert(ap);
            }
        }
        return view();
    }

    /** 校验通过后的一行 */
    private record Prepared(String direction, Long partnerId, BigDecimal amount,
                            LocalDate bizDate, LocalDate dueDate, String remark) {
    }

    // ---------------------------------------------------------------- 内部：校验

    /**
     * 逐行校验。空数组是合法请求 = 清空全部期初往来（重建语义），但已核销的行会由 {@link #guardSettled} 拦住。
     */
    private List<Prepared> validate(List<OpeningArapRequest.Line> lines, LocalDate openingDate) {
        List<Prepared> result = new ArrayList<>();
        int row = 0;
        for (OpeningArapRequest.Line line : lines) {
            row++;
            String direction = line.getDirection();
            if (!DIR_AR.equals(direction) && !DIR_AP.equals(direction)) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "第 " + row + " 行方向必须是 AR（应收）或 AP（应付）：" + direction);
            }
            if (line.getPartnerId() == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "第 " + row + " 行未选择" + (DIR_AR.equals(direction) ? "客户" : "供应商"));
            }
            BigDecimal amount = line.getAmount();
            if (amount == null || amount.signum() <= 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "第 " + row + " 行金额必须大于 0（已收/已付的部分不要录期初，后续用核销处理）");
            }
            LocalDate bizDate = line.getBizDate() != null ? line.getBizDate() : openingDate;
            if (bizDate.isAfter(openingDate)) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "第 " + row + " 行单据日期 " + bizDate + " 晚于期初日 " + openingDate
                                + "，期初之后发生的业务请走正常单据");
            }
            result.add(new Prepared(direction, line.getPartnerId(), amount.setScale(4, RoundingMode.HALF_UP),
                    bizDate, line.getDueDate(), line.getRemark()));
        }
        return result;
    }

    /** 客户/供应商必须存在且未删除——账龄、信用敞口都要靠 id 反查名称，查不到就是脏数据 */
    private void requirePartnersExist(List<Prepared> prepared,
                                      Map<Long, PartnerRef> customers, Map<Long, PartnerRef> suppliers) {
        for (Long id : partnerIds(prepared, DIR_AR)) {
            if (!customers.containsKey(id)) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "客户不存在或已删除：" + id);
            }
        }
        for (Long id : partnerIds(prepared, DIR_AP)) {
            if (!suppliers.containsKey(id)) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "供应商不存在或已删除：" + id);
            }
        }
    }

    /** 往来期初必须与科目期初同一期间：两边若跨月，"总额 vs 明细"永远对不上（设计 Q10） */
    private void requireSamePeriodAsBalanceSheet(String period) {
        FinVoucher opening = findOpeningVoucher();
        if (opening == null) return;
        String balancePeriod = periodOfBizNo(opening.getBizNo());
        if (balancePeriod != null && !balancePeriod.equals(period)) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "科目期初的启用期间是 " + balancePeriod + "，往来期初必须与之相同（当前提交 " + period + "）");
        }
    }

    /**
     * 重建守卫（设计 D7）：任何一行已被核销就不能整体重建。
     *
     * <p>重建是"逻辑删旧行 + 插新行"，而核销单的 {@code target_id} 指向旧行——
     * 旧行一删，那笔已收的款在账龄/明细/对账里全部失去落点（与 M39 坑 34 同类：
     * 处置类动作把账面数定格之后，相关的反做动作必须拦住）。
     */
    private void guardSettled(List<FinReceivable> receivables, List<FinPayable> payables) {
        List<String> blocked = new ArrayList<>();
        Map<Long, PartnerRef> customers = partners(PartnerDirectory.TYPE_CUSTOMER, customerIds(receivables));
        Map<Long, PartnerRef> suppliers = partners(PartnerDirectory.TYPE_SUPPLIER, supplierIds(payables));
        for (FinReceivable ar : receivables) {
            if (nz(ar.getSettledAmount()).signum() > 0) {
                blocked.add("客户 " + displayName(customers, ar.getCustomerId()) + " 的期初应收 " + ar.getDocNo()
                        + " 已核销 ¥" + nz(ar.getSettledAmount()).toPlainString());
            }
        }
        for (FinPayable ap : payables) {
            if (nz(ap.getSettledAmount()).signum() > 0) {
                blocked.add("供应商 " + displayName(suppliers, ap.getSupplierId()) + " 的期初应付 " + ap.getDocNo()
                        + " 已核销 ¥" + nz(ap.getSettledAmount()).toPlainString());
            }
        }
        if (!blocked.isEmpty()) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "期初往来已被核销，不能重建（请先作废对应的核销单）：" + String.join("；", blocked));
        }
    }

    // ---------------------------------------------------------------- 内部：取数

    private List<FinReceivable> openingReceivables() {
        return receivableMapper.selectList(new LambdaQueryWrapper<FinReceivable>()
                .eq(FinReceivable::getBizType, BIZ_TYPE)
                .orderByAsc(FinReceivable::getDocNo));
    }

    private List<FinPayable> openingPayables() {
        return payableMapper.selectList(new LambdaQueryWrapper<FinPayable>()
                .eq(FinPayable::getBizType, BIZ_TYPE)
                .orderByAsc(FinPayable::getDocNo));
    }

    private FinVoucher findOpeningVoucher() {
        return voucherMapper.selectOne(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, FinanceService.BIZ_TYPE_OPENING)
                .eq(FinVoucher::getBizId, 0L)
                .last("LIMIT 1"));
    }

    /** 期初凭证 1122 借方净额（借 − 贷）、2202 贷方净额（贷 − 借） */
    private void glBalance(OpeningArapView view, FinVoucher openingVoucher) {
        if (openingVoucher == null) return;
        List<FinVoucherLine> lines = voucherLineMapper.selectList(new LambdaQueryWrapper<FinVoucherLine>()
                .eq(FinVoucherLine::getVoucherId, openingVoucher.getId())
                .in(FinVoucherLine::getSubjectCode, List.of(SUBJECT_AR, SUBJECT_AP)));
        BigDecimal ar = BigDecimal.ZERO;
        BigDecimal ap = BigDecimal.ZERO;
        for (FinVoucherLine line : lines) {
            if (SUBJECT_AR.equals(line.getSubjectCode())) {
                ar = ar.add(nz(line.getDebitAmount())).subtract(nz(line.getCreditAmount()));
            } else {
                ap = ap.add(nz(line.getCreditAmount())).subtract(nz(line.getDebitAmount()));
            }
        }
        view.setGlReceivable(ar.setScale(4, RoundingMode.HALF_UP));
        view.setGlPayable(ap.setScale(4, RoundingMode.HALF_UP));
    }

    /**
     * 到期日缺省值 = 单据日 + 往来单位账期天数（客户取 {@code base_customer.credit_days}、
     * 供应商取 {@code base_supplier.credit_days}），没设置则 30 天。
     *
     * <p>账期天数经 {@link PartnerRef} 带过来——finance 不依赖 base，不能直接查客户表（设计 D6）。
     */
    private LocalDate defaultDueDate(Prepared p, Map<Long, PartnerRef> customers, Map<Long, PartnerRef> suppliers) {
        PartnerRef ref = DIR_AR.equals(p.direction()) ? customers.get(p.partnerId()) : suppliers.get(p.partnerId());
        int days = ref != null && ref.creditDays() != null ? ref.creditDays() : DEFAULT_CREDIT_DAYS;
        return p.bizDate().plusDays(days);
    }

    // ---------------------------------------------------------------- 内部：工具

    private Map<Long, PartnerRef> partners(String type, Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) return Map.of();
        // 多实现必须自己择一（getIfAvailable 会抛 NoUniqueBeanDefinitionException，坑 53）
        return partnerDirectory.orderedStream()
                .map(d -> d.load(type, ids))
                .filter(m -> m != null && !m.isEmpty())
                .findFirst()
                .orElse(Map.of());
    }

    private static String name(Map<Long, PartnerRef> map, Long id) {
        PartnerRef ref = map.get(id);
        return ref == null ? null : ref.name();
    }

    private static String code(Map<Long, PartnerRef> map, Long id) {
        PartnerRef ref = map.get(id);
        return ref == null ? null : ref.code();
    }

    private static String displayName(Map<Long, PartnerRef> map, Long id) {
        PartnerRef ref = map.get(id);
        return ref == null ? String.valueOf(id) : ref.name();
    }

    private static OpeningArapView.Line addLine(OpeningArapView view, String direction) {
        OpeningArapView.Line line = new OpeningArapView.Line();
        line.setDirection(direction);
        view.getLines().add(line);
        return line;
    }

    private static Set<Long> customerIds(List<FinReceivable> list) {
        Set<Long> ids = new LinkedHashSet<>();
        for (FinReceivable ar : list) {
            if (ar.getCustomerId() != null) ids.add(ar.getCustomerId());
        }
        return ids;
    }

    private static Set<Long> supplierIds(List<FinPayable> list) {
        Set<Long> ids = new LinkedHashSet<>();
        for (FinPayable ap : list) {
            if (ap.getSupplierId() != null) ids.add(ap.getSupplierId());
        }
        return ids;
    }

    private static Set<Long> partnerIds(List<Prepared> prepared, String direction) {
        Set<Long> ids = new LinkedHashSet<>();
        for (Prepared p : prepared) {
            if (direction.equals(p.direction())) ids.add(p.partnerId());
        }
        return ids;
    }

    private static String periodOfBizNo(String bizNo) {
        if (!StringUtils.hasText(bizNo) || !bizNo.startsWith(BIZ_NO_PREFIX)) return null;
        return bizNo.substring(BIZ_NO_PREFIX.length());
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }
}
