package com.yichen.inventory.dto;

import com.yichen.inventory.entity.InvStatusTransfer;
import com.yichen.inventory.entity.InvStatusTransferItem;
import lombok.Data;

import java.util.List;

/**
 * 库存状态转移单详情：头 + 行（行带物料/仓库名称与源状态现有数量）
 */
@Data
public class StatusTransferResponse {

    private InvStatusTransfer transfer;
    private List<InvStatusTransferItem> items;

    public static StatusTransferResponse of(InvStatusTransfer transfer, List<InvStatusTransferItem> items) {
        StatusTransferResponse resp = new StatusTransferResponse();
        resp.setTransfer(transfer);
        resp.setItems(items);
        return resp;
    }
}
