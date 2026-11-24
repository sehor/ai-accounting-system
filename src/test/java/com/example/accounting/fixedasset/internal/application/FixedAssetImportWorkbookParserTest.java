package com.example.accounting.fixedasset.internal.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.accounting.fixedasset.internal.port.FixedAssetRepository.CategoryRecord;
import com.example.accounting.shared.web.ApiProblemException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

class FixedAssetImportWorkbookParserTest {

    private final FixedAssetImportWorkbookParser parser = new FixedAssetImportWorkbookParser();

    @Test
    void parsesValidTemplateRowsAndPreservesLineNumbersOnErrors() throws Exception {
        UUID categoryId = UUID.randomUUID();
        CategoryRecord category = new CategoryRecord(
                categoryId, UUID.randomUUID(), "EQUIPMENT", "设备", 36, new BigDecimal("5.0000"),
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), null,
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "ACTIVE", 0L);

        byte[] template = parser.buildTemplate();
        var valid = parser.parse(new ByteArrayInputStream(template), Map.of("EQUIPMENT", category), code -> false);
        assertThat(valid.errors()).isEmpty();
        assertThat(valid.rows()).hasSize(1);
        assertThat(valid.rows().getFirst().code()).isEqualTo("FA-0001");
        assertThat(valid.rows().getFirst().serviceDate()).isEqualTo(LocalDate.of(2026, 1, 1));
        assertThat(valid.rows().getFirst().originalCost()).isEqualByComparingTo("10000");

        byte[] invalidWorkbook;
        try (XSSFWorkbook workbook = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            var sheet = workbook.createSheet("导入");
            sheet.createRow(0).createCell(0).setCellValue("类别编码");
            var row2 = sheet.createRow(1);
            row2.createCell(0).setCellValue("EQUIPMENT");
            row2.createCell(1).setCellValue("FA-DUP");
            row2.createCell(2).setCellValue("重复编码资产");
            row2.createCell(3).setCellValue(1);
            row2.createCell(4).setCellValue("2026-01-01");
            row2.createCell(5).setCellValue(100);
            row2.createCell(6).setCellValue(0);
            row2.createCell(7).setCellValue(12);
            row2.createCell(8).setCellValue(0);
            row2.createCell(9).setCellValue(0);
            row2.createCell(10).setCellValue(0);
            row2.createCell(11).setCellValue(0);

            var row3 = sheet.createRow(2);
            row3.createCell(0).setCellValue("EQUIPMENT");
            row3.createCell(1).setCellFormula("1+1");

            var row4 = sheet.createRow(3);
            row4.createCell(0).setCellValue("UNKNOWN");
            row4.createCell(1).setCellValue("FA-0004");
            row4.createCell(2).setCellValue("未知类别");

            workbook.write(out);
            invalidWorkbook = out.toByteArray();
        }

        var invalid = parser.parse(new ByteArrayInputStream(invalidWorkbook),
                Map.of("EQUIPMENT", category), "FA-DUP"::equals);
        assertThat(invalid.rows()).isEmpty();
        assertThat(invalid.errors()).containsExactly(
                "第2行：资产编码重复",
                "第3行：公式单元格不允许导入",
                "第4行：类别编码不存在");
    }

    @Test
    void rejectsCorruptedExcelFileWithExistingErrorCode() {
        assertThatThrownBy(() -> parser.parse(new ByteArrayInputStream("not-an-xlsx".getBytes()),
                Map.of(), code -> false))
                .isInstanceOfSatisfying(ApiProblemException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(422);
                    assertThat(ex.code()).isEqualTo("FIXED_ASSET_IMPORT_INVALID");
                });
    }
}
