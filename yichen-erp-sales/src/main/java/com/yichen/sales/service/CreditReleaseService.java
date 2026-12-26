package com.yichen.sales.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.ApprovalBizType;
import com.yichen.sales.dto.CreditCheckResult;
import com.yichen.sales.dto.CreditReleaseSaveRequest;
import com.yichen.sales.entity.SalesCreditRelease;
import com.yichen.sales.entity.SalesOrder;
import com.yichen.sales.mapper.SalesCreditReleaseMapper;
import com.yichen.sales.mapper.SalesOrderMapper;
import com.yichen.workflow.service.ApprovalEngine;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 客户信用放行单（M103）。
 *
 * <p>形状钉死为「一个客户 + 一张销售订单」（D1）。审批通过且未过期时，
 * {@link SalesCreditService#assertAllowed} 跳过「额度超限」拦截；<b>逾期阈值仍然生效</b>（D2）——
 * 逾期是「客户已经欠钱不还」，放行等于继续垫资，不是同一个决策。</p>
 *
 * <p>过期不落库成 {@code EXPIRED}（那要定时任务，且与读时判定必然出现一天口径差），
 * 但过期单会永久占着「一单一张」的部分唯一索引，所以<b>建单时先自动关闭该订单已过期的那张</b>（Q5 附）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CreditReleaseService {

    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final String BIZ = ApprovalBizType.SALES_CREDIT_RELEASE;
    private static final int DEFAULT_VALID_DAYS = 7;
    private static final int MAX_VALID_DAYS = 30;
    private static final String CLOSE_BY_EXPIRED = "已过期，被新单替代";
    private static final String ORDER_APPROVED = "APPROVED";
    private static final String ORDER_CLOSED = "CLOSED";

    private final SalesCreditReleaseMapper releaseMapper;
    private final SalesOrderMapper orderMapper;
    private final BaseCustomerMapper customerMapper;
    private final SalesCreditService creditService;
    private final ApprovalEngine approvalEngine;

    // ==================== 查询 ====================

    public IPage<SalesCreditRelease> page(long pageNum, long pageSize, String status, String keyword) {
        LambdaQueryWrapper<SalesCreditRelease> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(status)) {
            wrapper.eq(SalesCreditRelease::getStatus, status);
        }
        if (StringUtils.hasText(keyword)) {
            wrapper.and(w -> w.like(SalesCreditRelease::getDocNo, keyword)
                    .or().like(SalesCreditRelease::getOrderDocNo, keyword));
        }
        wrapper.orderByDesc(SalesCreditRelease::getCreatedTime);
        IPage<SalesCreditRelease> page = releaseMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
        fillDerived(page.getRecords());
        return page;
    }

    public SalesCreditRelease detail(Long id) {
        SalesCreditRelease release = requireRelease(id);
        fillDerived(List.of(release));
        return release;
    }

    /**
     * 订单页信用条用：该订单当前是否持有生效放行单（`APPROVED` + 未过期）。
     *
     * <p>权限跟着业务页走（`sales:order` / `sales:delivery`），不能让「查不到放行单」把开单搞挂
     * ——M47 预检接口 403 的教训。</p>
     */
    public Map<String, Object> activeOfOrder(Long orderId) {
        Map<String, Object> result = new HashMap<>();
        result.put("active", false);
        if (orderId == null) {
            return result;
        }
        SalesCreditRelease release = findEffective(orderId);
        if (release == null) {
            return result;
        }
        result.put("active", true);
        result.put("id", release.getId());
        result.put("docNo", release.getDocNo());
        result.put("validUntil", release.getValidUntil());
        result.put("releaseAmount", release.getReleaseAmount());
        return result;
    }

    /**
     * 命中判定：该订单是否有生效放行单。**三个条件缺一不可**（设计 §5②）：
     * {@code status='APPROVED'} + {@code valid_until >= today} + {@code deleted=false}。
     *
     * <p>不能只查 {@code uk_sal_credit_release_active}——索引里没有日期列，过期单仍在里面。</p>
     */
    public SalesCreditRelease findEffective(Long orderId) {
        if (orderId == null) {
            return null;
        }
        return releaseMapper.selectOne(new LambdaQueryWrapper<SalesCreditRelease>()
                .eq(SalesCreditRelease::getOrderId, orderId)
                .eq(SalesCreditRelease::getStatus, SalesCreditRelease.STATUS_APPROVED)
                .ge(SalesCreditRelease::getValidUntil, LocalDate.now())
                .orderByDesc(SalesCreditRelease::getApprovedAt)
                .last("LIMIT 1"));
    }

    // ==================== 写操作 ====================

    @Transactional
    public SalesCreditRelease create(CreditReleaseSaveRequest req) {
        if (req.getOrderId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "来源销售订单不能为空");
        }
        SalesOrder order = orderMapper.selectById(req.getOrderId());
        if (order == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "来源销售订单不存在");
        }
        if (ORDER_CLOSED.equals(order.getStatus())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "订单 " + order.getDocNo() + " 已关闭，无需放行");
        }
        String reason = requireReason(req.getReason());
        LocalDate validUntil = normalizeValidUntil(req.getValidUntil());

        BaseCustomer customer = customerMapper.selectById(order.getCustomerId());
        if (customer == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "订单客户不存在或已停用");
        }
        if (customer.getCreditLimit() == null || customer.getCreditLimit().signum() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "该客户未设信用额度（0 = 不控），没有可放行的拦截");
        }

        // 只有「已审核未交」订单的余量已进敞口，草稿/在审订单要把它自己加进来算（设计 §5① 的反面）
        boolean counted = ORDER_APPROVED.equals(order.getStatus());
        BigDecimal orderAmount = nz(order.getTotalAmount());
        BigDecimal add = counted ? BigDecimal.ZERO : orderAmount;
        CreditCheckResult check = creditService.check(order.getCustomerId(), add, null);
        if ("OVERDUE".equals(check.getLevel())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "该客户被逾期阈值阻断，放行单不豁免逾期：请先催款核销，或调大客户逾期阈值");
        }
        if (check.isAllowed()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "当前未超额（" + check.getMessage() + "），无需放行");
        }

        // 过期单占着「一单一张」的唯一索引，先关掉它（写路径解决，不引入定时任务）
        closeExpiredOfOrder(order.getId());

        SalesCreditRelease release = new SalesCreditRelease();
        release.setStatus(SalesCreditRelease.STATUS_DRAFT);
        release.setDocNo(generateDocNo());
        release.setCustomerId(order.getCustomerId());
        release.setOrderId(order.getId());
        release.setOrderDocNo(order.getDocNo());
        release.setOrderAmount(orderAmount);
        release.setLimitAmount(nz(check.getLimitAmount()));
        release.setExposureAmount(nz(check.getExposure()));
        release.setReleaseAmount(nz(check.getExposure()).add(add).subtract(nz(check.getLimitAmount())));
        release.setReason(reason);
        release.setValidUntil(validUntil);
        release.setRemark(req.getRemark());
        try {
            releaseMapper.insert(release);
        } catch (DuplicateKeyException e) {
            SalesCreditRelease running = releaseMapper.selectOne(new LambdaQueryWrapper<SalesCreditRelease>()
                    .eq(SalesCreditRelease::getOrderId, order.getId())
                    .in(SalesCreditRelease::getStatus,
                            List.of(SalesCreditRelease.STATUS_SUBMITTED, SalesCreditRelease.STATUS_APPROVED))
                    .last("LIMIT 1"));
            throw new BusinessException(ErrorCode.PARAM_ERROR, "该订单已有在途或生效的放行单 "
                    + (running != null ? running.getDocNo() : "") + "（同一订单同时只能有一张）");
        }
        return detail(release.getId());
    }

    @Transactional
    public SalesCreditRelease update(Long id, CreditReleaseSaveRequest req) {
        SalesCreditRelease release = requireRelease(id);
        if (!SalesCreditRelease.STATUS_DRAFT.equals(release.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有草稿状态的放行单才能修改");
        }
        String reason = requireReason(req.getReason());
        LocalDate validUntil = normalizeValidUntil(req.getValidUntil());
        // 显式 set 三列（坑 16：updateById 跳过 null，remark 清空要显式写）
        int rows = releaseMapper.update(null, new LambdaUpdateWrapper<SalesCreditRelease>()
                .eq(SalesCreditRelease::getId, id)
                .eq(SalesCreditRelease::getStatus, SalesCreditRelease.STATUS_DRAFT)
                .set(SalesCreditRelease::getReason, reason)
                .set(SalesCreditRelease::getValidUntil, validUntil)
                .set(SalesCreditRelease::getRemark, req.getRemark()));
        requireUpdated(rows);
        return detail(id);
    }

    @Transactional
    public void submit(Long id) {
        SalesCreditRelease release = requireRelease(id);
        assertStatus(release, SalesCreditRelease.STATUS_DRAFT, SalesCreditRelease.STATUS_REJECTED,
                SalesCreditRelease.STATUS_SUBMITTED);
        if (release.getValidUntil() != null && release.getValidUntil().isBefore(LocalDate.now())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "放行单已过期（有效至 "
                    + release.getValidUntil() + "），请改有效期后再提交");
        }
        // 草稿不占位，占位发生在「提交」这一刻（部分唯一索引只覆盖 SUBMITTED/APPROVED）：
        // 先查一遍给友好提示，索引负责并发兜底（先查后插在并发下挡不住，坑 25）
        assertNoRunningRelease(release);
        try {
            releaseMapper.update(null, new LambdaUpdateWrapper<SalesCreditRelease>()
                    .eq(SalesCreditRelease::getId, id)
                    .in(SalesCreditRelease::getStatus,
                            List.of(SalesCreditRelease.STATUS_DRAFT, SalesCreditRelease.STATUS_REJECTED))
                    .set(SalesCreditRelease::getStatus, SalesCreditRelease.STATUS_SUBMITTED));
        } catch (DuplicateKeyException e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "该订单已有在途或生效的放行单，同一订单同时只能有一张");
        }
        approvalEngine.start(BIZ, id, release.getDocNo(), nz(release.getReleaseAmount()),
                ApprovalBizType.SOURCE_MANUAL);
    }

    /** 审批通过：有在途流程就走引擎，没有（未配规则）直接落地 */
    @Transactional
    public void approve(Long id) {
        if (approvalEngine.findRunning(BIZ, id) != null) {
            approvalEngine.approve(BIZ, id, null);
        } else {
            markApproved(id);
        }
    }

    @Transactional
    public void reject(Long id, String comment) {
        if (approvalEngine.findRunning(BIZ, id) != null) {
            approvalEngine.reject(BIZ, id, comment);
        } else {
            markRejected(id, comment);
        }
    }

    /** 回调入口：审批链走完 */
    @Transactional
    public void markApproved(Long id) {
        SalesCreditRelease release = requireRelease(id);
        assertStatus(release, SalesCreditRelease.STATUS_SUBMITTED, SalesCreditRelease.STATUS_APPROVED);
        int rows = releaseMapper.update(null, new LambdaUpdateWrapper<SalesCreditRelease>()
                .eq(SalesCreditRelease::getId, id)
                .eq(SalesCreditRelease::getStatus, SalesCreditRelease.STATUS_SUBMITTED)
                .set(SalesCreditRelease::getStatus, SalesCreditRelease.STATUS_APPROVED)
                .set(SalesCreditRelease::getApprovedAt, LocalDateTime.now()));
        requireUpdated(rows);
        log.info("信用放行单生效：docNo={} orderId={} 有效至 {} 放行金额 {}",
                release.getDocNo(), release.getOrderId(), release.getValidUntil(),
                release.getReleaseAmount());
    }

    @Transactional
    public void markRejected(Long id, String comment) {
        SalesCreditRelease release = requireRelease(id);
        assertStatus(release, SalesCreditRelease.STATUS_SUBMITTED, SalesCreditRelease.STATUS_REJECTED);
        releaseMapper.update(null, new LambdaUpdateWrapper<SalesCreditRelease>()
                .eq(SalesCreditRelease::getId, id)
                .eq(SalesCreditRelease::getStatus, SalesCreditRelease.STATUS_SUBMITTED)
                .set(SalesCreditRelease::getStatus, SalesCreditRelease.STATUS_REJECTED)
                .set(SalesCreditRelease::getClosedAt, LocalDateTime.now())
                .set(SalesCreditRelease::getCloseReason, truncate(comment)));
    }

    /** 撤销：DRAFT/SUBMITTED/APPROVED 都允许（坑 18：已提交的单据要留痕，只能关闭不能删）；理由必填 */
    @Transactional
    public void close(Long id, String reason) {
        SalesCreditRelease release = requireRelease(id);
        if (SalesCreditRelease.STATUS_CLOSED.equals(release.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "放行单已撤销，请勿重复操作");
        }
        if (SalesCreditRelease.STATUS_REJECTED.equals(release.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "放行单已被驳回，无需撤销");
        }
        String text = StringUtils.hasText(reason) ? reason.trim() : null;
        if (text == null || text.length() < 2) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "撤销放行单必须填写原因");
        }
        int rows = releaseMapper.update(null, new LambdaUpdateWrapper<SalesCreditRelease>()
                .eq(SalesCreditRelease::getId, id)
                .in(SalesCreditRelease::getStatus, List.of(SalesCreditRelease.STATUS_DRAFT,
                        SalesCreditRelease.STATUS_SUBMITTED, SalesCreditRelease.STATUS_APPROVED))
                .set(SalesCreditRelease::getStatus, SalesCreditRelease.STATUS_CLOSED)
                .set(SalesCreditRelease::getClosedAt, LocalDateTime.now())
                .set(SalesCreditRelease::getCloseReason, truncate(text)));
        requireUpdated(rows);
        // 在途流程必须一起撤掉，否则待办里还挂着一张已失效的放行单
        approvalEngine.cancel(BIZ, id, "放行单撤销");
        log.info("信用放行单撤销：docNo={} 原因={}", release.getDocNo(), text);
    }

    @Transactional
    public void delete(Long id) {
        SalesCreditRelease release = requireRelease(id);
        if (!SalesCreditRelease.STATUS_DRAFT.equals(release.getStatus())
                && !SalesCreditRelease.STATUS_REJECTED.equals(release.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "只有草稿或被驳回的放行单才能删除；已提交的请走撤销留痕");
        }
        releaseMapper.deleteById(id);
    }

    // ==================== 内部 ====================

    /** 同一订单只允许一张在途/生效的放行单（提交与审批都要过这一关） */
    private void assertNoRunningRelease(SalesCreditRelease release) {
        SalesCreditRelease running = releaseMapper.selectOne(new LambdaQueryWrapper<SalesCreditRelease>()
                .eq(SalesCreditRelease::getOrderId, release.getOrderId())
                .ne(SalesCreditRelease::getId, release.getId())
                .in(SalesCreditRelease::getStatus,
                        List.of(SalesCreditRelease.STATUS_SUBMITTED, SalesCreditRelease.STATUS_APPROVED))
                .last("LIMIT 1"));
        if (running != null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "该订单已有在途或生效的放行单 "
                    + running.getDocNo() + "（同一订单同时只能有一张）");
        }
    }

    /** 关闭该订单已过期但仍占着唯一索引的生效单（设计 Q5 附） */    private void closeExpiredOfOrder(Long orderId) {
        int rows = releaseMapper.update(null, new LambdaUpdateWrapper<SalesCreditRelease>()
                .eq(SalesCreditRelease::getOrderId, orderId)
                .eq(SalesCreditRelease::getStatus, SalesCreditRelease.STATUS_APPROVED)
                .lt(SalesCreditRelease::getValidUntil, LocalDate.now())
                .set(SalesCreditRelease::getStatus, SalesCreditRelease.STATUS_CLOSED)
                .set(SalesCreditRelease::getClosedAt, LocalDateTime.now())
                .set(SalesCreditRelease::getCloseReason, CLOSE_BY_EXPIRED));
        if (rows > 0) {
            log.info("信用放行单过期自动关闭：orderId={} 行数={}", orderId, rows);
        }
    }

    private void fillDerived(List<SalesCreditRelease> records) {
        if (records == null || records.isEmpty()) {
            return;
        }
        LocalDate today = LocalDate.now();
        List<Long> customerIds = records.stream().map(SalesCreditRelease::getCustomerId)
                .filter(Objects::nonNull).distinct().toList();
        Map<Long, BaseCustomer> customers = new HashMap<>();
        if (!customerIds.isEmpty()) {
            for (BaseCustomer c : customerMapper.selectBatchIds(customerIds)) {
                customers.put(c.getId(), c);
            }
        }
        for (SalesCreditRelease r : records) {
            boolean expired = r.getValidUntil() != null && r.getValidUntil().isBefore(today);
            r.setExpired(expired);
            r.setEffective(SalesCreditRelease.STATUS_APPROVED.equals(r.getStatus()) && !expired);
            BaseCustomer c = customers.get(r.getCustomerId());
            if (c != null) {
                r.setCustomerName(c.getName());
                r.setCustomerCode(c.getCode());
            }
        }
    }

    private String requireReason(String reason) {
        String text = reason == null ? null : reason.trim();
        if (text == null || text.length() < 4) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "申请理由必填且不少于 4 个字（审批人要据此判断）");
        }
        if (text.length() > 200) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "申请理由不能超过 200 个字");
        }
        return text;
    }

    private LocalDate normalizeValidUntil(LocalDate validUntil) {
        LocalDate today = LocalDate.now();
        LocalDate target = validUntil == null ? today.plusDays(DEFAULT_VALID_DAYS) : validUntil;
        if (target.isBefore(today)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "生效截止日不能早于今天");
        }
        if (target.isAfter(today.plusDays(MAX_VALID_DAYS))) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "生效截止日最多 " + MAX_VALID_DAYS + " 天（超过一个账期的「先发」应走调整额度）");
        }
        return target;
    }

    /** 单号：RL + yyyyMMdd + 3 位流水；刻意不用 CR（与 M102 收款批 RC 只差字母顺序，极易串号） */
    private String generateDocNo() {
        String prefix = "RL" + LocalDate.now().format(DOC_DATE_FMT) + "-";
        String max = releaseMapper.selectMaxDocNoIncludeDeleted(prefix);
        int seq = 1;
        if (max != null && max.startsWith(prefix)) {
            try {
                seq = Integer.parseInt(max.substring(prefix.length())) + 1;
            } catch (NumberFormatException ignored) {
            }
        }
        return prefix + String.format("%03d", seq);
    }

    private SalesCreditRelease requireRelease(Long id) {
        SalesCreditRelease release = releaseMapper.selectById(id);
        if (release == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "信用放行单不存在");
        }
        return release;
    }

    private void assertStatus(SalesCreditRelease release, String... allowed) {
        for (String s : allowed) {
            if (s.equals(release.getStatus())) {
                return;
            }
        }
        throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                "放行单状态为 " + release.getStatus() + "，不允许此操作");
    }

    /** 条件更新的 0 行检查（坑 52：MyBatis-Plus 更新 0 行不抛异常） */
    private void requireUpdated(int rows) {
        if (rows == 0) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "放行单已被他人处理，请刷新后重试");
        }
    }

    private String truncate(String text) {
        if (text == null) {
            return null;
        }
        return text.length() > 200 ? text.substring(0, 200) : text;
    }

    private BigDecimal nz(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }
}
