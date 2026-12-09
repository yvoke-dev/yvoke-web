package de.palsoftware.yvoke.chat.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oidcLogin;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import de.palsoftware.yvoke.chat.core.model.Conversation;
import de.palsoftware.yvoke.chat.core.model.ConversationSetting;
import de.palsoftware.yvoke.chat.core.model.Message;
import de.palsoftware.yvoke.chat.core.repository.FeedbackRepository;
import de.palsoftware.yvoke.chat.core.repository.MessageRepository;
import de.palsoftware.yvoke.chat.core.service.ChatConversationService;
import de.palsoftware.yvoke.chat.orchestration.OrchestratorProfile;
import de.palsoftware.yvoke.chat.orchestration.OrchestratorProfileRepository;
import de.palsoftware.yvoke.shared.user.repository.UserRepository;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.ModelAndView;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = "app.security.mock=true")
public class ChatThreadRenderingIT {

    @Autowired private WebApplicationContext context;

    @Autowired private UserRepository userRepository;

    @Autowired private JdbcClient jdbcClient;

    @Autowired private ChatConversationService chatConversationService;

    @Autowired private MessageRepository messageRepository;

    @Autowired private FeedbackRepository feedbackRepository;

    @Autowired private OrchestratorProfileRepository orchestratorProfileRepository;

    private MockMvc mockMvc;

    @BeforeEach
    public void setup() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    @AfterEach
    public void tearDown() {
        SecurityContextHolder.clearContext();
    }

    /**
     * The startup sweep is an UNFILTERED global {@code UPDATE messages SET status='error',
     * content='⚠️ *[Generation interrupted (system restart)]*'} whose only scope is {@code WHERE
     * status = 'generating'}. It fires automatically on every boot
     * ({@code @EventListener(ApplicationReadyEvent)}), has no user or conversation filter, swallows
     * its own exceptions, and {@code messages.status} carries no CHECK constraint to backstop it.
     * Widen or drop that predicate — or generalise it to {@code status <> 'done'} when a new
     * in-flight status is added — and the next {@code ./redeploy.sh} silently replaces the CONTENT
     * of every message of every user with the interrupt marker, reported as an INFO log line. The
     * terminal-row assertions are the load-bearing half.
     */
    @Test
    public void theStartupSweepTouchesOnlyGeneratingRowsAndLeavesFinishedAnswersIntact() {
        userRepository.upsert("sweep-oid", "sweep@local", "Sweep User");
        setSecurityContext("sweep-oid", "sweep@local", "Sweep User");
        UUID convId = chatConversationService.createConversation().id();

        UUID generating = UUID.randomUUID();
        UUID done = UUID.randomUUID();
        UUID errored = UUID.randomUUID();
        UUID cancelled = UUID.randomUUID();
        messageRepository.save(
                new Message(
                        generating,
                        convId,
                        "assistant",
                        "",
                        null,
                        List.of(),
                        List.of(),
                        Instant.now(),
                        0,
                        0,
                        0,
                        0,
                        0,
                        "generating",
                        "m"));
        messageRepository.save(
                new Message(
                        done,
                        convId,
                        "assistant",
                        "kept answer",
                        null,
                        List.of(),
                        List.of(),
                        Instant.now(),
                        1,
                        1,
                        2,
                        0,
                        0,
                        "done",
                        "m"));
        messageRepository.save(
                new Message(
                        errored,
                        convId,
                        "assistant",
                        "prior failure",
                        null,
                        List.of(),
                        List.of(),
                        Instant.now(),
                        0,
                        0,
                        0,
                        0,
                        0,
                        "error",
                        "m"));
        messageRepository.save(
                new Message(
                        cancelled,
                        convId,
                        "assistant",
                        "stopped by the user",
                        null,
                        List.of(),
                        List.of(),
                        Instant.now(),
                        0,
                        0,
                        0,
                        0,
                        0,
                        "cancelled",
                        "m"));

        UUID freshGenerating = UUID.randomUUID();
        messageRepository.save(
                new Message(
                        freshGenerating,
                        convId,
                        "assistant",
                        "",
                        null,
                        List.of(),
                        List.of(),
                        Instant.now(),
                        0,
                        0,
                        0,
                        0,
                        0,
                        "generating",
                        "m"));
        jdbcClient
                .sql(
                        "UPDATE messages SET updated_at = CURRENT_TIMESTAMP - INTERVAL '20 minutes' WHERE id = :id")
                .param("id", generating)
                .update();

        messageRepository.resetStaleGeneratingMessages(Duration.ofMinutes(15));

        assertThat(messageRepository.findById(generating).orElseThrow().status())
                .isEqualTo("error");
        assertThat(messageRepository.findById(generating).orElseThrow().content())
                .contains("Generation interrupted");
        assertThat(messageRepository.findById(freshGenerating).orElseThrow().status())
                .as(
                        "a fresh generating message must not be marked interrupted during rolling deploy")
                .isEqualTo("generating");

        // Nothing terminal may be rewritten — not its status and not its content.
        assertThat(messageRepository.findById(done).orElseThrow())
                .satisfies(m -> assertThat(m.status()).isEqualTo("done"))
                .satisfies(m -> assertThat(m.content()).isEqualTo("kept answer"));
        assertThat(messageRepository.findById(errored).orElseThrow().content())
                .isEqualTo("prior failure");
        assertThat(messageRepository.findById(cancelled).orElseThrow())
                .satisfies(m -> assertThat(m.status()).isEqualTo("cancelled"))
                .satisfies(m -> assertThat(m.content()).isEqualTo("stopped by the user"));
    }

    @Test
    public void aHeartbeatedGeneratingMessageSurvivesTheStaleSweepWhileAnUnheartbeatedOneIsReset() {
        userRepository.upsert("heartbeat-oid", "heartbeat@local", "Heartbeat User");
        setSecurityContext("heartbeat-oid", "heartbeat@local", "Heartbeat User");
        UUID convId = chatConversationService.createConversation().id();

        UUID heartbeated = UUID.randomUUID();
        UUID stale = UUID.randomUUID();
        messageRepository.save(
                new Message(
                        heartbeated,
                        convId,
                        "assistant",
                        "",
                        null,
                        List.of(),
                        List.of(),
                        Instant.now(),
                        0,
                        0,
                        0,
                        0,
                        0,
                        "generating",
                        "m"));
        messageRepository.save(
                new Message(
                        stale,
                        convId,
                        "assistant",
                        "",
                        null,
                        List.of(),
                        List.of(),
                        Instant.now(),
                        0,
                        0,
                        0,
                        0,
                        0,
                        "generating",
                        "m"));

        jdbcClient
                .sql(
                        "UPDATE messages SET updated_at = CURRENT_TIMESTAMP - INTERVAL '10 minutes' WHERE id IN (:h, :s)")
                .param("h", heartbeated)
                .param("s", stale)
                .update();

        messageRepository.refreshGeneratingHeartbeat(heartbeated);
        messageRepository.resetStaleGeneratingMessages(Duration.ofMinutes(5));

        assertThat(messageRepository.findById(heartbeated).orElseThrow().status())
                .as(
                        "a generating message whose heartbeat was refreshed must survive the stale sweep")
                .isEqualTo("generating");
        assertThat(messageRepository.findById(stale).orElseThrow().status())
                .as("an unheartbeated generating message older than 5m must be marked error")
                .isEqualTo("error");
        assertThat(messageRepository.findById(stale).orElseThrow().content())
                .contains("Generation interrupted");
    }

