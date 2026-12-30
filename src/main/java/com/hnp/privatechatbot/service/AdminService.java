package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.Department;
import com.hnp.privatechatbot.repository.ChatBotRepository;
import com.hnp.privatechatbot.repository.ChatMessageRepository;
import com.hnp.privatechatbot.repository.ChatSessionRepository;
import com.hnp.privatechatbot.repository.DepartmentRepository;
import com.hnp.privatechatbot.repository.KnowledgeDocumentRepository;
import com.hnp.privatechatbot.repository.UserRepository;
import com.hnp.privatechatbot.util.DepartmentHierarchyUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Business logic for the admin panel: department and chatbot lifecycle management,
 * department-scoped queries for {@code ROLE_DEPT_ADMIN}, and dashboard analytics aggregation.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AdminService {

    private final DepartmentRepository departmentRepository;
    private final ChatBotRepository chatBotRepository;
    private final UserRepository userRepository;
    private final ChatSessionRepository sessionRepository;
    private final ChatMessageRepository messageRepository;
    private final LlmService llmService;

    private KnowledgeDocumentRepository knowledgeDocumentRepository;
    private ChatbotDelegationService chatbotDelegationService;
    private TokenUsageLedgerService usageLedger;

    private RecordUsage recordUsage;

    /** Hosts allowed as model servers of chatbots. Empty allows every host. */
    @org.springframework.beans.factory.annotation.Value("${app.llm.allowed-hosts:}")
    private String allowedModelHosts = "";

    @Autowired(required = false)
    public void setUsageLedger(TokenUsageLedgerService usageLedger) {
        this.usageLedger = usageLedger;
    }

    @Autowired(required = false)
    public void setRecordUsage(RecordUsage recordUsage) {
        this.recordUsage = recordUsage;
    }

    @Autowired(required = false)
    public void setChatbotDelegationService(ChatbotDelegationService chatbotDelegationService) {
        this.chatbotDelegationService = chatbotDelegationService;
    }

    @Autowired(required = false)
    public void setKnowledgeDocumentRepository(KnowledgeDocumentRepository knowledgeDocumentRepository) {
        this.knowledgeDocumentRepository = knowledgeDocumentRepository;
    }

    // ── Department (Hierarchical) ─────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<Department> getAllDepartments() {
        log.debug("Fetching all departments in hierarchical order");
        return DepartmentHierarchyUtil.sortHierarchically(departmentRepository.findAll());
    }

    /**
     * Expands a set of directly assigned departments downward to include all child and deeper
     * descendant sub-departments (used for {@code ROLE_DEPT_ADMIN} authorization boundaries).
     */
    @Transactional(readOnly = true)
    public Set<Department> expandDepartmentsWithDescendants(Collection<Department> directDepartments) {
        if (directDepartments == null || directDepartments.isEmpty()) {
            return Collections.emptySet();
        }
        return DepartmentHierarchyUtil.expandWithDescendants(
                directDepartments, departmentRepository.findAll(), false);
    }

    @Transactional
    public Department saveDepartment(Department department) {
        boolean isNew = department.getId() == null;
        log.info("{} department: name={}", isNew ? "Creating" : "Updating", department.getName());
        if (department.getParent() != null && DepartmentHierarchyUtil.createsCycle(department.getId(), department.getParent())) {
            throw new IllegalArgumentException("امکان ایجاد حلقه در ساختار سلسله‌مراتبی واحدها وجود ندارد");
        }
        Department saved = departmentRepository.save(department);
        log.info("Department saved: id={}, name={}", saved.getId(), saved.getName());
        return saved;
    }

    /**
     * Creates or updates a department with an optional parent department ID, enforcing cycle safety.
     */
    @Transactional
    public Department saveDepartment(Department department, Long parentId) {
        if (parentId != null) {
            Department parent = departmentRepository.findById(parentId)
                    .orElseThrow(() -> new IllegalArgumentException("واحد والد انتخاب‌شده یافت نشد: " + parentId));
            if (DepartmentHierarchyUtil.createsCycle(department.getId(), parent)) {
                throw new IllegalArgumentException("امکان انتخاب خود واحد یا زیرمجموعه‌های آن به عنوان واحد والد وجود ندارد");
            }
            department.setParent(parent);
        } else {
            department.setParent(null);
        }
        return saveDepartment(department);
    }

    /** Deletes a department that nothing else refers to. */
    @Transactional
    public void deleteDepartment(Long id) {
        log.info("Deleting department: id={}", id);
        List<Department> children = departmentRepository.findByParentId(id);
        if (children != null && !children.isEmpty()) {
            throw new IllegalStateException("این واحد دارای زیرمجموعه است؛ ابتدا واحدهای زیرمجموعه را حذف یا واحد والد آن‌ها را تغییر دهید");
        }
        if (recordUsage != null) {
            departmentRepository.findById(id).ifPresent(d -> recordUsage.requireUnusedDepartment(id, d.getName()));
        }
        try {
            departmentRepository.deleteById(id);
            departmentRepository.flush();
        } catch (org.springframework.dao.DataIntegrityViolationException ex) {
            throw RecordUsage.refusedByDatabase(ex);
        }
        log.info("Department deleted: id={}", id);
    }

    // ── ChatBot ───────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<ChatBot> getAllChatBots() {
        log.debug("Fetching all chatbots");
        return chatBotRepository.findAll();
    }

    /** Returns chatbots belonging exclusively to the given departments (used for {@code ROLE_DEPT_ADMIN}). */
    @Transactional(readOnly = true)
    public List<ChatBot> getChatBotsForDepartments(Collection<Department> departments) {
        if (departments == null || departments.isEmpty()) {
            return Collections.emptyList();
        }
        return chatBotRepository.findByDepartmentIn(departments);
    }

    @Transactional(readOnly = true)
    public Optional<ChatBot> getChatBotById(Long id) {
        log.debug("Looking up chatbot by id={}", id);
        return chatBotRepository.findById(id);
    }

    /** Absent in unit tests, which then store keys as given. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ModelKeyCipher modelKeys;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ChatbotAccessService accessService;

    @Transactional
    public ChatBot saveChatBot(ChatBot chatBot) {
        boolean isNew = chatBot.getId() == null;
        log.info("{} chatbot: name={}, department={}, provider={}, ragEnabled={}, thinkingEnabled={}",
                isNew ? "Creating" : "Updating",
                chatBot.getName(),
                chatBot.getDepartment() != null ? chatBot.getDepartment().getName() : "null",
                chatBot.getLlmProvider(),
                chatBot.isRagEnabled(),
                chatBot.isThinkingEnabled());

        com.hnp.privatechatbot.util.OutboundAddress.requireModelServer(chatBot.getLlmBaseUrl(), allowedModelHosts);
        DocumentsOnlyPolicy.normalize(chatBot);
        if (modelKeys != null) {
            chatBot.setLlmApiKey(modelKeys.encrypt(chatBot.getLlmApiKey()));
        }
        ChatBot saved = chatBotRepository.save(chatBot);
        Long savedId = saved.getId();
        com.hnp.privatechatbot.util.AfterCommit.run(() -> llmService.evictCache(savedId));
        log.info("ChatBot saved: id={}, name={}", savedId, saved.getName());
        return saved;
    }

    /**
     * Atomically saves chatbot settings together with its further departments and managers in one transaction
     * so an invalid manager name or department never leaves partially committed bot changes active (A35).
     */
    @Transactional
    public ChatBot saveChatBotWithAccess(ChatBot chatBot,
                                         boolean withAccess,
                                         Collection<Long> furtherDepartmentIds,
                                         Collection<String> managerNames) {
        ChatBot saved = saveChatBot(chatBot);
        if (withAccess && accessService != null) {
            accessService.saveSettings(saved, furtherDepartmentIds, managerNames);
        }
        return saved;
    }

    /** Deletes a chatbot without conversations, files, documents or reports. Its group grants are removed with it. */
    @Transactional
    public void deleteChatBot(Long id) {
        log.info("Deleting chatbot: id={}", id);
        chatBotRepository.findById(id).ifPresent(chatBot -> {
            if (recordUsage != null) {
                recordUsage.requireUnusedChatBot(id, chatBot.getName());
            }
            if (chatbotDelegationService != null) {
                chatbotDelegationService.deleteGrantsForChatBot(id);
            }
            if (accessService != null) {
                accessService.deleteSettings(id);
            }
        });
        try {
            chatBotRepository.deleteById(id);
            chatBotRepository.flush();
        } catch (org.springframework.dao.DataIntegrityViolationException ex) {
            throw RecordUsage.refusedByDatabase(ex);
        }
        llmService.evictCache(id);
        log.info("ChatBot deleted: id={}", id);
    }

    @Transactional
    public void toggleChatBotActive(Long id) {
        log.info("Toggling active state of chatbot id={}", id);
        ChatBot bot = chatBotRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("ChatBot not found: " + id));
        bot.setActive(!bot.isActive());
        chatBotRepository.save(bot);
        log.info("ChatBot id={} is now active={}", id, bot.isActive());
    }

    // ── Dashboard & Analytics ─────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public Map<String, Long> getDashboardStats() {
        log.debug("Collecting dashboard statistics");
        Map<String, Long> stats = new LinkedHashMap<>();
        stats.put("users", userRepository.count());
        stats.put("departments", departmentRepository.count());
        stats.put("chatbots", chatBotRepository.count());
        stats.put("sessions", sessionRepository.count());
        stats.put("messages", messageRepository.count());
        stats.put("documents", knowledgeDocumentRepository != null ? knowledgeDocumentRepository.count() : 0L);
        long msgInput = messageRepository.sumTotalInputTokens();
        long msgOutput = messageRepository.sumTotalOutputTokens();
        long ledgerInput = usageLedger != null ? usageLedger.sumAllInputTokens() : 0L;
        long ledgerOutput = usageLedger != null ? usageLedger.sumAllOutputTokens() : 0L;
        stats.put("inputTokens", Math.max(msgInput, ledgerInput));
        stats.put("outputTokens", Math.max(msgOutput, ledgerOutput));
        return stats;
    }
}
