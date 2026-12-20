package com.yichen.workflow.support;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 由步骤链拼极简 BPMN（M30 §5.4）。
 *
 * <p>只用 `startEvent → userTask(candidateGroups) × N → endEvent`，不设 assignee（或签：同角色任一人审
 * 即生效），不用网关、不用边界事件。<b>不要改为引入 BPMN 建模库</b>——拼接百来行字符串换来的是
 * 一个用户永远看不到的 XML，引依赖只会让升级 Flowable 时多一处要跟。</p>
 */
public final class BpmnBuilder {

    /** 步骤名/流程名会进 XML 属性或文本，必须转义，否则名字里一个 & 就让部署失败 */
    private static final Pattern XML_SPECIAL = Pattern.compile("[&<>\"']");

    private BpmnBuilder() {
    }

    /**
     * @param key        流程定义 key（调用方保证同一步骤链算出同一个 key）
     * @param name       流程名，如「采购订单审批」
     * @param stepNames  各步骤显示名
     * @param roleCodes  各步骤对应角色 code，与 stepNames 等长
     */
    public static String build(String key, String name, List<String> stepNames, List<String> roleCodes) {
        if (stepNames.isEmpty() || stepNames.size() != roleCodes.size()) {
            throw new IllegalArgumentException("步骤名与角色数必须一致且非空");
        }
        StringBuilder xml = new StringBuilder(1024);
        xml.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
                .append("<definitions xmlns=\"http://www.omg.org/spec/BPMN/20100524/MODEL\"\n")
                .append("             xmlns:flowable=\"http://flowable.org/bpmn\"\n")
                .append("             targetNamespace=\"http://yichen.com/approval\">\n")
                .append("  <process id=\"").append(escape(key)).append("\" name=\"").append(escape(name))
                .append("\" isExecutable=\"true\">\n")
                .append("    <startEvent id=\"start\"/>\n")
                .append("    <sequenceFlow id=\"f0\" sourceRef=\"start\" targetRef=\"t1\"/>\n");

        for (int i = 0; i < stepNames.size(); i++) {
            int no = i + 1;
            xml.append("    <userTask id=\"t").append(no).append("\" name=\"").append(escape(stepNames.get(i)))
                    .append("\" flowable:candidateGroups=\"").append(escape(roleCodes.get(i)))
                    .append("\"/>\n");
            xml.append("    <sequenceFlow id=\"f").append(no).append("\" sourceRef=\"t").append(no)
                    .append("\" targetRef=\"").append(no == stepNames.size() ? "end" : "t" + (no + 1))
                    .append("\"/>\n");
        }

        xml.append("    <endEvent id=\"end\"/>\n")
                .append("  </process>\n")
                .append("</definitions>\n");
        return xml.toString();
    }

    private static String escape(String raw) {
        if (raw == null) {
            return "";
        }
        Matcher m = XML_SPECIAL.matcher(raw);
        StringBuilder sb = new StringBuilder(raw.length() + 8);
        while (m.find()) {
            String rep = switch (m.group()) {
                case "&" -> "&amp;";
                case "<" -> "&lt;";
                case ">" -> "&gt;";
                case "\"" -> "&quot;";
                default -> "&apos;";
            };
            m.appendReplacement(sb, Matcher.quoteReplacement(rep));
        }
        m.appendTail(sb);
        return sb.toString();
    }
}
