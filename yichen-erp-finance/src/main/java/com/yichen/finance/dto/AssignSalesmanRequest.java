package com.yichen.finance.dto;

import lombok.Data;

/**
 * 补录应收业务员请求（M84）。
 * <p>{@code salesmanId} 必填：补录的语义就是「明确挂到某个人」，
 * 传空不是「清空」，是调用方写错了，服务层直接 10001。
 */
@Data
public class AssignSalesmanRequest {
    private Long salesmanId;
}
