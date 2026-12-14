package com.yichen.openapi.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 开放平台写接口幂等记录。
 * 与业务库存变动同事务，保证同一 app_key + idem_key 只处理一次。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("sys_open_idempotency")
public class SysOpenIdempotency extends BaseEntity {
    private String appKey;
    private String idemKey;
    private String api;
    private String requestHash;
    private String responseJson;
}
