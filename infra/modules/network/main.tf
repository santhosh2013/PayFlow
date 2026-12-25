variable "project_id" { type = string }
variable "region" { type = string }

resource "google_compute_network" "main" {
  name                    = "payflow"
  auto_create_subnetworks = false
}
resource "google_compute_subnetwork" "main" {
  name                     = "payflow-runtime"
  region                   = var.region
  network                  = google_compute_network.main.id
  ip_cidr_range            = "10.42.0.0/24"
  private_ip_google_access = true
}
resource "google_compute_global_address" "services" {
  name          = "payflow-private-services"
  purpose       = "VPC_PEERING"
  address_type  = "INTERNAL"
  prefix_length = 16
  network       = google_compute_network.main.id
}
resource "google_service_networking_connection" "private_services" {
  network                 = google_compute_network.main.id
  service                 = "servicenetworking.googleapis.com"
  reserved_peering_ranges = [google_compute_global_address.services.name]
}
resource "google_compute_router" "main" {
  name    = "payflow-router"
  region  = var.region
  network = google_compute_network.main.id
}
resource "google_compute_router_nat" "main" {
  name                               = "payflow-nat"
  router                             = google_compute_router.main.name
  region                             = var.region
  nat_ip_allocate_option             = "AUTO_ONLY"
  source_subnetwork_ip_ranges_to_nat = "ALL_SUBNETWORKS_ALL_IP_RANGES"
}
output "network_id" { value = google_compute_network.main.id }
output "subnet_id" { value = google_compute_subnetwork.main.id }
output "subnet_cidr" { value = google_compute_subnetwork.main.ip_cidr_range }
