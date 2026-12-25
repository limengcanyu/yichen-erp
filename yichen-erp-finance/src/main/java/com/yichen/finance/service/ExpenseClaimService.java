package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.ApprovalBizType;
import com.yichen.finance.dto.ExpenseClaimOptionsView;
import com.yichen.finance.dto.ExpenseClaimPayRequest;
import com.yichen.finance.dto.ExpenseClaimSaveRequest;
import com.yichen.finance.dto.ExpenseClaimView;
import com.yichen.finance.dto.SubjectOptionView;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinAccount;
import com.yichen.finance.entity.FinExpenseClaim;
import com.yichen.finance.entity.FinExpenseClaimItem;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.mapper.FinAccountMapper;
import com.yichen.finance.mapper.FinExpenseClaimItemMapper;
import com.yichen.finance.mapper.FinExpenseClaimMapper;
import com.yichen.workflow.service.ApprovalEngine;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 期间费用报销单（M77）：提交 → 审批 → 记账 → 付款。
 *
 * <p>四条不可妥协的口径（见 docs/expense-claim-design.md §3）：</p>
 * <ol>
 *   <li><b>费用科目只能 6 开头</b>（D2）：{@code 5001/5002} 的 category 也是 EXPENSE，只按类别放开就能把
 *       报销记进生产成本，让在制品凭空变大（坑 66 的直接复现）；</li>
 *   <li><b>贷方三选一封闭</b>（D3）：UNPAID→2241 / CASH→1001 / BANK→1002，科目与支付方式不匹配直接拒；</li>
 *   <li><b>凭证日期取 claim_date 而不是审核日</b>（D4）：11 月的费用 12 月批，必须落 11 月，
 *       否则两个月利润都错（与 M39 折旧、M73 跌价同一条规矩）；</li>
 *   <li><b>UNPAID 的付款是第二次记账</b>（D5）：biz_type 换成 EXPENSE_PAYMENT，
 *       靠 {@code uk_fin_voucher_biz(tenant_id, biz_type, biz_id)} 让一单两凭证不冲突。</li>
 * </ol>
 */
@Service
@RequiredArgsConstructor
public class ExpenseClaimService {

    /** 审核通过的记账凭证类型（bizId = 报销单 id） */
    public static final String BIZ_TYPE_CLAIM = "EXPENSE_CLAIM";
    /** UNPAID 单付款的凭证类型：单独一个 bizType，一单最多一张 */
    public static final String BIZ_TYPE_PAYMENT = "EXPENSE_PAYMENT";

    /**
     * 可报销科目的编码前缀：只收 66xx（期间费用：销售/管理/研发/财务）。
     * <p>为什么不收到 6 开头：{@code 6401 主营业务成本}、{@code 6402 其他业务成本}、
     * {@code 6403 税金及附加} 同样是 6 开头 EXPENSE，允许报销会把成本与税金混进期间费用，
     * 毛利、税负两个口径同时失真。</p>
     */
    private static final String EXPENSE_SUBJECT_PREFIX = "66";

    private static final String SUBJECT_OTHER_PAYABLE = "2241";
    private static final String SUBJECT_CASH = "1001";
    private static final String SUBJECT_BANK = "1002";

    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");

    /** 费用类别封闭枚举 → 中文名（报表与凭证摘要都用这里，不另建字典表） */
    private static final Map<String, String> EXPENSE_TYPE_NAMES = new LinkedHashMap<>();
    /** 类别 → 默认费用科目（前端带出，用户可改） */
    private static final Map<String, String> EXPENSE_TYPE_DEFAULT_SUBJECT = new LinkedHashMap<>();
    private static final Map<String, String> PAY_METHOD_NAMES = new LinkedHashMap<>();

