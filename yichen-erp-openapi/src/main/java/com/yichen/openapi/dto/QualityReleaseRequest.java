package com.yichen.openapi.dto;

import lombok.Data;

/**
 * 质检判定回写请求（M15）：MES 检验单确认后把判定结果推给 ERP，由 ERP 自动搬库存状态。
 *
 * <p>数量与源状态都不由调用方决定——ERP 按自家台账当前的余量搬，避免跨系统数量漂移
 * 导致残留质检库存或超量报错。调用方只需说清「哪个工单、哪张检验单、判了什么」。
 */
@Data
public class QualityReleaseRequest {

    /** 幂等键，约定 UD:{检验单号}；复检产生新检验单号，天然是新键 */
    private String idempotencyKey;

    /** MES 工单号，用于反查完工入库流水（inv_transaction.biz_no） */
    private String externalNo;

    /** 检验单号，写进转移单备注便于追溯 */
    private String inspectionNo;

    /** PASS / CONCESSION / FAIL */
    private String decision;

    /** 追加到转移单备注尾部 */
    private String remark;
}
