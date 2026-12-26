package com.yichen;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.base.controller.BaseCustomerController;
import com.yichen.base.dto.CustomerBatchUpdateRequest;
import com.yichen.base.dto.CustomerBatchUpdateResult;
import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.base.service.CustomerBatchUpdateService;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.framework.config.TenantContext;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * M94 客户档案批量变更（见 docs/customer-batch-update-design.md）。
 *
 * <p>被锁死的口径：
 * <ul>
 *   <li>① 一次只改一个字段，白名单 5 个，未知字段直接拒；</li>
 *   <li>② 空值一律拒（单条语义里的 null = 不改，批量里会静默成功）；</li>
 *   <li>③ 值已经等于目标的行<b>不写库</b>：updated_time 不能抖（否则开放平台增量同步白拉）；</li>
 *   <li>④ 选中 id 里有不存在/他租户的 → 整单失败，一行都不改；</li>
 *   <li>⑤ creditLimit 用 compareTo 比较，否则 1000.0000 与 1000 永远算「变了」；</li>
 *   <li>⑥ 上限 200 行；审计由 OperLogAspect 自动落 sys_oper_log；权限码单独一个。</li>
 * </ul>
 */
@AutoConfigureMockMvc
class CustomerBatchUpdateTest extends PostgresIntegrationTest {

    private static final Long C1 = 894101L;
    private static final Long C2 = 894102L;
    private static final Long C3 = 894103L;

    /** 造数据时写死的 updated_time：任何「没被写过」的断言都拿它比 */
    private static final LocalDateTime FIXED_TIME = LocalDateTime.of(2026, 1, 1, 0, 0, 0);

    private Long salesmanId;