    static {
        EXPENSE_TYPE_NAMES.put(FinExpenseClaim.TYPE_TRAVEL, "差旅费");
        EXPENSE_TYPE_NAMES.put(FinExpenseClaim.TYPE_OFFICE, "办公费");
        EXPENSE_TYPE_NAMES.put(FinExpenseClaim.TYPE_ENTERTAIN, "业务招待费");
        EXPENSE_TYPE_NAMES.put(FinExpenseClaim.TYPE_FREIGHT, "运费");
        EXPENSE_TYPE_NAMES.put(FinExpenseClaim.TYPE_OTHER, "其他");

        EXPENSE_TYPE_DEFAULT_SUBJECT.put(FinExpenseClaim.TYPE_TRAVEL, "6602");
        EXPENSE_TYPE_DEFAULT_SUBJECT.put(FinExpenseClaim.TYPE_OFFICE, "6602");
        EXPENSE_TYPE_DEFAULT_SUBJECT.put(FinExpenseClaim.TYPE_ENTERTAIN, "6602");
        EXPENSE_TYPE_DEFAULT_SUBJECT.put(FinExpenseClaim.TYPE_FREIGHT, "6601");
        EXPENSE_TYPE_DEFAULT_SUBJECT.put(FinExpenseClaim.TYPE_OTHER, "6602");

        PAY_METHOD_NAMES.put(FinExpenseClaim.PAY_UNPAID, "挂账待付款");
        PAY_METHOD_NAMES.put(FinExpenseClaim.PAY_CASH, "现金支付");
        PAY_METHOD_NAMES.put(FinExpenseClaim.PAY_BANK, "银行转账");
    }

    private static final Set<String> EXPENSE_TYPES = EXPENSE_TYPE_NAMES.keySet();
    private static final Set<String> PAY_METHODS = PAY_METHOD_NAMES.keySet();

    private final FinExpenseClaimMapper claimMapper;
    private final FinExpenseClaimItemMapper itemMapper;
    private final FinAccountMapper accountMapper;
    private final FinanceService financeService;
    private final ApprovalEngine approvalEngine;

    // ------------------------------------------------------------------ 查询

    public IPage<FinExpenseClaim> page(long pageNum, long pageSize, String status, String expenseType,
                                       String keyword, LocalDate from, LocalDate to, Boolean onlySubmitted) {
        LambdaQueryWrapper<FinExpenseClaim> wrapper = new LambdaQueryWrapper<>();
        // 「只看待审批」直接用状态过滤，不依赖待办箱——待办箱按流程实例走，没有配规则的单不在里面
        if (Boolean.TRUE.equals(onlySubmitted)) {
            wrapper.eq(FinExpenseClaim::getStatus, FinExpenseClaim.STATUS_SUBMITTED);
        } else if (StringUtils.hasText(status)) {
            wrapper.eq(FinExpenseClaim::getStatus, status);
        }
        if (StringUtils.hasText(expenseType)) wrapper.eq(FinExpenseClaim::getExpenseType, expenseType);
        if (StringUtils.hasText(keyword)) {
            wrapper.and(w -> w.like(FinExpenseClaim::getDocNo, keyword)
                    .or().like(FinExpenseClaim::getClaimantName, keyword)
                    .or().like(FinExpenseClaim::getVoucherNo, keyword));
        }
        if (from != null) wrapper.ge(FinExpenseClaim::getClaimDate, from);
        if (to != null) wrapper.le(FinExpenseClaim::getClaimDate, to);
        wrapper.orderByDesc(FinExpenseClaim::getClaimDate).orderByDesc(FinExpenseClaim::getCreatedTime);
        return claimMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
    }

    public ExpenseClaimView detail(Long id) {
        FinExpenseClaim claim = requireClaim(id);
        return ExpenseClaimView.of(claim, listItems(id));
    }

    /** 下拉字典：费用科目（6 开头启用 EXPENSE）+ 类别 + 支付方式 */
    public ExpenseClaimOptionsView options() {
        List<SubjectOptionView> subjects = accountMapper.selectList(
                        new LambdaQueryWrapper<FinAccount>()
                                .eq(FinAccount::getCategory, "EXPENSE")
                                .eq(FinAccount::getStatus, "ENABLED")
                                .orderByAsc(FinAccount::getCode))
                .stream()
                // 关键：5001/5002 的 category 也是 EXPENSE，只认 66 开头（D2）：
                // 6401/6402/6403 虽然也是 6 开头 EXPENSE，但属成本与税金，不能作为报销科目
                .filter(a -> a.getCode() != null && a.getCode().startsWith(EXPENSE_SUBJECT_PREFIX))
                .map(a -> new SubjectOptionView(a.getCode(), a.getName(), a.getCategory(), a.getStatus()))
                .collect(Collectors.toList());

        ExpenseClaimOptionsView view = new ExpenseClaimOptionsView();
        view.setSubjects(subjects);
        view.setExpenseTypes(EXPENSE_TYPES.stream()
                .map(type -> new ExpenseClaimOptionsView.Option(type, EXPENSE_TYPE_NAMES.get(type),
                        EXPENSE_TYPE_DEFAULT_SUBJECT.get(type)))
                .collect(Collectors.toList()));
        view.setPayMethods(PAY_METHODS.stream()
                .map(method -> new ExpenseClaimOptionsView.Option(method, PAY_METHOD_NAMES.get(method), null))
                .collect(Collectors.toList()));
        return view;
    }

