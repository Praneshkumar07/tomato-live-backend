package com.tomato.live.eval;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomato.live.auth.JwtService;
import com.tomato.live.auth.Role;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/eval")
@ConditionalOnProperty(name = "tomato.eval.enabled", havingValue = "true")
public class EvalController {

    private final UserRepository userRepository;
    private final RiderRepository riderRepository;
    private final JwtService jwtService;

    public EvalController(UserRepository userRepository, RiderRepository riderRepository, JwtService jwtService) {
        this.userRepository = userRepository;
        this.riderRepository = riderRepository;
        this.jwtService = jwtService;
    }

    public record Coordinates(double lat, double lng) {}

    public record CreateActorsRequest(
            @Min(0) @Max(500) int riders,
            @Min(0) @Max(500) int restaurants,
            @Min(0) @Max(500) int customers,
            Coordinates near,
            @JsonProperty("rider_capacity") Integer riderCapacity
    ) {}

    public record RiderActor(UUID id, String token, int capacity) {}
    public record BasicActor(UUID id, String token) {}
    public record CreateActorsResponse(
            List<RiderActor> riders,
            List<BasicActor> restaurants,
            List<BasicActor> customers
    ) {}

    @PostMapping("/actors")
    @Transactional
    public CreateActorsResponse createActors(@Valid @RequestBody CreateActorsRequest req) {
        double baseLat = req.near() != null ? req.near().lat() : 12.9716;
        double baseLng = req.near() != null ? req.near().lng() : 77.5946;
        int capacity = (req.riderCapacity() != null && req.riderCapacity() > 0) ? req.riderCapacity() : 2;

        List<RiderActor> riders = new ArrayList<>();
        for (int i = 0; i < req.riders(); i++) {
            UUID id = UUID.randomUUID();
            userRepository.save(new UserEntity(id, Role.RIDER, "Rider-" + (i + 1), baseLat, baseLng));
            riderRepository.save(new RiderEntity(id, capacity));
            riders.add(new RiderActor(id, jwtService.generateToken(id, Role.RIDER), capacity));
        }

        List<BasicActor> restaurants = new ArrayList<>();
        for (int i = 0; i < req.restaurants(); i++) {
            UUID id = UUID.randomUUID();
            userRepository.save(new UserEntity(id, Role.RESTAURANT, "Restaurant-" + (i + 1), baseLat, baseLng));
            restaurants.add(new BasicActor(id, jwtService.generateToken(id, Role.RESTAURANT)));
        }

        List<BasicActor> customers = new ArrayList<>();
        for (int i = 0; i < req.customers(); i++) {
            UUID id = UUID.randomUUID();
            userRepository.save(new UserEntity(id, Role.CUSTOMER, "Customer-" + (i + 1), baseLat, baseLng));
            customers.add(new BasicActor(id, jwtService.generateToken(id, Role.CUSTOMER)));
        }

        return new CreateActorsResponse(riders, restaurants, customers);
    }
}
