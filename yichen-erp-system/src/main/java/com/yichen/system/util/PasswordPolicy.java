package com.yichen.system.util;

import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;

/**
 * 密码复杂度规则：8-64 位（长度由 DTO 的 @Size 约束），且同时包含字母与数字。
 * 改密、管理员新建用户、管理员重置密码统一走这里，避免口径漂移。
 */
public final class PasswordPolicy {

    private PasswordPolicy() {
    }

    public static boolean strongEnough(String password) {
        if (password == null) {
            return false;
        }
        boolean letter = false;
        boolean digit = false;
        for (char c : password.toCharArray()) {
            if (Character.isLetter(c)) {
                letter = true;
            } else if (Character.isDigit(c)) {
                digit = true;
            }
        }
        return letter && digit;
    }

    public static void requireStrong(String password) {
        if (!strongEnough(password)) {
            throw new BusinessException(ErrorCode.WEAK_PASSWORD);
        }
    }
}
