variable "region" { type = string }
variable "network_id" { type = string }
variable "databases" { type = set(string) }
variable "deletion_protection" { type = bool }

resource "google_sql_database_instance" "main" {
  name                = "payflow-postgres"
  database_version    = "POSTGRES_17"
  region              = var.region
  deletion_protection = var.deletion_protection
  settings {
    tier                        = "db-custom-2-7680"
    edition                     = "ENTERPRISE"
    availability_type           = "REGIONAL"
    disk_type                   = "PD_SSD"
    disk_size                   = 20
    disk_autoresize             = true
    deletion_protection_enabled = var.deletion_protection
    ip_configuration {
      ipv4_enabled    = false
      private_network = var.network_id
    }
    backup_configuration {
      enabled                        = true
      point_in_time_recovery_enabled = true
      start_time                     = "03:00"
    }
  }
}
resource "google_sql_database" "service" {
  for_each = var.databases
  name     = "payflow_${each.key}"
  instance = google_sql_database_instance.main.name
}
resource "random_password" "service" {
  for_each = var.databases
  length   = 40
  special  = false
}
resource "google_sql_user" "service" {
  for_each = var.databases
  name     = "payflow_${each.key}"
  instance = google_sql_database_instance.main.name
  password = random_password.service[each.key].result
}
resource "google_secret_manager_secret" "password" {
  for_each  = var.databases
  secret_id = "payflow-${each.key}-db-password"
  replication {
    auto {}
  }
}
resource "google_secret_manager_secret_version" "password" {
  for_each    = var.databases
  secret      = google_secret_manager_secret.password[each.key].id
  secret_data = random_password.service[each.key].result
}
output "private_ip" { value = google_sql_database_instance.main.private_ip_address }
output "password_secrets" {
  value = { for name in var.databases : name => {
    secret  = google_secret_manager_secret.password[name].secret_id
    version = google_secret_manager_secret_version.password[name].version
  } }
}