    // ------------------------------------------------------------------ 建单 / 改 / 删

    @Transactional
    public FinExpenseClaim create(ExpenseClaimSaveRequest req) {
        Validated validated = validate(req);
        FinExpenseClaim claim = new FinExpenseClaim();
        applyHeader(claim, req, validated);
        if (claim.getClaimantId() == null) {
            // 前端没带报销人 id 时用当前登录用户：将来接员工表时这条链不用改
            claim.setClaimantId(currentUserId());
        }
        claim.setStatus(FinExpenseClaim.STATUS_DRAFT);
        claim.setDocNo(generateDocNo());
        claim.setTotalAmount(validated.total);
        claimMapper.insert(claim);
        saveItems(claim, validated);
        return claim;
    }

    @Transactional
    public ExpenseClaimView update(Long id, ExpenseClaimSaveRequest req) {
        FinExpenseClaim claim = requireClaim(id);
        if (!FinExpenseClaim.STATUS_DRAFT.equals(claim.getStatus())
                && !FinExpenseClaim.STATUS_REJECTED.equals(claim.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "单据状态为 " + claim.getStatus() + "，只有草稿/被驳回的报销单才能修改");
        }
        Validated validated = validate(req);
        applyHeader(claim, req, validated);
        // 驳回单改完回草稿：再提交时要重新走一遍审批
        if (FinExpenseClaim.STATUS_REJECTED.equals(claim.getStatus())) {
            claim.setStatus(FinExpenseClaim.STATUS_DRAFT);
        }
        claim.setTotalAmount(validated.total);
        requireUpdated(claimMapper.updateById(claim));

        itemMapper.delete(new LambdaQueryWrapper<FinExpenseClaimItem>()
                .eq(FinExpenseClaimItem::getClaimId, id));
        saveItems(claim, validated);
        return detail(id);
    }

    @Transactional
    public void delete(Long id) {
        FinExpenseClaim claim = requireClaim(id);
        // 已提交的单必须在台账留痕：只有还没进流程的草稿/驳回单能删（坑 18 的同一条规矩）
        if (!FinExpenseClaim.STATUS_DRAFT.equals(claim.getStatus())
                && !FinExpenseClaim.STATUS_REJECTED.equals(claim.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "单据状态为 " + claim.getStatus() + "，只有草稿/被驳回的报销单才能删除");
        }
        itemMapper.delete(new LambdaQueryWrapper<FinExpenseClaimItem>()
                .eq(FinExpenseClaimItem::getClaimId, id));
        claimMapper.deleteById(id);
    }

    // ------------------------------------------------------------------ 审批链

