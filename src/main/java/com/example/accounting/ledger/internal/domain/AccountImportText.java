package com.example.accounting.ledger.internal.domain;

import java.text.Normalizer;
import java.util.Locale;
import java.util.Set;

/** Text normalization shared by workbook parsing and account import validation. */
public final class AccountImportText {
    private AccountImportText() {
    }

    public static String clean(String value) {
        return Normalizer.normalize(value == null ? "" : value, Normalizer.Form.NFKC).trim();
    }

    public static String trimName(String value) {
        return value == null ? "" : value.strip();
    }

    public static String cleanCode(String value) {
        return clean(value).replace(" ", "").replace(".", "").replace("-", "");
    }

    public static boolean bool(String value) {
        return Set.of("TRUE", "1", "Y", "YES", "是", "启用")
                .contains(clean(value).toUpperCase(Locale.ROOT));
    }
}
