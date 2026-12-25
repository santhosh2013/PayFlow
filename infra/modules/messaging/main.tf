variable "project_id" { type = string }
variable "region" { type = string }
variable "zone" { type = string }
variable "network_id" { type = string }
variable "subnet_id" { type = string }
variable "subnet_cidr" { type = string }
variable "deletion_protection" { type = bool }

resource "google_compute_address" "kafka" {
  name         = "payflow-kafka-private"
  region       = var.region
  address_type = "INTERNAL"
  subnetwork   = var.subnet_id
}
resource "google_service_account" "kafka" {
  account_id   = "payflow-kafka"
  display_name = "PayFlow Kafka VM with no project roles"
}
resource "google_compute_disk" "kafka" {
  name = "payflow-kafka-data"
  type = "pd-balanced"
  zone = var.zone
  size = 50
  lifecycle {
    prevent_destroy = true
  }
}
resource "google_compute_firewall" "kafka" {
  name          = "payflow-private-kafka"
  network       = var.network_id
  source_ranges = [var.subnet_cidr]
  target_tags   = ["payflow-kafka"]
  allow {
    protocol = "tcp"
    ports    = ["9092"]
  }
}
resource "google_compute_instance" "kafka" {
  name                = "payflow-kafka"
  machine_type        = "e2-standard-2"
  zone                = var.zone
  deletion_protection = var.deletion_protection
  tags                = ["payflow-kafka"]
  boot_disk {
    initialize_params {
      image = "debian-cloud/debian-12"
      size  = 20
    }
  }
  attached_disk {
    source      = google_compute_disk.kafka.id
    device_name = "kafka-data"
  }
  network_interface {
    subnetwork = var.subnet_id
    network_ip = google_compute_address.kafka.address
  }
  service_account {
    email  = google_service_account.kafka.email
    scopes = ["https://www.googleapis.com/auth/cloud-platform"]
  }
  shielded_instance_config {
    enable_secure_boot          = true
    enable_vtpm                 = true
    enable_integrity_monitoring = true
  }
  metadata = {
    enable-oslogin         = "TRUE"
    block-project-ssh-keys = "TRUE"
  }
  metadata_startup_script = templatefile("${path.module}/kafka-startup.sh.tftpl", {
    kafka_ip = google_compute_address.kafka.address
  })
}
resource "google_redis_instance" "main" {
  name                    = "payflow-redis"
  region                  = var.region
  tier                    = "BASIC"
  memory_size_gb          = 1
  redis_version           = "REDIS_7_2"
  authorized_network      = var.network_id
  connect_mode            = "PRIVATE_SERVICE_ACCESS"
  auth_enabled            = true
  transit_encryption_mode = "DISABLED"
}
resource "google_secret_manager_secret" "redis" {
  secret_id = "payflow-redis-password"
  replication {
    auto {}
  }
}
resource "google_secret_manager_secret_version" "redis" {
  secret      = google_secret_manager_secret.redis.id
  secret_data = google_redis_instance.main.auth_string
}
output "kafka_bootstrap" { value = "${google_compute_address.kafka.address}:9092" }
output "redis_host" { value = google_redis_instance.main.host }
output "redis_password_secret" {
  value = {
    secret  = google_secret_manager_secret.redis.secret_id
    version = google_secret_manager_secret_version.redis.version
  }
}
