package com.yichen.workflow.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.ApprovalBizType;
import com.yichen.common.spi.ApprovalRolePort;
import com.yichen.common.spi.RoleRef;
import com.yichen.workflow.dto.ApprovalRuleRequest;
import com.yichen.workflow.entity.SysApprovalRule;
import com.yichen.workflow.entity.SysApprovalLink;
import com.yichen.workflow.entity.SysApprovalStep;
import com.yichen.workflow.mapper.SysApprovalLinkMapper;
import com.yichen.workflow.mapper.SysApprovalRuleMapper;
import com.yichen.workflow.mapper.SysApprovalStepMapper;
import com.yichen.workflow.service.ApprovalRuleService;
import com.yichen.workflow.support.ApprovalSupport;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 审批规则维护与匹配（M30）。
 *
 * <p>两条容易踩的线：</p>
 * <ol>
 *   <li><b>同 (bizType, source, priority) 的金额区间不允许重叠</b>——唯一索引只挡「键完全相同」，
 *       挡不住 [0,NULL) 与 [5000,NULL) 同时对 8000 元的单命中（V41 实测）。不同 priority 允许重叠，
 *       由 priority 决定谁先命中。</li>
 *   <li><b>清空 max_amount 必须显式 set null</b>——updateById 跳过 null，否则界面上删了上限、
 *       库里还留着旧值（踩坑 16）。</li>
 * </ol>
 */
