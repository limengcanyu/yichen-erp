package com.yichen.workflow;

import com.yichen.common.BusinessException;
import com.yichen.common.spi.ApprovalBizType;
import com.yichen.common.spi.ApprovalCallback;
import com.yichen.framework.config.TenantContext;
import com.yichen.support.PostgresIntegrationTest;
import com.yichen.workflow.dto.ApprovalRecordView;
import com.yichen.workflow.dto.ApprovalRuleRequest;
import com.yichen.workflow.dto.ApprovalStateView;
import com.yichen.workflow.dto.TodoTaskView;
import com.yichen.workflow.entity.SysApprovalLink;
import com.yichen.workflow.service.ApprovalEngine;
import com.yichen.workflow.service.ApprovalRuleService;
import org.flowable.engine.HistoryService;
import org.flowable.engine.RepositoryService;
import org.flowable.engine.RuntimeService;
import org.flowable.engine.history.HistoricProcessInstance;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 审批引擎集成测试（M30）：真实 PostgreSQL 18 + 真 Flowable 引擎。
 *
 * <p>业务侧落地用 {@link RecordingCallback} 记录调用——这里只证明「引擎自己是对的」：规则匹配、
 * 按租户部署、起流程、待办、推进、驳回、作废。单据状态真的跟着变，由步骤 4 接入 9 类单据后的
 * 各自测试覆盖（届时把这里的假回调换成真实回调即可）。</p>
 *
 * <p>两处刻意的写法：</p>
 * <ul>
 *   <li>不用 {@code @MockBean}：Mockito inline mock 在本机 Java 25 上无法改造
 *       {@code ApprovalCallbackRegistry}，会让整个 Spring 上下文加载失败。</li>
 *   <li>不断言 Flowable 表的行数：{@code act_} 前缀的表刻意不清（见基类注释），
 *       每个用例只能靠唯一的 bizId 隔离。</li>
 * </ul>
 */
@DisplayName("M30 审批引擎")
class ApprovalEngineTest extends PostgresIntegrationTest {

    private static final Long TENANT_ID = 1L;
    /** 提交人：WAREHOUSE 角色 */
    private static final Long SUBMITTER = 900001L;
    /** 第二个仓库角色，用来审别人提交的单（或签） */
    private static final Long WAREHOUSE_PEER = 900002L;
    /** 自建的测试角色 id：Testcontainers 库里只有 V2 种子建的 ADMIN，仓库角色要自己造 */
    private static final Long WAREHOUSE_ROLE_ID = 9000101L;
    private static final String WAREHOUSE_ROLE_CODE = "TEST_WAREHOUSE";

    /**
     * 引擎测试用专属单据类型：8 类真实单据在步骤 4 接入后各自有真实回调，
     * 这里再注册一个同名假回调会触发「重复注册」启动失败。所以造一个只存在于测试里的类型。
     */
    private static final String BIZ = "TEST_APPROVAL";
    private static final String AUDIT_PERMISSION = "unmapped:" + BIZ;

    @Autowired
    private ApprovalEngine engine;
    @Autowired
    private ApprovalRuleService ruleService;
    @Autowired
    private RepositoryService repositoryService;
    @Autowired
    private RuntimeService runtimeService;
    @Autowired
    private HistoryService historyService;
    @Autowired
    private RecordingCallback callback;

