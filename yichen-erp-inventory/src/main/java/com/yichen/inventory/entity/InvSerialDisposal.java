package com.yichen.inventory.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

/**
 * 序列号处置单（M70）：只接受检验结论为 FAILED 的件，两种终局。
 *
 * <ul>
 *   <li>{@code SCRAP} 报废：审核时逐件出库（流水 {@code SERIAL_SCRAP}）→ 记一张凭证 → 档案置 SCRAPPED；</li>
 *   <li>{@code CONCEDE} 让步接收：不动库存，档案放行（{@code FROZEN → ACTIVE}），检验结论保持 FAILED。</li>
 * </ul>
 *
 * <p>设计见 {@code docs/serial-disposal-design.md}。</p>
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("inv_serial_disposal")
public class InvSerialDisposal extends BaseEntity {

    /** SCRAP 报废 / CONCEDE 让步接收 */
    private String disposalType;

    private Long warehouseId;

    /** 处置原因（必填，≤200 字） */
    private String reason;

    private Long auditorId;

    private LocalDateTime auditTime;
}
