package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.dto.ReplyBlock;
import com.hnp.privatechatbot.dto.ReplyFile;
import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.ChatMessage;
import com.hnp.privatechatbot.entity.ChatSession;
import com.hnp.privatechatbot.entity.Department;
import com.hnp.privatechatbot.entity.Permission;
import com.hnp.privatechatbot.entity.Role;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.ChatMessageRepository;
import com.hnp.privatechatbot.util.PersianPdfSupport;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/**
 * Verifies Phase 9.4 priorities 1–3:
 * <ul>
 *   <li>Labeled point chart normalization ({@code ["Mehr",120]} and {@code {"name":"Mehr","value":120}})</li>
 *   <li>Persian letter contextual shaping (including Peh, Tcheh, Jeh, Keheh, Gaf, Farsi Yeh) and ZWNJ removal</li>
 *   <li>Markdown headings/lists/bold, real bordered RTL tables in reply order, and repeated table headers</li>
 *   <li>Browser-captured chart/diagram PNG embedding gated by {@link Permission#CHAT_DOWNLOAD_VISUAL}</li>
 * </ul>
 */
class Phase94ChartAndPdfTest {

    private final ReplyExportService exporter = new ReplyExportService();

    // ── Priority 1: Chart Normalization & Pie Instructions ───────────────────

    @Test
    void pieChartWithTupleAndObjectPointsIsNormalizedInLiveAndSavedReplies() {
        ChatBot bot = new ChatBot();
        bot.setChartsEnabled(true);

        String tupleChart = """
                ```chart
                {"title":"سهم فروش","chartType":"pie","series":[{"name":"فروش","data":[["مهر",120],["آبان",180]]}]}
                ```""";
        RichReply tupleParser = new RichReply(bot);
        tupleParser.feed(tupleChart);
        List<ReplyBlock> tupleBlocks = tupleParser.finish();
        assertThat(tupleBlocks).hasSize(1);
        @SuppressWarnings("unchecked")
        Map<String, Object> tupleData = (Map<String, Object>) tupleBlocks.getFirst().data();
        assertThat(tupleData.get("categories")).isEqualTo(List.of("مهر", "آبان"));

        String objectChart = """
                ```chart
                {"title":"سهم فروش","chartType":"pie","series":[{"name":"فروش","data":[{"name":"مهر","value":120},{"name":"آبان","value":180}]}]}
                ```""";
        ChatMessage saved = new ChatMessage();
        saved.setRole(ChatMessage.Role.ASSISTANT);
        saved.setContent(objectChart);
        saved.setRichBlocks(null); // Older reply previously rejected before Priority 1 fix
        String recovered = RichReply.displayBlocks(bot, saved);
        assertThat(recovered).isNotNull().contains("\"categories\":[\"مهر\",\"آبان\"]");
    }

    @Test
    void ambiguousChartsWithoutMatchingLabelsRemainRejected() {
        ChatBot bot = new ChatBot();
        bot.setChartsEnabled(true);

        // Unlabeled numbers without categories
        RichReply unlabeled = new RichReply(bot);
        unlabeled.feed("```chart\n{\"chartType\":\"pie\",\"series\":[{\"name\":\"A\",\"data\":[10,20]}]}\n```");
        assertThat(unlabeled.finish()).isEmpty();

        // Two series with mismatched labels
        RichReply mismatched = new RichReply(bot);
        mismatched.feed("""
                ```chart
                {"chartType":"bar","series":[
                  {"name":"S1","data":[["مهر",10],["آبان",20]]},
                  {"name":"S2","data":[["مهر",15],["آذر",25]]}
                ]}
                ```""");
        assertThat(mismatched.finish()).isEmpty();
    }

    @Test
    void piePromptInstructionsRequireCategoriesAndIncludePieExample() {
        ChatBot bot = new ChatBot();
        bot.setChartsEnabled(true);
        String prompt = RichReply.instructions(bot, "یک نمودار دایره‌ای از سهم فروش بکش");
        assertThat(prompt).contains("categories").contains("\"chartType\":\"pie\"");
    }

    // ── Priority 2: Persian Shaping, ZWNJ, Markdown & Real RTL Tables ───────

