package com.yichen.system.log.service;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.service.IService;
import com.yichen.system.log.entity.SysOperLog;

import java.time.LocalDateTime;

public interface SysOperLogService extends IService<SysOperLog> {

    /** 写入一条日志：独立事务，失败只记 WARN，绝不影响业务 */
    void recordQuietly(SysOperLog logData);

    IPage<SysOperLog> search(String username, String module, Boolean success, String keyword,
                             LocalDateTime startTime, LocalDateTime endTime, long pageNum, long pageSize);
}
