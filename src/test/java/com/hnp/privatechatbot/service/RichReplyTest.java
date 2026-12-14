package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.dto.ReplyBlock;
import com.hnp.privatechatbot.entity.ChatBot;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Streaming grammar, limits and presentation policy independent of a particular LLM. */
class RichReplyTest {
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
    void limitsPreventUnboundedWidgetCreation() {
        var parser = new RichReply(bot);
        assertThat(parser.feed((TABLE + "\n").repeat(15))).hasSize(8);
        var oversized = new RichReply(bot);
        oversized.feed(TABLE.replace("دی", "x".repeat(66000)));
        assertThat(oversized.finish()).isEmpty();
    }
}
