package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.dto.ReplyFile;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Saved replies become an offline workbook or a Persian PDF without another model call. */
class ReplyExportServiceTest {

    private final ReplyExportService exporter = new ReplyExportService();

    @Test
    void workbookKeepsIdentifiersAsTextAndRejectsFormulas() throws Exception {
        String blocks = """
                [{"type":"chart","start":0,"end":4,"data":{"title":"skip"}},
                 {"type":"table","start":5,"end":9,"data":{"title":"People","columns":["Name","Phone","Count"],"rows":[["Ali","09120000000",2],["=1+1","0012345678",3]]}}]
                """;

        ReplyFile file = exporter.render(15L, "xlsx", 1, "intro table", blocks);

        assertThat(file.filename()).isEqualTo("table-15.xlsx");
        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(file.bytes()))) {
            XSSFSheet sheet = workbook.getSheetAt(0);
            assertThat(sheet.getCTWorksheet().getSheetViews().getSheetViewArray(0).getRightToLeft()).isTrue();
            assertThat(sheet.getPaneInformation().isFreezePane()).isTrue();
            Row data = sheet.getRow(1);
            Cell phone = data.getCell(1);
            assertThat(phone.getCellType()).isEqualTo(CellType.STRING);
            assertThat(phone.getStringCellValue()).isEqualTo("09120000000");
            Cell formula = sheet.getRow(2).getCell(0);
            assertThat(formula.getCellType()).isEqualTo(CellType.STRING);
            assertThat(formula.getStringCellValue()).isEqualTo("=1+1");
            assertThat(data.getCell(2).getCellType()).isEqualTo(CellType.NUMERIC);
            assertThat(data.getCell(2).getNumericCellValue()).isEqualTo(2d);
            for (Row row : sheet) {
                for (Cell cell : row) {
                    assertThat(cell.getCellType()).isNotEqualTo(CellType.FORMULA);
                }
            }
        }
    }

    @Test
    void pdfUsesTheBundledFontAndSkipsDiagramSource() throws Exception {
        String blocks = """
                [{"type":"mermaid","start":6,"end":14,"data":"flowchart"},
                 {"type":"table","start":15,"end":20,"data":{"title":"فروش","columns":["ماه","مبلغ"],"rows":[["فروردین",10]]}}]
                """;
        String visible = "سلام\nsecret diagram source table";

        ReplyFile file = exporter.render(8L, "pdf", null, visible, blocks);

        assertThat(file.filename()).isEqualTo("reply-8.pdf");
        assertThat(new String(file.bytes(), 0, 4)).isEqualTo("%PDF");
        try (PDDocument document = Loader.loadPDF(file.bytes())) {
            assertThat(document.getNumberOfPages()).isGreaterThanOrEqualTo(1);
            String text = new PDFTextStripper().getText(document);
            assertThat(text).doesNotContain("flowchart").doesNotContain("secret diagram");
            assertThat(text).contains("10");
        }
    }

    @Test
    void missingTableIsRefused() {
        assertThatThrownBy(() -> exporter.render(1L, "xlsx", null, "فقط متن", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("جدول");
    }
}
