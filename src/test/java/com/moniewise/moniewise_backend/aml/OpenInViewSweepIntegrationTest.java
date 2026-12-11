package com.moniewise.moniewise_backend.aml;

import com.google.firebase.messaging.FirebaseMessaging;
import com.moniewise.moniewise_backend.dto.request.BudgetRequest;
import com.moniewise.moniewise_backend.dto.request.EnvelopeRequest;
import com.moniewise.moniewise_backend.entity.PayeelordDataPlan;
import com.moniewise.moniewise_backend.entity.PayeelordVasTransaction;
import com.moniewise.moniewise_backend.entity.SubscriptionPlan;
import com.moniewise.moniewise_backend.entity.User;
import com.moniewise.moniewise_backend.entity.UserSubscription;
import com.moniewise.moniewise_backend.entity.Wallet;
import com.moniewise.moniewise_backend.enums.Role;
import com.moniewise.moniewise_backend.enums.SubscriptionStatus;
import com.moniewise.moniewise_backend.enums.VasTransactionStatus;
import com.moniewise.moniewise_backend.enums.VasTransactionType;
import com.moniewise.moniewise_backend.enums.WalletStatus;
import com.moniewise.moniewise_backend.repository.PayeelordDataPlanRepository;
import com.moniewise.moniewise_backend.repository.PayeelordVasTransactionRepository;
import com.moniewise.moniewise_backend.repository.SubscriptionPlanRepository;
import com.moniewise.moniewise_backend.repository.UserRepository;
import com.moniewise.moniewise_backend.repository.UserSubscriptionRepository;
import com.moniewise.moniewise_backend.repository.WalletRepository;
import com.moniewise.moniewise_backend.service.BudgetService;
import com.moniewise.moniewise_backend.service.SystemConfigService;
import org.hibernate.LazyInitializationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * With open-session-in-view OFF, a request gives its database connection back
 * as soon as its database work ends. Code that reads a lazily loaded relation
 * after that point fails with LazyInitializationException.
 *
 * This calls every GET endpoint as a signed-in user who has a wallet, a budget
 * with envelopes, a subscription and a data purchase, and fails if any endpoint
 * hits a lazy read outside a transaction.
 * Skipped unless AML_IT=true; see scripts/run-aml-integration-tests.sh.
 */
@SpringBootTest(properties = "spring.jpa.open-in-view=false")
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "AML_IT", matches = "true")
class OpenInViewSweepIntegrationTest {

    @Autowired private MockMvc mvc;
    @Autowired @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping mappings;
    @Autowired private UserRepository users;
    @Autowired private WalletRepository wallets;
    @Autowired private BudgetService budgetService;
    @Autowired private SystemConfigService config;
    @Autowired private SubscriptionPlanRepository plans;
    @Autowired private UserSubscriptionRepository subscriptions;
    @Autowired private PayeelordDataPlanRepository dataPlans;
    @Autowired private PayeelordVasTransactionRepository vas;
    @Autowired private JdbcTemplate jdbc;

    @MockBean private FirebaseMessaging firebase;

    /** Streams and docs never return, or are not ours. */
    private static final Pattern SKIP = Pattern.compile(
            "^/(actuator|error|swagger|v3/api-docs|webjars)|stream|/sse|/events");

