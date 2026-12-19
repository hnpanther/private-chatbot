package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.entity.AppSetting;
import com.hnp.privatechatbot.repository.AppSettingRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Product name and login mark are stored as settings and a local PNG. */
class BrandSettingTest {

    @TempDir
    Path dataDir;

    @Test
    void blankTextKeepsTheBuiltInNameAndALogoReplacesTheIcon() throws Exception {
        AppSettingRepository repository = mock(AppSettingRepository.class);
        when(repository.findBySettingKey(any())).thenReturn(Optional.empty());
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
        AppSettingService settings = new AppSettingService(repository);
        ReflectionTestUtils.setField(settings, "dataDir", dataDir.toString());

        assertThat(settings.brand().title()).isEqualTo(AppSettingService.DEFAULT_BRAND_TITLE);
        assertThat(settings.brand().subtitle()).isEqualTo(AppSettingService.DEFAULT_BRAND_SUBTITLE);
        assertThat(settings.brand().logo()).isFalse();

        settings.updateBrand("  ", "دانش واحد", png(), false, "admin");
        when(repository.findBySettingKey(AppSettingService.KEY_BRAND_TITLE))
                .thenReturn(Optional.of(new AppSetting(AppSettingService.KEY_BRAND_TITLE, AppSettingService.DEFAULT_BRAND_TITLE)));
        when(repository.findBySettingKey(AppSettingService.KEY_BRAND_SUBTITLE))
                .thenReturn(Optional.of(new AppSetting(AppSettingService.KEY_BRAND_SUBTITLE, "دانش واحد")));

        AppSettingService.Brand brand = settings.brand();
        assertThat(brand.title()).isEqualTo(AppSettingService.DEFAULT_BRAND_TITLE);
        assertThat(brand.subtitle()).isEqualTo("دانش واحد");
        assertThat(brand.logo()).isTrue();
        assertThat(settings.logoBytes()).startsWith((byte) 0x89, (byte) 'P', (byte) 'N', (byte) 'G');

        assertThatThrownBy(() -> settings.updateBrand("x".repeat(81), "زیر", null, false, "admin"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static byte[] png() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB), "png", out);
        return out.toByteArray();
    }
}
