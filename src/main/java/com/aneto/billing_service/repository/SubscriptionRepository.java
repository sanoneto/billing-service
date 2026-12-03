package com.aneto.billing_service.repository;

import com.aneto.billing_service.models.Subscription;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface SubscriptionRepository extends JpaRepository<Subscription, Long> {
    Optional<Subscription> findByUserPublicId(UUID userPublicId);
    List<Subscription> findAllByUserPublicId(UUID userPublicId);
    Optional<Subscription> findByUsername(String username);
    Optional<Subscription> findByStripeCustomerId(String stripeCustomerId);
    List<Subscription> findAllByStripeCustomerId(String stripeCustomerId);
    Optional<Subscription> findByStripeSubscriptionId(String stripeSubscriptionId);
    boolean existsByLastProcessedEventId(String eventId);
}