    @Test
    void noEndpointReadsALazyRelationAfterItsTransaction() throws Exception {
        String tag = UUID.randomUUID().toString().substring(0, 8);
        User u = new User();
        u.setEmail("osiv-" + tag + "@example.test");
        u.setPhone("0807" + ThreadLocalRandom.current().nextInt(1_000_000, 9_999_999));
        u.setPassword("not-used");
        u.setRole(Role.USER);
        u.setVerified(true);
        u.setCreatedAt(LocalDateTime.now().minusDays(40));
        u.setProfileData(new HashMap<>(Map.of("name", "TUNDE BAKARE")));
        u = users.saveAndFlush(u);

        Wallet w = new Wallet();
        w.setUser(u);
        w.setBalance(new BigDecimal("100000"));
        w.setStatus(WalletStatus.ACTIVE);
        w.setAccountNumber("9" + ThreadLocalRandom.current().nextLong(100_000_000L, 999_999_999L));
        w.setProviderName("RUBIES");
        w.setProviderWalletRef(w.getAccountNumber());
        w.setUpdatedAt(LocalDateTime.now());
        w = wallets.saveAndFlush(w);

        String feeBefore = config.getString(SystemConfigService.BUDGET_CREATION_FEE, null);
        config.set(SystemConfigService.BUDGET_CREATION_FEE, "0", "osiv sweep");
        Long budgetId;
        try {
            EnvelopeRequest food = new EnvelopeRequest();
            food.setName("Food");
            food.setPercentage(new BigDecimal("60"));
            food.setConditions(new HashMap<>(Map.of("category", "Food", "type", "monthly", "limit", 6000)));
            EnvelopeRequest transport = new EnvelopeRequest();
            transport.setName("Transport");
            transport.setPercentage(new BigDecimal("40"));
            transport.setConditions(new HashMap<>(Map.of("category", "Transport", "type", "monthly", "limit", 4000)));
            BudgetRequest r = new BudgetRequest();
            r.setName("Sweep budget");
            r.setTotalAmount(new BigDecimal("10000"));
            r.setStartDate(LocalDate.now());
            r.setEndDate(LocalDate.now().plusDays(29));
            r.setEnvelopes(List.of(food, transport));
            r.setTermsAccepted(true);
            budgetService.createBudget(r, u.getEmail());
            budgetId = jdbc.queryForObject("SELECT max(id) FROM budgets WHERE user_id = ?", Long.class, u.getId());
        } finally {
            config.set(SystemConfigService.BUDGET_CREATION_FEE, feeBefore == null ? "0" : feeBefore, "osiv sweep");
        }
        Long envelopeId = jdbc.queryForObject(
                "SELECT min(id) FROM envelopes WHERE budget_id = ?", Long.class, budgetId);

        SubscriptionPlan plan = new SubscriptionPlan();
        plan.setPlanName("Sweep Plus " + tag);
        plan.setPrice(new BigDecimal("1000"));
        plan.setFeatures("ai_insights");
        plan = plans.saveAndFlush(plan);
        UserSubscription sub = new UserSubscription();
        sub.setUser(u);
        sub.setPlan(plan);
        sub.setStartDate(LocalDate.now());
        sub.setEndDate(LocalDate.now().plusDays(30));
        sub.setStatus(SubscriptionStatus.ACTIVE);
        subscriptions.saveAndFlush(sub);

        PayeelordDataPlan dp = new PayeelordDataPlan();
        dp.setNetworkId("1");
        dp.setDataId("sweep-" + tag);
        dp.setNetworkName("MTN");
        dp.setPlanType("SME");
        dp.setPlanName("1GB");
        dp.setCostPrice(new BigDecimal("300"));
        dp = dataPlans.saveAndFlush(dp);
        PayeelordVasTransaction t = new PayeelordVasTransaction();
        t.setUserId(u.getId());
        t.setWalletId(w.getId());
        t.setType(VasTransactionType.DATA);
        t.setStatus(VasTransactionStatus.SUCCESSFUL);
        t.setReference("SWEEP-" + tag);
        t.setNetwork("MTN");
        t.setMobileNumber("08030000000");
        t.setDataPlan(dp);
        t.setFaceAmount(new BigDecimal("300"));
        t.setCostAmount(new BigDecimal("300"));
        t.setSellingAmount(new BigDecimal("320"));
        t = vas.saveAndFlush(t);

        Map<String, String> ids = new HashMap<>();
        ids.put("budget", String.valueOf(budgetId));
        ids.put("envelope", String.valueOf(envelopeId));
        ids.put("wallet", String.valueOf(w.getId()));
        ids.put("user", String.valueOf(u.getId()));
        ids.put("plan", String.valueOf(plan.getId()));
        ids.put("vas", String.valueOf(t.getId()));
        ids.put("reference", t.getReference());

        Set<String> paths = new TreeSet<>();
        for (Map.Entry<RequestMappingInfo, HandlerMethod> e : mappings.getHandlerMethods().entrySet()) {
            RequestMappingInfo info = e.getKey();
            Set<RequestMethod> methods = info.getMethodsCondition().getMethods();
            if (!methods.isEmpty() && !methods.contains(RequestMethod.GET)) continue;
            Set<String> patterns = info.getPatternsCondition() != null
                    ? info.getPatternsCondition().getPatterns()
                    : info.getPathPatternsCondition().getPatternValues();
            paths.addAll(patterns);
        }

        List<String> lazyFailures = new ArrayList<>();
        List<String> serverErrors = new ArrayList<>();
        int ok = 0;
        int called = 0;
        for (String pattern : paths) {
            if (SKIP.matcher(pattern).find()) continue;
            String path = fill(pattern, ids);
            called++;
            String failure = null;
            int status = -1;
            try {
                // Common query values so endpoints with required parameters really run.
                MvcResult res = mvc.perform(get(path)
                        .param("amount", "1000").param("docType", "TERMS_AND_CONDITIONS")
                        .param("query", "tunde").param("q", "tunde").param("email", u.getEmail())
                        .param("page", "0").param("size", "10")
                        .with(user(u.getEmail()).roles("USER", "ADMIN"))).andReturn();
                status = res.getResponse().getStatus();
                if (isLazy(res.getResolvedException())
                        || res.getResponse().getContentAsString().matches("(?s).*(LazyInitialization|could not initialize proxy).*")) {
                    failure = pattern + " -> " + status;
                }
            } catch (Exception ex) {
                if (isLazy(ex)) failure = pattern + " -> " + ex.getClass().getSimpleName();
                else serverErrors.add(pattern + " -> " + ex.getClass().getSimpleName() + ": " + ex.getMessage());
            }
            if (failure != null) lazyFailures.add(failure);
            else if (status >= 200 && status < 300) ok++;
            else if (status >= 500) serverErrors.add(pattern + " -> " + status);
        }

        System.out.println("[OSIV-SWEEP] called=" + called + " ok=" + ok
                + " lazyFailures=" + lazyFailures.size() + " otherServerErrors=" + serverErrors.size());
        serverErrors.forEach(s -> System.out.println("[OSIV-SWEEP] 5xx " + s));
        lazyFailures.forEach(s -> System.out.println("[OSIV-SWEEP] LAZY " + s));
        assertTrue(lazyFailures.isEmpty(), "Lazy reads outside a transaction: " + lazyFailures);
    }

