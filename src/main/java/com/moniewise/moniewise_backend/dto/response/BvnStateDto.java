package com.moniewise.moniewise_backend.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.Map;

/**
 * Where a customer is between typing a BVN and having an account. Carries only
 * what the "Is this you?" card shows, never the BVN, NIN or address.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record BvnStateDto(State state, String confirmationId, String firstName, String lastName,
                          String dateOfBirth, Map<String, Object> wallet) {

    public enum State {
        /** Nothing checked yet: ask for the BVN. */
        NONE,
        /** Checked: show "Is this you?". */
        CONFIRM,
        /** The customer said yes; the account is not open yet. */
        CONFIRMED,
        /** The account is open. */
        READY
    }

    public static BvnStateDto of(State state) {
        return new BvnStateDto(state, null, null, null, null, null);
    }
}
