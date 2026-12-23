package com.tomato.live.eval;

import com.tomato.live.auth.Role;
import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "users")
public class UserEntity {

    @Id
    private UUID id;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private Role role;

    @Column(nullable = false, length = 120)
    private String name;

    private Double lat;
    private Double lng;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    protected UserEntity() {}

    public UserEntity(UUID id, Role role, String name, Double lat, Double lng) {
        this.id = id;
        this.role = role;
        this.name = name;
        this.lat = lat;
        this.lng = lng;
        this.createdAt = Instant.now();
    }

    public UUID getId() { return id; }
    public Role getRole() { return role; }
    public String getName() { return name; }
    public Double getLat() { return lat; }
    public Double getLng() { return lng; }
}
