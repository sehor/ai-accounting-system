package com.example.accounting.ledger.internal.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.accounting.ledger.AccountCodeRule;
import com.example.accounting.ledger.internal.domain.AccountCodeRuleInference.Account;
import com.example.accounting.shared.web.ApiProblemException;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class AccountCodeRuleInferenceTest {

    @Test
    void userSpecifiedWidthsTakePrecedenceWithoutInspectingRows() {
        var rule = new AccountCodeRule(3, 4, 5);
        var result = AccountCodeRuleInference.infer(null, null, rule);

        assertThat(result.rule()).isEqualTo(rule);
        assertThat(result.sources()).containsEntry("level2", "USER_SPECIFIED")
                .containsEntry("level3", "USER_SPECIFIED").containsEntry("level4", "USER_SPECIFIED");
        assertThat(result.warnings()).isEmpty();
    }

    @Test
    void missingLevelsKeepLedgerDefaultsAndWarnings() {
        var current = new AccountCodeRule(3, 4, 5);
        var result = AccountCodeRuleInference.infer(List.of(new Account("1002", null)), current, null);

        assertThat(result.rule()).isEqualTo(current);
        assertThat(result.sources().values()).containsOnly("LEDGER_DEFAULT");
        assertThat(result.warnings()).containsExactly(
                "文件未包含二级科目，第二级级长使用默认值 3，请确认",
                "文件未包含三级科目，第三级级长使用默认值 4，请确认",
                "文件未包含四级科目，第四级级长使用默认值 5，请确认");
    }

    @Test
    void observesFourLevelsWithoutLosingLeadingZeros() {
        var result = AccountCodeRuleInference.infer(List.of(
                new Account("0001", ""), new Account("0001001", ""),
                new Account("000100101", ""), new Account("0001001011", "")), AccountCodeRule.DEFAULT, null);

        assertThat(result.rule()).isEqualTo(new AccountCodeRule(3, 2, 1));
        assertThat(result.sources().values()).containsOnly("OBSERVED");
        assertThat(result.warnings()).isEmpty();
    }

    @Test
    void explicitParentsAreProcessedInHierarchyOrder() {
        var result = AccountCodeRuleInference.infer(List.of(
                new Account("100200101", "1002001"), new Account("1002001", "1002")),
                AccountCodeRule.DEFAULT, null);

        assertThat(result.rule()).isEqualTo(new AccountCodeRule(3, 2, 2));
        assertThat(result.sources()).containsEntry("level2", "OBSERVED")
                .containsEntry("level3", "OBSERVED").containsEntry("level4", "LEDGER_DEFAULT");
        assertThat(result.warnings()).containsExactly("文件未包含四级科目，第四级级长使用默认值 2，请确认");
    }

    @Test
    void rejectsMixedWidthsWithinAnExplicitLevel() {
        assertInvalid(List.of(new Account("100201", "1002"), new Account("1001001", "1001")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "100201", "1002,10A201", "1002,1002000000000",
            "1002,100201,10020101,1002010101,100201010101"})
    void rejectsInvalidImplicitHierarchy(String codes) {
        assertInvalid(Arrays.stream(codes.split(",")).map(code -> new Account(code, "")).toList());
    }

    private void assertInvalid(List<Account> accounts) {
        assertThatThrownBy(() -> AccountCodeRuleInference.infer(accounts, AccountCodeRule.DEFAULT, null))
                .isInstanceOfSatisfying(ApiProblemException.class,
                        error -> assertThat(error.code()).isEqualTo("ACCOUNT_CODE_RULE_INVALID"));
    }
}
