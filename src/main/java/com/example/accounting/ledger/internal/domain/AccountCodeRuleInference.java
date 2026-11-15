package com.example.accounting.ledger.internal.domain;

import com.example.accounting.ledger.AccountCodeRule;
import com.example.accounting.shared.web.ApiProblemException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Infers code widths from account structure without reading or changing ledger state. */
public final class AccountCodeRuleInference {
    private AccountCodeRuleInference() {
    }

    public static Result infer(List<Account> parsed, AccountCodeRule currentRule, AccountCodeRule customRule) {
        List<String> warnings = new ArrayList<>();
        if (customRule != null) {
            return new Result(customRule,
                    Map.of("level2", "USER_SPECIFIED", "level3", "USER_SPECIFIED", "level4", "USER_SPECIFIED"),
                    warnings);
        }

        List<String> codes = parsed.stream()
                .map(Account::code)
                .filter(c -> c != null && !c.isBlank())
                .toList();

        for (String code : codes) {
            if (!code.matches("\\d+")) {
                throw problem(422, "ACCOUNT_CODE_RULE_INVALID", "Invalid code rule",
                        "科目编码必须为纯数字，保留前导零：" + code);
            }
        }

        boolean hasExplicitParent = parsed.stream()
                .anyMatch(p -> p.parentCode() != null && !p.parentCode().isBlank());

        Integer w2 = null;
        Integer w3 = null;
        Integer w4 = null;

        if (hasExplicitParent) {
            Set<Integer> l2Widths = new LinkedHashSet<>();
            Set<Integer> l3Widths = new LinkedHashSet<>();
            Set<Integer> l4Widths = new LinkedHashSet<>();

            // Sort accounts by parent code length ascending so Level 2 is processed before Level 3, and Level 3 before Level 4
            List<Account> accountsWithParent = parsed.stream()
                    .filter(p -> p.parentCode() != null && !p.parentCode().isBlank())
                    .sorted(Comparator.comparingInt(p -> p.parentCode().length()))
                    .toList();

            for (Account account : accountsWithParent) {
                String parent = account.parentCode();
                String code = account.code();
                int width = code.length() - parent.length();
                if (width <= 0 || width > 8) {
                    throw problem(422, "ACCOUNT_CODE_RULE_INVALID", "Invalid code rule",
                            "科目 " + code + " 与其上级 " + parent + " 的级长差非法：" + width);
                }
                if (parent.length() == 4) {
                    l2Widths.add(width);
                } else if (l2Widths.size() == 1 && parent.length() == 4 + l2Widths.iterator().next()) {
                    l3Widths.add(width);
                } else if (l2Widths.size() == 1 && l3Widths.size() == 1
                        && parent.length() == 4 + l2Widths.iterator().next() + l3Widths.iterator().next()) {
                    l4Widths.add(width);
                } else {
                    throw problem(422, "ACCOUNT_CODE_RULE_INVALID", "Invalid code rule",
                            "科目 " + code + " 的上级编码长度 " + parent.length() + " 不符合层级规则");
                }
            }

            if (l2Widths.size() > 1 || l3Widths.size() > 1 || l4Widths.size() > 1) {
                throw problem(422, "ACCOUNT_CODE_RULE_INVALID", "Invalid code rule",
                        "同一层级存在混合级长，无法推断统一编码规则");
            }

            if (!l2Widths.isEmpty()) w2 = l2Widths.iterator().next();
            if (!l3Widths.isEmpty()) w3 = l3Widths.iterator().next();
            if (!l4Widths.isEmpty()) w4 = l4Widths.iterator().next();
        } else {
            int[] sortedLengths = codes.stream().mapToInt(String::length).distinct().sorted().toArray();
            if (sortedLengths.length == 0 || sortedLengths[0] != 4) {
                throw problem(422, "ACCOUNT_CODE_RULE_INVALID", "Invalid code rule",
                        "一级科目编码必须为 4 位纯数字");
            }
            if (sortedLengths.length > 4) {
                throw problem(422, "ACCOUNT_CODE_RULE_INVALID", "Invalid code rule",
                        "科目层级超过系统支持的最大 4 层限制，或同一层级级长不一致");
            }
            if (sortedLengths.length >= 2) {
                w2 = sortedLengths[1] - 4;
                if (w2 < 1 || w2 > 8) {
                    throw problem(422, "ACCOUNT_CODE_RULE_INVALID", "Invalid code rule",
                            "二级科目级长非法：" + w2);
                }
            }
            if (sortedLengths.length >= 3) {
                w3 = sortedLengths[2] - sortedLengths[1];
                if (w3 < 1 || w3 > 8) {
                    throw problem(422, "ACCOUNT_CODE_RULE_INVALID", "Invalid code rule",
                            "三级科目级长非法：" + w3);
                }
            }
            if (sortedLengths.length >= 4) {
                w4 = sortedLengths[3] - sortedLengths[2];
                if (w4 < 1 || w4 > 8) {
                    throw problem(422, "ACCOUNT_CODE_RULE_INVALID", "Invalid code rule",
                            "四级科目级长非法：" + w4);
                }
            }
        }

        Map<String, String> sources = new LinkedHashMap<>();
        int finalW2 = w2 != null ? w2 : currentRule.level2Width();
        int finalW3 = w3 != null ? w3 : currentRule.level3Width();
        int finalW4 = w4 != null ? w4 : currentRule.level4Width();

        sources.put("level2", w2 != null ? "OBSERVED" : "LEDGER_DEFAULT");
        sources.put("level3", w3 != null ? "OBSERVED" : "LEDGER_DEFAULT");
        sources.put("level4", w4 != null ? "OBSERVED" : "LEDGER_DEFAULT");

        if (w2 == null) {
            warnings.add("文件未包含二级科目，第二级级长使用默认值 " + finalW2 + "，请确认");
        }
        if (w3 == null) {
            warnings.add("文件未包含三级科目，第三级级长使用默认值 " + finalW3 + "，请确认");
        }
        if (w4 == null) {
            warnings.add("文件未包含四级科目，第四级级长使用默认值 " + finalW4 + "，请确认");
        }

        AccountCodeRule rule = new AccountCodeRule(finalW2, finalW3, finalW4);
        return new Result(rule, sources, warnings);
    }

    private static ApiProblemException problem(int status, String code, String title, String detail) {
        return new ApiProblemException(status, code, title, detail, false);
    }

    public record Account(String code, String parentCode) {
    }

    public record Result(AccountCodeRule rule, Map<String, String> sources, List<String> warnings) {
    }
}
