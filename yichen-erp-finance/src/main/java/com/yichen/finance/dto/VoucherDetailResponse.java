package com.yichen.finance.dto;

import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.entity.FinVoucherLine;
import lombok.Data;

import java.util.List;

/**
 * 凭证详情：头 + 分录
 */
@Data
public class VoucherDetailResponse {
    private FinVoucher voucher;
    private List<FinVoucherLine> lines;

    public static VoucherDetailResponse of(FinVoucher voucher, List<FinVoucherLine> lines) {
        VoucherDetailResponse r = new VoucherDetailResponse();
        r.setVoucher(voucher);
        r.setLines(lines);
        return r;
    }
}
