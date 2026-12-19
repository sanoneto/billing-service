package com.aneto.billing_service.repository;

import com.aneto.billing_service.models.Subscription;
import org.springframework.data.jpa.repository.JpaRepository;

import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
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
    // Same transaction as the subscription mutation. Concurrent deliveries wait for commit.
    @Modifying
    @Query(value = "insert into billing.stripe_webhook_receipt(event_id) values (:id) on conflict (event_id) do nothing", nativeQuery = true)
    int claimWebhook(@Param("id") String id);

    boolean existsByLastProcessedEventId(String eventId);
}