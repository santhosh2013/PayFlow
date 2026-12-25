CREATE TABLE users (
    id UUID PRIMARY KEY,
    email VARCHAR(254) NOT NULL UNIQUE CHECK (email = lower(email)),
    password_hash VARCHAR(100) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE TABLE roles (name VARCHAR(20) PRIMARY KEY);
INSERT INTO roles VALUES ('CUSTOMER'), ('ADMIN');
CREATE TABLE user_roles (
    user_id UUID NOT NULL REFERENCES users(id),
    role_name VARCHAR(20) NOT NULL REFERENCES roles(name),
    PRIMARY KEY (user_id, role_name)
);
