package com.yichen.inventory.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDate;

/**
 * 入库时的批次信息（M16-C）
 *
 * <p>用参数对象而不是继续往 increase 上加参数：带批重载已经 9 个参数，
 * 再加生产日期/失效日期/供应商批号会变成 12 个，调用点错位几乎必然发生。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class BatchInfo {

    private String batchNo;
    /** 供应商批号（SAP LICHA） */
    private String supplierBatchNo;
    /** 生产日期（SAP HSDAT） */
    private LocalDate productionDate;
    /** 失效日期（SAP VFDAT） */
    private LocalDate expiryDate;
    /** 保质期天数：只给生产日期时由服务端推算失效日期 */
    private Integer shelfLifeDays;

    public static BatchInfo of(String batchNo) {
        return new BatchInfo(batchNo, null, null, null, null);
    }

    public static BatchInfo of(String batchNo, String supplierBatchNo, LocalDate productionDate, LocalDate expiryDate) {
        return new BatchInfo(batchNo, supplierBatchNo, productionDate, expiryDate, null);
    }
}