    /** 提交：先落 SUBMITTED 再按规则起流程；没有匹配规则就停在 SUBMITTED 等人工审核 */
    @Transactional
    public void submit(Long id) {
        FinExpenseClaim claim = requireClaim(id);
        if (!FinExpenseClaim.STATUS_DRAFT.equals(claim.getStatus())
                && !FinExpenseClaim.STATUS_REJECTED.equals(claim.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "单据状态为 " + claim.getStatus() + "，不允许提交");
        }
        if (listItems(id).isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "报销明细不能为空");
        }
        requireNotFuture(claim.getClaimDate());
        claim.setStatus(FinExpenseClaim.STATUS_SUBMITTED);
        requireUpdated(claimMapper.updateById(claim));
        approvalEngine.start(BIZ_TYPE_CLAIM, id, claim.getDocNo(), claim.getTotalAmount(),
                ApprovalBizType.SOURCE_MANUAL);
    }

    /** 审批通过：有在途流程就完成我这一步，没有（未配规则）就直接落地 */
    @Transactional
    public void approve(Long id) {
        if (approvalEngine.findRunning(BIZ_TYPE_CLAIM, id) != null) {
            approvalEngine.approve(BIZ_TYPE_CLAIM, id, null);
        } else {
            markApproved(id);
        }
    }

    /** 驳回：意见必填 */
    @Transactional
    public void reject(Long id, String comment) {
        if (approvalEngine.findRunning(BIZ_TYPE_CLAIM, id) != null) {
            approvalEngine.reject(BIZ_TYPE_CLAIM, id, comment);
        } else {
            markRejected(id, comment);
        }
    }

    /**
     * 审批链走完后的真实落地：记账 + 状态推进。
     *
     * <p>与 {@code ApprovalEngine} 的回调同事务：凭证失败（如期间已关账 30004）整笔回滚，
     * 单据留在 SUBMITTED（T14 锁这一点）。</p>
     */
    @Transactional
    public void markApproved(Long id) {
        FinExpenseClaim claim = requireClaim(id);
        requireStatus(claim, FinExpenseClaim.STATUS_SUBMITTED);
        FinVoucher voucher = postClaimVoucher(claim);
        claim.setVoucherId(voucher.getId());
        claim.setVoucherNo(voucher.getDocNo());
        if (FinExpenseClaim.PAY_UNPAID.equals(claim.getPayMethod())) {
            // 挂账：等出纳付款，付款时再记第二张凭证（D5）
            claim.setStatus(FinExpenseClaim.STATUS_APPROVED);
        } else {
            // 现金/银行：审核通过＝钱已付，直接到终态，不留待付款
            claim.setStatus(FinExpenseClaim.STATUS_PAID);
            claim.setPaidDate(claim.getClaimDate());
        }
        requireUpdated(claimMapper.updateById(claim));
    }

    @Transactional
    public void markRejected(Long id, String comment) {
        FinExpenseClaim claim = requireClaim(id);
        requireStatus(claim, FinExpenseClaim.STATUS_SUBMITTED);
        claim.setStatus(FinExpenseClaim.STATUS_REJECTED);
        if (StringUtils.hasText(comment)) {
            // 驳回意见落到 remark：没有单独的审批意见表，且 remark 是财务复看时的唯一线索
            claim.setRemark(trimTo(comment, 500));
        }
        requireUpdated(claimMapper.updateById(claim));
    }

    // ------------------------------------------------------------------ 付款

    /**
     * 付款（仅 UNPAID 单）：记「借 2241 / 贷 1001|1002」，单据到 PAID。
     *
     * <p>CASH/BANK 单在审核时已付现，这里必须拒——否则一张单会出现两笔付现凭证。</p>
     */
    @Transactional
    public ExpenseClaimView pay(Long id, ExpenseClaimPayRequest req) {
        FinExpenseClaim claim = requireClaim(id);
        if (FinExpenseClaim.STATUS_PAID.equals(claim.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "该报销单已付款，不能重复付款");
        }
        if (!FinExpenseClaim.STATUS_APPROVED.equals(claim.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "单据状态为 " + claim.getStatus() + "，只有已审核待付款的报销单才能付款");
        }
        if (!FinExpenseClaim.PAY_UNPAID.equals(claim.getPayMethod())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "该单审核时已直接付现（" + PAY_METHOD_NAMES.get(claim.getPayMethod()) + "），不能重复付款");
        }
        LocalDate paidDate = req == null || req.getPaidDate() == null ? LocalDate.now() : req.getPaidDate();
        if (claim.getClaimDate() != null && paidDate.isBefore(claim.getClaimDate())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "付款日不能早于报销日期 " + claim.getClaimDate());
        }
        requireNotFuture(paidDate);
        String cashSubject = req == null || !StringUtils.hasText(req.getCashSubjectCode())
                ? SUBJECT_BANK : req.getCashSubjectCode().trim();
        if (!SUBJECT_CASH.equals(cashSubject) && !SUBJECT_BANK.equals(cashSubject)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "付款科目只能是 1001 库存现金或 1002 银行存款");
        }

        BigDecimal amount = claim.getTotalAmount();
        VoucherPostRequest post = new VoucherPostRequest();
        post.setBizType(BIZ_TYPE_PAYMENT);
        post.setBizId(claim.getId());
        post.setBizNo(claim.getDocNo());
        post.setVoucherDate(paidDate);
        List<VoucherPostRequest.Line> lines = new ArrayList<>();
        lines.add(line("报销付款-" + claim.getClaimantName(), SUBJECT_OTHER_PAYABLE, amount, null));
        lines.add(line(SUBJECT_CASH.equals(cashSubject) ? "报销付款-现金" : "报销付款-银行转账",
                cashSubject, null, amount));
        post.setLines(lines);
        post.setRemark("报销单 " + claim.getDocNo() + " 付款"
                + (req != null && StringUtils.hasText(req.getRemark()) ? "：" + req.getRemark() : ""));

        FinVoucher voucher = financeService.post(post);
        claim.setPayVoucherId(voucher.getId());
        claim.setPayVoucherNo(voucher.getDocNo());
        claim.setPaidDate(paidDate);
        claim.setCashSubjectCode(cashSubject);
        claim.setStatus(FinExpenseClaim.STATUS_PAID);
        // 并发兜底：两个出纳同时点付款时，后提交的一方 updateById 返回 0 行必须抛错，
        // 否则会静默把状态与凭证号覆盖掉（坑 52：本项目 updateById 更新 0 行不抛异常）
        requireUpdated(claimMapper.updateById(claim));
        return detail(id);
    }

    // ------------------------------------------------------------------ 凭证

    /** 审核通过的记账：每行明细一条借方，贷方一条合计（D4） */
    private FinVoucher postClaimVoucher(FinExpenseClaim claim) {
        List<FinExpenseClaimItem> items = listItems(claim.getId());
        if (items.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "报销明细不能为空");
        }
        String creditSubject = creditSubjectOf(claim);
        List<VoucherPostRequest.Line> lines = new ArrayList<>();
        for (FinExpenseClaimItem item : items) {
            String summary = StringUtils.hasText(item.getSummary())
                    ? item.getSummary()
                    : defaultSummary(claim);
            lines.add(line(summary, item.getSubjectCode(), item.getAmount(), null));
        }
        lines.add(line(defaultSummary(claim), creditSubject, null, claim.getTotalAmount()));

        VoucherPostRequest post = new VoucherPostRequest();
        post.setBizType(BIZ_TYPE_CLAIM);
        post.setBizId(claim.getId());
        post.setBizNo(claim.getDocNo());
        // 凭证日期取业务日期：11 月的费用 12 月批，必须落 11 月（D4）
        post.setVoucherDate(claim.getClaimDate());
        post.setLines(lines);
        post.setRemark("报销单 " + claim.getDocNo() + " " + claim.getClaimantName()
                + " " + EXPENSE_TYPE_NAMES.getOrDefault(claim.getExpenseType(), claim.getExpenseType()));
        return financeService.post(post);
    }

    /** 贷方科目按支付方式固定：UNPAID→2241 / CASH→1001 / BANK→1002（D3） */
    private String creditSubjectOf(FinExpenseClaim claim) {
        return switch (claim.getPayMethod() == null ? "" : claim.getPayMethod()) {
            case FinExpenseClaim.PAY_UNPAID -> SUBJECT_OTHER_PAYABLE;
            case FinExpenseClaim.PAY_CASH -> SUBJECT_CASH;
            case FinExpenseClaim.PAY_BANK -> SUBJECT_BANK;
            default -> throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "不支持的支付方式：" + claim.getPayMethod());
        };
    }

    private String defaultSummary(FinExpenseClaim claim) {
        return trimTo("报销-" + claim.getClaimantName() + "-"
                + EXPENSE_TYPE_NAMES.getOrDefault(claim.getExpenseType(), claim.getExpenseType()), 200);
    }

    private VoucherPostRequest.Line line(String summary, String subjectCode,
                                         BigDecimal debit, BigDecimal credit) {
        VoucherPostRequest.Line line = new VoucherPostRequest.Line();
        line.setSummary(trimTo(summary, 200));
        line.setSubjectCode(subjectCode);
        line.setDebitAmount(debit);
        line.setCreditAmount(credit);
        return line;
    }

    // ------------------------------------------------------------------ 校验

    private record Validated(BigDecimal total, List<ValidatedItem> items) {
    }

    private record ValidatedItem(String subjectCode, String subjectName, BigDecimal amount, String summary) {
    }

    /**
     * 头 + 明细全量校验，返回服务端重算的合计（D7：不采信前端传的 totalAmount）。
     */
    private Validated validate(ExpenseClaimSaveRequest req) {
        if (req == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请求不能为空");
        }
        if (req.getClaimDate() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "报销日期不能为空");
        }
        requireNotFuture(req.getClaimDate());
        if (!StringUtils.hasText(req.getClaimantName())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "报销人不能为空");
        }
        if (req.getClaimantName().trim().length() > 64) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "报销人姓名不能超过 64 个字符");
        }
        if (!StringUtils.hasText(req.getExpenseType()) || !EXPENSE_TYPES.contains(req.getExpenseType())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "费用类别不合法，可选：" + EXPENSE_TYPES);
        }
        if (!StringUtils.hasText(req.getPayMethod()) || !PAY_METHODS.contains(req.getPayMethod())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "支付方式不合法，可选：" + PAY_METHODS);
        }
        validateCashSubject(req);

        if (req.getItems() == null || req.getItems().isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "报销明细不能为空");
        }
        Map<String, FinAccount> accountMap = accountMapper.selectList(null).stream()
                .collect(Collectors.toMap(FinAccount::getCode, a -> a, (a, b) -> a));

        List<ValidatedItem> items = new ArrayList<>();
        BigDecimal total = BigDecimal.ZERO;
        for (ExpenseClaimSaveRequest.Item item : req.getItems()) {
            if (item == null || !StringUtils.hasText(item.getSubjectCode())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "明细行必须选择费用科目");
            }
            FinAccount account = accountMap.get(item.getSubjectCode().trim());
            if (account == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "会计科目不存在：" + item.getSubjectCode());
            }
            if (!"ENABLED".equals(account.getStatus())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "会计科目已停用：" + account.getCode());
            }
            if (!"EXPENSE".equals(account.getCategory()) || account.getCode() == null
                    || !account.getCode().startsWith(EXPENSE_SUBJECT_PREFIX)) {
                // 5001/5002 的 category 也是 EXPENSE，靠编码前缀排掉（D2 / 坑 66）；
                // 6401/6402 主营业务成本、6403 税金及附加同样是 6 开头 EXPENSE，
                // 但它们不是「期间费用」，允许报销会污染毛利与税负口径，所以前缀收到 66
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "报销只能记 " + EXPENSE_SUBJECT_PREFIX + " 开头的期间费用科目（销售/管理/研发/财务费用），"
                                + account.getCode() + " " + account.getName() + " 不是期间费用科目");
            }
            BigDecimal amount = item.getAmount() == null
                    ? BigDecimal.ZERO : item.getAmount().setScale(4, RoundingMode.HALF_UP);
            if (amount.signum() <= 0) {
                // 0 金额分录会被 FinanceService.post 以「必须有且仅有一个正数金额」拒掉（坑 35）
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "明细金额必须大于 0（科目 " + account.getCode() + "）");
            }
            total = total.add(amount);
            items.add(new ValidatedItem(account.getCode(), account.getName(), amount,
                    trimTo(item.getSummary(), 200)));
        }
        if (total.signum() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "报销金额合计必须大于 0");
        }
        return new Validated(total.setScale(4, RoundingMode.HALF_UP), items);
    }

    /** 支付方式与现金科目必须匹配（D3）：BANK 配 1001 这种「看着有科目、实际记错账户」要拦 */
    private void validateCashSubject(ExpenseClaimSaveRequest req) {
        String method = req.getPayMethod();
        String subject = req.getCashSubjectCode() == null ? null : req.getCashSubjectCode().trim();
        if (FinExpenseClaim.PAY_UNPAID.equals(method)) {
            if (StringUtils.hasText(subject)) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "挂账待付款不应指定现金科目");
            }
            return;
        }
        String expected = FinExpenseClaim.PAY_CASH.equals(method) ? SUBJECT_CASH : SUBJECT_BANK;
        if (!StringUtils.hasText(subject)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    PAY_METHOD_NAMES.get(method) + "必须指定现金科目 " + expected);
        }
        if (!expected.equals(subject)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    PAY_METHOD_NAMES.get(method) + "只能使用科目 " + expected + "，收到 " + subject);
        }
    }

    private void requireNotFuture(LocalDate date) {
        if (date != null && date.isAfter(LocalDate.now())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "日期不能晚于今天（" + LocalDate.now() + "），未来日期的凭证会让报表提前反映业务");
        }
    }

    // ------------------------------------------------------------------ 落库

    private void applyHeader(FinExpenseClaim claim, ExpenseClaimSaveRequest req, Validated validated) {
        claim.setClaimDate(req.getClaimDate());
        claim.setClaimantId(req.getClaimantId());
        claim.setClaimantName(req.getClaimantName().trim());
        claim.setDeptName(trimTo(req.getDeptName(), 64));
        claim.setExpenseType(req.getExpenseType());
        claim.setPayMethod(req.getPayMethod());
        claim.setCashSubjectCode(FinExpenseClaim.PAY_UNPAID.equals(req.getPayMethod())
                ? null : req.getCashSubjectCode().trim());
        claim.setRemark(trimTo(req.getRemark(), 500));
        claim.setTotalAmount(validated.total);
    }

    private void saveItems(FinExpenseClaim claim, Validated validated) {
        int lineNo = 1;
        for (ValidatedItem item : validated.items) {
            FinExpenseClaimItem row = new FinExpenseClaimItem();
            row.setClaimId(claim.getId());
            row.setLineNo(lineNo++);
            row.setDocNo(claim.getDocNo());
            row.setStatus("NORMAL");
            row.setSubjectCode(item.subjectCode);
            row.setSubjectName(item.subjectName);
            row.setAmount(item.amount);
            row.setSummary(item.summary);
            itemMapper.insert(row);
        }
    }

    // ------------------------------------------------------------------ 工具

    private FinExpenseClaim requireClaim(Long id) {
        FinExpenseClaim claim = claimMapper.selectById(id);
        if (claim == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "报销单不存在");
        }
        return claim;
    }

    private void requireStatus(FinExpenseClaim claim, String expected) {
        if (!expected.equals(claim.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "单据状态为 " + claim.getStatus() + "，不允许该操作");
        }
    }

    private List<FinExpenseClaimItem> listItems(Long claimId) {
        return itemMapper.selectList(new LambdaQueryWrapper<FinExpenseClaimItem>()
                        .eq(FinExpenseClaimItem::getClaimId, claimId))
                .stream()
                .sorted(Comparator.comparing(FinExpenseClaimItem::getLineNo,
                        Comparator.nullsLast(Comparator.naturalOrder())))
                .collect(Collectors.toList());
    }

    /** 并发兜底：本项目的 updateById 更新 0 行不抛异常（坑 52） */
    private void requireUpdated(int rows) {
        if (rows == 0) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "单据已被他人修改，请刷新后重试");
        }
    }

    private String trimTo(String value, int max) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max);
    }

    /** 单号：EX + yyyyMMdd + 3 位流水，查最大号含已删除（坑 17） */
    private String generateDocNo() {
        String prefix = "EX" + LocalDate.now().format(DOC_DATE_FMT) + "-";
        String maxDocNo = claimMapper.selectMaxDocNoIncludeDeleted(prefix);
        int seq = 1;
        if (maxDocNo != null) {
            try {
                seq = Integer.parseInt(maxDocNo.substring(prefix.length())) + 1;
            } catch (NumberFormatException ignored) {
                // 单号被人工改过就从头开始，唯一索引会兜住冲突
            }
        }
        return prefix + String.format("%03d", seq);
    }

    private Long currentUserId() {
        try {
            Object principal = SecurityContextHolder.getContext().getAuthentication() == null
                    ? null : SecurityContextHolder.getContext().getAuthentication().getPrincipal();
            if (principal instanceof Long value) {
                return value;
            }
            if (principal instanceof String text && StringUtils.hasText(text)) {
                return Long.valueOf(text);
            }
        } catch (Exception ignored) {
            // 无登录态（测试/开放平台）时留空
        }
        return null;
    }
}
