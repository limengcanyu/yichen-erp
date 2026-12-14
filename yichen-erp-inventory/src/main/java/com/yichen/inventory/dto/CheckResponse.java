package com.yichen.inventory.dto;

import com.yichen.inventory.entity.InvCheck;
import com.yichen.inventory.entity.InvCheckItem;
import lombok.Data;

import java.util.List;

/**
 * 盘点单详情：头 + 行
 */
@Data
public class CheckResponse {

    private InvCheck check;
    private List<InvCheckItem> items;

    public static CheckResponse of(InvCheck check, List<InvCheckItem> items) {
        CheckResponse resp = new CheckResponse();
        resp.setCheck(check);
        resp.setItems(items);
        return resp;
    }
}
