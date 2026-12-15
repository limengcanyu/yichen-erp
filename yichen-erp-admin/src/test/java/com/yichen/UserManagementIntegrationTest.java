package com.yichen;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.framework.config.TenantContext;
import com.yichen.system.mapper.SysUserMapper;
import com.yichen.system.mapper.SysUserRoleMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/**
 * 用户管理接口集成测试：权限、筛选、新建/编辑/角色、重置密码、启停与登录联动、内置账号保护。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class UserManagementIntegrationTest {

    private static final String PREFIX = "ut_";

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private SysUserMapper userMapper;
    @Autowired private SysUserRoleMapper userRoleMapper;

    private final List<Long> createdIds = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        TenantContext.setTenantId(1L);
        try {
            for (Long id : createdIds) {
                userRoleMapper.delete(com.baomidou.mybatisplus.core.toolkit.Wrappers
                        .<com.yichen.system.entity.SysUserRole>lambdaQuery()
                        .eq(com.yichen.system.entity.SysUserRole::getUserId, id));
                userMapper.deleteById(id);
            }
        } finally {
            TenantContext.clear();
        }
        createdIds.clear();
    }

    private JsonNode call(MockHttpServletRequestBuilder builder, String token) throws Exception {
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        MvcResult result = mockMvc.perform(builder).andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private JsonNode loginRaw(String username, String password) throws Exception {
        return call(post("/api/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"), null);
    }

    private String login(String username, String password) throws Exception {
        JsonNode body = loginRaw(username, password);
        assertEquals(0, body.get("code").asInt(), "登录应成功: " + body);
        return body.get("data").get("token").asText();
    }

    private String createUser(String token, String username, String password, String roleIdsJson) throws Exception {
        JsonNode body = call(post("/api/v1/system/users")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"" + username + "\",\"password\":\"" + password
                        + "\",\"realName\":\"测试用户\",\"mobile\":\"13800000001\","
                        + "\"email\":\"ut@test.com\",\"remark\":\"集成测试\",\"roleIds\":" + roleIdsJson + "}"), token);
        assertEquals(0, body.get("code").asInt(), "创建用户应成功: " + body);
        JsonNode data = body.get("data");
        assertTrue(data.get("password") == null || data.get("password").isNull(), "返回不得包含密码");
        long id = Long.parseLong(data.get("id").asText());
        createdIds.add(id);
        return data.get("id").asText();
    }

    @Test
    void userLifecycle() throws Exception {
        String token = login("admin", "admin123");

        // 新建（带角色）
        String id = createUser(token, PREFIX + "alice", "InitPass123", "[1]");

        // 筛选：keyword 命中用户名 / 姓名 / 手机号；status 精确过滤
        JsonNode kwRes = call(get("/api/v1/system/users").param("keyword", "ut_alice"), token);
        assertEquals(0, kwRes.get("code").asInt());
        assertEquals(1, kwRes.get("data").get("total").asInt());
        JsonNode row = kwRes.get("data").get("records").get(0);
        assertTrue(row.get("password") == null || row.get("password").isNull(), "列表不得返回密码");
        assertEquals("测试用户", row.get("realName").asText());
        assertEquals("超级管理员", row.get("roleNames").get(0).asText());

        assertEquals(1, call(get("/api/v1/system/users").param("keyword", "13800000001"), token)
                .get("data").get("total").asInt(), "手机号可检索");
        assertEquals(0, call(get("/api/v1/system/users").param("keyword", "ut_alice").param("status", "DISABLED"), token)
                .get("data").get("total").asInt(), "状态过滤应排除 ENABLED");

        // 重名与弱密码
        assertEquals(10001, call(post("/api/v1/system/users")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"ut_alice\",\"password\":\"Another123\"}"), token).get("code").asInt(), "重名拒绝");
        assertEquals(20003, call(post("/api/v1/system/users")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"ut_weak\",\"password\":\"12345678\"}"), token).get("code").asInt(), "弱密码拒绝");

        // 编辑资料并清空角色
        JsonNode upd = call(put("/api/v1/system/users/" + id)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"realName\":\"艾丽丝\",\"mobile\":\"13800000002\",\"roleIds\":[]}"), token);
        assertEquals(0, upd.get("code").asInt(), "编辑应成功: " + upd);
        JsonNode detail = call(get("/api/v1/system/users/" + id), token).get("data");
        assertEquals("艾丽丝", detail.get("realName").asText());
        assertEquals("13800000002", detail.get("mobile").asText());
        assertEquals(0, detail.get("roleNames").size(), "清空角色后 roleNames 应为空");
        assertTrue(detail.get("password") == null || detail.get("password").isNull());

        // 无效角色 ID 拒绝
        assertEquals(10001, call(put("/api/v1/system/users/" + id)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"roleIds\":[999999]}"), token).get("code").asInt(), "无效角色拒绝");

        // 重置密码：弱密码拒绝；强密码成功且旧密码失效、新密码可登录
        assertEquals(20003, call(put("/api/v1/system/users/" + id + "/password")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"newPassword\":\"abcdefgh\"}"), token).get("code").asInt(), "重置弱密码拒绝");
        assertEquals(0, call(put("/api/v1/system/users/" + id + "/password")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"newPassword\":\"ResetPass456\"}"), token).get("code").asInt());
        assertEquals(20002, loginRaw(PREFIX + "alice", "InitPass123").get("code").asInt(), "旧密码应失效");
        String userToken = login(PREFIX + "alice", "ResetPass456");

        // 无 sys:user 权限（角色已清空）访问用户管理应 10003
        assertEquals(10003, call(get("/api/v1/system/users"), userToken).get("code").asInt(), "无权限返回 10003");

        // 停用后登录被拒；重新启用后可登录
        assertEquals(0, call(put("/api/v1/system/users/" + id + "/status")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"status\":\"DISABLED\"}"), token).get("code").asInt());
        assertEquals(20005, loginRaw(PREFIX + "alice", "ResetPass456").get("code").asInt(), "停用账号登录被拒");
        assertEquals(0, call(put("/api/v1/system/users/" + id + "/status")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"status\":\"ENABLED\"}"), token).get("code").asInt());
        login(PREFIX + "alice", "ResetPass456");

        // 删除：列表不再可见，角色关联清理
        assertEquals(0, call(delete("/api/v1/system/users/" + id), token).get("code").asInt());
        assertEquals(0, call(get("/api/v1/system/users").param("keyword", "ut_alice"), token)
                .get("data").get("total").asInt());
        assertEquals(10004, call(get("/api/v1/system/users/" + id), token).get("code").asInt(), "删除后详情应不存在");
    }

    @Test
    void builtinAdminAndSelfProtected() throws Exception {
        String token = login("admin", "admin123");
        JsonNode me = call(get("/api/v1/auth/me"), token).get("data");
        String adminId = me.get("userId").asText();

        // admin 作为操作者删除/停用自己（也是内置账号）一律拒绝
        assertEquals(10001, call(delete("/api/v1/system/users/" + adminId), token).get("code").asInt(), "不可删除内置admin");
        assertEquals(10001, call(put("/api/v1/system/users/" + adminId + "/status")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"status\":\"DISABLED\"}"), token).get("code").asInt(), "不可停用内置admin");
        assertEquals(10001, call(put("/api/v1/system/users/" + adminId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"roleIds\":[]}"), token).get("code").asInt(), "admin必须保留超管角色");

        // 新建第二个管理员账号，验证不能停用/删除当前登录者自己
        String secondId = createUser(token, PREFIX + "admin2", "SecondPass123", "[1]");
        String secondToken = login(PREFIX + "admin2", "SecondPass123");
        assertEquals(10001, call(put("/api/v1/system/users/" + secondId + "/status")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"status\":\"DISABLED\"}"), secondToken).get("code").asInt(), "不可停用自己");
        assertEquals(10001, call(delete("/api/v1/system/users/" + secondId), secondToken).get("code").asInt(), "不可删除自己");

        // 另一个管理员可停用它
        assertEquals(0, call(put("/api/v1/system/users/" + secondId + "/status")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"status\":\"DISABLED\"}"), token).get("code").asInt());

        // 未登录访问被拒绝（拦截器返回 401 JSON）
        assertEquals(401, mockMvc.perform(get("/api/v1/system/users")).andReturn().getResponse().getStatus());
    }
}
