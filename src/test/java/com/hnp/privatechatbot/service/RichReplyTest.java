package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.dto.ReplyBlock;
import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.ChatMessage;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Streaming grammar, limits and presentation policy independent of a particular LLM. */
class RichReplyTest {
    /** A model may emit a standalone language label with blank lines and node colors. */
    @Test
    void coloredPersianFlowchartsRenderInLiveAndHistoricalReplies() {
        String source = """
                flowchart TD

                subgraph AppLayer[لایه نرم‌افزار]
                direction LR
                App[نرم‌افزار باسکول]
                end
                App -- "درخواست خواندن وزن" --> Svc
                Svc -- "ارسال داده به نرم‌افزار" --> App
                style Svc fill:#9cf,stroke:#333
                style App fill:#ccf,stroke:#333333""";
        for (String raw : new String[]{"mermaid\n\n" + source, "```mermaid\n" + source + "\n```"}) {
            var parser = new RichReply(bot);
            raw.chars().forEach(c -> parser.feed(String.valueOf((char) c)));
            var blocks = parser.finish();
            assertThat(blocks).containsExactly(new ReplyBlock("mermaid", 0, raw.length(), source));
            var message = new ChatMessage();
            message.setRole(ChatMessage.Role.ASSISTANT);
            message.setContent(raw);
            assertThat(RichReply.displayBlocks(bot, message)).isEqualTo(RichReply.serialize(blocks));
            assertThat(message.getRichBlocks()).isNull();
            bot.setDiagramsEnabled(false);
            assertThat(RichReply.displayBlocks(bot, message)).isNull();
            bot.setDiagramsEnabled(true);
        }
    }

