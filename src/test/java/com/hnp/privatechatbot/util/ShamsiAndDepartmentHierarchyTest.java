package com.hnp.privatechatbot.util;

import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.Department;
import com.hnp.privatechatbot.entity.Role;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.ChatBotRepository;
import com.hnp.privatechatbot.repository.ChatMessageRepository;
import com.hnp.privatechatbot.repository.ChatSessionRepository;
import com.hnp.privatechatbot.repository.DepartmentRepository;
import com.hnp.privatechatbot.repository.UserRepository;
import com.hnp.privatechatbot.service.AdminService;
import com.hnp.privatechatbot.service.ChatService;
import com.hnp.privatechatbot.service.LlmService;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionOperations;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Unit tests verifying exact Solar Hijri (Shamsi) calendar dates and multi-level
 * hierarchical department downward access inheritance.
 */
class ShamsiAndDepartmentHierarchyTest {

    @Test
    void shamsiDateUtil_convertsModernAndLeapYearDatesToExactDay() {
        ShamsiDateUtil util = new ShamsiDateUtil();

        // 2026-12-10 -> 19 Azar 1405 (1405/09/19)
        assertThat(ShamsiDateUtil.toJalali(2026, 12, 10)).containsExactly(1405, 9, 19);
        assertThat(util.format(LocalDateTime.of(2026, 12, 10, 9, 23)))
                .isEqualTo("۱۴۰۵/۰۹/۱۹ - ۰۹:۲۳");

        // Nowruz boundaries across leap and normal years
        assertThat(ShamsiDateUtil.toJalali(2024, 3, 20)).containsExactly(1403, 1, 1);
        assertThat(ShamsiDateUtil.toJalali(2025, 3, 21)).containsExactly(1404, 1, 1);
        assertThat(ShamsiDateUtil.toJalali(2026, 3, 21)).containsExactly(1405, 1, 1);
    }

    @Test
    void departmentHierarchy_expandsParentToChildrenAndGrandchildrenWithoutLeakingUpward() {
        Department it = dept(1L, "فناوری اطلاعات", null);
        Department helpdesk = dept(2L, "Helpdesk", it);
        Department l1 = dept(3L, "پشتیبانی سطح اول", helpdesk);
        Department network = dept(4L, "شبکه و زیرساخت", it);
        Department hr = dept(5L, "منابع انسانی", null);

        List<Department> all = List.of(hr, l1, network, it, helpdesk);

        assertThat(l1.getFullHierarchyName()).isEqualTo("فناوری اطلاعات › Helpdesk › پشتیبانی سطح اول");
        assertThat(l1.getHierarchyDepth()).isEqualTo(2);

        // User in parent IT inherits IT + Helpdesk + L1 + Network, but NOT HR
        Set<Department> itEffective = DepartmentHierarchyUtil.expandWithDescendants(Set.of(it), all, true);
        assertThat(itEffective).containsExactlyInAnyOrder(it, helpdesk, l1, network);

        // User in child Helpdesk inherits Helpdesk + L1, NOT parent IT or sibling Network
        Set<Department> helpdeskEffective = DepartmentHierarchyUtil.expandWithDescendants(Set.of(helpdesk), all, true);
        assertThat(helpdeskEffective).containsExactlyInAnyOrder(helpdesk, l1);

        // Cycle detection rejects setting IT's parent to its own descendant L1
        assertThat(DepartmentHierarchyUtil.createsCycle(it.getId(), l1)).isTrue();
        assertThat(DepartmentHierarchyUtil.createsCycle(it.getId(), hr)).isFalse();
    }

    @Test
    void chatService_allowsParentDepartmentUserToUseSubDepartmentChatBot() {
        ChatSessionRepository sessionRepo = mock(ChatSessionRepository.class);
        ChatMessageRepository msgRepo = mock(ChatMessageRepository.class);
        ChatBotRepository botRepo = mock(ChatBotRepository.class);
        DepartmentRepository deptRepo = mock(DepartmentRepository.class);
        LlmService llmService = mock(LlmService.class);

        ChatService chatService = new ChatService(sessionRepo, msgRepo, botRepo, llmService,
                TransactionOperations.withoutTransaction());
        chatService.setDepartmentRepository(deptRepo);

        Department it = dept(1L, "فناوری اطلاعات", null);
        Department helpdesk = dept(2L, "Helpdesk", it);
        when(deptRepo.findAll()).thenReturn(List.of(it, helpdesk));

        ChatBot helpdeskBot = new ChatBot();
        helpdeskBot.setId(55L);
        helpdeskBot.setName("Helpdesk Assistant");
        helpdeskBot.setDepartment(helpdesk);
        when(botRepo.findById(55L)).thenReturn(Optional.of(helpdeskBot));
        when(sessionRepo.save(any())).thenAnswer(inv -> {
            var s = (com.hnp.privatechatbot.entity.ChatSession) inv.getArgument(0);
            s.setId(900L);
            return s;
        });

        User itManager = new User();
        itManager.setId(10L);
        itManager.setUsername("it_member");
        itManager.setRoles(Set.of(new Role("ROLE_USER", "User")));
        itManager.setDepartments(Set.of(it));

        // Parent IT member can create a session on child Helpdesk chatbot
        var created = chatService.createSession(itManager, 55L);
        assertThat(created.getId()).isEqualTo(900L);

        // Conversely, Helpdesk-only user CANNOT access a parent IT-only chatbot
        ChatBot itCoreBot = new ChatBot();
        itCoreBot.setId(56L);
        itCoreBot.setName("IT Core Bot");
        itCoreBot.setDepartment(it);
        when(botRepo.findById(56L)).thenReturn(Optional.of(itCoreBot));

        User helpdeskAgent = new User();
        helpdeskAgent.setId(11L);
        helpdeskAgent.setUsername("hd_agent");
        helpdeskAgent.setRoles(Set.of(new Role("ROLE_USER", "User")));
        helpdeskAgent.setDepartments(Set.of(helpdesk));

        assertThatThrownBy(() -> chatService.createSession(helpdeskAgent, 56L))
                .isInstanceOf(SecurityException.class);
    }

    @Test
    void adminService_preventsDeletingParentDepartmentWithChildrenAndBlocksCycles() {
        DepartmentRepository deptRepo = mock(DepartmentRepository.class);
        AdminService adminService = new AdminService(
                deptRepo,
                mock(ChatBotRepository.class),
                mock(UserRepository.class),
                mock(ChatSessionRepository.class),
                mock(ChatMessageRepository.class),
                mock(LlmService.class));

        Department it = dept(1L, "IT", null);
        Department helpdesk = dept(2L, "Helpdesk", it);

        when(deptRepo.findByParentId(1L)).thenReturn(List.of(helpdesk));
        assertThatThrownBy(() -> adminService.deleteDepartment(1L))
                .isInstanceOf(IllegalStateException.class);

        when(deptRepo.findById(2L)).thenReturn(Optional.of(helpdesk));
        assertThatThrownBy(() -> adminService.saveDepartment(it, 2L))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static Department dept(Long id, String name, Department parent) {
        Department d = new Department();
        d.setId(id);
        d.setName(name);
        d.setActive(true);
        d.setParent(parent);
        return d;
    }
}
