package com.yichen.framework.config;

import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.Result;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.validation.BindException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * 全局异常处理
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(BusinessException.class)
    public Result<Void> handleBusiness(BusinessException e) {
        log.warn("业务异常: {}", e.getMessage());
        return Result.fail(e.getCode(), e.getMessage());
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, BindException.class})
    public Result<Void> handleValidation(Exception e) {
        return Result.fail(ErrorCode.PARAM_ERROR);
    }

    /**
     * 缺必填 query 参数 / 参数类型不匹配（如日期格式错）都是调用方传参问题，
     * 必须回 10001 参数错误——落到通用 Exception 分支会变成 10005「系统内部错误」，
     * 让调用方以为服务端崩了。
     */
    @ExceptionHandler({MissingServletRequestParameterException.class,
            MethodArgumentTypeMismatchException.class})
    public Result<Void> handleBadRequest(Exception e) {
        log.warn("参数错误: {}", e.getMessage());
        String msg = e instanceof MissingServletRequestParameterException missing
                ? "缺少必填参数：" + missing.getParameterName()
                : "参数格式错误：" + e.getMessage();
        return Result.fail(ErrorCode.PARAM_ERROR.getCode(), msg);
    }

    /** 方法级权限校验失败（@PreAuthorize）返回 403 */
    @ExceptionHandler(AccessDeniedException.class)
    public Result<Void> handleAccessDenied(AccessDeniedException e) {
        log.warn("权限不足: {}", e.getMessage());
        return Result.fail(ErrorCode.FORBIDDEN);
    }

    @ExceptionHandler(Exception.class)
    public Result<Void> handleUnknown(Exception e) {
        log.error("系统异常", e);
        return Result.fail(ErrorCode.SYSTEM_ERROR);
    }
}