    /**
     * {@code GET /chat/{id}} carries two contracts that no test reaches today, and one request
     * proves both.
     *
     * <p><b>404 vs 403 is asymmetric.</b> An unknown conversation id must be a 404 for everyone,
     * while a foreign private one is a 403 — and only the 403 half is pinned (in {@code
     * ChatConversationServiceTest}). Nothing anywhere requests {@code /chat/<unknown uuid>}, so
     * replacing {@code getConversation(id).orElseThrow(...)} with a bare {@code else} that treats
     * an unknown id as a fresh thread would silently render an empty new chat: the user follows a
     * stale link, sees a working page, and never learns the conversation is gone.
     *
     * <p><b>The model attribute set is the template's whole contract.</b> {@code chat/thread.html}
     * reads {@code conversation}, {@code messages}, {@code allowedModels}, {@code settings}, {@code
     * feedbacks}, {@code prompts}, {@code isReadOnly}, {@code playbookValidationEnabled} and {@code
     * orchestratorProfiles}. The three existing rendering ITs in this class assert only on HTML
     * substrings of the message content, which survive an attribute going missing — Thymeleaf
     * iterates a null collection as empty and {@code th:if} on a null reads as false. So dropping
     * one turns a legitimate conversation into a silently degraded page (an empty model picker, no
     * playbook list, a read-write thread rendered read-only) or, for the attributes the template
     * dereferences, a 500 — with the failure visible only in production. Asserting on the model
     * rather than on rendered HTML is deliberate: the render is exactly what fails to notice.
     */
    @Test
    public void anUnknownConversationIdIs404AndAVisibleOneCarriesTheFullThreadModel()
            throws Exception {
        String userOid = "thread-model-user-oid";
        userRepository.upsert(userOid, "thread-model@local", "Thread Model User");
        setSecurityContext(userOid, "thread-model@local", "Thread Model User");
        var login = testUserLogin(userOid, "thread-model@local", "Thread Model User");

        // Not "someone else's" — an id that belongs to no conversation at all, which is a 404 for
        // every caller including an admin.
        mockMvc.perform(get("/chat/" + UUID.randomUUID()).with(login).with(csrf()))
                .andExpect(status().isNotFound());

        // Re-seed: MockMvc's security filter clears SecurityContextHolder after every request, and
        // createConversation() resolves its owner from the holder. Without this the conversation is
        // created with no owner and the GET below is a 403 rather than the 200 under test.
        setSecurityContext(userOid, "thread-model@local", "Thread Model User");
        Conversation conv = chatConversationService.createConversation();
        UUID convId = conv.id();
        messageRepository.save(
                new Message(
                        UUID.randomUUID(),
                        convId,
                        "assistant",
                        "an answer",
                        "oim-ask",
                        List.of(),
                        List.of(),
                        Instant.now(),
                        1,
                        1,
                        2,
                        0,
                        0,
                        "done",
                        "m"));

        MvcResult result =
                mockMvc.perform(get("/chat/" + convId).with(login).with(csrf()))
                        .andExpect(status().isOk())
                        .andReturn();

        ModelAndView mav = result.getModelAndView();
        assertThat(mav).isNotNull();
        Map<String, Object> viewModel = mav.getModel();

        assertThat(viewModel)
                .as(
                        "every attribute chat/thread.html reads must be present — a missing one degrades "
                                + "the page silently rather than failing the render")
                .containsKeys(
                        "conversation",
                        "messages",
                        "allowedModels",
                        "settings",
                        "feedbacks",
                        "prompts",
                        "isReadOnly",
                        "playbookValidationEnabled",
                        "orchestratorProfiles",
                        "isPlaybookLocked",
                        "lockedPlaybookName",
                        "lockedPlaybookVersion")
                .doesNotContainKey("lockedPlaybookTitle");

        assertThat(((Conversation) viewModel.get("conversation")).id()).isEqualTo(convId);
        assertThat((List<?>) viewModel.get("messages")).hasSize(1);
        // The model picker is populated from the same whitelist createConversation() seeds the
        // conversation's model from, so an empty list here means the picker offers nothing at all.
        assertThat((List<?>) viewModel.get("allowedModels")).isNotEmpty();
        Object settings = viewModel.get("settings");
        assertThat(settings).isInstanceOf(Map.class);
        assertThat(((Map<?, ?>) settings).get("model")).isNotNull();
        assertThat(viewModel.get("isReadOnly")).isEqualTo(false);
        assertThat(viewModel.get("playbookValidationEnabled")).isInstanceOf(Boolean.class);

        String html = result.getResponse().getContentAsString();
        assertThat(html)
                .as(
                        "the model picker options keep the wire ID as value while rendering the friendly label")
                .contains(
                        "<option value=\"deepseek/deepseek-v4.1-flash-1017\">OpenRouter - DeepSeek 4.1 Flash</option>")
                .contains(">Gemini - 3.8 Flash</option>")
                .contains("feedback-buttons-container")
                .contains("feedback-thumbs-up");

        // A read-only thread (e.g. a claude-plugin feedback conversation) hides the rating buttons.
        jdbcClient
                .sql("UPDATE conversations SET source = 'claude-plugin' WHERE id = :id")
                .param("id", convId)
                .update();
        MvcResult readOnlyResult =
                mockMvc.perform(get("/chat/" + convId).with(login).with(csrf()))
                        .andExpect(status().isOk())
                        .andReturn();
        assertThat(readOnlyResult.getModelAndView().getModel().get("isReadOnly")).isEqualTo(true);
        String readOnlyHtml = readOnlyResult.getResponse().getContentAsString();
        assertThat(readOnlyHtml)
                .doesNotContain("feedback-buttons-container")
                .doesNotContain("feedback-thumbs-up");
        jdbcClient
                .sql("UPDATE conversations SET source = 'web' WHERE id = :id")
                .param("id", convId)
                .update();

        // Cleanup (the security filter clears the holder after each MockMvc request).
        setSecurityContext(userOid, "thread-model@local", "Thread Model User");
        chatConversationService.deleteConversation(convId);
    }

    /**
     * {@code messages.model} is what the thread's model badge and the per-message half of the cost
     * views read, and it is written ONCE — by {@code save}, when the assistant placeholder row is
     * created. Every later write goes through {@code updateContentAndStatus}, and three of its six
     * production call sites pass {@code model = null} on purpose: the orchestrated path has no
     * single model to name, since the orchestrator, the specialists and the reviewer each run their
     * own. {@code COALESCE(:model, model)} is what makes "I have nothing to say about the model"
     * mean "leave it alone" rather than "blank it".
     *
     * <p>Turning that into a plain {@code model = :model} reads like removing a redundant wrapper —
     * every other column in the same SET list is assigned directly — and it fails silently: the row
     * is still updated, the status is still correct, the answer still renders, and only the model
     * attribution disappears. No unit test can see it either, because the repository is mocked
     * everywhere upstream ({@code ChatMessageServiceTest} verifies the ARGUMENTS passed to this
     * method, never the SQL's effect), so an IT against a real Postgres is the only place the
     * COALESCE exists at all.
     */
    @Test
    public void anUpdateWithNoModelKeepsTheModelAlreadyOnTheRow() {
        userRepository.upsert("coalesce-oid", "coalesce@local", "Coalesce User");
        setSecurityContext("coalesce-oid", "coalesce@local", "Coalesce User");
        UUID convId = chatConversationService.createConversation().id();

        UUID messageId = UUID.randomUUID();
        messageRepository.save(
                new Message(
                        messageId,
                        convId,
                        "assistant",
                        "",
                        null,
                        List.of(),
                        List.of(),
                        Instant.now(),
                        null,
                        null,
                        null,
                        null,
                        null,
                        "generating",
                        "gemini-3.6-flash"));

        // The orchestrated finish: content, tokens and status are known, the model is not.
        messageRepository.updateContentAndStatus(
                messageId,
                "the final answer",
                List.of(),
                List.of(),
                10,
                20,
                30,
                0,
                5,
                "done",
                null);

        Message stored = messageRepository.findById(messageId).orElseThrow();
        assertThat(stored.model())
                .as(
                        "a null model means 'unchanged', never 'blank it' — this row's model is the only "
                                + "record of which model produced it")
                .isEqualTo("gemini-3.6-flash");
        // ...and the update genuinely happened, so the assertion above is not passing because the
        // whole statement was a no-op.
        assertThat(stored.status()).isEqualTo("done");
        assertThat(stored.content()).isEqualTo("the final answer");

        // A non-null model still wins, so COALESCE is not simply ignoring the parameter.
        messageRepository.updateContentAndStatus(
                messageId,
                "the final answer",
                List.of(),
                List.of(),
                10,
                20,
                30,
                0,
                5,
                "done",
                "gemini-3.6-pro");
        assertThat(messageRepository.findById(messageId).orElseThrow().model())
                .isEqualTo("gemini-3.6-pro");
    }

    /**
     * {@code ConversationRepository.listAll} is {@code ORDER BY created_at DESC, id ASC} and it is
     * the ONLY read behind the sidebar — the conversation list, every folder, the tag vocabulary
     * derived from it, and the {@code SIDEBAR_LIMIT = 100} page it is cut to. Neither half is
     * pinned anywhere: {@code ConversationRepositoryTest} mocks {@code JdbcClient} and asserts on
     * SQL substrings, and {@code ChatConversationServiceTest} stubs {@code listAll} with a
     * ready-made list, so both stay green whatever the ORDER BY says.
     *
     * <p>The {@code id ASC} tie-break is the same defect family as the desktop-sync incident
     * recorded in CLAUDE.md, and {@code create} makes it reachable: it stamps {@code created_at}
     * with {@code CURRENT_TIMESTAMP}, which Postgres freezes for the whole TRANSACTION, so any
     * batch that creates more than one conversation in one transaction ties. Drop the tie-break and
     * the order among tied rows is whatever the plan happens to return — and because the list is
     * paged with LIMIT/OFFSET, an unstable order does not merely look untidy, it repeats and skips
     * conversations across pages, which is how a chat silently disappears from a user's sidebar.
     *
     * <p>The collision is forced with an explicit UPDATE — nothing else makes the tie-break
     * observable — and the rows are stamped far in the FUTURE so they occupy the head of the list
     * regardless of what other ITs have left in the table. The UPDATEs are applied in descending id
     * order so the physical row order left behind is the exact reverse of the answer required,
     * which is what a plan returning rows in heap order would produce. Postgres orders {@code uuid}
     * by its 16 bytes, i.e. lexicographically over the canonical lower-case hex — NOT {@code
     * UUID.compareTo}, which compares the halves as SIGNED longs and disagrees whenever the top bit
     * is set.
     */
    @Test
    public void theSidebarListIsOrderedByCreatedAtDescendingThenIdAscending() {
        String userOid = "sidebar-order-user-oid";
        userRepository.upsert(userOid, "sidebar-order@local", "Sidebar Order User");
        setSecurityContext(userOid, "sidebar-order@local", "Sidebar Order User");

        List<UUID> newer = new ArrayList<>();
        List<UUID> older = new ArrayList<>();
        List<UUID> created = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            UUID id = chatConversationService.createConversation().id();
            created.add(id);
            (i < 3 ? older : newer).add(id);
        }

