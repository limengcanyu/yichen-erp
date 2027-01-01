package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.constant.VoucherBizType;
import com.yichen.finance.dto.SubjectBalanceRow;
import com.yichen.finance.dto.VoucherDetailResponse;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinAccount;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.entity.FinVoucherLine;
import com.yichen.finance.mapper.FinAccountMapper;
import com.yichen.finance.mapper.FinVoucherLineMapper;
import com.yichen.finance.mapper.FinVoucherMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 财务凭证服务：自动记账（借贷平衡校验）、冲销、科目余额统计
 */
@Service
@RequiredArgsConstructor
public class FinanceService {

    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");

    /**
     * 期末结转损益的凭证类型：唯一一个「允许往已关账期间记账」的 bizType。
     * 关账管的是业务不能再动，结转是关账之后的财务动作；系统没有手工记账 HTTP 入口，
     * 外部构造不出这个 bizType（见 docs/profit-transfer-design.md §3-C5）。
     */
    public static final String BIZ_TYPE_PERIOD_CLOSING = "PERIOD_CLOSING";

    /**
     * 期初余额的凭证类型：期初日期必然落在「启用期间之前」，那一个月很可能已关账，
     * 所以它同样在关账豁免白名单里（见 docs/opening-balance-design.md §3-C6）。
     */
    public static final String BIZ_TYPE_OPENING = "OPENING";

    /**
     * 年度结转的凭证类型：年末把 4103 本年利润转到 4104 未分配利润。
     * <p>凭证日期恒为 {year}-12-31，而那个月必然已经关账（年结前置就是「12 月已关账」），
     * 所以它同样必须在关账豁免白名单里（见 docs/year-closing-design.md §2.6）。
     * <p>biz_id = 年份数字（如 2026）——不建年度表，靠 uk_fin_voucher_biz 保证一年一张；
     * 不学 OPENING 用 0 当哨兵，年结是「每年一张」，全用 0 第二年就撞索引。
     */
    public static final String BIZ_TYPE_YEAR_CLOSING = "YEAR_CLOSING";

    /**
     * 固定资产购入凭证（M39）：启用资产卡片时借 1601 贷 1002。
     * <p>一台资产一张，biz_id = fin_asset.id；不进关账豁免白名单——购置必须落在未关账期间。
     */
    public static final String BIZ_TYPE_ASSET_ACQUISITION = "ASSET_ACQUISITION";

    /**
     * 固定资产月度折旧凭证（M39）：借 6602 贷 1602，一期一张汇总。
     * <p><b>biz_id = 期间去横线的 yyyyMM 整数（如 202612），不是 fin_period.id</b>——
     * M32 定「fin_period 无行 = 未关账」，而折旧通常在月末计提、此时期间还没关账、拿不到 id。
     * 同一 bizType 内 biz_id 语义必须唯一：这里「一期一张」，另外两个是「一台一张」，别混。
     */
    public static final String BIZ_TYPE_ASSET_DEPRECIATION = "ASSET_DEPRECIATION";

    /**
     * 固定资产报废凭证（M39）：借 1602 + 借 6711 贷 1601。
     * <p>一台资产一张，biz_id = fin_asset.id（一台只能处置一次，天然唯一）。
     */
    public static final String BIZ_TYPE_ASSET_DISPOSAL = "ASSET_DISPOSAL";

    /**
     * 存货跌价准备计提/转回凭证（M73）：借 6702 贷 1471，或反向转回，一期一张。
     * <p>biz_id = fin_inventory_impairment.id（一期间一张有效单，天然唯一）。
     * <p>不进关账豁免白名单——计提必须落在未关账期间（M73 D10 已把守卫前置到生成，双保险）。
     * <p>顺带一条：{@code FinanceService.post} 对差额为 0 的场景根本不会被调用（M73 D6 直接不出凭证），
     * 否则会撞「每条分录必须有且仅有一个正数金额」。
     */
    public static final String BIZ_TYPE_INVENTORY_IMPAIRMENT = "INVENTORY_IMPAIRMENT";

