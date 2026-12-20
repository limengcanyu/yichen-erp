package com.yichen.workflow.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.ApprovalRolePort;
import com.yichen.common.spi.RoleRef;
import com.yichen.common.spi.UserDisplayPort;
import com.yichen.framework.config.TenantContext;
import com.yichen.workflow.dto.ApprovalRecordView;
import com.yichen.workflow.dto.ApprovalStateView;
import com.yichen.workflow.dto.TodoTaskView;
import com.yichen.workflow.entity.SysApprovalLink;
import com.yichen.workflow.entity.SysApprovalRule;
import com.yichen.workflow.entity.SysApprovalStep;
import com.yichen.workflow.mapper.SysApprovalLinkMapper;
import com.yichen.workflow.mapper.SysApprovalStepMapper;
import com.yichen.workflow.service.ApprovalEngine;
import com.yichen.workflow.service.ApprovalRuleService;
import com.yichen.workflow.support.ApprovalCallbackRegistry;
import com.yichen.workflow.support.ApprovalSupport;
import com.yichen.workflow.support.BpmnBuilder;
import lombok.RequiredArgsConstructor;
import org.flowable.engine.HistoryService;
import org.flowable.engine.RepositoryService;
import org.flowable.engine.RuntimeService;
import org.flowable.engine.TaskService;
import org.flowable.engine.history.HistoricProcessInstance;
import org.flowable.engine.repository.ProcessDefinition;
import org.flowable.engine.runtime.ProcessInstance;
import org.flowable.engine.task.Comment;
import org.flowable.identitylink.api.IdentityLink;
import org.flowable.task.api.Task;
import org.flowable.task.api.history.HistoricTaskInstance;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 审批引擎实现（M30）：Flowable 只管跑流程，规则、状态、快照全在自有表里。
 *
 * <p>三条实现约定：</p>
 * <ol>
 *   <li><b>流程定义按租户部署</b>，key 里带步骤链签名，规则一改就是新 key——在途流程继续跑旧定义，
 *       不需要任何迁移（设计文档 §5.2/§5.3）。</li>
 *   <li><b>审批人只能动自己的任务</b>：候选组 ∩ 我的角色 为空就 10003；任务被别人 claim 走了就 30002。</li>
 *   <li><b>最后一步的业务落地与审批同事务</b>：回调抛异常时 Flowable 的 complete 一并回滚，任务留在待办里（C12）。</li>
 * </ol>
 */
@Service
@RequiredArgsConstructor
public class ApprovalEngineImpl implements ApprovalEngine {

    private static final Logger log = LoggerFactory.getLogger(ApprovalEngineImpl.class);

    private static final String VAR_BIZ_TYPE = "bizType";
    private static final String VAR_BIZ_ID = "bizId";
    private static final String VAR_DOC_NO = "docNo";
    private static final String REJECT_PREFIX = "驳回：";
    private static final String CANDIDATE = "candidate";

    private final RepositoryService repositoryService;
    private final RuntimeService runtimeService;
    private final TaskService taskService;
    private final HistoryService historyService;
    private final ApprovalRuleService ruleService;
    private final SysApprovalLinkMapper linkMapper;
    private final SysApprovalStepMapper stepMapper;
    private final ApprovalCallbackRegistry callbackRegistry;
    private final ApprovalRolePort rolePort;
    private final UserDisplayPort userPort;

    // ================= 写 =================

