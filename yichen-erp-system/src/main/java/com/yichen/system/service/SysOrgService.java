package com.yichen.system.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.yichen.system.dto.OrgNode;
import com.yichen.system.entity.SysOrg;

import java.util.List;

public interface SysOrgService extends IService<SysOrg> {

    /** 组织树（根节点列表，children 已组装） */
    List<OrgNode> tree();

    /** 新建组织 */
    SysOrg createOrg(SysOrg org);

    /** 编辑组织（含防成环校验） */
    SysOrg updateOrg(Long id, SysOrg org);

    /** 删除组织（有子组织或有关联用户时拒绝） */
    void deleteOrg(Long id);
}
