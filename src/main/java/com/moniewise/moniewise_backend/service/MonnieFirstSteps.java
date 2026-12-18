package com.moniewise.moniewise_backend.service;

import com.moniewise.moniewise_backend.dto.response.AiDashboardNextActionResponse;
import com.moniewise.moniewise_backend.dto.response.AiDashboardNextActionResponse.PromptVariant;

import java.util.ArrayList;
import java.util.List;

/**
 * What Monnie says before someone's first budget. Until then every message is
 * about the step they are on: open the account, add money, make the budget.
 * Written by us and never by the AI, so none of them can wander off.
 *
 * <p>The app says the same things (monnie_stage.dart).
 */
final class MonnieFirstSteps {

    private MonnieFirstSteps() {}

    /** Null when they are past these steps. */
    static AiDashboardNextActionResponse forPerson(String firstName, boolean hasAccount, boolean hasMoney,
                                                   boolean hasHadABudget) {
        if (hasHadABudget) return null;
        String name = firstName == null || firstName.isBlank() || "there".equals(firstName) ? "" : firstName.trim();
        if (!hasAccount) {
            // Money without an account number is an old record, not a new person.
            return hasMoney ? null : step("account", "Open my account", "fund_wallet",
                    (name.isEmpty() ? "Start here: open" : name + ", open") + " your account",
                    "Until then, your money stays in one balance and is easy to finish. Open it, and you choose the days it comes out.",
                    "Rent money isn't protected yet",
                    "Once your account is open, you can lock rent until the day you pay. Nothing else can touch it.",
                    "You can start saving too",
                    "Open your account, put money aside, and it stays locked until the date you pick.",
                    "All you need is your BVN",
                    "You get your own account number, and you can send money to it from any bank.");
        }
        if (!hasMoney) {
            return step("money", "Fund Wallet", "fund_wallet",
                    (name.isEmpty() ? "Your" : name + ", your") + " wallet is ready. Add money",
                    "Send any amount to your account number from your bank. Then you choose where it goes.",
                    "Your first budget needs money",
                    "Once it lands, food, transport and rent each get their own share, on the days you choose.",
                    "An empty wallet can't protect rent",
                    "Add money and lock the rent part until the day you pay. It is there when you need it.");
        }
        return step("budget", "Create my first budget", "create_budget",
                (name.isEmpty() ? "Your" : name + ", your") + " money is in. Give it a plan",
                "In one balance it is easy to finish. Choose what it is for and how much comes out each day.",
                "Make food money last",
                "In a budget, a little opens for you every day, so it gets to the end.",
                "Keep rent safe from today",
                "Put rent in your first budget and it stays locked until the day you pay. You decide the amount and the date.");
    }

    /** {@code lines}: a title, its message, the next title, its message... */
    private static AiDashboardNextActionResponse step(String stage, String button, String action, String... lines) {
        List<PromptVariant> variants = new ArrayList<>();
        for (int i = 0; i < lines.length; i += 2) {
            PromptVariant v = new PromptVariant();
            v.setTitle(lines[i]);
            v.setMessage(lines[i + 1]);
            variants.add(v);
        }
        AiDashboardNextActionResponse r = new AiDashboardNextActionResponse();
        r.setTitle(lines[0]);
        r.setMessage(lines[1]);
        r.setCtaLabel(button);
        r.setActionType(action);
        r.setPriority("high");
        r.setReason("Before the first budget: " + stage);
        r.setSource("stage_" + stage);
        r.setConfidence(1.0);
        r.setVariants(variants);
        return r;
    }
}
