package com.moniewise.moniewise_backend.dto.request;

import lombok.Data;
import lombok.ToString;

@Data
public class PinRequest {
    @ToString.Exclude // never in a log
    private String pin;
    @ToString.Exclude
    private String confirmPin; // Only needed for creation
    private String password;   // Optional: Require login password to set a PIN (High Security)
}