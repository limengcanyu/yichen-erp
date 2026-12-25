package com.yichen.finance.entity;

/**
 * 催收方式（M85）。
 *
 * <p>固定 6 项而不做主数据表：催收方式没有配置价值，且一旦可配就会出现
 * 「电话」/「打电话」/「PHONE」三种写法，报表按方式分组立刻失效。
 * 这是与「对标 SAP/Oracle」不冲突的取舍——它们的方式表主要服务于多渠道自动催收，
 * 而本设计明确不做自动催收（设计文档 §2.2）。
 */
public enum CollectionMethod {

    PHONE("电话"),
    VISIT("上门"),
    WECHAT("微信"),
    EMAIL("邮件"),
    LETTER("函件"),
    OTHER("其他");

    private final String label;

    CollectionMethod(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }

    /** 校验并归一化；不合法返回 null（由调用方决定报什么错） */
    public static CollectionMethod of(String code) {
        if (code == null) return null;
        for (CollectionMethod m : values()) {
            if (m.name().equalsIgnoreCase(code.trim())) return m;
        }
        return null;
    }
}
