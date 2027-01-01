package com.yichen.common;

import lombok.AllArgsConstructor;
import lombok.Getter;

/**
 * 错误码分段
 * 10000-19999 通用 / 20000-29999 平台 / 30000-39999 业务 / 40000-49999 集成
 */
@Getter
@AllArgsConstructor
public enum ErrorCode {

    SUCCESS(0, "success"),
    PARAM_ERROR(10001, "参数错误"),
    UNAUTHORIZED(10002, "未登录或登录已过期"),
    FORBIDDEN(10003, "无权限访问"),
    NOT_FOUND(10004, "资源不存在"),
    SYSTEM_ERROR(10005, "系统内部错误"),

    USER_NOT_FOUND(20001, "用户不存在"),
    PASSWORD_ERROR(20002, "用户名或密码错误"),
    WEAK_PASSWORD(20003, "密码需至少 8 位，且同时包含字母和数字"),
    SAME_PASSWORD(20004, "新密码不能与原密码相同"),
    USER_DISABLED(20005, "账号已停用，请联系管理员"),

    STOCK_NOT_ENOUGH(30001, "库存不足"),
    INVALID_DOC_STATUS(30002, "单据状态不允许此操作"),
    VOUCHER_NOT_BALANCE(30003, "凭证借贷不平衡"),
    PERIOD_CLOSED(30004, "会计期间已关账，禁止记账或冲销"),
    CREDIT_LIMIT_EXCEEDED(30005, "客户信用额度不足"),
    SERIAL_FROZEN(30006, "序列号已冻结，不能出库"),
    SUPPLIER_DISABLED(30007, "供应商已停用"),
    SUPPLIER_BLOCKED(30008, "供应商已暂停采购"),
    CUSTOMER_DISABLED(30009, "客户已停用"),
    CUSTOMER_DELIVERY_BLOCKED(30010, "客户已暂停发货"),

    IDEMPOTENCY_CONFLICT(40001, "幂等键重复且请求内容不一致"),
    IDEMPOTENCY_PROCESSING(40002, "相同幂等键请求正在处理中");

    private final int code;
    private final String message;
}