    private Long adminUserId;
    private Long adminRoleId;
    private Long warehouseRoleId;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(TENANT_ID);
        SecurityContextHolder.clearContext();
        callback.reset();
        // 不能用真机上的 id：Testcontainers 是空库 + Flyway 种子，只有 ADMIN 角色和自动建的 admin 账号
        adminUserId = jdbc.queryForObject("SELECT id FROM sys_user WHERE username = 'admin'", Long.class);
        adminRoleId = jdbc.queryForObject("SELECT id FROM sys_role WHERE code = 'ADMIN' LIMIT 1", Long.class);
        warehouseRoleId = ensureRole(WAREHOUSE_ROLE_ID, WAREHOUSE_ROLE_CODE, "测试仓库角色");
        ensureUser(SUBMITTER, "appr_submitter", "提交人老王", warehouseRoleId);
        ensureUser(WAREHOUSE_PEER, "appr_peer", "同岗老李", warehouseRoleId);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        TenantContext.clear();
    }

    // ================= 规则匹配 =================

    @Test
    @DisplayName("无匹配规则：直接通过，不建 link 不起流程")
    void startWithoutRulePassesThrough() {
        assertFalse(engine.start(BIZ, 1001L, "PO20261220-001", new BigDecimal("100.00"), "MANUAL"));
        assertNull(engine.findRunning(BIZ, 1001L));
    }

    @Test
    @DisplayName("金额门槛左闭右开：49999.99 不命中、50000 命中")
    void matchUsesHalfOpenAmountRange() {
        createRule("订单≥5万", BIZ, "ALL", new BigDecimal("50000"), null, 100, adminRoleId);

        as(SUBMITTER, true);
        assertFalse(engine.start(BIZ, 1002L, "PO-A", new BigDecimal("49999.99"), "MANUAL"));
        assertTrue(engine.start(BIZ, 1003L, "PO-B", new BigDecimal("50000.00"), "MANUAL"));
    }

    @Test
    @DisplayName("来源过滤：MANUAL 规则不吃 EXTERNAL 推送单，ALL 规则都吃")
    void matchRespectsSource() {
        createRule("仅手工单", BIZ, "MANUAL", BigDecimal.ZERO, null, 100, adminRoleId);
        as(SUBMITTER, true);
        assertFalse(engine.start(BIZ, 1004L, "PO-C", new BigDecimal("10"), "EXTERNAL"));
        assertTrue(engine.start(BIZ, 1005L, "PO-D", new BigDecimal("10"), "MANUAL"));

        createRule("全部来源", BIZ, "ALL", new BigDecimal("10000"), null, 100, adminRoleId);
        assertTrue(engine.start(BIZ, 1006L, "PO-E", new BigDecimal("20000"), "EXTERNAL"));
    }

    @Test
    @DisplayName("优先级：金额重叠时取 priority 更小的规则")
    void matchPrefersLowerPriorityWhenOverlapping() {
        createRule("默认链", BIZ, "ALL", BigDecimal.ZERO, null, 100, warehouseRoleId);
        Long strict = createRule("大于 5 万加审", BIZ, "ALL", new BigDecimal("50000"), null, 10, adminRoleId);

        as(SUBMITTER, true);
        engine.start(BIZ, 1007L, "PO-F", new BigDecimal("60000"), "MANUAL");
        SysApprovalLink link = engine.findRunning(BIZ, 1007L);
        assertEquals(strict, link.getRuleId());
        assertEquals(1, link.getTotalSteps());
    }

    // ================= 起流程 =================

    @Test
    @DisplayName("起流程：link RUNNING + 流程定义按租户部署 + 实例在跑")
    void startCreatesRunningLinkAndDeploysPerTenant() {
        createRule("单步", BIZ, "ALL", BigDecimal.ZERO, null, 100, adminRoleId);
        as(SUBMITTER, true);

        assertTrue(engine.start(BIZ, 1008L, "PO20261220-008", new BigDecimal("1234.56"), "MANUAL"));

        SysApprovalLink link = engine.findRunning(BIZ, 1008L);
        assertNotNull(link);
        assertEquals(SysApprovalLink.RUNNING, link.getStatus());
        assertEquals(1, link.getCurrentStep());
        assertEquals(1, link.getTotalSteps());
        assertEquals("提交人老王", link.getSubmitterName());
        assertEquals("PO20261220-008", link.getDocNo());
        assertEquals(0, new BigDecimal("1234.56").compareTo(link.getAmount()));

        // 少了 tenantId 部署，这里会是 null，随后 startProcessInstance 报 "definition not found"（踩坑 22）
        assertNotNull(repositoryService.createProcessDefinitionQuery()
                .processDefinitionKey(link.getDefinitionKey())
                .processDefinitionTenantId(String.valueOf(TENANT_ID))
                .latestVersion().singleResult());
        assertEquals(1, runtimeService.createProcessInstanceQuery()
                .processInstanceId(link.getProcessInstanceId()).count());
    }

    @Test
    @DisplayName("一张单只能有一个在途流程：重复提交 30002")
    void duplicateStartRejected() {
        createRule("单步", BIZ, "ALL", BigDecimal.ZERO, null, 100, adminRoleId);
        as(SUBMITTER, true);
        engine.start(BIZ, 1009L, "PO-G", new BigDecimal("10"), "MANUAL");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> engine.start(BIZ, 1009L, "PO-G", new BigDecimal("10"), "MANUAL"));
        assertEquals(30002, ex.getCode());
    }

    // ================= 待办 =================

    @Test
    @DisplayName("待办箱：只给当前步骤角色的其他人，自己提交的不出现")
    void todoShowsOnlyPeersOfCurrentStep() {
        createRule("仓库审", BIZ, "ALL", BigDecimal.ZERO, null, 100, warehouseRoleId);
        as(SUBMITTER, true);
        engine.start(BIZ, 1010L, "PO-H", new BigDecimal("999"), "MANUAL");

        as(SUBMITTER, true);
        assertTrue(engine.myTodo(50).isEmpty(), "自己提交的单不该进自己的待办");

        as(WAREHOUSE_PEER, true);
        List<TodoTaskView> todo = engine.myTodo(50);
        assertEquals(1, todo.size());
        assertEquals("PO-H", todo.get(0).getDocNo());
        assertEquals("提交人老王", todo.get(0).getSubmitterName());
        assertEquals("测试仓库角色审批", todo.get(0).getStepName());
        assertEquals(0, new BigDecimal("999").compareTo(todo.get(0).getAmount()));

        as(adminUserId, true);
        assertTrue(engine.myTodo(50).isEmpty(), "角色不在候选组里就看不到");
    }

    @Test
    @DisplayName("待办箱：没有该类单据的审批权限也看不到（C5 双条件）")
    void todoHidesBizTypesWithoutAuditPermission() {
        createRule("仓库审", BIZ, "ALL", BigDecimal.ZERO, null, 100, warehouseRoleId);
        as(SUBMITTER, true);
        engine.start(BIZ, 1011L, "PO-I", new BigDecimal("999"), "MANUAL");

        as(WAREHOUSE_PEER, false); // 有角色、无 audit 权限
        assertTrue(engine.myTodo(50).isEmpty());
    }

    // ================= 审批 =================

    @Test
    @DisplayName("单步通过：link APPROVED + 回调落地一次")
    void singleStepApproveClosesFlow() {
        createRule("单步", BIZ, "ALL", BigDecimal.ZERO, null, 100, adminRoleId);
        as(SUBMITTER, true);
        engine.start(BIZ, 1012L, "PO-J", new BigDecimal("88"), "MANUAL");

        as(adminUserId, true);
        engine.approve(BIZ, 1012L, "同意");

        assertNull(engine.findRunning(BIZ, 1012L));
        assertEquals(List.of(1012L), callback.approved);
        assertTrue(callback.rejected.isEmpty());
    }

    @Test
    @DisplayName("两级链：第一步通过后停在第二步，第二步通过才回调")
    void twoStepApprovalAdvancesStepByStep() {
        createRule("两级", BIZ, "ALL", BigDecimal.ZERO, null, 100, warehouseRoleId, adminRoleId);
        as(SUBMITTER, true);
        engine.start(BIZ, 1013L, "PO-K", new BigDecimal("66"), "MANUAL");

        as(WAREHOUSE_PEER, true);
        engine.approve(BIZ, 1013L, "仓库同意");
        SysApprovalLink running = engine.findRunning(BIZ, 1013L);
        assertNotNull(running, "第一步通过后仍在途");
        assertEquals(2, running.getCurrentStep());
        assertTrue(callback.approved.isEmpty(), "中间步骤不该触发落地");

        as(adminUserId, true);
        engine.approve(BIZ, 1013L, "领导同意");
        assertNull(engine.findRunning(BIZ, 1013L));
        assertEquals(List.of(1013L), callback.approved);

        ApprovalStateView state = engine.state(BIZ, 1013L);
        assertEquals(SysApprovalLink.APPROVED, state.getStatus());
        assertEquals(2, state.getRecords().size());
        assertEquals(ApprovalRecordView.ACTION_APPROVED, state.getRecords().get(0).getAction());
        assertEquals("仓库同意", state.getRecords().get(0).getComment());
        assertEquals("同岗老李", state.getRecords().get(0).getOperatorName());
        assertEquals("领导同意", state.getRecords().get(1).getComment());
    }

    @Test
    @DisplayName("禁止自审：提交人自己点通过是 10003")
    void submitterCannotApproveOwnDocument() {
        createRule("仓库审", BIZ, "ALL", BigDecimal.ZERO, null, 100, warehouseRoleId);
        as(SUBMITTER, true);
        engine.start(BIZ, 1014L, "PO-L", new BigDecimal("1"), "MANUAL");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> engine.approve(BIZ, 1014L, null));
        assertEquals(10003, ex.getCode());
    }

    @Test
    @DisplayName("角色不在当前步骤：同公司其他人也审不了")
    void wrongRoleCannotApprove() {
        createRule("仓库审", BIZ, "ALL", BigDecimal.ZERO, null, 100, warehouseRoleId);
        as(SUBMITTER, true);
        engine.start(BIZ, 1015L, "PO-M", new BigDecimal("1"), "MANUAL");

        as(adminUserId, true);
        BusinessException ex = assertThrows(BusinessException.class,
                () -> engine.approve(BIZ, 1015L, null));
        assertEquals(10003, ex.getCode());
    }

    @Test
    @DisplayName("驳回：意见必填；驳回后 link REJECTED、历史留原因、回调收到意见")
    void rejectRequiresComment() {
        createRule("仓库审", BIZ, "ALL", BigDecimal.ZERO, null, 100, warehouseRoleId);
        as(SUBMITTER, true);
        engine.start(BIZ, 1016L, "PO-N", new BigDecimal("10"), "MANUAL");
        as(WAREHOUSE_PEER, true);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> engine.reject(BIZ, 1016L, "  "));
        assertEquals(10001, ex.getCode());

        engine.reject(BIZ, 1016L, "价格偏高，重新谈");
        assertNull(engine.findRunning(BIZ, 1016L));
        assertEquals(1, callback.rejected.size());
        assertEquals(1016L, callback.rejected.get(0)[0]);
        assertEquals("价格偏高，重新谈", callback.rejected.get(0)[1]);

        // 实例被删（C9），但历史必须留得下"为什么驳回"
        HistoricProcessInstance historic = historyService.createHistoricProcessInstanceQuery()
                .processInstanceId(linkOf(1016L))
                .singleResult();
        assertNotNull(historic);
        assertTrue(historic.getDeleteReason().contains("价格偏高"));

        ApprovalStateView state = engine.state(BIZ, 1016L);
        assertEquals(SysApprovalLink.REJECTED, state.getStatus());
        assertEquals("价格偏高，重新谈", state.getRejectReason());
        assertEquals(ApprovalRecordView.ACTION_REJECTED, state.getRecords().get(0).getAction());
    }

    @Test
    @DisplayName("作废：清掉在途实例、link CANCELLED、不回调业务侧")
    void cancelStopsFlowWithoutCallback() {
        createRule("仓库审", BIZ, "ALL", BigDecimal.ZERO, null, 100, warehouseRoleId);
        as(SUBMITTER, true);
        engine.start(BIZ, 1017L, "PO-O", new BigDecimal("10"), "MANUAL");
        String pid = linkOf(1017L);

        engine.cancel(BIZ, 1017L, "单据已作废");

        assertNull(engine.findRunning(BIZ, 1017L));
        assertEquals(0, runtimeService.createProcessInstanceQuery().processInstanceId(pid).count());
        assertTrue(callback.approved.isEmpty());
        assertTrue(callback.rejected.isEmpty());

        ApprovalStateView state = engine.state(BIZ, 1017L);
        assertEquals(SysApprovalLink.CANCELLED, state.getStatus());
        assertEquals(ApprovalRecordView.ACTION_CANCELLED,
                state.getRecords().get(state.getRecords().size() - 1).getAction());
    }

    // ================= 规则维护 =================

    @Test
    @DisplayName("同优先级区间重叠被拒、改优先级可放行（唯一索引挡不住的那条）")
    void overlapRejectedWithinSamePriority() {
        createRule("5 万起", BIZ, "MANUAL", new BigDecimal("50000"), null, 100, adminRoleId);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> createRule("8 万起", BIZ, "MANUAL", new BigDecimal("80000"), null, 100, adminRoleId));
        assertEquals(10001, ex.getCode());
        assertTrue(ex.getMessage().contains("重叠"));

        createRule("8 万起加审", BIZ, "MANUAL", new BigDecimal("80000"), null, 10, adminRoleId);
        assertEquals(2, ruleService.count());
    }

    @Test
    @DisplayName("编辑规则：上限从有值清空要真的写 null")
    void updateClearsMaxAmount() {
        Long ruleId = createRule("有上限", BIZ, "ALL", new BigDecimal("0"),
                new BigDecimal("1000"), 100, adminRoleId);
        ApprovalRuleRequest request = new ApprovalRuleRequest();
        request.setName("无上限");
        request.setBizType(BIZ);
        request.setSource("ALL");
        request.setMinAmount(BigDecimal.ZERO);
        request.setMaxAmount(null);
        request.setPriority(100);
        StepBuilder steps = new StepBuilder();
        steps.add(adminRoleId);
        request.setSteps(steps.build());

        ruleService.update(ruleId, request);

        assertNull(ruleService.detail(ruleId).getMaxAmount());
        assertEquals("无上限", ruleService.detail(ruleId).getName());
    }

    @Test
    @DisplayName("角色被删后提交时明确报错，而不是静默不起流程")
    void roleOfStepMustExist() {
        createRule("单步", BIZ, "ALL", BigDecimal.ZERO, null, 100, adminRoleId);
        // 直接改库模拟"角色被删"，绕开保存时的存在性校验
        jdbc.update("UPDATE sys_approval_step SET role_id = 987654321 WHERE deleted = FALSE");

        as(SUBMITTER, true);
        BusinessException ex = assertThrows(BusinessException.class,
                () -> engine.start(BIZ, 1018L, "PO-P", new BigDecimal("10"), "MANUAL"));
        assertEquals(10001, ex.getCode());
        assertTrue(ex.getMessage().contains("角色已被删除"));
    }

    // ================= 辅助 =================

    private Long createRule(String name, String bizType, String source, BigDecimal min, BigDecimal max,
                            int priority, Long... roleIds) {
        ApprovalRuleRequest request = new ApprovalRuleRequest();
        request.setName(name);
        request.setBizType(bizType);
        request.setSource(source);
        request.setMinAmount(min);
        request.setMaxAmount(max);
        request.setPriority(priority);
        StepBuilder steps = new StepBuilder();
        for (Long roleId : roleIds) {
            steps.add(roleId);
        }
        request.setSteps(steps.build());
        return ruleService.create(request);
    }

    private String linkOf(Long bizId) {
        return jdbc.queryForObject(
                "SELECT process_instance_id FROM sys_approval_link WHERE biz_type = ? AND biz_id = ? "
                        + "ORDER BY id DESC LIMIT 1", String.class, BIZ, bizId);
    }

    /** 以指定用户身份执行；auditPermission=false 模拟"有角色但没有审批权限" */
    private void as(Long userId, boolean auditPermission) {
        List<GrantedAuthority> authorities = new ArrayList<>();
        if (auditPermission) {
            authorities.add(new SimpleGrantedAuthority(AUDIT_PERMISSION));
        }
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId, null, authorities));
    }

    /** 角色表在基类的保留清单里，跨用例不会被清，所以幂等插入（真机上是手工建的，测试库里我们自己造） */
    private Long ensureRole(Long id, String code, String name) {
        jdbc.update("INSERT INTO sys_role (id, tenant_id, name, code, status, version, deleted, "
                        + "created_time, updated_time) "
                        + "SELECT ?, ?, ?, ?, 'ENABLED', 0, false, now(), now() "
                        + "WHERE NOT EXISTS (SELECT 1 FROM sys_role WHERE code = ?)",
                id, TENANT_ID, name, code, code);
        return jdbc.queryForObject("SELECT id FROM sys_role WHERE code = ?", Long.class, code);
    }

    /** 造第二个用户：基类每例都会删掉非 admin 用户，这里重新插 */
    private void ensureUser(Long id, String username, String realName, Long roleId) {
        jdbc.update("INSERT INTO sys_user (id, tenant_id, username, password, real_name, status, version, "
                        + "deleted, created_time, updated_time) "
                        + "SELECT ?, tenant_id, ?, password, ?, 'ENABLED', 0, false, now(), now() "
                        + "FROM sys_user WHERE username = 'admin'",
                id, username, realName);
        jdbc.update("INSERT INTO sys_user_role (id, user_id, role_id, created_time) VALUES (?, ?, ?, now()) "
                + "ON CONFLICT DO NOTHING", id + roleId, id, roleId);
    }

    /** 步骤构造小工具：ApprovalRuleRequest.Step 只有两个字段，写十几次太吵 */
    private static final class StepBuilder {
        private final List<ApprovalRuleRequest.Step> steps = new ArrayList<>();

        void add(Long roleId) {
            ApprovalRuleRequest.Step step = new ApprovalRuleRequest.Step();
            step.setRoleId(roleId);
            steps.add(step);
        }

        List<ApprovalRuleRequest.Step> build() {
            return steps;
        }
    }

    /**
     * 记录业务侧回调：一张单在引擎眼里"落地了没有"，全靠这里。
     *
     * <p>用真实现而不是 Mockito——inline mock 在本机 Java 25 上加载上下文即失败。</p>
     */
    static class RecordingCallback implements ApprovalCallback {

        final List<Long> approved = new ArrayList<>();
        final List<Object[]> rejected = new ArrayList<>();

        void reset() {
            approved.clear();
            rejected.clear();
        }

        @Override
        public String bizType() {
            return BIZ;
        }

        @Override
        public void onApproved(String bizType, Long bizId) {
            approved.add(bizId);
        }

        @Override
        public void onRejected(String bizType, Long bizId, String comment) {
            rejected.add(new Object[]{bizId, comment});
        }
    }

    @TestConfiguration
    static class CallbackConfig {
        @Bean
        RecordingCallback recordingCallback() {
            return new RecordingCallback();
        }
    }
}
