package com.yichen;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * 修改密码与登录防枚举集成测试。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ChangePasswordIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    private String login(String password) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"" + password + "\"}"))
                .andReturn();
        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
        assertEquals(0, body.get("code").asInt(), "用 " + password + " 登录应成功");
        return body.get("data").get("token").asText();
    }

    private JsonNode change(String token, String oldPassword, String newPassword) throws Exception {
        MvcResult result = mockMvc.perform(put("/api/v1/auth/password")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"oldPassword\":\"" + oldPassword
                                + "\",\"newPassword\":\"" + newPassword + "\"}"))
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    @Test
    void changePasswordThenLoginWithNewOne() throws Exception {
        String token = login("admin123");
        assertEquals(0, change(token, "admin123", "NewPass123").get("code").asInt());
        String newToken = login("NewPass123");
        assertTrue(newToken.startsWith("eyJ"));
        // 还原，避免污染其它测试
        assertEquals(0, change(newToken, "NewPass123", "admin123").get("code").asInt());
    }

    @Test
    void changePasswordRejectsInvalidCases() throws Exception {
        String token = login("admin123");
        assertEquals(20002, change(token, "wrong", "NewPass123").get("code").asInt(), "原密码错误");
        assertEquals(20003, change(token, "admin123", "12345678").get("code").asInt(), "纯数字弱密码");
        assertEquals(20004, change(token, "admin123", "admin123").get("code").asInt(), "新旧密码相同");
        assertEquals(10001, change(token, "admin123", "short").get("code").asInt(), "长度不足");
    }

    @Test
    void loginDoesNotRevealUserExistence() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"no-such-user\",\"password\":\"whatever\"}"))
                .andReturn();
        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
        assertEquals(20002, body.get("code").asInt(), "用户不存在也应返回统一的密码错误");
    }
}