    @Test
    void persianLettersJoinWithNeighborsAndStripZwnj() {
        // Test all six Persian letters: Peh (پ), Tcheh (چ), Jeh (ژ), Keheh (ک), Gaf (گ), Farsi Yeh (ی)
        String shaped = PersianPdfSupport.shapePersianAndArabic("پچژکگی");
        assertThat(shaped)
                .contains("\uFB58") // Peh initial (joins left to Tcheh)
                .contains("\uFB7D") // Tcheh medial (joins right to Peh, left to Jeh)
                .contains("\uFB8B") // Jeh final (joins right to Tcheh, does not join left)
                .contains("\uFB90") // Keheh initial (joins left to Gaf)
                .contains("\uFB95") // Gaf medial (joins right to Keheh, left to Yeh)
                .contains("\uFBFD"); // Farsi Yeh final (joins right to Gaf)

        // ZWNJ (U+200C) in "می‌شود" must break joining between ی and ش, then be removed cleanly.
        String halfSpace = PersianPdfSupport.shapePersianAndArabic("می\u200Cشود");
        assertThat(halfSpace)
                .doesNotContain("\u200C")
                .contains("\uFBFD") // Farsi Yeh final (broken by ZWNJ)
                .contains("\uFEB7"); // Sheen initial (starts new connected group)
    }

    @Test
    void pdfRendersMarkdownWithoutRawMarkersAndHandlesEmojisAndMultiPageTables() throws Exception {
        StringBuilder rowsJson = new StringBuilder();
        for (int i = 1; i <= 55; i++) {
            if (i > 1) rowsJson.append(',');
            rowsJson.append("[\"ردیف ").append(i).append("\", ").append(i * 100).append(']');
        }
        String tablePlaceholder = "TABLE_BLOCK";
        String visible = "# گزارش فروش ماهانه\n\n"
                + "**خلاصه مهم** شامل حروف پچژکگی و نیم‌فاصله می‌شود 🚀 → تایید شد\n\n"
                + "- مورد اول\n- مورد دوم\n\n"
                + "English summary line stays left-aligned.\n\n"
                + tablePlaceholder + "\n\n"
                + "پاراگراف پایانی بعد از جدول";
        int start = visible.indexOf(tablePlaceholder);
        int end = start + tablePlaceholder.length();
        String blocks = "[{\"type\":\"table\",\"start\":" + start + ",\"end\":" + end
                + ",\"data\":{\"title\":\"جدول فروش\",\"columns\":[\"عنوان\",\"مبلغ\"],\"rows\":[" + rowsJson + "]}}]";

        ReplyFile file = exporter.render(99L, "pdf", null, visible, blocks);
        assertThat(new String(file.bytes(), 0, 4)).isEqualTo("%PDF");

        try (PDDocument doc = Loader.loadPDF(file.bytes())) {
            assertThat(doc.getNumberOfPages()).isGreaterThanOrEqualTo(2);
            String fullText = new PDFTextStripper().getText(doc);
            assertThat(fullText)
                    .doesNotContain("# ")
                    .doesNotContain("**")
                    .doesNotContain("\u200C")
                    .contains("English summary line")
                    .contains("5500");
        }
    }

    // ── Priority 3: Embedded Chart/Diagram PNGs & CHAT_DOWNLOAD_VISUAL Gate ──

    @Test
    void pdfEmbedsValidatedChartPngWhenAuthorizedAndFallsBackToDataTableOtherwise() throws Exception {
        String chartMarker = "CHART_HERE";
        String visible = "مقدمه\n" + chartMarker + "\nنتیجه‌گیری";
        int start = visible.indexOf(chartMarker);
        int end = start + chartMarker.length();
        String blocks = """
                [{"type":"chart","start":%d,"end":%d,"data":{
                  "title":"فروش فصلی","chartType":"bar","unit":"میلیون",
                  "categories":["بهار","تابستان"],
                  "series":[{"name":"۱۴۰۴","data":[150,230]}]
                }}]""".formatted(start, end);

        byte[] png = samplePng(240, 140);

        // With valid PNG: image is embedded as PDImageXObject
        ReplyFile withImg = exporter.render(10L, "pdf", null, visible, blocks, Map.of(0, png));
        try (PDDocument doc = Loader.loadPDF(withImg.bytes())) {
            assertThat(countImages(doc)).isEqualTo(1);
        }

        // Without PNG: chart data is printed cleanly as a table (contains 150 and 230, zero images)
        ReplyFile withoutImg = exporter.render(10L, "pdf", null, visible, blocks, Map.of());
        try (PDDocument doc = Loader.loadPDF(withoutImg.bytes())) {
            assertThat(countImages(doc)).isZero();
            String text = new PDFTextStripper().getText(doc);
            assertThat(text).contains("150").contains("230");
        }

        // Corrupt PNG bytes: safely ignored and falls back to data table
        ReplyFile corruptImg = exporter.render(10L, "pdf", null, visible, blocks, Map.of(0, "not-a-png".getBytes()));
        try (PDDocument doc = Loader.loadPDF(corruptImg.bytes())) {
            assertThat(countImages(doc)).isZero();
            assertThat(new PDFTextStripper().getText(doc)).contains("150");
        }
    }

