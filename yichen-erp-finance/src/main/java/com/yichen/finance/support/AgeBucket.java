package com.yichen.finance.support;

/**
 * 账龄分档（M82）：全项目一套边界，与账龄表（{@code AgingService}）对齐。
 *
 * <p><b>边界含上界</b>：30 落 {@code 0-30}、31 落 {@code 31-60}、90 落 {@code 61-90}、91 落 {@code 90+}。
 * 新增报表时直接用 {@link #bucketOf(int)}，不要再写一套 15/45/75 之类的分档——
 * 同一个「挂了多少天」在两张报表里落进不同档，用户会认为系统算错了。</p>
 *
 * <p>M82 建立本类时<b>没有回改</b> {@code AgingService}（它把金额直接累进 DTO 的四个字段），
 * 后续若动账龄表再统一收敛到这里。</p>
 */
public final class AgeBucket {

    public static final String B_0_30 = "0-30";
    public static final String B_31_60 = "31-60";
    public static final String B_61_90 = "61-90";
    public static final String B_90_PLUS = "90+";

    /** 长期挂账门槛：账龄 > 90 天（即 91 天起）标记 {@code AGED} */
    public static final int AGED_THRESHOLD = 90;

    private AgeBucket() {
    }

    /** 账龄天数为负（单据日期晚于基准日）时按 0 处理：未达查询已带日期上界，正常不会出现 */
    public static String bucketOf(int ageDays) {
        if (ageDays <= 30) {
            return B_0_30;
        }
        if (ageDays <= 60) {
            return B_31_60;
        }
        if (ageDays <= 90) {
            return B_61_90;
        }
        return B_90_PLUS;
    }

    public static boolean aged(int ageDays) {
        return ageDays > AGED_THRESHOLD;
    }
}
