package com.example.accounting.ledger.internal.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.example.accounting.ledger.AccountCodeRule;
import com.example.accounting.ledger.AccountingStandardCatalog;
import com.example.accounting.ledger.LedgerResponses;
import com.example.accounting.ledger.internal.application.AccountImportPreflight.Format;
import com.example.accounting.ledger.internal.application.AccountImportPreflight.Mode;
import com.example.accounting.ledger.internal.application.AccountImportPreflight.Row;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class AccountImportPreflightTest {
    private static final String KEY = "ASSET.TEST";
    private final AccountingStandardCatalog standards = mock(AccountingStandardCatalog.class);
    private final LedgerResponses.Ledger ledger = mock(LedgerResponses.Ledger.class);
    private final AccountImportPreflight preflight = new AccountImportPreflight(standards);

    AccountImportPreflightTest() {
        when(ledger.accountingStandardCode()).thenReturn("SME");
        when(ledger.accountingStandardVersion()).thenReturn("2011-17");
        when(standards.packageAccountKey(anyString(), anyString(), anyString())).thenReturn(Optional.empty());
        when(standards.legacyCodeMatches(anyString(), anyString(), anyString())).thenReturn(List.of());
    }

    @Test
    void overwriteInheritsAttributesAndReportClassificationFromFileParent() {
        when(standards.packageAccountKey("SME", "2011-17", "1002")).thenReturn(Optional.of(KEY));
        Row parent = row("1002", "Root");
        Row child = row("100201", "Child");
        child.cleaned().put("category", "");
        child.cleaned().put("normalBalance", "");

        validate(Format.KINGDEE, Mode.OVERWRITE, List.of(child, parent), Map.of());

        assertThat(child.cleaned()).containsEntry("category", "CURRENT_ASSET")
                .containsEntry("normalBalance", "DEBIT").containsEntry("standardAccountKey", KEY);
        assertThat(child.issues()).isEmpty();
        assertThat(parent.issues()).isEmpty();
    }

    @Test
    void appendRejectsExistingCodeWithoutChangingItsClassification() {
        Row account = row("1002", "New name");
        validate(Format.KINGDEE, Mode.APPEND, List.of(account), Map.of("1002", existing(false)));

        assertThat(account.issues()).containsExactly("ERROR:CODE_EXISTS");
        assertThat(account.cleaned()).containsEntry("standardAccountKey", KEY);
    }

    @Test
    void comparesSiblingNamesAfterTrimming() {
        Row first = row("100201", "Child");
        Row second = row("100202", "  Child  ");
        validate(Format.KINGDEE, Mode.APPEND, List.of(first, second), Map.of("1002", existing(false)));

        assertThat(first.issues()).isEmpty();
        assertThat(second.issues()).containsExactly("ERROR:SAME_NAME_EXISTS");
    }

    @Test
    void rejectsConvertingAUsedAccountIntoAParent() {
        Row account = row("100201", "Child");
        validate(Format.KINGDEE, Mode.APPEND, List.of(account), Map.of("1002", existing(true)));

        assertThat(account.issues()).containsExactly("ERROR:USED_ACCOUNT_CANNOT_BECOME_PARENT");
    }

    @Test
    void standardFileReportsClassificationConflictInsteadOfOverwritingTheInput() {
        Row account = row("100201", "Child");
        account.cleaned().put("standardAccountKey", "ASSET.OTHER");
        validate(Format.STANDARD, Mode.APPEND, List.of(account), Map.of("1002", existing(false)));

        assertThat(account.issues()).containsExactly("ERROR:STANDARD_ACCOUNT_KEY_CONFLICT");
        assertThat(account.cleaned()).containsEntry("standardAccountKey", "ASSET.OTHER");
    }

    @Test
    void keepsValidationIssueOrderForInvalidAttributesAndMissingUnit() {
        Row account = row("100201", "Child");
        account.cleaned().put("category", "BAD");
        account.cleaned().put("normalBalance", "BAD");
        account.cleaned().put("status", "BAD");
        account.cleaned().put("quantityEnabled", "TRUE");
        validate(Format.KINGDEE, Mode.APPEND, List.of(account), Map.of("1002", existing(false)));

        assertThat(account.issues()).containsExactly("ERROR:INVALID_CATEGORY", "ERROR:INVALID_NORMAL_BALANCE",
                "ERROR:INVALID_STATUS", "ERROR:UNIT_REQUIRED", "ERROR:CATEGORY_PARENT_MISMATCH");
    }

    @Test
    void marksEveryOccurrenceOfADuplicateCode() {
        List<Row> accounts = List.of(row("100201", "First"), row("100201", "Second"));
        validate(Format.KINGDEE, Mode.APPEND, accounts, Map.of("1002", existing(false)));

        assertThat(accounts).allSatisfy(account ->
                assertThat(account.issues()).containsExactly("ERROR:DUPLICATE_CODE"));
    }

    private void validate(Format format, Mode mode, List<Row> accounts, Map<String, LedgerResponses.Account> existing) {
        preflight.validate(format, ledger, AccountCodeRule.DEFAULT, accounts, mode, existing);
    }

    private LedgerResponses.Account existing(boolean used) {
        var account = mock(LedgerResponses.Account.class);
        when(account.id()).thenReturn(UUID.randomUUID());
        when(account.code()).thenReturn("1002");
        when(account.name()).thenReturn("Existing root");
        when(account.category()).thenReturn("CURRENT_ASSET");
        when(account.standardAccountKey()).thenReturn(KEY);
        when(account.hasBusinessUsage()).thenReturn(used);
        return account;
    }

    private Row row(String code, String name) {
        var values = new LinkedHashMap<String, String>();
        values.putAll(Map.of("name", name, "parentCode", "", "category", "CURRENT_ASSET", "normalBalance", "DEBIT",
                "status", "ACTIVE", "quantityEnabled", "false", "unitName", "", "standardAccountKey", ""));
        return new Row(code, values, new ArrayList<>());
    }
}
