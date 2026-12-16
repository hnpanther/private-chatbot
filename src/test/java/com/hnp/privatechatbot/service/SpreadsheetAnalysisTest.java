package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.service.spreadsheet.AnalysisPlan;
import com.hnp.privatechatbot.service.spreadsheet.AnalysisPlanner;
import com.hnp.privatechatbot.service.spreadsheet.AnalysisWorkbook;
import com.hnp.privatechatbot.service.spreadsheet.SheetProfile;
import com.hnp.privatechatbot.service.spreadsheet.SpreadsheetCalculator;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SpreadsheetAnalysisTest {

    @Test
    void hundredThousandRowsMatchTheReferenceAndTheExportReconciles() throws Exception {
        ByteArrayOutputStream csv = new ByteArrayOutputStream();
        csv.write("تاریخ,منطقه,کالا,مبلغ,کد\n".getBytes(StandardCharsets.UTF_8));
        BigDecimal[] expected = new BigDecimal[]{BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO};
        String[] regions = {"شمال", "جنوب", "شرق", "غرب"};
        int blanks = 0;
        int duplicates = 0;
        String previous = null;
        for (int i = 1; i <= 100_000; i++) {
            String region = regions[i % 4];
            String amount = i % 17 == 0 ? "" : (i % 11 == 0 ? persian(i % 50 + 1) : Integer.toString(i % 50 + 1));
            String code = String.format("%020d", i);
            String line = "2024-01-01," + region + ",کالا," + amount + "," + code;
            if (i % 5000 == 0 && previous != null) {
                line = previous;
                duplicates++;
            } else {
                previous = line;
            }
            csv.write(line.getBytes(StandardCharsets.UTF_8));
            csv.write('\n');
            String[] cells = line.split(",", -1);
            if (!cells[3].isBlank()) {
                expected[regionIndex(cells[1])] = expected[regionIndex(cells[1])]
                        .add(new BigDecimal(SheetProfile.SheetText.asciiDigits(cells[3])));
            } else {
                blanks++;
            }
        }
        byte[] bytes = csv.toByteArray();
        List<SheetProfile> sheets = SheetProfile.sample(new ByteArrayInputStream(bytes), "csv", 300);
        assertThat(sheets.get(0).columns().get(4).kind()).isEqualTo(SheetProfile.Kind.IDENTIFIER);
        assertThat(sheets.get(0).columns().get(4).longIdentifier()).isTrue();
        AnalysisPlanner.Decision decision = AnalysisPlanner.decide(sheets, "جمع مبلغ را بر اساس منطقه حساب کن");
        assertThat(decision.plan()).isNotNull();
        assertThat(decision.plan().measures()).containsExactly(new AnalysisPlan.Measure(AnalysisPlan.Fn.SUM, "c3"));
        assertThat(decision.plan().groupColumnIds()).containsExactly("c1");

        SpreadsheetCalculator.Result result = SpreadsheetCalculator.calculate(
                new ByteArrayInputStream(bytes), "csv", sheets.get(0), decision.plan(), 1_000_000, 5_000);
        assertThat(result.inputRows()).isEqualTo(100_000);
        assertThat(result.duplicateRows()).isEqualTo(duplicates);
        assertThat(result.nullMeasures()).isEqualTo(blanks);
        assertThat(result.rowCapReached()).isFalse();
        assertThat(result.groupsTruncated()).isFalse();
        BigDecimal grand = BigDecimal.ZERO;
        for (BigDecimal part : expected) {
            grand = grand.add(part);
        }
        assertThat(new BigDecimal(result.groups().get(0).values().get(0))).isEqualByComparingTo(grand);
        for (SpreadsheetCalculator.GroupLine line : result.groups()) {
            if (line.key().isEmpty()) {
                continue;
            }
            assertThat(new BigDecimal(line.values().get(0))).isEqualByComparingTo(expected[regionIndex(line.key())]);
        }

        var file = AnalysisWorkbook.write("sales.csv", sheets.get(0), decision.plan(), result,
                new ByteArrayInputStream(bytes), "csv", 40);
        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(file.bytes()))) {
            assertThat(workbook.getSheet("Summary").getRow(0).getCell(2).getStringCellValue()).isEqualTo(grand.toPlainString());
            assertThat(workbook.getSheet("Summary").getRow(11).getCell(1).getStringCellValue()).isEqualTo("true");
            assertThat(workbook.getSheet("Details").getLastRowNum()).isEqualTo(40);
            BigDecimal grouped = BigDecimal.ZERO;
            for (int r = 1; r <= workbook.getSheet("Groups").getLastRowNum(); r++) {
                grouped = grouped.add(BigDecimal.valueOf(workbook.getSheet("Groups").getRow(r).getCell(1).getNumericCellValue()));
            }
            assertThat(grouped).isEqualByComparingTo(grand);
            workbook.forEach(sheet -> {
                for (var row : sheet) {
                    for (var cell : row) {
                        assertThat(cell.getCellType()).isNotEqualTo(CellType.FORMULA);
                    }
                }
            });
        }
    }

    @Test
    void duplicateHeaderAndIdentifierAskInsteadOfGuessing() throws Exception {
        String csv = "مبلغ,کد,مبلغ\n10,09120000000,2\n5,00000000000000000019,3\n";
        List<SheetProfile> sheets = SheetProfile.sample(new ByteArrayInputStream(csv.getBytes(StandardCharsets.UTF_8)), "csv", 20);
        assertThat(sheets.get(0).columns().get(1).kind()).isEqualTo(SheetProfile.Kind.IDENTIFIER);
        assertThat(sheets.get(0).columns().get(1).leadingZero()).isTrue();
        AnalysisPlanner.Decision duplicate = AnalysisPlanner.decide(sheets, "جمع مبلغ");
        assertThat(duplicate.clarification()).contains("ستون");
        AnalysisPlanner.Decision byIndex = AnalysisPlanner.decide(sheets, "جمع ستون 1");
        assertThat(byIndex.plan().measures().get(0).columnId()).isEqualTo("c0");
        AnalysisPlanner.Decision identifier = AnalysisPlanner.decide(sheets, "جمع کد");
        assertThat(identifier.clarification()).contains("شناسه");
    }

    @Test
    void ambiguousDateIsNotFilteredSilently() throws Exception {
        String csv = "تاریخ,مبلغ\n01/02/2024,10\n03/04/2024,5\n";
        List<SheetProfile> sheets = SheetProfile.sample(new ByteArrayInputStream(csv.getBytes(StandardCharsets.UTF_8)), "csv", 20);
        assertThat(sheets.get(0).dateAmbiguous()).isTrue();
        AnalysisPlanner.Decision decision = AnalysisPlanner.decide(sheets, "جمع مبلغ برای تاریخ برابر 01/02/2024");
        assertThat(decision.clarification()).contains("تاریخ");
    }

    @Test
    void xlsxKeepsLongIdentifiersAsText() throws Exception {
        byte[] xlsx;
        try (XSSFWorkbook workbook = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            var sheet = workbook.createSheet("فروش");
            var header = sheet.createRow(0);
            header.createCell(0).setCellValue("منطقه");
            header.createCell(1).setCellValue("مبلغ");
            header.createCell(2).setCellValue("کد");
            var first = sheet.createRow(1);
            first.createCell(0).setCellValue("شمال");
            first.createCell(1).setCellValue(10);
            first.createCell(2).setCellValue("00000000000000000019");
            var second = sheet.createRow(2);
            second.createCell(0).setCellValue("شمال");
            second.createCell(1).setCellValue(5);
            second.createCell(2).setCellValue("00000000000000000020");
            workbook.write(out);
            xlsx = out.toByteArray();
        }
        List<SheetProfile> sheets = SheetProfile.sample(new ByteArrayInputStream(xlsx), "xlsx", 20);
        assertThat(sheets.get(0).name()).isEqualTo("فروش");
        assertThat(sheets.get(0).columns().get(2).kind()).isEqualTo(SheetProfile.Kind.IDENTIFIER);
        AnalysisPlanner.Decision decision = AnalysisPlanner.decide(sheets, "جمع مبلغ را بر اساس منطقه در کاربرگ فروش حساب کن");
        assertThat(decision.plan().sheet()).isEqualTo("فروش");
        SpreadsheetCalculator.Result result = SpreadsheetCalculator.calculate(
                new ByteArrayInputStream(xlsx), "xlsx", sheets.get(0), decision.plan(), 1000, 20);
        assertThat(result.groups().get(0).values().get(0)).isEqualTo("15");
        assertThat(result.groups()).anyMatch(line -> line.key().equals("شمال") && line.values().get(0).equals("15"));
    }

    @Test
    void ordinaryQuestionIsNotTreatedAsACalculation() {
        assertThat(AnalysisPlanner.decide(List.of(), "این فایل چیست؟").applicable()).isFalse();
    }

    private static int regionIndex(String region) {
        return switch (region) {
            case "شمال" -> 0;
            case "جنوب" -> 1;
            case "شرق" -> 2;
            default -> 3;
        };
    }

    private static String persian(int value) {
        String ascii = Integer.toString(value);
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < ascii.length(); i++) {
            out.append((char) ('\u06F0' + (ascii.charAt(i) - '0')));
        }
        return out.toString();
    }
}
