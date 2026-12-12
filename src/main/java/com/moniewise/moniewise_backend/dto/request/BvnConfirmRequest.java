package com.moniewise.moniewise_backend.dto.request;

import lombok.Getter;
import lombok.Setter;

import javax.validation.constraints.Size;

@Getter
@Setter
public class BvnConfirmRequest {

    /** From the check or from GET /api/kyc/bvn/state. Blank only asks to open an account already confirmed. */
    @Size(max = 36)
    private String confirmationId;
}
