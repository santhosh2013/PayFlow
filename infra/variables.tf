variable "project_id" {
  description = "Your own personal GCP project ID. No default account or project is assumed."
  type        = string
}
variable "region" {
  type    = string
  default = "us-central1"
}
variable "zone" {
  type    = string
  default = "us-central1-a"
}
variable "images" {
  description = "Eight existing container image URLs, preferably immutable digests, in your own registry."
  type        = map(string)
  validation {
    condition = alltrue([for name in [
      "gateway-service", "auth-service", "account-service", "transfer-service",
      "ledger-service", "notification-service", "reconciliation-service", "frontend"
    ] : contains(keys(var.images), name)])
    error_message = "Supply image URLs for all seven backend services and frontend."
  }
}
variable "shared_secret_versions" {
  description = "Existing Secret Manager IDs and numeric versions, not plaintext values. JWT_SECRET, INTERNAL_API_KEY and ADMIN_PASSWORD required."
  type        = map(object({ secret = string, version = string }))
  validation {
    condition = alltrue([for name in ["JWT_SECRET", "INTERNAL_API_KEY", "ADMIN_PASSWORD"] :
      contains(keys(var.shared_secret_versions), name)]) && alltrue([
      for ref in values(var.shared_secret_versions) : can(regex("^[1-9][0-9]*$", ref.version))
    ])
    error_message = "Supply required secrets with pinned numeric versions."
  }
}
variable "admin_email" {
  description = "Synthetic administrator identity for this demonstration."
  type        = string
  default     = "admin@payflow.example"
}
variable "deletion_protection" {
  description = "Protect stateful resources and Cloud Run services from accidental removal."
  type        = bool
  default     = true
}
