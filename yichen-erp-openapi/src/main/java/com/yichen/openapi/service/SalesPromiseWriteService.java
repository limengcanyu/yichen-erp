package com.yichen.openapi.service;

import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.openapi.dto.SalesPromiseWriteRequest;
import com.yichen.openapi.dto.SalesPromiseWriteResponse;
import com.yichen.openapi.entity.SysOpenIdempotency;
import com.yichen.sales.entity.SalesOrder;
import com.yichen.sales.entity.SalesOrderItem;
import com.yichen.sales.mapper.SalesOrderItemMapper;
import com.yichen.sales.mapper.SalesOrderMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 销售承诺日写接口（M28）：MES 交期承诺（ATP/CTP）算出的「哪天能交」回写到销售订单行。
 *
 * <p>三条与设计文档一致的口径：
 * <ul>
 *   <li><b>只更 promised_date 一列</b>——整行回写会在并发下把别人刚改的数量覆盖掉；</li>
 *   <li><b>批量全成功或全回滚</b>——这是「一次页面操作」，不是跨系统对账批次，部分成功会让调用方
 *       自己维护「哪几行没写成功」，而重试又要撞幂等；</li>
 *   <li><b>promised_date 不参与 MRP</b>——MRP 需求日永远取客户要求日（delivery_date），
 *       拿承诺日当需求日会让缺口被自己的承诺抹平，越算越松。</li>
 * </ul>
 *
 * <p>幂等记录与业务更新同事务：任何一行校验失败整批回滚，客户端可用同一个键重试。
 */
@Service
@RequiredArgsConstructor
public class SalesPromiseWriteService {

    public static final String API_SALES_PROMISE = "sales:promise";

    /** 单批最多行数：页面一次选行不会超过这个量，超了多半是调用方拼错了请求 */
    public static final int MAX_LINES = 50;

    private final OpenApiIdempotencySupport idem;
    private final SalesOrderItemMapper itemMapper;
    private final SalesOrderMapper orderMapper;

    @Transactional
    public SalesPromiseWriteResponse write(String appKey, SalesPromiseWriteRequest req, String requestHash) {
        idem.requireContext(appKey, requestHash);
        int count = validateShape(req);

        SysOpenIdempotency record = idem.begin(API_SALES_PROMISE, appKey, req.getIdempotencyKey(),
                requestHash, null, "承诺 " + count + " 行");
        if (idem.isReplay(record)) {
            return idem.cachedAs(record, SalesPromiseWriteResponse.class);
        }

        List<Long> itemIds = req.getItems().stream()
                .map(SalesPromiseWriteRequest.Line::getItemId)
                .toList();
        Map<Long, SalesOrderItem> itemById = itemMapper.selectBatchIds(itemIds).stream()
                .collect(Collectors.toMap(SalesOrderItem::getId, Function.identity(), (a, b) -> a));

        Set<Long> orderIds = itemById.values().stream()
                .map(SalesOrderItem::getOrderId).collect(Collectors.toSet());
        Map<Long, SalesOrder> orderById = orderIds.isEmpty() ? Map.of()
                : orderMapper.selectBatchIds(orderIds).stream()
                        .collect(Collectors.toMap(SalesOrder::getId, Function.identity(), (a, b) -> a));

        LocalDate today = LocalDate.now();
        List<SalesPromiseWriteResponse.Item> accepted = new ArrayList<>();
        for (int i = 0; i < req.getItems().size(); i++) {
            SalesPromiseWriteRequest.Line line = req.getItems().get(i);
            String where = "第 " + (i + 1) + " 行（明细 " + line.getItemId() + "）";
            SalesOrderItem item = itemById.get(line.getItemId());
            if (item == null) {
                throw new BusinessException(ErrorCode.NOT_FOUND, where + "不存在或已删除");
            }
            SalesOrder order = orderById.get(item.getOrderId());
            if (order == null) {
                throw new BusinessException(ErrorCode.NOT_FOUND, where + "所属销售订单不存在或已删除");
            }
            // 草稿还没成立、关闭/已完成不再承诺——只在已审核订单上落承诺日，否则承诺的是不存在的业务
            if (!"APPROVED".equals(order.getStatus())) {
                throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                        where + "所属订单 " + order.getDocNo() + " 状态为 " + order.getStatus() + "，只有已审核订单可承诺");
            }
            BigDecimal delivered = item.getDeliveredQty() == null ? BigDecimal.ZERO : item.getDeliveredQty();
            if (delivered.compareTo(item.getQuantity()) >= 0) {
                throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, where + "已交完，无需承诺");
            }
            if (line.getPromisedDate().isBefore(today)) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        where + "承诺日 " + line.getPromisedDate() + " 早于今天，承诺过去的日期等于伪造记录");
            }

            // 只带 id + 新承诺日 + 当前 version：只更一列，且靠乐观锁兜住并发覆盖
            SalesOrderItem patch = new SalesOrderItem();
            patch.setId(item.getId());
            patch.setVersion(item.getVersion());
            patch.setPromisedDate(line.getPromisedDate());
            if (itemMapper.updateById(patch) == 0) {
                throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, where + "已被他人修改，请刷新后重试");
            }

            SalesPromiseWriteResponse.Item view = new SalesPromiseWriteResponse.Item();
            view.setItemId(item.getId());
            view.setOrderNo(order.getDocNo());
            view.setPromisedDate(line.getPromisedDate());
            LocalDate requestDate = item.getDeliveryDate() != null ? item.getDeliveryDate() : order.getOrderDate();
            view.setDeliveryDate(requestDate);
            view.setLateVsRequest(requestDate == null ? null : line.getPromisedDate().isAfter(requestDate));
            accepted.add(view);
        }

        SalesPromiseWriteResponse resp = new SalesPromiseWriteResponse();
        resp.setAccepted(accepted.size());
        resp.setItems(accepted);
        idem.markSuccess(record, resp);
        return resp;
    }

    /**
     * 形状校验（不看库）：行数、非空、日期、重复行。
     *
     * <p>重复 itemId 直接拒绝：同一行两个承诺日，落库哪一个是随机的，等于让调用方「以为写了两个」。
     */
    private int validateShape(SalesPromiseWriteRequest req) {
        if (req == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请求体不能为空");
        }
        idem.validateKey(req.getIdempotencyKey());
        if (req.getItems() == null || req.getItems().isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "承诺行不能为空");
        }
        if (req.getItems().size() > MAX_LINES) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "单次最多承诺 " + MAX_LINES + " 行，当前 " + req.getItems().size() + " 行");
        }
        Set<Long> seen = new HashSet<>();
        for (int i = 0; i < req.getItems().size(); i++) {
            SalesPromiseWriteRequest.Line line = req.getItems().get(i);
            String where = "第 " + (i + 1) + " 行";
            if (line == null || line.getItemId() == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, where + "缺少 itemId");
            }
            if (line.getPromisedDate() == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, where + "缺少 promisedDate");
            }
            if (!seen.add(line.getItemId())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, where + "的明细 " + line.getItemId() + " 重复出现");
            }
        }
        return req.getItems().size();
    }
}
