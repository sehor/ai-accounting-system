package com.example.accounting.ledger.internal.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class OpeningBalanceAmountsTest {
    @ParameterizedTest
    @CsvSource({
        "0.00495, 1, 0.0050, 1.00000000, 0.01",
        "-0.00495, 1, -0.0050, 1.00000000, -0.01",
        "1.23445, 1.000000006, 1.2345, 1.00000001, 1.23",
        "600000, 1.000000006, 600000.0000, 1.00000001, 600000.01"
    })
    void roundsOriginalAndRateBeforeMultiplication(String amount, String rate, String original, String roundedRate, String base) {
        var debit = OpeningBalanceAmounts.convert(new BigDecimal(amount), BigDecimal.ZERO, new BigDecimal(rate));
        var credit = OpeningBalanceAmounts.convert(BigDecimal.ZERO, new BigDecimal(amount), new BigDecimal(rate));
        assertThat(debit.debitOriginal().toPlainString()).isEqualTo(original);
        assertThat(debit.exchangeRate().toPlainString()).isEqualTo(roundedRate);
        assertThat(debit.debitBase().toPlainString()).isEqualTo(base);
        assertThat(credit.creditOriginal()).isEqualTo(debit.debitOriginal());
        assertThat(credit.creditBase()).isEqualTo(debit.debitBase());
        assertThat(debit.creditBase().toPlainString()).isEqualTo("0.00");
        assertThat(credit.debitBase().toPlainString()).isEqualTo("0.00");
    }
}
