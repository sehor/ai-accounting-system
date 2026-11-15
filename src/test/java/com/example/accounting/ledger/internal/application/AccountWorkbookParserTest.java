package com.example.accounting.ledger.internal.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.accounting.ledger.internal.application.AccountWorkbookParser.Format;
import com.example.accounting.shared.json.ApplicationJsonConfiguration;
import com.example.accounting.shared.web.ApiProblemException;
import java.io.ByteArrayOutputStream;
import java.util.List;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class AccountWorkbookParserTest {
    private final AccountWorkbookParser parser =
            new AccountWorkbookParser(ApplicationJsonConfiguration.newMapper());

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void readsNativeKingdeeAndKeepsRawValues(boolean xls) throws Exception {
        try (Workbook workbook = xls ? new HSSFWorkbook() : new XSSFWorkbook()) {
            Sheet sheet = nativeSheet(workbook);
            var row = sheet.createRow(1);
            row.createCell(0).setCellValue("１００２－０２");
            row.createCell(1).setCellValue("  名称Ａ  ");
            row.createCell(2).setCellValue("流动资产");
            row.createCell(3).setCellValue("借");

            assertThat(parser.parse(bytes(workbook), Format.KINGDEE)).singleElement().satisfies(account -> {
                assertThat(account.code()).isEqualTo("100202");
                assertThat(account.raw()).containsEntry("编码", "１００２－０２");
                assertThat(account.cleaned()).containsEntry("name", "名称Ａ")
                        .containsEntry("category", "CURRENT_ASSET").containsEntry("normalBalance", "DEBIT");
                assertThat(account.issues()).isEmpty();
                // Preflight enriches these values and issues after structural parsing.
                account.cleaned().put("standardAccountKey", "resolved");
                account.issues().add("preflight");
            });
        }
    }

    @Test
    void readsStandardDimensionBindingsWithoutAccessingLedgerState() throws Exception {
        try (var workbook = new XSSFWorkbook()) {
            Sheet accounts = workbook.createSheet("Accounts");
            row(accounts, 0, AccountWorkbookParser.STANDARD_HEADERS);
            row(accounts, 1, List.of("100202", "Child", "1002", "CURRENT_ASSET", "DEBIT", "ACTIVE",
                    "false", "", "false", "", ""));
            Sheet metadata = workbook.createSheet("Metadata");
            row(metadata, 0, List.of("Key", "Value"));
            row(metadata, 1, List.of("FormatVersion", "ACCOUNT-EXCHANGE/1"));
            Sheet types = workbook.createSheet("DimensionTypes");
            row(types, 0, List.of("Code", "Name"));
            row(types, 1, List.of("PROJECT", "Project"));
            Sheet bindings = workbook.createSheet("AccountDimensions");
            row(bindings, 0, List.of("AccountCode", "DimensionTypeCode", "Required"));
            row(bindings, 1, List.of("100202", "PROJECT", "是"));

            var account = parser.parse(bytes(workbook), Format.STANDARD).getFirst();
            assertThat(account.cleaned()).containsEntry("dimensionTypes", "[{\"code\":\"PROJECT\",\"name\":\"Project\"}]")
                    .containsEntry("dimensionRequirements", "[{\"code\":\"PROJECT\",\"required\":true}]");
        }
    }

    @Test
    void rejectsFormulaCellsBeforePreflight() throws Exception {
        try (var workbook = new XSSFWorkbook()) {
            nativeSheet(workbook).createRow(1).createCell(0).setCellFormula("100202");
            assertInvalid(bytes(workbook), Format.KINGDEE);
        }
    }

    @Test
    void rejectsMissingStandardControlSheets() throws Exception {
        try (var workbook = new XSSFWorkbook()) {
            row(workbook.createSheet("Accounts"), 0, AccountWorkbookParser.STANDARD_HEADERS);
            assertInvalid(bytes(workbook), Format.STANDARD);
        }
    }

    @Test
    void rejectsOverlongCellText() throws Exception {
        try (var workbook = new XSSFWorkbook()) {
            var sheet = nativeSheet(workbook);
            sheet.createRow(1).createCell(1).setCellValue("x".repeat(2001));
            assertInvalid(bytes(workbook), Format.KINGDEE);
        }
    }

    @Test
    void translatesMalformedWorkbookToTheExistingProblemCode() {
        assertInvalid(new byte[] {1, 2, 3}, Format.KINGDEE);
    }

    private void assertInvalid(byte[] content, Format format) {
        assertThatThrownBy(() -> parser.parse(content, format)).isInstanceOfSatisfying(ApiProblemException.class,
                error -> assertThat(error.code()).isEqualTo("ACCOUNT_IMPORT_INVALID"));
    }

    private Sheet nativeSheet(Workbook workbook) {
        Sheet sheet = workbook.createSheet("科目列表");
        row(sheet, 0, AccountWorkbookParser.NATIVE_KINGDEE_HEADERS);
        return sheet;
    }

    private void row(Sheet sheet, int index, List<String> values) {
        var row = sheet.createRow(index);
        for (int column = 0; column < values.size(); column++) {
            row.createCell(column).setCellValue(values.get(column));
        }
    }

    private byte[] bytes(Workbook workbook) throws Exception {
        try (var output = new ByteArrayOutputStream()) {
            workbook.write(output);
            return output.toByteArray();
        }
    }
}
