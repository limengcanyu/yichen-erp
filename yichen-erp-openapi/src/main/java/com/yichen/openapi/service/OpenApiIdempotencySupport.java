package com.yichen.openapi.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.openapi.entity.SysOpenIdempotency;
import com.yichen.openapi.mapper.SysOpenIdempotencyMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.regex.Pattern;

/**
 * 开放平台写请求幂等支撑（M15 从 {@link OpenApiWriteService} 抽出）。
 *
 * <p>抽出来的原因是写接口已经有三个（入库/出库/请购）再加质量放行，幂等逻辑复制第二份就变成
 * 两套实现，改一处漏一处。语义与原来完全一致：
 * <ul>
 *   <li>同 appKey + idemKey + 同请求指纹：SUCCESS 直接回放缓存结果，PROCESSING 抛 40002 让客户端重试；</li>
 *   <li>同 appKey + idemKey + 不同请求指纹：抛 40001，防止幂等键被挪作他用；</li>
 *   <li>首次请求：插入 PROCESSING 记录，唯一索引冲突也按 40002 处理（并发双写）。</li>
 * </ul>
 *
 * <p>幂等记录必须与业务变动在同一事务：业务失败时记录一并回滚，客户端可用同一个键重试。
 * 所以这里的方法**不加 @Transactional**，由调用方的写方法统一控制事务边界。
 */
@Component
@RequiredArgsConstructor
public class OpenApiIdempotencySupport {

    /** 幂等键合法字符：4-128 位字母数字及 _.:- */
    public static final Pattern IDEM_PATTERN = Pattern.compile("^[A-Za-z0-9_.:-]{4,128}$");

    public static final String STATUS_PROCESSING = "PROCESSING";
    public static final String STATUS_SUCCESS = "SUCCESS";

    private final SysOpenIdempotencyMapper idemMapper;
    private final ObjectMapper objectMapper;

    /** 开放平台认证上下文校验：签名过滤器必须已经把 appKey 与 bodyHash 注入请求属性 */
    public void requireContext(String appKey, String requestHash) {
        if (!StringUtils.hasText(appKey) || !StringUtils.hasText(requestHash)) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "缺少开放平台认证上下文");
        }
    }

    public void validateKey(String idemKey) {
        if (!StringUtils.hasText(idemKey) || !IDEM_PATTERN.matcher(idemKey).matches()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "幂等键不合法（4-128 位字母数字及 _.:-）");
        }
    }

    /**
     * 开启一次幂等处理。
     *
     * @param docNo 业务单号。入库/出库在开启时就能定号（MI/MO 由开放平台自己发），传进来；
     *              质量放行的单号由库存模块发，此时还拿不到，传 null，成功后再 {@code setDocNo}
     * @param remark 请求摘要（外部单号 / 质量结论等），落库后便于在库里直接看出这条幂等记录做了什么
     * @return 已有 SUCCESS 记录（调用方用 {@link #cachedAs} 回放），否则返回新建的 PROCESSING 记录
     */
    public SysOpenIdempotency begin(String api, String appKey, String idemKey, String requestHash,
                                    String docNo, String remark) {
        SysOpenIdempotency exists = idemMapper.selectOne(new LambdaQueryWrapper<SysOpenIdempotency>()
                .eq(SysOpenIdempotency::getAppKey, appKey)
                .eq(SysOpenIdempotency::getIdemKey, idemKey)
                .last("LIMIT 1"));
        if (exists != null) {
            if (!requestHash.equals(exists.getRequestHash())) {
                throw new BusinessException(ErrorCode.IDEMPOTENCY_CONFLICT, "幂等键已用于不同的请求内容");
            }
            if (STATUS_SUCCESS.equals(exists.getStatus())) {
                return exists;
            }
            throw new BusinessException(ErrorCode.IDEMPOTENCY_PROCESSING, "相同幂等键请求正在处理中，请稍后重试");
        }

        SysOpenIdempotency record = new SysOpenIdempotency();
        record.setAppKey(appKey);
        record.setIdemKey(idemKey);
        record.setApi(api);
        record.setRequestHash(requestHash);
        record.setDocNo(docNo);
        record.setRemark(remark);
        record.setStatus(STATUS_PROCESSING);
        try {
            idemMapper.insert(record);
        } catch (DuplicateKeyException e) {
            throw new BusinessException(ErrorCode.IDEMPOTENCY_PROCESSING, "相同幂等键请求正在处理中，请稍后重试");
        }
        return record;
    }

    /** 是否是命中的历史成功结果（调用方据此回放响应，不再动业务数据） */
    public boolean isReplay(SysOpenIdempotency record) {
        return STATUS_SUCCESS.equals(record.getStatus());
    }

    /** 回放缓存响应；反序列化失败说明缓存坏了，报系统错误比返回半截数据安全 */
    public <T> T cachedAs(SysOpenIdempotency record, Class<T> type) {
        try {
            return objectMapper.readValue(record.getResponseJson(), type);
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "幂等结果反序列化失败");
        }
    }

    /** 业务成功：置 SUCCESS 并缓存响应。record.docNo 由调用方在此之前 set 好 */
    public void markSuccess(SysOpenIdempotency record, Object response) {
        String json;
        try {
            json = objectMapper.writeValueAsString(response);
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "幂等结果序列化失败");
        }
        record.setStatus(STATUS_SUCCESS);
        record.setResponseJson(json);
        idemMapper.updateById(record);
    }

    /**
     * 按单号前缀取下一个流水号（含已删除行，避免删记录后回退撞唯一索引）。
     * 目前用于入库 MI / 出库 MO —— 这两类单号在开放平台侧自己发，不对应 ERP 单据。
     */
    public String nextDocNo(String prefix) {
        SysOpenIdempotency max = idemMapper.selectOne(new LambdaQueryWrapper<SysOpenIdempotency>()
                .likeRight(SysOpenIdempotency::getDocNo, prefix)
                .orderByDesc(SysOpenIdempotency::getDocNo)
                .last("LIMIT 1"));
        int seq = 1;
        if (max != null && max.getDocNo() != null && max.getDocNo().length() > prefix.length()) {
            try {
                seq = Integer.parseInt(max.getDocNo().substring(prefix.length())) + 1;
            } catch (NumberFormatException ignored) {
                // 历史单号格式异常时不阻断，从 1 重新取
            }
        }
        return prefix + String.format("%03d", seq);
    }
}
