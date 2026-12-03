package com.aneto.billing_service.dto;

import java.io.Serializable;

public record EmailQueuePayload(
        String name,
        String from,
        String to,
        String subject,
        String message,
        String resetLink
) implements Serializable {}