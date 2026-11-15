package com.example.accounting.ledger.internal.application;

import static com.example.accounting.ledger.internal.domain.AccountImportText.bool;
import static com.example.accounting.ledger.internal.domain.AccountImportText.clean;
import static com.example.accounting.ledger.internal.domain.AccountImportText.cleanCode;
import static com.example.accounting.ledger.internal.domain.AccountImportText.trimName;

import com.example.accounting.shared.json.ApplicationJsonConfiguration;
import com.example.accounting.shared.web.ApiProblemException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.apache.poi.openxml4j.util.ZipSecureFile;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

/** Reads workbook structure and values; account validation and writes belong to the import use case. */
@Component
public class AccountWorkbookParser {

    public static final int MAX_ACCOUNTS = 10_000;

    public enum Format { STANDARD, KINGDEE }

    public static final List<String> STANDARD_HEADERS = List.of(
            "Code", "Name", "ParentCode", "Category", "NormalBalance", "Status",
            "CashFlowRequired", "DefaultCashFlowItemCode", "QuantityEnabled", "UnitName",
            "StandardAccountKey");
    public static final List<String> KINGDEE_HEADERS = List.of(
            "科目代码", "科目名称", "上级科目代码", "科目类别", "余额方向", "状态",
            "现金流必填", "数量核算", "单位");
    public static final List<String> NATIVE_KINGDEE_HEADERS = List.of(
            "编码", "名称", "类别", "余额方向");

    private final ObjectMapper objectMapper;

