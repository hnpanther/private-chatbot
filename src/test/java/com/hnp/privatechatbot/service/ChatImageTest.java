package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.entity.AttachmentFormat;
import com.hnp.privatechatbot.entity.AttachmentState;
import com.hnp.privatechatbot.entity.ChatAttachment;
import com.hnp.privatechatbot.service.tika.TikaReading;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Header limits, OCR text and the vision explanation stay separate from document upload. */
class ChatImageTest {

    @Test
    void headerIsRejectedBeforeALargeRasterWouldBeDecoded() throws Exception {
        byte[] png = image("png", 2, 2);
        ChatImageGuard.measure(new ByteArrayInputStream(png), new ChatImageGuard.Limits(8, 100));
        assertThatThrownBy(() -> ChatImageGuard.measure(new ByteArrayInputStream(png), new ChatImageGuard.Limits(1, 100)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(ChatImageGuard.TOO_LARGE);
        assertThatThrownBy(() -> ChatImageGuard.measure(new ByteArrayInputStream(new byte[]{1, 2, 3}),
                new ChatImageGuard.Limits(8, 100)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(ChatImageGuard.UNREADABLE);

        byte[] working = ChatImageGuard.workingPng(png, 8);
        assertThat(working).startsWith((byte) 0x89, (byte) 'P', (byte) 'N', (byte) 'G');
        assertThat(ChatFileInspector.inspect("scan.png", new ByteArrayInputStream(png))).isEqualTo(AttachmentFormat.PNG);
        assertThat(ChatFileInspector.inspect("scan.jpg", new ByteArrayInputStream(image("jpeg", 2, 2))))
                .isEqualTo(AttachmentFormat.JPEG);
        assertThat(AttachmentFormat.fromExtension("jpg")).isEqualTo(AttachmentFormat.JPEG);
        assertThatThrownBy(() -> ChatFileInspector.inspect("scan.jpg", new ByteArrayInputStream(png)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void blankOcrStaysVisibleAndTextOnlyModelsDoNotClaimVision() {
        TikaReading reading = new TikaReading("image/png", 1, 1, List.of(
                new TikaReading.Unit(1, TikaReading.Kind.PAGE, null, "", "سلام"),
                new TikaReading.Unit(2, TikaReading.Kind.PAGE, null, " ", null)
        ), false, 4);
        String text = ChatImageText.compose(reading);
        assertThat(text).contains("صفحه 1: سلام").contains("صفحه 2: " + ChatImageText.UNREADABLE_REGION);
        assertThat(ChatImageText.compose(new TikaReading("image/png", 0, 0, List.of(), false, 0)))
                .isEqualTo(ChatImageText.UNREADABLE_REGION);

        ChatAttachment image = new ChatAttachment();
        image.setDisplayName("letter.png");
        image.setFormat(AttachmentFormat.PNG);
        image.setState(AttachmentState.READY);
        image.setExtractedText(text);
        String withheld = ChatAttachmentService.renderForModel(List.of(image), 20_000, false, false);
        assertThat(withheld).contains("OCR text is withheld").contains("cannot be verified").doesNotContain("سلام");
        String ocrOnly = ChatAttachmentService.renderForModel(List.of(image), 20_000, true, false);
        assertThat(ocrOnly).contains("سلام").contains("cannot be verified").doesNotContain("declared for images");
        String vision = ChatAttachmentService.renderForModel(List.of(image), 20_000, true, true);
        assertThat(vision).contains("declared for images").doesNotContain("cannot be verified");
    }

    private static byte[] image(String format, int width, int height) throws Exception {
        BufferedImage raster = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(raster, format, out);
        return out.toByteArray();
    }
}
