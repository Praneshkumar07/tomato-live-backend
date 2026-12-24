package com.tomato.live;

import com.tomato.live.auth.Role;
import com.tomato.live.auth.UserPrincipal;
import com.tomato.live.common.ApiException;
import com.tomato.live.dispatch.DispatchOfferEntity;
import com.tomato.live.dispatch.DispatchOfferRepository;
import com.tomato.live.dispatch.DispatchService;
import com.tomato.live.dispatch.OfferStatus;
import com.tomato.live.eval.RiderEntity;
import com.tomato.live.eval.RiderRepository;
import com.tomato.live.eval.UserEntity;
import com.tomato.live.eval.UserRepository;
import com.tomato.live.order.OrderDtos;
import com.tomato.live.order.OrderEntity;
import com.tomato.live.order.OrderRepository;
import com.tomato.live.order.OrderService;
import com.tomato.live.order.OrderStatus;
import com.tomato.live.order.PaymentStatus;
import com.tomato.live.payment.HmacVerifier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class DispatchConcurrencyIntegrationTest {

    @Autowired private UserRepository userRepository;
    @Autowired private RiderRepository riderRepository;
    @Autowired private OrderRepository orderRepository;
    @Autowired private DispatchOfferRepository offerRepository;
    @Autowired private DispatchService dispatchService;
    @Autowired private OrderService orderService;
    @Autowired private HmacVerifier hmacVerifier;
    @Autowired private MockMvc mockMvc;

    @Test
    void parallelAcceptOnSameOrder_onlyOneRiderWins() throws Exception {
        UUID customerId = createUser(Role.CUSTOMER);
        UUID restaurantId = createUser(Role.RESTAURANT);
        UUID rider1 = createRider(2);
        UUID rider2 = createRider(2);

        OrderEntity order = createReadyOrder(customerId, restaurantId);

        // Worst-case race: two pending offers exist for the same order simultaneously
        DispatchOfferEntity offer1 = offerRepository.save(
                new DispatchOfferEntity(UUID.randomUUID(), order.getId(), rider1, Instant.now().plusSeconds(30)));
        DispatchOfferEntity offer2 = offerRepository.save(
                new DispatchOfferEntity(UUID.randomUUID(), order.getId(), rider2, Instant.now().plusSeconds(30)));

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger wins = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();

        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<?> f1 = pool.submit(() -> runAccept(ready, start, rider1, offer1.getId(), wins, conflicts));
            Future<?> f2 = pool.submit(() -> runAccept(ready, start, rider2, offer2.getId(), wins, conflicts));

            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown(); // Fire both threads at the exact same instant
            f1.get(10, TimeUnit.SECONDS);
            f2.get(10, TimeUnit.SECONDS);
        }

        assertEquals(1, wins.get(), "Exactly one rider must win the order");
        assertEquals(1, conflicts.get(), "The second rider must receive 409 Conflict");

        OrderEntity reloaded = orderRepository.findById(order.getId()).orElseThrow();
        assertNotNull(reloaded.getAssignedRiderId());

        int totalActiveLoad = riderRepository.findById(rider1).orElseThrow().getActiveOrdersCount()
                + riderRepository.findById(rider2).orElseThrow().getActiveOrdersCount();
        assertEquals(1, totalActiveLoad, "Only the winning rider's load should increment");
    }

    @Test
    void parallelAcceptExceedingRiderCapacity_neverExceedsCapacity() throws Exception {
        UUID customerId = createUser(Role.CUSTOMER);
        UUID restaurantId = createUser(Role.RESTAURANT);
        int capacity = 2;
        UUID riderId = createRider(capacity);

        int totalOffers = 5;
        List<DispatchOfferEntity> offers = new ArrayList<>();
        for (int i = 0; i < totalOffers; i++) {
            OrderEntity order = createReadyOrder(customerId, restaurantId);
            offers.add(offerRepository.save(
                    new DispatchOfferEntity(UUID.randomUUID(), order.getId(), riderId, Instant.now().plusSeconds(30))));
        }

        CountDownLatch ready = new CountDownLatch(totalOffers);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger wins = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();

        try (ExecutorService pool = Executors.newFixedThreadPool(totalOffers)) {
            List<Future<?>> futures = new ArrayList<>();
            for (DispatchOfferEntity offer : offers) {
                futures.add(pool.submit(() -> runAccept(ready, start, riderId, offer.getId(), wins, conflicts)));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            for (Future<?> f : futures) {
                f.get(10, TimeUnit.SECONDS);
            }
        }

        assertEquals(capacity, wins.get(), "Rider must accept at most their capacity");
        assertEquals(totalOffers - capacity, conflicts.get(), "Overflow accepts must fail with 409");
        assertEquals(capacity, riderRepository.findById(riderId).orElseThrow().getActiveOrdersCount());
    }

    @Test
    void lateAcceptAfter30sTimeout_rejectedAndMarkedExpired() {
        UUID customerId = createUser(Role.CUSTOMER);
        UUID restaurantId = createUser(Role.RESTAURANT);
        UUID riderId = createRider(2);
        OrderEntity order = createReadyOrder(customerId, restaurantId);

        // Offer expired 2 seconds ago
        DispatchOfferEntity expiredOffer = offerRepository.save(
                new DispatchOfferEntity(UUID.randomUUID(), order.getId(), riderId, Instant.now().minusSeconds(2)));

        ApiException ex = assertThrows(ApiException.class, () ->
                dispatchService.acceptOffer(new UserPrincipal(riderId, Role.RIDER), riderId, expiredOffer.getId()));

        assertEquals(HttpStatus.CONFLICT, ex.getStatus());
        assertEquals("OFFER_EXPIRED", ex.getCode());

        // Proves noRollbackFor persisted the EXPIRED state
        DispatchOfferEntity reloadedOffer = offerRepository.findById(expiredOffer.getId()).orElseThrow();
        assertEquals(OfferStatus.EXPIRED, reloadedOffer.getStatus());
        assertNull(orderRepository.findById(order.getId()).orElseThrow().getAssignedRiderId());
    }

    @Test
    void concurrentOrderCreationWithSameIdempotencyKey_createsSingleOrder() throws Exception {
        UUID customerId = createUser(Role.CUSTOMER);
        UUID restaurantId = createUser(Role.RESTAURANT);
        UserPrincipal customer = new UserPrincipal(customerId, Role.CUSTOMER);
        String idemKey = "race-idem-" + UUID.randomUUID();
        var req = new OrderDtos.CreateOrderRequest(restaurantId, new BigDecimal("299.00"), 12.975, 77.600);

        int threads = 8;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        Set<UUID> returnedIds = ConcurrentHashMap.newKeySet();
        AtomicInteger createdCount = new AtomicInteger();

        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        start.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    OrderService.CreateOrderResult result = orderService.createOrder(customer, idemKey, req);
                    returnedIds.add(result.order().getId());
                    if (result.created()) {
                        createdCount.incrementAndGet();
                    }
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            for (Future<?> f : futures) {
                f.get(10, TimeUnit.SECONDS);
            }
        }

        assertEquals(1, returnedIds.size(), "All concurrent retries must return the exact same order ID");
        assertEquals(1, createdCount.get(), "Exactly one request must create the row");
    }

    @Test
    void paymentWebhook_rejectsForgedAndDeduplicatesReplay() throws Exception {
        UUID customerId = createUser(Role.CUSTOMER);
        UUID restaurantId = createUser(Role.RESTAURANT);
        OrderEntity order = orderRepository.save(new OrderEntity(
                UUID.randomUUID(), customerId, restaurantId,
                new BigDecimal("500.00"), 12.975, 77.600, "idem-wh-" + UUID.randomUUID()
        ));

        long ts = Instant.now().getEpochSecond();
        String eventId = "evt_test_" + UUID.randomUUID();
        String rawBody = "{\"id\":\"" + eventId + "\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\""
                + order.getId() + "\",\"amount\":500.00}}";

        // 1. Forged signature -> 401
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", "t=" + ts + ",v1=deadbeef")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawBody))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_SIGNATURE"));

        // 2. Valid HMAC signature -> 200, duplicate = false
        String validSig = hmacVerifier.computeHmacSha256Hex(ts + "." + rawBody);
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", "t=" + ts + ",v1=" + validSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.duplicate").value(false));

        assertEquals(PaymentStatus.SUCCEEDED, orderRepository.findById(order.getId()).orElseThrow().getPaymentStatus());

        // 3. Replay of same signed webhook -> 200, duplicate = true
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", "t=" + ts + ",v1=" + validSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.duplicate").value(true));
    }

    private void runAccept(
            CountDownLatch ready, CountDownLatch start,
            UUID riderId, UUID offerId,
            AtomicInteger wins, AtomicInteger conflicts) {
        ready.countDown();
        try {
            start.await();
            dispatchService.acceptOffer(new UserPrincipal(riderId, Role.RIDER), riderId, offerId);
            wins.incrementAndGet();
        } catch (ApiException ex) {
            if (ex.getStatus() == HttpStatus.CONFLICT) {
                conflicts.incrementAndGet();
            } else {
                throw ex;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private UUID createUser(Role role) {
        UUID id = UUID.randomUUID();
        userRepository.save(new UserEntity(id, role, role.name() + "-" + id, 12.9716, 77.5946));
        return id;
    }

    private UUID createRider(int capacity) {
        UUID id = createUser(Role.RIDER);
        riderRepository.save(new RiderEntity(id, capacity));
        return id;
    }

    private OrderEntity createReadyOrder(UUID customerId, UUID restaurantId) {
        OrderEntity order = new OrderEntity(
                UUID.randomUUID(), customerId, restaurantId,
                new BigDecimal("250.00"), 12.978, 77.605, "idem-" + UUID.randomUUID()
        );
        order.setPaymentStatus(PaymentStatus.SUCCEEDED);
        order.transitionTo(OrderStatus.ACCEPTED);
        order.transitionTo(OrderStatus.READY);
        return orderRepository.save(order);
    }
}
