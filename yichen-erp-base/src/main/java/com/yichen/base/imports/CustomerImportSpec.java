package com.yichen.base.imports;

import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.service.CustomerService;
import com.yichen.common.spi.UserDisplayPort;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 客户导入声明（M93 设计 §5.2，12 列 / 2 列必填）。
 *
 * <p>「归属业务员」填<b>登录名</b>而不是 id：用户手上只有人名单，没有 {@code sys_user.id}。
 * 翻译用 {@link UserDisplayPort#idsByUsernames}（M93 给 SPI 新加的方法），
 * <b>注入用 {@link ObjectProvider} 懒取</b>——坑 65：查不到用户组件时风控类校验应当放行，不能拦客户维护。
 */
@Component
public class CustomerImportSpec implements ImportSpec<BaseCustomer> {

    /** 超额动作：中文别名 → 代码值 */
    private static final Map<String, String> CREDIT_CHECK = new LinkedHashMap<>();

    static {
        CREDIT_CHECK.put("提示", "WARN");
        CREDIT_CHECK.put("拒绝", "BLOCK");
    }

    private static final List<ImportColumn> COLUMNS = List.of(
            ImportColumn.text("客户编码", true, "租户内唯一，最长 64 字符", "C-001"),
            ImportColumn.text("客户名称", true, "最长 128 字符", "南阳天一机械"),
            ImportColumn.text("联系人", false, "最长 64 字符", "张三"),
            ImportColumn.text("电话", false, "最长 32 字符", "13800000000"),
            ImportColumn.text("邮箱", false, "最长 128 字符", "zhangsan@example.com"),
            ImportColumn.text("地址", false, "最长 256 字符", "河南省南阳市宛城区"),
            ImportColumn.money("信用额度", "≥0；空 = 0（0 表示不控额度）", "100000"),
            ImportColumn.integer("账期(天)", "0~365；空 = 30（0 表示现结）", "30"),
            ImportColumn.text("超额动作", false, "提示 / 拒绝；空 = 拒绝", "拒绝"),
            ImportColumn.integer("逾期阻断(天)", "0~365；空 = 0", "15"),
            ImportColumn.text("归属业务员", false, "填登录名（sys_user.username），必须已存在", "zhangsan"),
            ImportColumn.text("备注", false, "最长 500 字符", ""));

    private final CustomerService customerService;
    private final ObjectProvider<UserDisplayPort> userPortProvider;

    public CustomerImportSpec(CustomerService customerService,
                              ObjectProvider<UserDisplayPort> userPortProvider) {
        this.customerService = customerService;
        this.userPortProvider = userPortProvider;
    }

    @Override
    public String name() {
        return "客户";
    }

    @Override
    public String codeHeader() {
        return "客户编码";
    }

    @Override
    public List<ImportColumn> columns() {
        return COLUMNS;
    }

    @Override
    public ImportContext prefetch(List<ImportRow> rows) {
        Set<String> usernames = new LinkedHashSet<>();
        for (ImportRow row : rows) {
            String username = row.get("归属业务员");
            if (username != null) {
                usernames.add(username);
            }
        }
        if (usernames.isEmpty()) {
            return new CustomerContext(Map.of(), true);
        }
        UserDisplayPort port = userPortProvider.orderedStream().findFirst().orElse(null);
        if (port == null) {
            // 没有用户组件时不翻译，也不拦——由 map 阶段跳过该列（坑 65：查不到就放行）
            return new CustomerContext(Map.of(), false);
        }
        return new CustomerContext(port.idsByUsernames(usernames), true);
    }

    @Override
    public BaseCustomer map(ImportRow row, ImportContext ctx) {
        BaseCustomer c = new BaseCustomer();
        c.setCode(row.get("客户编码"));
        c.setName(row.get("客户名称"));
        c.setContact(row.get("联系人"));
        c.setPhone(row.get("电话"));
        c.setEmail(row.get("邮箱"));
        c.setAddress(row.get("地址"));
        c.setCreditLimit(ImportChecks.orZero(row.decimal("信用额度", 4)));
        Integer days = row.integer("账期(天)");
        c.setCreditDays(days == null ? 30 : days);
        c.setCreditCheck(row.enumValue("超额动作", CREDIT_CHECK, "BLOCK"));
        Integer overdue = row.integer("逾期阻断(天)");
        c.setCreditOverdueDays(overdue == null ? 0 : overdue);

        String username = row.get("归属业务员");
        if (username != null) {
            CustomerContext ctx0 = (CustomerContext) ctx;
            if (!ctx0.resolved()) {
                // 用户组件不可用：整列跳过，不报「业务员不存在」——那是把「查不到」当成「业务不能做」
                c.setSalesmanId(null);
            } else {
                Long id = ctx0.userIdByUsername().get(username);
                if (id == null) {
                    throw RowError.of(row, "归属业务员", "登录名「" + username + "」不存在");
                }
                c.setSalesmanId(id);
            }
        }
        c.setRemark(row.get("备注"));
        c.setStatus("ENABLED");
        return c;
    }

    @Override
    public List<String> checkFields(BaseCustomer c) {
        List<String> issues = new ArrayList<>(customerService.checkFields(c));
        ImportChecks.length(issues, "客户编码", c.getCode(), 64);
        ImportChecks.length(issues, "客户名称", c.getName(), 128);
        ImportChecks.length(issues, "联系人", c.getContact(), 64);
        ImportChecks.length(issues, "电话", c.getPhone(), 32);
        ImportChecks.length(issues, "邮箱", c.getEmail(), 128);
        ImportChecks.length(issues, "地址", c.getAddress(), 256);
        ImportChecks.length(issues, "备注", c.getRemark(), 500);
        ImportChecks.nonNegative(issues, "信用额度", c.getCreditLimit());
        ImportChecks.range(issues, "账期(天)", c.getCreditDays(), 0, 365);
        ImportChecks.range(issues, "逾期阻断(天)", c.getCreditOverdueDays(), 0, 365);
        return issues;
    }

    @Override
    public void insert(BaseCustomer entity) {
        customerService.insertAfterBatchCheck(entity);
    }

    @Override
    public Set<String> existingCodes(Collection<String> codes) {
        return customerService.existingCodes(codes);
    }

    /**
     * 预取结果：登录名 → 用户 id。
     *
     * <p>{@code resolved} 必须区分「翻译过但一个都没查到」与「用户组件不可用」——
     * 前者要报「登录名不存在」，后者要放行（坑 65）。只看 {@code userIdByUsername.isEmpty()}
     * 会把「文件里全是错登录名」误判成「组件不可用」，结果是错行静默通过。
     */
    public record CustomerContext(Map<String, Long> userIdByUsername, boolean resolved) implements ImportContext {
    }
}
