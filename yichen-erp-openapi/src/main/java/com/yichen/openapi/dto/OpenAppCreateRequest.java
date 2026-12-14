package com.yichen.openapi.dto;

import lombok.Data;

import java.util.List;

@Data
public class OpenAppCreateRequest {
    private String name;
    private List<String> scopes;
    private String remark;
}
