package com.yichen.openapi.dto;

import com.baomidou.mybatisplus.core.metadata.IPage;
import lombok.Data;

import java.util.List;

/** 对外分页结构，避免暴露 MyBatis-Plus 内部字段 */
@Data
public class OpenPage<T> {
    private List<T> records;
    private long total;
    private long pageNum;
    private long pageSize;

    public static <T> OpenPage<T> of(IPage<T> page) {
        OpenPage<T> p = new OpenPage<>();
        p.setRecords(page.getRecords());
        p.setTotal(page.getTotal());
        p.setPageNum(page.getCurrent());
        p.setPageSize(page.getSize());
        return p;
    }
}