    @Override
    @Transactional(rollbackFor = Exception.class)
    public boolean start(String bizType, Long bizId, String docNo, BigDecimal amount, String source) {
        SysApprovalRule rule = ruleService.match(bizType, source, amount);
        if (rule == null) {
            log.debug("单据 {}#{} 无匹配审批规则，直接通过", bizType, bizId);
            return false;
        }
        List<SysApprovalStep> steps = rule.getSteps();
        if (steps == null || steps.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "审批规则「" + rule.getName() + "」没有配置步骤");
        }
        List<String> stepNames = new ArrayList<>(steps.size());
        List<String> roleCodes = new ArrayList<>(steps.size());
        for (SysApprovalStep step : steps) {
            RoleRef role = rolePort.findById(step.getRoleId());
            if (role == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "审批规则「" + rule.getName() + "」第 " + step.getStepNo() + " 步的角色已被删除，请先修规则");
            }
            stepNames.add(step.getStepName());
            roleCodes.add(role.code());
        }

        Long tenantId = tenantId();
        String key = ApprovalSupport.definitionKey(bizType, roleCodes);
        ensureDeployed(key, ApprovalSupport.bizTypeName(bizType) + "审批（" + steps.size() + " 级）",
                stepNames, roleCodes, tenantId);

        Map<String, Object> variables = new HashMap<>();
        variables.put(VAR_BIZ_TYPE, bizType);
        variables.put(VAR_BIZ_ID, String.valueOf(bizId));
        variables.put(VAR_DOC_NO, docNo);
        ProcessInstance instance = runtimeService.startProcessInstanceByKeyAndTenantId(
                key, bizType + ":" + bizId, variables, String.valueOf(tenantId));

        Long submitterId = currentUserId();
        SysApprovalLink link = new SysApprovalLink();
        link.setBizType(bizType);
        link.setBizId(bizId);
        link.setDocNo(docNo);
        link.setProcessInstanceId(instance.getProcessInstanceId());
        link.setDefinitionKey(key);
        link.setRuleId(rule.getId());
        link.setRuleName(rule.getName());
        link.setTotalSteps(steps.size());
        link.setCurrentStep(1);
        link.setAmount(amount == null ? BigDecimal.ZERO : amount);
        link.setSource(source);
        link.setSubmitterId(submitterId);
        link.setSubmitterName(submitterId == null ? "系统" : userPort.displayName(submitterId));
        link.setStatus(SysApprovalLink.RUNNING);
        try {
            linkMapper.insert(link);
        } catch (DuplicateKeyException e) {
            // uk_sys_approval_link_running：一单只能有一个在途流程
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "该单据已在审批中，不能重复提交");
        }
        return true;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void approve(String bizType, Long bizId, String comment) {
        assertAuditPermission(bizType);
        SysApprovalLink link = requireRunning(bizType, bizId);
        Long userId = requireCurrentUser();
        assertNotSubmitter(link, userId);
        Task task = currentTask(link);
        assertCandidate(task, userId);

        claim(task.getId(), userId);
        if (StringUtils.hasText(comment)) {
            taskService.addComment(task.getId(), link.getProcessInstanceId(), comment.trim());
        }
        taskService.complete(task.getId());

        if (finished(link.getProcessInstanceId())) {
            // 最后一步：业务落地与审批同事务，落地失败整体回滚，任务留在待办（C12）
            callbackRegistry.require(bizType).onApproved(bizType, bizId);
            closeLink(link, SysApprovalLink.APPROVED, link.getTotalSteps());
        } else {
            closeLink(link, null, Math.min(link.getTotalSteps(), currentStepOf(link) + 1));
        }
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void reject(String bizType, Long bizId, String comment) {
        if (!StringUtils.hasText(comment)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "驳回必须填写意见");
        }
        assertAuditPermission(bizType);
        SysApprovalLink link = requireRunning(bizType, bizId);
        Long userId = requireCurrentUser();
        assertNotSubmitter(link, userId);
        Task task = currentTask(link);
        assertCandidate(task, userId);

        claim(task.getId(), userId);
        // 意见落在 ACT_HI_COMMENT：驳回后实例被删除，但仍要能回答"为什么被驳回"
        taskService.addComment(task.getId(), link.getProcessInstanceId(), REJECT_PREFIX + comment.trim());
        runtimeService.deleteProcessInstance(link.getProcessInstanceId(), REJECT_PREFIX + comment.trim());
        callbackRegistry.require(bizType).onRejected(bizType, bizId, comment.trim());
        closeLink(link, SysApprovalLink.REJECTED, stepNoOf(task.getTaskDefinitionKey()));
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void cancel(String bizType, Long bizId, String reason) {
        SysApprovalLink link = findRunning(bizType, bizId);
        if (link == null) {
            return;
        }
        String text = StringUtils.hasText(reason) ? reason.trim() : "单据已作废";
        runtimeService.deleteProcessInstance(link.getProcessInstanceId(), text);
        linkMapper.update(null, new LambdaUpdateWrapper<SysApprovalLink>()
                .eq(SysApprovalLink::getId, link.getId())
                .set(SysApprovalLink::getStatus, SysApprovalLink.CANCELLED)
                .set(SysApprovalLink::getEndTime, LocalDateTime.now())
                .set(SysApprovalLink::getUpdatedTime, LocalDateTime.now()));
    }

    // ================= 读 =================

    @Override
    public SysApprovalLink findRunning(String bizType, Long bizId) {
        return linkMapper.selectOne(new LambdaQueryWrapper<SysApprovalLink>()
                .eq(SysApprovalLink::getBizType, bizType)
                .eq(SysApprovalLink::getBizId, bizId)
                .eq(SysApprovalLink::getStatus, SysApprovalLink.RUNNING)
                .last("LIMIT 1"));
    }

    @Override
    public Map<Long, SysApprovalLink> runningLinks(String bizType, Collection<Long> bizIds) {
        if (bizIds == null || bizIds.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<Long, SysApprovalLink> result = new HashMap<>();
        for (SysApprovalLink link : linkMapper.selectList(new LambdaQueryWrapper<SysApprovalLink>()
                .eq(SysApprovalLink::getBizType, bizType)
                .in(SysApprovalLink::getBizId, bizIds)
                .eq(SysApprovalLink::getStatus, SysApprovalLink.RUNNING))) {
            result.put(link.getBizId(), link);
        }
        return result;
    }

    @Override
    public List<TodoTaskView> myTodo(int limit) {
        Long userId = currentUserId();
        if (userId == null) {
            return Collections.emptyList();
        }
        List<String> roleCodes = rolePort.rolesOfUser(userId).stream().map(RoleRef::code).toList();
        if (roleCodes.isEmpty()) {
            return Collections.emptyList();
        }
        List<Task> tasks = taskService.createTaskQuery()
                .taskCandidateGroupIn(roleCodes)
                .taskTenantId(String.valueOf(tenantId()))
                .taskUnassigned()
                .orderByTaskCreateTime().desc()
                .listPage(0, Math.max(1, limit));
        if (tasks.isEmpty()) {
            return Collections.emptyList();
        }

        // 不做 ACT_RU_TASK JOIN sys_approval_link：两张表都有 tenant_id，join 会歧义（AGENTS.md）
        List<String> pids = tasks.stream().map(Task::getProcessInstanceId).distinct().toList();
        Map<String, SysApprovalLink> linkMap = linkMapper.selectList(new LambdaQueryWrapper<SysApprovalLink>()
                        .in(SysApprovalLink::getProcessInstanceId, pids))
                .stream().collect(Collectors.toMap(SysApprovalLink::getProcessInstanceId, l -> l, (a, b) -> a));

        Map<Long, Map<Integer, String>> stepNames = stepNamesByRule(
                linkMap.values().stream().map(SysApprovalLink::getRuleId).filter(Objects::nonNull).distinct().toList());

        List<TodoTaskView> todo = new ArrayList<>();
        for (Task task : tasks) {
            SysApprovalLink link = linkMap.get(task.getProcessInstanceId());
            if (link == null) {
                continue;
            }
            // 自己提交的单不进自己的待办：点进去也审不了（C7 禁止自审）
            if (userId.equals(link.getSubmitterId())) {
                continue;
            }
            // 没有该类单据的审批权限就别列出来：列出来点进去也是 403（C5 双条件）
            if (!hasAuditPermission(link.getBizType())) {
                continue;
            }
            int stepNo = stepNoOf(task.getTaskDefinitionKey());
            TodoTaskView view = new TodoTaskView();
            view.setTaskId(task.getId());
            view.setBizType(link.getBizType());
            view.setBizTypeName(ApprovalSupport.bizTypeName(link.getBizType()));
            view.setBizId(link.getBizId());
            view.setDocNo(link.getDocNo());
            view.setRuleName(link.getRuleName());
            view.setCurrentStep(stepNo);
            view.setTotalSteps(link.getTotalSteps());
            view.setStepName(stepNames.getOrDefault(link.getRuleId(), Map.of())
                    .getOrDefault(stepNo, task.getName()));
            view.setAmount(link.getAmount());
            view.setSubmitterName(link.getSubmitterName());
            view.setSubmitTime(toLocal(task.getCreateTime()));
            todo.add(view);
        }
        return todo;
    }

    @Override
    public ApprovalStateView state(String bizType, Long bizId) {
        ApprovalStateView view = new ApprovalStateView();
        SysApprovalLink link = linkMapper.selectOne(new LambdaQueryWrapper<SysApprovalLink>()
                .eq(SysApprovalLink::getBizType, bizType)
                .eq(SysApprovalLink::getBizId, bizId)
                .orderByDesc(SysApprovalLink::getId)
                .last("LIMIT 1"));
        if (link == null) {
            view.setRunning(false);
            view.setRecords(Collections.emptyList());
            return view;
        }
        view.setRunning(SysApprovalLink.RUNNING.equals(link.getStatus()));
        view.setStatus(link.getStatus());
        view.setRuleName(link.getRuleName());
        view.setTotalSteps(link.getTotalSteps());
        view.setAmount(link.getAmount());
        view.setSubmitterName(link.getSubmitterName());

        String pid = link.getProcessInstanceId();
        Map<Integer, String> nameByStep = stepNamesByRule(
                link.getRuleId() == null ? List.of() : List.of(link.getRuleId()))
                .getOrDefault(link.getRuleId(), Map.of());

        List<HistoricTaskInstance> finishedTasks = historyService.createHistoricTaskInstanceQuery()
                .processInstanceId(pid).finished()
                .orderByHistoricTaskInstanceEndTime().asc()
                .list();
        Set<Long> operators = finishedTasks.stream()
                .map(t -> parseLong(t.getAssignee()))
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<Long, String> operatorNames = userPort.displayNames(operators);

        List<ApprovalRecordView> records = new ArrayList<>();
        for (int i = 0; i < finishedTasks.size(); i++) {
            HistoricTaskInstance task = finishedTasks.get(i);
            int stepNo = stepNoOf(task.getTaskDefinitionKey());
            ApprovalRecordView record = new ApprovalRecordView();
            record.setStepNo(stepNo);
            record.setStepName(nameByStep.getOrDefault(stepNo, task.getName()));
            record.setOperatorName(operatorNames.get(parseLong(task.getAssignee())));
            record.setTime(toLocal(task.getEndTime()));
            // 驳回只可能是最后一个已完成任务（实例被删了，不会再有下一步）
            boolean rejected = SysApprovalLink.REJECTED.equals(link.getStatus())
                    && i == finishedTasks.size() - 1;
            record.setAction(rejected ? ApprovalRecordView.ACTION_REJECTED : ApprovalRecordView.ACTION_APPROVED);
            record.setComment(lastComment(task.getId()));
            records.add(record);
        }

        Task pending = currentTaskOrNull(link.getProcessInstanceId());
        if (pending != null) {
            int stepNo = stepNoOf(pending.getTaskDefinitionKey());
            ApprovalRecordView record = new ApprovalRecordView();
            record.setStepNo(stepNo);
            record.setStepName(nameByStep.getOrDefault(stepNo, pending.getName()));
            record.setAction(ApprovalRecordView.ACTION_PENDING);
            record.setTime(toLocal(pending.getCreateTime()));
            records.add(record);
            view.setCurrentStep(stepNo);
        } else {
            view.setCurrentStep(link.getCurrentStep());
        }

        if (SysApprovalLink.REJECTED.equals(link.getStatus()) || SysApprovalLink.CANCELLED.equals(link.getStatus())) {
            String reason = deleteReason(pid);
            if (SysApprovalLink.REJECTED.equals(link.getStatus())) {
                view.setRejectReason(reason == null ? null : reason.replace(REJECT_PREFIX, ""));
                if (!records.isEmpty()) {
                    records.get(records.size() - 1).setComment(
                            records.get(records.size() - 1).getComment() != null
                                    ? records.get(records.size() - 1).getComment()
                                    : view.getRejectReason());
                }
            } else {
                ApprovalRecordView record = new ApprovalRecordView();
                record.setStepNo(link.getCurrentStep());
                record.setAction(ApprovalRecordView.ACTION_CANCELLED);
                record.setComment(reason);
                record.setTime(link.getEndTime());
                records.add(record);
            }
        }
        view.setRecords(records);
        return view;
    }

    // ================= 内部 =================

    /** 按租户部署流程定义；已存在同 key 的部署直接复用（幂等，C18） */
    private void ensureDeployed(String key, String name, List<String> stepNames,
                                List<String> roleCodes, Long tenantId) {
        String tid = String.valueOf(tenantId);
        ProcessDefinition existing = repositoryService.createProcessDefinitionQuery()
                .processDefinitionKey(key)
                .processDefinitionTenantId(tid)
                .latestVersion()
                .singleResult();
        if (existing != null) {
            return;
        }
        String xml = BpmnBuilder.build(key, name, stepNames, roleCodes);
        repositoryService.createDeployment()
                .tenantId(tid)
                .name(name)
                .addString(key + ".bpmn20.xml", xml)
                .deploy();
        log.info("部署审批流程定义 {}（租户 {}，{} 级）", key, tid, stepNames.size());
    }

    private SysApprovalLink requireRunning(String bizType, Long bizId) {
        SysApprovalLink link = findRunning(bizType, bizId);
        if (link == null) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "该单据没有进行中的审批");
        }
        return link;
    }

    private Task currentTask(SysApprovalLink link) {
        Task task = currentTaskOrNull(link.getProcessInstanceId());
        if (task == null) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "该单据的审批已结束，请刷新");
        }
        return task;
    }

    private Task currentTaskOrNull(String processInstanceId) {
        List<Task> tasks = taskService.createTaskQuery().processInstanceId(processInstanceId).list();
        if (tasks.isEmpty()) {
            return null;
        }
        if (tasks.size() > 1) {
            // 线性链不该出现并行任务；真出现了先报错，别随机挑一个把人往错的方向推
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "审批链出现并行任务，请联系管理员");
        }
        return tasks.get(0);
    }

    /** 候选组 ∩ 我的角色：没有交集说明这一步轮不到我，或我根本没有审批权限 */
    private void assertCandidate(Task task, Long userId) {
        if (StringUtils.hasText(task.getAssignee()) && !task.getAssignee().equals(String.valueOf(userId))) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "该任务已被其他审批人处理");
        }
        List<String> myRoles = rolePort.rolesOfUser(userId).stream().map(RoleRef::code).toList();
        if (myRoles.isEmpty()) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权限审批该单据");
        }
        boolean candidate = taskService.getIdentityLinksForTask(task.getId()).stream()
                .anyMatch(link -> CANDIDATE.equals(link.getType()) && myRoles.contains(link.getGroupId()));
        if (!candidate) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "该步骤不属于你的角色，无权审批");
        }
    }

    /**
     * 审批人双条件之一：必须持有该类单据的审批权限（另一半是"属于当前步骤的角色"，见 {@link #assertCandidate}）。
     * 只靠角色太粗——同一角色里可能有人只该看不该审。
     */
    private void assertAuditPermission(String bizType) {
        if (!hasAuditPermission(bizType)) {
            throw new BusinessException(ErrorCode.FORBIDDEN,
                    "无权审批该类单据（缺少 " + ApprovalSupport.auditPermission(bizType) + " 权限）");
        }
    }

    private boolean hasAuditPermission(String bizType) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null) {
            return false;
        }
        String required = ApprovalSupport.auditPermission(bizType);
        return authentication.getAuthorities().stream()
                .anyMatch(authority -> required.equals(authority.getAuthority()));
    }

    /** 禁止自审：自己提交的单自己批，等于没有审批（C7） */
    private void assertNotSubmitter(SysApprovalLink link, Long userId) {
        if (userId != null && userId.equals(link.getSubmitterId())) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "不能审批自己提交的单据");
        }
    }

    private void claim(String taskId, Long userId) {
        try {
            taskService.claim(taskId, String.valueOf(userId));
        } catch (RuntimeException e) {
            // 或签并发：另一人先 claim 了，靠 Flowable 的 REV_ 乐观锁兜住（设计文档 C6）
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "该任务已被其他审批人处理");
        }
    }

    private boolean finished(String processInstanceId) {
        return runtimeService.createProcessInstanceQuery().processInstanceId(processInstanceId).count() == 0;
    }

    /**
     * 收尾写 link。
     *
     * @param status     非 null 时同时改状态与结束时间
     * @param currentStep 非 null 时更新当前步号
     */
    private void closeLink(SysApprovalLink link, String status, Integer currentStep) {
        LambdaUpdateWrapper<SysApprovalLink> update = new LambdaUpdateWrapper<SysApprovalLink>()
                .eq(SysApprovalLink::getId, link.getId())
                .set(SysApprovalLink::getUpdatedTime, LocalDateTime.now());
        if (status != null) {
            update.set(SysApprovalLink::getStatus, status)
                    .set(SysApprovalLink::getEndTime, LocalDateTime.now());
        }
        if (currentStep != null) {
            update.set(SysApprovalLink::getCurrentStep, currentStep);
        }
        linkMapper.update(null, update);
    }

    private int currentStepOf(SysApprovalLink link) {
        return link.getCurrentStep() == null ? 1 : link.getCurrentStep();
    }

    /** ruleId → (stepNo → stepName)，待办列表一次批量取，不做 N+1 */
    private Map<Long, Map<Integer, String>> stepNamesByRule(List<Long> ruleIds) {
        if (ruleIds == null || ruleIds.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<Long, Map<Integer, String>> result = new HashMap<>();
        for (SysApprovalStep step : stepMapper.selectList(new LambdaQueryWrapper<SysApprovalStep>()
                .in(SysApprovalStep::getRuleId, ruleIds.stream().distinct().toList()))) {
            result.computeIfAbsent(step.getRuleId(), k -> new HashMap<>())
                    .put(step.getStepNo(), step.getStepName());
        }
        return result;
    }

    private String lastComment(String taskId) {
        List<Comment> comments = taskService.getTaskComments(taskId);
        return comments.isEmpty() ? null : comments.get(comments.size() - 1).getFullMessage();
    }

    private String deleteReason(String processInstanceId) {
        HistoricProcessInstance instance = historyService.createHistoricProcessInstanceQuery()
                .processInstanceId(processInstanceId).singleResult();
        return instance == null ? null : instance.getDeleteReason();
    }

    /** 任务定义 key 是 t1/t2/…（见 BpmnBuilder），解析成步号；解析不出来按 1 */
    private int stepNoOf(String taskDefinitionKey) {
        if (taskDefinitionKey == null || taskDefinitionKey.length() < 2) {
            return 1;
        }
        try {
            return Integer.parseInt(taskDefinitionKey.substring(1));
        } catch (NumberFormatException e) {
            return 1;
        }
    }

    private Long parseLong(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private LocalDateTime toLocal(Date date) {
        return date == null ? null : LocalDateTime.ofInstant(date.toInstant(), ZoneId.systemDefault());
    }

    private Long tenantId() {
        Long tid = TenantContext.getTenantId();
        return tid == null ? 0L : tid;
    }

    private Long currentUserId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !(authentication.getPrincipal() instanceof Long userId)) {
            return null;
        }
        return userId;
    }

    private Long requireCurrentUser() {
        Long userId = currentUserId();
        if (userId == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "未登录或登录已过期");
        }
        return userId;
    }
}
