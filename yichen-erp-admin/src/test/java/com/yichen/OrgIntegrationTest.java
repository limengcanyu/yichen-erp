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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 组织架构：树形结构、编码唯一、父节点校验、防成环、删除保护。
 *
 * 注意：组织数据本身用 JdbcTemplate 直查（测试线程没有租户上下文，Mapper 查询会被
 * 租户拦截器兜底成 tenant_id=0 而查空），接口断言则走 MockMvc。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OrgIntegrationTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    private String token;

    @BeforeEach
    void setUp() throws Exception {
        jdbcTemplate.execute("DELETE FROM sys_org");
        jdbcTemplate.update("UPDATE sys_user SET org_id = NULL");
        token = login();
    }

    @Test
    @DisplayName("建根 → 建子 → 树接口返回嵌套结构且按 sort_no 排序")
    void createTree() throws Exception {
        long rootId = createOrg("易宸集团", "YC", null, 1);
        long childB = createOrg("华东分公司", "YC-EAST", rootId, 2);
        long childA = createOrg("华北分公司", "YC-NORTH", rootId, 1);

        JsonNode body = request(get("/api/v1/system/orgs/tree"));
        assertEquals(0, body.get("code").asInt(), "树查询应成功：" + body);
        JsonNode roots = body.get("data");
        assertEquals(1, roots.size(), "只应有一个根节点");
        JsonNode root = roots.get(0);
        assertEquals("易宸集团", root.get("name").asText());
        assertEquals(2, root.get("children").size());
        assertEquals(childA, root.get("children").get(0).get("id").asLong(), "sort_no 小的排前面");
        assertEquals(childB, root.get("children").get(1).get("id").asLong());
        assertEquals(3L, countInDb(), "库里应有 3 条记录");
    }

    @Test
    @DisplayName("编码重复 / 名称为空 / 父节点不存在 → 10001")
    void createValidation() throws Exception {
        createOrg("易宸集团", "YC", null, 1);

        JsonNode dup = request(post("/api/v1/system/orgs")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"重复编码\",\"code\":\"YC\"}"));
        assertEquals(10001, dup.get("code").asInt());
        assertTrue(dup.get("message").asText().contains("编码"));

        JsonNode blank = request(post("/api/v1/system/orgs")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"   \"}"));
        assertEquals(10001, blank.get("code").asInt());
        assertTrue(blank.get("message").asText().contains("名称"));

        JsonNode noParent = request(post("/api/v1/system/orgs")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"孤儿\",\"parentId\":999999}"));
        assertEquals(10001, noParent.get("code").asInt());
        assertTrue(noParent.get("message").asText().contains("上级组织不存在"));
    }

    @Test
    @DisplayName("编辑：改父节点到自己下级 → 拒绝成环；改到自己 → 同样拒绝")
    void updateNoCycle() throws Exception {
        long rootId = createOrg("易宸集团", "YC", null, 1);
        long childId = createOrg("华东分公司", "YC-EAST", rootId, 1);

        JsonNode self = request(put("/api/v1/system/orgs/" + rootId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"易宸集团\",\"code\":\"YC\",\"parentId\":" + rootId + "}"));
        assertEquals(10001, self.get("code").asInt());
        assertTrue(self.get("message").asText().contains("下级"));

        JsonNode cycle = request(put("/api/v1/system/orgs/" + rootId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"易宸集团\",\"code\":\"YC\",\"parentId\":" + childId + "}"));
        assertEquals(10001, cycle.get("code").asInt());

        Long parentInDb = jdbcTemplate.queryForObject(
                "SELECT parent_id FROM sys_org WHERE id = ?", Long.class, rootId);
        assertNull(parentInDb, "被拒绝的更新不能落库");
    }

    @Test
    @DisplayName("编辑成功：改名 + 改排序 + 清空父节点变为根")
    void updateSuccess() throws Exception {
        long rootId = createOrg("易宸集团", "YC", null, 1);
        long childId = createOrg("华东分公司", "YC-EAST", rootId, 1);

        JsonNode body = request(put("/api/v1/system/orgs/" + childId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"华东大区\",\"code\":\"YC-EAST\",\"sortNo\":9,\"status\":\"DISABLED\"}"));
        assertEquals(0, body.get("code").asInt(), "更新应成功：" + body);
        assertEquals("华东大区", body.get("data").get("name").asText());
        assertEquals(9, body.get("data").get("sortNo").asInt());
        assertEquals("DISABLED", body.get("data").get("status").asText());

        JsonNode tree = request(get("/api/v1/system/orgs/tree"));
        assertEquals(2, tree.get("data").size(), "子节点已清空父节点，应变成第二个根");
    }

    @Test
    @DisplayName("删除保护：有子组织 → 拒绝；有用户挂靠 → 拒绝；叶子可删")
    void deleteGuard() throws Exception {
        long rootId = createOrg("易宸集团", "YC", null, 1);
        long childId = createOrg("华东分公司", "YC-EAST", rootId, 1);

        JsonNode hasChild = request(delete("/api/v1/system/orgs/" + rootId));
        assertEquals(10001, hasChild.get("code").asInt());
        assertTrue(hasChild.get("message").asText().contains("下级"));

        jdbcTemplate.update("UPDATE sys_user SET org_id = ? WHERE username = 'admin'", childId);
        JsonNode hasUser = request(delete("/api/v1/system/orgs/" + childId));
        assertEquals(10001, hasUser.get("code").asInt());
        assertTrue(hasUser.get("message").asText().contains("用户"));

        jdbcTemplate.update("UPDATE sys_user SET org_id = NULL WHERE username = 'admin'");
        JsonNode ok = request(delete("/api/v1/system/orgs/" + childId));
        assertEquals(0, ok.get("code").asInt(), "叶子节点应可删除：" + ok);
        assertEquals(1L, countInDb(), "逻辑删除后列表只剩根节点");
    }

    @Test
    @DisplayName("鉴权：匿名访问 → 10002，登录后放行")
    void permissionDenied() throws Exception {
        // 内置 admin 拥有全部权限，构造"无 sys:org 的普通账号"成本高于收益，
        // 这里覆盖鉴权链的前置条件：匿名必须被拦，登录后必须放行。
        JsonNode anonymous = requestWithoutToken(get("/api/v1/system/orgs/tree"));
        assertEquals(10002, anonymous.get("code").asInt(), "匿名访问应提示未登录");

        JsonNode tree = request(get("/api/v1/system/orgs/tree"));
        assertEquals(0, tree.get("code").asInt());
    }

    // ---------- helpers ----------

    private long createOrg(String name, String code, Long parentId, int sortNo) throws Exception {
        String body = "{\"name\":\"" + name + "\",\"code\":\"" + code + "\","
                + (parentId == null ? "" : "\"parentId\":" + parentId + ",")
                + "\"sortNo\":" + sortNo + "}";
        JsonNode resp = request(post("/api/v1/system/orgs")
                .contentType(MediaType.APPLICATION_JSON).content(body));
        assertEquals(0, resp.get("code").asInt(), "创建组织应成功：" + resp);
        return resp.get("data").get("id").asLong();
    }

    private long countInDb() {
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM sys_org WHERE deleted = FALSE", Long.class);
        return count == null ? 0 : count;
    }

    private JsonNode request(MockHttpServletRequestBuilder builder) throws Exception {
        return requestWithoutToken(builder.header("Authorization", "Bearer " + token));
    }

    private JsonNode requestWithoutToken(MockHttpServletRequestBuilder builder) throws Exception {
        MvcResult result = mockMvc.perform(builder).andReturn();
        byte[] content = result.getResponse().getContentAsByteArray();
        assertTrue(content.length > 0, "响应体不应为空，HTTP=" + result.getResponse().getStatus());
        return objectMapper.readTree(content);
    }

    private String login() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"admin123\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsByteArray())
                .get("data").get("token").asText();
    }
}
