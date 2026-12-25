package com.payflow.auth;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.*;

/** Persistent identity; role assignment is exclusively server-side. */
@Entity @Table(name = "users")
public class User {
    @Id UUID id;
    @Column(nullable = false, unique = true) String email;
    @Column(name = "password_hash", nullable = false) String passwordHash;
    @Column(name = "created_at", nullable = false) Instant createdAt;
    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "user_roles", joinColumns = @JoinColumn(name = "user_id"))
    @Column(name = "role_name") Set<String> roles = new HashSet<>();

    protected User() {}
    User(String email, String passwordHash, String role) {
        this.id = UUID.randomUUID();
        this.email = email;
        this.passwordHash = passwordHash;
        this.createdAt = Instant.now();
        roles.add(role);
    }
}