    /** The live and historical parsers must produce identical normalized data and original offsets. */
    @Test
    void mislabeledPersianDiagramPreservesRangesAndOtherWidgets() throws java.io.IOException {
        String raw;
        try (var input = getClass().getResourceAsStream("/diagrams/persian-flowchart.txt")) {
            raw = new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).replace("\r", "").strip();
        }
        String prefix = TABLE + "\n📊 راهنما\n";
        var parser = new RichReply(bot);
        parser.feed(prefix);
        raw.chars().forEach(c -> parser.feed(String.valueOf((char) c)));
        var emitted = parser.feed("\nپایان");
        String expected = raw.substring(raw.indexOf('\n') + 1, raw.lastIndexOf('\n')).replace("<br>", " ");
        assertThat(emitted).containsExactly(new ReplyBlock("mermaid", prefix.length(), prefix.length() + raw.length(), expected));
        var all = parser.finish();
        assertThat(all).extracting(ReplyBlock::type).containsExactly("table", "mermaid");
        var message = new ChatMessage();
        message.setRole(ChatMessage.Role.ASSISTANT);
        message.setContent(prefix + raw + "\nپایان");
        message.setRichBlocks(RichReply.serialize(all.subList(0, 1)));
        assertThat(RichReply.displayBlocks(bot, message)).isEqualTo(RichReply.serialize(all));
        message.setContent(raw);
        message.setRichBlocks(null);
        assertThat(RichReply.displayBlocks(bot, message)).contains("mermaid", "newSgWeighingService").doesNotContain("<br>");
        bot.setDiagramsEnabled(false);
        assertThat(RichReply.displayBlocks(bot, message)).isNull();
    }

    /** Exercise both IMS diagrams as streaming deltas and as previously unrecognized replies. */
    @Test
    void styledImsGraphsRenderWithoutCodeHeaders() throws java.io.IOException {
        for (String file : new String[]{"ims-modules", "ims-actions"}) {
            String raw;
            try (var input = getClass().getResourceAsStream("/diagrams/" + file + ".txt")) {
                raw = new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).replace("\r", "").strip();
            }
            for (String prefix : new String[]{"", "mermaid کپی\n", "mermaid\n\n"}) {
                String reply = prefix + raw;
                var parser = new RichReply(bot);
                reply.chars().forEach(c -> parser.feed(String.valueOf((char) c)));
                var blocks = parser.finish();
                assertThat(blocks).hasSize(1);
                var block = blocks.getFirst();
                assertThat(block.type()).isEqualTo("mermaid");
                assertThat(block.start()).isZero();
                assertThat(block.end()).isEqualTo(reply.length());
                String data = block.data().toString();
                assertThat(data).contains("stroke-width:2px").doesNotContain("%%", "<br", "کپی");
                if (file.equals("ims-modules")) {
                    assertThat(data).contains("classDef decision", "stroke-dasharray: 5 5", "class Sub1,Sub2,Sub3,Sub4 imsmodule;");
                }
                var history = new ChatMessage();
                history.setRole(ChatMessage.Role.ASSISTANT);
                history.setContent(reply);
                assertThat(RichReply.displayBlocks(bot, history)).isEqualTo(RichReply.serialize(blocks));
            }
        }
    }

    @Test
    void unsafeClassStylesAndRealSqlStayPlainCode() {
        for (String extra : new String[]{"classDef bad fill:url(x);", "style A stroke-width:200px",
                "classDef red fill:#abc; click A handler", "class A red; callback A",
                "classDef bad stroke-dasharray: 5 5,opacity:0;", "%%{init: {}}%%"}) {
            var parser = new RichReply(bot);
            parser.feed("```sql\ngraph TD\nA --> B\n" + extra + "\n```");
            assertThat(parser.finish()).as(extra).isEmpty();
        }
        var sql = new RichReply(bot);
        sql.feed("```sql\nSELECT 'graph TD', 'A --> B';\n```");
        assertThat(sql.finish()).isEmpty();
    }

    @Test
    void onlyUnambiguousFlowchartsAndPlainBreaksAreRecovered() {
        for (String language : new String[]{"mermaid", "scss", "css", "", "text"}) {
            var parser = new RichReply(bot);
            parser.feed("```" + language + "\nflowchart LR\nA[اول<BR />دوم<br/>سوم] --> B\n```");
            assertThat(parser.finish()).extracting(ReplyBlock::data).containsExactly("flowchart LR\nA[اول دوم سوم] --> B");
        }
        for (String body : new String[]{".node { color: red; }", "flowchart TD\nA",
                "flowchart TD\nA[<br onclick=x>] --> B", "flowchart TD\nA[<script>] --> B",
                "flowchart TD\nA --> B\nclick A handler", "flowchart TD\nA --> B\nstyle A fill:url(x)"}) {
            var parser = new RichReply(bot);
            parser.feed("```scss\n" + body + "\n```");
            assertThat(parser.finish()).as(body).isEmpty();
        }
    }

    @Test
    void bareLabelsAndArbitraryNodeStylesDoNotBecomeWidgets() {
        for (String invalid : new String[]{"mermaid\nordinary text", "mermaid\nflowchart TD\nstyle A fill:url(x)",
                "mermaid\nflowchart TD\nstyle A fill:#fff,opacity:0",
                "```mermaid\nflowchart TD\nstyle A fill:#fff; click A handler\n```",
                "```mermaid\nflowchart TD\nA --> B", "<think>\nmermaid\nflowchart TD\nA --> B\n</think>"}) {
            var parser = new RichReply(bot);
            parser.feed(invalid);
            assertThat(parser.finish()).as(invalid).isEmpty();
        }
    }

    private final ChatBot bot = new ChatBot();
    private static final String TABLE = """
            ```table
            {"columns":["ماه","تعداد"],"rows":[["دی",42]]}
            ```""";

    @Test
    void splitTokensKeepUtf16OffsetsAcrossLanguagesAndLineEndings() {
        var parser = new RichReply(bot);
        String raw = "📊 گزارش\r\n" + TABLE + "\r\nبعد\n```mermaid\nflowchart TD\nA --> B\n```";
        for (int i = 0; i < raw.length(); i++) parser.feed(raw.substring(i, i + 1));
        var blocks = parser.finish();
        assertThat(blocks).extracting(ReplyBlock::type).containsExactly("table","mermaid");
        assertThat(raw.replace("\r","").substring(blocks.getFirst().start(), blocks.getFirst().end()))
                .isEqualTo(TABLE);
        assertThat(RichReply.serialize(blocks)).contains("دی", "42");
    }

    @Test
    void unknownKeysBadDimensionsAndUnsafeSyntaxStayMarkdown() {
        for (String invalid : new String[]{
                TABLE.replace("42", "{}"), TABLE.replace(",42", ""),
                TABLE.replace("42", "1e999"), TABLE.replace("42", "\"\\u0000\""),
                TABLE.replace("42", "42,43"), TABLE + "more", TABLE.substring(0, TABLE.length()-1),
                "```table\n{\"columns\":[\"a\"],\"rows\":[[1]],\"html\":true}\n```",
                "```mermaid\nflowchart TD\nclick A \"https://example.invalid\"\n```",
                "```mermaid\nflowchart TD\nA[https://example.invalid] --> B\n```",
                "```mermaid\nflowchart TD\nA[<img src=x>]\n```",
                "```mermaid\nflowchart TD\n%%{init: {}}%%\n```",
                "<think>\n" + TABLE + "\n</think>", "```text\n" + TABLE + "\n```"}) {
            var parser = new RichReply(bot);
            parser.feed(invalid);
            assertThat(parser.finish()).as(invalid).isEmpty();
        }
    }

    @Test
    void chartTypesAreRestrictedAndRequireMatchingFiniteSeries() {
        String chart = """
                ```chart
                {"chartType":"bar","categories":["A","B","C"],"series":[{"name":"Sales","data":[1,2,3]}]}
                ```
                """;
        var parser = new RichReply(bot);
        for (String type : new String[]{"bar","line","pie","radar"}) {
            assertThat(parser.feed(chart.replace("bar",type))).hasSize(1);
        }
        assertThat(parser.feed(chart.replace("bar","mixed").replace("\"name\"", "\"type\":\"line\",\"name\"")))
                .hasSize(1);
        assertThat(parser.feed(chart.replace("bar","unknown"))).isEmpty();
        assertThat(parser.feed(chart.replace("1,2,3","1,2"))).isEmpty();
        assertThat(parser.feed(chart.replace("1,2,3","1,2,1e999"))).isEmpty();
        assertThat(parser.feed(chart.replace("\"name\"", "\"formatter\":\"x\",\"name\""))).isEmpty();
    }

    @Test
    void policyGatesBothModelInstructionsAndUnsolicitedOutput() {
        assertThat(RichReply.instructions(bot,"سلام")).isEmpty();
        assertThat(RichReply.instructions(bot,"جدول")).contains("table:", "mermaid:", "chart:");
        bot.setTablesEnabled(false);
        var parser = new RichReply(bot);
        parser.feed(TABLE);
        assertThat(parser.finish()).isEmpty();
        assertThat(RichReply.instructions(bot,"chart")).doesNotContain("table:");
        bot.setChartsEnabled(false);
        bot.setDiagramsEnabled(false);
        assertThat(RichReply.instructions(bot,"diagram")).isEmpty();
    }

    @Test
    void labeledChartJsonRendersAndHistoricalMessagesRecoverIt() {
        String chart = "chart: {\"title\": \"توزیع جنسیتی شماره‌های تماس پرسنل فعال\", \"chartType\": \"bar\", "
                + "\"categories\": [\"آقایان\", \"خانم‌ها\"], \"series\": [{\"name\": \"تعداد افراد\", \"data\": [1, 0]}]}";
        String raw = "بنابراین، نمودار زیر رسم شده است.\n\n" + chart + "\n";
        var parser = new RichReply(bot);
        for (int i = 0; i < raw.length(); i++) parser.feed(raw.substring(i, i + 1));
        var blocks = parser.finish();
        assertThat(blocks).hasSize(1);
        assertThat(blocks.getFirst().type()).isEqualTo("chart");
        assertThat(raw.substring(blocks.getFirst().start(), blocks.getFirst().end())).isEqualTo(chart);

        var message = new ChatMessage();
        message.setRole(ChatMessage.Role.ASSISTANT);
        message.setContent(raw);
        assertThat(RichReply.displayBlocks(bot, message)).isEqualTo(RichReply.serialize(blocks));

        String fenced = """
                ```chart
                {"title":"روند درخواست‌ها","chartType":"bar","categories":["فروردین","اردیبهشت","خرداد"],"series":[{"name":"تعداد","data":[12,15,20]}]}
                ```
                """;
        var historical = new ChatMessage();
        historical.setRole(ChatMessage.Role.ASSISTANT);
        historical.setContent(fenced);
        assertThat(RichReply.displayBlocks(bot, historical)).contains("فروردین", "chart");

        bot.setChartsEnabled(false);
        var disabled = new RichReply(bot);
        disabled.feed(raw);
        assertThat(disabled.finish()).isEmpty();
        assertThat(RichReply.displayBlocks(bot, message)).isNull();
        bot.setChartsEnabled(true);
    }

    @Test
    void multilineLabelsJsonFencesAndFollowingWidgetsStayIndependent() {
        String reply = """
                chart:
                {
                  "title": "Sales",
                  "chartType": "line",
                  "categories": ["A", "B"],
                  "series": [{"name": "Sales", "data": [1, 2]}]
                }
                بعد از نمودار
                table: {"columns":["ماه","تعداد"],"rows":[["دی",42]]}
                ```json
                {"title":"Mix","chartType":"bar","categories":["A","B","C"],"series":[{"name":"Count","data":[1,2,3]}]}
                ```
                ```json
                {"hello":1}
                ```
                chart: not json
                ```chart
                chart: {"chartType":"bar","categories":["A","B"],"series":[{"name":"Sales","data":[1,2]}]}
                ```
                ```mermaid
                flowchart TD
                A[اول<br/>دوم] --> B
                style A fill:#e1f5fe,stroke:#01579b,stroke-width:2px
                ```
                """;
        var parser = new RichReply(bot);
        parser.feed(reply);
        var blocks = parser.finish();
        assertThat(blocks).extracting(ReplyBlock::type).containsExactly("chart", "table", "chart", "chart", "mermaid");
        assertThat(blocks.getLast().data().toString()).contains("اول دوم").doesNotContain("<br");

        var thinking = new RichReply(bot);
        thinking.feed("<think>\nchart: {\"chartType\":\"bar\",\"categories\":[\"A\"],\"series\":[{\"name\":\"N\",\"data\":[1]}]}\n</think>");
        assertThat(thinking.finish()).isEmpty();
    }

    @Test
    void mermaidPieWithCopyCaptionBecomesAPieChart() {
        String raw = "توضیح\nmermaid\n کپی\npie\n    title تعداد پرسنل فعال (بر اساس فایل موجود)\n"
                + "    \"آقایان (هادی نیکوئی)\" : 1\n    \"خانم‌ها\" : 0\nپایان";
        var parser = new RichReply(bot);
        for (int i = 0; i < raw.length(); i++) parser.feed(raw.substring(i, i + 1));
        var blocks = parser.finish();
        assertThat(blocks).hasSize(1);
        assertThat(blocks.getFirst().type()).isEqualTo("mermaid");
        assertThat(raw.substring(blocks.getFirst().start(), blocks.getFirst().end()))
                .contains("mermaid", "خانم‌ها").doesNotContain("پایان");
        assertThat(blocks.getFirst().end()).isEqualTo(raw.indexOf("پایان"));
        assertThat(blocks.getFirst().data().toString()).contains("تعداد پرسنل فعال", "هادی نیکوئی", "pie");

        var message = new ChatMessage();
        message.setRole(ChatMessage.Role.ASSISTANT);
        message.setContent(raw);
        assertThat(RichReply.displayBlocks(bot, message)).isEqualTo(RichReply.serialize(blocks));

        var fenced = new RichReply(bot);
        fenced.feed("""
                ```mermaid
                pie showData
                    title Sales
                    "A" : 1
                    "B" : 0
                ```
                """);
        assertThat(fenced.finish()).extracting(ReplyBlock::type).containsExactly("mermaid");

        var rejected = new RichReply(bot);
        rejected.feed("mermaid\npie\n    title Bad\n    \"A\" : -1\n");
        assertThat(rejected.finish()).isEmpty();

        bot.setChartsEnabled(false);
        var diagram = new RichReply(bot);
        diagram.feed(raw);
        assertThat(diagram.finish()).extracting(ReplyBlock::type).containsExactly("mermaid");
        bot.setDiagramsEnabled(false);
        var hidden = new RichReply(bot);
        hidden.feed(raw);
        assertThat(hidden.finish()).isEmpty();
    }

    @Test
    void standardMermaidDiagramsRenderAndActionsStayText() {
        for (String body : new String[]{
                "stateDiagram-v2\n[*] --> Active\nActive --> Done\nstate Active {\n  [*] --> Working\n}",
                "timeline\n    title تاریخچه\n    1400 : شروع",
                "gitGraph\n    commit id: \"اول\"",
                "journey\n    title روز کاری\n    section کار\n      انجام: 5: کاربر",
                "classDiagram\n    class سفارش {\n      +ثبت()\n    }",
                "quadrantChart\n    title اولویت\n    x-axis کم --> زیاد\n    y-axis کم --> زیاد\n    مورد: [0.3, 0.6]"
        }) {
            var parser = new RichReply(bot);
            parser.feed("```mermaid\n" + body + "\n```");
            assertThat(parser.finish()).as(body).extracting(ReplyBlock::type).containsExactly("mermaid");
        }
        for (String body : new String[]{
                "stateDiagram-v2\n[*] --> A\nclick A href \"javascript:alert(1)\"",
                "timeline\n    title <img src=x>",
                "pie\n    title T\n    \"A\" : 1\n    %%{init: {}}%%"
        }) {
            var parser = new RichReply(bot);
            parser.feed("```mermaid\n" + body + "\n```");
            assertThat(parser.finish()).as(body).isEmpty();
        }
    }

    @Test
    void copyCaptionOnItsOwnLineStillOpensAFlowchart() {
        var parser = new RichReply(bot);
        parser.feed("mermaid\nکپی\nflowchart TD\nA --> B\n");
        assertThat(parser.finish()).extracting(ReplyBlock::type).containsExactly("mermaid");
    }

    @Test
    void limitsPreventUnboundedWidgetCreation() {
        var parser = new RichReply(bot);
        assertThat(parser.feed((TABLE + "\n").repeat(15))).hasSize(8);
        var oversized = new RichReply(bot);
        oversized.feed(TABLE.replace("دی", "x".repeat(66000)));
        assertThat(oversized.finish()).isEmpty();
    }
}