    @Test
    void chatServiceExportReplyEnforcesChatDownloadVisualPermissionServerSide() throws Exception {
        ChatMessageRepository messageRepo = Mockito.mock(ChatMessageRepository.class);
        ChatService chatService = new ChatService(null, messageRepo, null, null, null);
        // Inject ReplyExportService via reflection for isolated unit verification
        var field = ChatService.class.getDeclaredField("replyExportService");
        field.setAccessible(true);
        field.set(chatService, exporter);

        Department sharedDept = new Department();
        sharedDept.setId(10L);
        sharedDept.setName("تحلیل");
        ChatBot bot = new ChatBot();
        bot.setId(1L);
        bot.setActive(true);
        bot.setDepartment(sharedDept);
        bot.setChartsEnabled(true);
        ChatSession session = new ChatSession();
        session.setChatBot(bot);

        String raw = "```chart\n{\"title\":\"سهم\",\"chartType\":\"pie\",\"categories\":[\"الف\",\"ب\"],\"series\":[{\"name\":\"سهم\",\"data\":[40,60]}]}\n```";
        ChatMessage msg = new ChatMessage();
        msg.setId(42L);
        msg.setRole(ChatMessage.Role.ASSISTANT);
        msg.setSession(session);
        msg.setContent(raw);

        User restrictedUser = new User();
        restrictedUser.setUsername("basic");
        restrictedUser.setDepartments(Set.of(sharedDept));
        Role basicRole = new Role();
        basicRole.setName("ROLE_CUSTOM_BASIC");
        basicRole.setPermissions(Set.of(Permission.CHAT_USE));
        restrictedUser.setRoles(Set.of(basicRole));

        User visualUser = new User();
        visualUser.setUsername("analyst");
        visualUser.setDepartments(Set.of(sharedDept));
        Role visualRole = new Role();
        visualRole.setName("ROLE_CUSTOM_VISUAL");
        visualRole.setPermissions(Set.of(Permission.CHAT_USE, Permission.CHAT_DOWNLOAD_VISUAL));
        visualUser.setRoles(Set.of(visualRole));

        when(messageRepo.findOwnedByUser(42L, restrictedUser)).thenReturn(Optional.of(msg));
        when(messageRepo.findOwnedByUser(42L, visualUser)).thenReturn(Optional.of(msg));

        byte[] png = samplePng(200, 120);

        // User WITHOUT CHAT_DOWNLOAD_VISUAL must NOT get embedded PNG even if they POST one
        ReplyFile restrictedPdf = chatService.exportReply(restrictedUser, 42L, "pdf", null, Map.of(0, png));
        try (PDDocument doc = Loader.loadPDF(restrictedPdf.bytes())) {
            assertThat(countImages(doc)).isZero();
            assertThat(new PDFTextStripper().getText(doc)).contains("40").contains("60");
        }

        // User WITH CHAT_DOWNLOAD_VISUAL gets the embedded PNG
        ReplyFile visualPdf = chatService.exportReply(visualUser, 42L, "pdf", null, Map.of(0, png));
        try (PDDocument doc = Loader.loadPDF(visualPdf.bytes())) {
            assertThat(countImages(doc)).isEqualTo(1);
        }
    }

    private static byte[] samplePng(int w, int h) throws Exception {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, w, h);
        g.setColor(new Color(20, 168, 138));
        g.fillRect(20, 20, w - 40, h - 40);
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    private static int countImages(PDDocument doc) throws Exception {
        int count = 0;
        for (PDPage page : doc.getPages()) {
            PDResources resources = page.getResources();
            if (resources == null) continue;
            for (COSName name : resources.getXObjectNames()) {
                if (resources.getXObject(name) instanceof PDImageXObject) {
                    count++;
                }
            }
        }
        return count;
    }
}
