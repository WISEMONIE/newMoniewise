package com.moniewise.moniewise_backend.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.thymeleaf.context.Context;
import org.thymeleaf.spring5.SpringTemplateEngine;
import org.thymeleaf.templatemode.TemplateMode;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Every Wisemonie email renders on the shared layout (brand bar, sign-off, footer),
 * fills in its own details, and leaves nothing unfilled.
 */
class EmailTemplatesRenderTest {

    private static SpringTemplateEngine engine() {
        ClassLoaderTemplateResolver resolver = new ClassLoaderTemplateResolver();
        resolver.setPrefix("templates/");
        resolver.setSuffix(".html");
        resolver.setTemplateMode(TemplateMode.HTML);
        resolver.setCharacterEncoding("UTF-8");
        SpringTemplateEngine engine = new SpringTemplateEngine();
        engine.setTemplateResolver(resolver);
        return engine;
    }

    static Context sample(boolean withIos) {
        Context c = new Context();
        c.setVariables(Map.ofEntries(
                Map.entry("logoUrl", "https://wisemonie-backend.onrender.com/images/email_logo.png"),
                Map.entry("androidPlayStoreUrl", "https://play.google.com/store/apps/details?id=com.wisemonie"),
                Map.entry("hasIosAppStore", withIos),
                Map.entry("firstName", "Ada"), Map.entry("userName", "Ada"), Map.entry("email", "ada@example.test"),
                Map.entry("subject", "Wisemonie"), Map.entry("tag", "Money check"),
                Map.entry("title", "Service update"), Map.entry("headline", "Enjoy December, plan January"),
                Map.entry("body", "Before the next spend, set aside rent for January."),
                Map.entry("footerNote", "One clear step is enough."),
                Map.entry("hasCta", true), Map.entry("ctaLabel", "Plan my January"), Map.entry("ctaUrl", "https://wisemonie.com/open"),
                Map.entry("paragraphs", List.of("We know making more money is challenging enough.", "A plan makes it lighter.")),
                Map.entry("hasBalance", true), Map.entry("walletBalance", "12,500.00"),
                Map.entry("adviceItems", List.of(Map.of("title", "Split your money", "description", "Give every part a purpose."))),
                Map.entry("introParagraph", "You started something useful."), Map.entry("insightParagraph", "The next step is practical."),
                Map.entry("hasFundingDetails", true), Map.entry("bankName", "Rubies MFB"), Map.entry("accountNumber", "8012345678"),
                Map.entry("actionTitle", "Do this next"), Map.entry("actionItems", List.of("Open Wisemonie.", "Fund your wallet.")),
                Map.entry("trustNote", "Your BVN never leaves our banking partner."),
                Map.entry("deviceName", "Pixel 8"), Map.entry("ipAddress", "102.89.1.1"),
                Map.entry("loginTime", "9:14 AM (WAT)"), Map.entry("loginDate", "Friday, Dec 11, 2026"),
                Map.entry("supportParagraph", "We kept everything as you left it."), Map.entry("bvnTrustLine", "Used only to verify you."),
                Map.entry("ctaSubtext", "It takes less than 3 minutes."),
                Map.entry("firstPointIcon", "🧭"), Map.entry("firstPointTitle", "See where money goes"), Map.entry("firstPointBody", "Every naira gets a job."),
                Map.entry("secondPointIcon", "🛡️"), Map.entry("secondPointTitle", "Build a cushion"), Map.entry("secondPointBody", "Structure helps."),
                Map.entry("thirdPointIcon", "🌱"), Map.entry("thirdPointTitle", "Build habits"), Map.entry("thirdPointBody", "Automatic."),
                Map.entry("showUrgencyNotice", true), Map.entry("daysRemaining", 5), Map.entry("closingLine", "We will be here."),
                Map.entry("otpCode", "482913"), Map.entry("changedAt", "11 Dec 2026, 12:00 WAT"),
                Map.entry("resetLink", "https://wisemonie.com/reset?token=abc"),
                Map.entry("goalName", "Wedding"), Map.entry("principal", "200,000.00"), Map.entry("hasInterest", false),
                Map.entry("accruedInterest", "0.00"), Map.entry("totalPayout", "200,000.00"), Map.entry("projectedPayout", "200,000.00"),
                Map.entry("maturityDateLabel", "18 Dec 2026"),
                Map.entry("scenarioTitle", "Something got in the way"), Map.entry("scenarioBody", "We want to understand where."),
                Map.entry("reason", "Too many steps"), Map.entry("feedbackPrompt", "Reply with one line."),
                Map.entry("reasonOptions", List.of("Something felt unclear", "I found another app")),
                Map.entry("closingNote", "Sign in again to reactivate.")
        ));
        if (withIos) c.setVariable("iosAppStoreUrl", "https://apps.apple.com/app/wisemonie/id1");
        return c;
    }