    private static boolean isLazy(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof LazyInitializationException) return true;
            if (c.getMessage() != null && c.getMessage().contains("could not initialize proxy")) return true;
            if (c.getCause() == c) break;
        }
        return false;
    }

    private static final Pattern VAR = Pattern.compile("\\{([^}:]+)(:[^}]*)?}");

    /** Puts the seeded ids into path variables, guessing from names and the path. */
    static String fill(String pattern, Map<String, String> ids) {
        Matcher m = VAR.matcher(pattern);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String name = m.group(1).toLowerCase();
            String value;
            if (name.contains("budget")) value = ids.get("budget");
            else if (name.contains("envelope")) value = ids.get("envelope");
            else if (name.contains("wallet")) value = ids.get("wallet");
            else if (name.contains("user")) value = ids.get("user");
            else if (name.contains("plan")) value = ids.get("plan");
            else if (name.contains("ref")) value = ids.get("reference");
            else if (name.equals("type")) value = "WELCOME_GIFT";
            else if (name.equals("id")) {
                String p = pattern.toLowerCase();
                if (p.contains("/budget")) value = ids.get("budget");
                else if (p.contains("/envelope")) value = ids.get("envelope");
                else if (p.contains("/vas") || p.contains("airtime") || p.contains("/data")) value = ids.get("vas");
                else if (p.contains("/wallet")) value = ids.get("wallet");
                else if (p.contains("subscription") || p.contains("/plan")) value = ids.get("plan");
                else value = ids.get("user");
            } else value = "1";
            m.appendReplacement(out, Matcher.quoteReplacement(value));
        }
        m.appendTail(out);
        return out.toString();
    }
}
