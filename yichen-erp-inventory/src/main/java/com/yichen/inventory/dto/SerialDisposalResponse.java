package com.yichen.inventory.dto;

import com.yichen.inventory.entity.InvSerialDisposal;
import com.yichen.inventory.entity.InvSerialDisposalItem;
import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

/**
 * 处置单详情：头 + 行 + 头级派生字段（仓库名、处置方式中文名、报废合计金额）。
 */
@Data
public class SerialDisposalResponse {

    private InvSerialDisposal disposal;
    private List<InvSerialDisposalItem> items;
    private String warehouseName;
    private String disposalTypeName;
    /** 明细 cost_amount 合计（让步接收恒 0） */
    private BigDecimal totalCostAmount;

    public static SerialDisposalResponse of(InvSerialDisposal disposal, List<InvSerialDisposalItem> items) {
        SerialDisposalResponse resp = new SerialDisposalResponse();
        resp.setDisposal(disposal);
        resp.setItems(items);
        BigDecimal total = BigDecimal.ZERO;
        for (InvSerialDisposalItem item : items) {
            if (item.getCostAmount() != null) {
                total = total.add(item.getCostAmount());
            }
        }
        resp.setTotalCostAmount(total);
        return resp;
    }
}
