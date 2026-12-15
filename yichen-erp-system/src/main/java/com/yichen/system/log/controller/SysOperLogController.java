package com.yichen.system.log.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.common.Result;
import com.yichen.system.log.entity.SysOperLog;
import com.yichen.system.log.service.SysOperLogService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;

/**
 * 操作日志查询：只读，写入由 OperLogAspect 自动完成。
 */
@RestController
@RequestMapping("/api/v1/system/oper-logs")
@RequiredArgsConstructor
public class SysOperLogController {

    private final SysOperLogService service;

    @GetMapping
    @PreAuthorize("hasAuthority('sys:operlog')")
    public Result<IPage<SysOperLog>> list(
            @RequestParam(required = false) String username,
            @RequestParam(required = false) String module,
            @RequestParam(required = false) Boolean success,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime startTime,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime endTime,
            @RequestParam(defaultValue = "1") long pageNum,
            @RequestParam(defaultValue = "20") long pageSize) {
        return Result.ok(service.search(username, module, success, keyword, startTime, endTime, pageNum, pageSize));
    }
}
