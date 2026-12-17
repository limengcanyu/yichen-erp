package com.yichen.base.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.base.entity.BaseBatch;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface BaseBatchMapper extends BaseMapper<BaseBatch> {

    /** 当天最大的档案编号（含已删行，避免逻辑删除后编号回退撞号） */
    @Select("SELECT MAX(doc_no) FROM base_batch WHERE doc_no LIKE #{prefix} || '%'")
    String selectMaxDocNoIncludeDeleted(@Param("prefix") String prefix);
}
