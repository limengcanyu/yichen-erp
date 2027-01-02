package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.UserDisplayPort;
import com.yichen.finance.constant.VoucherBizType;
import com.yichen.finance.dto.InvoiceNetRow;
import com.yichen.finance.dto.ArapAdjustSource;
import com.yichen.finance.dto.ArapCreateRequest;
import com.yichen.finance.dto.BackfillResult;
import com.yichen.finance.dto.SettleRequest;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinArapAdjust;
import com.yichen.finance.entity.FinPayable;
import com.yichen.finance.entity.FinPaymentRun;
import com.yichen.finance.entity.FinReceivable;
import com.yichen.finance.entity.FinPrepayment;
import com.yichen.finance.entity.FinSettlement;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.entity.FinVoucherLine;
import com.yichen.finance.mapper.FinArapAdjustMapper;
import com.yichen.finance.mapper.FinPayableMapper;
import com.yichen.finance.mapper.FinPaymentRunMapper;
import com.yichen.finance.mapper.FinReceivableMapper;
import com.yichen.finance.mapper.FinInvoiceMapper;
import com.yichen.finance.mapper.FinPrepaymentMapper;
import com.yichen.finance.mapper.FinSettlementMapper;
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
import java.time.format.DateTimeFormatter;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 应收应付服务：业务审核时自动生成往来、部分/全额核销（同步记账）
 * <p>利润表已迁出到 {@link ProfitStatementService}（M51）——应收应付与损益表本来无关
 * <p>核销记账口径见 docs/settlement-voucher-design.md
 */
@Service
@RequiredArgsConstructor
public class ArapService {

    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");

    /** 结算科目：现金 / 银行（OTHER 暂按银行处理，见设计文档 C3） */
    private static final String SUBJECT_CASH = "1001";
    private static final String SUBJECT_BANK = "1002";
    private static final String SUBJECT_AR = "1122";
    private static final String SUBJECT_AP = "2202";
    /** M64：预付账款（M53 已有科目）。只由预付冲抵使用，手工核销页不开放 PREPAY（见 prepayment-design §3 D3） */
    private static final String SUBJECT_PREPAY = "1123";
    /**
     * M79：应收票据（收票时借方科目；背书抵付时贷方科目）。
     * <p>它是<b>票据结算</b>的唯一科目出口——托收/贴现再怎么走也都是从 1121 出发，
     * 项目没有 1012 等「其他货币资金」科目，不要在这里补第二份映射（坑 61）。
     */
    private static final String SUBJECT_BILL = "1121";
    /**
     * M80：应付票据（我方开票给供应商时的贷方科目）。
     * <p>与 {@link #SUBJECT_BILL} 是<b>两个方向</b>的两个科目：1121 = 客户给我的票（资产），
     * 2201 = 我开给供应商的票（负债）。合并成一个方法映射会把开票写成「借 2202 / 贷 1121」，
     * 把负债记成资产（M80 §3.3 D12）。
     */
    private static final String SUBJECT_BILL_PAYABLE = "2201";
    /** 结算方式：票据（应收侧）。只能由 {@link #settleWithBill} 内部传入，手工核销传它直接拒（M79 §5-①） */
    public static final String METHOD_BILL = "BILL";
    /** 结算方式：应付票据（我方开票）。同 BILL，只能由 {@link #settleWithBill} 内部传入（M80 §5-①） */
    public static final String METHOD_BILL_PAYABLE = "BILL_PAYABLE";

    /** 收款 / 付款凭证类型：方向是报表与审计的第一分类位，特意分成两个值 */
    public static final String BIZ_TYPE_RECEIPT = "RECEIPT";
    public static final String BIZ_TYPE_PAYMENT = "PAYMENT";
    /**
     * 核销冲销凭证：作废一笔核销时出的红字反向凭证，bizId = 核销单 id。
     * <p>不与 RECEIPT/PAYMENT 混用同一个 bizType，否则「一正一反」查询时分不清谁冲谁
     * （见 docs/settlement-reversal-design.md §5-Q6）
     */
    public static final String BIZ_TYPE_SETTLE_REVERSAL = "SETTLE_REVERSAL";

    private final CollectionLogService collectionLogService;
    private final FinReceivableMapper receivableMapper;
    private final FinPayableMapper payableMapper;
    private final FinSettlementMapper settlementMapper;
    /** M101：只在「作废带批次的核销行」时读一次批号，用来点名该去作废哪张批 */
    private final FinPaymentRunMapper paymentRunMapper;
    /** M102：作废守卫按 batch_type 分流时要取收款批单号，只在这一个分支用 */
    private final com.yichen.finance.mapper.FinReceiptRunMapper receiptRunMapper;
    private final FinInvoiceMapper invoiceMapper;
    private final FinVoucherMapper voucherMapper;
    private final FinVoucherLineMapper voucherLineMapper;
    private final FinPrepaymentMapper prepaymentMapper;
    /** M83：冲减流水，只由本类两个 reduce 方法写（见 FinArapAdjust 注释） */
    private final FinArapAdjustMapper arapAdjustMapper;
    private final FinanceService financeService;

    /** 用户档案（M84 应收业务员姓名回填 / 补录校验）。多实现保护见坑 53。 */
    private final org.springframework.beans.factory.ObjectProvider<UserDisplayPort> userPortProvider;

