variable "project_id" { type = string }
variable "region" { type = string }
variable "name" { type = string }
variable "image" { type = string }
variable "network_id" { type = string }
variable "subnet_id" { type = string }
variable "deletion_protection" { type = bool }
variable "environment" { type = map(string) }
variable "secrets" { type = map(object({ secret = string, version = string })) }
variable "public" {
  type    = bool
  default = false
}
variable "memory" {
  type    = string
  default = "768Mi"
}
variable "probe_path" {
  type    = string
  default = "/actuator/health/readiness"
}

resource "google_service_account" "runtime" {
  account_id   = "payflow-${var.name}"
  display_name = "PayFlow ${var.name} runtime"
}
resource "google_secret_manager_secret_iam_member" "runtime" {
  for_each  = var.secrets
  project   = var.project_id
  secret_id = each.value.secret
  role      = "roles/secretmanager.secretAccessor"
  member    = "serviceAccount:${google_service_account.runtime.email}"
}
resource "google_cloud_run_v2_service" "main" {
  name                = var.name
  location            = var.region
  deletion_protection = var.deletion_protection
  ingress             = var.public ? "INGRESS_TRAFFIC_ALL" : "INGRESS_TRAFFIC_INTERNAL_ONLY"
  template {
    service_account                  = google_service_account.runtime.email
    timeout                          = "60s"
    max_instance_request_concurrency = 40
    scaling {
      min_instance_count = 1
      max_instance_count = 3
    }
    vpc_access {
      egress = "ALL_TRAFFIC"
      network_interfaces {
        network    = var.network_id
        subnetwork = var.subnet_id
      }
    }
    containers {
      image = var.image
      ports {
        container_port = 8080
      }
      resources {
        limits            = { cpu = "1", memory = var.memory }
        cpu_idle          = false
        startup_cpu_boost = true
      }
      dynamic "env" {
        for_each = var.environment
        content {
          name  = env.key
          value = env.value
        }
      }
      dynamic "env" {
        for_each = var.secrets
        content {
          name = env.key
          value_source {
            secret_key_ref {
              secret  = env.value.secret
              version = env.value.version
            }
          }
        }
      }
      startup_probe {
        initial_delay_seconds = 20
        timeout_seconds       = 5
        period_seconds        = 10
        failure_threshold     = 24
        http_get {
          path = var.probe_path
        }
      }
      liveness_probe {
        period_seconds    = 20
        timeout_seconds   = 5
        failure_threshold = 3
        http_get {
          path = var.public ? "/" : "/actuator/health/liveness"
        }
      }
    }
  }
  depends_on = [google_secret_manager_secret_iam_member.runtime]
}
# Internal services rely on private ingress + application authentication.
# No caller currently injects Cloud Run IAM identity tokens.
resource "google_cloud_run_v2_service_iam_member" "invoke" {
  project  = var.project_id
  location = var.region
  name     = google_cloud_run_v2_service.main.name
  role     = "roles/run.invoker"
  member   = "allUsers"
}
output "url" { value = google_cloud_run_v2_service.main.uri }
