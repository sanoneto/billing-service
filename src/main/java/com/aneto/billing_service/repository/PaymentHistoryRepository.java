package com.aneto.billing_service.repository;

import com.aneto.billing_service.models.PaymentHistory;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

public interface PaymentHistoryRepository extends JpaRepository<PaymentHistory, Long> {
    List<PaymentHistory> findAllByUserPublicIdOrderByCreatedAtDesc(UUID userPublicId);
    List<PaymentHistory> findAllByUsernameOrderByCreatedAtDesc(String username);
    boolean existsByStripeEventId(String stripeEventId);
}