package com.yichen.workflow.support;

import com.yichen.common.spi.ApprovalCallback;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;

/**
 * bizType → 单据侧落地回调（M30）。
 *
 * <p>业务模块实现 {@link ApprovalCallback} 并声明为 Spring Bean 即可自动注册；
 * 缺实现时不是启动失败，而是在流程真正走到终点时抛 10005——这样"接了审批但没实现回调"
 * 会立刻暴露，而不是悄悄把单据卡在 SUBMITTED。</p>
 *
 * <p><b>为什么用 {@link ObjectProvider} 而不是构造注入 {@code List<ApprovalCallback>}</b>：
 * 回调实现类本身依赖各业务 Service，而这些 Service 又依赖 {@code ApprovalEngine}，
 * 引擎再依赖本注册表——构造期直接解析回调列表就构成环：
 * <pre>engine → registry → PurchaseApprovalCallback → PurchaseOrderService → engine</pre>
 * 用 provider 把解析推迟到「第一次真正要用回调时」（即审批到最后一步），那时所有 Bean
 * 都已创建完毕，环自然消失。启动期一律不碰回调列表。</p>
 */
@Component
public class ApprovalCallbackRegistry {

    private final ObjectProvider<ApprovalCallback> provider;

    /** 首次使用时构建，之后只读 */
    private volatile Map<String, ApprovalCallback> callbacks;

    public ApprovalCallbackRegistry(ObjectProvider<ApprovalCallback> provider) {
        this.provider = provider;
    }

    public ApprovalCallback require(String bizType) {
        ApprovalCallback callback = callbacks().get(bizType);
        if (callback == null) {
            throw new IllegalStateException("单据类型 " + bizType + " 未实现 ApprovalCallback");
        }
        return callback;
    }

    public boolean has(String bizType) {
        return callbacks().containsKey(bizType);
    }

    private Map<String, ApprovalCallback> callbacks() {
        Map<String, ApprovalCallback> local = this.callbacks;
        if (local == null) {
            synchronized (this) {
                local = this.callbacks;
                if (local == null) {
                    local = build();
                    this.callbacks = local;
                }
            }
        }
        return local;
    }

    private Map<String, ApprovalCallback> build() {
        Map<String, ApprovalCallback> map = new HashMap<>();
        provider.orderedStream().forEach(callback -> {
            for (String bizType : callback.bizTypes()) {
                ApprovalCallback previous = map.put(bizType, callback);
                if (previous != null) {
                    throw new IllegalStateException("审批回调重复注册：" + bizType);
                }
            }
        });
        return map;
    }
}
