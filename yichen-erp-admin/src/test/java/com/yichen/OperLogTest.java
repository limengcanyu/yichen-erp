package com.yichen;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 操作审计日志：控制器层切面是否自动记录写操作、脱敏是否生效、查询接口是否可用。
 *
 * 断言都落在 sys_oper_log 表上（而不是日志输出），因为审计要证明"库里真的有一条"。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OperLogTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void setUp() {
        jdbcTemplate.execute("DELETE FROM sys_oper_log");
    }

    @Test
    @DisplayName("登录成功写一条审计：用户名来自请求体，密码被脱敏")
    void loginSuccessWritesLog() throws Exception {
        login();

        List<Map<String, Object>> logs = selectAll();
        assertEquals(1, logs.size(), "登录成功应留一条审计");
        Map<String, Object> log = logs.get(0);
        assertEquals("/api/v1/auth/login", log.get("URI"));
        assertEquals("system", log.get("MODULE"), "auth 应归入 system 模块");
        assertEquals("CREATE", log.get("ACTION"));
        assertEquals("AuthController#login", log.get("HANDLER"));
        assertEquals("admin", log.get("USERNAME"), "未认证时用户名应取自请求体");
        assertEquals(Boolean.TRUE, log.get("SUCCESS"));
        assertEquals(0, ((Number) log.get("RESULT_CODE")).intValue());
        assertNotNull(log.get("DURATION_MS"));
        assertNotNull(log.get("CREATED_TIME"));
        String params = (String) log.get("REQUEST_PARAMS");
        assertNotNull(params);
        assertTrue(params.contains("***"), "密码应被脱敏为 ***");
        assertFalse(params.contains("admin123"), "绝不允许明文密码落库");
        assertEquals(1L, ((Number) log.get("TENANT_ID")).longValue(), "登录后应归到该用户租户");
        assertNull(log.get("USER_ID"), "登录请求本身没有身份，只有用户名");
    }

    @Test
    @DisplayName("登录失败也留痕：success=false、错误码 20002、错误信息非空")
    void loginFailureWritesLog() throws Exception {
        mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"wrong-pass\"}"))
                .andReturn();

        List<Map<String, Object>> logs = selectAll();
        assertEquals(1, logs.size());
        Map<String, Object> log = logs.get(0);
        assertEquals(Boolean.FALSE, log.get("SUCCESS"));
        assertEquals(20002, ((Number) log.get("RESULT_CODE")).intValue());
        assertNotNull(log.get("ERROR_MSG"));
        assertEquals("admin", log.get("USERNAME"));
        assertFalse(((String) log.get("REQUEST_PARAMS")).contains("wrong-pass"));
    }

    @Test
    @DisplayName("GET 查询不产生审计（只记写操作）")
    void getRequestNotLogged() throws Exception {
        String token = login();
        int before = selectAll().size();

        mockMvc.perform(get("/api/v1/system/roles").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());

        assertEquals(before, selectAll().size(), "查询不应写审计");
    }

    @Test
    @DisplayName("业务失败照样留痕：参数错误 code=10001，业务异常仍原样返回")
    void businessFailureLogged() throws Exception {
        String token = login();
        int before = selectAll().size();

        MvcResult result = mockMvc.perform(post("/api/v1/base/materials")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"缺编码的物料\"}"))
                .andReturn();

        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
        assertEquals(10001, body.get("code").asInt(), "业务异常仍按原样返回");

        List<Map<String, Object>> logs = selectAll();
        assertEquals(before + 1, logs.size(), "失败也要留痕");
        Map<String, Object> log = logs.get(0);
        assertEquals("/api/v1/base/materials", log.get("URI"));
        assertEquals("base", log.get("MODULE"));
        assertEquals(Boolean.FALSE, log.get("SUCCESS"));
        assertEquals(10001, ((Number) log.get("RESULT_CODE")).intValue());
        assertTrue(((String) log.get("ERROR_MSG")).contains("编码"), "错误信息应说明缺什么");
        assertEquals("admin", log.get("USERNAME"));
    }

    @Test
    @DisplayName("查询接口：按用户名/结果过滤，默认按时间倒序")
    void queryApi() throws Exception {
        String token = login();
        mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"bad\"}"))
                .andReturn();
        // 再产生一条已认证的写操作，确保 user_id 分支也被覆盖
        mockMvc.perform(post("/api/v1/base/materials")
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"缺编码的物料\"}")).andReturn();

        JsonNode all = queryLogs(token, "");
        assertEquals(3, all.get("data").get("total").asInt());
        assertTrue(all.get("data").get("records").get(0).get("id").asLong()
                > all.get("data").get("records").get(2).get("id").asLong(), "默认按时间/ID 倒序");

        JsonNode failed = queryLogs(token, "&success=false");
        assertEquals(2, failed.get("data").get("total").asInt(), "失败两条：密码错 + 缺编码");

        JsonNode byUser = queryLogs(token, "&username=ADMIN");
        assertEquals(3, byUser.get("data").get("total").asInt(), "用户名过滤不区分大小写");

        JsonNode byModule = queryLogs(token, "&module=base");
        assertEquals(1, byModule.get("data").get("total").asInt());
        JsonNode materialLog = byModule.get("data").get("records").get(0);
        assertFalse(materialLog.get("userId").isNull(), "已认证请求应带 userId");
        assertEquals("admin", materialLog.get("username").asText());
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

    private JsonNode queryLogs(String token, String extraQuery) throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/system/oper-logs?pageNum=1&pageSize=20" + extraQuery)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
        assertEquals(0, body.get("code").asInt(), "查询接口应成功：" + body);
        return body;
    }

    /** 直接查表：Mapper 查询会被租户拦截器加上 tenant_id 条件，而测试线程没有租户上下文 */
    private List<Map<String, Object>> selectAll() {
        return jdbcTemplate.queryForList("SELECT * FROM sys_oper_log ORDER BY id DESC");
    }
}
