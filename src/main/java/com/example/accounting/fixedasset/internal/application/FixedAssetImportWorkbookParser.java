package com.example.accounting.fixedasset.internal.application;

import com.example.accounting.fixedasset.FixedAssetRequests;
import com.example.accounting.fixedasset.internal.port.FixedAssetRepository.CategoryRecord;
import com.example.accounting.shared.web.ApiProblemException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

final class FixedAssetImportWorkbookParser {

    static final long MAX_IMPORT_BYTES = 10L * 1024 * 1024;
    static final int MAX_IMPORT_ROWS = 10_000;

    byte[] buildTemplate() {
        try (XSSFWorkbook workbook = new XSSFWorkbook(); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            var sheet = workbook.createSheet("固定资产导入");
            String[] headers = {"类别编码", "资产编码", "资产名称", "数量", "启用日期", "原值", "进项税额",
                    "使用期限（月）", "残值率（%）", "期初累计折旧", "期初已折旧月数", "期初减值", "备注"};
            Row header = sheet.createRow(0);
            for (int i = 0; i < headers.length; i++) {
                header.createCell(i).setCellValue(headers[i]);
                sheet.setColumnWidth(i, 18 * 256);
            }
            Row example = sheet.createRow(1);
            example.createCell(0).setCellValue("EQUIPMENT");
            example.createCell(1).setCellValue("FA-0001");
            example.createCell(2).setCellValue("示例设备");
            example.createCell(3).setCellValue(1);
            example.createCell(4).setCellValue("2026-01-01");
            example.createCell(5).setCellValue(10000);
            example.createCell(6).setCellValue(0);
            example.createCell(7).setCellValue(36);
            example.createCell(8).setCellValue(5);
            example.createCell(9).setCellValue(0);
            example.createCell(10).setCellValue(0);
            example.createCell(11).setCellValue(0);
            example.createCell(12).setCellValue("请删除示例行");
            workbook.write(output);
            return output.toByteArray();
        } catch (IOException exception) {
            throw problem(500, "FIXED_ASSET_TEMPLATE_FAILED", "Template generation failed",
                    "The import template could not be generated");
        }
    }

    ParsedWorkbook parse(InputStream input, Map<String, CategoryRecord> byCategory,
                         Predicate<String> existingAssetCode) {
        List<String> errors = new ArrayList<>();
        List<FixedAssetRequests.AssetCreate> rows = new ArrayList<>();
        Set<String> codes = new HashSet<>();
        DataFormatter formatter = new DataFormatter();
        try (input; XSSFWorkbook workbook = new XSSFWorkbook(input)) {
            var sheet = workbook.getSheetAt(0);
            if (sheet.getLastRowNum() > MAX_IMPORT_ROWS) {
                throw problem(413, "FIXED_ASSET_IMPORT_TOO_MANY_ROWS", "Too many rows",
                        "An import may contain at most 10,000 rows");
            }
            for (int rowIndex = 1; rowIndex <= sheet.getLastRowNum(); rowIndex++) {
                Row row = sheet.getRow(rowIndex);
                if (row == null || row.getCell(0) == null || formatter.formatCellValue(row.getCell(0)).isBlank()) {
                    continue;
                }
                int line = rowIndex + 1;
                try {
                    rows.add(parseRow(row, formatter, byCategory, codes, existingAssetCode));
                } catch (Exception exception) {
                    errors.add("第" + line + "行：" + exception.getMessage());
                }
            }
        } catch (ApiProblemException exception) {
            throw exception;
        } catch (IOException | org.apache.poi.ooxml.POIXMLException | IllegalArgumentException exception) {
            throw problem(422, "FIXED_ASSET_IMPORT_INVALID", "Invalid import file",
                    "Only a readable .xlsx file is accepted");
        }
        return new ParsedWorkbook(List.copyOf(rows), List.copyOf(errors));
    }

    private FixedAssetRequests.AssetCreate parseRow(Row row, DataFormatter formatter,
                                                    Map<String, CategoryRecord> byCategory,
                                                    Set<String> seenCodes,
                                                    Predicate<String> existingAssetCode) {
        for (Cell cell : row) {
            if (cell.getCellType() == CellType.FORMULA) {
                throw new IllegalArgumentException("公式单元格不允许导入");
            }
        }
        String categoryCode = text(row, 0, formatter);
        String code = text(row, 1, formatter);
        String name = text(row, 2, formatter);
        CategoryRecord category = byCategory.get(categoryCode);
        if (category == null) {
            throw new IllegalArgumentException("类别编码不存在");
        }
        if (!seenCodes.add(code) || existingAssetCode.test(code)) {
            throw new IllegalArgumentException("资产编码重复");
        }
        LocalDate serviceDate = parseDate(row.getCell(4), formatter);
        BigDecimal quantity = decimal(row, 3, formatter, "数量");
        BigDecimal cost = decimal(row, 5, formatter, "原值");
        BigDecimal inputTax = decimal(row, 6, formatter, "进项税额");
        int life = decimal(row, 7, formatter, "使用期限").intValueExact();
        BigDecimal residualRate = decimal(row, 8, formatter, "残值率");
        BigDecimal opening = decimal(row, 9, formatter, "期初累计折旧");
        int openingMonths = decimal(row, 10, formatter, "期初已折旧月数").intValueExact();
        BigDecimal impairment = decimal(row, 11, formatter, "期初减值");
        return new FixedAssetRequests.AssetCreate(category.id(), code, name, quantity, serviceDate, cost, inputTax,
                life, residualRate, opening, openingMonths, impairment, null, null, null, null, null, null, null, null,
                null, textOrNull(row, 12, formatter));
    }

    private String text(Row row, int index, DataFormatter formatter) {
        String value = textOrNull(row, index, formatter);
        if (value == null) {
            throw new IllegalArgumentException("必填字段为空");
        }
        return value;
    }

    private String textOrNull(Row row, int index, DataFormatter formatter) {
        Cell cell = row.getCell(index);
        String value = cell == null ? null : formatter.formatCellValue(cell).trim();
        return value == null || value.isBlank() ? null : value;
    }

    private BigDecimal decimal(Row row, int index, DataFormatter formatter, String label) {
        String value = text(row, index, formatter);
        try {
            return new BigDecimal(value.replace(",", ""));
        } catch (NumberFormatException exception) {
            throw new IllegalArgumentException(label + "不是有效数字");
        }
    }

    private LocalDate parseDate(Cell cell, DataFormatter formatter) {
        if (cell == null) {
            throw new IllegalArgumentException("启用日期为空");
        }
        if (cell.getCellType() == CellType.NUMERIC && DateUtil.isCellDateFormatted(cell)) {
            return cell.getLocalDateTimeCellValue().toLocalDate();
        }
        try {
            return LocalDate.parse(formatter.formatCellValue(cell).trim());
        } catch (Exception exception) {
            throw new IllegalArgumentException("启用日期应为 YYYY-MM-DD");
        }
    }

    private ApiProblemException problem(int status, String code, String title, String detail) {
        return new ApiProblemException(status, code, title, detail, false);
    }

    record ParsedWorkbook(List<FixedAssetRequests.AssetCreate> rows, List<String> errors) {
    }
}
