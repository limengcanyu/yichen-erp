package com.yichen.workflow.support;

import com.yichen.common.spi.ApprovalCallback;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * bizType → 单据侧落地回调（M30）。
 *
 * <p>业务模块实现 {@link ApprovalCallback} 并声明为 Spring Bean 即可自动注册；
 * 缺实现时不是启动失败，而是在流程真正走到终点时抛 10005——这样"接了审批但没实现回调"
 * 会立刻暴露，而不是悄悄把单据卡在 SUBMITTED。</p>
 */
@Component
public class ApprovalCallbackRegistry {

    private final Map<String, ApprovalCallback> callbacks = new HashMap<>();

    public ApprovalCallbackRegistry(List<ApprovalCallback> callbackList) {
        for (ApprovalCallback callback : callbackList) {
            ApprovalCallback previous = callbacks.put(callback.bizType(), callback);
            if (previous != null) {
                throw new IllegalStateException("审批回调重复注册：" + callback.bizType());
            }
        }
    }

    public ApprovalCallback require(String bizType) {
        ApprovalCallback callback = callbacks.get(bizType);
        if (callback == null) {
            throw new IllegalStateException("单据类型 " + bizType + " 未实现 ApprovalCallback");
        }
        return callback;
    }

    public boolean has(String bizType) {
        return callbacks.containsKey(bizType);
    }
}