    /**
     * 关账豁免白名单：只有这三类凭证允许写进已关账期间。
     * 用常量集合而不是 if 套 if——第四个例外出现时只改这一处。
     */
    private static final Set<String> PERIOD_CLOSED_EXEMPT =
            Set.of(BIZ_TYPE_PERIOD_CLOSING, BIZ_TYPE_OPENING, BIZ_TYPE_YEAR_CLOSING);

    /** in 查询分片大小（PG 参数上限 + 租户拦截器同时拼条件，按 500 分片是既有做法） */
    private static final int IN_CHUNK = 500;

    private final FinVoucherMapper voucherMapper;
    private final FinVoucherLineMapper lineMapper;
    private final FinAccountMapper accountMapper;
    private final FinPeriodService periodService;

    public IPage<FinVoucher> page(long pageNum, long pageSize, String keyword, String bizType, String status) {
        LambdaQueryWrapper<FinVoucher> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(keyword)) {
            wrapper.and(w -> w.like(FinVoucher::getDocNo, keyword)
                    .or().like(FinVoucher::getBizNo, keyword));
        }
        if (StringUtils.hasText(bizType)) wrapper.eq(FinVoucher::getBizType, bizType);
        if (StringUtils.hasText(status)) wrapper.eq(FinVoucher::getStatus, status);
        wrapper.orderByDesc(FinVoucher::getVoucherDate).orderByDesc(FinVoucher::getCreatedTime);
        return voucherMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
    }

    public VoucherDetailResponse detail(Long id) {
        FinVoucher voucher = voucherMapper.selectById(id);
        if (voucher == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "凭证不存在");
        }
        List<FinVoucherLine> lines = lineMapper.selectList(
                new LambdaQueryWrapper<FinVoucherLine>().eq(FinVoucherLine::getVoucherId, id)
                        .orderByAsc(FinVoucherLine::getLineNo));
        return VoucherDetailResponse.of(voucher, lines);
    }

    /**
     * 自动记账：同一业务单据只记一次；借贷合计必须相等（否则抛 30003 让业务审核事务回滚）
     */
    @Transactional
    public FinVoucher post(VoucherPostRequest req) {
        if (!StringUtils.hasText(req.getBizType()) || req.getBizId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "业务单据类型/ID不能为空");
        }
        // 幂等：同一业务单据已有凭证则直接返回（防止重复审核/回调造成重复记账）
        FinVoucher existing = voucherMapper.selectOne(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, req.getBizType())
                .eq(FinVoucher::getBizId, req.getBizId())
                .last("LIMIT 1"));
        if (existing != null) {
            return existing;
        }
        // 会计期间准入：目标日期所属期间已关账则整单拒绝（含成本重估回填原日期的情况）
        // 唯一豁免：期末结转必须写进已关账的期间，否则永远结不了账
        LocalDate voucherDate = req.getVoucherDate() != null ? req.getVoucherDate() : LocalDate.now();
        if (!PERIOD_CLOSED_EXEMPT.contains(req.getBizType())) {
            periodService.requireOpen(voucherDate);
        }
        if (req.getLines() == null || req.getLines().isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "凭证分录不能为空");
        }
        List<FinAccount> accounts = accountMapper.selectList(null);
        Map<String, FinAccount> accountMap = accounts.stream()
                .collect(Collectors.toMap(FinAccount::getCode, Function.identity(), (a, b) -> a));

        BigDecimal totalDebit = BigDecimal.ZERO;
        BigDecimal totalCredit = BigDecimal.ZERO;
        List<FinVoucherLine> lines = new ArrayList<>();
        int lineNo = 0;
        for (VoucherPostRequest.Line reqLine : req.getLines()) {
            FinAccount account = accountMap.get(reqLine.getSubjectCode());
            if (account == null || !"ENABLED".equals(account.getStatus())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "会计科目不存在或已停用：" + reqLine.getSubjectCode());
            }
            BigDecimal debit = reqLine.getDebitAmount() == null ? BigDecimal.ZERO : reqLine.getDebitAmount();
            BigDecimal credit = reqLine.getCreditAmount() == null ? BigDecimal.ZERO : reqLine.getCreditAmount();
            if (debit.signum() < 0 || credit.signum() < 0 || (debit.signum() == 0) == (credit.signum() == 0)) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "每条分录的借方或贷方必须有且仅有一个正数金额");
            }
            totalDebit = totalDebit.add(debit);
            totalCredit = totalCredit.add(credit);
            FinVoucherLine line = new FinVoucherLine();
            line.setLineNo(++lineNo);
            line.setSummary(reqLine.getSummary());
            line.setSubjectCode(account.getCode());
            line.setSubjectName(account.getName());
            line.setDebitAmount(debit.setScale(4, RoundingMode.HALF_UP));
            line.setCreditAmount(credit.setScale(4, RoundingMode.HALF_UP));
            lines.add(line);
        }
        if (totalDebit.compareTo(totalCredit) != 0) {
            throw new BusinessException(ErrorCode.VOUCHER_NOT_BALANCE,
                    "借贷不平衡：借 " + totalDebit.toPlainString() + " 贷 " + totalCredit.toPlainString());
        }

        FinVoucher voucher = new FinVoucher();
        voucher.setVoucherDate(voucherDate);
        voucher.setBizType(req.getBizType());
        voucher.setBizId(req.getBizId());
        voucher.setBizNo(req.getBizNo());
        voucher.setTotalDebit(totalDebit.setScale(4, RoundingMode.HALF_UP));
        voucher.setTotalCredit(totalCredit.setScale(4, RoundingMode.HALF_UP));
        voucher.setStatus("POSTED");
        voucher.setAuditorId(currentUserId());
        voucher.setAuditTime(LocalDateTime.now());
        voucher.setRemark(req.getRemark());
        voucher.setDocNo(generateDocNo());
        voucherMapper.insert(voucher);

        for (FinVoucherLine line : lines) {
            line.setVoucherId(voucher.getId());
            lineMapper.insert(line);
        }
        return voucher;
    }

    /** 冲销凭证：POSTED -> VOID（不计入科目余额） */
    @Transactional
    public void voidVoucher(Long id) {
        FinVoucher voucher = voucherMapper.selectById(id);
        if (voucher == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "凭证不存在");
        }
        if (!"POSTED".equals(voucher.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有已记账凭证可以冲销");
        }
        // M131：有业务载体的凭证不许裸冲销——冲掉它业务侧不会回滚，账上少一笔、库里货还在。
        // 真机 7 张采购入库就是这样变成 VOID 的（单据 APPROVED、7 件成本还在库、凭证 VOID），
        // 账实差 73.50 × 7 = 514.50，关账清单 STOCK_VOUCHER_GAP 拦了三个月。
        if (VoucherBizType.hasBusinessCarrier(voucher.getBizType())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "「" + VoucherBizType.labelOf(voucher.getBizType()) + "」凭证背后有业务单据，不能直接冲销："
                            + "请到对应单据上走作废/反做，让库存与总账一起回滚；"
                            + "若凭证确实丢了（单据与库存都在），到库存成本页的「单据级缺口」里重记账");
        }
        // 已关账期间的凭证不允许冲销（冲销等于改已关月份的账）；结转凭证例外，否则反结转无处落地
        if (!PERIOD_CLOSED_EXEMPT.contains(voucher.getBizType())) {
            periodService.requireOpen(voucher.getVoucherDate());
        }
        voucher.setStatus("VOID");
        voucherMapper.updateById(voucher);
    }

    /**
     * 科目余额表（三段式）：期初余额 + 本期借贷发生额 = 期末余额。
     * 期初 = voucher_date &lt; from 的累计（from 为 null 时没有起点，期初一律 0）；
     * 行集合 = 期初有余额 或 本期有发生额的科目——只有期初、本期无发生的科目也必须出现，
     * 否则期初列的数字没有行可放。仅统计 POSTED 凭证，VOID 不计入。
     * 见 docs/opening-balance-design.md §3-C8
     */
    public List<SubjectBalanceRow> subjectBalance(LocalDate from, LocalDate to) {
        Map<String, BigDecimal[]> opening = new LinkedHashMap<>();
        if (from != null) {
            accumulate(opening, null, from.minusDays(1));
        }
        Map<String, BigDecimal[]> current = new LinkedHashMap<>();
        accumulate(current, from, to);

        Set<String> codes = new LinkedHashSet<>();
        codes.addAll(opening.keySet());
        codes.addAll(current.keySet());
        if (codes.isEmpty()) return List.of();

        Map<String, FinAccount> accountMap = accountMapper.selectList(null).stream()
                .collect(Collectors.toMap(FinAccount::getCode, Function.identity(), (a, b) -> a));
        List<SubjectBalanceRow> result = new ArrayList<>();
        for (String code : codes) {
            FinAccount acc = accountMap.get(code);
            SubjectBalanceRow row = new SubjectBalanceRow();
            row.setSubjectCode(code);
            row.setSubjectName(acc == null ? code : acc.getName());
            row.setCategory(acc == null ? null : acc.getCategory());
            BigDecimal[] o = opening.get(code);
            BigDecimal[] c = current.get(code);
            BigDecimal openDebit = o == null ? BigDecimal.ZERO : o[0];
            BigDecimal openCredit = o == null ? BigDecimal.ZERO : o[1];
            BigDecimal curDebit = c == null ? BigDecimal.ZERO : c[0];
            BigDecimal curCredit = c == null ? BigDecimal.ZERO : c[1];
            row.setDebitTotal(curDebit);
            row.setCreditTotal(curCredit);
            // 余额方向：ASSET/EXPENSE 借-贷，LIABILITY/INCOME/EQUITY 贷-借
            boolean debitSide = "ASSET".equals(row.getCategory()) || "EXPENSE".equals(row.getCategory());
            BigDecimal openingBalance = debitSide
                    ? openDebit.subtract(openCredit) : openCredit.subtract(openDebit);
            BigDecimal net = debitSide
                    ? curDebit.subtract(curCredit) : curCredit.subtract(curDebit);
            row.setOpeningBalance(openingBalance);
            row.setBalance(openingBalance.add(net));
            result.add(row);
        }
        result.sort((a, b) -> a.getSubjectCode().compareTo(b.getSubjectCode()));
        return result;
    }

    /** 把 [from, to] 内 POSTED 凭证的借贷发生额按科目累加到 target（from 为 null 表示不限起点） */
    private void accumulate(Map<String, BigDecimal[]> target, LocalDate from, LocalDate to) {
        LambdaQueryWrapper<FinVoucher> vw = new LambdaQueryWrapper<>();
        vw.eq(FinVoucher::getStatus, "POSTED");
        if (from != null) vw.ge(FinVoucher::getVoucherDate, from);
        if (to != null) vw.le(FinVoucher::getVoucherDate, to);
        List<Long> ids = voucherMapper.selectList(vw).stream()
                .map(FinVoucher::getId).collect(Collectors.toList());
        if (ids.isEmpty()) return;
        for (int i = 0; i < ids.size(); i += IN_CHUNK) {
            List<Long> chunk = ids.subList(i, Math.min(i + IN_CHUNK, ids.size()));
            List<FinVoucherLine> lines = lineMapper.selectList(
                    new LambdaQueryWrapper<FinVoucherLine>().in(FinVoucherLine::getVoucherId, chunk));
            for (FinVoucherLine line : lines) {
                BigDecimal[] arr = target.computeIfAbsent(line.getSubjectCode(),
                        k -> new BigDecimal[]{BigDecimal.ZERO, BigDecimal.ZERO});
                arr[0] = arr[0].add(line.getDebitAmount() == null ? BigDecimal.ZERO : line.getDebitAmount());
                arr[1] = arr[1].add(line.getCreditAmount() == null ? BigDecimal.ZERO : line.getCreditAmount());
            }
        }
    }

    /** 凭证号：PZ + yyyyMMdd + 3 位流水（取号含已逻辑删除的行，反结转后不会重号） */
    private String generateDocNo() {
        String prefix = "PZ" + LocalDate.now().format(DOC_DATE_FMT) + "-";
        String maxDocNo = voucherMapper.selectMaxDocNoIncludeDeleted(prefix);
        int seq = 1;
        if (maxDocNo != null) {
            try {
                seq = Integer.parseInt(maxDocNo.substring(prefix.length())) + 1;
            } catch (NumberFormatException ignored) {
            }
        }
        return prefix + String.format("%03d", seq);
    }

    private Long currentUserId() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof Long userId) {
            return userId;
        }
        return null;
    }
}
