package com.hnp.privatechatbot.service.tika;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Offline unit tests for {@link PersianTextNormalizer}, {@link TextQuality},
 * {@link SmartTextChunker}, {@link TikaReading}, and {@link HttpTikaClient}.
 */
class TikaExtractionAndChunkingTest {

    @Test
    void worksheetKeepsMultilineCellsTogetherAndRowsSeparate() throws Exception {
        String xml = """
                <html><body><div class="sheet"><h1>دفترچه</h1><table>
                <tr><td><p>الف</p><p>نمونه</p></td><td>۱۲۳۴۵</td></tr>
                <tr><td>ب</td><td>۶۷۸۹۰</td></tr>
                </table></div></body></html>
                """;
        var sheet = TikaReading.parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)), 10000)
                .units().getFirst();
        var rows = SmartTextChunker.chunkSpreadsheetRows(List.of(
                new SmartTextChunker.SourceUnit(sheet.number(), sheet.toPersianLocationLabel(), sheet.layer())), 700);
        assertThat(rows).extracting(SmartTextChunker.TextChunk::text).containsExactly("الف نمونه ۱۲۳۴۵", "ب ۶۷۸۹۰");
        assertThat(rows.getFirst().unitLabel()).contains("دفترچه").isNotEqualTo(rows.getLast().unitLabel());
    }

    @Test
    void persianNormalizer_unifiesArabicLettersDigitsAndPreservesZwnj() {
        String raw = "كتاب‌هاي   سازماني ١٤٠٥\u200B با نيم\u200Cفاصله";
        String normalized = PersianTextNormalizer.normalize(raw);

        assertThat(normalized).isEqualTo("کتاب‌های سازمانی ۱۴۰۵ با نیم\u200Cفاصله");
    }

    @Test
    void textQuality_scoresSoundReversedAndGarbageLayersAccurately() {
        String soundProse = ("این قرارداد بین شرکت و واحد سازمان برای انجام پروژه در این بخش تنظیم شده است "
                + "که باید با همه ضوابط و ماده و تبصره آن در شرکت اجرا شود و گزارش آن به واحد ارسال گردد. ").repeat(3);

        TextQuality.Score soundScore = TextQuality.score(soundProse);
        assertThat(soundScore.verdict()).isEqualTo(TextQuality.Verdict.SOUND);

        // Simulate a visual-order reversed Persian PDF line containing an upright Latin/number token
        String reversedSample = new StringBuilder(
                "این قرارداد در سازمان برای همه واحد ها تنظیم شده است و باید در شرکت طبق ماده 2026 و ISO اجرا شود "
                        .repeat(3)).reverse().toString();
        TextQuality.Score revScore = TextQuality.score(reversedSample);
        assertThat(revScore.verdict()).isEqualTo(TextQuality.Verdict.REVERSED);

        // Visual-order PDF line: Persian words are reversed character-by-character while LTR digits/Latin are upright
        String visualOrderLine = "تسا ISO دادرارق رد 1405 هدام";
        String repaired = TextQuality.repaired(visualOrderLine);
        assertThat(repaired).isEqualTo("ماده 1405 در قرارداد ISO است");

        String garbage = ("qxzwv plmnb kjhgf trwqpo zxcvb mnbvc lkjhg fdsap oiuyt rewqas ").repeat(10);
        assertThat(TextQuality.score(garbage).verdict()).isEqualTo(TextQuality.Verdict.GARBAGE);
    }

    @Test
    void smartTextChunker_splitsWithOverlapAndPreservesPersianPageLabels() {
        String longPage = ("ماده اول: کارکنان موظف به رعایت ضوابط امنیت اطلاعات در محیط داخلی سازمان هستند. ").repeat(12);
        List<SmartTextChunker.TextChunk> chunks = SmartTextChunker.chunkUnits(
                List.of(new SmartTextChunker.SourceUnit(4, "صفحه 4", longPage)),
                260,
                50
        );

        assertThat(chunks).hasSizeGreaterThan(2);
        assertThat(chunks.getFirst().unitNumber()).isEqualTo(4);
        assertThat(chunks.getFirst().unitLabel()).isEqualTo("صفحه 4");
        assertThat(chunks.getFirst().text().length()).isLessThanOrEqualTo(260);
    }

    @Test
    void httpTikaClient_parsesMultiPageXhtmlAndStripsMarkupOn422AndHandles429() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/tika/xml", exchange -> {
                String xhtml = """
                        <html xmlns="http://www.w3.org/1999/xhtml">
                          <head>
                            <meta name="Content-Type" content="application/pdf"/>
                            <meta name="xmpTPg:NPages" content="2"/>
                          </head>
                          <body>
                            <div class="page"><p>متن صفحه اول آیین‌نامه</p></div>
                            <div class="page"><div class="ocr">متن اسکن‌شده صفحه دوم</div></div>
                          </body>
                        </html>
                        """;
                byte[] body = xhtml.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(body);
                }
            });

            server.createContext("/tika/preset/busy/xml", exchange -> {
                exchange.sendResponseHeaders(429, -1);
                exchange.close();
            });

            server.createContext("/tika/preset/bad/xml", exchange -> {
                // Simulate Tika 4.1 returning partial XHTML with sensitive document text on 422
                byte[] leakBody = "<html><body>SECRET_DOCUMENT_CONTENT</body></html>".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(422, leakBody.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(leakBody);
                }
            });

            server.start();
            URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            HttpTikaClient client = new HttpTikaClient(
                    base, base, Duration.ofSeconds(2), Duration.ofSeconds(5), Duration.ofSeconds(5));

            byte[] samplePdf = "%PDF-1.4 sample".getBytes(StandardCharsets.UTF_8);

            TikaReading reading = client.read(
                    TikaClient.Lane.TEXT, null,
                    () -> new ByteArrayInputStream(samplePdf),
                    samplePdf.length, "application/pdf", "pdf", 100_000L);

            assertThat(reading.pages()).isEqualTo(2);
            assertThat(reading.ocrBlocks()).isEqualTo(1);
            assertThat(reading.units()).hasSize(2);
            assertThat(reading.units().get(0).layer()).contains("صفحه اول");
            assertThat(reading.units().get(1).ocr()).contains("صفحه دوم");

            assertThatThrownBy(() -> client.read(
                    TikaClient.Lane.TEXT, "busy",
                    () -> new ByteArrayInputStream(samplePdf),
                    samplePdf.length, "application/pdf", "pdf", 100_000L))
                    .isInstanceOf(TikaClient.Unavailable.class);

            assertThatThrownBy(() -> client.read(
                    TikaClient.Lane.TEXT, "bad",
                    () -> new ByteArrayInputStream(samplePdf),
                    samplePdf.length, "application/pdf", "pdf", 100_000L))
                    .isInstanceOf(TikaClient.Refused.class)
                    .hasMessageNotContaining("SECRET_DOCUMENT_CONTENT");
        } finally {
            server.stop(0);
        }
    }
}