        List<UUID> stampOrder = new ArrayList<>(created);
        stampOrder.sort(Comparator.comparing(UUID::toString).reversed());
        for (UUID id : stampOrder) {
            jdbcClient
                    .sql("UPDATE conversations SET created_at = :ts::timestamptz WHERE id = :id")
                    .param(
                            "ts",
                            newer.contains(id)
                                    ? "2999-01-02 00:00:00+00"
                                    : "2999-01-01 00:00:00+00")
                    .param("id", id)
                    .update();
        }

        List<UUID> expected = new ArrayList<>();
        newer.stream().sorted(Comparator.comparing(UUID::toString)).forEach(expected::add);
        older.stream().sorted(Comparator.comparing(UUID::toString)).forEach(expected::add);

        List<UUID> actual =
                chatConversationService.listAllConversations(100, 0).stream()
                        .map(Conversation::id)
                        .limit(6)
                        .toList();

        assertThat(actual)
                .as(
                        "newest first, and a created_at tie resolved by id ASC — anything else makes the "
                                + "paged sidebar repeat and skip conversations")
                .isEqualTo(expected);

        for (UUID id : created) {
            chatConversationService.deleteConversation(id);
        }
    }

    private void setSecurityContext(String oid, String email, String name) {
        OidcUser oidcUser = mock(OidcUser.class);
        when(oidcUser.getClaimAsString("oid")).thenReturn(oid);
        when(oidcUser.getClaimAsString("name")).thenReturn(name);
        when(oidcUser.getClaimAsString("email")).thenReturn(email);

        Authentication auth = mock(Authentication.class);
        when(auth.isAuthenticated()).thenReturn(true);
        when(auth.getPrincipal()).thenReturn(oidcUser);

        List<GrantedAuthority> authorities =
                List.of(
                        new SimpleGrantedAuthority("ROLE_USER"),
                        new SimpleGrantedAuthority("AREA_USER_OIM"));
        when(auth.getAuthorities()).thenAnswer(inv -> authorities);

        SecurityContext secContext = SecurityContextHolder.createEmptyContext();
        secContext.setAuthentication(auth);
        SecurityContextHolder.setContext(secContext);
    }

    private static SecurityMockMvcRequestPostProcessors.OidcLoginRequestPostProcessor testUserLogin(
            String oid, String email, String name) {
        return oidcLogin()
                .idToken(token -> token.claim("oid", oid).claim("name", name).claim("email", email))
                .authorities(
                        new SimpleGrantedAuthority("ROLE_USER"),
                        new SimpleGrantedAuthority("AREA_USER_OIM"));
    }

    @Test
    @DisplayName(
            "Guards thread.html against raw unescaped regex brackets inside th:inline='javascript' blocks")
    public void testThymeleafInlineScriptBracketSafety() throws IOException {
        Path templatePath = Paths.get("src/main/resources/templates/chat/thread.html");
        String content = Files.readString(templatePath, StandardCharsets.UTF_8);

        Pattern scriptInlinePattern =
                Pattern.compile("<script[^>]*th:inline=\"javascript\"[^>]*>([\\s\\S]*?)</script>");
        Matcher matcher = scriptInlinePattern.matcher(content);

        List<String> violations = new ArrayList<>();
        while (matcher.find()) {
            String scriptBody = matcher.group(1);

            // Check for raw literal regex bracket patterns like .replace(/\[.../g)
            Pattern unsafeBracketRegexPattern = Pattern.compile("\\.replace\\s*\\(\\s*/\\\\x5B");
            Matcher unsafeMatcher = unsafeBracketRegexPattern.matcher(scriptBody);
            while (unsafeMatcher.find()) {
                violations.add(unsafeMatcher.group());
            }
        }

        assertThat(violations)
                .as(
                        "Found unsafe raw regex brackets in th:inline='javascript' script blocks that crash Thymeleaf parsing! Use new RegExp('\\x5B...\\x5D', 'g') instead.")
                .isEmpty();
    }

    @Test
    @DisplayName(
            "Guards the chat thread script against Temporal Dead Zone (TDZ) ReferenceErrors on page initialization")
    public void testInlineScriptVariableDeclarationOrderBeforeInitialization() throws IOException {
        // The chat-thread JS was extracted to static/js/chat/thread.js (MNT-02); the TDZ hazard is
        // a
        // JS-runtime concern that follows the code, so the guard now scans the extracted script.
        Path scriptPath = Paths.get("src/main/resources/static/js/chat/thread.js");
        String scriptBody = Files.readString(scriptPath, StandardCharsets.UTF_8);

        List<String> violations = new ArrayList<>();
        int applyOrchestratorIdx = scriptBody.indexOf("applyOrchestratorModeUI();");
        int autocompletePopupDeclIdx = scriptBody.indexOf("const autocompletePopup =");
        int filteredPromptsDeclIdx = scriptBody.indexOf("let filteredAutocompletePrompts =");

        if (applyOrchestratorIdx != -1) {
            if (autocompletePopupDeclIdx != -1 && autocompletePopupDeclIdx > applyOrchestratorIdx) {
                violations.add(
                        "autocompletePopup declared after top-level applyOrchestratorModeUI() call");
            }
            if (filteredPromptsDeclIdx != -1 && filteredPromptsDeclIdx > applyOrchestratorIdx) {
                violations.add(
                        "filteredAutocompletePrompts declared after top-level applyOrchestratorModeUI() call");
            }
        }

        assertThat(violations)
                .as(
                        "Found top-level script statements that execute before const/let variables (TDZ violation) causing Uncaught ReferenceError on page load!")
                .isEmpty();
    }

    /**
     * {@code ChatMessageService.getMessages} is a single {@code findByConversationId(id, 100, 0)}
     * and it feeds TWO consumers: the rendered thread and the history handed to the model. No test
     * anywhere seeds more than a handful of messages, so neither half of that one line is
     * exercised.
     *
     * <p><b>The cap.</b> Raising or losing it silently changes prompt size and therefore cost on
     * every long thread — nothing errors, the page simply renders more and the next turn bills
     * more.
     *
     * <p><b>The total order.</b> {@code ORDER BY created_at ASC, id ASC} is the fix for the
     * desktop-sync incident: a batched write inside one transaction used to stamp every row with
     * the same {@code CURRENT_TIMESTAMP}, so the ORDER BY fell through to a random v4 {@code id}
     * and whole turns rendered answer-above-question — stably, because the covering index
     * reproduces the same wrong order on every read, and that scrambled log then becomes LLM
     * history on rehydration. {@code save} now uses {@code clock_timestamp()}, so this test has to
     * force the collision itself with an explicit UPDATE; that is the only way to make the
     * tie-break observable at all. Note Postgres orders {@code uuid} by its 16 bytes, i.e.
     * lexicographically over the canonical lower-case hex — NOT {@code UUID.compareTo}, which
     * compares the halves as SIGNED longs and disagrees whenever the top bit is set.
     */
    @Test
    public void theThreadRendersAtMostOneHundredMessagesAndInATotalOrder() throws Exception {
        String userOid = "thread-cap-user-oid";
        userRepository.upsert(userOid, "thread-cap@local", "Thread Cap User");
        setSecurityContext(userOid, "thread-cap@local", "Thread Cap User");

        Conversation conv = chatConversationService.createConversation();
        UUID convId = conv.id();

        // Two batches, each stamped with ONE created_at — exactly what a transactional batch write
        // produces, which leaves `id ASC` as the only thing deciding the order within a batch.
        List<UUID> older = new ArrayList<>();
        List<UUID> newer = new ArrayList<>();
        for (int i = 0; i < 105; i++) {
            UUID id = UUID.randomUUID();
            boolean isOlder = i < 60;
            (isOlder ? older : newer).add(id);
            messageRepository.save(
                    new Message(
                            id,
                            convId,
                            (i % 2 == 0) ? "user" : "assistant",
                            "message " + i,
                            null,
                            List.of(),
                            List.of(),
                            Instant.now(),
                            0,
                            0,
                            0,
                            0,
                            0,
                            "done",
                            "m"));
            jdbcClient
                    .sql("UPDATE messages SET created_at = :ts::timestamptz WHERE id = :id")
                    .param("ts", isOlder ? "2020-01-01 00:00:00+00" : "2020-01-02 00:00:00+00")
                    .param("id", id)
                    .update();
        }

        List<UUID> expected = new ArrayList<>();
        older.stream().sorted(Comparator.comparing(UUID::toString)).forEach(expected::add);
        newer.stream().sorted(Comparator.comparing(UUID::toString)).forEach(expected::add);

        var login = testUserLogin(userOid, "thread-cap@local", "Thread Cap User");
        MvcResult result =
                mockMvc.perform(get("/chat/" + convId).with(login).with(csrf()))
                        .andExpect(status().isOk())
                        .andReturn();

        ModelAndView mav = result.getModelAndView();
        assertThat(mav).isNotNull();
        List<?> rendered = (List<?>) mav.getModel().get("messages");

        assertThat(rendered)
                .as(
                        "the thread is capped at 100 messages, and the same call bounds the history handed "
                                + "to the model — changing the cap changes prompt size and cost with no signal")
                .hasSize(100);
        assertThat(rendered.stream().map(m -> ((Message) m).id()).toList())
                .as(
                        "latest 100 messages in created_at ASC then id ASC order: a tie resolved by "
                                + "anything else scrambles the turn, and the same list is what rehydrates LLM history")
                .isEqualTo(expected.subList(5, 105));

        // Cleanup (the security filter clears the holder after each MockMvc request).
        setSecurityContext(userOid, "thread-cap@local", "Thread Cap User");
        chatConversationService.deleteConversation(convId);
    }

    @Test
    @DisplayName("Renders AD sync permissions answer via MockMvc HTTP GET /chat/{id} with 200 OK")
    public void testThreadRenderingWithPermissionsAndRawUuidCitations() throws Exception {
        String userOid = "rendering-test-user-oid";
        userRepository.upsert(userOid, "rendering-test@local", "Rendering Test User");
        setSecurityContext(userOid, "rendering-test@local", "Rendering Test User");

        Conversation conv = chatConversationService.createConversation();
        UUID convId = conv.id();

        String rawContent =
                "While it is theoretically possible to perform imports with only **Read** permissions and full synchronization with **Write** permissions [4b7b0f51-6293-4cd6-8f4b-5a66adf42742], the default configuration in One Identity Manager requires the synchronization user account to be a member of the **Domain Admins** group [2a01286b-6827-453f-b635-0311b6b59e41].\n\nIf you choose not to use a Domain Admin account, you will encounter several limitations:\n\n1. **Permission List Modifications:** Changes to permission lists.\n2. **Specially Protected Objects:** Domain administrator permissions.\n\n## References\n- [2a01286b-6827-453f-b635-0311b6b59e41]\n- [4b7b0f51-6293-4cd6-8f4b-5a66adf42742]";

        Message assistantMessage =
                new Message(
                        UUID.randomUUID(),
                        convId,
                        "assistant",
                        rawContent,
                        "oim-ask",
                        List.of(),
                        List.of(),
                        Instant.now(),
                        100,
                        50,
                        150,
                        0,
                        10,
                        "done",
                        "deepseek-v4-pro");
        messageRepository.save(assistantMessage);

        var login = testUserLogin(userOid, "rendering-test@local", "Rendering Test User");

        MvcResult result =
                mockMvc.perform(get("/chat/" + convId).with(login).with(csrf()))
                        .andExpect(status().isOk())
                        .andReturn();

        String html = result.getResponse().getContentAsString();
        assertThat(html).contains("data-raw-content");
        assertThat(html).contains("4b7b0f51-6293-4cd6-8f4b-5a66adf42742");
        assertThat(html).contains("## References");

        // Cleanup
        setSecurityContext(userOid, "rendering-test@local", "Rendering Test User");
        chatConversationService.deleteConversation(convId);
    }

    @Test
    @DisplayName(
            "Renders RAG installation prerequisites answer with chunk_id, document_id, and file citations via MockMvc")
    public void testThreadRenderingWithRagCitationsAndToolLogs() throws Exception {
        String userOid = "rendering-test-user-oid";
        userRepository.upsert(userOid, "rendering-test@local", "Rendering Test User");
        setSecurityContext(userOid, "rendering-test@local", "Rendering Test User");

        Conversation conv = chatConversationService.createConversation();
        UUID convId = conv.id();

        String ragContent =
                "### Installation Prerequisites > System Requirements > Database\n\nFor One Identity Manager version 9.3.1, the database server requires:\n\n* **Microsoft SQL Server 2019** [chunk_id=8f7c1a2b-3c4d-5e6f-7a8b-9c0d1e2f3a4b]\n* **RAM:** Minimum 16 GB [document_id=9a8b7c6d-1a2b-3c4d-5e6f-7a8b9c0d1e2f]\n* **Storage:** Fast SSD storage [file=oim_install_guide.pdf]\n\n🔧 Calling tool: search_corpus";

        Message assistantMessage =
                new Message(
                        UUID.randomUUID(),
                        convId,
                        "assistant",
                        ragContent,
                        "oim-ask",
                        List.of(),
                        List.of(),
                        Instant.now(),
                        120,
                        60,
                        180,
                        0,
                        20,
                        "done",
                        "deepseek-v4-pro");
        messageRepository.save(assistantMessage);

        var login = testUserLogin(userOid, "rendering-test@local", "Rendering Test User");

        MvcResult result =
                mockMvc.perform(get("/chat/" + convId).with(login).with(csrf()))
                        .andExpect(status().isOk())
                        .andReturn();

        String html = result.getResponse().getContentAsString();
        assertThat(html).contains("chunk_id=8f7c1a2b-3c4d-5e6f-7a8b-9c0d1e2f3a4b");
        assertThat(html).contains("document_id=9a8b7c6d-1a2b-3c4d-5e6f-7a8b9c0d1e2f");
        assertThat(html).contains("file=oim_install_guide.pdf");
        assertThat(html).contains("🔧 Calling tool:");

        // Cleanup
        setSecurityContext(userOid, "rendering-test@local", "Rendering Test User");
        chatConversationService.deleteConversation(convId);
    }

    @Test
    @DisplayName(
            "Renders complex answers containing <think>, <clarifying-question>, Markdown tables via MockMvc")
    public void testThreadRenderingWithThinkingAndInteractiveCards() throws Exception {
        String userOid = "rendering-test-user-oid";
        userRepository.upsert(userOid, "rendering-test@local", "Rendering Test User");
        setSecurityContext(userOid, "rendering-test@local", "Rendering Test User");

        Conversation conv = chatConversationService.createConversation();
        UUID convId = conv.id();

        String complexContent =
                "<think>Analyzing graph relationships.</think>Here are the entity relations:\n\n| Counterpart | Relation |\n|---|---|\n| `PersonHasQERResource` | `ASSIGNED_TO` |\n\n<clarifying-question><question>Target environment?</question><option>Prod</option><option>Stage</option></clarifying-question>";

        Message assistantMessage =
                new Message(
                        UUID.randomUUID(),
                        convId,
                        "assistant",
                        complexContent,
                        "oim-ask",
                        List.of(),
                        List.of(),
                        Instant.now(),
                        150,
                        80,
                        230,
                        0,
                        30,
                        "done",
                        "deepseek-v4-pro");
        messageRepository.save(assistantMessage);

        var login = testUserLogin(userOid, "rendering-test@local", "Rendering Test User");

        MvcResult result =
                mockMvc.perform(get("/chat/" + convId).with(login).with(csrf()))
                        .andExpect(status().isOk())
                        .andReturn();

        String html = result.getResponse().getContentAsString();
        // The raw <think>/<clarifying-question> tags are parsed client-side (now in
        // static/js/chat/thread.js after the MNT-02 extraction), so they no longer appear literally
        // in the server HTML — the tag literals used to match the inline script. Assert instead on
        // the message *content* the server delivers to the page (survives HTML-escaping), which is
        // what this test really cares about: the complex answer round-trips into the render.
        assertThat(html).contains("Analyzing graph relationships");
        assertThat(html).contains("Target environment?");
        assertThat(html).contains("PersonHasQERResource");

        // Cleanup
        setSecurityContext(userOid, "rendering-test@local", "Rendering Test User");
        chatConversationService.deleteConversation(convId);
    }

    /**
     * The server-rendered profile dropdown hides a prototype profile — unless this conversation is
     * the one using it.
     *
     * <p>The exemption is the whole point and it is the half a unit test cannot reach: the decision
     * is a Thymeleaf expression, so a wrong one produces a page that renders perfectly and simply
     * lists the wrong options. Without it a conversation set to a prototype profile paints a
     * dropdown whose selected option is hidden, which browsers render as the FIRST visible option —
     * "Single playbook" — over a conversation that is still in multi-agent mode. The user would
     * read that as their profile having been unset, and the only way to make the control tell the
     * truth again is to pick some other profile.
     *
     * <p>Asserting on the rendered HTML rather than the model is deliberate: {@code threadView}
     * sends every profile flagged (pinned in {@code ChatControllerTest}), so the model is identical
     * in both cases and only the markup differs.
     */
    @Test
    @DisplayName(
            "A prototype profile renders hidden, except when this conversation has selected it")
    public void thePrototypeProfileOptionIsHiddenUnlessThisConversationSelectedIt()
            throws Exception {
        String userOid = "profile-visibility-oid";
        userRepository.upsert(userOid, "profile-visibility@local", "Profile Visibility User");
        orchestratorProfileRepository.upsert(
                new OrchestratorProfile(
                                "IT_Vis_Ordinary",
                                2,
                                8,
                                "orch",
                                "rev",
                                List.of("spec"),
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                false,
                                null,
                                null)
                        .withArea("OIM"));
        orchestratorProfileRepository.upsert(
                new OrchestratorProfile(
                                "IT_Vis_Prototype",
                                2,
                                8,
                                "orch",
                                "rev",
                                List.of("spec"),
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                true,
                                null,
                                null)
                        .withArea("OIM"));

        setSecurityContext(userOid, "profile-visibility@local", "Profile Visibility User");
        UUID convId = chatConversationService.createConversation().id();
        var login = testUserLogin(userOid, "profile-visibility@local", "Profile Visibility User");

        String html =
                mockMvc.perform(get("/chat/" + convId).with(login).with(csrf()))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString();

        assertThat(optionTag(html, "IT_Vis_Prototype"))
                .as("an unselected prototype profile must not be offered while the toggle is off")
                .contains("hidden");
        assertThat(optionTag(html, "IT_Vis_Ordinary")).doesNotContain("hidden");

        setSecurityContext(userOid, "profile-visibility@local", "Profile Visibility User");
        chatConversationService.updateSettings(
                convId, Map.of("orchestrator-profile", "IT_Vis_Prototype"));

        String selected =
                mockMvc.perform(get("/chat/" + convId).with(login).with(csrf()))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString();

        assertThat(optionTag(selected, "IT_Vis_Prototype"))
                .as(
                        "the conversation's own profile stays listed, or the dropdown lies about the mode")
                .doesNotContain("hidden");
        assertThat(optionTag(selected, "IT_Vis_Prototype")).contains("selected");

        setSecurityContext(userOid, "profile-visibility@local", "Profile Visibility User");
        chatConversationService.deleteConversation(convId);
        orchestratorProfileRepository.delete("IT_Vis_Ordinary");
        orchestratorProfileRepository.delete("IT_Vis_Prototype");
    }

    @Test
    @DisplayName("Locks playbook and hides selection controls when a user message exists")
    public void locksPlaybookAndHidesSelectionControlsWhenUserMessageExists() throws Exception {
        String userOid = "playbook-lock-render-oid";
        String profileName = "IT_Lock_Profile";
        userRepository.upsert(userOid, "playbook-lock-render@local", "Playbook Lock User");
        orchestratorProfileRepository.upsert(
                new OrchestratorProfile(
                                profileName,
                                2,
                                8,
                                "orch",
                                "rev",
                                List.of("spec"),
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                false,
                                null,
                                null)
                        .withArea("OIM"));
        setSecurityContext(userOid, "playbook-lock-render@local", "Playbook Lock User");

        Conversation conv = chatConversationService.createConversation();
        UUID convId = conv.id();

        // Fresh conversation: unlocked
        var login = testUserLogin(userOid, "playbook-lock-render@local", "Playbook Lock User");
        MvcResult freshResult =
                mockMvc.perform(get("/chat/" + convId).with(login).with(csrf()))
                        .andExpect(status().isOk())
                        .andReturn();

        ModelAndView freshMav = freshResult.getModelAndView();
        assertThat(freshMav).isNotNull();
        assertThat(freshMav.getModel().get("isPlaybookLocked")).isEqualTo(false);
        assertThat(freshMav.getModel().get("lockedPlaybookName")).isNull();

        String freshHtml = freshResult.getResponse().getContentAsString();
        assertThat(freshHtml).contains("id=\"prompt-chips\"");
        assertThat(freshHtml).contains("isPlaybookLocked: false");

        // Add a user message with playbook
        setSecurityContext(userOid, "playbook-lock-render@local", "Playbook Lock User");
        messageRepository.save(
                new Message(
                        UUID.randomUUID(),
                        convId,
                        "user",
                        "Hello first question",
                        "oim-full",
                        List.of(),
                        List.of(),
                        Instant.now()));

        MvcResult lockedResult =
                mockMvc.perform(get("/chat/" + convId).with(login).with(csrf()))
                        .andExpect(status().isOk())
                        .andReturn();

        ModelAndView lockedMav = lockedResult.getModelAndView();
        assertThat(lockedMav).isNotNull();
        assertThat(lockedMav.getModel().get("isPlaybookLocked")).isEqualTo(true);
        assertThat(lockedMav.getModel().get("lockedPlaybookName")).isEqualTo("oim-full");

        String lockedHtml = lockedResult.getResponse().getContentAsString();
        assertThat(lockedHtml).contains("isPlaybookLocked: true");
        assertThat(lockedHtml).contains("lockedPlaybookName: \"oim-full\"");
        // action-add-btn and active-playbook-remove are hidden
        assertThat(lockedHtml)
                .contains(
                        "<button type=\"button\" id=\"action-add-btn\" class=\"chat-input-action-btn\" style=\"display: none;\" disabled=\"disabled\">");
        assertThat(lockedHtml)
                .contains(
                        "<button style=\"display: none;\" type=\"button\" class=\"active-playbook-remove\"");
        assertThat(lockedHtml)
                .contains("<span class=\"active-playbook-hint\" style=\"display: none;\">");
        assertThat(lockedHtml)
                .contains(
                        "<span class=\"playbook-tag\" id=\"active-playbook-tag\">📋 oim-full</span>");
        assertThat(lockedHtml).doesNotContain("vnull");

        // Verify that when a playbook has a distinct title ("OIM Full Search IT Title"),
        // starter #prompt-chips, #active-playbook-tag, #chat-input placeholder, and .playbook-tag
        // all render the canonical playbook name ("oim-full-it-test v2") and never the title
        jdbcClient
                .sql(
                        """
                        INSERT INTO playbooks (name, title, description, template_text, tools, code_execution,
                                               target_agent, prototype, area, version)
                        VALUES ('oim-full-it-test', 'OIM Full Search IT Title', 'Desc', 'Tmpl', '{}',
                                false, 'specialist', false, 'OIM', 2)
                        ON CONFLICT (name) DO UPDATE SET title = EXCLUDED.title, version = EXCLUDED.version
                        """)
                .update();
        try {
            setSecurityContext(userOid, "playbook-lock-render@local", "Playbook Lock User");
            UUID emptyWithChipsId = chatConversationService.createConversation().id();
            String chipsHtml =
                    mockMvc.perform(get("/chat/" + emptyWithChipsId).with(login).with(csrf()))
                            .andExpect(status().isOk())
                            .andReturn()
                            .getResponse()
                            .getContentAsString();
            String chipsDomMarkup = chipsHtml.substring(0, chipsHtml.indexOf("window.CHAT_CONFIG"));
            assertThat(chipsDomMarkup)
                    .contains("data-prompt-name=\"oim-full-it-test\"")
                    .contains(">oim-full-it-test v2</button>")
                    .doesNotContain("OIM Full Search IT Title");
            assertThat(chipsHtml).doesNotContain("data-prompt-title");
            setSecurityContext(userOid, "playbook-lock-render@local", "Playbook Lock User");
            chatConversationService.deleteConversation(emptyWithChipsId);

            setSecurityContext(userOid, "playbook-lock-render@local", "Playbook Lock User");
            UUID versionedConvId = chatConversationService.createConversation().id();
            messageRepository.save(
                    new Message(
                            UUID.randomUUID(),
                            versionedConvId,
                            "user",
                            "Versioned question",
                            "oim-full-it-test",
                            2,
                            List.of(),
                            List.of(),
                            Instant.now(),
                            null,
                            null,
                            null,
                            null,
                            null,
                            "done",
                            null));
            String versionedHtml =
                    mockMvc.perform(get("/chat/" + versionedConvId).with(login).with(csrf()))
                            .andExpect(status().isOk())
                            .andReturn()
                            .getResponse()
                            .getContentAsString();
            String versionedDomMarkup =
                    versionedHtml.substring(0, versionedHtml.indexOf("window.CHAT_CONFIG"));
            assertThat(versionedDomMarkup)
                    .contains(
                            "<span class=\"playbook-tag\" id=\"active-playbook-tag\">📋 oim-full-it-test v2</span>")
                    .contains("<span class=\"playbook-tag\">📋 oim-full-it-test v2</span>")
                    .contains("Add your question for &quot;oim-full-it-test&quot;...")
                    .doesNotContain("OIM Full Search IT Title");
            assertThat(versionedHtml).doesNotContain("lockedPlaybookTitle");
            setSecurityContext(userOid, "playbook-lock-render@local", "Playbook Lock User");
            chatConversationService.deleteConversation(versionedConvId);
        } finally {
            jdbcClient.sql("DELETE FROM playbooks WHERE name = 'oim-full-it-test'").update();
        }

        // Verify that even if 100 messages without playbook precede the playbook message,
        // threadView still resolves the lock and version using findInitialPlaybook /
        // findInitialPlaybookVersion
        setSecurityContext(userOid, "playbook-lock-render@local", "Playbook Lock User");
        UUID longConvId = chatConversationService.createConversation().id();
        for (int i = 0; i < 100; i++) {
            messageRepository.save(
                    new Message(
                            UUID.randomUUID(),
                            longConvId,
                            "user",
                            "Desktop " + i,
                            null,
                            List.of(),
                            List.of(),
                            Instant.now().minusSeconds(200 - i)));
        }
        messageRepository.save(
                new Message(
                        UUID.randomUUID(),
                        longConvId,
                        "user",
                        "Web question 101",
                        "oim-full",
                        4,
                        List.of(),
                        List.of(),
                        Instant.now(),
                        null,
                        null,
                        null,
                        null,
                        null,
                        "done",
                        null));

        MvcResult longConvResult =
                mockMvc.perform(get("/chat/" + longConvId).with(login).with(csrf()))
                        .andExpect(status().isOk())
                        .andReturn();
        ModelAndView longMav = longConvResult.getModelAndView();
        assertThat(longMav).isNotNull();
        assertThat(longMav.getModel().get("isPlaybookLocked")).isEqualTo(true);
        assertThat(longMav.getModel().get("lockedPlaybookName")).isEqualTo("oim-full");
        assertThat(longMav.getModel().get("lockedPlaybookVersion")).isEqualTo(4);
        String longHtml = longConvResult.getResponse().getContentAsString();
        assertThat(longHtml).contains("isPlaybookLocked: true");
        assertThat(longHtml).contains("lockedPlaybookName: \"oim-full\"");
        assertThat(longHtml)
                .contains(
                        "<span class=\"playbook-tag\" id=\"active-playbook-tag\">📋 oim-full v4</span>");

        // Verify mixed legacy conversation (initial playbook + in-depth turns) retains orchestrator
        // profile
        setSecurityContext(userOid, "playbook-lock-render@local", "Playbook Lock User");
        UUID mixedConvId = chatConversationService.createConversation().id();
        chatConversationService.updateSettings(
                mixedConvId,
                Map.of(
                        "model",
                        "gemini-2.5-flash",
                        ConversationSetting.ORCHESTRATOR_PROFILE.getValue(),
                        profileName));
        messageRepository.save(
                new Message(
                        UUID.randomUUID(),
                        mixedConvId,
                        "user",
                        "Question 1",
                        "oim-full",
                        List.of(),
                        List.of(),
                        Instant.now().minusSeconds(10)));
        messageRepository.save(
                new Message(
                        UUID.randomUUID(),
                        mixedConvId,
                        "user",
                        "In-depth turn",
                        null,
                        List.of(),
                        List.of(),
                        Instant.now()));

        MvcResult mixedResult =
                mockMvc.perform(get("/chat/" + mixedConvId).with(login).with(csrf()))
                        .andExpect(status().isOk())
                        .andReturn();
        ModelAndView mixedMav = mixedResult.getModelAndView();
        assertThat(mixedMav).isNotNull();
        assertThat(mixedMav.getModel().get("isPlaybookLocked")).isEqualTo(false);
        assertThat(mixedMav.getModel().get("lockedPlaybookName")).isNull();
        @SuppressWarnings("unchecked")
        Map<String, Object> mixedSettings =
                (Map<String, Object>) mixedMav.getModel().get("settings");
        assertThat(mixedSettings.get(ConversationSetting.ORCHESTRATOR_PROFILE.getValue()))
                .isEqualTo(profileName);

        String mixedHtml = mixedResult.getResponse().getContentAsString();
        assertThat(mixedHtml)
                .contains(
                        "<div id=\"active-playbook\" class=\"active-playbook\" style=\"display: none;\">");
        assertThat(mixedHtml).doesNotContain("Add your question for");
        assertThat(mixedHtml).contains("isPlaybookLocked: false");

        // Fresh conversation with orchestrator profile: action-add-btn is hidden but NOT disabled
        setSecurityContext(userOid, "playbook-lock-render@local", "Playbook Lock User");
        UUID profileConvId = chatConversationService.createConversation().id();
        chatConversationService.updateSettings(
                profileConvId,
                Map.of(
                        "model",
                        "gemini-2.5-flash",
                        ConversationSetting.ORCHESTRATOR_PROFILE.getValue(),
                        profileName));
        MvcResult profileResult =
                mockMvc.perform(get("/chat/" + profileConvId).with(login).with(csrf()))
                        .andExpect(status().isOk())
                        .andReturn();
        String profileHtml = profileResult.getResponse().getContentAsString();
        assertThat(profileHtml)
                .contains(
                        "<button type=\"button\" id=\"action-add-btn\" class=\"chat-input-action-btn\" style=\"display: none;\">");
        assertThat(profileHtml)
                .doesNotContain(
                        "<button type=\"button\" id=\"action-add-btn\" class=\"chat-input-action-btn\" style=\"display: none;\" disabled=\"disabled\">");

        // Cleanup
        setSecurityContext(userOid, "playbook-lock-render@local", "Playbook Lock User");
        chatConversationService.deleteConversation(convId);
        chatConversationService.deleteConversation(longConvId);
        chatConversationService.deleteConversation(mixedConvId);
        chatConversationService.deleteConversation(profileConvId);
        orchestratorProfileRepository.delete(profileName);
    }

    @Test
    @DisplayName(
            "Renders versioned source badges in thread header and admin table while keeping sidebar badge bare and HTML-escaped")
    public void rendersVersionedSourceBadgesInThreadHeaderAndAdminTableWhileSidebarRemainsBare()
            throws Exception {
        String userOid = "source-badge-user-oid";
        userRepository.upsert(userOid, "source-badge@local", "Source Badge User");
        UUID ownerId = userRepository.findByEntraOid(userOid).orElseThrow().id();
        var login = testUserLogin(userOid, "source-badge@local", "Source Badge User");

        UUID desktopVerId = UUID.randomUUID();
        UUID desktopLegacyId = UUID.randomUUID();
        UUID pluginVerId = UUID.randomUUID();
        UUID desktopXssId = UUID.randomUUID();
        jdbcClient
                .sql(
                        """
                        INSERT INTO conversations (id, user_id, title, settings, source, area)
                        VALUES (:id1, :uid, 'Desktop Versioned', '{"desktopVersion": "1.3.1"}'::jsonb, 'desktop', 'OIM'),
                               (:id2, :uid, 'Desktop Legacy', '{}'::jsonb, 'desktop', 'OIM'),
                               (:id3, :uid, 'Plugin Versioned', '{"pluginVersion": "0.4.2"}'::jsonb, 'claude-plugin', 'OIM'),
                               (:id4, :uid, 'Desktop XSS', '{"desktopVersion": "1.3.1-<script>alert(1)</script>"}'::jsonb, 'desktop', 'OIM')
                        """)
                .param("id1", desktopVerId)
                .param("id2", desktopLegacyId)
                .param("id3", pluginVerId)
                .param("id4", desktopXssId)
                .param("uid", ownerId)
                .update();

        try {
            // 1. Versioned desktop conversation: header has "desktop 1.3.1" with badge-info &
            // text-transform: none,
            // while sidebar has bare "desktop" and never leaks version strings
            String desktopVerHtml =
                    mockMvc.perform(get("/chat/" + desktopVerId).with(login).with(csrf()))
                            .andExpect(status().isOk())
                            .andReturn()
                            .getResponse()
                            .getContentAsString();
            String desktopVerHeader =
                    extractRegion(
                            desktopVerHtml, "<header class=\"chat-thread-header\">", "</header>");
            String desktopVerSidebar = extractRegion(desktopVerHtml, "<aside", "</aside>");

            assertHeaderBadge(desktopVerHeader, "badge badge-info", "desktop 1.3.1");
            assertThat(desktopVerSidebar)
                    .doesNotContain("1.3.1")
                    .doesNotContain("0.4.2")
                    .doesNotContain("<script>alert(1)</script>");
            String desktopSidebarLink = sidebarConversationLink(desktopVerSidebar, desktopVerId);
            assertThat(desktopSidebarLink).contains(">desktop</span>");

            // 2. Legacy desktop conversation without desktopVersion: header has bare "desktop"
            String desktopLegacyHtml =
                    mockMvc.perform(get("/chat/" + desktopLegacyId).with(login).with(csrf()))
                            .andExpect(status().isOk())
                            .andReturn()
                            .getResponse()
                            .getContentAsString();
            String desktopLegacyHeader =
                    extractRegion(
                            desktopLegacyHtml,
                            "<header class=\"chat-thread-header\">",
                            "</header>");
            assertHeaderBadge(desktopLegacyHeader, "badge badge-info", "desktop");

            // 3. Versioned claude-plugin conversation: header has "claude-plugin 0.4.2"
            String pluginVerHtml =
                    mockMvc.perform(get("/chat/" + pluginVerId).with(login).with(csrf()))
                            .andExpect(status().isOk())
                            .andReturn()
                            .getResponse()
                            .getContentAsString();
            String pluginVerHeader =
                    extractRegion(
                            pluginVerHtml, "<header class=\"chat-thread-header\">", "</header>");
            assertHeaderBadge(pluginVerHeader, "badge badge-muted", "claude-plugin 0.4.2");

            // 4. Stored XSS payload in desktopVersion is HTML-escaped in thread header
            String desktopXssHtml =
                    mockMvc.perform(get("/chat/" + desktopXssId).with(login).with(csrf()))
                            .andExpect(status().isOk())
                            .andReturn()
                            .getResponse()
                            .getContentAsString();
            assertThat(desktopXssHtml).doesNotContain("<script>alert(1)</script>");
            String desktopXssHeader =
                    extractRegion(
                            desktopXssHtml, "<header class=\"chat-thread-header\">", "</header>");
            assertHeaderBadge(
                    desktopXssHeader,
                    "badge badge-info",
                    "desktop 1.3.1-&lt;script&gt;alert(1)&lt;/script&gt;");

            // 5. Admin conversations table isolates each conversation's <tr> row and escapes XSS
            var adminLogin =
                    oidcLogin()
                            .idToken(token ->
                                    token.claim("oid", userOid)
                                            .claim("name", "Admin")
                                            .claim("email", "source-badge@local"))
                            .authorities(
                                    new SimpleGrantedAuthority("ROLE_ADMIN"),
                                    new SimpleGrantedAuthority("ROLE_USER"));
            String adminHtml =
                    mockMvc.perform(
                                    get("/admin/conversations")
                                            .param("userIds", ownerId.toString())
                                            .with(adminLogin))
                            .andExpect(status().isOk())
                            .andReturn()
                            .getResponse()
                            .getContentAsString();

            assertThat(adminHtml).doesNotContain("<script>alert(1)</script>");
            assertAdminRowSourceBadge(adminHtml, desktopVerId, "desktop 1.3.1");
            assertAdminRowSourceBadge(adminHtml, desktopLegacyId, "desktop");
            assertAdminRowSourceBadge(adminHtml, pluginVerId, "claude-plugin 0.4.2");
            assertAdminRowSourceBadge(
                    adminHtml, desktopXssId, "desktop 1.3.1-&lt;script&gt;alert(1)&lt;/script&gt;");
        } finally {
            jdbcClient
                    .sql("DELETE FROM conversations WHERE id IN (:id1, :id2, :id3, :id4)")
                    .param("id1", desktopVerId)
                    .param("id2", desktopLegacyId)
                    .param("id3", pluginVerId)
                    .param("id4", desktopXssId)
                    .update();
        }
    }

    @Test
    @DisplayName(
            "Read-only thread displays message rating and comment to authorized viewers without"
                    + " interactive controls, while hiding feedback from public viewers")
    public void readOnlyThreadShowsFeedbackToAuthorizedViewersAndHidesFromPublicViewers()
            throws Exception {
        String ownerOid = "fb-ro-owner-oid";
        String adminOid = "fb-ro-admin-oid";
        String viewerOid = "fb-ro-viewer-oid";
        userRepository.upsert(ownerOid, "fb-ro-owner@local", "Feedback Owner");
        userRepository.upsert(adminOid, "fb-ro-admin@local", "Feedback Admin");
        userRepository.upsert(viewerOid, "fb-ro-viewer@local", "Feedback Viewer");

        setSecurityContext(ownerOid, "fb-ro-owner@local", "Feedback Owner");
        Conversation conv = chatConversationService.createConversation();
        UUID convId = conv.id();

        UUID msgPositiveWithCommentId = UUID.randomUUID();
        UUID msgNegativeBareId = UUID.randomUUID();
        UUID msgUnratedId = UUID.randomUUID();
        UUID msgNumericBareId = UUID.randomUUID();
        UUID msgNumericWithCommentId = UUID.randomUUID();

        try {
            Instant t0 = Instant.now();
            messageRepository.save(
                    new Message(
                            msgPositiveWithCommentId,
                            convId,
                            "assistant",
                            "First answer body",
                            "oim-ask",
                            List.of(),
                            List.of(),
                            t0,
                            10,
                            20,
                            30,
                            0,
                            0,
                            "done",
                            "m"));
            messageRepository.save(
                    new Message(
                            msgNegativeBareId,
                            convId,
                            "assistant",
                            "Second answer body",
                            "oim-ask",
                            List.of(),
                            List.of(),
                            t0.plusSeconds(1),
                            10,
                            20,
                            30,
                            0,
                            0,
                            "done",
                            "m"));
            messageRepository.save(
                    new Message(
                            msgUnratedId,
                            convId,
                            "assistant",
                            "Third unrated answer",
                            "oim-ask",
                            List.of(),
                            List.of(),
                            t0.plusSeconds(2),
                            10,
                            20,
                            30,
                            0,
                            0,
                            "done",
                            "m"));
            messageRepository.save(
                    new Message(
                            msgNumericBareId,
                            convId,
                            "assistant",
                            "Fourth numeric bare answer",
                            "oim-ask",
                            List.of(),
                            List.of(),
                            t0.plusSeconds(3),
                            10,
                            20,
                            30,
                            0,
                            0,
                            "done",
                            "m"));
            messageRepository.save(
                    new Message(
                            msgNumericWithCommentId,
                            convId,
                            "assistant",
                            "Fifth numeric commented answer",
                            "oim-ask",
                            List.of(),
                            List.of(),
                            t0.plusSeconds(4),
                            10,
                            20,
                            30,
                            0,
                            0,
                            "done",
                            "m"));

            feedbackRepository.upsert(
                    msgPositiveWithCommentId, 1, "Very clear answer! <script>alert(1)</script>");
            feedbackRepository.upsert(msgNegativeBareId, -1, null);
            feedbackRepository.upsert(msgNumericBareId, 3, null);
            feedbackRepository.upsert(msgNumericWithCommentId, 3, "Legacy numeric rating note");

            jdbcClient
                    .sql("UPDATE conversations SET source = 'desktop', area = 'OIM' WHERE id = :id")
                    .param("id", convId)
                    .update();

            // 1. Admin opening another user's conversation sees read-only feedback on the rated
            // messages only, with XSS-escaped comments and no interactive rating controls.
            var adminLogin =
                    oidcLogin()
                            .idToken(token ->
                                    token.claim("oid", adminOid)
                                            .claim("name", "Feedback Admin")
                                            .claim("email", "fb-ro-admin@local"))
                            .authorities(
                                    new SimpleGrantedAuthority("ROLE_ADMIN"),
                                    new SimpleGrantedAuthority("ROLE_USER"));
            MvcResult adminResult =
                    mockMvc.perform(get("/chat/" + convId).with(adminLogin).with(csrf()))
                            .andExpect(status().isOk())
                            .andReturn();
            assertThat(adminResult.getModelAndView().getModel().get("isReadOnly")).isEqualTo(true);
            String adminHtml = adminResult.getResponse().getContentAsString();
            assertThat(adminHtml)
                    .doesNotContain("feedback-buttons-container")
                    .doesNotContain("feedback-thumbs-up")
                    .doesNotContain("feedback-thumbs-down")
                    .doesNotContain("feedback-comment-form")
                    .doesNotContain("submit-comment-btn")
                    .doesNotContain("<script>alert(1)</script>");

            String positiveBlock =
                    extractMessageRow(adminHtml, msgPositiveWithCommentId, msgNegativeBareId);
            assertThat(positiveBlock)
                    .contains("feedback-readonly")
                    .contains("is-positive")
                    .contains("badge-success")
                    .contains("👍 Helpful")
                    .doesNotContain("👎 Unhelpful")
                    .contains("feedback-readonly-comment")
                    .contains("Very clear answer! &lt;script&gt;alert(1)&lt;/script&gt;");

            String negativeBlock = extractMessageRow(adminHtml, msgNegativeBareId, msgUnratedId);
            assertThat(negativeBlock)
                    .contains("feedback-readonly")
                    .contains("is-negative")
                    .contains("badge-danger")
                    .contains("👎 Unhelpful")
                    .doesNotContain("👍 Helpful")
                    .doesNotContain("feedback-readonly-comment");

            String unratedBlock = extractMessageRow(adminHtml, msgUnratedId, msgNumericBareId);
            assertThat(unratedBlock).doesNotContain("feedback-readonly");

            String numericBareBlock =
                    extractMessageRow(adminHtml, msgNumericBareId, msgNumericWithCommentId);
            assertThat(numericBareBlock)
                    .doesNotContain("feedback-readonly")
                    .doesNotContain("feedback-readonly-header");

            String numericCommentBlock =
                    extractMessageRow(adminHtml, msgNumericWithCommentId, null);
            assertThat(numericCommentBlock)
                    .contains("feedback-readonly")
                    .contains("feedback-readonly-comment")
                    .contains("Legacy numeric rating note")
                    .doesNotContain("feedback-readonly-header")
                    .doesNotContain("is-positive")
                    .doesNotContain("is-negative");

            // 1b. Area Admin for the conversation's area also sees read-only feedback without
            // interactive controls.
            String areaAdminOid = "fb-ro-area-admin-oid";
            userRepository.upsert(areaAdminOid, "fb-ro-area-admin@local", "Feedback Area Admin");
            var areaAdminLogin =
                    oidcLogin()
                            .idToken(token ->
                                    token.claim("oid", areaAdminOid)
                                            .claim("name", "Feedback Area Admin")
                                            .claim("email", "fb-ro-area-admin@local"))
                            .authorities(
                                    new SimpleGrantedAuthority("ROLE_AREA_ADMIN"),
                                    new SimpleGrantedAuthority("AREA_ADMIN_OIM"),
                                    new SimpleGrantedAuthority("AREA_USER_OIM"),
                                    new SimpleGrantedAuthority("ROLE_USER"));
            MvcResult areaAdminResult =
                    mockMvc.perform(get("/chat/" + convId).with(areaAdminLogin).with(csrf()))
                            .andExpect(status().isOk())
                            .andReturn();
            assertThat(areaAdminResult.getModelAndView().getModel().get("isReadOnly"))
                    .isEqualTo(true);
            String areaAdminHtml = areaAdminResult.getResponse().getContentAsString();
            assertThat(areaAdminHtml)
                    .doesNotContain("feedback-buttons-container")
                    .doesNotContain("feedback-thumbs-up")
                    .contains("feedback-readonly")
                    .contains("Very clear answer! &lt;script&gt;alert(1)&lt;/script&gt;");

            // 2. Owner opening their own read-only claude-plugin conversation also sees the
            // recorded feedback in read-only form without interactive buttons.
            jdbcClient
                    .sql("UPDATE conversations SET source = 'claude-plugin' WHERE id = :id")
                    .param("id", convId)
                    .update();
            var ownerLogin = testUserLogin(ownerOid, "fb-ro-owner@local", "Feedback Owner");
            MvcResult pluginOwnerResult =
                    mockMvc.perform(get("/chat/" + convId).with(ownerLogin).with(csrf()))
                            .andExpect(status().isOk())
                            .andReturn();
            assertThat(pluginOwnerResult.getModelAndView().getModel().get("isReadOnly"))
                    .isEqualTo(true);
            String pluginOwnerHtml = pluginOwnerResult.getResponse().getContentAsString();
            assertThat(pluginOwnerHtml)
                    .doesNotContain("feedback-buttons-container")
                    .doesNotContain("feedback-thumbs-up")
                    .contains("feedback-readonly")
                    .contains("Very clear answer! &lt;script&gt;alert(1)&lt;/script&gt;");

            // 3. Non-owner regular user viewing a public-tagged conversation must NOT see the
            // owner's private feedback rating or comment.
            jdbcClient
                    .sql(
                            "UPDATE conversations SET source = 'web', tags = ARRAY['public']"
                                    + " WHERE id = :id")
                    .param("id", convId)
                    .update();
            var viewerLogin = testUserLogin(viewerOid, "fb-ro-viewer@local", "Feedback Viewer");
            MvcResult viewerResult =
                    mockMvc.perform(get("/chat/" + convId).with(viewerLogin).with(csrf()))
                            .andExpect(status().isOk())
                            .andReturn();
            assertThat(viewerResult.getModelAndView().getModel().get("isReadOnly")).isEqualTo(true);
            String viewerHtml = viewerResult.getResponse().getContentAsString();
            assertThat(viewerHtml)
                    .doesNotContain("feedback-buttons-container")
                    .doesNotContain("feedback-thumbs-up")
                    .doesNotContain("feedback-readonly")
                    .doesNotContain("Very clear answer!")
                    .doesNotContain("Legacy numeric rating note");
        } finally {
            jdbcClient.sql("DELETE FROM conversations WHERE id = :id").param("id", convId).update();
        }
    }

    private static String extractMessageRow(String html, UUID messageId, UUID nextMessageId) {
        String startMarker = "id=\"msg-" + messageId + "\"";
        int start = html.indexOf(startMarker);
        assertThat(start).as("missing message row for %s", messageId).isGreaterThanOrEqualTo(0);
        if (nextMessageId != null) {
            String endMarker = "id=\"msg-" + nextMessageId + "\"";
            int end = html.indexOf(endMarker, start);
            assertThat(end).as("missing next message row %s", nextMessageId).isGreaterThan(start);
            return html.substring(start, end);
        }
        int end = html.indexOf("<!-- Input Bar -->", start);
        assertThat(end).as("missing Input Bar marker after last message").isGreaterThan(start);
        return html.substring(start, end);
    }

    private static String extractRegion(String html, String startMarker, String endMarker) {
        int start = html.indexOf(startMarker);
        assertThat(start).as("missing start marker: %s", startMarker).isGreaterThanOrEqualTo(0);
        int end = html.indexOf(endMarker, start);
        assertThat(end).as("missing end marker: %s", endMarker).isGreaterThan(start);
        return html.substring(start, end + endMarker.length());
    }

    private static void assertHeaderBadge(
            String headerHtml, String expectedBadgeClass, String expectedInnerHtml) {
        Matcher m =
                Pattern.compile(
                                "(<span[^>]*class=\""
                                        + Pattern.quote(expectedBadgeClass)
                                        + "\"[^>]*>)([^<]*)</span>")
                        .matcher(headerHtml);
        assertThat(m.find())
                .as(
                        "expected badge span with class '%s' in header: %s",
                        expectedBadgeClass, headerHtml)
                .isTrue();
        assertThat(m.group(1)).contains("text-transform: none");
        assertThat(m.group(2)).isEqualTo(expectedInnerHtml);
    }

    private static String sidebarConversationLink(String sidebarHtml, UUID convId) {
        Matcher m =
                Pattern.compile(
                                "<a[^>]*href=\"/chat/"
                                        + Pattern.quote(convId.toString())
                                        + "\"[^>]*>[\\s\\S]*?</a>")
                        .matcher(sidebarHtml);
        assertThat(m.find()).as("missing sidebar link for conversation %s", convId).isTrue();
        return m.group();
    }

    private static void assertAdminRowSourceBadge(
            String adminHtml, UUID convId, String expectedInnerHtml) {
        Matcher rowMatcher =
                Pattern.compile(
                                "<tr[^>]*>(?:(?!</tr>)[\\s\\S])*?"
                                        + Pattern.quote(convId.toString())
                                        + "[\\s\\S]*?</tr>")
                        .matcher(adminHtml);
        assertThat(rowMatcher.find())
                .as("missing admin <tr> row for conversation %s", convId)
                .isTrue();
        String rowHtml = rowMatcher.group();

        Matcher badgeMatcher =
                Pattern.compile("(<span[^>]*class=\"badge badge-muted\"[^>]*>)([^<]*)</span>")
                        .matcher(rowHtml);
        assertThat(badgeMatcher.find())
                .as("missing source badge span in row: %s", rowHtml)
                .isTrue();
        assertThat(badgeMatcher.group(1)).contains("text-transform: none");
        assertThat(badgeMatcher.group(2)).isEqualTo(expectedInnerHtml);
    }

    /** The single {@code <option>} tag whose value is {@code profileName}, attributes included. */
    private static String optionTag(String html, String profileName) {
        Matcher m =
                Pattern.compile("<option[^>]*value=\"" + Pattern.quote(profileName) + "\"[^>]*>")
                        .matcher(html);
        assertThat(m.find()).as("no <option> for profile " + profileName).isTrue();
        return m.group();
    }
}
