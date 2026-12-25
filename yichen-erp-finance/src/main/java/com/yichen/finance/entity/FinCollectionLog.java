package com.yichen.finance.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 催收记录（M85）：一次催收沟通一条，单据级（{@code receivableId} 必填）。
 *
 * <p><b>承诺状态不落库</b>（{@code docs/collection-log-design.md} D2）：表里只有
 * {@link #promiseDate} + {@link #promiseAmount} 两个事实，{@code PENDING / KEPT / BROKEN}
 * 由 {@code CollectionLogService} 读的时候按 {@code fin_settlement} 重放算出来。
 * 理由有两条，缺一条都不足以否定落库：
 * <ol>
 *   <li>落库就得有定时任务扫表翻状态，而任务失败是<b>静默</b>的——该违约的没标出来，
 *       用户不会收到任何提示，只会觉得这清单不准然后不再用它；</li>
 *   <li>「是否履行」的真实依据是核销流水，本来就能重放。再存一份就是两份真相：
 *       承诺日收款 → 算成已兑现 → 三天后那笔收款作废，落库的「已兑现」不会自己退回去。</li>
 * </ol>
 *
 * <p>客户维度不建第二张表：按 {@code customerId} 查该客户所有单据的记录即得（D1）。
 *
 * <p>{@code docNo} / {@code status} 不发号、不参与流转，仅为 BaseEntity 列对齐（坑 15），
 * 与 {@link FinArapAdjust} 同一处理（D12）。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("fin_collection_log")
public class FinCollectionLog extends BaseEntity {

    /** 被催收的 fin_receivable.id（必填） */
    private Long receivableId;

    /** 客户 id，冗余自应收单：客户维度查询是主用法，且应收逻辑删除后催收历史仍需可查 */
    private Long customerId;

    /**
     * 催收发生日期（必填）。
     * <p>承诺上限与「当时是否已结清」都以这个时点算，<b>不按今天</b>——
     * 否则「上周电话催过、这周收清了、今天补录」这个刚上线时最常见的操作会被拒（D3/D5）。
     */
    private LocalDate collectDate;

    /** 催收方式，取值见 {@link CollectionMethod} */
    private String method;

    /** 对方联系人（客户方接电话的人） */
    private String contact;

    /** 沟通内容 */
    private String content;

    /** 客户承诺付款日；与 {@link #promiseAmount} 同时有值或同时为空 */
    private LocalDate promiseDate;

    /** 客户承诺付款金额；上限为催收时点未结额（D3） */
    private BigDecimal promiseAmount;

    /** 下次计划跟进日，不得早于催收日 */
    private LocalDate nextFollowDate;

    /** 恒 NORMAL（列对齐用，不参与状态机）；删除走逻辑删除 */
    public static final String STATUS_NORMAL = "NORMAL";
}
