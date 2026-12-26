package com.yichen.finance.export;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * 导出接口的统一下载响应（M92）。
 *
 * <p>为什么不用 {@code Result<byte[]>} 包一层：文件要以二进制原样落盘，包成 JSON 会多一层 base64。
 * 项目里没有 {@code ResponseBodyAdvice}，所以 {@code ResponseEntity<byte[]>} 会原样输出。
 *
 * <p>文件名必须用 {@link ContentDisposition#attachment()} 构造：它会同时给出 ASCII 兜底与
 * {@code filename*=UTF-8''<pct-encoded>}，手拼容易把空格编成 {@code +}（URL 语义里 {@code +} 是空格）。
 */
public final class ExcelResponse {

    public static final MediaType XLSX = MediaType.parseMediaType(
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");

    private ExcelResponse() {
    }

    public static ResponseEntity<byte[]> of(byte[] bytes, String filename) {
        String disposition = ContentDisposition.attachment()
                .filename(filename, StandardCharsets.UTF_8)
                .build()
                .toString();
        return ResponseEntity.ok()
                .contentType(XLSX)
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition)
                .contentLength(bytes.length)
                .body(bytes);
    }

    /** 给文件名拼日期段：{@code 明细账_1405_2026-01-01_2026-12-26.xlsx}。 */
    public static String filename(String... parts) {
        StringBuilder sb = new StringBuilder();
        for (String part : parts) {
            if (part == null || part.isBlank()) {
                continue;
            }
            if (!sb.isEmpty()) {
                sb.append('_');
            }
            sb.append(part.replace(' ', '_'));
        }
        sb.append(".xlsx");
        return sb.toString();
    }

    /** 供测试断言：把若干 {@link ExportSheet} 直接打包成下载响应。 */
    public static ResponseEntity<byte[]> of(List<ExportSheet> sheets, String filename) {
        return of(ExcelExporter.write(sheets.toArray(new ExportSheet[0])), filename);
    }
}
