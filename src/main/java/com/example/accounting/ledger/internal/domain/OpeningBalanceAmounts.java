package com.example.accounting.ledger.internal.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** Rounding/conversion only; the use case validates sides, rate and references before conversion. */
public record OpeningBalanceAmounts(BigDecimal debitOriginal, BigDecimal creditOriginal,
                                    BigDecimal exchangeRate, BigDecimal debitBase, BigDecimal creditBase) {
    public static OpeningBalanceAmounts convert(BigDecimal debit, BigDecimal credit, BigDecimal rate) {
        BigDecimal roundedDebit = debit.setScale(4, RoundingMode.HALF_UP);
        BigDecimal roundedCredit = credit.setScale(4, RoundingMode.HALF_UP);
        BigDecimal roundedRate = rate.setScale(8, RoundingMode.HALF_UP);
        return new OpeningBalanceAmounts(roundedDebit, roundedCredit, roundedRate,
                roundedDebit.multiply(roundedRate).setScale(2, RoundingMode.HALF_UP),
                roundedCredit.multiply(roundedRate).setScale(2, RoundingMode.HALF_UP));
    }
}
