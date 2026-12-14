package com.yichen.system.dto;

import lombok.Data;

/**
 * 用户界面偏好更新请求。
 * 三项均可只传其一（null 表示不改），便于前端单项切换时只提交变化项。
 */
@Data
public class UserPreferenceRequest {

    /** 配色主题：forest / indigo / teal / amber / violet / wine / cyan / dark */
    private String theme;

    /** 信息密度：compact / standard / loose */
    private String density;

    /** 圆角风格：sharp / standard / round */
    private String radius;
}
