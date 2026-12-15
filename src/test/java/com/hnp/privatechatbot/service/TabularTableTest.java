package com.hnp.privatechatbot.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Assumptions;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

/** Spreadsheet counts are computed in one pass and stay exact for both chat and search. */
class TabularTableTest {

    @Test
    void csvProfileCountsLowCardinalityColumnsAndSkipsIdentifiers() throws Exception {
        String csv = """
                وضعیت,نام,کد
                فعال,مریم,1
                فعال,علی,2
                "مرخصی پزشکی",زهرا,3
                """;
        var scan = TabularTable.scan(new ByteArrayInputStream(csv.getBytes(StandardCharsets.UTF_8)), "csv", 100, 10);
        String profile = TabularTable.render(scan, "people.csv");

        assertThat(profile).contains("تعداد ردیف داده: 3");
        assertThat(profile).contains("فعال=2").contains("مرخصی پزشکی=1");
        assertThat(profile).doesNotContain("بیش از 24");
        String withRows = TabularTable.chatText(scan, "people.csv");
        assertThat(withRows).contains("آمار جدول").contains("مریم").contains("علی");
    }

    @Test
    void csvDoesNotListAHighCardinalityColumn() throws Exception {
        StringBuilder csv = new StringBuilder("کد\n");
        for (int i = 0; i < 30; i++) {
            csv.append(i).append('\n');
        }
        var scan = TabularTable.scan(new ByteArrayInputStream(csv.toString().getBytes(StandardCharsets.UTF_8)), "csv", 100, 0);
        String profile = TabularTable.render(scan, "ids.csv");

        assertThat(profile).contains("تعداد ردیف داده: 30").contains("بیش از 24");
        assertThat(profile).doesNotContain("29=1");
    }

    @Test
    void xlsxProfileAndKnowledgeChunksKeepTheHeaderFirst() throws Exception {
        byte[] xlsx = workbook("""
                <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>
                <row r="1"><c r="A1" t="s"><v>0</v></c><c r="B1" t="s"><v>1</v></c><c r="C1" t="s"><v>2</v></c></row>
                <row r="2"><c r="A2" t="s"><v>3</v></c><c r="B2" t="s"><v>4</v></c><c r="C2" t="n"><v>10</v></c></row>
                <row r="3"><c r="A3" t="s"><v>3</v></c><c r="B3" t="s"><v>5</v></c><c r="C3" t="n"><v>11</v></c></row>
                <row r="4"><c r="A4" t="s"><v>6</v></c><c r="B4" t="s"><v>7</v></c><c r="C4" t="n"><v>12</v></c></row>
                </sheetData></worksheet>
                """, """
                <sst xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
                <si><t>وضعیت</t></si><si><t>نام</t></si><si><t>جنسیت</t></si>
                <si><t>فعال</t></si><si><t>مریم</t></si><si><t>علی</t></si>
                <si><t>مرخصی پزشکی</t></si><si><t>زهرا</t></si>
                </sst>
                """);

        var scan = TabularTable.scan(new ByteArrayInputStream(xlsx), "xlsx", 100, 10);
        String profile = TabularTable.render(scan, "people.xlsx");
        assertThat(profile).contains("تعداد ردیف داده: 3").contains("فعال=2").contains("جنسیت");
        assertThat(TabularTable.chatText(scan, "people.xlsx")).contains("مریم").contains("آمار جدول");

        var chunks = TabularTable.knowledgeChunks(scan, "people.xlsx", 80);
        assertThat(chunks.getFirst().text()).startsWith("وضعیت نام جنسیت");
        assertThat(chunks.getLast().text()).contains("آمار جدول").contains("تعداد ردیف داده: 3");
    }

    @Test
    void scanStopsAtTheRowCap() throws Exception {
        StringBuilder csv = new StringBuilder("وضعیت\n");
        for (int i = 0; i < 10; i++) {
            csv.append("فعال\n");
        }
        var scan = TabularTable.scan(new ByteArrayInputStream(csv.toString().getBytes(StandardCharsets.UTF_8)), "csv", 4, 0);
        String profile = TabularTable.render(scan, "cap.csv");
        assertThat(profile).contains("تعداد ردیف داده: 4").contains("شمارش در 4 ردیف متوقف شد");
    }

    @Test
    void storedPersonnelWorkbookCountsEveryDataRow() throws Exception {
        Path file = Path.of("data/chat-attachments/789b414b-3733-4cd7-a7b2-56334c44952c")
                .resolve("شماره همراه پرسنل_فعال_مرخصی پزشکی.xlsx");
        Assumptions.assumeTrue(Files.exists(file), "local personnel workbook is not in this workspace");
        try (var in = Files.newInputStream(file)) {
            String text = TabularTable.chatText(TabularTable.scan(in, "xlsx", 200_000, 200_000), file.getFileName().toString());
            assertThat(text).contains("تعداد ردیف داده: 3948");
            assertThat(text).contains("فعال=3940").contains("مرخصی پزشکی=8");
            assertThat(text).contains("فعال ");
        }
    }

    private static byte[] workbook(String sheet, String shared) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            put(zip, "xl/sharedStrings.xml", shared);
            put(zip, "xl/worksheets/sheet1.xml", sheet);
        }
        return out.toByteArray();
    }

    private static void put(ZipOutputStream zip, String name, String xml) throws Exception {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(xml.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }
}
