package com.hnp.privatechatbot.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.Department;
import com.hnp.privatechatbot.entity.Role;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.ChatBotRepository;
import com.hnp.privatechatbot.repository.DepartmentRepository;
import com.hnp.privatechatbot.repository.RoleRepository;
import com.hnp.privatechatbot.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** File bytes must pass through the real message converters, which service tests never reach. */
@SpringBootTest
class ChatAttachmentControllerTest {

    @Autowired WebApplicationContext wac;
    @Autowired RoleRepository roles;
    @Autowired UserRepository users;
    @Autowired DepartmentRepository departments;
    @Autowired ChatBotRepository bots;

    private MockMvc mvc;
    private ChatBot bot;
    private User owner;
    private User other;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(wac).apply(SecurityMockMvcConfigurers.springSecurity()).build();
        String tag = UUID.randomUUID().toString().substring(0, 8);
        Department department = new Department();
        department.setName("Files " + tag);
        department = departments.save(department);
        bot = new ChatBot();
        bot.setName("Files bot " + tag);
        bot.setDepartment(department);
        bot = bots.save(bot);
        owner = account("files-" + tag, department);
        other = account("other-" + tag, department);
    }

    @Test
    void ownerDownloadsTheExactBytesWithThePersianName() throws Exception {
        byte[] bytes = "سپرده ۵ میلیون ریال".getBytes(StandardCharsets.UTF_8);
        String id = upload("یادداشت.txt", "text/plain", bytes);

        MockHttpServletResponse response = mvc.perform(get(path(id, "download")).with(as(owner)))
                .andExpect(status().isOk())
                .andExpect(content().bytes(bytes))
                .andExpect(header().longValue(HttpHeaders.CONTENT_LENGTH, bytes.length))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "private, no-store"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andReturn().getResponse();
        ContentDisposition disposition = ContentDisposition.parse(response.getHeader(HttpHeaders.CONTENT_DISPOSITION));
        assertThat(disposition.isAttachment()).isTrue();
        assertThat(disposition.getFilename()).isEqualTo("یادداشت.txt");

        mvc.perform(get(path(id, "download")).with(as(other))).andExpect(status().is4xxClientError());
    }

    @Test
    void ownerSeesTheThumbnailAndDownloadsTheImage() throws Exception {
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(600, 300, BufferedImage.TYPE_INT_RGB), "png", png);
        String id = upload("photo.png", "image/png", png.toByteArray());

        byte[] thumbnail = mvc.perform(get(path(id, "thumbnail")).with(as(owner)))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.IMAGE_PNG))
                .andReturn().getResponse().getContentAsByteArray();
        assertThat(ImageIO.read(new ByteArrayInputStream(thumbnail)).getWidth()).isEqualTo(256);

        mvc.perform(get(path(id, "download")).with(as(owner)))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.IMAGE_PNG))
                .andExpect(content().bytes(png.toByteArray()));
        mvc.perform(get(path(id, "thumbnail")).with(as(other))).andExpect(status().is4xxClientError());
    }

    private String upload(String name, String type, byte[] bytes) throws Exception {
        String json = mvc.perform(multipart("/api/chat/attachments")
                        .file(new MockMultipartFile("file", name, type, bytes))
                        .param("chatbotId", bot.getId().toString())
                        .param("draftKey", UUID.randomUUID().toString()).with(as(owner)).with(csrf()))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        return new ObjectMapper().readTree(json).get("id").asText();
    }

    private static String path(String id, String action) {
        return "/api/chat/attachments/" + id + "/" + action;
    }

    private static org.springframework.test.web.servlet.request.RequestPostProcessor as(User who) {
        return user(who.getUsername()).roles("DEPT_ADMIN");
    }

    private User account(String name, Department department) {
        Role role = roles.findByName("ROLE_DEPT_ADMIN").orElseThrow();
        User account = new User();
        account.setUsername(name);
        account.setPassword("hash");
        account.setFullName(name);
        account.setRoles(new HashSet<>(Set.of(role)));
        account.setDepartments(new HashSet<>(Set.of(department)));
        return users.save(account);
    }
}