    /** 销售出库审核后生成应收（幂等） */
    @Transactional
    public FinReceivable ensureReceivable(ArapCreateRequest req) {
        FinReceivable existing = receivableMapper.selectOne(new LambdaQueryWrapper<FinReceivable>()
                .eq(FinReceivable::getBizType, req.getBizType())
                .eq(FinReceivable::getBizId, req.getBizId())
                .last("LIMIT 1"));
        if (existing != null) return existing;
        if (req.getPartnerId() == null || req.getAmount() == null || req.getAmount().signum() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "应收客户或金额无效");
        }
        FinReceivable ar = new FinReceivable();
        ar.setCustomerId(req.getPartnerId());
        ar.setBizType(req.getBizType());
        ar.setBizId(req.getBizId());
        ar.setBizNo(req.getBizNo());
        ar.setAmount(req.getAmount().setScale(4, RoundingMode.HALF_UP));
        // 价税分离（M145）：amount 仍是含税合计（账龄/信用敞口/资金计划都读它），
        // net/tax 只做分析用；不传就留空（历史口径，关账检查不会碰）
        ar.setNetAmount(req.getNetAmount() == null ? null : req.getNetAmount().setScale(4, RoundingMode.HALF_UP));
        ar.setTaxAmount(req.getTaxAmount() == null ? null : req.getTaxAmount().setScale(4, RoundingMode.HALF_UP));
        ar.setSettledAmount(BigDecimal.ZERO);
        ar.setInvoicedAmount(BigDecimal.ZERO);
        ar.setDueDate(req.getDueDate());
        // 账龄基准日：优先业务单据日期，缺省用当天（M50）
        ar.setBizDate(req.getBizDate() != null ? req.getBizDate() : LocalDate.now());
        // 业务员快照：调用方取「订单签单人 → 客户归属」兜底后传进来；null = 未分派（M84）
        ar.setSalesmanId(req.getSalesmanId());
        ar.setStatus("OPEN");
        ar.setRemark(req.getRemark());
        ar.setDocNo(nextDocNo("YS", receivableMapper.selectList(null)));
        receivableMapper.insert(ar);
        return ar;
    }

    /** 采购入库审核后生成应付（幂等） */
    @Transactional
    public FinPayable ensurePayable(ArapCreateRequest req) {
        FinPayable existing = payableMapper.selectOne(new LambdaQueryWrapper<FinPayable>()
                .eq(FinPayable::getBizType, req.getBizType())
                .eq(FinPayable::getBizId, req.getBizId())
                .last("LIMIT 1"));
        if (existing != null) return existing;
        if (req.getPartnerId() == null || req.getAmount() == null || req.getAmount().signum() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "应付供应商或金额无效");
        }
        FinPayable ap = new FinPayable();
        ap.setSupplierId(req.getPartnerId());
        ap.setBizType(req.getBizType());
        ap.setBizId(req.getBizId());
        ap.setBizNo(req.getBizNo());
        ap.setAmount(req.getAmount().setScale(4, RoundingMode.HALF_UP));
        // 价税分离（M144）：amount 仍是含税合计，net/tax 只做分析用；不传就留空（历史口径）
        ap.setNetAmount(req.getNetAmount() == null ? null : req.getNetAmount().setScale(4, RoundingMode.HALF_UP));
        ap.setTaxAmount(req.getTaxAmount() == null ? null : req.getTaxAmount().setScale(4, RoundingMode.HALF_UP));
        ap.setSettledAmount(BigDecimal.ZERO);
        ap.setInvoicedAmount(BigDecimal.ZERO);
        ap.setDueDate(req.getDueDate());
        // 账龄基准日：优先业务单据日期，缺省用当天（M50）
        ap.setBizDate(req.getBizDate() != null ? req.getBizDate() : LocalDate.now());
        ap.setStatus("OPEN");
        ap.setRemark(req.getRemark());
        ap.setDocNo(nextDocNo("YF", payableMapper.selectList(null)));
        payableMapper.insert(ap);
        return ap;
    }

    /**
     * 冲减应付（M43 采购退货）：把某一笔业务已生成的应付金额减掉，守卫「已核销 + 已开票」。
     *
     * <p>为什么冲原行而不是生成一条负向应付：核销入口 {@code settle} 断言「核销额 ≤ amount − settled」、
     * 账龄分档、status 三处都按正数金额写死，负 amount 要全改一遍；冲原行则<b>行数不变、口径零改动</b>。
     * 台账上多一行负数还会让核销界面误操作。</p>
     *
     * <p>可冲减额 = {@code amount − settled − invoiced}：已开票的部分要退得先红冲发票，
     * 已核销的部分要退得先反核销（本系统没有反核销动作，所以直接拦住）。</p>
     *
     * @return 实际冲减的应付行；没有应付行时返回 {@code null}（入库金额为 0 的单据不会有应付）
     */
    @Transactional
    public FinPayable reducePayable(String bizType, Long bizId, BigDecimal amount, String remark) {
        return reducePayable(bizType, bizId, amount, remark, null);
    }

    /**
     * 冲减应付，并把这次冲减记进 {@code fin_arap_adjust}（M83）。
     *
     * <p>{@code source} 为 null 时不记流水（保持旧行为）；退货入口必须传，否则对账单倒推不出
     * 「某日当时的金额」（{@code docs/arap-statement-design.md} D1）。</p>
     */
    @Transactional
    public FinPayable reducePayable(String bizType, Long bizId, BigDecimal amount, String remark,
                                    ArapAdjustSource source) {
        return reducePayable(bizType, bizId, amount, null, null, remark, source);
    }

    /**
     * 冲减应付，同时按退货行的价税拆分回减原行的净额与税额（M144）。
     *
     * <p>为什么必须一起回减：{@code amount} 是含税合计，退货把含税金额减掉了、却让
     * {@code net_amount + tax_amount} 仍等于退货前的数，两者就对不上；关账检查
     * {@code TAX_SPLIT_INCONSISTENT} 会把「每一张被退过货的入库单」都报成异常。</p>
     *
     * <p>{@code netAmount} / {@code taxAmount} 传 null 表示「不调整净税」（历史应付行本来就没有拆分，
     * 应付侧也保持 null，检查不会碰它）。原行的两列任一为 null 时同样不动——那是 V108 之前的历史行。</p>
     */
    @Transactional
    public FinPayable reducePayable(String bizType, Long bizId, BigDecimal amount,
                                    BigDecimal netAmount, BigDecimal taxAmount,
                                    String remark, ArapAdjustSource source) {
        if (amount == null || amount.signum() <= 0) return null;
        FinPayable ap = payableMapper.selectOne(new LambdaQueryWrapper<FinPayable>()
                .eq(FinPayable::getBizType, bizType)
                .eq(FinPayable::getBizId, bizId)
                .last("LIMIT 1"));
        if (ap == null) return null;
        BigDecimal total = nz(ap.getAmount());
        BigDecimal settled = nz(ap.getSettledAmount());
        BigDecimal invoiced = nz(ap.getInvoicedAmount());
        BigDecimal available = total.subtract(settled).subtract(invoiced);
        if (amount.compareTo(available) > 0) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "该笔应付已核销 " + settled.stripTrailingZeros().toPlainString()
                            + "、已开票 " + invoiced.stripTrailingZeros().toPlainString()
                            + "，可冲减金额只剩 " + available.stripTrailingZeros().toPlainString()
                            + "（需先红冲发票或反核销）");
        }
        BigDecimal newAmount = total.subtract(amount);
        ap.setAmount(newAmount.setScale(4, RoundingMode.HALF_UP));
        if (netAmount != null && ap.getNetAmount() != null) {
            ap.setNetAmount(nz(ap.getNetAmount()).subtract(netAmount).setScale(4, RoundingMode.HALF_UP));
        }
        if (taxAmount != null && ap.getTaxAmount() != null) {
            ap.setTaxAmount(nz(ap.getTaxAmount()).subtract(taxAmount).setScale(4, RoundingMode.HALF_UP));
        }
        ap.setStatus(newAmount.subtract(settled).signum() <= 0
                ? "SETTLED" : (settled.signum() > 0 ? "PARTIAL" : "OPEN"));
        ap.setRemark(StringUtils.hasText(ap.getRemark())
                ? ap.getRemark() + "；" + remark : remark);
        payableMapper.updateById(ap);
        appendAdjust(FinArapAdjust.TYPE_PAYABLE, ap.getId(), ap.getBizType(), ap.getBizNo(),
                ap.getSupplierId(), amount, remark, source);
        return ap;
    }

    /**
     * 冲减应收（M44 销售退货）：把某一笔业务已生成的应收金额减掉，守卫「已核销 + 已开票」。
     *
     * <p>{@link #reducePayable} 的镜像，理由同它：冲原行而不是插负向应收，核销入口、账龄分档、
     * status 三处都按正数金额写死，冲原行能让行数与口径都不动。</p>
     *
     * <p>可冲减额 = {@code amount − settled − invoiced}：已开票的要退得先红冲发票，
     * 已核销的要退得先反核销（本系统没有反核销动作，所以直接拦住并点名）。</p>
     *
     * @return 实际冲减的应收行；没有应收行时返回 {@code null}（出库金额为 0 的单据不会有应收）
     */
    @Transactional
    public FinReceivable reduceReceivable(String bizType, Long bizId, BigDecimal amount, String remark) {
        return reduceReceivable(bizType, bizId, amount, remark, null);
    }

    /**
     * 冲减应收，并把这次冲减记进 {@code fin_arap_adjust}（M83）。{@link #reducePayable} 的镜像。
     */
    @Transactional
    public FinReceivable reduceReceivable(String bizType, Long bizId, BigDecimal amount, String remark,
                                          ArapAdjustSource source) {
        return reduceReceivable(bizType, bizId, amount, null, null, remark, source);
    }

    /**
     * 冲减应收并同步回减净额/税额（M145）。{@code reducePayable} 7 参重载的镜像。
     *
     * <p>为什么必须一起减：{@code net_amount + tax_amount} 必须恒等于 {@code amount}。只减含税合计
     * 会让「净额 + 税额」停在旧值上，关账检查 {@code TAX_SPLIT_INCONSISTENT} 把**每一张被退过货的
     * 出库单**都报成异常——这正是 M144 在采购侧真机踩到的坑 265，销售侧一次做对。</p>
     *
     * <p>{@code netAmount} / {@code taxAmount} 传 null 表示「不调整净税」；原行两列任一为 null
     * （V109 之前的历史应收）时同样不动。</p>
     */
    @Transactional
    public FinReceivable reduceReceivable(String bizType, Long bizId, BigDecimal amount,
                                          BigDecimal netAmount, BigDecimal taxAmount,
                                          String remark, ArapAdjustSource source) {
        if (amount == null || amount.signum() <= 0) return null;
        FinReceivable ar = receivableMapper.selectOne(new LambdaQueryWrapper<FinReceivable>()
                .eq(FinReceivable::getBizType, bizType)
                .eq(FinReceivable::getBizId, bizId)
                .last("LIMIT 1"));
        if (ar == null) return null;
        BigDecimal total = nz(ar.getAmount());
        BigDecimal settled = nz(ar.getSettledAmount());
        BigDecimal invoiced = nz(ar.getInvoicedAmount());
        BigDecimal available = total.subtract(settled).subtract(invoiced);
        if (amount.compareTo(available) > 0) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "该笔应收已核销 " + settled.stripTrailingZeros().toPlainString()
                            + "、已开票 " + invoiced.stripTrailingZeros().toPlainString()
                            + "，可冲减金额只剩 " + available.stripTrailingZeros().toPlainString()
                            + "（需先红冲发票或反核销）");
        }
        BigDecimal newAmount = total.subtract(amount);
        ar.setAmount(newAmount.setScale(4, RoundingMode.HALF_UP));
        if (netAmount != null && ar.getNetAmount() != null) {
            ar.setNetAmount(nz(ar.getNetAmount()).subtract(netAmount).setScale(4, RoundingMode.HALF_UP));
        }
        if (taxAmount != null && ar.getTaxAmount() != null) {
            ar.setTaxAmount(nz(ar.getTaxAmount()).subtract(taxAmount).setScale(4, RoundingMode.HALF_UP));
        }
        ar.setStatus(newAmount.subtract(settled).signum() <= 0
                ? "SETTLED" : (settled.signum() > 0 ? "PARTIAL" : "OPEN"));
        ar.setRemark(StringUtils.hasText(ar.getRemark())
                ? ar.getRemark() + "；" + remark : remark);
        receivableMapper.updateById(ar);
        appendAdjust(FinArapAdjust.TYPE_RECEIVABLE, ar.getId(), ar.getBizType(), ar.getBizNo(),
                ar.getCustomerId(), amount, remark, source);
        return ar;
    }

    /**
     * 追加一行冲减流水（M83）。{@code source} 为 null 时什么都不做。
     *
     * <p>唯一键 {@code (tenant_id, arap_type, biz_type, biz_id, target_id)} 兜「同一退货单重复冲同一原单」：
     * 撞键抛 {@link BusinessException} 并让整个事务回滚——冲减本身不是幂等动作
     * （原单 amount 已经被改小过），静默吞掉会让「金额被减了两次、流水只记一次」两张表都对不上。</p>
     */
    private void appendAdjust(String arapType, Long targetId, String targetBizType, String targetBizNo,
                              Long partnerId, BigDecimal amount, String remark, ArapAdjustSource source) {
        if (source == null) return;
        FinArapAdjust adj = new FinArapAdjust();
        adj.setArapType(arapType);
        adj.setTargetId(targetId);
        adj.setTargetBizType(targetBizType);
        adj.setTargetBizNo(targetBizNo);
        adj.setPartnerId(partnerId);
        adj.setAmount(amount.setScale(4, RoundingMode.HALF_UP));
        // 冲减发生日取来源单据业务日期：对账单按它落期间，不能用 created_time（那是写库时间）
        adj.setAdjustDate(source.bizDate() != null ? source.bizDate() : LocalDate.now());
        adj.setBizType(source.bizType());
        adj.setBizId(source.bizId());
        adj.setBizNo(source.bizNo());
        adj.setRemark(remark);
        try {
            arapAdjustMapper.insert(adj);
        } catch (org.springframework.dao.DuplicateKeyException e) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "该单据已冲减过这一笔" + ("RECEIVABLE".equals(arapType) ? "应收" : "应付")
                            + "，不能重复冲减（" + (source.bizNo() == null ? "" : source.bizNo() + "）"));
        }
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    // ------------------------------------------------------------ 只读：供业务侧算「已付/未付」

    /**
     * 批量取应付单（M62）。空集合直接返回空表——{@code selectBatchIds(empty)} 会拼出 {@code IN ()}。
     */
    public List<FinPayable> payablesByIds(Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        return payableMapper.selectBatchIds(ids);
    }

    /**
     * 某个时点的「已核销金额」重放（M62 起的<b>唯一实现</b>）。
     *
     * <p>口径与账龄表一致（{@code docs/ar-ap-aging-design.md}，坑 63）：
     * {@code settle_date <= asOf AND (未作废 OR 作废日期 > asOf)}。
     * <b>不能</b>读 {@code settled_amount}——那是当前值，带 asOf 必然错。
     *
     * <p>反例：今天收、今天又作废的一笔，{@code settle_date} 仍是今天；
     * 只有再判 {@code reversed_date > asOf} 才能把「历史时点当时还没作废」区分开。
     *
     * @param settleType RECEIVE / PAY
     * @param targetIds  应收/应付单 id；空集合返回空 Map
     * @param asOf       截止日，null 取今天
     */
    public Map<Long, BigDecimal> settledMap(String settleType, Collection<Long> targetIds, LocalDate asOf) {
        Map<Long, BigDecimal> out = new HashMap<>();
        if (!StringUtils.hasText(settleType) || targetIds == null || targetIds.isEmpty()) {
            return out;
        }
        LocalDate day = asOf == null ? LocalDate.now() : asOf;
        List<FinSettlement> rows = settlementMapper.selectList(new LambdaQueryWrapper<FinSettlement>()
                .eq(FinSettlement::getSettleType, settleType.toUpperCase())
                .in(FinSettlement::getTargetId, targetIds)
                .le(FinSettlement::getSettleDate, day)
                .and(w -> w.ne(FinSettlement::getStatus, FinSettlement.STATUS_REVERSED)
                        .or().gt(FinSettlement::getReversedDate, day)));
        for (FinSettlement s : rows) {
            out.merge(s.getTargetId(), nz(s.getAmount()), BigDecimal::add);
        }
        return out;
    }

    /**
     * 某个时点的「已开进项票金额」（M63）重放：{@code status='ISSUED'}、
     * {@code invoice_date <= asOf}，正票加、红字减、作废排除。
     *
     * <p>与 {@link #settledMap} 并列：这两个都是「当前值字段没有历史」的补救，
     * 报表一律走这里，<b>不要</b>读 {@code fin_payable.invoiced_amount}（坑 63）。
     *
     * @param payableIds 应付单 id；空集合返回空 Map（不查库）
     * @param asOf       截止日，null 取今天
     */
    public Map<Long, BigDecimal> invoicedMap(Collection<Long> payableIds, LocalDate asOf) {
        Map<Long, BigDecimal> out = new HashMap<>();
        if (payableIds == null || payableIds.isEmpty()) {
            return out;
        }
        LocalDate day = asOf == null ? LocalDate.now() : asOf;
        for (InvoiceNetRow row : invoiceMapper.sumInputInvoicedByPayables(payableIds, day)) {
            out.merge(row.getTargetId(), nz(row.getNetAmount()), BigDecimal::add);
        }
        return out;
    }

    public IPage<FinReceivable> receivables(long pageNum, long pageSize, Long customerId, String status, String keyword) {
        LambdaQueryWrapper<FinReceivable> wrapper = new LambdaQueryWrapper<>();
        if (customerId != null) wrapper.eq(FinReceivable::getCustomerId, customerId);
        if (StringUtils.hasText(status)) wrapper.eq(FinReceivable::getStatus, status);
        if (StringUtils.hasText(keyword)) {
            wrapper.and(w -> w.like(FinReceivable::getDocNo, keyword).or().like(FinReceivable::getBizNo, keyword));
        }
        wrapper.orderByDesc(FinReceivable::getCreatedTime);
        IPage<FinReceivable> page = receivableMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
        fillSalesmanNames(page.getRecords());
        // M85：催收概况（次数/最近催收/当前承诺），列表要能一眼看出哪笔催过
        collectionLogService.fillCollectionSummary(page.getRecords());
        return page;
    }

    /**
     * 回填业务员姓名（M84）。取不到用户组件就跳过——列表只是少一列名字，不该整个接口 500。
     */
    private void fillSalesmanNames(List<FinReceivable> rows) {
        if (rows == null || rows.isEmpty()) return;
        List<Long> ids = rows.stream().map(FinReceivable::getSalesmanId).filter(java.util.Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) return;
        UserDisplayPort port = userPortProvider.orderedStream().findFirst().orElse(null);
        if (port == null) return;
        Map<Long, String> names = port.displayNames(ids);
        for (FinReceivable ar : rows) {
            if (ar.getSalesmanId() != null) ar.setSalesmanName(names.get(ar.getSalesmanId()));
        }
    }

    /**
     * 补录未分派应收的业务员（M84 D15）。
     *
     * <p>只允许 {@code null → 某人}，不允许 {@code A → B}：已归属的应收再改人，
     * 等于改写「这笔钱当时是谁的责任」，没有业务凭据可依（要转移责任得走核销后重新开单/内部结算）。
     * 已结清的应收也允许补录——它不进账龄，补录只是把历史档案补完整。
     *
     * <p>并发用<b>条件更新</b>（{@code WHERE salesman_id IS NULL}）+ 检查影响行数（坑 52）：
     * 两个请求同时补录，后到的那一方必须报错，不能静默覆盖。
     */
    @Transactional
    public void assignSalesman(Long id, Long salesmanId) {
        if (salesmanId == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请指定业务员");
        }
        FinReceivable ar = receivableMapper.selectById(id);
        if (ar == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "应收单不存在");
        }
        if (ar.getSalesmanId() != null) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "该应收已归属业务员，不能改（只允许补录未分派的历史单）");
        }
        UserDisplayPort port = userPortProvider.orderedStream().findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.SYSTEM_ERROR, "用户档案组件不可用，无法补录业务员"));
        if (port.load(List.of(salesmanId)).isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "指定的业务员不存在");
        }
        int rows = receivableMapper.update(null, new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<FinReceivable>()
                .eq(FinReceivable::getId, id)
                .isNull(FinReceivable::getSalesmanId)
                .set(FinReceivable::getSalesmanId, salesmanId));
        if (rows == 0) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "该应收的业务员已被他人补录，请刷新后重试");
        }
    }

    public IPage<FinPayable> payables(long pageNum, long pageSize, Long supplierId, String status, String keyword) {
        LambdaQueryWrapper<FinPayable> wrapper = new LambdaQueryWrapper<>();
        if (supplierId != null) wrapper.eq(FinPayable::getSupplierId, supplierId);
        if (StringUtils.hasText(status)) wrapper.eq(FinPayable::getStatus, status);
        if (StringUtils.hasText(keyword)) {
            wrapper.and(w -> w.like(FinPayable::getDocNo, keyword).or().like(FinPayable::getBizNo, keyword));
        }
        wrapper.orderByDesc(FinPayable::getCreatedTime);
        return payableMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
    }

    /**
     * 核销：支持部分/全额，超额抛 10001；每次核销写流水，并**同一事务内记账**。
     * <p>记账失败（含核销日期落在已关账期间 → 30004）整笔回滚：应收应付金额不变、流水不留行。
     * 这条是硬约束——允许「核销成功但没记账」正是 M36 发现账实不符的成因。
     */
    @Transactional
    public void settle(String type, Long id, SettleRequest req) {
        // 预付冲抵只能走 PrepaymentService：手工核销传 PREPAY 会绕过预付单余额校验（D3）
        if (FinPrepayment.METHOD_PREPAY.equalsIgnoreCase(req.getMethod() == null ? "" : req.getMethod().trim())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "预付冲抵请在「预付款」页面操作，核销方式请选现金或银行");
        }
        // M79/M80：票据核销只能由对应票据服务走 settleWithBill，手工传会造出「有凭证没票据」的核销
        String method = req.getMethod() == null ? "" : req.getMethod().trim();
        if (METHOD_BILL.equalsIgnoreCase(method)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "票据结算请在「应收票据」页面登记");
        }
        if (METHOD_BILL_PAYABLE.equalsIgnoreCase(method)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "票据结算请在「应付票据」页面登记");
        }
        doSettle(type, id, req, null, null);
    }

    /**
     * M64：用预付款冲抵应付（内部入口，只由 {@code PrepaymentService.apply} 调用）。
     * <p>与普通核销的唯一差别：结算方式固定 PREPAY（贷记 1123）、流水记下 {@code prepayment_id}、
     * 并在这里扣减预付单余额——三件事必须与应付回写、凭证记账同一事务。
     */
    @Transactional
    public void settleWithPrepayment(String type, Long id, SettleRequest req, Long prepaymentId) {
        if (prepaymentId == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "缺少预付单");
        }
        doSettle(type, id, req, prepaymentId, null);
    }

    /**
     * M79：用票据核销往来（内部入口，只由 {@code BillReceivableService} 调用）。
     * <p>与普通核销的唯一差别：结算方式固定 {@code BILL}（科目 1121），凭证摘要把「收票据/票据背书」
     * 写清楚而不是「收款核销」——否则明细账上这笔会被读成现金收款，财务查 1002 时找不到对应流水。
     *
     * @param billNo 票据单号，进摘要与 {@code fin_settlement.remark}
     * @return 核销单与记账凭证（调用方要回填票据的 {@code settlement_id / settle_voucher_*}）
     */
    @Transactional
    public BillSettleResult settleWithBill(String type, Long id, SettleRequest req, String billNo) {
        if (!StringUtils.hasText(billNo)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "缺少票据单号");
        }
        return doSettle(type, id, req, null, billNo);
    }

    /** 票据核销的回执：核销单 + 记账凭证（M79） */
    public record BillSettleResult(FinSettlement settlement, FinVoucher voucher) {
    }

    /**
     * M101：付款批里的**一行**核销 —— 回写一张应付 + 落一条 {@code fin_settlement}（带 {@code batch_id}），
     * <b>不在这里出凭证</b>：整批的凭证由 {@code PaymentRunService#post} 用一条 2202 借方行汇总记一张。
     *
     * <p>为什么要把这条从 {@link #doSettle} 拆出来，而不是给 {@code doSettle} 加个开关：{@code doSettle}
     * 的返回类型就是「核销单 + 凭证」，加开关会让它返回一个凭证为 null 的对象，调用方每一处都得判空
     * （M45 的作废逻辑、票据回填、预付回写全依赖那张凭证）。拆出来的一行只做三件事，语义干净。
     *
     * <p>校验与 {@code doSettle} 同源、同一套错误码：状态必须 OPEN/PARTIAL、金额 ≤ 未结额、
     * 回写走 {@code updateById} 并查影响行数（坑 52：并发下别人可能刚核销过这张单）。
     *
     * @param runDocNo 付款批单号，写进核销行摘要，出纳拿批号能一跳查到每条明细
     */
    @Transactional
    public FinSettlement settleForRun(Long payableId, BigDecimal amount, LocalDate payDate, String method,
                                      Long runId, String runDocNo) {
        if (amount == null || amount.signum() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "付款金额必须大于 0");
        }
        FinPayable ap = payableMapper.selectById(payableId);
        if (ap == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "应付单不存在：" + payableId);
        }
        if (!"OPEN".equals(ap.getStatus()) && !"PARTIAL".equals(ap.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "应付单 " + ap.getDocNo() + " 当前状态为 " + ap.getStatus() + "，不能再付款");
        }
        BigDecimal total = ap.getAmount() == null ? BigDecimal.ZERO : ap.getAmount();
        BigDecimal settled = ap.getSettledAmount() == null ? BigDecimal.ZERO : ap.getSettledAmount();
        BigDecimal remaining = total.subtract(settled);
        BigDecimal amt = amount.setScale(4, RoundingMode.HALF_UP);
        if (amt.compareTo(remaining) > 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "应付单 " + ap.getDocNo() + " 付款金额超过未结金额（剩余 " + remaining.toPlainString() + "）");
        }
        BigDecimal newSettled = settled.add(amt);
        ap.setSettledAmount(newSettled);
        ap.setStatus(newSettled.compareTo(total) >= 0 ? "SETTLED" : "PARTIAL");
        requireUpdated(payableMapper.updateById(ap), "应付单 " + ap.getDocNo());

        FinSettlement record = new FinSettlement();
        record.setSettleType("PAY");
        record.setTargetId(payableId);
        record.setAmount(amt);
        record.setSettleDate(payDate);
        record.setMethod(method);
        record.setStatus(FinSettlement.STATUS_NORMAL);
        record.setBatchId(runId);
        record.setBatchType(FinSettlement.BATCH_TYPE_PAYMENT_RUN);
        record.setRemark("付款批 " + runDocNo + " / " + ap.getDocNo());
        record.setDocNo(nextSettlementDocNo());
        settlementMapper.insert(record);
        return record;
    }

    /**
     * M102：收款批执行时逐张应收核销 —— 只回写应收 + 落核销行，**不出凭证**（凭证由批次承担）。
     *
     * <p>与 {@link #settleForRun} 完全镜像，只改三个地方：方向（RECEIVE）、目标表（应收）、
     * 批种（{@code RECEIPT_RUN}）。校验与 {@code doSettle} 同源、同一套错误码，
     * 回写走 {@code updateById} 并查影响行数（坑 52）。
     */
    @Transactional
    public FinSettlement settleForReceiptRun(Long receivableId, BigDecimal amount, LocalDate receiptDate,
                                             String method, Long runId, String runDocNo) {
        if (amount == null || amount.signum() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "收款金额必须大于 0");
        }
        FinReceivable ar = receivableMapper.selectById(receivableId);
        if (ar == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "应收单不存在：" + receivableId);
        }
        if (!"OPEN".equals(ar.getStatus()) && !"PARTIAL".equals(ar.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "应收单 " + ar.getDocNo() + " 当前状态为 " + ar.getStatus() + "，不能再收款");
        }
        BigDecimal total = ar.getAmount() == null ? BigDecimal.ZERO : ar.getAmount();
        BigDecimal settled = ar.getSettledAmount() == null ? BigDecimal.ZERO : ar.getSettledAmount();
        BigDecimal remaining = total.subtract(settled);
        BigDecimal amt = amount.setScale(4, RoundingMode.HALF_UP);
        if (amt.compareTo(remaining) > 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "应收单 " + ar.getDocNo() + " 收款金额超过未结金额（剩余 " + remaining.toPlainString() + "）");
        }
        BigDecimal newSettled = settled.add(amt);
        ar.setSettledAmount(newSettled);
        ar.setStatus(newSettled.compareTo(total) >= 0 ? "SETTLED" : "PARTIAL");
        requireUpdated(receivableMapper.updateById(ar), "应收单 " + ar.getDocNo());

        FinSettlement record = new FinSettlement();
        record.setSettleType("RECEIVE");
        record.setTargetId(receivableId);
        record.setAmount(amt);
        record.setSettleDate(receiptDate);
        record.setMethod(method);
        record.setStatus(FinSettlement.STATUS_NORMAL);
        record.setBatchId(runId);
        record.setBatchType(FinSettlement.BATCH_TYPE_RECEIPT_RUN);
        record.setRemark("收款批 " + runDocNo + " / " + ar.getDocNo());
        record.setDocNo(nextSettlementDocNo());
        settlementMapper.insert(record);
        return record;
    }

    /** M102：给定收款批 id 取批次凭证（作废前校验「原凭证仍 POSTED」，与付款批同一守卫） */
    public FinVoucher receiptRunVoucher(Long runId) {
        return voucherMapper.selectOne(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, VoucherBizType.RECEIPT_RUN.name())
                .eq(FinVoucher::getBizId, runId)
                .last("LIMIT 1"));
    }

    /**
     * M101：批次凭证与核销行的关联查询用 —— 给定付款批 id 取批次凭证。
     * <p>作废时要用它做「原凭证仍 POSTED」的前置校验（与单笔作废同一守卫）。
     */
    public FinVoucher paymentRunVoucher(Long runId) {
        return voucherMapper.selectOne(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, VoucherBizType.PAYMENT_RUN.name())
                .eq(FinVoucher::getBizId, runId)
                .last("LIMIT 1"));
    }

    private BillSettleResult doSettle(String type, Long id, SettleRequest req, Long prepaymentId, String billNo) {
        if (!"RECEIVE".equalsIgnoreCase(type) && !"PAY".equalsIgnoreCase(type)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "核销类型只能是 RECEIVE 或 PAY");
        }
        if (req.getAmount() == null || req.getAmount().signum() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "核销金额必须大于 0");
        }
        // 结算方式先校验（非法值在这里就拒，不必等记账时才失败）
        String cashSubject = settleSubject(req.getMethod());
        BigDecimal amount = req.getAmount().setScale(4, RoundingMode.HALF_UP);
        BigDecimal settled;
        BigDecimal total;
        String docNo;
        if ("RECEIVE".equalsIgnoreCase(type)) {
            FinReceivable ar = receivableMapper.selectById(id);
            if (ar == null) throw new BusinessException(ErrorCode.NOT_FOUND, "应收单不存在");
            total = ar.getAmount() == null ? BigDecimal.ZERO : ar.getAmount();
            settled = ar.getSettledAmount() == null ? BigDecimal.ZERO : ar.getSettledAmount();
            if (amount.compareTo(total.subtract(settled)) > 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "核销金额超过未结金额（剩余 " + total.subtract(settled).toPlainString() + "）");
            }
            BigDecimal newSettled = settled.add(amount);
            ar.setSettledAmount(newSettled);
            ar.setStatus(newSettled.compareTo(total) >= 0 ? "SETTLED" : "PARTIAL");
            receivableMapper.updateById(ar);
            docNo = ar.getDocNo();
        } else {
            FinPayable ap = payableMapper.selectById(id);
            if (ap == null) throw new BusinessException(ErrorCode.NOT_FOUND, "应付单不存在");
            total = ap.getAmount() == null ? BigDecimal.ZERO : ap.getAmount();
            settled = ap.getSettledAmount() == null ? BigDecimal.ZERO : ap.getSettledAmount();
            if (amount.compareTo(total.subtract(settled)) > 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "核销金额超过未结金额（剩余 " + total.subtract(settled).toPlainString() + "）");
            }
            BigDecimal newSettled = settled.add(amount);
            ap.setSettledAmount(newSettled);
            ap.setStatus(newSettled.compareTo(total) >= 0 ? "SETTLED" : "PARTIAL");
            // M64：顺手补上乐观锁检查（坑 52）——预付冲抵与手工核销可能同时打同一张应付
            requireUpdated(payableMapper.updateById(ap), "应付单");
            docNo = ap.getDocNo();
            if (prepaymentId != null) {
                consumePrepayment(prepaymentId, ap, amount);
            }
        }

        FinSettlement record = new FinSettlement();
        record.setSettleType(type.toUpperCase());
        record.setTargetId(id);
        record.setAmount(amount);
        record.setSettleDate(req.getSettleDate() != null ? req.getSettleDate() : LocalDate.now());
        record.setMethod(StringUtils.hasText(req.getMethod()) ? req.getMethod() : "OTHER");
        record.setStatus("NORMAL");
        record.setPrepaymentId(prepaymentId);
        record.setRemark((StringUtils.hasText(req.getRemark()) ? req.getRemark() + " / " : "")
                + (StringUtils.hasText(billNo) ? "票据 " + billNo + " / " : "") + docNo);
        record.setDocNo(nextSettlementDocNo());
        settlementMapper.insert(record);
        // 记账与核销同事务：记账失败（含期间已关账）整笔回滚，绝不允许「核销了但没记账」
        FinVoucher voucher = postVoucherForSettlement(record, docNo, cashSubject, billNo);
        return new BillSettleResult(record, voucher);
    }

    /**
     * 作废一笔核销：红冲凭证 + 回退应收应付 + 状态置 REVERSED，三者同一事务。
     * <p>三条硬约束见 docs/settlement-reversal-design.md §5：
     * ① <b>不 void 原凭证</b>，另出反向凭证——原核销常落在已关账月份，void 要求原日期期间开放，物理上冲不了；
     * 且 void 会让凭证从账页消失，不符合留痕规范。
     * ② <b>红冲日期取今天</b>，与原核销日期无关（红冲是「今天记一笔反向分录」，不是撤销历史）。
     * ③ 三个写操作同事务，任一失败整笔回滚——不允许「凭证红冲了、应收还显示已核销」。
     */
    @Transactional
    public void reverseSettlement(Long id) {
        FinSettlement s = settlementMapper.selectById(id);
        if (s == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "核销记录不存在");
        }
        if (!FinSettlement.STATUS_NORMAL.equals(s.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "该核销已作废，请勿重复操作");
        }
        // M79：票据核销一旦被作废，票据台账还显示 RECEIVED、应收却已恢复，两套账各说一套。
        // 票据的纠错语义是「拒付 / 退票」，不是撤销核销。
        // M80：应付票据同理（BILL_PAYABLE），文案按方向指向各自的页面（坑 18）。
        if (METHOD_BILL.equalsIgnoreCase(s.getMethod())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "票据核销不能在此作废，请用「应收票据」的拒付 / 退票处理");
        }
        if (METHOD_BILL_PAYABLE.equalsIgnoreCase(s.getMethod())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "票据核销不能在此作废，请用「应付票据」的退票处理");
        }
        // M101：付款批内的核销行没有自己的凭证（凭证由批次承担），单笔作废会
        // 「回退一张应付、但批次凭证与银行支出还在」——账上凭空多一张已付款的应付（设计 D4）
        // M102：收款批同一约束，且必须按 batch_type 分流去查对应批表：
        // 一个 batch_id 承载两类批，靠 settle_type 猜会在「收付款批号撞号」时给出错误批号（坑 201）
        if (s.getBatchId() != null) {
            boolean receiptBatch = FinSettlement.BATCH_TYPE_RECEIPT_RUN.equals(s.getBatchType());
            String docNo = null;
            if (receiptBatch) {
                com.yichen.finance.entity.FinReceiptRun run = receiptRunMapper.selectById(s.getBatchId());
                docNo = run == null ? null : run.getDocNo();
            } else {
                FinPaymentRun run = paymentRunMapper.selectById(s.getBatchId());
                docNo = run == null ? null : run.getDocNo();
            }
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "该核销属于" + (receiptBatch ? "收款批 " : "付款批 ")
                            + (docNo == null ? s.getBatchId() : docNo)
                            + "，不能单独作废，请在「" + (receiptBatch ? "收款排程" : "付款排程") + "」页作废整批");
        }
        BigDecimal amount = s.getAmount() == null ? BigDecimal.ZERO : s.getAmount();
        if (amount.signum() <= 0) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "核销金额不大于 0，无需作废");
        }
        boolean receive = "RECEIVE".equals(s.getSettleType());

        // 原凭证必须仍为 POSTED：已被手工冲销的凭证在账簿里已经消失，再回退应收就是双重否定
        FinVoucher origin = voucherMapper.selectOne(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, receive ? BIZ_TYPE_RECEIPT : BIZ_TYPE_PAYMENT)
                .eq(FinVoucher::getBizId, s.getId())
                .last("LIMIT 1"));
        if (origin == null || !"POSTED".equals(origin.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "原核销凭证已冲销或未记账，无法作废该核销");
        }

        String targetDocNo = revertTarget(s, amount, receive);

        // M64：冲抵流水作废时，钱回到预付单余额（不回银行——银行那笔在登记预付时就付掉了）
        if (s.getPrepaymentId() != null) {
            restorePrepayment(s, amount);
        }

        // 红冲凭证：科目与原凭证完全对称，结算科目取原核销的 method（不能用当天默认）
        postReversalVoucher(s, amount, receive, targetDocNo, origin.getDocNo());

        // 状态最后置：前面任一步失败都会整笔回滚，状态仍是 NORMAL
        s.setStatus(FinSettlement.STATUS_REVERSED);
        // 作废日期与状态同一次 update 写入：账龄表的时点重放靠它判断「当时是否已作废」（M50）
        s.setReversedDate(LocalDate.now());
        requireUpdated(settlementMapper.updateById(s), "核销记录");
    }

    /** 回退应收/应付的已核销金额与状态，返回被核销单号 */
    private String revertTarget(FinSettlement s, BigDecimal amount, boolean receive) {
        if (receive) {
            FinReceivable ar = receivableMapper.selectById(s.getTargetId());
            if (ar == null) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "应收单不存在");
            }
            ar.setSettledAmount(reverted(ar.getSettledAmount(), amount, ar.getDocNo()));
            ar.setStatus(revertedStatus(ar.getSettledAmount(), ar.getAmount()));
            requireUpdated(receivableMapper.updateById(ar), "应收单");
            return ar.getDocNo();
        }
        FinPayable ap = payableMapper.selectById(s.getTargetId());
        if (ap == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "应付单不存在");
        }
        ap.setSettledAmount(reverted(ap.getSettledAmount(), amount, ap.getDocNo()));
        ap.setStatus(revertedStatus(ap.getSettledAmount(), ap.getAmount()));
        requireUpdated(payableMapper.updateById(ap), "应付单");
        return ap.getDocNo();
    }

    /** 回退后的已核销金额；不允许打成负数（现状下不会发生，防御性校验，见 §9-Q12） */
    private BigDecimal reverted(BigDecimal settled, BigDecimal amount, String docNo) {
        BigDecimal base = settled == null ? BigDecimal.ZERO : settled;
        BigDecimal result = base.subtract(amount);
        if (result.signum() < 0) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR,
                    "回退后已核销金额为负（" + docNo + "），请检查数据一致性");
        }
        return result;
    }

    /** 回退后的单据状态：0 → OPEN、满额 → SETTLED、其余 PARTIAL */
    private String revertedStatus(BigDecimal settled, BigDecimal total) {
        BigDecimal s = settled == null ? BigDecimal.ZERO : settled;
        BigDecimal t = total == null ? BigDecimal.ZERO : total;
        if (s.signum() == 0) {
            return "OPEN";
        }
        return s.compareTo(t) >= 0 ? "SETTLED" : "PARTIAL";
    }

    /** 乐观锁：updateById 更新 0 行**不抛异常**，必须自己检查（见 §9-Q8） */
    private void requireUpdated(int rows, String label) {
        if (rows == 0) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, label + "已被他人修改，请刷新重试");
        }
    }

    /** 红冲凭证：借贷与原核销凭证完全反向，日期取今天 */
    private void postReversalVoucher(FinSettlement s, BigDecimal amount, boolean receive,
                                     String targetDocNo, String originVoucherDocNo) {
        String cashSubject = settleSubject(s.getMethod());
        String summary = (receive ? "收款核销冲销 " : "付款核销冲销 ")
                + (StringUtils.hasText(targetDocNo) ? targetDocNo : s.getDocNo());
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(BIZ_TYPE_SETTLE_REVERSAL);
        req.setBizId(s.getId());
        req.setBizNo(s.getDocNo());
        // 红冲日期取今天：原核销日期所在期间可能已关账（与 M37 补账「取原核销日期」刻意相反）
        req.setVoucherDate(LocalDate.now());
        req.setRemark((receive ? "收款冲销 " : "付款冲销 ") + s.getDocNo()
                + (StringUtils.hasText(targetDocNo) ? " ← " + targetDocNo : "")
                + "，红冲原凭证 " + originVoucherDocNo);
        req.setLines(receive
                // 借 应收账款（冲掉原「贷 1122」）
                ? List.of(voucherLine(summary, SUBJECT_AR, amount, null),
                          // 贷 库存现金/银行存款（冲掉原「借 1001/1002」）
                          voucherLine(summary, cashSubject, null, amount))
                // 借 库存现金/银行存款（冲掉原「贷 1001/1002」）
                : List.of(voucherLine(summary, cashSubject, amount, null),
                          // 贷 应付账款（冲掉原「借 2202」）
                          voucherLine(summary, SUBJECT_AP, null, amount)));
        financeService.post(req);
    }

    public List<FinSettlement> settlements(String settleType, Long targetId) {
        LambdaQueryWrapper<FinSettlement> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(settleType)) wrapper.eq(FinSettlement::getSettleType, settleType.toUpperCase());
        if (targetId != null) wrapper.eq(FinSettlement::getTargetId, targetId);
        wrapper.orderByDesc(FinSettlement::getCreatedTime);
        List<FinSettlement> rows = settlementMapper.selectList(wrapper);
        fillVoucherInfo(rows);
        return rows;
    }

    /**
     * 历史核销补账：把「有核销流水但没有凭证」的老数据补上。
     * <p>逐条独立提交，单条失败不影响其余；已关账期间单独计数（需人先反关账再重跑）。
     * 凭证日期取**原核销日期**，不用今天——否则账期错位不可逆。见设计文档 §C5
     */
    public BackfillResult backfillSettlementVouchers() {
        List<FinSettlement> all = settlementMapper.selectList(
                new LambdaQueryWrapper<FinSettlement>().eq(FinSettlement::getStatus, "NORMAL"));
        BackfillResult result = new BackfillResult();
        result.setTotal(all.size());
        if (all.isEmpty()) {
            return result;
        }
        Set<Long> receiptDone = new HashSet<>();
        Set<Long> paymentDone = new HashSet<>();
        for (FinVoucher v : voucherMapper.selectList(new LambdaQueryWrapper<FinVoucher>()
                .in(FinVoucher::getBizType, BIZ_TYPE_RECEIPT, BIZ_TYPE_PAYMENT))) {
            if (BIZ_TYPE_RECEIPT.equals(v.getBizType())) {
                receiptDone.add(v.getBizId());
            } else {
                paymentDone.add(v.getBizId());
            }
        }
        Map<Long, String> targetDocNos = loadTargetDocNos(all);
        for (FinSettlement s : all) {
            boolean receive = "RECEIVE".equals(s.getSettleType());
            if ((receive ? receiptDone : paymentDone).contains(s.getId())) {
                result.setExisted(result.getExisted() + 1);
                continue;
            }
            try {
                postVoucherForSettlement(s, targetDocNos.get(s.getTargetId()), settleSubject(s.getMethod()), null);
                result.setPosted(result.getPosted() + 1);
            } catch (BusinessException e) {
                if (e.getCode() == ErrorCode.PERIOD_CLOSED.getCode()) {
                    result.setSkippedPeriodClosed(result.getSkippedPeriodClosed() + 1);
                } else {
                    result.setFailed(result.getFailed() + 1);
                    result.getMessages().add(s.getDocNo() + "：" + e.getMessage());
                }
            }
        }
        return result;
    }

    /**
     * 一张核销单一张凭证：bizType 区分收/付，bizId = 核销单 id（靠 uk_fin_voucher_biz 与 post 的幂等兜重复）。
     *
     * <p>M79：{@code billNo} 非空表示这是票据核销——摘要写「收票据 / 票据背书」而不是「收款核销 / 付款核销」，
     * 否则明细账上这笔会被读成现金收款，财务查 1002 时找不到对应流水。</p>
     */
    private FinVoucher postVoucherForSettlement(FinSettlement s, String targetDocNo, String cashSubject,
                                                String billNo) {
        boolean receive = "RECEIVE".equals(s.getSettleType());
        boolean byBill = StringUtils.hasText(billNo);
        // M80 §5-①：三档分流。只认「有没有 billNo」会把「我方开票（BILL_PAYABLE）」写成
        // 「票据背书」+ biz_type=PAYMENT，明细账上读成「客户票据背书抵应付」。
        boolean byNote = byBill && METHOD_BILL_PAYABLE.equalsIgnoreCase(s.getMethod());
        String target = StringUtils.hasText(targetDocNo) ? targetDocNo : s.getDocNo();
        // 摘要：票据类必须带单号（财务查账先看单号）；M79 的两种文案一字不改。
        // M80 的银行票号不进摘要——它挂在票据台账上，按 BP 单号一跳就到；塞进来会让摘要里出现两套「票号」。
        String summary = byNote ? "开立票据 " + billNo + " → " + target
                : (byBill ? (receive ? "收票据 " : "票据背书 ") + billNo + " → " + target
                : (receive ? "收款核销 " : "付款核销 ") + target);
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(byNote ? VoucherBizType.BILL_ISSUE.name()
                : (receive ? BIZ_TYPE_RECEIPT : BIZ_TYPE_PAYMENT));
        req.setBizId(s.getId());
        req.setBizNo(s.getDocNo());
        req.setVoucherDate(s.getSettleDate() != null ? s.getSettleDate() : LocalDate.now());
        req.setRemark((byNote ? "开立票据 " : (byBill ? (receive ? "收票据 " : "票据背书 ")
                : (receive ? "收款 " : "付款 "))) + (byBill ? billNo + " → " : "") + target
                + "，结算方式 " + s.getMethod());
        req.setLines(receive
                // 借 库存现金/银行存款/应收票据
                ? List.of(voucherLine(summary, cashSubject, s.getAmount(), null),
                          // 贷 应收账款
                          voucherLine(summary, SUBJECT_AR, null, s.getAmount()))
                // 借 应付账款
                : List.of(voucherLine(summary, SUBJECT_AP, s.getAmount(), null),
                          // 贷 库存现金/银行存款/应收票据
                          voucherLine(summary, cashSubject, null, s.getAmount())));
        return financeService.post(req);
    }

    private VoucherPostRequest.Line voucherLine(String summary, String subjectCode,
                                                BigDecimal debit, BigDecimal credit) {
        VoucherPostRequest.Line line = new VoucherPostRequest.Line();
        line.setSummary(summary);
        line.setSubjectCode(subjectCode);
        line.setDebitAmount(debit);
        line.setCreditAmount(credit);
        return line;
    }

    /**
     * 结算方式 → 结算科目。OTHER 暂时按银行存款处理：票据/第三方支付要先有 1121 / 1012 等科目
     * 与结算方式主数据，本项目还没有（见设计文档 §C3，不要当 bug 改）
     *
     * <p>M64 加 PREPAY → 1123 预付账款：只在「用预付款冲抵应付」的凭证里出现（借 2202 / 贷 1123）。
     * 登记预付的反方向（借 1123 / 贷 1001|1002）由 {@code PrepaymentService} 用本方法取 1001/1002 后手工拼，
     * 所以这里是 public——**不要再写第二份 method→科目 映射**（坑 61：重复的字典表必然缺一半）。
     */
    public String settleSubject(String method) {
        String m = method == null ? "OTHER" : method.trim().toUpperCase();
        return switch (m) {
            case "CASH" -> SUBJECT_CASH;
            case "BANK", "OTHER" -> SUBJECT_BANK;
            case FinPrepayment.METHOD_PREPAY -> SUBJECT_PREPAY;
            case METHOD_BILL -> SUBJECT_BILL;
            case METHOD_BILL_PAYABLE -> SUBJECT_BILL_PAYABLE;
            default -> throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "结算方式只能是 CASH / BANK / OTHER，当前：" + method);
        };
    }

    /**
     * 冲抵时扣减预付单余额并重算状态（M64 / D6）。
     * <p>三条校验在 {@code PrepaymentService} 里已预校验过一遍（文案按「冲抵」说），
     * 这里是**同一事务内**的第二道：并发下另一个请求可能刚花掉余额，靠乐观锁 + 余额复查拦住。
     */
    private void consumePrepayment(Long prepaymentId, FinPayable ap, BigDecimal amount) {
        FinPrepayment pp = prepaymentMapper.selectById(prepaymentId);
        if (pp == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "预付单不存在");
        }
        if (!pp.isActive()) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "预付单 " + pp.getDocNo() + " 已作废，不能冲抵");
        }
        if (!pp.getSupplierId().equals(ap.getSupplierId())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "预付单 " + pp.getDocNo() + " 不属于该应付的供应商，不能冲抵");
        }
        BigDecimal unapplied = pp.unappliedAmount();
        if (amount.compareTo(unapplied) > 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "冲抵金额超过预付未冲抵余额（剩余 " + unapplied.toPlainString() + "）");
        }
        BigDecimal applied = (pp.getAppliedAmount() == null ? BigDecimal.ZERO : pp.getAppliedAmount()).add(amount);
        pp.setAppliedAmount(applied);
        pp.setStatus(applied.compareTo(pp.getAmount()) >= 0 ? FinPrepayment.STATUS_CLOSED : FinPrepayment.STATUS_PARTIAL);
        requireUpdated(prepaymentMapper.updateById(pp), "预付单");
    }

    /** 作废冲抵时把钱退回预付单（M64 / D5）：余额减回、状态从 CLOSED 回 PARTIAL、从 PARTIAL 回 OPEN */
    private void restorePrepayment(FinSettlement s, BigDecimal amount) {
        FinPrepayment pp = prepaymentMapper.selectById(s.getPrepaymentId());
        if (pp == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND,
                    "冲抵所指的预付单不存在（" + s.getDocNo() + "），无法回退预付余额");
        }
        BigDecimal applied = pp.getAppliedAmount() == null ? BigDecimal.ZERO : pp.getAppliedAmount();
        BigDecimal restored = applied.subtract(amount);
        if (restored.signum() < 0) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR,
                    "回退后预付单 " + pp.getDocNo() + " 已冲抵金额为负，请检查数据一致性");
        }
        pp.setAppliedAmount(restored);
        // 已作废的预付单不动状态：它的 VOID 是终态，钱退回账面后余额只是「账面数」，不再参与冲抵
        if (pp.isActive()) {
            pp.setStatus(restored.signum() == 0 ? FinPrepayment.STATUS_OPEN
                    : (restored.compareTo(pp.getAmount()) >= 0 ? FinPrepayment.STATUS_CLOSED : FinPrepayment.STATUS_PARTIAL));
        }
        requireUpdated(prepaymentMapper.updateById(pp), "预付单");
    }

    /** 核销单 → 被核销的应收/应付单号，批量取（不做 N+1） */
    private Map<Long, String> loadTargetDocNos(List<FinSettlement> rows) {
        Set<Long> arIds = new HashSet<>();
        Set<Long> apIds = new HashSet<>();
        for (FinSettlement s : rows) {
            if ("RECEIVE".equals(s.getSettleType())) {
                arIds.add(s.getTargetId());
            } else {
                apIds.add(s.getTargetId());
            }
        }
        Map<Long, String> map = new HashMap<>();
        if (!arIds.isEmpty()) {
            for (FinReceivable ar : receivableMapper.selectBatchIds(arIds)) {
                map.put(ar.getId(), ar.getDocNo());
            }
        }
        if (!apIds.isEmpty()) {
            for (FinPayable ap : payableMapper.selectBatchIds(apIds)) {
                map.put(ap.getId(), ap.getDocNo());
            }
        }
        return map;
    }

    /** 回填展示字段：一次查全部收付款 + 核销冲销凭证，不做 N+1 */
    private void fillVoucherInfo(List<FinSettlement> rows) {
        if (rows.isEmpty()) {
            return;
        }
        Set<Long> ids = rows.stream().map(FinSettlement::getId).collect(Collectors.toSet());
        Map<String, FinVoucher> byBiz = new HashMap<>();
        for (FinVoucher v : voucherMapper.selectList(new LambdaQueryWrapper<FinVoucher>()
                .in(FinVoucher::getBizType, BIZ_TYPE_RECEIPT, BIZ_TYPE_PAYMENT, BIZ_TYPE_SETTLE_REVERSAL)
                .in(FinVoucher::getBizId, ids))) {
            byBiz.put(v.getBizType() + ":" + v.getBizId(), v);
        }
        // M101：付款批内的行没有自己的 PAYMENT 凭证，凭证挂在批次（biz_type=PAYMENT_RUN、biz_id=run.id）上。
        // M102：收款批镜像（biz_type=RECEIPT_RUN）。一次把两类批次凭证都查出来，不做 N+1；
        // 批种不同、biz_id 可能撞号，key 必须带上 biz_type（坑 201 的同一面）
        Set<Long> runIds = rows.stream().map(FinSettlement::getBatchId)
                .filter(Objects::nonNull).collect(Collectors.toSet());
        Map<String, FinVoucher> runVouchers = new HashMap<>();
        if (!runIds.isEmpty()) {
            for (FinVoucher v : voucherMapper.selectList(new LambdaQueryWrapper<FinVoucher>()
                    .in(FinVoucher::getBizType, VoucherBizType.PAYMENT_RUN.name(), VoucherBizType.RECEIPT_RUN.name())
                    .in(FinVoucher::getBizId, runIds))) {
                runVouchers.put(v.getBizType() + ":" + v.getBizId(), v);
            }
        }
        for (FinSettlement s : rows) {
            if (s.getBatchId() != null) {
                String runBizType = FinSettlement.BATCH_TYPE_RECEIPT_RUN.equals(s.getBatchType())
                        ? VoucherBizType.RECEIPT_RUN.name() : VoucherBizType.PAYMENT_RUN.name();
                FinVoucher rv0 = runVouchers.get(runBizType + ":" + s.getBatchId());
                if (rv0 != null) {
                    s.setVoucherDocNo(rv0.getDocNo());
                    s.setVoucherStatus(rv0.getStatus());
                }
                // 批次行的红冲凭证挂在批次上（PAYMENT_RUN_REVERSAL），在批次页看，不在这里重复展示
                continue;
            }
            FinVoucher v = byBiz.get(("RECEIVE".equals(s.getSettleType()) ? BIZ_TYPE_RECEIPT : BIZ_TYPE_PAYMENT)
                    + ":" + s.getId());
            if (v != null) {
                s.setVoucherDocNo(v.getDocNo());
                s.setVoucherStatus(v.getStatus());
            }
            // 已作废的核销：把红冲凭证号也带出来，「一正一反」两列都看得到（见 §9-Q11）
            FinVoucher rv = byBiz.get(BIZ_TYPE_SETTLE_REVERSAL + ":" + s.getId());
            if (rv != null) {
                s.setReversalDocNo(rv.getDocNo());
            }
        }
    }


    /** 单据号：prefix + yyyyMMdd + 3 位流水（全表扫描取最大值，MVP 足够） */
    private String nextDocNo(String prefix, List<?> rows) {
        String date = LocalDate.now().format(DOC_DATE_FMT);
        String p = prefix + date + "-";
        int seq = 1;
        for (Object row : rows) {
            String docNo = null;
            if (row instanceof FinReceivable) docNo = ((FinReceivable) row).getDocNo();
            else if (row instanceof FinPayable) docNo = ((FinPayable) row).getDocNo();
            if (docNo != null && docNo.startsWith(p)) {
                try {
                    seq = Math.max(seq, Integer.parseInt(docNo.substring(p.length())) + 1);
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return p + String.format("%03d", seq);
    }

    private String nextSettlementDocNo() {
        String p = "HX" + LocalDate.now().format(DOC_DATE_FMT) + "-";
        FinSettlement max = settlementMapper.selectOne(new LambdaQueryWrapper<FinSettlement>()
                .likeRight(FinSettlement::getDocNo, p)
                .orderByDesc(FinSettlement::getDocNo)
                .last("LIMIT 1"));
        int seq = 1;
        if (max != null && max.getDocNo() != null) {
            try {
                seq = Integer.parseInt(max.getDocNo().substring(p.length())) + 1;
            } catch (NumberFormatException ignored) {
            }
        }
        return p + String.format("%03d", seq);
    }
}
