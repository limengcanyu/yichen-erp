package com.yichen.system.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.system.entity.SysUser;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface SysUserMapper extends BaseMapper<SysUser> {

    /**
     * 登录时按用户名跨租户查询（此时尚无租户上下文）
     * 通过原生 SQL + 不指定 tenant_id 条件实现；生产环境建议登录时携带租户标识
     */
    @Select("SELECT id, tenant_id, doc_no, status, version, org_id, username, password, " +
            "real_name, mobile, email, created_by, created_time, updated_by, updated_time, " +
            "deleted, remark FROM sys_user WHERE username = #{username} AND deleted = false LIMIT 1")
    SysUser selectByUsername(@Param("username") String username);
}