    @Autowired private CustomerBatchUpdateService service;
    @Autowired private BaseCustomerController controller;
    @Autowired private BaseCustomerMapper customerMapper;
    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        as("base:customer", "base:customer:batch-update");
        // 坑 28：测试库每次重建，admin 的 id 不同，必须现查
        salesmanId = jdbc.queryForObject("SELECT id FROM sys_user WHERE username = 'admin'", Long.class);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        TenantContext.clear();
    }

    // ---------------- T1 批量改业务员 ----------------

    @Test
    @DisplayName("T1 三个客户批量改归属业务员：updated=3，库里全等于目标值")
    void batchUpdateSalesman() {
        customer(C1, "M94-1");
        customer(C2, "M94-2");
        customer(C3, "M94-3");

        CustomerBatchUpdateResult r = service.execute(
                new CustomerBatchUpdateRequest(List.of(C1, C2, C3), "salesmanId", String.valueOf(salesmanId)));

        assertEquals(3, r.requested());
        assertEquals(3, r.updated());
        assertEquals(0, r.unchanged());
        assertEquals(3, count("SELECT count(*) FROM base_customer WHERE id IN (%d,%d,%d) AND salesman_id = %d"
                .formatted(C1, C2, C3, salesmanId)));
    }

    // ---------------- T2 账期边界 ----------------

    @Test
    @DisplayName("T2 账期 0 与 365 都成功；366 报 10001")
    void creditDaysBoundary() {
        customer(C1, "M94-1");
        customer(C2, "M94-2");

        assertEquals(2, service.execute(
                new CustomerBatchUpdateRequest(List.of(C1, C2), "creditDays", "0")).updated());
        assertEquals(2, service.execute(
                new CustomerBatchUpdateRequest(List.of(C1, C2), "creditDays", "365")).updated());

        BusinessException e = assertThrows(BusinessException.class, () -> service.execute(
                new CustomerBatchUpdateRequest(List.of(C1, C2), "creditDays", "366")));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("0~365"), e.getMessage());
        assertEquals(365, customerMapper.selectById(C1).getCreditDays(), "拒掉时库里还是 365");
    }

    // ---------------- T3 额度 ----------------

    @Test
    @DisplayName("T3 额度：正常值成功；负数与超过 4 位小数报 10001")
    void creditLimitValidation() {
        customer(C1, "M94-1");

        assertEquals(1, service.execute(
                new CustomerBatchUpdateRequest(List.of(C1), "creditLimit", "1234.5678")).updated());
        assertEquals(0, new BigDecimal("1234.5678")
                .compareTo(customerMapper.selectById(C1).getCreditLimit()));

        BusinessException negative = assertThrows(BusinessException.class, () -> service.execute(
                new CustomerBatchUpdateRequest(List.of(C1), "creditLimit", "-1")));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), negative.getCode());

        BusinessException scale = assertThrows(BusinessException.class, () -> service.execute(
                new CustomerBatchUpdateRequest(List.of(C1), "creditLimit", "1.23456")));
        assertTrue(scale.getMessage().contains("4 位小数"), scale.getMessage());
    }

    // ---------------- T4 超额动作 ----------------

    @Test
    @DisplayName("T4 超额动作只认 WARN/BLOCK；小写 warn 归一化为 WARN 后可写")
    void creditCheckValidation() {
        customer(C1, "M94-1");

        BusinessException e = assertThrows(BusinessException.class, () -> service.execute(
                new CustomerBatchUpdateRequest(List.of(C1), "creditCheck", "ALLOW")));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());

        assertEquals(1, service.execute(
                new CustomerBatchUpdateRequest(List.of(C1), "creditCheck", "warn")).updated());
        assertEquals("WARN", customerMapper.selectById(C1).getCreditCheck());
    }

    // ---------------- T5 逾期阈值 ----------------

    @Test
    @DisplayName("T5 逾期阈值 366 报 10001；0 表示不启用，能写")
    void creditOverdueDaysValidation() {
        // 起始 7 天，改 0 才是「真的变了」（起始就是 0 的话 unchanged 会吞掉这次断言）
        customer(C1, "M94-1", null, "0", "BLOCK", 7, 30);

        assertEquals(1, service.execute(
                new CustomerBatchUpdateRequest(List.of(C1), "creditOverdueDays", "0")).updated());
        assertEquals(0, customerMapper.selectById(C1).getCreditOverdueDays());

        BusinessException e = assertThrows(BusinessException.class, () -> service.execute(
                new CustomerBatchUpdateRequest(List.of(C1), "creditOverdueDays", "366")));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
    }

    // ---------------- T6 不存在的 id ----------------

    @Test
    @DisplayName("T6 混一个不存在的 id：10004 整单失败，其余行一个字都不改（口径④）")
    void missingIdRejectsWholeBatch() {
        customer(C1, "M94-1");
        customer(C2, "M94-2");

        BusinessException e = assertThrows(BusinessException.class, () -> service.execute(
                new CustomerBatchUpdateRequest(List.of(C1, C2, 894199L), "creditDays", "45")));
        assertEquals(ErrorCode.NOT_FOUND.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("894199"), e.getMessage());

        assertEquals(FIXED_TIME, updatedTimeOf(C1), "校验失败时不许写库");
        assertEquals(FIXED_TIME, updatedTimeOf(C2));
        assertEquals(30, customerMapper.selectById(C1).getCreditDays());
    }

    // ---------------- T7 全部 unchanged（核心） ----------------

    @Test
    @DisplayName("T7 全部行的值已等于目标：updated=0、unchanged=N、updated_time 不变（口径③）")
    void allUnchangedSkipsWrite() {
        customer(C1, "M94-1", salesmanId);
        customer(C2, "M94-2", salesmanId);
        customer(C3, "M94-3", salesmanId);

        CustomerBatchUpdateResult r = service.execute(
                new CustomerBatchUpdateRequest(List.of(C1, C2, C3), "salesmanId", String.valueOf(salesmanId)));

        assertEquals(3, r.requested());
        assertEquals(0, r.updated());
        assertEquals(3, r.unchanged());
        assertEquals(FIXED_TIME, updatedTimeOf(C1), "值没变就不许碰 updated_time");
        assertEquals(FIXED_TIME, updatedTimeOf(C2));
        assertEquals(FIXED_TIME, updatedTimeOf(C3));
    }

    // ---------------- T8 部分 unchanged ----------------

    @Test
    @DisplayName("T8 部分行值已相同：updated 只算真改的，未改的行 updated_time 不动（口径③⑤）")
    void partiallyUnchanged() {
        customer(C1, "M94-1", salesmanId);
        customer(C2, "M94-2", null);

        CustomerBatchUpdateResult r = service.execute(
                new CustomerBatchUpdateRequest(List.of(C1, C2), "salesmanId", String.valueOf(salesmanId)));

        assertEquals(2, r.requested());
        assertEquals(1, r.updated());
        assertEquals(1, r.unchanged());
        assertEquals(FIXED_TIME, updatedTimeOf(C1), "本来就是目标值，不许写");
        assertNotEquals(FIXED_TIME, updatedTimeOf(C2), "真改了的那行必须刷 updated_time");
        assertEquals(salesmanId, customerMapper.selectById(C2).getSalesmanId());
    }

    @Test
    @DisplayName("T8b 额度 1000.0000 与目标 1000 视为同值、不写库（compareTo 口径）")
    void creditLimitCompareToNotEquals() {
        customer(C1, "M94-1", null, "1000", "BLOCK", 0, 30);

        CustomerBatchUpdateResult r = service.execute(
                new CustomerBatchUpdateRequest(List.of(C1), "creditLimit", "1000"));

        assertEquals(0, r.updated(), "同值不许写库");
        assertEquals(1, r.unchanged());
        assertEquals(FIXED_TIME, updatedTimeOf(C1));
    }

    // ---------------- T9 上限 ----------------

    @Test
    @DisplayName("T9 201 个 id 报 10001（上限 200）")
    void overLimitRejected() {
        List<Long> ids = new ArrayList<>();
        for (long i = 0; i < 201; i++) {
            ids.add(895000L + i);
        }
        BusinessException e = assertThrows(BusinessException.class, () -> service.execute(
                new CustomerBatchUpdateRequest(ids, "creditDays", "45")));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("200"), e.getMessage());
    }

    // ---------------- T10 参数面 ----------------

    @Test
    @DisplayName("T10 空 ids / 空 field / 未知 field / 空 value 都报 10001（口径①②）")
    void invalidParameters() {
        customer(C1, "M94-1");

        assertEquals(ErrorCode.PARAM_ERROR.getCode(), assertThrows(BusinessException.class,
                () -> service.execute(new CustomerBatchUpdateRequest(List.of(), "creditDays", "45"))).getCode());

        assertEquals(ErrorCode.PARAM_ERROR.getCode(), assertThrows(BusinessException.class,
                () -> service.execute(new CustomerBatchUpdateRequest(List.of(C1), " ", "45"))).getCode());

        BusinessException unknown = assertThrows(BusinessException.class,
                () -> service.execute(new CustomerBatchUpdateRequest(List.of(C1), "status", "DISABLED")));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), unknown.getCode());
        assertTrue(unknown.getMessage().contains("不支持批量修改"), unknown.getMessage());

        BusinessException blank = assertThrows(BusinessException.class,
                () -> service.execute(new CustomerBatchUpdateRequest(List.of(C1), "creditDays", "")));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), blank.getCode());
        assertEquals(30, customerMapper.selectById(C1).getCreditDays(), "一条都不许写");
    }

    // ---------------- T11 业务员不存在 ----------------

    @Test
    @DisplayName("T11 业务员不存在报 10001（复用 CustomerService.validateSalesman）")
    void unknownSalesmanRejected() {
        customer(C1, "M94-1");

        BusinessException e = assertThrows(BusinessException.class, () -> service.execute(
                new CustomerBatchUpdateRequest(List.of(C1), "salesmanId", "999999999999")));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("业务员不存在"), e.getMessage());
    }

    // ---------------- T12 他租户 ----------------

    @Test
    @DisplayName("T12 他租户的客户 id 视为不存在：10004（租户拦截器）")
    void otherTenantInvisible() {
        customer(C1, "M94-1");
        jdbc.update("INSERT INTO base_customer (id, tenant_id, code, name, status, credit_limit, "
                        + "credit_check, credit_days, credit_overdue_days, version, deleted) "
                        + "VALUES (?, 2, 'M94-T2', '他租户客户', 'ENABLED', 0, 'BLOCK', 30, 0, 0, FALSE)",
                C3);

        BusinessException e = assertThrows(BusinessException.class, () -> service.execute(
                new CustomerBatchUpdateRequest(List.of(C1, C3), "creditDays", "45")));
        assertEquals(ErrorCode.NOT_FOUND.getCode(), e.getCode());
    }

    // ---------------- T13 审计 ----------------

    @Test
    @DisplayName("T13 走 Controller 提交后 sys_oper_log 自动落一条，params 含 field 与 value（口径⑥）")
    void operLogRecorded() throws Exception {
        customer(C1, "M94-1");
        String token = login();

        mockMvc.perform(post("/api/v1/base/customers/batch-update")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ids\":[%d],\"field\":\"creditDays\",\"value\":\"45\"}".formatted(C1)))
                .andExpect(status().isOk());

        List<Map<String, Object>> logs = jdbc.queryForList(
                "SELECT * FROM sys_oper_log WHERE uri = '/api/v1/base/customers/batch-update' ORDER BY id DESC");
        assertEquals(1, logs.size(), "批量变更必须留痕");
        Map<String, Object> log = logs.get(0);
        assertEquals("base", log.get("MODULE"));
        assertEquals(Boolean.TRUE, log.get("SUCCESS"));
        String params = (String) log.get("REQUEST_PARAMS");
        assertTrue(params.contains("creditDays"), params);
        // 请求走完 Filter 链后测试线程的 TenantContext 已被改写，这里用 jdbc 查（不经过租户拦截器）
        assertEquals(45, jdbc.queryForObject("SELECT credit_days FROM base_customer WHERE id = ?",
                Integer.class, C1));
    }

    // ---------------- T14 权限 ----------------

    @Test
    @DisplayName("T14 只有 base:customer 权限时调批量变更被拒（权限码单独一个，口径⑥）")
    void requiresDedicatedPermission() {
        customer(C1, "M94-1");
        as("base:customer");

        assertThrows(AccessDeniedException.class, () -> controller.batchUpdate(
                new CustomerBatchUpdateRequest(List.of(C1), "creditDays", "45")));
        assertEquals(30, customerMapper.selectById(C1).getCreditDays(), "被拒时一行都不许写");
    }

    // ---------------- helpers ----------------

    private void customer(Long id, String code) {
        customer(id, code, null);
    }

    private void customer(Long id, String code, Long salesman) {
        customer(id, code, salesman, "0", "BLOCK", 0, 30);
    }

    private void customer(Long id, String code, Long salesman, String limit, String check,
                          int overdueDays, int creditDays) {
        BaseCustomer c = new BaseCustomer();
        c.setId(id);
        c.setCode(code);
        c.setName("批量变更客户" + id);
        c.setStatus("ENABLED");
        c.setDeleted(false);
        c.setSalesmanId(salesman);
        c.setCreditLimit(new BigDecimal(limit));
        c.setCreditCheck(check);
        c.setCreditOverdueDays(overdueDays);
        c.setCreditDays(creditDays);
        // insertFill 只在 null 时补，显式给值就能锁住「没被写过」的断言
        c.setUpdatedTime(FIXED_TIME);
        customerMapper.insert(c);
    }

    private LocalDateTime updatedTimeOf(Long id) {
        return jdbc.queryForObject("SELECT updated_time FROM base_customer WHERE id = ?",
                LocalDateTime.class, id);
    }

    private int count(String sql) {
        Integer n = jdbc.queryForObject(sql, Integer.class);
        return n == null ? 0 : n;
    }

    private void as(String... authorities) {
        List<SimpleGrantedAuthority> grants = new ArrayList<>();
        for (String a : authorities) {
            grants.add(new SimpleGrantedAuthority(a));
        }
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(1L, null, grants));
    }

    private String login() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"admin123\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .get("data").get("token").asText();
    }
}
