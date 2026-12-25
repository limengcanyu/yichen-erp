package com.yichen.system.dto;

/**
 * 轻量用户选项（M84）：只要 id / 账号 / 姓名 / 状态，供业务员下拉用。
 *
 * <p>为什么不复用 {@link UserView}：那个带角色 id 列表与角色名，下拉一打开就要多查两张表；
 * 也<b>不含</b>手机号、邮箱——业务员下拉不该成为通讯录。
 */
public record UserOptionView(Long id, String username, String realName, String status) {
}
