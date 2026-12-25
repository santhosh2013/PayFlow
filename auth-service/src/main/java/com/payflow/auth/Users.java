package com.payflow.auth;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

/** Identity lookup backed by PostgreSQL uniqueness. */
public interface Users extends JpaRepository<User, UUID> {
    Optional<User> findByEmail(String email);
}