    @ParameterizedTest
    @ValueSource(strings = {"account-closed", "admin-broadcast", "budget-engagement-nudge", "engagement-nudge",
            "lifecycle-recovery", "login-alert", "onboarding-reminder", "otp-email", "pin-changed-alert",
            "reset-password", "savings-matured", "savings-maturing-soon", "welcome-email"})
    void rendersOnTheSharedLayout(String template) throws Exception {
        String html = engine().process(template, sample(true));
        String dir = System.getProperty("emailPreviewDir");
        if (dir != null) Files.writeString(Path.of(dir, template + ".html"), html);

        assertTrue(html.contains("email_logo.png"), "brand bar logo");
        assertTrue(html.contains("Give every naira a job"), "brand bar line");
        assertTrue(html.contains("The Wisemonie team"), "sign-off");
        assertTrue(html.contains("Banking partner:"), "footer partner line");
        assertTrue(html.contains("Download the app"), "footer download bar");
        assertTrue(html.contains("apps.apple.com"), "App Store link when there is one");
        assertTrue(html.contains("All rights reserved."), "copyright");
        assertFalse(html.matches("(?s).*\\sth:[a-z]+=.*"), "no Thymeleaf left in the output");
        assertFalse(html.contains("${"), "nothing left unfilled");
        assertEquals(1, html.split("<html", -1).length - 1, "one document");

    }

    @Test
    void eachEmailFillsInItsOwnDetails() {
        SpringTemplateEngine e = engine();
        assertTrue(e.process("otp-email", sample(true)).contains("482913"));
        assertTrue(e.process("welcome-email", sample(true)).contains("8012345678"));
        assertTrue(e.process("login-alert", sample(true)).contains("102.89.1.1"));
        assertTrue(e.process("reset-password", sample(true)).contains("href=\"https://wisemonie.com/reset?token=abc\""),
                "the reset link is a real button now");
        assertTrue(e.process("savings-matured", sample(true)).contains("200,000.00"));
        assertTrue(e.process("engagement-nudge", sample(true)).contains("Enjoy December, plan January"));
        assertTrue(e.process("budget-engagement-nudge", sample(true)).contains("1. Split your money"));
    }

    @Test
    void bvnServiceBackEmailSaysItPlainly() throws Exception {
        Context c = sample(true);
        NotificationService.fillBvnServiceBack(c, "Ada");
        String html = engine().process("lifecycle-recovery", c);
        String dir = System.getProperty("emailPreviewDir");
        if (dir != null) Files.writeString(Path.of(dir, "bvn-service-back.html"), html);
        assertTrue(html.contains("The BVN check is working again"));
        assertTrue(html.contains("Open Wisemonie."));
        assertFalse(html.contains("8012345678"), "no account number yet");
        assertFalse(html.contains("${"));
    }

    @Test
    void withoutAnAppStoreLinkOnlyGooglePlayShows() {
        String html = engine().process("onboarding-reminder", sample(false));
        assertTrue(html.contains("play.google.com"));
        assertFalse(html.contains("App Store"));
    }

    @Test
    void emailImagesAlwaysLoadFromAPublicHttpsServer() {
        assertEquals("https://newmoniewise-6vpj.onrender.com/images/email_logo.png",
                NotificationService.emailLogoUrl("http://localhost:9000"));
        assertEquals("https://newmoniewise-6vpj.onrender.com/images/email_logo.png",
                NotificationService.emailLogoUrl(null));
        assertEquals("https://api.wisemonie.com/images/email_logo.png",
                NotificationService.emailLogoUrl("https://api.wisemonie.com/"));
    }
}
