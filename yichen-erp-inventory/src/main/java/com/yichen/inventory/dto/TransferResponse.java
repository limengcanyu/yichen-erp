package com.yichen.inventory.dto;

import com.yichen.inventory.entity.InvTransfer;
import com.yichen.inventory.entity.InvTransferItem;
import lombok.Data;

import java.util.List;

/**
 * 调拨单详情：头 + 行
 */
@Data
public class TransferResponse {

    private InvTransfer transfer;
    private List<InvTransferItem> items;

    public static TransferResponse of(InvTransfer transfer, List<InvTransferItem> items) {
        TransferResponse resp = new TransferResponse();
        resp.setTransfer(transfer);
        resp.setItems(items);
        return resp;
    }
}
