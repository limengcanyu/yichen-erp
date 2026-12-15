package com.yichen.system.log.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.yichen.system.log.entity.SysOperLog;
import com.yichen.system.log.mapper.SysOperLogMapper;
import com.yichen.system.log.service.SysOperLogService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;

@Slf4j
@Service
public class SysOperLogServiceImpl extends ServiceImpl<SysOperLogMapper, SysOperLog> implements SysOperLogService {

    private static final int MAX_QUERY_PAGE_SIZE = 200;

    @Override
    public void recordQuietly(SysOperLog logData) {
        // 审计是旁路能力：写失败只告警，不能把业务请求带崩
        try {
            save(logData);
        } catch (Exception e) {
            log.warn("写操作审计日志失败：{} {} {}", logData.getHttpMethod(), logData.getUri(), e.getMessage());
        }
    }

    @Override
    public IPage<SysOperLog> search(String username, String module, Boolean success, String keyword,
                                    LocalDateTime startTime, LocalDateTime endTime, long pageNum, long pageSize) {
        LambdaQueryWrapper<SysOperLog> w = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(username)) {
            w.apply("LOWER(username) LIKE {0}", "%" + username.trim().toLowerCase() + "%");
        }
        if (StringUtils.hasText(module)) {
            w.eq(SysOperLog::getModule, module.trim());
        }
        if (success != null) {
            w.eq(SysOperLog::getSuccess, success);
        }
        if (StringUtils.hasText(keyword)) {
            String pattern = "%" + keyword.trim().toLowerCase() + "%";
            w.and(q -> q.apply("LOWER(uri) LIKE {0}", pattern)
                    .or().apply("LOWER(handler) LIKE {0}", pattern)
                    .or().apply("LOWER(error_msg) LIKE {0}", pattern));
        }
        if (startTime != null) {
            w.ge(SysOperLog::getCreatedTime, startTime);
        }
        if (endTime != null) {
            w.le(SysOperLog::getCreatedTime, endTime);
        }
        w.orderByDesc(SysOperLog::getId);
        return page(new Page<>(pageNum, Math.min(pageSize, MAX_QUERY_PAGE_SIZE)), w);
    }
}
