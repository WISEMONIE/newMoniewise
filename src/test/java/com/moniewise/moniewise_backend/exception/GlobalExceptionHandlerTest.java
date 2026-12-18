package com.moniewise.moniewise_backend.exception;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Only our own faults are answered as a server error (500). */
class GlobalExceptionHandlerTest {

    @RestController
    static class Pages {
        @GetMapping("/plans/{id}") Object plan(@PathVariable Long id, @RequestParam String kind) { return Map.of(); }
        @PostMapping("/plans") Object make(@RequestBody Map<String, Object> plan) { return Map.of(); }
        @GetMapping("/gone") Object gone() { throw new ResourceNotFoundException("Transaction not found"); }
        @GetMapping("/gone-too") Object goneToo() { throw new javax.persistence.EntityNotFoundException(); }
        @GetMapping("/bug") Object bug() { throw new NullPointerException("secret detail"); }
        @GetMapping("/away") Object away() {
            throw new TransferNotSentException(TransferNotSentException.UNREACHABLE, TransferNotSentException.UNREACHABLE, null);
        }
        @GetMapping("/refused") Object refused() {
            throw new TransferNotSentException("Rubies transfer failed [51]: float 12345", TransferNotSentException.REFUSED, null);
        }
    }

    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new Pages())
            .setControllerAdvice(new GlobalExceptionHandler())
            .defaultRequest(get("/").accept(MediaType.APPLICATION_JSON)).build();

    @Test
    void anAppNewerThanTheServerIsNotAServerError() throws Exception {
        mvc.perform(post("/gone")).andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.message").value("This is not available right now. Please try again later."));
    }

    @Test
    void aRequestWeCannotReadIsABadRequest() throws Exception {
        mvc.perform(get("/plans/1")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").isNotEmpty());
        mvc.perform(get("/plans/one?kind=a")).andExpect(status().isBadRequest());
        mvc.perform(post("/plans").contentType(MediaType.APPLICATION_JSON).content("{oops")).andExpect(status().isBadRequest());
        mvc.perform(post("/plans").contentType(MediaType.TEXT_PLAIN).content("a")).andExpect(status().isBadRequest());
    }

    @Test
    void whatIsNotThereIsNotFound() throws Exception {
        mvc.perform(get("/gone")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value("Transaction not found"));
        mvc.perform(get("/gone-too")).andExpect(status().isNotFound());
    }

    @Test
    void aBankThatDidNotTakeItSaysNothingWasSent() throws Exception {
        mvc.perform(get("/away")).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("TRANSFER_NOT_SENT"))
                .andExpect(jsonPath("$.message").value(TransferNotSentException.UNREACHABLE));
        mvc.perform(get("/refused")).andExpect(status().isServiceUnavailable())
                .andExpect(content().string(not(containsString("12345"))));
    }

    @Test
    void ourOwnFaultIsStillAServerErrorAndGivesNothingAway() throws Exception {
        mvc.perform(get("/bug")).andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.correlationId").isNotEmpty())
                .andExpect(content().string(not(containsString("secret"))));
    }
}
