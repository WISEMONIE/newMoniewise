package com.moniewise.moniewise_backend.service;

import com.moniewise.moniewise_backend.dto.response.AiDashboardNextActionResponse;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Every message is about the step the person is on. */
class MonnieFirstStepsTest {

    private static AiDashboardNextActionResponse say(boolean account, boolean money, boolean budget) {
        return MonnieFirstSteps.forPerson("Ada", account, money, budget);
    }

    @Test
    void eachStepHasItsOwnMessagesAndButton() {
        AiDashboardNextActionResponse open = say(false, false, false);
        assertEquals("Ada, open your account", open.getTitle());
        assertEquals("fund_wallet", open.getActionType());
        assertEquals(4, open.getVariants().size());
        for (var v : open.getVariants()) {
            assertTrue((v.getTitle() + v.getMessage()).toLowerCase().contains("account"), v.getTitle());
        }

        AiDashboardNextActionResponse fund = say(true, false, false);
        assertEquals("Fund Wallet", fund.getCtaLabel());
        for (var v : fund.getVariants()) {
            assertTrue((v.getTitle() + v.getMessage()).toLowerCase().matches(".*(add money|send|lands).*"), v.getTitle());
        }

        AiDashboardNextActionResponse plan = say(true, true, false);
        assertEquals("create_budget", plan.getActionType());
        for (var v : plan.getVariants()) {
            assertTrue((v.getTitle() + v.getMessage()).toLowerCase().matches(".*(plan|budget).*"), v.getTitle());
        }
    }

    @Test
    void nobodyPastTheseStepsGetsThem() {
        assertNull(say(true, true, true));
        assertNull(say(true, false, true), "a finished budget and an empty wallet");
        assertNull(say(false, false, true));
        assertNull(say(false, true, false));
    }

    @Test
    void neverSpeaksOfPaydayFeesOrANameWeDoNotHave() {
        for (String name : new String[]{null, "", "there"}) {
            for (int i = 0; i < 4; i++) {
                var r = MonnieFirstSteps.forPerson(name, i > 0, i > 1, false);
                assertFalse(r.getTitle().startsWith(","));
                assertFalse(r.getTitle().contains("there") || r.getTitle().contains("null"));
                for (var v : r.getVariants()) {
                    assertFalse((v.getTitle() + v.getMessage()).toLowerCase().matches(".*(payday|salary|fee|₦).*"));
                }
            }
        }
    }
}