    public AccountWorkbookParser(@Qualifier(ApplicationJsonConfiguration.MAPPER_BEAN) ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public List<ParsedRow> parse(byte[] content, Format format) {
        ZipSecureFile.setMinInflateRatio(0.01);
        try (Workbook workbook = WorkbookFactory.create(new ByteArrayInputStream(content))) {
            Sheet sheet = workbook.getSheet(format == Format.STANDARD ? "Accounts" : "科目");
            boolean nativeKingdee = false;
            if (sheet == null && format == Format.KINGDEE) {
                sheet = workbook.getSheet("科目列表");
                nativeKingdee = sheet != null;
            }
            if (sheet == null) {
                throw workbookProblem("Required account sheet is missing");
            }
            List<String> headers = format == Format.STANDARD ? STANDARD_HEADERS
                    : nativeKingdee ? NATIVE_KINGDEE_HEADERS : KINGDEE_HEADERS;
            requireHeaders(sheet, headers);
            DataFormatter formatter = new DataFormatter(Locale.ROOT);
            List<ParsedRow> rows = new ArrayList<>();
            int last = sheet.getLastRowNum();
            for (int rowNo = 1; rowNo <= last; rowNo++) {
                Row row = sheet.getRow(rowNo);
                if (row == null || blank(row, headers.size(), formatter)) {
                    continue;
                }
                if (rows.size() >= MAX_ACCOUNTS) {
                    throw problem(413, "ACCOUNT_IMPORT_TOO_LARGE", "Account import is too large",
                            "A workbook may contain at most 10,000 accounts");
                }
                List<String> cells = new ArrayList<>();
                for (int column = 0; column < headers.size(); column++) {
                    Cell cell = row.getCell(column);
                    if (cell != null && cell.getCellType() == org.apache.poi.ss.usermodel.CellType.FORMULA) {
                        throw workbookProblem("Formula cells are not accepted (row " + (rowNo + 1) + ")");
                    }
                    String value = cell == null ? "" : formatter.formatCellValue(cell);
                    if (value.length() > 2_000) {
                        throw workbookProblem("Cell text is too long (row " + (rowNo + 1) + ")");
                    }
                    cells.add(value);
                }
                rows.add(nativeKingdee ? rawNativeKingdee(headers, cells)
                        : rawParsed(format, headers, cells));
            }
            if (format == Format.STANDARD) {
                standardControls(workbook, rows);
            }
            return rows;
        } catch (ApiProblemException exception) {
            throw exception;
        } catch (Exception exception) {
            throw workbookProblem("The workbook is damaged or not a supported .xlsx file");
        }
    }

    private ParsedRow rawNativeKingdee(List<String> headers, List<String> cells) {
        String category = switch (clean(cells.get(2))) {
            case "流动资产" -> "CURRENT_ASSET";
            case "非流动资产" -> "NON_CURRENT_ASSET";
            case "流动负债" -> "CURRENT_LIABILITY";
            case "非流动负债" -> "NON_CURRENT_LIABILITY";
            case "所有者权益" -> "EQUITY";
            case "成本" -> "COST";
            case "营业收入" -> "OPERATING_REVENUE";
            case "其他收益" -> "OTHER_INCOME";
            case "营业成本及税金" -> "OPERATING_COST_AND_TAX";
            case "其他损失" -> "OTHER_EXPENSE";
            case "期间费用" -> "PERIOD_EXPENSE";
            case "所得税" -> "INCOME_TAX";
            case "以前年度损益调整" -> "PRIOR_YEAR_ADJUSTMENT";
            default -> "";
        };
        String normal = switch (clean(cells.get(3))) {
            case "借" -> "DEBIT";
            case "贷" -> "CREDIT";
            default -> "";
        };
        String code = cleanCode(cells.get(0));
        List<String> adapted = List.of(code, trimName(cells.get(1)), "",
                category, normal, "ACTIVE", "FALSE", "FALSE", "");
        ParsedRow parsed = rawParsed(Format.KINGDEE, KINGDEE_HEADERS, adapted);
        Map<String, String> raw = new LinkedHashMap<>();
        for (int index = 0; index < headers.size(); index++) {
            raw.put(headers.get(index), cells.get(index));
        }
        return new ParsedRow(parsed.code(), raw, parsed.cleaned(), parsed.issues());
    }

    private ParsedRow rawParsed(Format format, List<String> headers, List<String> cells) {
        Map<String, String> raw = new LinkedHashMap<>();
        for (int index = 0; index < headers.size(); index++) {
            raw.put(headers.get(index), cells.get(index));
        }
        int categoryIndex = format == Format.STANDARD ? 3 : 3;
        String code = cleanCode(cells.get(0));
        String name = trimName(cells.get(1));
        String parent = cleanCode(cells.get(2));
        String category = clean(cells.get(categoryIndex)).toUpperCase(Locale.ROOT);
        String normal = clean(cells.get(categoryIndex + 1)).toUpperCase(Locale.ROOT);
        String status = clean(cells.get(categoryIndex + 2)).toUpperCase(Locale.ROOT);
        boolean cashRequired = bool(cells.get(categoryIndex + 3));
        boolean quantity = bool(cells.get(format == Format.STANDARD ? 8 : 7));
        String unit = clean(cells.get(format == Format.STANDARD ? 9 : 8));
        Map<String, String> cleaned = new LinkedHashMap<>();
        cleaned.put("code", code);
        cleaned.put("name", name);
        cleaned.put("parentCode", parent);
        cleaned.put("category", category);
        cleaned.put("normalBalance", normal);
        cleaned.put("status", status.isBlank() ? "ACTIVE" : status);
        cleaned.put("cashFlowRequired", Boolean.toString(cashRequired));
        cleaned.put("defaultCashFlowItemCode", format == Format.STANDARD ? clean(cells.get(7)) : "");
        cleaned.put("quantityEnabled", Boolean.toString(quantity));
        cleaned.put("unitName", unit);
        cleaned.put("standardAccountKey", format == Format.STANDARD ? clean(cells.get(10)) : "");
        List<String> issues = new ArrayList<>();
        return new ParsedRow(code, raw, cleaned, issues);
    }

    private void standardControls(Workbook workbook, List<ParsedRow> accounts) {
        Sheet metadataSheet = workbook.getSheet("Metadata");
        Sheet typesSheet = workbook.getSheet("DimensionTypes");
        Sheet bindingsSheet = workbook.getSheet("AccountDimensions");
        if (metadataSheet == null || typesSheet == null || bindingsSheet == null) {
            throw workbookProblem("Metadata, DimensionTypes and AccountDimensions sheets are required");
        }
        requireHeaders(metadataSheet, List.of("Key", "Value"));
        requireHeaders(typesSheet, List.of("Code", "Name"));
        requireHeaders(bindingsSheet, List.of("AccountCode", "DimensionTypeCode", "Required"));
        DataFormatter formatter = new DataFormatter(Locale.ROOT);
        Map<String, String> metadata = new HashMap<>();
        for (int rowNo = 1; rowNo <= metadataSheet.getLastRowNum(); rowNo++) {
            Row row = metadataSheet.getRow(rowNo);
            if (row == null || blank(row, 2, formatter)) {
                continue;
            }
            String key = cleanCell(row, 0, formatter, rowNo);
            String value = cleanCell(row, 1, formatter, rowNo);
            if (key.isBlank() || metadata.putIfAbsent(key, value) != null) {
                throw workbookProblem("Invalid or duplicate metadata at row " + (rowNo + 1));
            }
        }
        if (!"ACCOUNT-EXCHANGE/1".equals(metadata.get("FormatVersion"))) {
            throw workbookProblem("Unsupported or missing account exchange format version");
        }
        List<DimensionTypeSeed> types = new ArrayList<>();
        Set<String> typeCodes = new HashSet<>();
        for (int rowNo = 1; rowNo <= typesSheet.getLastRowNum(); rowNo++) {
            Row row = typesSheet.getRow(rowNo);
            if (row == null || blank(row, 2, formatter)) {
                continue;
            }
            String code = cleanCell(row, 0, formatter, rowNo).toUpperCase(Locale.ROOT);
            String name = cleanCell(row, 1, formatter, rowNo);
            if (code.isBlank() || name.isBlank() || !typeCodes.add(code)) {
                throw workbookProblem("Invalid or duplicate dimension type at row " + (rowNo + 1));
            }
            types.add(new DimensionTypeSeed(code, name));
        }
        Map<String, List<DimensionRequirementSeed>> requirements = new HashMap<>();
        for (int rowNo = 1; rowNo <= bindingsSheet.getLastRowNum(); rowNo++) {
            Row row = bindingsSheet.getRow(rowNo);
            if (row == null || blank(row, 3, formatter)) {
                continue;
            }
            String accountCode = cleanCode(cleanCell(row, 0, formatter, rowNo));
            String typeCode = cleanCell(row, 1, formatter, rowNo).toUpperCase(Locale.ROOT);
            String required = cleanCell(row, 2, formatter, rowNo);
            if (accounts.stream().noneMatch(account -> account.code().equals(accountCode))
                    || !typeCodes.contains(typeCode)
                    || !Set.of("TRUE", "FALSE", "1", "0", "Y", "N", "YES", "NO", "是", "否", "启用", "停用")
                    .contains(required.toUpperCase(Locale.ROOT))) {
                throw workbookProblem("Invalid account dimension binding at row " + (rowNo + 1));
            }
            List<DimensionRequirementSeed> accountRequirements =
                    requirements.computeIfAbsent(accountCode, ignored -> new ArrayList<>());
            if (accountRequirements.stream().anyMatch(binding -> binding.code().equals(typeCode))) {
                throw workbookProblem("Duplicate account dimension binding at row " + (rowNo + 1));
            }
            accountRequirements.add(new DimensionRequirementSeed(typeCode, bool(required)));
        }
        String typeJson = json(types);
        accounts.forEach(account -> {
            account.cleaned().put("dimensionTypes", typeJson);
            account.cleaned().put("dimensionRequirements",
                    json(requirements.getOrDefault(account.code(), List.of())));
        });
    }

    private String cleanCell(Row row, int column, DataFormatter formatter, int rowNo) {
        Cell cell = row.getCell(column);
        if (cell != null && cell.getCellType() == org.apache.poi.ss.usermodel.CellType.FORMULA) {
            throw workbookProblem("Formula cells are not accepted (row " + (rowNo + 1) + ")");
        }
        String value = cell == null ? "" : formatter.formatCellValue(cell);
        if (value.length() > 2_000) {
            throw workbookProblem("Cell text is too long (row " + (rowNo + 1) + ")");
        }
        return clean(value);
    }

    private void requireHeaders(Sheet sheet, List<String> expected) {
        Row row = sheet.getRow(0);
        DataFormatter formatter = new DataFormatter(Locale.ROOT);
        if (row == null) {
            throw workbookProblem("Header row is missing");
        }
        for (int column = 0; column < expected.size(); column++) {
            Cell cell = row.getCell(column);
            if (cell == null || cell.getCellType() == org.apache.poi.ss.usermodel.CellType.FORMULA
                    || !expected.get(column).equals(formatter.formatCellValue(cell).trim())) {
                throw workbookProblem("Unexpected header at column " + (column + 1));
            }
        }
    }

    private boolean blank(Row row, int columns, DataFormatter formatter) {
        for (int index = 0; index < columns; index++) {
            Cell cell = row.getCell(index);
            if (cell != null && !formatter.formatCellValue(cell).isBlank()) {
                return false;
            }
        }
        return true;
    }

    private String json(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw problem(500, "ACCOUNT_IMPORT_JSON_FAILED", "Account import failed",
                    "Import preview data could not be serialized");
        }
    }

    private ApiProblemException workbookProblem(String detail) {
        return problem(422, "ACCOUNT_IMPORT_INVALID", "Invalid account workbook", detail);
    }

    private ApiProblemException problem(int status, String code, String title, String detail) {
        return new ApiProblemException(status, code, title, detail, false);
    }

    public record ParsedRow(String code, Map<String, String> raw, Map<String, String> cleaned, List<String> issues) {
    }

    private record DimensionTypeSeed(String code, String name) {
    }

    private record DimensionRequirementSeed(String code, boolean required) {
    }
}
