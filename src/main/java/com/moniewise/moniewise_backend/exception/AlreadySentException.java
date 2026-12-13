package com.moniewise.moniewise_backend.exception;

import com.moniewise.moniewise_backend.aml.OutflowBlockedException;
import com.moniewise.moniewise_backend.service.TransferOnceService.State;
import org.springframework.http.HttpStatus;

/**
 * The same transfer was asked for a second time. Nothing new was sent; {@link #getState()} says what
 * happened to the first one.
 *
 * <p>It is an {@link OutflowBlockedException} because every transfer controller lets that one through
 * to the global handler untouched, and does not count it as a failed attempt.
 */
public class AlreadySentException extends OutflowBlockedException {

    public static final String CODE = "ALREADY_SENT";

    private final State state;
    private final String reference;

    public AlreadySentException(State state, String reference, String message) {
        super(CODE, message, null);
        this.state = state;
        this.reference = reference;
    }

    public State getState() {
        return state;
    }

    public String getReference() {
        return reference;
    }

    @Override
    public HttpStatus getStatus() {
        return HttpStatus.CONFLICT;
    }
}
