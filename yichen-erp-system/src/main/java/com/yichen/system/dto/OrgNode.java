package com.yichen.system.dto;

import com.yichen.system.entity.SysOrg;
import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 组织树节点：扁平列表一次性返回，children 在服务端组装
 */
@Data
public class OrgNode {

    private Long id;
    private Long parentId;
    private String name;
    private String code;
    private Integer sortNo;
    private String status;
    private String remark;
    private List<OrgNode> children = new ArrayList<>();

    public static OrgNode of(SysOrg org) {
        OrgNode node = new OrgNode();
        node.setId(org.getId());
        node.setParentId(org.getParentId());
        node.setName(org.getName());
        node.setCode(org.getCode());
        node.setSortNo(org.getSortNo());
        node.setStatus(org.getStatus());
        node.setRemark(org.getRemark());
        return node;
    }
}