@Service
@RequiredArgsConstructor
public class ApprovalRuleServiceImpl extends ServiceImpl<SysApprovalRuleMapper, SysApprovalRule>
        implements ApprovalRuleService {

    /** 一个规则的步骤上限；超过 5 步的审批链在中小企业里只意味着流程没设计（C16） */
    private static final int MAX_STEPS = 5;
    private static final int DEFAULT_PRIORITY = 100;

    private final SysApprovalStepMapper stepMapper;
    private final SysApprovalLinkMapper linkMapper;
    private final ApprovalRolePort rolePort;

    @Override
    public IPage<SysApprovalRule> page(long pageNum, long pageSize, String keyword,
                                       String bizType, String status) {
        LambdaQueryWrapper<SysApprovalRule> wrapper = new LambdaQueryWrapper<SysApprovalRule>()
                .like(StringUtils.hasText(keyword), SysApprovalRule::getName, keyword)
                .eq(StringUtils.hasText(bizType), SysApprovalRule::getBizType, bizType)
                .eq(StringUtils.hasText(status), SysApprovalRule::getStatus, status)
                .orderByAsc(SysApprovalRule::getBizType)
                .orderByAsc(SysApprovalRule::getPriority)
                .orderByDesc(SysApprovalRule::getId);
        IPage<SysApprovalRule> page = page(new Page<>(pageNum, pageSize), wrapper);
        // 列表也要显示步骤链（「谁审」是规则的核心信息），一次 in 批量取，不做 N+1
        if (!page.getRecords().isEmpty()) {
            List<Long> ruleIds = page.getRecords().stream().map(SysApprovalRule::getId).toList();
            Map<Long, List<SysApprovalStep>> stepMap = new HashMap<>();
            for (SysApprovalStep step : stepMapper.selectList(new LambdaQueryWrapper<SysApprovalStep>()
                    .in(SysApprovalStep::getRuleId, ruleIds)
                    .orderByAsc(SysApprovalStep::getStepNo))) {
                stepMap.computeIfAbsent(step.getRuleId(), k -> new ArrayList<>()).add(step);
            }
            Map<Long, String> roleNames = roleNames();
            for (SysApprovalRule rule : page.getRecords()) {
                List<SysApprovalStep> steps = stepMap.getOrDefault(rule.getId(), List.of());
                steps.forEach(s -> s.setRoleName(roleNames.get(s.getRoleId())));
                rule.setSteps(steps);
                rule.setBizTypeName(ApprovalSupport.bizTypeName(rule.getBizType()));
            }
        }
        return page;
    }

    @Override
    public SysApprovalRule detail(Long id) {
        SysApprovalRule rule = require(id);
        rule.setSteps(stepsOf(id));
        rule.setBizTypeName(ApprovalSupport.bizTypeName(rule.getBizType()));
        return rule;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public Long create(ApprovalRuleRequest request) {
        NormalizedRule normalized = normalize(request, null);
        SysApprovalRule rule = new SysApprovalRule();
        apply(rule, normalized);
        try {
            save(rule);
        } catch (DuplicateKeyException e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "已存在完全相同的规则（单据类型 + 来源 + 金额区间 + 优先级）");
        }
        insertSteps(rule.getId(), normalized.steps());
        return rule.getId();
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void update(Long id, ApprovalRuleRequest request) {
        SysApprovalRule exists = require(id);
        NormalizedRule normalized = normalize(request, id);
        if (!Objects.equals(exists.getBizType(), normalized.bizType) && hasRunning(id)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "该规则有在途审批，不能修改单据类型");
        }
        // lambdaUpdate 显式 set：max_amount 由「有值」改成「无上限」时必须真的写 null（踩坑 16）
        lambdaUpdate()
                .eq(SysApprovalRule::getId, id)
                .set(SysApprovalRule::getName, normalized.name())
                .set(SysApprovalRule::getBizType, normalized.bizType())
                .set(SysApprovalRule::getSource, normalized.source())
                .set(SysApprovalRule::getMinAmount, normalized.minAmount())
                .set(SysApprovalRule::getMaxAmount, normalized.maxAmount())
                .set(SysApprovalRule::getPriority, normalized.priority())
                .set(SysApprovalRule::getStatus, normalized.status())
                .set(SysApprovalRule::getUpdatedTime, LocalDateTime.now())
                .update();
        // 步骤链整体替换：逻辑删旧的再插新的，uk_sys_approval_step_no 带 deleted=FALSE 才能重插
        stepMapper.delete(new LambdaQueryWrapper<SysApprovalStep>().eq(SysApprovalStep::getRuleId, id));
        insertSteps(id, normalized.steps());
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void delete(Long id) {
        require(id);
        if (hasRunning(id)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "该规则有在途审批，请等审批结束或先作废单据");
        }
        stepMapper.delete(new LambdaQueryWrapper<SysApprovalStep>().eq(SysApprovalStep::getRuleId, id));
        removeById(id);
    }

    @Override
    public List<SysApprovalStep> stepsOf(Long ruleId) {
        List<SysApprovalStep> steps = stepMapper.selectList(new LambdaQueryWrapper<SysApprovalStep>()
                .eq(SysApprovalStep::getRuleId, ruleId)
                .orderByAsc(SysApprovalStep::getStepNo));
        Map<Long, String> names = roleNames();
        steps.forEach(s -> s.setRoleName(names.get(s.getRoleId())));
        return steps;
    }

    @Override
    public SysApprovalRule match(String bizType, String source, BigDecimal amount) {
        List<SysApprovalRule> candidates = list(new LambdaQueryWrapper<SysApprovalRule>()
                .eq(SysApprovalRule::getBizType, bizType)
                .eq(SysApprovalRule::getStatus, SysApprovalRule.ENABLED)
                .in(SysApprovalRule::getSource, ApprovalBizType.SOURCE_ALL,
                        source == null ? ApprovalBizType.SOURCE_ALL : source));
        SysApprovalRule hit = candidates.stream()
                .filter(rule -> amountMatches(rule, amount))
                // 来源精确匹配优先于 ALL，然后 priority 升序，最后 id 升序（构造顺序即提交顺序）
                .sorted(Comparator
                        .comparingInt((SysApprovalRule r) -> ApprovalBizType.SOURCE_ALL.equals(r.getSource()) ? 1 : 0)
                        .thenComparingInt(r -> r.getPriority() == null ? DEFAULT_PRIORITY : r.getPriority())
                        .thenComparing(SysApprovalRule::getId))
                .findFirst()
                .orElse(null);
        if (hit == null) {
            return null;
        }
        hit.setSteps(stepsOf(hit.getId()));
        return hit;
    }

    /**
     * 金额是否落在区间。amount 为 null（无金额单据）时只命中「0 ~ 无上限」的规则——
     * 给无金额单据配 5 万门槛本来就没法判（C17）。
     */
    private boolean amountMatches(SysApprovalRule rule, BigDecimal amount) {
        BigDecimal min = rule.getMinAmount() == null ? BigDecimal.ZERO : rule.getMinAmount();
        BigDecimal max = rule.getMaxAmount();
        if (amount == null) {
            return min.signum() == 0 && max == null;
        }
        return amount.compareTo(min) >= 0 && (max == null || amount.compareTo(max) < 0);
    }

    // ---------- 内部 ----------

    private SysApprovalRule require(Long id) {
        SysApprovalRule rule = getById(id);
        if (rule == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "审批规则不存在");
        }
        return rule;
    }

    private boolean hasRunning(Long ruleId) {
        return linkMapper.selectCount(new LambdaQueryWrapper<SysApprovalLink>()
                .eq(SysApprovalLink::getRuleId, ruleId)
                .eq(SysApprovalLink::getStatus, SysApprovalLink.RUNNING)) > 0;
    }

    private Map<Long, String> roleNames() {
        Map<Long, String> names = new HashMap<>();
        for (RoleRef role : rolePort.findAll()) {
            names.put(role.id(), role.name());
        }
        return names;
    }

    private void apply(SysApprovalRule rule, NormalizedRule n) {
        rule.setName(n.name());
        rule.setBizType(n.bizType());
        rule.setSource(n.source());
        rule.setMinAmount(n.minAmount());
        rule.setMaxAmount(n.maxAmount());
        rule.setPriority(n.priority());
        rule.setStatus(n.status());
    }

    private void insertSteps(Long ruleId, List<NormalizedRule.NormalizedStep> steps) {
        for (NormalizedRule.NormalizedStep s : steps) {
            SysApprovalStep step = new SysApprovalStep();
            step.setRuleId(ruleId);
            step.setStepNo(s.stepNo());
            step.setStepName(s.stepName());
            step.setRoleId(s.roleId());
            stepMapper.insert(step);
        }
    }

    /**
     * 校验 + 规整。金额区间重叠在这里判（唯一索引只能挡键完全相同，见类注释）。
     */
    private NormalizedRule normalize(ApprovalRuleRequest request, Long excludeId) {
        if (request == null || !StringUtils.hasText(request.getName())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "规则名不能为空");
        }
        String bizType = request.getBizType();
        // TEST_APPROVAL 是引擎单测的类型（不进 ALL、不进下拉、权限码 unmapped:），单独放行
        if (!ApprovalBizType.ALL.contains(bizType) && !ApprovalBizType.TEST_APPROVAL.equals(bizType)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "不支持的单据类型：" + bizType);
        }
        String source = StringUtils.hasText(request.getSource()) ? request.getSource() : ApprovalBizType.SOURCE_ALL;
        if (!ApprovalBizType.SOURCE_ALL.equals(source)
                && !ApprovalBizType.SOURCE_MANUAL.equals(source)
                && !ApprovalBizType.SOURCE_EXTERNAL.equals(source)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "来源只能是 ALL / MANUAL / EXTERNAL");
        }
        BigDecimal min = request.getMinAmount() == null ? BigDecimal.ZERO : request.getMinAmount();
        if (min.signum() < 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "金额下限不能为负");
        }
        BigDecimal max = request.getMaxAmount();
        if (max != null && max.compareTo(min) <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "金额上限必须大于下限");
        }
        int priority = request.getPriority() == null ? DEFAULT_PRIORITY : request.getPriority();
        if (priority < 1 || priority > 999) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "优先级需在 1~999 之间");
        }
        String status = StringUtils.hasText(request.getStatus()) ? request.getStatus() : SysApprovalRule.ENABLED;
        if (!SysApprovalRule.ENABLED.equals(status) && !SysApprovalRule.DISABLED.equals(status)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "状态只能是 ENABLED / DISABLED");
        }

        List<NormalizedRule.NormalizedStep> steps = normalizeSteps(request.getSteps());
        NormalizedRule normalized = new NormalizedRule(request.getName().trim(), bizType, source, min, max,
                priority, status, steps);
        checkOverlap(normalized, excludeId);
        return normalized;
    }

    private List<NormalizedRule.NormalizedStep> normalizeSteps(List<ApprovalRuleRequest.Step> raw) {
        if (raw == null || raw.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "至少需要一个审批步骤");
        }
        if (raw.size() > MAX_STEPS) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "审批步骤最多 " + MAX_STEPS + " 步");
        }
        List<NormalizedRule.NormalizedStep> steps = new ArrayList<>();
        int no = 1;
        for (ApprovalRuleRequest.Step item : raw) {
            if (item == null || item.getRoleId() == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "第 " + no + " 步未选择审批角色");
            }
            RoleRef role = rolePort.findById(item.getRoleId());
            if (role == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "第 " + no + " 步的角色不存在");
            }
            String stepName = StringUtils.hasText(item.getStepName()) ? item.getStepName().trim() : role.name() + "审批";
            steps.add(new NormalizedRule.NormalizedStep(no++, stepName, role.id()));
        }
        return steps;
    }

    /**
     * 同 (bizType, source, priority) 且启用的规则之间不允许区间重叠。
     *
     * <p>判据 `max(a.min,b.min) &lt; min(a.max,b.max)`，NULL 当 +∞。启用中的规则才参与比对——
     * 停用的规则不参与匹配，允许它和启用规则重叠，方便"先配好再启用"。</p>
     *
     * <p>编辑自身时把自己排除（{@code excludeId}）。</p>
     */
    private void checkOverlap(NormalizedRule candidate, Long excludeId) {
        if (!SysApprovalRule.ENABLED.equals(candidate.status())) {
            return;
        }
        List<SysApprovalRule> siblings = list(new LambdaQueryWrapper<SysApprovalRule>()
                .eq(SysApprovalRule::getBizType, candidate.bizType())
                .eq(SysApprovalRule::getSource, candidate.source())
                .eq(SysApprovalRule::getPriority, candidate.priority())
                .eq(SysApprovalRule::getStatus, SysApprovalRule.ENABLED)
                .ne(excludeId != null, SysApprovalRule::getId, excludeId));
        for (SysApprovalRule other : siblings) {
            BigDecimal otherMin = other.getMinAmount() == null ? BigDecimal.ZERO : other.getMinAmount();
            BigDecimal lower = lowerBound(candidate.minAmount(), otherMin);
            BigDecimal upper = upperBound(candidate.maxAmount(), other.getMaxAmount());
            if (upper == null || lower.compareTo(upper) < 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "与同级规则「" + other.getName() + "」的金额区间重叠，请调整金额范围或优先级");
            }
        }
    }

    /** 两个下限取较大者 */
    private BigDecimal lowerBound(BigDecimal a, BigDecimal b) {
        return a.compareTo(b) >= 0 ? a : b;
    }

    /** 两个上限取较小者；任一为 null（无上限）就返回另一个，两个都 null 返回 null */
    private BigDecimal upperBound(BigDecimal a, BigDecimal b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return a.compareTo(b) <= 0 ? a : b;
    }

    /** 规整后的规则与步骤（内部用，避免把校验逻辑散到 create/update 两处） */
    private record NormalizedRule(String name, String bizType, String source, BigDecimal minAmount,
                                  BigDecimal maxAmount, int priority, String status, List<NormalizedStep> steps) {
        private record NormalizedStep(int stepNo, String stepName, Long roleId) {
        }
    }
}
