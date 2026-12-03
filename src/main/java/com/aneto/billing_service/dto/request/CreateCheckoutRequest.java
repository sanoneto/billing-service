package com.aneto.billing_service.dto.request;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.util.UUID;

public record CreateCheckoutRequest(
        @NotNull UUID userPublicId,
        @NotBlank String username,
        @NotBlank @Email String userEmail,
        @NotBlank String planCode,
        String moduleCode,
        @NotBlank String priceId
) {
    public String effectiveModuleCode() {
        return (moduleCode != null && !moduleCode.isBlank()) ? moduleCode : planCode;
    }
}