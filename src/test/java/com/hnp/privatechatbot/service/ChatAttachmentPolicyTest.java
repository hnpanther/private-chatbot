package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.entity.AttachmentFormat;
import com.hnp.privatechatbot.entity.Permission;
import com.hnp.privatechatbot.entity.Role;
import com.hnp.privatechatbot.entity.User;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.EnumSet;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ChatAttachmentPolicyTest {

    private final ChatAttachmentPolicyService policies =
            new ChatAttachmentPolicyService(2_000_000, 5_000_000, 5, 20, 500_000_000, 24);

    @Test
    void regularUserCannotUploadAndGroupsUnionFormatsAndSize() {
        Role userRole = new Role("ROLE_USER", "user");
        User plain = new User();
        plain.setRoles(Set.of(userRole));
        assertThat(policies.resolve(plain).canUpload()).isFalse();
        assertThat(policies.resolve(plain).canDownload()).isFalse();

        Role pdf = custom(EnumSet.of(Permission.CHAT_ATTACH_FILE), EnumSet.of(AttachmentFormat.PDF), 1_048_576L);
        Role office = custom(EnumSet.of(Permission.CHAT_ATTACH_FILE, Permission.CHAT_DOWNLOAD_ATTACHMENT),
                EnumSet.of(AttachmentFormat.DOCX), -1L);
        User both = new User();
        both.setRoles(Set.of(pdf, office));
        var policy = policies.resolve(both);
        assertThat(policy.canUpload()).isTrue();
        assertThat(policy.canDownload()).isTrue();
        assertThat(policy.maxBytes()).isEqualTo(5_000_000);
        assertThat(policy.formats()).containsExactlyInAnyOrder(AttachmentFormat.PDF, AttachmentFormat.DOCX);
    }

    @Test
    void emptyFormatListMeansEverySupportedKind() throws Exception {
        Role dept = new Role("ROLE_DEPT_ADMIN", "dept");
        User user = new User();
        user.setRoles(Set.of(dept));
        var policy = policies.resolve(user);
        assertThat(policy.canUpload()).isTrue();
        assertThat(policy.formats()).contains(AttachmentFormat.PDF, AttachmentFormat.XLSX,
                AttachmentFormat.PNG, AttachmentFormat.JPEG);
        assertThat(policy.maxBytes()).isEqualTo(2_000_000);

        assertThat(ChatFileInspector.inspect("note.txt", new ByteArrayInputStream("سلام".getBytes(StandardCharsets.UTF_8))))
                .isEqualTo(AttachmentFormat.TXT);
        assertThat(ChatFileInspector.inspect("a.pdf", new ByteArrayInputStream("%PDF-1.7\n".getBytes(StandardCharsets.US_ASCII))))
                .isEqualTo(AttachmentFormat.PDF);
        assertThatThrownBy(() -> ChatFileInspector.inspect("a.pdf",
                new ByteArrayInputStream("%PDF-1.7\n/Encrypt".getBytes(StandardCharsets.US_ASCII))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ChatFileInspector.inspect("run.exe", new ByteArrayInputStream(new byte[]{1, 2, 3})))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(ChatFileInspector.inspect("note.docx", new ByteArrayInputStream(officeZip(false))))
                .isEqualTo(AttachmentFormat.DOCX);
        assertThatThrownBy(() -> ChatFileInspector.inspect("note.docx", new ByteArrayInputStream(officeZip(true))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void documentPermissionDoesNotGrantImages() {
        Role files = custom(EnumSet.of(Permission.CHAT_ATTACH_FILE), EnumSet.noneOf(AttachmentFormat.class), null);
        User documents = new User();
        documents.setRoles(Set.of(files));
        var documentsOnly = policies.resolve(documents);
        assertThat(documentsOnly.formats()).contains(AttachmentFormat.PDF, AttachmentFormat.XLSX)
                .doesNotContain(AttachmentFormat.PNG, AttachmentFormat.JPEG);
        assertThat(documentsOnly.canAttachImage()).isFalse();

        Role images = custom(EnumSet.of(
                Permission.CHAT_ATTACH_IMAGE,
                Permission.CHAT_DOWNLOAD_IMAGE,
                Permission.CHAT_VIEW_IMAGE_THUMBNAIL,
                Permission.CHAT_VIEW_OCR_TEXT,
                Permission.CHAT_USE_IMAGE_OCR,
                Permission.CHAT_USE_IMAGE_VISION), EnumSet.noneOf(AttachmentFormat.class), null);
        User pictures = new User();
        pictures.setRoles(Set.of(images));
        var picturesOnly = policies.resolve(pictures);
        assertThat(picturesOnly.canUpload()).isTrue();
        assertThat(picturesOnly.formats()).containsExactlyInAnyOrder(AttachmentFormat.PNG, AttachmentFormat.JPEG);
        assertThat(picturesOnly.canDownload()).isFalse();
        assertThat(picturesOnly.canDownloadImage()).isTrue();
        assertThat(picturesOnly.canViewThumbnail()).isTrue();
        assertThat(picturesOnly.canViewOcr()).isTrue();
        assertThat(picturesOnly.canUseOcr()).isTrue();
        assertThat(picturesOnly.canUseVision()).isTrue();
    }

    private static Role custom(Set<Permission> permissions, Set<AttachmentFormat> formats, Long maxBytes) {
        Role role = new Role();
        role.setName("ROLE_CUSTOM_" + maxBytes);
        role.setPermissions(permissions);
        role.setAttachmentFormats(formats);
        role.setAttachmentMaxBytes(maxBytes);
        return role;
    }

    private static byte[] officeZip(boolean macro) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("[Content_Types].xml"));
            zip.write("<Types><Override PartName=\"/word/document.xml\"/></Types>".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            if (macro) {
                zip.putNextEntry(new ZipEntry("word/vbaProject.bin"));
                zip.write(new byte[]{1, 2, 3});
                zip.closeEntry();
            }
        }
        return out.toByteArray();
    }
}
