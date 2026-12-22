# AGENTS.md — AI Agent & Vibe-Coding Guidelines

> **IMPORTANT FOR ALL AI CODING AGENTS:** Read this file and [CLAUDE.md](./CLAUDE.md) completely before planning, generating, or modifying any code in this repository.

## 1. Mandatory Core Principles (Non-Negotiable)

### 1.1. 100% Offline / Air-Gapped Operation
- This application is deployed in **strictly offline (air-gapped) enterprise environments** with zero internet connectivity at runtime.
- **Self-Contained UI & Assets:** Every CSS stylesheet, JavaScript library, icon set, font, SVG, and image MUST be bundled locally inside the project — either via Maven WebJars (`/webjars/**`) or inside `src/main/resources/static/**`.
- **Zero External Requests:** NEVER introduce external CDN links (`jsdelivr`, `unpkg`, `cdnjs`, `bootstrapcdn`, etc.), Google Fonts (`fonts.googleapis.com`), remote scripts, external avatars, or telemetry/analytics endpoints.
- Local LLM and embedding workflows (e.g., via local Ollama or internal OpenAI-compatible endpoints and local PostgreSQL + pgVector) must always work without external network dependencies.

### 1.2. Clean Code, Standard Architecture & Comprehensive Comments
- **Standard Layered Structure:** Strictly maintain the established Spring Boot package boundaries:
  - `config/` — Spring `@Configuration` beans, `@ConfigurationProperties` (`AuthProperties`), security filter chains, and startup initializers.
  - `security/` — Enterprise Active Directory / LDAPS provider, custom TLS truststore socket factory, brute-force `LoginAttempts` tracker, `LockoutAuthenticationManager`, and `UserPrincipal`.
  - `controller/` — Thin MVC (`@Controller`) and REST (`@RestController`) adapters handling HTTP routing, validation, and view/JSON responses.
  - `service/` — Business logic, transaction boundaries (`@Transactional`), access verification, LLM client caching, and RAG orchestration.
  - `repository/` — Spring Data JPA interfaces and custom JPQL queries.
  - `entity/` & `dto/` — Domain persistence models and request/response data transfer objects.
  - `util/` — Stateless helper components (e.g., `ShamsiDateUtil`).
- **Clean & Transparent Implementation:** Write readable, modular, self-explanatory code designed for easy long-term maintenance and extension. Avoid magic numbers, hidden side effects, duplicated logic, or overly monolithic methods.
- **Comment Everywhere:** Add clear, meaningful comments across the entire codebase:
  - Class-level Javadocs on every Java class/interface/record explaining its responsibility and architectural context.
  - Method-level Javadocs on public methods and non-trivial private helpers.
  - Inline comments explaining *why* non-obvious decisions, workarounds, or edge-case guards exist.
  - Clear section headers and explanatory comments in Thymeleaf HTML templates, CSS stylesheets, and frontend JavaScript functions.

### 1.3. English-Only Documentation & Code Comments
- **Repository-wide Markdown rule** — Write every Markdown file in English, including README.md, ROADMAP.md, AGENTS.md, CLAUDE.md and all nested documentation. This applies to headings, tables, comments, example prompts, sample payloads and code blocks. Use Unicode escapes or code point names when explaining language-specific characters. Keep localized test inputs in dedicated non-Markdown fixture files. Check new and edited Markdown for compliance before finishing a task.
- **100% English for Engineering Artifacts:** All Markdown files (`README.md`, `AGENTS.md`, `CLAUDE.md`, etc.), Javadocs, inline comments (in Java, HTML, CSS, JS, SQL, XML, and `.properties`), log statements, exception messages, and commit/developer notes MUST be written strictly in **English**.
- **End-User UI Language:** Only the user-facing UI strings rendered in the browser (Thymeleaf template labels, placeholders, alerts, RTL interface copy) are in **Persian (Farsi)**. Even inside Persian HTML templates, all developer comments (`<!-- ... -->`, `/* ... */`, `// ...`) must be written in English.

---

## 2. Key Technical Guardrails

1. **Circular Dependency Prevention:** Keep `PasswordEncoder` in `AppConfig` (never move it to `SecurityConfig`).
2. **Thymeleaf 3.1+ Expression Security:** Never interpolate string variables directly inside `th:onclick` or inline JS event handlers. Always bind data to `th:data-*` attributes and read `element.dataset.*` in JavaScript. The enforced content security policy blocks all inline scripts and `on*` attributes, so use `data-click` and `window.PcbUI.actions` (see CLAUDE.md).
3. **Bootstrap RTL Layout Semantics:** All pages use `lang="fa" dir="rtl"` with `bootstrap.rtl.min.css`. Remember that horizontal start/end directions are mirrored in RTL (`justify-content-start` aligns to the right; `justify-content-end` aligns to the left).
4. **LLM & Embedding Bean Wiring:** Ollama chat and embedding auto-configurations are intentionally excluded in `application.properties` so `AppConfig` and `LlmService` can manage global and per-chatbot clients without Spring bean ambiguity.
5. **Custom Authorization Headers:** Preserve the HTTP client interceptor in `AppConfig` and `LlmService` that supports both `Bearer <key>` and `apikey <key>`.
6. **Graceful RAG Degradation:** Vector store failures in `LlmService.retrieveRagContext()` must be caught and logged so chat continues working even when pgVector is unavailable.

---

## 3. Build, Test & Verification Workflow

Before finishing any coding task, verify compilation and run the automated test suite:

```bash
# Run all unit, repository, and MockMvc controller tests (uses in-memory H2)
./mvnw test

# Windows PowerShell / CMD
.\mvnw.cmd test
```

- Every new service feature or endpoint should include corresponding JUnit 5 / Mockito / MockMvc tests under `src/test/java/com/hnp/privatechatbot/`.
- Ensure zero external network calls are required for `./mvnw test` to pass once dependencies are cached.
- Refer to [CLAUDE.md](./CLAUDE.md) for detailed architecture notes, entity maps, RAG metadata conventions, and environment variables.
