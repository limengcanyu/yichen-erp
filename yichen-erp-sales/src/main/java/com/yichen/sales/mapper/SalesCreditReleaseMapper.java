package com.yichen.sales.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.sales.entity.SalesCreditRelease;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface SalesCreditReleaseMapper extends BaseMapper<SalesCreditRelease> {

    /**
     * 当天单号最大值，**把已逻辑删除的行也算进来**（坑 17）。
     * <p>删掉当天最后一张草稿后按「未删除行」取 max 会让单号回退，
     * 而 {@code uk_sal_credit_release_doc_no} 不区分 deleted，insert 直接撞唯一键。
     */
    @Select("SELECT MAX(doc_no) FROM sal_credit_release WHERE doc_no LIKE CONCAT(#{prefix}, '%')")
    String selectMaxDocNoIncludeDeleted(@Param("prefix") String prefix);
}
